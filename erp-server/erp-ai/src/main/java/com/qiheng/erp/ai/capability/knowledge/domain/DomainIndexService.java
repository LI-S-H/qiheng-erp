package com.qiheng.erp.ai.capability.knowledge.domain;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.qiheng.erp.ai.infrastructure.config.properties.AiDomainKnowledgeProperties;
import com.qiheng.erp.ai.infrastructure.persistence.entity.AiDomainChunk;
import com.qiheng.erp.ai.infrastructure.persistence.entity.AiDomainDocument;
import com.qiheng.erp.ai.infrastructure.persistence.mapper.AiDomainChunkMapper;
import com.qiheng.erp.ai.infrastructure.persistence.mapper.AiDomainDocumentMapper;
import com.qiheng.erp.search.SearchDocumentService;
import com.qiheng.erp.search.SearchIndexService;
import com.qiheng.erp.search.SearchScope;
import com.qiheng.erp.search.domain.EmbeddingService;
import com.qiheng.erp.search.domain.SearchDocumentPatchService;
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
 * 领域知识 ES 投影与对账服务。
 *
 * <p>MySQL 是权威来源；同步先读 MySQL 目标块与 ES 实际块，按差集执行整文写入、局部更新或删除，
 * 刷新后逐字段与向量存在性对账。所有写入使用文档版本条件保护，旧任务不得宣告成功。</p>
 */
public final class DomainIndexService {

    private static final Logger log = LoggerFactory.getLogger(DomainIndexService.class);
    private static final List<String> RECONCILE_SOURCE_FIELDS = List.of("chunkId", "documentId", "parentId",
            "content", "contentHash", "domain", "status", "embeddingModel");
    private static final int ES_PAGE_LIMIT = 10_000;

    private final AiDomainKnowledgeProperties properties;
    private final AiDomainDocumentMapper documentMapper;
    private final AiDomainChunkMapper chunkMapper;
    private final SearchIndexService indices;
    private final SearchDocumentService documents;
    private final SearchDocumentPatchService patches;
    private final SearchTermQueryService terms;
    private final EmbeddingService embeddings;
    private final ObjectMapper mapper;
    /** 同进程文档同步与全量重建互斥：重建扫描期间发布的新文档等待切别名后投影到新索引。 */
    private final ReentrantReadWriteLock indexLock = new ReentrantReadWriteLock();

    public DomainIndexService(AiDomainKnowledgeProperties properties, AiDomainDocumentMapper documentMapper,
                              AiDomainChunkMapper chunkMapper, SearchIndexService indices,
                              SearchDocumentService documents, SearchDocumentPatchService patches,
                              SearchTermQueryService terms, EmbeddingService embeddings, ObjectMapper mapper) {
        this.properties = properties;
        this.documentMapper = documentMapper;
        this.chunkMapper = chunkMapper;
        this.indices = indices;
        this.documents = documents;
        this.patches = patches;
        this.terms = terms;
        this.embeddings = embeddings;
        this.mapper = mapper;
    }

    public String alias() {
        return properties.indexName();
    }

    /** 显式初始化别名与首个物理索引，不自动扫描目录或重建已有数据。 */
    public DomainSyncReport initializeAlias() {
        long started = System.nanoTime();
        String alias = alias();
        indexLock.writeLock().lock();
        try {
            if (indices.aliasExists(alias)) {
                return new DomainSyncReport("initialize", null, null, null, true, false, 0, 0, 0,
                        List.of(), null, elapsed(started), indices.aliasIndices(alias));
            }
            if (indices.indexExists(alias)) {
                return DomainSyncReport.failed("initialize", null, null, null,
                        "存在同名实体索引而非别名，拒绝覆盖：" + alias, elapsed(started));
            }
            String physical = alias + "_v1";
            if (!indices.indexExists(physical)) {
                indices.createIndex(physical, DomainIndexSchema.DEFINITION);
            }
            validateMapping(physical);
            indices.switchAlias(alias, physical, List.of());
            indices.refresh(alias);
            return new DomainSyncReport("initialize", null, null, null, true, false, 0, 0, 0,
                    List.of(), null, elapsed(started), List.of());
        } catch (RuntimeException error) {
            log.warn("领域索引初始化失败 alias={} errorType={}", alias, error.getClass().getSimpleName());
            return DomainSyncReport.failed("initialize", null, null, null, safeMessage(error), elapsed(started));
        } finally {
            indexLock.writeLock().unlock();
        }
    }

