package com.qiheng.erp.ai.infrastructure.config.properties;

import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.boot.context.properties.bind.ConstructorBinding;
import org.springframework.boot.context.properties.bind.DefaultValue;

/**
 * 指标知识层配置：开关、检索权重、阈值、上下文预算和本地提取模型。
 *
 * @param enabled         是否启用指标识别与注入
 * @param indexName       指标索引别名
 * @param retrievalTopK   每路 ES 召回条数
 * @param nameWeight      名称字段权重
 * @param aliasWeight     别名字段权重
 * @param keywordWeight   关键词字段权重
 * @param descriptionWeight 业务定义字段权重
 * @param rerankThreshold 重排相关性过滤阈值，初始 0.70
 * @param rerankAttempts  重排无效响应的最大尝试次数，至少 1
 * @param rerankBatchSize 单次重排请求的最大候选数
 * @param contextMaxTokens 指标知识区正常上下文预算（估算 token）
 * @param contextOverflowTokens 最后一个完整指标允许超过正常预算的 token 数，0 为严格边界
 * @param prepareTimeoutMs 单次指标准备总耗时预算（毫秒）
 * @param nameHintLimit   提取提示中允许的授权指标名称数量
 * @param historyTurns    提取时携带的最近对话轮数
 * @param startupSync     启动时是否执行索引初始化与同步
 * @param extractor       本地指标提取/评分模型配置
 * @param fusion          可选的检索排名与模型评分融合参数
 * @param tableOnlyAuthorization 指标取数说明是否按表授权并核对全局目录
 */
@ConfigurationProperties(prefix = "erp.ai.metric")
public record AiMetricProperties(
        @DefaultValue("true") boolean enabled,
        @DefaultValue("ai_metric") String indexName,
        @DefaultValue("10") int retrievalTopK,
        @DefaultValue("5") float nameWeight,
        @DefaultValue("4") float aliasWeight,
        @DefaultValue("3") float keywordWeight,
        @DefaultValue("1") float descriptionWeight,
        @DefaultValue("0.70") double rerankThreshold,
        @DefaultValue("2") int rerankAttempts,
        @DefaultValue("20") int rerankBatchSize,
        @DefaultValue("12000") int contextMaxTokens,
        @DefaultValue("30") int nameHintLimit,
        @DefaultValue("3") int historyTurns,
        @DefaultValue("true") boolean startupSync,
        @DefaultValue("256") int contextOverflowTokens,
        @DefaultValue("5000") int prepareTimeoutMs,
        Extractor extractor,
        Fusion fusion,
        @DefaultValue("true") boolean tableOnlyAuthorization) {

    public AiMetricProperties(boolean enabled, String indexName, int retrievalTopK, float nameWeight,
                              float aliasWeight, float keywordWeight, float descriptionWeight,
                              double rerankThreshold, int rerankAttempts, int rerankBatchSize,
                              int contextMaxTokens, int nameHintLimit, int historyTurns, boolean startupSync,
                              int contextOverflowTokens, int prepareTimeoutMs, Extractor extractor, Fusion fusion) {
        this(enabled, indexName, retrievalTopK, nameWeight, aliasWeight, keywordWeight, descriptionWeight,
                rerankThreshold, rerankAttempts, rerankBatchSize, contextMaxTokens, nameHintLimit, historyTurns,
                startupSync, contextOverflowTokens, prepareTimeoutMs, extractor, fusion, false);
    }

    /** 兼容已有调用方，默认保持原有模型评分策略。 */
    public AiMetricProperties(boolean enabled, String indexName, int retrievalTopK, float nameWeight,
                              float aliasWeight, float keywordWeight, float descriptionWeight,
                              double rerankThreshold, int rerankAttempts, int rerankBatchSize,
                              int contextMaxTokens, int nameHintLimit, int historyTurns, boolean startupSync,
                              int contextOverflowTokens, int prepareTimeoutMs, Extractor extractor) {
        this(enabled, indexName, retrievalTopK, nameWeight, aliasWeight, keywordWeight, descriptionWeight,
                rerankThreshold, rerankAttempts, rerankBatchSize, contextMaxTokens, nameHintLimit, historyTurns,
                startupSync, contextOverflowTokens, prepareTimeoutMs, extractor, null, false);
    }

    /** 兼容 V1.2 构造签名，未显式传入时使用新默认值。 */
    public AiMetricProperties(boolean enabled, String indexName, int retrievalTopK, float nameWeight,
                              float aliasWeight, float keywordWeight, float descriptionWeight,
                              double rerankThreshold, int rerankAttempts, int rerankBatchSize,
                              int contextMaxTokens, int nameHintLimit, int historyTurns, boolean startupSync,
                              Extractor extractor) {
        this(enabled, indexName, retrievalTopK, nameWeight, aliasWeight, keywordWeight, descriptionWeight,
                rerankThreshold, rerankAttempts, rerankBatchSize, contextMaxTokens, nameHintLimit, historyTurns,
                startupSync, 256, 5000, extractor, null, false);
    }

    @ConstructorBinding
    public AiMetricProperties {
        if (contextMaxTokens < 1) {
            throw new IllegalArgumentException("contextMaxTokens 必须大于零");
        }
        if (contextOverflowTokens < 0) {
            throw new IllegalArgumentException("contextOverflowTokens 不能为负数");
        }
        if (prepareTimeoutMs < 1) {
            throw new IllegalArgumentException("prepareTimeoutMs 必须大于零");
        }
        if (!Double.isFinite(rerankThreshold) || rerankThreshold < 0.0 || rerankThreshold > 1.0) {
            throw new IllegalArgumentException("rerankThreshold 必须在 0 到 1 之间");
        }
        extractor = extractor == null ? Extractor.DEFAULTS : extractor;
        fusion = fusion == null ? Fusion.DEFAULTS : fusion;
    }

    /** RRF 融合试验参数，未显式启用时保留旧评分行为。 */
    public record Fusion(@DefaultValue("false") boolean enabled, @DefaultValue("5") int k,
                         @DefaultValue("0.5") double rawWeight, @DefaultValue("0.3") double exactWeight,
                         @DefaultValue("0.2") double expandedWeight,
                         @DefaultValue("0.6") double retrievalWeight, @DefaultValue("0.5") double threshold) {
        static final Fusion DEFAULTS = new Fusion(false, 5, 0.5, 0.3, 0.2, 0.6, 0.5);

        public Fusion {
            if (k < 1 || !Double.isFinite(rawWeight) || !Double.isFinite(exactWeight)
                    || !Double.isFinite(expandedWeight) || rawWeight < 0 || exactWeight < 0
                    || expandedWeight < 0 || !Double.isFinite(rawWeight + exactWeight + expandedWeight)
                    || rawWeight + exactWeight + expandedWeight <= 0
                    || !Double.isFinite(retrievalWeight) || retrievalWeight < 0 || retrievalWeight > 1
                    || !Double.isFinite(threshold) || threshold < 0 || threshold > 1) {
                throw new IllegalArgumentException("无效的指标融合配置");
            }
        }
    }

    /** 本地 Ollama 提取配置。 */
    public record Extractor(
            @DefaultValue("http://127.0.0.1:11434") String url,
            @DefaultValue("qwen3.5:2b") String model,
            @DefaultValue("15000") int timeoutMs,
            @DefaultValue("4") int maxTerms,
            @DefaultValue("32") int maxTermLength) {
        static final Extractor DEFAULTS = new Extractor("http://127.0.0.1:11434", "qwen3.5:2b", 15000, 4, 32);
    }
}
