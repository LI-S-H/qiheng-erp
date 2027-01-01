package com.qiheng.erp.ai.infrastructure.config.properties;

import org.springframework.boot.context.properties.bind.ConstructorBinding;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.boot.context.properties.bind.DefaultValue;

/**
 * 第二阶段领域知识 RAG 配置。
 *
 * <p>所有连接地址、模型、窗口、权重、预算和阈值均由配置提供；关闭开关时不装配领域知识
 * 服务，保留原有指标与业务路径。构造函数校验关键边界，避免静默退化。</p>
 */
@ConfigurationProperties(prefix = "erp.ai.domain-knowledge")
public record AiDomainKnowledgeProperties(
        @DefaultValue("true") boolean enabled,
        @DefaultValue("ai_domain_knowledge") String indexName,
        Embedding embedding,
        Chunking chunking,
        Query query,
        Retrieval retrieval,
        Fusion fusion,
        Llm llm,
        Rerank rerank,
        Parent parent,
        Context context,
        Sync sync) {

    public AiDomainKnowledgeProperties {
        embedding = embedding == null ? Embedding.DEFAULTS : embedding;
        chunking = chunking == null ? Chunking.DEFAULTS : chunking;
        query = query == null ? Query.DEFAULTS : query;
        retrieval = retrieval == null ? Retrieval.DEFAULTS : retrieval;
        fusion = fusion == null ? Fusion.DEFAULTS : fusion;
        llm = llm == null ? Llm.DEFAULTS : llm;
        rerank = rerank == null ? Rerank.DEFAULTS : rerank;
        parent = parent == null ? Parent.DEFAULTS : parent;
        context = context == null ? Context.DEFAULTS : context;
        sync = sync == null ? Sync.DEFAULTS : sync;
        if (enabled && (indexName == null || indexName.isBlank())) {
            throw new IllegalArgumentException("领域知识索引名不能为空");
        }
        if (rerank.inputBudget() > 0 && rerank.outputReserve() > 0
                && (long) rerank.inputBudget() + rerank.outputReserve() + Math.max(0, rerank.margin())
                > llm.context()) {
            throw new IllegalArgumentException("领域评分输入预算、输出预留与误差余量之和不能超过 模型窗口");
        }
    }

    public record Embedding(@DefaultValue("qwen3-embedding:0.6b") String model,
                            @DefaultValue("1024") int dimensions,
                            @DefaultValue("8") int batchSize,
                            @DefaultValue("http://127.0.0.1:11434") String url,
                            @DefaultValue("30000") int timeoutMs) {
        static final Embedding DEFAULTS = new Embedding("qwen3-embedding:0.6b", 1024, 8,
                "http://127.0.0.1:11434", 30000);

        public Embedding {
            if (model == null || model.isBlank() || dimensions < 1 || batchSize < 1 || timeoutMs < 1) {
                throw new IllegalArgumentException("无效的领域向量配置");
            }
            if (url == null || url.isBlank()) {
                throw new IllegalArgumentException("领域向量服务地址不能为空");
            }
        }
    }

    public record Chunking(@DefaultValue("domain-v1") String policy,
                           @DefaultValue("2000") int parentMaxTokens,
                           @DefaultValue("512") int childMaxTokens,
                           @DefaultValue("64") int overlapMaxTokens,
                           @DefaultValue("2") int semanticWindowSize) {
        static final Chunking DEFAULTS = new Chunking("domain-v1", 2000, 512, 64, 2);

        public Chunking {
            if (policy == null || policy.isBlank() || parentMaxTokens < 1 || childMaxTokens < 1
                    || parentMaxTokens < childMaxTokens || overlapMaxTokens < 0
                    || overlapMaxTokens > childMaxTokens || semanticWindowSize < 1) {
                throw new IllegalArgumentException("无效的领域切片配置");
            }
        }
    }

    public record Query(@DefaultValue("2") int historyTurns,
                        @DefaultValue("1500") int historyTokens) {
        static final Query DEFAULTS = new Query(2, 1500);

        public Query {
            if (historyTurns < 0 || historyTurns > 10 || historyTokens < 1) {
                throw new IllegalArgumentException("无效的领域查询历史预算配置");
            }
        }
    }

    public record Retrieval(@DefaultValue("15") int topKPerRoute,
                            @DefaultValue("100") int numCandidates,
                            @DefaultValue("5000") int timeoutMs) {
        static final Retrieval DEFAULTS = new Retrieval(15, 100, 5000);

        public Retrieval {
            if (topKPerRoute < 1 || topKPerRoute > 100 || numCandidates < topKPerRoute || timeoutMs < 1) {
                throw new IllegalArgumentException("无效的领域检索配置");
            }
        }
    }

    public record Fusion(@DefaultValue("5") int k,
                         @DefaultValue("0.2") double rawBm25,
                         @DefaultValue("0.3") double rawVector,
                         @DefaultValue("0.2") double rewriteBm25,
                         @DefaultValue("0.3") double rewriteVector,
                         @DefaultValue("0.6") double retrievalWeight,
                         @DefaultValue("0.60") double threshold,
                         @DefaultValue("5") int finalTopK) {
        static final Fusion DEFAULTS = new Fusion(5, 0.2, 0.3, 0.2, 0.3, 0.6, 0.60, 5);

        @ConstructorBinding
        public Fusion {
            if (finalTopK < 1 || finalTopK > 100) {
                throw new IllegalArgumentException("无效的最终候选筛选配置");
            }
            if (k < 1 || !Double.isFinite(rawBm25) || !Double.isFinite(rawVector)
                    || !Double.isFinite(rewriteBm25) || !Double.isFinite(rewriteVector)
                    || rawBm25 < 0 || rawVector < 0 || rewriteBm25 < 0 || rewriteVector < 0
                    || rawBm25 + rawVector + rewriteBm25 + rewriteVector <= 0
                    || !Double.isFinite(retrievalWeight) || retrievalWeight < 0 || retrievalWeight > 1
                    || !Double.isFinite(threshold) || threshold < 0 || threshold > 1) {
                throw new IllegalArgumentException("无效的领域融合配置");
            }
        }
    }

    public record Llm(@DefaultValue("qwen3:4b-instruct-2507-q4_K_M") String model,
                      @DefaultValue("8192") int context,
                      @DefaultValue("false") boolean think,
                      @DefaultValue("0") double temperature,
                      @DefaultValue("http://127.0.0.1:11434") String url,
                      @DefaultValue("30000") int timeoutMs,
                      @DefaultValue("1024") int numPredict) {
        static final Llm DEFAULTS = new Llm("qwen3:4b-instruct-2507-q4_K_M", 8192, false, 0,
                "http://127.0.0.1:11434", 30000, 1024);

        public Llm {
            if (model == null || model.isBlank() || context < 1024 || timeoutMs < 1 || numPredict < 1
                    || !Double.isFinite(temperature) || temperature < 0) {
                throw new IllegalArgumentException("无效的领域模型配置");
            }
            if (url == null || url.isBlank()) {
                throw new IllegalArgumentException("领域模型地址不能为空");
            }
        }
    }

    public record Rerank(@DefaultValue("15") int candidateLimit,
                         @DefaultValue("6452") int inputBudget,
                         @DefaultValue("1024") int outputReserve,
                         @DefaultValue("716") int margin,
                         @DefaultValue("1") int retry) {
        static final Rerank DEFAULTS = new Rerank(15, 6452, 1024, 716, 1);

        public Rerank {
            if (candidateLimit < 1 || inputBudget < 1 || outputReserve < 1 || margin < 0 || retry < 0 || retry > 1) {
                throw new IllegalArgumentException("无效的领域评分预算配置");
            }
        }
    }

    public record Parent(@DefaultValue("0.70") double coverageThreshold,
                         @DefaultValue("400") int shortParentTokens) {
        static final Parent DEFAULTS = new Parent(0.70, 400);

        public Parent {
            if (!Double.isFinite(coverageThreshold) || coverageThreshold < 0 || coverageThreshold > 1
                    || shortParentTokens < 0) {
                throw new IllegalArgumentException("无效的父块升级配置");
            }
        }
    }

    public record Context(@DefaultValue("17000") int maxTokens,
                          @DefaultValue("2000") int overflowTokens,
                          @DefaultValue("6000") int toolMaxTokens) {
        static final Context DEFAULTS = new Context(17000, 2000, 6000);

        public Context {
            if (maxTokens < 1 || overflowTokens < 0 || toolMaxTokens < 1) {
                throw new IllegalArgumentException("无效的领域上下文预算配置");
            }
        }
    }

    public record Sync(@DefaultValue("300") int pendingTimeoutSeconds) {
        static final Sync DEFAULTS = new Sync(300);

        public Sync {
            if (pendingTimeoutSeconds < 1) {
                throw new IllegalArgumentException("PENDING 重试超时必须大于零");
            }
        }
    }
}