    /** 校验索引 mapping 与契约一致，防止错误 analyzer/维度静默写入。 */
    public void validateMapping(String index) {
        JsonNode root = indices.getMapping(index);
        JsonNode propertiesNode = null;
        JsonNode mappingsNode = null;
        var fields = root.fields();
        while (fields.hasNext()) {
            var entry = fields.next();
            JsonNode mapping = entry.getValue();
            if (mapping != null && mapping.has("mappings")) {
                mappingsNode = mapping.get("mappings");
                propertiesNode = mappingsNode.get("properties");
                break;
            }
        }
        if (propertiesNode == null) {
            throw new IllegalStateException("索引缺少 mappings.properties：" + index);
        }
        JsonNode embedding = propertiesNode.get("embedding");
        if (embedding == null || !"dense_vector".equals(embedding.path("type").asText())
                || embedding.path("dims").asInt() != properties.embedding().dimensions()
                || !"cosine".equals(embedding.path("similarity").asText())) {
            throw new IllegalStateException("索引 embedding mapping 与配置不一致：" + index);
        }
        JsonNode content = propertiesNode.get("content");
        if (content == null || !"ik_max_word".equals(content.path("analyzer").asText())
                || !"ik_smart".equals(content.path("search_analyzer").asText())) {
            throw new IllegalStateException("索引 content mapping 未使用 IK 分词器：" + index);
        }
        if (mappingsNode == null || !"strict".equals(mappingsNode.path("dynamic").asText())) {
            throw new IllegalStateException("索引 mapping 缺少 dynamic=strict：" + index);
        }
    }

    /**
     * 从 MySQL 投影单文档到 ES 并按版本条件写回状态。
     *
     * @param documentId    文档 ID
     * @param expectedVersion 准备阶段写入的文档版本
     * @return 同步结果
     */
    public DomainSyncReport syncDocument(long documentId, int expectedVersion) {
        long started = System.nanoTime();
        AiDomainDocument document = documentMapper.selectAnyById(documentId);
        if (document == null) {
            return DomainSyncReport.failed("sync", documentId, null, expectedVersion, "文档不存在", elapsed(started));
        }
        if (document.getVersion() == null || document.getVersion() != expectedVersion) {
            return DomainSyncReport.failed("sync", documentId, document.getSourceKey(), document.getVersion(),
                    "文档版本已变化，旧任务不得回写", elapsed(started));
        }
        String alias = alias();
        // 初始化需要写锁，必须先处理缺失别名，避免持有读锁时升级死锁。
        boolean locked = false;
        try {
            if (!indices.aliasExists(alias)) {
                DomainSyncReport init = initializeAlias();
                if (!init.success()) {
                    return markFailed(document, "索引未就绪：" + init.error(), started);
                }
            }
            indexLock.readLock().lock();
            locked = true;
            List<AiDomainChunk> chunks = chunkMapper.selectByDocumentId(documentId);
            boolean inactive = document.getStatus() == null || document.getStatus() == 0
                    || document.getDeleted() != null && document.getDeleted() == 1;
            List<AiDomainChunk> searchable = inactive ? List.of() : chunks.stream()
                    .filter(chunk -> chunk.getSearchable() != null && chunk.getSearchable() == 1).toList();
            if (!inactive && (!Objects.equals(properties.embedding().model(), embeddings.model())
                    || !Objects.equals(document.getEmbeddingModel(), embeddings.model()))) {
                return markFailed(document, "向量模型配置漂移：文档=" + document.getEmbeddingModel()
                        + "，配置=" + properties.embedding().model() + "，服务=" + embeddings.model()
                        + "；需显式重算，不在同步时自动覆盖", started);
            }
            ApplyOutcome outcome = applyDifferences(document, chunks, searchable, alias);
            if (outcome.failures().size() > 0) {
                return markFailed(document, summarizeFailures(outcome.failures()), started);
            }
            DomainReconcileReport reconcile = reconcileDocument(document, chunks, alias, false);
            if (!reconcile.clean()) {
                // 一次对账修复机会，仍不一致则明确失败。
                ApplyOutcome repair = applyDifferences(document, chunks, searchable, alias);
                if (repair.failures().size() > 0) {
                    return markFailed(document, "对账修复失败：" + summarizeFailures(repair.failures()), started);
                }
                reconcile = reconcileDocument(document, chunks, alias, false);
                if (!reconcile.clean()) {
                    return markFailed(document, "刷新后对账仍不一致：" + summarizeIssues(reconcile), started);
                }
            }
            int updated = documentMapper.updateSyncStatus(documentId, expectedVersion, "SUCCESS", null);
            if (updated == 0) {
                return DomainSyncReport.failed("sync", documentId, document.getSourceKey(), expectedVersion,
                        "版本已被抢先更新，旧任务不得宣告成功", elapsed(started));
            }
            return new DomainSyncReport("sync", documentId, document.getSourceKey(), expectedVersion, true, false,
                    outcome.indexed(), outcome.patched(), outcome.deleted(), List.of(), null, elapsed(started),
                    List.of());
        } catch (RuntimeException error) {
            log.warn("领域文档同步异常 documentId={} errorType={}", documentId, error.getClass().getSimpleName());
            return markFailed(document, error.getClass().getSimpleName() + ": " + safeMessage(error), started);
        } finally {
            if (locked) {
                indexLock.readLock().unlock();
            }
        }
    }

