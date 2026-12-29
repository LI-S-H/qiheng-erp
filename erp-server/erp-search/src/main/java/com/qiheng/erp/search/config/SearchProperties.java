package com.qiheng.erp.search.config;

import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.boot.context.properties.bind.DefaultValue;

import java.util.List;
import java.util.Map;

/**
 * 公共检索模块配置。
 *
 * <p>Elasticsearch 地址、凭据、超时、允许访问的索引和字段均来自服务端配置，
 * 业务调用方不能自行传入任意索引或字段。</p>
 *
 * @param url                Elasticsearch HTTP 地址
 * @param username           认证用户名，为空时不设置认证头
 * @param password           认证口令，禁止在日志中输出
 * @param connectTimeoutMs   连接超时（毫秒）
 * @param socketTimeoutMs    单次请求响应超时（毫秒）
 * @param defaultTopK        未指定 topK 时的默认值
 * @param maxTopK            允许的最大 topK
 * @param maxMsearchRoutes   一次 _msearch 允许的最大子请求数
 * @param allowedIndices     允许查询的索引（或别名）列表
 * @param indexFields        允许用于检索、精确匹配和返回字段的字段清单，按索引配置
 */
@ConfigurationProperties(prefix = "erp.search")
public record SearchProperties(
        @DefaultValue("http://127.0.0.1:9200") String url,
        String username,
        String password,
        @DefaultValue("3000") int connectTimeoutMs,
        @DefaultValue("5000") int socketTimeoutMs,
        @DefaultValue("10") int defaultTopK,
        @DefaultValue("50") int maxTopK,
        @DefaultValue("20") int maxMsearchRoutes,
        List<String> allowedIndices,
        Map<String, List<String>> indexFields) {

    public SearchProperties {
        allowedIndices = allowedIndices == null ? List.of() : List.copyOf(allowedIndices);
        indexFields = indexFields == null ? Map.of() : Map.copyOf(indexFields);
    }

    /**
     * 判断索引是否在允许清单内。
     *
     * @param index 索引或别名
     * @return 允许返回 true
     */
    public boolean isAllowedIndex(String index) {
        return index != null && allowedIndices.contains(index);
    }

    /**
     * 返回指定索引配置的允许字段；未配置字段清单时返回空列表。
     *
     * @param index 索引或别名
     * @return 允许字段
     */
    public List<String> fieldsOf(String index) {
        return indexFields.getOrDefault(index, List.of());
    }
}
