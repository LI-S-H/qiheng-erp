package com.qiheng.erp.ai.capability.knowledge;

import org.springframework.core.io.ClassPathResource;

import java.io.IOException;
import java.nio.charset.StandardCharsets;

/** SQL 通用数据规则。表权限由 SQL 子图按请求独立校验。 */
@FunctionalInterface
public interface CommonKnowledgeProvider {

    /** 返回生成和检查 SQL 共用的只读规则正文。 */
    String getKnowledge();

    /** 装配时读取唯一的公共文档，避免请求期间重复读取。 */
    static CommonKnowledgeProvider load() throws IOException {
        String rules = new ClassPathResource("knowledge/shared.md")
                .getContentAsString(StandardCharsets.UTF_8).strip();
        if (rules.isBlank()) {
            throw new IOException("SQL 公共数据规则不能为空");
        }
        return () -> rules;
    }
}
