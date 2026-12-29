package com.qiheng.erp.ai.capability.knowledge.process.index;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.qiheng.erp.ai.capability.knowledge.process.model.ProcessKnowledge;
import com.qiheng.erp.ai.infrastructure.config.properties.AiProcessKnowledgeProperties;
import com.qiheng.erp.ai.infrastructure.persistence.entity.AiProcessKnowledge;
import com.qiheng.erp.ai.infrastructure.persistence.mapper.AiProcessKnowledgeMapper;
import com.qiheng.erp.search.SearchDocumentService;
import com.qiheng.erp.search.SearchException;
import com.qiheng.erp.search.SearchIndexService;
import com.qiheng.erp.search.SearchScope;
import com.qiheng.erp.search.domain.EmbeddingService;
import com.qiheng.erp.search.domain.SearchTermQueryService;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.locks.ReentrantReadWriteLock;

/**
 * 操作流程知识 MySQL→ES 投影同步、对账、全量重建与别名切换。
 *
 * <p>只对 description 生成向量；ES 只保存检索投影，完整正文以 MySQL 为准。
 * 所有写入携带文档版本，旧版本同步任务不得覆盖新版本或宣告成功。</p>
 */
public final class ProcessIndexService {

    private static final Logger log = LoggerFactory.getLogger(ProcessIndexService.class);
    private static final List<String> SOURCE_FIELDS = List.of("id", "knowledgeType", "name", "aliases",
            "description", "embedding", "version", "status");

    private final AiProcessKnowledgeProperties properties;
    private final AiProcessKnowledgeMapper mapper;
    private final SearchIndexService indices;
    private final SearchDocumentService documents;
    private final SearchTermQueryService terms;
    private final EmbeddingService embeddings;
    private final ObjectMapper objectMapper;
    private final ReentrantReadWriteLock indexLock = new ReentrantReadWriteLock();

    public ProcessIndexService(AiProcessKnowledgeProperties properties, AiProcessKnowledgeMapper mapper,
                               SearchIndexService indices, SearchDocumentService documents,
                               SearchTermQueryService terms, EmbeddingService embeddings,
                               ObjectMapper objectMapper) {
        this.properties = properties;
        this.mapper = mapper;
        this.indices = indices;
        this.documents = documents;
        this.terms = terms;
        this.embeddings = embeddings;
        this.objectMapper = objectMapper;
    }

    public String alias() {
        return properties.indexName();
    }

    /** 显式初始化别名与首个物理索引；启动不自动导入或重建业务数据。 */
    public ProcessSyncReport initializeAlias() {
        long started = System.nanoTime();
        String alias = alias();
        indexLock.writeLock().lock();
        try {
            if (indices.aliasExists(alias)) {
                List<String> targets = indices.aliasIndices(alias);
                if (targets.size() != 1) {
                    return ProcessSyncReport.failed("initialize", null, null, null, null,
                            "流程知识别名指向多个物理索引：" + alias, elapsed(started));
                }
                validateMapping(targets.getFirst());
                return new ProcessSyncReport("initialize", null, null, null, null, true, true, 0, 0, List.of(),
                        null, elapsed(started), targets);
            }
            if (indices.indexExists(alias)) {
                return ProcessSyncReport.failed("initialize", null, null, null, null,
                        "存在同名实体索引而非别名，拒绝覆盖：" + alias, elapsed(started));
            }
            String physical = alias + "_v1";
            if (!indices.indexExists(physical)) {
                indices.createIndex(physical, ProcessIndexSchema.definition(properties.embedding().dimensions(),
                        properties.embedding().model()));
            }
            validateMapping(physical);
            indices.switchAlias(alias, physical, List.of());
            indices.refresh(alias);
            return new ProcessSyncReport("initialize", null, null, null, null, true, false, 0, 0, List.of(), null,
                    elapsed(started), List.of(physical));
        } catch (RuntimeException error) {
            log.warn("流程索引初始化失败 alias={} errorType={}", alias, error.getClass().getSimpleName());
            return ProcessSyncReport.failed("initialize", null, null, null, null, safeMessage(error),
                    elapsed(started));
        } finally {
            indexLock.writeLock().unlock();
        }
    }

