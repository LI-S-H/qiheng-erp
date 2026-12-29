package com.qiheng.erp.search.config;

import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.boot.context.properties.bind.DefaultValue;

/**
 * 专用重排模型服务配置。
 *
 * @param url              /v1/rerank 完整地址
 * @param model            服务要求的模型名，为空时不传
 * @param connectTimeoutMs 连接超时（毫秒）
 * @param readTimeoutMs    读取超时（毫秒）
 */
@ConfigurationProperties(prefix = "erp.search.rerank")
public record RerankProperties(
        @DefaultValue("http://127.0.0.1:18087/v1/rerank") String url,
        String model,
        @DefaultValue("2000") int connectTimeoutMs,
        @DefaultValue("10000") int readTimeoutMs) {
}
