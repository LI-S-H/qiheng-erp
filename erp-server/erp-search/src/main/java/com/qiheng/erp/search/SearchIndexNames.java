package com.qiheng.erp.search;

import java.util.regex.Pattern;

/** 索引名合法性与通用校验。 */
final class SearchIndexNames {
    private static final Pattern SAFE_INDEX = Pattern.compile("[a-z0-9][a-z0-9._-]{0,254}");

    private SearchIndexNames() {
    }

    static String require(String index) {
        if (index == null || index.isBlank()) {
            throw new IllegalArgumentException("索引名不能为空");
        }
        String value = index.trim();
        if (!SAFE_INDEX.matcher(value).matches() || value.contains("..")) {
            throw new IllegalArgumentException("非法索引名：" + value);
        }
        return value;
    }
}