    private ApplyOutcome applyDifferences(AiDomainDocument document, List<AiDomainChunk> allChunks,
                                          List<AiDomainChunk> searchable, String alias) {
        Map<String, Map<String, Object>> actual = loadActual(alias, document.getId());
        Map<Long, AiDomainChunk> expectedById = new LinkedHashMap<>();
        for (AiDomainChunk chunk : searchable) {
            expectedById.put(chunk.getId(), chunk);
        }
        List<AiDomainChunk> fullWrites = new ArrayList<>();
        List<SearchDocumentPatchService.Patch> patchList = new ArrayList<>();
        List<String> deletes = new ArrayList<>();
        for (AiDomainChunk chunk : searchable) {
            Map<String, Object> actualDoc = actual.get(String.valueOf(chunk.getId()));
            if (actualDoc == null) {
                fullWrites.add(chunk);
                continue;
            }
            boolean contentOrModelChanged = !Objects.equals(chunk.getContentHash(), actualDoc.get("contentHash"))
                    || !Objects.equals(chunk.getContent(), actualDoc.get("content"))
                    || !Objects.equals(document.getEmbeddingModel(), actualDoc.get("embeddingModel"));
            if (contentOrModelChanged) {
                fullWrites.add(chunk);
                continue;
            }
            Map<String, Object> patchFields = new LinkedHashMap<>();
            if (!sameLong(chunk.getParentId(), actualDoc.get("parentId"))) {
                patchFields.put("parentId", chunk.getParentId());
            }
            if (!Objects.equals(document.getDomain(), actualDoc.get("domain"))) {
                patchFields.put("domain", document.getDomain());
            }
            if (!sameLong(document.getId(), actualDoc.get("documentId"))) {
                patchFields.put("documentId", document.getId());
            }
            if (!Integer.valueOf(1).equals(intValue(actualDoc.get("status")))) {
                patchFields.put("status", 1);
            }
            if (!patchFields.isEmpty()) {
                patchList.add(new SearchDocumentPatchService.Patch(String.valueOf(chunk.getId()), patchFields));
            }
        }
        for (String actualId : actual.keySet()) {
            Long parsed = parseLong(actualId);
            if (parsed == null || !expectedById.containsKey(parsed)) {
                deletes.add(actualId);
            }
        }
        List<DomainSyncReport.Failure> failures = new ArrayList<>();
        int indexed = 0;
        if (!fullWrites.isEmpty()) {
            List<String> contents = fullWrites.stream().map(AiDomainChunk::getContent).toList();
            List<float[]> vectors = embeddings.embed(contents);
            List<SearchDocumentService.IndexedDocument> items = new ArrayList<>(fullWrites.size());
            for (int index = 0; index < fullWrites.size(); index++) {
                AiDomainChunk chunk = fullWrites.get(index);
                Map<String, Object> source = new LinkedHashMap<>();
                source.put("chunkId", chunk.getId());
                source.put("documentId", chunk.getDocumentId());
                source.put("parentId", chunk.getParentId());
                source.put("content", chunk.getContent());
                source.put("contentHash", chunk.getContentHash());
                source.put("domain", document.getDomain());
                source.put("status", 1);
                source.put("embeddingModel", document.getEmbeddingModel());
                source.put("embedding", toFloatList(vectors.get(index)));
                items.add(new SearchDocumentService.IndexedDocument(String.valueOf(chunk.getId()), source, null));
            }
            SearchDocumentService.BulkResult result = documents.bulkIndex(alias, items, false);
            indexed = items.size();
            for (SearchDocumentService.BulkFailure failure : result.failures()) {
                failures.add(new DomainSyncReport.Failure(failure.id(), "index", failure.reason()));
            }
        }
        int patched = 0;
        if (!patchList.isEmpty()) {
            SearchDocumentService.BulkResult result = patches.bulkPatch(alias, patchList, false);
            patched = patchList.size();
            for (SearchDocumentService.BulkFailure failure : result.failures()) {
                failures.add(new DomainSyncReport.Failure(failure.id(), "patch", failure.reason()));
            }
        }
        int deleted = 0;
        if (!deletes.isEmpty()) {
            SearchDocumentService.BulkResult result = documents.bulkDelete(alias, deletes, false);
            deleted = deletes.size();
            for (SearchDocumentService.BulkFailure failure : result.failures()) {
                failures.add(new DomainSyncReport.Failure(failure.id(), "delete", failure.reason()));
            }
        }
        if (indexed > 0 || patched > 0 || deleted > 0) {
            documents.refresh(alias);
        }
        return new ApplyOutcome(indexed, patched, deleted, List.copyOf(failures));
    }

