package com.qiheng.erp.search.domain;

/**
 * 领域知识切片配置与策略版本。
 *
 * @param policy            切片策略名，首批为 domain-v1
 * @param parentMaxTokens   父块最大估算 token 数
 * @param childMaxTokens    检索子块/独立块最大估算 token 数
 * @param shortBlockTokens  短知识点独立成块阈值
 * @param overlapMaxTokens  被迫切开同一知识点时允许的最大重叠 token 数
 * @param semanticWindowSize 语义边界固定左右窗口半宽，默认 2
 * @param semanticPercentile 候选边界距离分布分位点（0-1），默认 0.80
 */
public record ChunkingOptions(
        String policy,
        int parentMaxTokens,
        int childMaxTokens,
        int shortBlockTokens,
        int overlapMaxTokens,
        int semanticWindowSize,
        double semanticPercentile) {

    public static final String DEFAULT_POLICY = "domain-v1";

    public static ChunkingOptions defaults() {
        return new ChunkingOptions(DEFAULT_POLICY, 2000, 512, 512, 64, 2, 0.80);
    }

    public ChunkingOptions {
        if (policy == null || policy.isBlank()) {
            throw new IllegalArgumentException("切片策略名不能为空");
        }
        if (parentMaxTokens < 1 || childMaxTokens < 1 || shortBlockTokens < 1) {
            throw new IllegalArgumentException("切片 token 上限必须大于零");
        }
        if (parentMaxTokens < childMaxTokens) {
            throw new IllegalArgumentException("父块上限不能小于子块上限");
        }
        if (overlapMaxTokens < 0 || overlapMaxTokens > childMaxTokens) {
            throw new IllegalArgumentException("重叠 token 上限必须在 0 到子块上限之间");
        }
        if (semanticWindowSize < 1) {
            throw new IllegalArgumentException("语义窗口半宽必须大于零");
        }
        if (!Double.isFinite(semanticPercentile) || semanticPercentile < 0 || semanticPercentile > 1) {
            throw new IllegalArgumentException("语义分位点必须在 0 到 1 之间");
        }
    }
}
