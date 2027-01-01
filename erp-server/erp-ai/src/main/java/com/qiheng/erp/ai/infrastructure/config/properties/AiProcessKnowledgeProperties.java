package com.qiheng.erp.ai.infrastructure.config.properties;

import org.springframework.boot.context.properties.bind.ConstructorBinding;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.boot.context.properties.bind.DefaultValue;

/**
 * 第三阶段操作流程知识层配置：本地 MySQL 为权威来源，ES 只存储检索投影与 description 向量。
 * 所有地址、模型、权重、阈值和预算均由配置提供，不在代码中写死本机专用模型。
 */
@ConfigurationProperties(prefix = "erp.ai.process-knowledge")
public record AiProcessKnowledgeProperties(
        @DefaultValue("true") boolean enabled,
        @DefaultValue("ai_process_knowledge") String indexName,
        Embedding embedding,
        Query query,
        Retrieval retrieval,
        Fusion fusion,
        Llm llm,
        Context context,
        Sync sync) {

    public AiProcessKnowledgeProperties {
        embedding = embedding == null ? Embedding.DEFAULTS : embedding;
        query = query == null ? Query.DEFAULTS : query;
        retrieval = retrieval == null ? Retrieval.DEFAULTS : retrieval;
        fusion = fusion == null ? Fusion.DEFAULTS : fusion;
        llm = llm == null ? Llm.DEFAULTS : llm;
        context = context == null ? Context.DEFAULTS : context;
        sync = sync == null ? Sync.DEFAULTS : sync;
        if (enabled && (indexName == null || indexName.isBlank())) {
            throw new IllegalArgumentException("操作流程知识索引名不能为空");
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
                throw new IllegalArgumentException("无效的操作流程向量配置");
            }
            if (url == null || url.isBlank()) {
                throw new IllegalArgumentException("操作流程向量服务地址不能为空");
            }
        }
    }

    public record Query(@DefaultValue("2") int historyTurns,
                        @DefaultValue("1500") int historyTokens,
                        @DefaultValue("5000") int prepareTimeoutMs) {
        static final Query DEFAULTS = new Query(2, 1500, 5000);

        public Query {
            if (historyTurns < 0 || historyTurns > 10 || historyTokens < 1) {
                throw new IllegalArgumentException("无效的操作流程查询历史预算配置");
            }
            if (prepareTimeoutMs < 1) {
                throw new IllegalArgumentException("无效的操作流程前置增强整体预算配置");
            }
        }
    }

    public record Retrieval(@DefaultValue("15") int topKPerRoute,
                            @DefaultValue("100") int numCandidates,
                            @DefaultValue("5000") int timeoutMs,
                            @DefaultValue("5") float nameWeight,
                            @DefaultValue("4") float aliasWeight,
                            @DefaultValue("2") float descriptionWeight) {
        static final Retrieval DEFAULTS = new Retrieval(15, 100, 5000, 5f, 4f, 2f);

        public Retrieval {
            if (topKPerRoute < 1 || topKPerRoute > 100 || numCandidates < topKPerRoute || timeoutMs < 1
                    || !Float.isFinite(nameWeight) || !Float.isFinite(aliasWeight)
                    || !Float.isFinite(descriptionWeight) || nameWeight < 0 || aliasWeight < 0
                    || descriptionWeight < 0 || nameWeight + aliasWeight + descriptionWeight <= 0) {
                throw new IllegalArgumentException("无效的操作流程检索配置");
            }
        }
    }

    public record Fusion(@DefaultValue("60") int k,
                         @DefaultValue("1.0") double rawBm25,
                         @DefaultValue("1.0") double rewriteBm25,
                         @DefaultValue("0.8") double rawVector,
                         @DefaultValue("0.8") double rewriteVector,
                         @DefaultValue("1.5") double exact,
                         @DefaultValue("0.45") double minVectorScore,
                         @DefaultValue("0.25") double minBm25RelativeScore,
                         @DefaultValue("3") int finalTopK,
                         @DefaultValue("0.50") double retrievalWeight,
                         @DefaultValue("0.75") double threshold,
                         @DefaultValue("15") int candidateLimit,
                         @DefaultValue("5") int batchSize) {
        static final Fusion DEFAULTS = new Fusion(60, 1.0, 1.0, 0.8, 0.8, 1.5, 0.45, 0.25, 3, 0.50, 0.75, 15, 5);

        @ConstructorBinding
        public Fusion {
            if (finalTopK < 1 || finalTopK > 100 || !Double.isFinite(retrievalWeight)
                    || retrievalWeight < 0 || retrievalWeight > 1 || !Double.isFinite(threshold)
                    || threshold < 0 || threshold > 1 || candidateLimit < 1 || candidateLimit > 100
                    || batchSize < 1 || batchSize > candidateLimit) {
                throw new IllegalArgumentException("无效的最终候选筛选配置");
            }
            if (k < 1 || !Double.isFinite(rawBm25) || !Double.isFinite(rewriteBm25)
                    || !Double.isFinite(rawVector) || !Double.isFinite(rewriteVector)
                    || !Double.isFinite(exact) || rawBm25 < 0 || rewriteBm25 < 0 || rawVector < 0
                    || rewriteVector < 0 || exact < 0
                    || rawBm25 + rewriteBm25 + rawVector + rewriteVector + exact <= 0
                    || !Double.isFinite(minVectorScore) || minVectorScore < 0 || minVectorScore > 1
                    || !Double.isFinite(minBm25RelativeScore) || minBm25RelativeScore < 0
                    || minBm25RelativeScore > 1) {
                throw new IllegalArgumentException("无效的操作流程融合配置");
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
                throw new IllegalArgumentException("无效的操作流程 模型配置");
            }
            if (url == null || url.isBlank()) {
                throw new IllegalArgumentException("操作流程 模型地址不能为空");
            }
        }
    }

    public record Context(@DefaultValue("10000") int maxTokens,
                          @DefaultValue("2000") int overflowTokens,
                          @DefaultValue("6000") int toolMaxTokens) {
        static final Context DEFAULTS = new Context(10000, 2000, 6000);

        public Context {
            if (maxTokens < 1 || overflowTokens < 0 || toolMaxTokens < 1) {
                throw new IllegalArgumentException("无效的操作流程上下文预算配置");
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