    /** 校验索引 mapping 与契约一致，防止 analyzer/维度漂移。 */
    public void validateMapping(String index) {
        JsonNode mappings = mappingsNode(indices.getMapping(index));
        if (mappings == null) {
            throw new IllegalStateException("索引缺少 mappings：" + index);
        }
        if (!"strict".equals(mappings.path("dynamic").asText())) {
            throw new IllegalStateException("索引 mapping 缺少 dynamic=strict：" + index);
        }
        JsonNode props = mappings.path("properties");
        JsonNode embedding = props.get("embedding");
        if (embedding == null || !"dense_vector".equals(embedding.path("type").asText())
                || embedding.path("dims").asInt() != properties.embedding().dimensions()
                || !"cosine".equals(embedding.path("similarity").asText())) {
            throw new IllegalStateException("索引 embedding mapping 与配置不一致：" + index);
        }
        JsonNode description = props.get("description");
        if (description == null || !"ik_max_word".equals(description.path("analyzer").asText())
                || !"ik_smart".equals(description.path("search_analyzer").asText())) {
            throw new IllegalStateException("索引 description mapping 未使用 IK 分词器：" + index);
        }
        JsonNode name = props.get("name");
        JsonNode aliases = props.get("aliases");
        if (name == null || name.path("fields").get("keyword") == null || aliases == null
                || aliases.path("fields").get("keyword") == null) {
            throw new IllegalStateException("索引 name/aliases keyword 子字段缺失：" + index);
        }
        if (!ProcessIndexSchema.MANAGED_BY.equals(mappings.at("/_meta/managed_by").asText())) {
            throw new IllegalStateException("索引缺少流程知识 managed_by 标记：" + index);
        }
        if (!properties.embedding().model().equals(mappings.at("/_meta/embedding_model").asText())) {
            throw new IllegalStateException("索引 embedding_model 与当前配置不一致：" + index);
        }
    }

