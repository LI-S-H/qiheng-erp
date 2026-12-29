package com.qiheng.erp.search.config;

import co.elastic.clients.elasticsearch.ElasticsearchClient;
import co.elastic.clients.json.jackson.JacksonJsonpMapper;
import co.elastic.clients.transport.rest5_client.Rest5ClientTransport;
import co.elastic.clients.transport.rest5_client.low_level.Rest5Client;
import co.elastic.clients.transport.rest5_client.low_level.Rest5ClientBuilder;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.qiheng.erp.search.SearchDocumentService;
import com.qiheng.erp.search.SearchIndexService;
import com.qiheng.erp.search.SearchService;
import org.apache.hc.client5.http.config.ConnectionConfig;
import org.apache.hc.client5.http.config.RequestConfig;
import org.apache.hc.core5.http.Header;
import org.apache.hc.core5.http.message.BasicHeader;
import org.apache.hc.core5.util.Timeout;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Base64;
import java.util.List;

/**
 * 公共检索模块装配；连接参数全部来自配置，不连接数据库或读取业务表。
 */
@Configuration(proxyBeanMethods = false)
@EnableConfigurationProperties({SearchProperties.class, RerankProperties.class})
public class SearchConfiguration {

    /** 创建低层 Rest5Client；认证口令只从配置读取，不写日志。 */
    @Bean(destroyMethod = "close")
    public Rest5Client searchRest5Client(SearchProperties properties) {
        List<Header> headers = new ArrayList<>();
        if (properties.username() != null && !properties.username().isBlank()
                && properties.password() != null && !properties.password().isBlank()) {
            String token = Base64.getEncoder().encodeToString(
                    (properties.username() + ":" + properties.password()).getBytes(StandardCharsets.UTF_8));
            headers.add(new BasicHeader("Authorization", "Basic " + token));
        }
        Rest5ClientBuilder builder = Rest5Client.builder(URI.create(properties.url()));
        if (!headers.isEmpty()) {
            builder.setDefaultHeaders(headers.toArray(Header[]::new));
        }
        Timeout connectTimeout = Timeout.ofMilliseconds(Math.max(100, properties.connectTimeoutMs()));
        Timeout responseTimeout = Timeout.ofMilliseconds(Math.max(100, properties.socketTimeoutMs()));
        return builder
                .setConnectionConfigCallback(callback -> callback
                        .setConnectTimeout(connectTimeout)
                        .setSocketTimeout(responseTimeout))
                .setRequestConfigCallback(callback -> callback
                        .setConnectionRequestTimeout(connectTimeout)
                        .setResponseTimeout(responseTimeout))
                .build();
    }

    /** 官方 Java Client 9.5.9。 */
    @Bean(destroyMethod = "close")
    public Rest5ClientTransport searchTransport(Rest5Client restClient) {
        return new Rest5ClientTransport(restClient, new JacksonJsonpMapper());
    }

    /** 由传输层创建官方客户端。 */
    @Bean
    public ElasticsearchClient elasticsearchClient(Rest5ClientTransport searchTransport) {
        return new ElasticsearchClient(searchTransport);
    }

    @Bean
    public SearchService searchService(ElasticsearchClient elasticsearchClient, SearchProperties properties) {
        return new SearchService(elasticsearchClient, properties);
    }

    @Bean
    public SearchIndexService searchIndexService(ElasticsearchClient elasticsearchClient,
                                                 Rest5Client searchRest5Client, ObjectMapper objectMapper) {
        return new SearchIndexService(elasticsearchClient, searchRest5Client, objectMapper);
    }

    @Bean
    public SearchDocumentService searchDocumentService(ElasticsearchClient elasticsearchClient) {
        return new SearchDocumentService(elasticsearchClient);
    }
}