    private Map<String, Map<String, Object>> loadActual(String alias, long documentId) {
        var result = terms.searchByTerm(alias, "documentId", documentId, RECONCILE_SOURCE_FIELDS,
                ES_PAGE_LIMIT, SearchScope.unrestricted(), Map.class);
        Map<String, Map<String, Object>> actual = new LinkedHashMap<>();
        for (var hit : result.hits()) {
            @SuppressWarnings("unchecked")
            Map<String, Object> source = (Map<String, Object>) hit.source();
            if (source != null) {
                actual.put(hit.id(), source);
            }
        }
        return actual;
    }

    /**
     * 只读对账单文档，不执行任何写入或修复。
     */
    public DomainReconcileReport reconcileDocument(long documentId) {
        AiDomainDocument document = documentMapper.selectAnyById(documentId);
        if (document == null) {
            return new DomainReconcileReport(documentId, null, null, null, false, 0, 0, List.of(), List.of(),
                    List.of(new DomainReconcileReport.Issue(null, "document", "文档不存在")));
        }
        List<AiDomainChunk> chunks = chunkMapper.selectByDocumentId(documentId);
        return reconcileDocument(document, chunks, alias(), true);
    }

    private DomainReconcileReport reconcileDocument(AiDomainDocument document, List<AiDomainChunk> chunks,
                                                    String alias, boolean checkSyncStatus) {
        boolean inactive = document.getStatus() == null || document.getStatus() == 0
                || document.getDeleted() != null && document.getDeleted() == 1;
        List<AiDomainChunk> searchable = inactive ? List.of() : chunks.stream()
                .filter(chunk -> chunk.getSearchable() != null && chunk.getSearchable() == 1).toList();
        Map<Long, AiDomainChunk> expected = new LinkedHashMap<>();
        for (AiDomainChunk chunk : searchable) {
            expected.put(chunk.getId(), chunk);
        }
        Map<String, Map<String, Object>> actual = loadActual(alias, document.getId());
        List<Long> missing = new ArrayList<>();
        List<Long> extra = new ArrayList<>();
        List<DomainReconcileReport.Issue> issues = new ArrayList<>();
        if (checkSyncStatus && !inactive && !"SUCCESS".equals(document.getSyncStatus())) {
            issues.add(new DomainReconcileReport.Issue(null, "syncStatus",
                    "文档同步状态不是 SUCCESS：" + document.getSyncStatus()));
        }
        if (!inactive) {
            Set<String> withVector = new LinkedHashSet<>(terms.searchIdsWithTermAndExists(alias, "documentId",
                    document.getId(), DomainIndexSchema.EMBEDDING_FIELD, SearchScope.unrestricted()));
            for (AiDomainChunk chunk : searchable) {
                String id = String.valueOf(chunk.getId());
                Map<String, Object> source = actual.get(id);
                if (source == null) {
                    missing.add(chunk.getId());
                    continue;
                }
                if (!sameLong(chunk.getDocumentId(), source.get("documentId"))) {
                    issues.add(new DomainReconcileReport.Issue(chunk.getId(), "documentId", "文档 ID 不一致"));
                }
                if (!sameLong(chunk.getParentId(), source.get("parentId"))) {
                    issues.add(new DomainReconcileReport.Issue(chunk.getId(), "parentId", "父块 ID 不一致"));
                }
                if (!Objects.equals(chunk.getContentHash(), source.get("contentHash"))) {
                    issues.add(new DomainReconcileReport.Issue(chunk.getId(), "contentHash", "正文 Hash 不一致"));
                }
                if (!Objects.equals(document.getDomain(), source.get("domain"))) {
                    issues.add(new DomainReconcileReport.Issue(chunk.getId(), "domain", "业务分类不一致"));
                }
                if (!Integer.valueOf(1).equals(intValue(source.get("status")))) {
                    issues.add(new DomainReconcileReport.Issue(chunk.getId(), "status", "启用状态不一致"));
                }
                if (!Objects.equals(document.getEmbeddingModel(), source.get("embeddingModel"))) {
                    issues.add(new DomainReconcileReport.Issue(chunk.getId(), "embeddingModel", "向量模型不一致"));
                }
                if (!Objects.equals(chunk.getContent(), source.get("content"))) {
                    issues.add(new DomainReconcileReport.Issue(chunk.getId(), "content", "正文内容不一致"));
                }
                if (!withVector.contains(id)) {
                    issues.add(new DomainReconcileReport.Issue(chunk.getId(), "embedding", "向量字段不存在"));
                }
            }
        }
        for (String actualId : actual.keySet()) {
            Long parsed = parseLong(actualId);
            if (parsed == null || !expected.containsKey(parsed)) {
                if (parsed != null) {
                    extra.add(parsed);
                }
                issues.add(new DomainReconcileReport.Issue(parsed, "extra", "ES 存在多余块：" + actualId));
            }
        }
        return new DomainReconcileReport(document.getId(), document.getSourceKey(), document.getVersion(),
                document.getSyncStatus(), missing.isEmpty() && extra.isEmpty() && issues.isEmpty(),
                searchable.size(), actual.size(), List.copyOf(missing), List.copyOf(extra), List.copyOf(issues));
    }