    /**
     * 按 MySQL 当前版本同步单文档到 ES；停用/删除时从 ES 移除，失败保留 PENDING/FAILED 等待重试。
     */
    public ProcessSyncReport syncDocument(long id, int expectedVersion) {
        long started = System.nanoTime();
        AiProcessKnowledge document;
        try {
            document = mapper.selectAnyById(id);
        } catch (RuntimeException error) {
            return ProcessSyncReport.failed("sync", id, null, null, expectedVersion,
                    "MySQL 文档读取失败：" + error.getClass().getSimpleName(), elapsed(started));
        }
        if (document == null) {
            return ProcessSyncReport.failed("sync", id, null, null, expectedVersion, "文档不存在",
                    elapsed(started));
        }
        if (document.getVersion() == null || document.getVersion() != expectedVersion) {
            return ProcessSyncReport.failed("sync", id, document.getProcessCode(), document.getOperationCode(),
                    document.getVersion(), "文档版本已变化，旧任务不得回写", elapsed(started));
        }
        String alias = alias();
        boolean locked = false;
        try {
            if (!indices.aliasExists(alias)) {
                ProcessSyncReport init = initializeAlias();
                if (!init.success()) {
                    return markFailed(document, expectedVersion, "索引未就绪：" + init.error(), started);
                }
            }
            indexLock.readLock().lock();
            locked = true;
            boolean inactive = document.getStatus() == null || document.getStatus() != 1;
            if (inactive) {
                Map<String, Object> actual = loadActual(alias, id);
                int deleted = 0;
                if (actual != null) {
                    boolean removed = documents.deleteDocument(alias, String.valueOf(id),
                            (long) expectedVersion);
                    if (removed) {
                        deleted = 1;
                    }
                }
                documents.refresh(alias);
                if (loadActual(alias, id) != null) {
                    return markFailed(document, expectedVersion, "停用/删除后 ES 仍存在投影", started);
                }
                int updated = mapper.updateSyncStatus(id, expectedVersion, "SUCCESS", null);
                if (updated == 0) {
                    return ProcessSyncReport.failed("sync", id, document.getProcessCode(),
                            document.getOperationCode(), expectedVersion, "版本已被抢先更新，旧任务不得宣告成功",
                            elapsed(started));
                }
                return new ProcessSyncReport("sync", id, document.getProcessCode(), document.getOperationCode(),
                        expectedVersion, true, false, 0, deleted, List.of(), null, elapsed(started), List.of());
            }
            validateDocumentForIndex(document);
            Map<String, Object> actual = loadActual(alias, id);
            String indexModel = embeddingModelOf(alias);
            boolean canReuse = actual != null
                    && Objects.equals(actual.get("description"), document.getDescription())
                    && Objects.equals(indexModel, embeddings.model());
            List<Float> vector = canReuse ? reuseEmbedding(actual.get("embedding")) : null;
            if (vector == null) {
                vector = embed(document.getDescription());
            }
            Map<String, Object> source = source(document, vector, document.getStatus() == null ? 0
                    : document.getStatus());
            documents.indexDocument(alias, String.valueOf(id), source, (long) expectedVersion);
            documents.refresh(alias);
            Map<String, Object> stored = loadActual(alias, id);
            List<String> issues = compareDocument(document, stored);
            if (!issues.isEmpty()) {
                // 一次修复机会；仍不一致则明确失败，等待重试。
                documents.indexDocument(alias, String.valueOf(id), source, (long) expectedVersion);
                documents.refresh(alias);
                stored = loadActual(alias, id);
                issues = compareDocument(document, stored);
                if (!issues.isEmpty()) {
                    return markFailed(document, expectedVersion, "写入后对账不一致：" + issues, started);
                }
            }
            int updated = mapper.updateSyncStatus(id, expectedVersion, "SUCCESS", null);
            if (updated == 0) {
                return ProcessSyncReport.failed("sync", id, document.getProcessCode(), document.getOperationCode(),
                        expectedVersion, "版本已被抢先更新，旧任务不得宣告成功", elapsed(started));
            }
            return new ProcessSyncReport("sync", id, document.getProcessCode(), document.getOperationCode(),
                    expectedVersion, true, false, 1, 0, List.of(), null, elapsed(started), List.of());
        } catch (RuntimeException error) {
            log.warn("流程文档同步异常 id={} errorType={}", id, error.getClass().getSimpleName());
            return markFailed(document, expectedVersion, error.getClass().getSimpleName() + ": "
                    + safeMessage(error), started);
        } finally {
            if (locked) {
                indexLock.readLock().unlock();
            }
        }
    }

    /** 只读对账单文档。 */
    public ProcessReconcileReport reconcileDocument(AiProcessKnowledge document) {
        String alias = alias();
        List<String> missing = new ArrayList<>();
        List<String> issues = new ArrayList<>();
        Map<String, Object> actual = null;
        try {
            actual = indices.aliasExists(alias) ? loadActual(alias, document.getId()) : null;
        } catch (RuntimeException error) {
            issues.add("读取 ES 投影失败：" + error.getClass().getSimpleName());
            return new ProcessReconcileReport(document.getId(), document.getVersion(), document.getSyncStatus(),
                    false, missing, List.of(), issues);
        }
        boolean inactive = document.getStatus() == null || document.getStatus() != 1;
        if (!"SUCCESS".equals(document.getSyncStatus())) {
            issues.add("同步状态不是 SUCCESS：" + document.getSyncStatus());
        }
        if (inactive) {
            if (actual != null) {
                issues.add("已停用文档仍存在 ES 投影");
            }
            return new ProcessReconcileReport(document.getId(), document.getVersion(), document.getSyncStatus(),
                    issues.isEmpty(), missing, List.of(), issues);
        }
        if (actual == null) {
            missing.add(String.valueOf(document.getId()));
        } else {
            issues.addAll(compareDocument(document, actual));
        }
        return new ProcessReconcileReport(document.getId(), document.getVersion(), document.getSyncStatus(),
                issues.isEmpty() && missing.isEmpty(), missing, List.of(), issues);
    }

