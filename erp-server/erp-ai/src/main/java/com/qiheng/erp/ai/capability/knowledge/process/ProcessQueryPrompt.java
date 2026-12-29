package com.qiheng.erp.ai.capability.knowledge.process;

import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HexFormat;

/** 操作流程前置判断及查询改写提示词，原文锁定在 prompts/process-query-system.md。 */
public final class ProcessQueryPrompt {

    public static final String SYSTEM_PROMPT = load("prompts/process-query-system.md");
    public static final String SNAPSHOT_SHA256 = sha256(SYSTEM_PROMPT);

    private ProcessQueryPrompt() {
    }

    public static String snapshotSha256() {
        return SNAPSHOT_SHA256;
    }

    private static String load(String path) {
        try (InputStream input = ProcessQueryPrompt.class.getClassLoader().getResourceAsStream(path)) {
            if (input == null) {
                throw new IllegalStateException("缺少流程提示词资源：" + path);
            }
            return new String(input.readAllBytes(), StandardCharsets.UTF_8);
        } catch (IOException error) {
            throw new IllegalStateException("读取流程提示词资源失败：" + path, error);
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
