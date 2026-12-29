package com.qiheng.erp.search;

import co.elastic.clients.elasticsearch.ElasticsearchClient;
import co.elastic.clients.elasticsearch._types.ElasticsearchException;
import co.elastic.clients.transport.rest5_client.low_level.Request;
import co.elastic.clients.transport.rest5_client.low_level.Response;
import co.elastic.clients.transport.rest5_client.low_level.Rest5Client;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.apache.hc.core5.http.ParseException;
import org.apache.hc.core5.http.io.entity.EntityUtils;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

/**
 * 索引、Mapping 和别名管理。仅供可信后台服务调用。
 */
public final class SearchIndexService {

    private final ElasticsearchClient client;
    private final Rest5Client restClient;
    private final ObjectMapper mapper;

    public SearchIndexService(ElasticsearchClient client, Rest5Client restClient, ObjectMapper mapper) {
        this.client = client;
        this.restClient = restClient;
        this.mapper = mapper;
    }

    /** 索引（或别名指向的实际索引）是否存在。 */
    public boolean indexExists(String index) {
        String target = SearchIndexNames.require(index);
        try {
            return client.indices().exists(e -> e.index(target)).value();
        } catch (IOException | ElasticsearchException error) {
            throw new SearchException("检查索引失败 index=" + target
                    + " errorType=" + error.getClass().getSimpleName(), error);
        }
    }

    /** 别名是否存在。 */
    public boolean aliasExists(String alias) {
        String name = SearchIndexNames.require(alias);
        try {
            return client.indices().existsAlias(a -> a.name(name)).value();
        } catch (IOException | ElasticsearchException error) {
            throw new SearchException("检查别名失败 alias=" + name
                    + " errorType=" + error.getClass().getSimpleName(), error);
        }
    }

    /** 创建索引，body 为包含 settings/mappings 的完整 JSON。 */
    public void createIndex(String index, String body) {
        String target = SearchIndexNames.require(index);
        if (body == null || body.isBlank()) {
            throw new IllegalArgumentException("索引定义 JSON 不能为空");
        }
        requireJsonObject(body);
        if (indexExists(target)) {
            throw new SearchException("索引已存在：" + target);
        }
        Request request = new Request("PUT", "/" + target);
        request.setJsonEntity(body);
        perform(request, "创建索引失败 index=" + target);
    }

    /** 读取索引 Mapping，返回 ES 原始 JSON。 */
    public JsonNode getMapping(String index) {
        String target = SearchIndexNames.require(index);
        if (!indexExists(target)) {
            return mapper.createObjectNode();
        }
        Response response = perform(new Request("GET", "/" + target + "/_mapping"), "读取 Mapping 失败 index=" + target);
        String body = bodyOf(response);
        try {
            return mapper.readTree(body);
        } catch (IOException error) {
            throw new SearchException("解析 Mapping 失败 index=" + target, error);
        }
    }

    /** 删除索引，用于重建临时索引清理和测试隔离。 */
    public void deleteIndex(String index) {
        String target = SearchIndexNames.require(index);
        if (!indexExists(target)) {
            return;
        }
        perform(new Request("DELETE", "/" + target), "删除索引失败 index=" + target);
    }

    /** 返回别名当前指向的实际索引列表。 */
    public List<String> aliasIndices(String alias) {
        String name = SearchIndexNames.require(alias);
        if (!aliasExists(name)) {
            return List.of();
        }
        Response response = perform(new Request("GET", "/_alias/" + name), "读取别名失败 alias=" + name);
        try {
            JsonNode root = mapper.readTree(bodyOf(response));
            List<String> indices = new ArrayList<>();
            root.fieldNames().forEachRemaining(indices::add);
            return List.copyOf(indices);
        } catch (IOException error) {
            throw new SearchException("解析别名失败 alias=" + name, error);
        }
    }