    /** 只读对账全部文档与孤儿文档，不写 MySQL 或 ES。 */
    public List<ProcessReconcileReport> reconcileAll() {
        List<ProcessReconcileReport> reports = new ArrayList<>();
        Set<String> seen = new LinkedHashSet<>();
        for (AiProcessKnowledge document : mapper.selectAll()) {
            reports.add(reconcileDocument(document));
            seen.add(String.valueOf(document.getId()));
        }
        try {
            List<String> orphan = new ArrayList<>();
            for (String id : terms.listAllIds(alias(), SearchScope.unrestricted())) {
                if (!seen.contains(id)) {
                    orphan.add(id);
                }
            }
            if (!orphan.isEmpty()) {
                reports.add(new ProcessReconcileReport(null, null, null, false, List.of(), orphan,
                        List.of("ES 存在未登记的孤儿文档")));
            }
        } catch (RuntimeException error) {
            reports.add(new ProcessReconcileReport(null, null, null, false, List.of(), List.of(),
                    List.of("全局孤儿对账失败：" + safeMessage(error))));
        }
        return List.copyOf(reports);
    }

    /**
     * 全量重建新物理索引：隔离写入、校验后轮换别名并保留 previous 回滚别名；失败清理新索引且不切换。
     */
    public ProcessSyncReport rebuildAll() {
        long started = System.nanoTime();
        String alias = alias();
        String physical = alias + "_v" + System.currentTimeMillis();
        boolean created = false;
        boolean switched = false;
        indexLock.writeLock().lock();
        try {
            if (indices.indexExists(alias) && !indices.aliasExists(alias)) {
                return ProcessSyncReport.failed("rebuild", null, null, null, null,
                        "存在同名实体索引而非别名，拒绝重建", elapsed(started));
            }
            List<String> oldIndices = indices.aliasIndices(alias);
            String current = singleTarget(oldIndices);
            List<String> previousIndices = indices.aliasIndices(alias + "_previous");
            String previous = singleTarget(previousIndices);
            if (previous != null && (current == null || previous.equals(current))) {
                return ProcessSyncReport.failed("rebuild", null, null, null, null,
                        "回滚别名状态异常，拒绝重建", elapsed(started));
            }
            indices.createIndex(physical, ProcessIndexSchema.definition(properties.embedding().dimensions(),
                    properties.embedding().model()));
            created = true;
            validateMapping(physical);
            List<AiProcessKnowledge> all = mapper.selectAll();
            List<AiProcessKnowledge> active = all.stream()
                    .filter(item -> item.getStatus() != null && item.getStatus() == 1).toList();
            int indexed = 0;
            int batchSize = Math.max(1, properties.embedding().batchSize());
            for (int offset = 0; offset < active.size(); offset += batchSize) {
                List<AiProcessKnowledge> batch = active.subList(offset, Math.min(active.size(), offset + batchSize));
                List<String> descriptions = batch.stream().map(AiProcessKnowledge::getDescription).toList();
                List<float[]> vectors = embeddings.embed(descriptions);
                if (vectors == null || vectors.size() != batch.size()) {
                    throw new IllegalStateException("批量向量数量不一致");
                }
                List<SearchDocumentService.IndexedDocument> items = new ArrayList<>();
                for (int index = 0; index < batch.size(); index++) {
                    AiProcessKnowledge document = batch.get(index);
                    validateDocumentForIndex(document);
                    List<Float> vector = validateVector(vectors.get(index));
                    Map<String, Object> source = source(document, vector, 1);
                    items.add(new SearchDocumentService.IndexedDocument(String.valueOf(document.getId()), source,
                            (long) document.getVersion()));
                    indexed++;
                }
                SearchDocumentService.BulkResult result = documents.bulkIndex(physical, items, false);
                if (result.hasFailures()) {
                    throw new IllegalStateException("批量写入失败：" + result.failures().getFirst().reason());
                }
            }
            indices.refresh(physical);
            long count = indices.count(physical);
            if (count != active.size()) {
                throw new IllegalStateException("重建后文档数不一致 db=" + active.size() + " es=" + count);
            }
            validateRebuilt(physical, active);
            if (current == null) {
                indices.switchAlias(alias, physical, List.of());
            } else {
                indices.rotateAliases(alias, physical, current, alias + "_previous", previous);
            }
            switched = true;
            // 别名切换完成后的刷新与同步状态回写均为 best-effort，任何异常都不能删除正在服务的新索引。
            try {
                indices.refresh(alias);
            } catch (RuntimeException error) {
                log.warn("流程索引重建后刷新别名失败 alias={} errorType={}", alias,
                        error.getClass().getSimpleName());
            }
            try {
                // 重建成功后将当前版本文档同步状态统一修正为 SUCCESS，避免原 FAILED/PENDING 继续被对账/重试误报。
                for (AiProcessKnowledge document : all) {
                    if (document.getId() != null && document.getVersion() != null) {
                        mapper.updateSyncStatus(document.getId(), document.getVersion(), "SUCCESS", null);
                    }
                }
            } catch (RuntimeException error) {
                log.warn("流程索引重建后同步状态回写失败 alias={} errorType={}", alias,
                        error.getClass().getSimpleName());
            }
            return new ProcessSyncReport("rebuild", null, null, null, null, true, false, indexed, 0,
                    List.of(), null, elapsed(started), List.of(physical));
        } catch (RuntimeException error) {
            log.warn("流程索引重建失败 alias={} errorType={}", alias, error.getClass().getSimpleName());
            if (created && !switched) {
                try {
                    indices.deleteIndex(physical);
                } catch (RuntimeException ignored) {
                    // 新索引清理失败不影响旧别名继续服务，由后续对账/清理处理。
                }
            }
            return ProcessSyncReport.failed("rebuild", null, null, null, null, safeMessage(error),
                    elapsed(started));
        } finally {
            indexLock.writeLock().unlock();
        }
    }