    /** 只读对账所有文档，按文档 ID 分页，不修改 MySQL 或 ES；同时检查错误 documentId 的孤儿残留。 */
    public List<DomainReconcileReport> reconcileAll() {
        List<DomainReconcileReport> reports = new ArrayList<>();
        Set<Long> allExpectedIds = new LinkedHashSet<>();
        long lastId = 0;
        while (true) {
            List<AiDomainDocument> page = documentMapper.selectPageAfter(lastId, 100);
            if (page.isEmpty()) {
                break;
            }
            List<Long> activeIds = new ArrayList<>();
            for (AiDomainDocument document : page) {
                reports.add(reconcileDocument(document.getId()));
                lastId = Math.max(lastId, document.getId());
                boolean active = document.getStatus() != null && document.getStatus() == 1
                        && (document.getDeleted() == null || document.getDeleted() == 0);
                if (active) {
                    activeIds.add(document.getId());
                }
            }
            if (!activeIds.isEmpty()) {
                for (AiDomainChunk chunk : chunkMapper.selectByDocumentIds(activeIds)) {
                    if (chunk.getSearchable() != null && chunk.getSearchable() == 1 && chunk.getId() != null) {
                        allExpectedIds.add(chunk.getId());
                    }
                }
            }
        }
        try {
            List<Long> orphanIds = new ArrayList<>();
            Set<String> seenExpectedStrings = new LinkedHashSet<>();
            for (Long id : allExpectedIds) {
                seenExpectedStrings.add(String.valueOf(id));
            }
            for (String esId : terms.listAllIds(alias(), SearchScope.unrestricted())) {
                if (!seenExpectedStrings.contains(esId)) {
                    Long parsed = parseLong(esId);
                    if (parsed != null) {
                        orphanIds.add(parsed);
                    }
                }
            }
            if (!orphanIds.isEmpty()) {
                List<DomainReconcileReport.Issue> issues = orphanIds.stream()
                        .map(id -> new DomainReconcileReport.Issue(id, "orphan",
                                "ES 存在未归属 MySQL 有效文档的孤儿块"))
                        .toList();
                reports.add(new DomainReconcileReport(null, null, null, null, false, allExpectedIds.size(),
                        orphanIds.size(), List.of(), orphanIds, issues));
            }
        } catch (RuntimeException error) {
            log.warn("领域索引全局孤儿对账失败 alias={} errorType={}", alias(), error.getClass().getSimpleName());
            reports.add(new DomainReconcileReport(null, null, null, null, false, allExpectedIds.size(), 0,
                    List.of(), List.of(), List.of(new DomainReconcileReport.Issue(null, "reconcile",
                    "全局孤儿对账失败：" + safeMessage(error)))));
        }
        return List.copyOf(reports);
    }

