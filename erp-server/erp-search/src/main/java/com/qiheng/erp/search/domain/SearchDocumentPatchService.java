package com.qiheng.erp.search.domain;

import co.elastic.clients.transport.rest5_client.low_level.Request;
import co.elastic.clients.transport.rest5_client.low_level.Response;
import co.elastic.clients.transport.rest5_client.low_level.Rest5Client;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.qiheng.erp.search.SearchDocumentService;
import com.qiheng.erp.search.SearchException;
import com.qiheng.erp.search.SearchUnavailableException;
import org.apache.hc.core5.http.ParseException;
import org.apache.hc.core5.http.io.entity.EntityUtils;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 批量局部更新能力，仅修改指定字段，绝不用不含向量的半条文档覆盖整篇。
 *
 * <p>使用低层 _bulk NDJSON 显式序列化 null，避免默认 JacksonJsonpMapper 的 NON_NULL 设置把
 * “清空 parentId”误变成省略字段；逐项解析 Bulk 响应，HTTP 成功不代表所有 item 成功。</p>
 */
public final class SearchDocumentPatchService {

    private final Rest5Client restClient;
    private final ObjectMapper mapper;

    public SearchDocumentPatchService(Rest5Client restClient, ObjectMapper mapper) {
        if (restClient == null || mapper == null) {
            throw new IllegalArgumentException("ES 客户端与 ObjectMapper 不能为空");
        }
        this.restClient = restClient;
        this.mapper = mapper;
    }

    /**
     * 批量局部更新文档。
     *
     * @param index   目标索引或别名
     * @param patches 待更新项，每项包含文档 ID 与部分字段
     * @param refresh 是否等待刷新可见
     * @return 批量结果与失败项
     */
    public SearchDocumentService.BulkResult bulkPatch(String index, List<Patch> patches, boolean refresh) {
        String target = requireIndex(index);
        if (patches == null || patches.isEmpty()) {
            return new SearchDocumentService.BulkResult(0, List.of());
        }
        List<String> ids = new ArrayList<>(patches.size());
        StringBuilder ndjson = new StringBuilder();
        for (Patch patch : patches) {
            if (patch == null) {
                throw new IllegalArgumentException("批量局部更新项不能为空");
            }
            if (patch.id() == null || patch.id().isBlank()) {
                throw new IllegalArgumentException("批量局部更新文档 ID 不能为空");
            }
            if (patch.fields() == null || patch.fields().isEmpty()) {
                throw new IllegalArgumentException("批量局部更新字段不能为空 id=" + patch.id());
            }
            ids.add(patch.id());
            try {
                Map<String, Object> header = new LinkedHashMap<>();
                header.put("_index", target);
                header.put("_id", patch.id());
                ndjson.append(mapper.writeValueAsString(Map.of("update", header))).append('\n');
                // ObjectMapper 默认保留 null，显式写入 {"parentId":null}。
                ndjson.append(mapper.writeValueAsString(Map.of("doc", new LinkedHashMap<>(patch.fields()))))
                        .append('\n');
            } catch (IOException error) {
                throw new SearchException("批量局部更新序列化失败 index=" + target + " id=" + patch.id(), error);
            }
        }
        Request request = new Request("POST", "/_bulk" + (refresh ? "?refresh=true" : ""));
        request.setJsonEntity(ndjson.toString());
        Response response;
        try {
            response = restClient.performRequest(request);
        } catch (IOException error) {
            throw new SearchUnavailableException("Elasticsearch 批量局部更新不可用："
                    + error.getClass().getSimpleName(), error);
        }
        String body = bodyOf(response);
        if (response.getStatusCode() >= 300) {
            throw new SearchException("Elasticsearch 批量局部更新失败 status=" + response.getStatusCode());
        }
        try {
            JsonNode root = mapper.readTree(body);
            JsonNode items = root == null ? null : root.get("items");
            if (items == null || !items.isArray()) {
                throw new SearchException("Elasticsearch 批量局部更新响应缺少 items");
            }
            List<SearchDocumentService.BulkFailure> failures = new ArrayList<>();
            int position = 0;
            for (JsonNode item : items) {
                JsonNode update = item == null ? null : item.get("update");
                String id = update != null && update.hasNonNull("_id") ? update.get("_id").asText()
                        : position < ids.size() ? ids.get(position) : null;
                int status = update == null ? 500 : update.path("status").asInt(500);
                JsonNode error = update == null ? null : update.get("error");
                if (error != null && !error.isNull() || status >= 300) {
                    String reason = error == null || error.isNull() ? "HTTP " + status
                            : error.path("type").asText("error") + ": " + error.path("reason").asText();
                    failures.add(new SearchDocumentService.BulkFailure(id, reason));
                }
                position++;
            }
            return new SearchDocumentService.BulkResult(items.size(), List.copyOf(failures));
        } catch (IOException error) {
            throw new SearchException("解析 Elasticsearch 批量局部更新响应失败", error);
        }
    }

    private String bodyOf(Response response) {
        if (response.getEntity() == null) {
            return "";
        }
        try {
            return EntityUtils.toString(response.getEntity(), StandardCharsets.UTF_8);
        } catch (IOException | ParseException error) {
            return "";
        }
    }

    /** 批量局部更新项。fields 允许值为 null，表示显式清空该字段。 */
    public record Patch(String id, Map<String, Object> fields) {
    }

    private static String requireIndex(String index) {
        if (index == null || index.isBlank()) {
            throw new IllegalArgumentException("索引名不能为空");
        }
        String value = index.trim();
        if (value.length() > 255 || value.contains(" ") || value.contains("/")) {
            throw new IllegalArgumentException("索引名不合法：" + index);
        }
        return value;
    }
}