    /** 安全清理已脱离当前/回滚别名的过期流程物理索引。 */
    public List<String> cleanupStaleIndices(long protectionMs) {
        if (protectionMs <= 0) {
            throw new IllegalArgumentException("清理保护时间必须为正");
        }
        List<String> deleted = new ArrayList<>();
        String alias = alias();
        List<String> current = indices.aliasIndices(alias);
        List<String> previous = indices.aliasIndices(alias + "_previous");
        if (current.size() != 1 || previous.size() > 1 || previous.contains(current.getFirst())) {
            return List.of();
        }
        String prefix = alias + "_v";
        java.util.regex.Pattern managed = java.util.regex.Pattern.compile(java.util.regex.Pattern.quote(prefix)
                + "[0-9]+");
        JsonNode all = indices.indexMetadata(prefix);
        long cutoff = System.currentTimeMillis() - protectionMs;
        all.fields().forEachRemaining(entry -> {
            String name = entry.getKey();
            JsonNode index = entry.getValue();
            if (!managed.matcher(name).matches() || index.path("aliases").isObject()
                    && !index.path("aliases").isEmpty()) {
                return;
            }
            long created = index.path("settings").path("index").path("creation_date").asLong(-1);
            if (created <= 0 || created > cutoff) {
                return;
            }
            if (!ProcessIndexSchema.MANAGED_BY.equals(index.at("/mappings/_meta/managed_by").asText())) {
                return;
            }
            try {
                indices.deleteIndex(name);
                deleted.add(name);
            } catch (RuntimeException error) {
                log.warn("清理过期流程物理索引失败 index={} errorType={}", name, error.getClass().getSimpleName());
            }
        });
        return List.copyOf(deleted);
    }

    /** 将 MySQL 行转换为运行模型。 */
    public static ProcessKnowledge toKnowledge(AiProcessKnowledge row) {
        return new ProcessKnowledge(row.getId(), row.getKnowledgeType(), row.getProcessCode(),
                row.getOperationCode(), row.getName(), row.getAliases(), row.getDescription(), row.getContent(),
                row.getVersion() == null ? 0 : row.getVersion(), row.getStatus() == null ? 0 : row.getStatus());
    }

    private Map<String, Object> loadActual(String alias, long id) {
        return documents.getDocumentWithVectors(alias, String.valueOf(id), Map.class);
    }