    /**
     * 全量重建到新物理索引，校验后切换别名并保留旧索引用于回退；仅显式调用，不在启动时执行。
     */
    public DomainSyncReport rebuildAll() {
        long started = System.nanoTime();
        String alias = alias();
        String physical = alias + "_v" + System.currentTimeMillis();
        List<String> oldIndices = List.of();
        boolean created = false;
        boolean switchAttempted = false;
        indexLock.writeLock().lock();
        try {
            if (indices.indexExists(alias) && !indices.aliasExists(alias)) {
                return DomainSyncReport.failed("rebuild", null, null, null,
                        "存在同名实体索引而非别名，拒绝重建", elapsed(started));
            }
            oldIndices = indices.aliasIndices(alias);
            String current = singleTarget(oldIndices);
            String previous = singleTarget(indices.aliasIndices(alias + "_previous"));
            if (previous != null && (current == null || previous.equals(current))) {
                throw new IllegalStateException("领域服务别名与回滚别名关系异常");
            }
            indices.createIndex(physical, DomainIndexSchema.DEFINITION);
            created = true;
            validateMapping(physical);
            List<SearchDocumentService.IndexedDocument> items = new ArrayList<>();
            List<String> contents = new ArrayList<>();
            List<AiDomainChunk> chunks = new ArrayList<>();
            List<AiDomainDocument> documentsList = new ArrayList<>();
            long lastId = 0;
            while (true) {
                List<AiDomainDocument> page = documentMapper.selectPageAfter(lastId, 100);
                if (page.isEmpty()) {
                    break;
                }
                List<Long> activeIds = new ArrayList<>();
                for (AiDomainDocument document : page) {
                    lastId = Math.max(lastId, document.getId());
                    boolean active = document.getStatus() != null && document.getStatus() == 1
                            && (document.getDeleted() == null || document.getDeleted() == 0);
                    if (active) {
                        activeIds.add(document.getId());
                    }
                }
                if (!activeIds.isEmpty()) {
                    List<AiDomainChunk> pageChunks = chunkMapper.selectByDocumentIds(activeIds).stream()
                            .filter(chunk -> chunk.getSearchable() != null && chunk.getSearchable() == 1).toList();
                    Map<Long, AiDomainDocument> byId = new LinkedHashMap<>();
                    for (AiDomainDocument document : page) {
                        byId.put(document.getId(), document);
                    }
                    for (AiDomainChunk chunk : pageChunks) {
                        AiDomainDocument document = byId.get(chunk.getDocumentId());
                        if (document == null || !Objects.equals(document.getEmbeddingModel(), embeddings.model())) {
                            throw new IllegalStateException("全量重建检测到向量模型配置漂移，需人工确认后显式重算");
                        }
                        chunks.add(chunk);
                        contents.add(chunk.getContent());
                        documentsList.add(document);
                    }
                }
            }
            if (!contents.isEmpty()) {
                List<float[]> vectors = embeddings.embed(contents);
                for (int index = 0; index < chunks.size(); index++) {
                    AiDomainChunk chunk = chunks.get(index);
                    AiDomainDocument document = documentsList.get(index);
                    Map<String, Object> source = new LinkedHashMap<>();
                    source.put("chunkId", chunk.getId());
                    source.put("documentId", chunk.getDocumentId());
                    source.put("parentId", chunk.getParentId());
                    source.put("content", chunk.getContent());
                    source.put("contentHash", chunk.getContentHash());
                    source.put("domain", document.getDomain());
                    source.put("status", 1);
                    source.put("embeddingModel", document.getEmbeddingModel());
                    source.put("embedding", toFloatList(vectors.get(index)));
                    items.add(new SearchDocumentService.IndexedDocument(String.valueOf(chunk.getId()), source, null));
                }
            }
            SearchDocumentService.BulkResult bulk = documents.bulkIndex(physical, items, true);
            long count = indices.count(physical);
            if (bulk.hasFailures() || count != items.size()) {
                String error = bulk.hasFailures() ? "重建写入失败项：" + bulk.failures().size()
                        : "重建后数量不一致：期望=" + items.size() + "，实际=" + count;
                try {
                    indices.deleteIndex(physical);
                } catch (RuntimeException cleanupError) {
                    log.warn("重建失败后的临时索引清理失败 index={}", physical);
                }
                return DomainSyncReport.failed("rebuild", null, null, null, error, elapsed(started));
            }
            // 客户端超时后 ES 仍可能已执行，发出请求后禁止在异常分支直接删索引。
            switchAttempted = true;
            publish(physical, current, previous);
            try {
                indices.refresh(alias);
            } catch (RuntimeException refreshError) {
                log.warn("重建已切换别名但刷新失败 alias={} index={} errorType={}", alias, physical,
                        refreshError.getClass().getSimpleName());
                return DomainSyncReport.failed("rebuild", null, null, null,
                        "已切换别名到 " + physical + " 但刷新失败，禁止删除新索引，请人工刷新校验；旧索引="
                                + oldIndices, elapsed(started));
            }
            return new DomainSyncReport("rebuild", null, null, null, true, false, items.size(), 0, 0,
                    List.of(), null, elapsed(started), oldIndices);
        } catch (RuntimeException error) {
            if (created && !switchAttempted) {
                try {
                    indices.deleteIndex(physical);
                } catch (RuntimeException cleanupError) {
                    log.warn("重建异常后的临时索引清理失败 index={}", physical);
                }
            } else if (switchAttempted) {
                log.warn("重建切别名后异常，保留新索引避免线上失效 alias={} index={}", alias, physical);
            }
            return DomainSyncReport.failed("rebuild", null, null, null, safeMessage(error), elapsed(started));
        } finally {
            indexLock.writeLock().unlock();
        }
    }

