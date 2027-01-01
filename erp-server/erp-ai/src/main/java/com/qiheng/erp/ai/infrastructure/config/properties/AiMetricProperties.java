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
 * @param rerankAttempts  重排无效响应的最大尝试次数，至少 1
 * @param rerankBatchSize 单次重排请求的最大候选数
 * @param contextMaxTokens 指标知识区正常上下文预算（估算 token）
 * @param contextOverflowTokens 最后一个完整指标允许超过正常预算的 token 数，0 为严格边界
 * @param prepareTimeoutMs 单次指标准备总耗时预算（毫秒）
 * @param nameHintLimit   提取提示中允许的授权指标名称数量
 * @param historyTurns    提取时携带的最近对话轮数
 * @param startupSync     启动时是否执行索引初始化与同步
 * @param extractor       本地指标提取/评分模型配置
 * @param fusion          检索排名与模型评分融合参数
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
        @DefaultValue("2") int rerankAttempts,
        @DefaultValue("10") int rerankBatchSize,
        @DefaultValue("12000") int contextMaxTokens,
        @DefaultValue("30") int nameHintLimit,
        @DefaultValue("3") int historyTurns,
        @DefaultValue("true") boolean startupSync,
        @DefaultValue("256") int contextOverflowTokens,
        @DefaultValue("5000") int prepareTimeoutMs,
        Extractor extractor,
        Fusion fusion,
        @DefaultValue("true") boolean tableOnlyAuthorization) {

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
        extractor = extractor == null ? Extractor.DEFAULTS : extractor;
        fusion = fusion == null ? Fusion.DEFAULTS : fusion;
    }

    /** 归一化 RRF 和五档评分的融合参数。 */
    public record Fusion(@DefaultValue("5") int k,
                         @DefaultValue("0.5") double rawWeight, @DefaultValue("0.3") double exactWeight,
                         @DefaultValue("0.2") double expandedWeight,
                         @DefaultValue("0.3") double retrievalWeight, @DefaultValue("0.70") double threshold,
                         @DefaultValue("6") int finalTopK) {
        static final Fusion DEFAULTS = new Fusion(5, 0.5, 0.3, 0.2, 0.3, 0.70, 6);

        @ConstructorBinding
        public Fusion {
            if (finalTopK < 1 || finalTopK > 100) {
                throw new IllegalArgumentException("无效的最终候选筛选配置");
            }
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
            @DefaultValue("qwen3:4b-instruct-2507-q4_K_M") String model,
            @DefaultValue("15000") int timeoutMs,
            @DefaultValue("4") int maxTerms,
            @DefaultValue("32") int maxTermLength,
            @DefaultValue("8192") int context) {
        @ConstructorBinding
        public Extractor {
            if (context < 1) {
                throw new IllegalArgumentException("指标模型上下文必须为正数");
            }
        }

        static final Extractor DEFAULTS = new Extractor("http://127.0.0.1:11434", "qwen3:4b-instruct-2507-q4_K_M", 15000, 4, 32, 8192);
    }
}
