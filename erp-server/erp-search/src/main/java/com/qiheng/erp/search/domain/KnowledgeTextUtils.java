package com.qiheng.erp.search.domain;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HexFormat;

/** 领域知识文本规范化和哈希工具。 */
public final class KnowledgeTextUtils {

    private KnowledgeTextUtils() {
    }

    /**
     * 按规范化 UTF-8 字节计算 SHA-256 小写十六进制。
     *
     * @param content 块实际存储正文
     * @return 64 位小写十六进制哈希
     */
    public static String sha256(String content) {
        String value = content == null ? "" : content;
        try {
            MessageDigest digest = MessageDigest.getInstance("SHA-256");
            return HexFormat.of().formatHex(digest.digest(value.getBytes(StandardCharsets.UTF_8)));
        } catch (NoSuchAlgorithmException error) {
            throw new IllegalStateException("JVM 不支持 SHA-256", error);
        }
    }

    /** 去掉首尾空白，统一空值。 */
    public static String strip(String value) {
        return value == null ? "" : value.strip();
    }
}