    private String singleTarget(List<String> targets) {
        if (targets.size() > 1) {
            throw new IllegalStateException("领域别名指向多个物理索引");
        }
        return targets.isEmpty() ? null : targets.getFirst();
    }

    /** 仅当旧绑定仍在时重试一次，首次无旧绑定时没有可用于条件切换的锚点。 */
    private void publish(String physical, String current, String previous) {
        String backup = alias() + "_previous";
        for (int attempt = 0; attempt < 2; attempt++) {
            try {
                indices.rotateAliases(alias(), physical, current, backup, previous);
                return;
            } catch (RuntimeException failure) {
                String actual = singleTarget(indices.aliasIndices(alias()));
                String rollback = singleTarget(indices.aliasIndices(backup));
                if (physical.equals(actual) && Objects.equals(current, rollback)) {
                    return;
                }
                if (attempt > 0 || current == null || !current.equals(actual)
                        || !Objects.equals(previous, rollback)) {
                    throw failure;
                }
                log.warn("领域索引切换未确认，旧绑定未变，重试一次 index={}", physical);
            }
        }
    }

    /** 重建、初始化或发布期间直接跳过本轮清理，不占用调度线程等待。 */
    void runCleanupIfIdle(Runnable cleanup) {
        if (!indexLock.writeLock().tryLock()) {
            return;
        }
        try {
            cleanup.run();
        } finally {
            indexLock.writeLock().unlock();
        }
    }

