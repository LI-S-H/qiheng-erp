package com.qiheng.erp.ai.capability.knowledge.domain;

import com.fasterxml.jackson.core.JsonParser;
import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;

import java.io.IOException;

/** 领域 2B 结构化输出严格解析，禁止尾随文字、重复键和非对象顶层。 */
final class DomainJsonSupport {

    private DomainJsonSupport() {
    }

    static ObjectMapper strictMapper(ObjectMapper mapper) {
        return mapper.copy()
                .enable(DeserializationFeature.FAIL_ON_TRAILING_TOKENS)
                .enable(DeserializationFeature.FAIL_ON_READING_DUP_TREE_KEY);
    }

    static JsonNode parseObject(ObjectMapper strictMapper, String text, String label) {
        if (text == null || text.isBlank()) {
            throw new DomainModelException(label + " 输出为空");
        }
        try (JsonParser parser = strictMapper.getFactory().createParser(text)) {
            JsonNode node = strictMapper.readTree(parser);
            if (node == null || !node.isObject()) {
                throw new DomainModelException(label + " 输出必须为 JSON 对象");
            }
            if (parser.nextToken() != null) {
                throw new DomainModelException(label + " 输出包含额外内容");
            }
            return node;
        } catch (IOException error) {
            throw new DomainModelException(label + " 输出不是合法 JSON", error);
        }
    }
}