    /**
     * 原子切换别名，使 alias 只指向新索引；用于全量重建验证通过后切换。
     *
     * @param alias    对外索引别名
     * @param newIndex 新物理索引
     * @param oldIndices 需要移除旧别名的物理索引
     */
    public void switchAlias(String alias, String newIndex, List<String> oldIndices) {
        String name = SearchIndexNames.require(alias);
        String target = SearchIndexNames.require(newIndex);
        List<Object> actions = new ArrayList<>();
        if (oldIndices != null) {
            for (String old : oldIndices) {
                if (old == null || old.equals(target)) {
                    continue;
                }
                actions.add(Map.of("remove", Map.of("index", old, "alias", name)));
            }
        }
        actions.add(Map.of("add", Map.of("index", target, "alias", name, "is_write_index", true)));
        try {
            String body = mapper.writeValueAsString(Map.of("actions", actions));
            Request request = new Request("POST", "/_aliases");
            request.setJsonEntity(body);
            perform(request, "切换别名失败 alias=" + name);
        } catch (IOException error) {
            throw new SearchException("切换别名失败 alias=" + name, error);
        }
    }

    /**
     * 在同一请求中轮换服务别名和回滚别名。旧绑定必须仍然存在，避免延迟重试覆盖较新的发布。
     * @param alias 当前服务别名
     * @param target 新索引
     * @param current 原服务索引，首次发布允许为空
     * @param previousAlias 回滚别名
     * @param previous 原回滚索引，可为空
     */
    public void rotateAliases(String alias, String target, String current, String previousAlias, String previous) {
        String live = SearchIndexNames.require(alias);
        String backup = SearchIndexNames.require(previousAlias);
        List<Object> actions = new ArrayList<>();
        if (current != null) {
            String old = SearchIndexNames.require(current);
            actions.add(Map.of("remove", Map.of("index", old, "alias", live, "must_exist", true)));
            if (previous != null) {
                actions.add(Map.of("remove", Map.of("index", SearchIndexNames.require(previous),
                        "alias", backup, "must_exist", true)));
            }
            actions.add(Map.of("add", Map.of("index", old, "alias", backup, "is_write_index", false)));
        }
        actions.add(Map.of("add", Map.of("index", SearchIndexNames.require(target),
                "alias", live, "is_write_index", true)));
        Request request = new Request("POST", "/_aliases");
        request.setJsonEntity(mapper.valueToTree(Map.of("actions", actions)).toString());
        JsonNode result = readObject(request, "轮换别名失败 " + live);
        if (!result.path("acknowledged").asBoolean(false) || result.path("errors").asBoolean(false)) {
            throw new SearchException("别名轮换未确认 " + live);
        }
    }

    /** 按可信前缀读取索引元数据，包含创建时间、映射及所有别名，不读取文档。 */
    public JsonNode indexMetadata(String prefix) {
        String name = SearchIndexNames.require(prefix);
        Request request = new Request("GET", "/" + name + "*");
        request.addParameter("expand_wildcards", "all");
        return readObject(request, "查询索引元数据失败 " + name);
    }

    private JsonNode readObject(Request request, String message) {
        try {
            JsonNode response = mapper.readTree(bodyOf(perform(request, message)));
            if (response == null || !response.isObject()) {
                throw new SearchException(message);
            }
            return response;
        } catch (IOException error) {
            throw new SearchException(message, error);
        }
    }

    /** 统计索引文档数。 */
    public long count(String index) {
        String target = SearchIndexNames.require(index);
        try {
            return client.count(c -> c.index(target)).count();
        } catch (IOException | ElasticsearchException error) {
            throw new SearchException("统计索引文档失败 index=" + target
                    + " errorType=" + error.getClass().getSimpleName(), error);
        }
    }

    /** 刷新索引。 */
    public void refresh(String index) {
        String target = SearchIndexNames.require(index);
        perform(new Request("POST", "/" + target + "/_refresh"), "刷新索引失败 index=" + target);
    }

    private Response perform(Request request, String message) {
        Response response;
        try {
            response = restClient.performRequest(request);
        } catch (IOException error) {
            throw new SearchUnavailableException(message + "：" + error.getClass().getSimpleName(), error);
        }
        if (response.getStatusCode() >= 300) {
            throw new SearchException(message + " status=" + response.getStatusCode() + " body=" + bodyOf(response));
        }
        return response;
    }

    private void requireJsonObject(String body) {
        try {
            JsonNode node = mapper.readTree(body);
            if (node == null || !node.isObject()) {
                throw new IllegalArgumentException("索引定义必须是 JSON 对象");
            }
        } catch (IOException error) {
            throw new IllegalArgumentException("索引定义不是合法 JSON", error);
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
}