    private String embeddingModelOf(String alias) {
        try {
            JsonNode mappings = mappingsNode(indices.getMapping(alias));
            String model = mappings == null ? null : mappings.at("/_meta/embedding_model").asText(null);
            return model == null || model.isBlank() ? null : model;
        } catch (RuntimeException error) {
            return null;
        }
    }

    private JsonNode mappingsNode(JsonNode root) {
        if (root == null || !root.isObject()) {
            return null;
        }
        var fields = root.fields();
        while (fields.hasNext()) {
            JsonNode value = fields.next().getValue();
            if (value != null && value.has("mappings")) {
                return value.get("mappings");
            }
        }
        return null;
    }

    private List<Float> embed(String description) {
        if (description == null || description.isBlank()) {
            throw new IllegalArgumentException("流程知识 description 不能为空");
        }
        List<float[]> vectors = embeddings.embed(List.of(description));
        if (vectors == null || vectors.size() != 1) {
            throw new IllegalStateException("向量生成条数不一致");
        }
        return validateVector(vectors.getFirst());
    }

    private List<Float> validateVector(float[] vector) {
        if (vector == null || vector.length != properties.embedding().dimensions()) {
            throw new IllegalStateException("向量维度不一致");
        }
        List<Float> values = new ArrayList<>(vector.length);
        boolean nonZero = false;
        for (float value : vector) {
            if (!Float.isFinite(value)) {
                throw new IllegalStateException("向量包含非法数值");
            }
            if (value != 0f) {
                nonZero = true;
            }
            values.add(value);
        }
        if (!nonZero) {
            throw new IllegalStateException("向量不能全为零");
        }
        return List.copyOf(values);
    }

    private List<Float> reuseEmbedding(Object raw) {
        if (raw == null) {
            return null;
        }
        List<Float> result = new ArrayList<>(properties.embedding().dimensions());
        boolean nonZero = false;
        if (raw instanceof float[] floats) {
            if (floats.length != properties.embedding().dimensions()) {
                return null;
            }
            for (float value : floats) {
                if (!Float.isFinite(value)) {
                    return null;
                }
                if (value != 0f) {
                    nonZero = true;
                }
                result.add(value);
            }
            return nonZero ? List.copyOf(result) : null;
        }
        if (raw instanceof double[] doubles) {
            if (doubles.length != properties.embedding().dimensions()) {
                return null;
            }
            for (double value : doubles) {
                if (!Double.isFinite(value)) {
                    return null;
                }
                if (value != 0d) {
                    nonZero = true;
                }
                result.add((float) value);
            }
            return nonZero ? List.copyOf(result) : null;
        }
        if (!(raw instanceof java.util.Collection<?> values)
                || values.size() != properties.embedding().dimensions()) {
            return null;
        }
        for (Object item : values) {
            if (!(item instanceof Number number)) {
                return null;
            }
            float value = number.floatValue();
            if (!Float.isFinite(value)) {
                return null;
            }
            if (value != 0f) {
                nonZero = true;
            }
            result.add(value);
        }
        return nonZero ? List.copyOf(result) : null;
    }

    private Map<String, Object> source(AiProcessKnowledge document, List<Float> embedding, int status) {
        Map<String, Object> source = new LinkedHashMap<>();
        source.put("id", document.getId());
        source.put("knowledgeType", document.getKnowledgeType());
        source.put("name", document.getName());
        source.put("aliases", document.getAliases() == null ? List.of() : document.getAliases());
        source.put("description", document.getDescription());
        source.put("embedding", embedding);
        source.put("version", document.getVersion());
        source.put("status", status);
        return source;
    }

