package com.qiheng.erp.ai.capability.knowledge.domain;

import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HexFormat;

/** 子块评分提示词，原文锁定在资源文件 prompts/domain/rerank.md，与查询改写职责独立。 */
public final class DomainRerankPrompt {

    public static final String SYSTEM_PROMPT = load("prompts/domain/rerank.md");
    public static final String SNAPSHOT_SHA256 = sha256(SYSTEM_PROMPT);

    private DomainRerankPrompt() {
    }

    public static String snapshotSha256() {
        return SNAPSHOT_SHA256;
    }

    private static String load(String path) {
        try (InputStream input = DomainRerankPrompt.class.getClassLoader().getResourceAsStream(path)) {
            if (input == null) {
                throw new IllegalStateException("缺少领域提示词资源：" + path);
            }
            return new String(input.readAllBytes(), StandardCharsets.UTF_8);
        } catch (IOException error) {
            throw new IllegalStateException("读取领域提示词资源失败：" + path, error);
        }
    }

    private static String sha256(String text) {
        try {
            MessageDigest digest = MessageDigest.getInstance("SHA-256");
            return HexFormat.of().formatHex(digest.digest(text.getBytes(StandardCharsets.UTF_8)));
        } catch (NoSuchAlgorithmException error) {
            throw new IllegalStateException(error);
        }
    }
}