    private DomainSyncReport markFailed(AiDomainDocument document, String error, long started) {
        try {
            if (document.getId() != null && document.getVersion() != null) {
                documentMapper.updateSyncStatus(document.getId(), document.getVersion(), "FAILED",
                        truncate(error, 1000));
            }
        } catch (RuntimeException updateError) {
            log.warn("领域文档失败状态写回失败 documentId={}", document.getId());
        }
        return DomainSyncReport.failed("sync", document.getId(), document.getSourceKey(), document.getVersion(),
                error, elapsed(started));
    }

    private static String summarizeFailures(List<DomainSyncReport.Failure> failures) {
        StringBuilder text = new StringBuilder("ES 写入存在失败项：");
        for (int index = 0; index < Math.min(5, failures.size()); index++) {
            if (index > 0) {
                text.append("；");
            }
            DomainSyncReport.Failure failure = failures.get(index);
            text.append(failure.id()).append('/').append(failure.operation()).append(':')
                    .append(truncate(failure.reason(), 120));
        }
        if (failures.size() > 5) {
            text.append("；其余 ").append(failures.size() - 5).append(" 项");
        }
        return text.toString();
    }

    private static String summarizeIssues(DomainReconcileReport report) {
        StringBuilder text = new StringBuilder();
        text.append("缺失=").append(report.missingIds().size()).append(" 多余=").append(report.extraIds().size());
        if (!report.issues().isEmpty()) {
            DomainReconcileReport.Issue issue = report.issues().getFirst();
            text.append(" 示例=").append(issue.chunkId()).append('/').append(issue.field()).append(':')
                    .append(truncate(issue.message(), 100));
        }
        return text.toString();
    }

    private static List<Float> toFloatList(float[] vector) {
        List<Float> values = new ArrayList<>(vector.length);
        for (float value : vector) {
            values.add(value);
        }
        return values;
    }

    private static boolean sameLong(Long expected, Object actual) {
        Long actualLong = parseLong(actual);
        return expected == null ? actual == null || actualLong == null : expected.equals(actualLong);
    }

    private static Integer intValue(Object value) {
        if (value instanceof Number number) {
            return number.intValue();
        }
        return null;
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

    private static String safeMessage(Throwable error) {
        String message = error.getMessage();
        if (message == null || message.isBlank()) {
            return error.getClass().getSimpleName();
        }
        return truncate(message, 200);
    }

    private static String truncate(String value, int max) {
        if (value == null) {
            return null;
        }
        return value.length() <= max ? value : value.substring(0, max);
    }

    private static long elapsed(long started) {
        return (System.nanoTime() - started) / 1_000_000;
    }

    private record ApplyOutcome(int indexed, int patched, int deleted, List<DomainSyncReport.Failure> failures) {
    }
}