    private void validateDocumentForIndex(AiProcessKnowledge document) {
        if (document.getId() == null) {
            throw new IllegalArgumentException("流程知识缺少 ID");
        }
        if (!"PROCESS".equals(document.getKnowledgeType()) && !"OPERATION".equals(document.getKnowledgeType())) {
            throw new IllegalArgumentException("未知流程知识类型：" + document.getKnowledgeType());
        }
        if (document.getProcessCode() == null || document.getProcessCode().isBlank()) {
            throw new IllegalArgumentException("流程编码不能为空");
        }
        if ("OPERATION".equals(document.getKnowledgeType())
                && (document.getOperationCode() == null || document.getOperationCode().isBlank())) {
            throw new IllegalArgumentException("操作编码不能为空");
        }
        if (document.getName() == null || document.getName().isBlank()) {
            throw new IllegalArgumentException("流程知识名称不能为空");
        }
        if (document.getDescription() == null || document.getDescription().isBlank()) {
            throw new IllegalArgumentException("流程知识描述不能为空");
        }
        if (document.getContent() == null || document.getContent().isBlank()) {
            throw new IllegalArgumentException("流程知识正文不能为空");
        }
        if (document.getVersion() == null || document.getVersion() < 1) {
            throw new IllegalArgumentException("流程知识版本无效");
        }
    }

    private List<String> compareDocument(AiProcessKnowledge document, Map<String, Object> actual) {
        List<String> issues = new ArrayList<>();
        if (actual == null) {
            issues.add("ES 投影缺失");
            return issues;
        }
        if (!sameLong(document.getId(), actual.get("id"))) {
            issues.add("id 不一致");
        }
        if (!Objects.equals(document.getKnowledgeType(), actual.get("knowledgeType"))) {
            issues.add("knowledgeType 不一致");
        }
        if (!Objects.equals(document.getName(), actual.get("name"))) {
            issues.add("name 不一致");
        }
        List<?> storedAliases = actual.get("aliases") instanceof List<?> list ? list : List.of();
        List<String> expectedAliases = document.getAliases() == null ? List.of() : document.getAliases();
        if (!expectedAliases.equals(storedAliases)) {
            issues.add("aliases 不一致");
        }
        if (!Objects.equals(document.getDescription(), actual.get("description"))) {
            issues.add("description 不一致");
        }
        if (!sameLong(document.getVersion(), actual.get("version"))) {
            issues.add("version 不一致");
        }
        if (!sameLong(document.getStatus(), actual.get("status"))) {
            issues.add("status 不一致");
        }
        if (reuseEmbedding(actual.get("embedding")) == null) {
            issues.add("embedding 缺失或非法");
        }
        return issues;
    }

    private void validateRebuilt(String physical, List<AiProcessKnowledge> active) {
        for (AiProcessKnowledge document : active) {
            Map<String, Object> stored = documents.getDocumentWithVectors(physical,
                    String.valueOf(document.getId()), Map.class);
            List<String> issues = compareDocument(document, stored);
            if (!issues.isEmpty()) {
                throw new IllegalStateException("重建对账失败 id=" + document.getId() + " " + issues);
            }
        }
    }

    private ProcessSyncReport markFailed(AiProcessKnowledge document, int expectedVersion, String error,
                                         long started) {
        String message = error == null ? "同步失败" : error.length() > 900 ? error.substring(0, 900) : error;
        try {
            mapper.updateSyncStatus(document.getId(), expectedVersion, "FAILED", message);
        } catch (RuntimeException ignored) {
            // 状态写回失败不覆盖原始同步错误。
        }
        return ProcessSyncReport.failed("sync", document.getId(), document.getProcessCode(),
                document.getOperationCode(), document.getVersion(), message, elapsed(started));
    }

    private static String singleTarget(List<String> indices) {
        return indices != null && indices.size() == 1 ? indices.getFirst() : null;
    }

    private static boolean sameLong(Object expected, Object actual) {
        Long left = parseLong(expected);
        Long right = parseLong(actual);
        return left != null && left.equals(right);
    }

    private static Long parseLong(Object value) {
        if (value instanceof Number number) {
            return number.longValue();
        }
        if (value instanceof String text && !text.isBlank()) {
            try {
                return Long.parseLong(text.trim());
            } catch (NumberFormatException ignored) {
                return null;
            }
        }
        return null;
    }

    private static long elapsed(long started) {
        return (System.nanoTime() - started) / 1_000_000;
    }

    private static String safeMessage(Throwable error) {
        String message = error.getMessage();
        return message == null || message.isBlank() ? error.getClass().getSimpleName()
                : message.length() > 900 ? message.substring(0, 900) : message;
    }
}
