package com.qiheng.erp.search;

import co.elastic.clients.elasticsearch.ElasticsearchClient;
import co.elastic.clients.json.jackson.JacksonJsonpMapper;
import co.elastic.clients.transport.rest5_client.Rest5ClientTransport;
import co.elastic.clients.transport.rest5_client.low_level.Rest5Client;
import co.elastic.clients.transport.rest5_client.low_level.Rest5ClientBuilder;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.qiheng.erp.search.config.SearchProperties;
import org.apache.hc.client5.http.config.ConnectionConfig;
import org.apache.hc.client5.http.config.RequestConfig;
import org.apache.hc.core5.http.Header;
import org.apache.hc.core5.http.message.BasicHeader;
import org.apache.hc.core5.util.Timeout;

import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.util.Base64;

/** 集成测试直接构造官方客户端，不启动 Spring 容器。 */
final class SearchClientFixture {

    private final Rest5Client restClient;
    private final Rest5ClientTransport transport;
    private final ElasticsearchClient client;
    private final SearchProperties properties;

    private SearchClientFixture(Rest5Client restClient, Rest5ClientTransport transport, ElasticsearchClient client,
                                SearchProperties properties) {
        this.restClient = restClient;
        this.transport = transport;
        this.client = client;
        this.properties = properties;
    }

    static SearchClientFixture create(SearchProperties properties) {
        String token = Base64.getEncoder().encodeToString(
                (properties.username() + ":" + properties.password()).getBytes(StandardCharsets.UTF_8));
        Rest5ClientBuilder builder = Rest5Client.builder(URI.create(properties.url()))
                .setDefaultHeaders(new Header[]{new BasicHeader("Authorization", "Basic " + token)})
                .setConnectionConfigCallback(c -> ConnectionConfig.custom()
                        .setConnectTimeout(Timeout.ofMilliseconds(properties.connectTimeoutMs()))
                        .setSocketTimeout(Timeout.ofMilliseconds(properties.socketTimeoutMs())).build())
                .setRequestConfigCallback(c -> RequestConfig.custom()
                        .setResponseTimeout(Timeout.ofMilliseconds(properties.socketTimeoutMs())).build());
        Rest5Client rest = builder.build();
        Rest5ClientTransport transport = new Rest5ClientTransport(rest, new JacksonJsonpMapper());
        return new SearchClientFixture(rest, transport, new ElasticsearchClient(transport), properties);
    }

    SearchService searchService() {
        return new SearchService(client, properties);
    }

    SearchIndexService indexService() {
        return new SearchIndexService(client, restClient, new ObjectMapper());
    }

    SearchDocumentService documentService() {
        return new SearchDocumentService(client);
    }

    void close() {
        try {
            transport.close();
        } catch (Exception ignored) {
        }
        try {
            restClient.close();
        } catch (Exception ignored) {
        }
    }
}
