package com.qiheng.erp.ai.capability.knowledge.metric;

import org.springframework.core.io.ClassPathResource;

import java.io.IOException;
import java.nio.charset.StandardCharsets;

/** 指标相关性评分使用的可信系统指令，由 erp-ai 维护，不放入公共检索模块。 */
public final class MetricRerankPrompt {

    /** 使用 P3 五档指令。 */
    public static final String SYSTEM_PROMPT = loadPrompt();

    private static String loadPrompt() {
        try {
            return new ClassPathResource("prompts/metric-rerank.md")
                    .getContentAsString(StandardCharsets.UTF_8);
        } catch (IOException error) {
            throw new IllegalStateException("读取指标评分提示词失败", error);
        }
    }

    private MetricRerankPrompt() {
    }
}
