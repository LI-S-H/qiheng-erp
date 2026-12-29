package com.qiheng.erp.ai.agent.knowledge.budget;

/**
 * 三层统一知识预算：正常预算与最后一个完整知识块可使用的宽限额度。
 */
public record KnowledgeBudgetPolicy(int normalTokens, int overflowTokens) {

    public KnowledgeBudgetPolicy {
        if (normalTokens < 1 || overflowTokens < 0) {
            throw new IllegalArgumentException("无效的知识预算配置");
        }
    }

    public int hardLimit() {
        long sum = (long) normalTokens + overflowTokens;
        return sum > Integer.MAX_VALUE ? Integer.MAX_VALUE : (int) sum;
    }

    public boolean withinNormal(int tokens) {
        return tokens <= normalTokens;
    }

    public boolean withinHard(int tokens) {
        return tokens <= hardLimit();
    }

    public static KnowledgeBudgetPolicy metric(int normalTokens, int overflowTokens) {
        return new KnowledgeBudgetPolicy(normalTokens, overflowTokens);
    }

    public static KnowledgeBudgetPolicy domain(int normalTokens, int overflowTokens) {
        return new KnowledgeBudgetPolicy(normalTokens, overflowTokens);
    }

    public static KnowledgeBudgetPolicy process(int normalTokens, int overflowTokens) {
        return new KnowledgeBudgetPolicy(normalTokens, overflowTokens);
    }
}
