package com.qiheng.erp.ai.capability.knowledge.domain;

import com.qiheng.erp.ai.infrastructure.config.properties.AiDomainKnowledgeProperties;
import com.qiheng.erp.ai.infrastructure.persistence.entity.AiDomainChunk;
import com.qiheng.erp.ai.infrastructure.persistence.entity.AiDomainDocument;
import com.qiheng.erp.ai.infrastructure.persistence.mapper.AiDomainChunkMapper;
import com.qiheng.erp.ai.infrastructure.persistence.mapper.AiDomainDocumentMapper;
import com.qiheng.erp.ai.shared.text.TokenEstimator;
import com.qiheng.erp.search.domain.ChunkingOptions;
import com.qiheng.erp.search.domain.DocumentSection;
import com.qiheng.erp.search.domain.HierarchicalChunker;
import com.qiheng.erp.search.domain.KnowledgeChunk;
import com.qiheng.erp.search.domain.KnowledgeTextUtils;
import com.qiheng.erp.search.domain.MarkdownStructureParser;
import org.redisson.api.RLock;
import org.redisson.api.RedissonClient;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.locks.ReentrantLock;
import java.util.function.Supplier;

/**
 * 领域知识文档导入、同步、启停、逻辑删除和失败重试入口。
 *
 * <p>以 source_key 取得文档级互斥（优先 Redisson 分布式锁），事务内只做 MySQL 版本与块差异，
 * 不等待 Ollama 和 ES；事务提交后再向量化、写 ES、刷新对账并写回 SUCCESS/FAILED。
 * 启动不自动扫描目录或导入数据。</p>
 */
public final class DomainDocumentService {

    private static final Logger log = LoggerFactory.getLogger(DomainDocumentService.class);
    private static final int MAX_SOURCE_KEY = 160;
    private static final int MAX_TITLE = 255;
    private static final int MAX_DOMAIN = 48;

    private final AiDomainKnowledgeProperties properties;
    private final AiDomainDocumentMapper documentMapper;
    private final AiDomainChunkMapper chunkMapper;
    private final DomainIndexService indexService;
    private final RedissonClient redisson;
    private final TransactionTemplate transactionTemplate;
    private final MarkdownStructureParser parser = new MarkdownStructureParser();
    private final HierarchicalChunker chunker = new HierarchicalChunker();
    private final Map<String, ReentrantLock> localLocks = new ConcurrentHashMap<>();

    public DomainDocumentService(AiDomainKnowledgeProperties properties, AiDomainDocumentMapper documentMapper,
                                 AiDomainChunkMapper chunkMapper, DomainIndexService indexService,
                                 ObjectProvider<RedissonClient> redissonProvider,
                                 PlatformTransactionManager transactionManager) {
        this.properties = properties;
        this.documentMapper = documentMapper;
        this.chunkMapper = chunkMapper;
        this.indexService = indexService;
        this.redisson = redissonProvider == null ? null : redissonProvider.getIfAvailable();
        this.transactionTemplate = transactionManager == null ? null : new TransactionTemplate(transactionManager);
    }

    /**
     * 导入或更新一篇领域知识文档。
     *
     * @param input 文档来源标识、标题、分类与完整 Markdown
     * @return 导入与同步结果
     */
    public DomainImportResult importDocument(DomainDocumentInput input) {
        validateInput(input);
        String content = MarkdownStructureParser.normalize(input.content());
        String hash = KnowledgeTextUtils.sha256(content);
        String sourceKey = input.sourceKey().trim();
        long started = System.nanoTime();
        return withLock(sourceKey, () -> {
            try {
                AiDomainDocument existing = documentMapper.selectBySourceKey(sourceKey);
                if (existing != null && canSkip(existing, input, content, hash)) {
                    return new DomainImportResult(existing.getId(), sourceKey, existing.getVersion(), true, true,
                            null, DomainSyncReport.skipped("import", existing.getId(), sourceKey,
                            existing.getVersion(), elapsed(started)));
                }
                List<KnowledgeChunk> newChunks = chunk(input, content);
                validateChunks(newChunks);
                Prepared prepared;
                if (existing == null) {
                    prepared = createNew(input, content, hash, sourceKey, newChunks);
                } else {
                    prepared = updateExisting(existing, input, content, hash, sourceKey, newChunks);
                }
                if (prepared.error() != null) {
                    return new DomainImportResult(prepared.documentId(), sourceKey, prepared.version(), false, false,
                            prepared.error(), null);
                }
                DomainSyncReport sync = indexService.syncDocument(prepared.documentId(), prepared.version());
                return new DomainImportResult(prepared.documentId(), sourceKey, prepared.version(), false,
                        sync.success(), sync.error(), sync);
            } catch (RuntimeException error) {
                log.warn("领域文档导入失败 sourceKey={} errorType={}", sourceKey,
                        error.getClass().getSimpleName());
                return new DomainImportResult(null, sourceKey, null, false, false, safeMessage(error), null);
            }
        });
    }

    /** 批量按文档串行导入，每篇独立事务和锁，不跨文档大事务。 */
    public List<DomainImportResult> importBatch(List<DomainDocumentInput> inputs) {
        if (inputs == null || inputs.isEmpty()) {
            return List.of();
        }
        List<DomainImportResult> results = new ArrayList<>(inputs.size());
        for (DomainDocumentInput input : inputs) {
            results.add(importDocument(input));
        }
        return List.copyOf(results);
    }

    /** 启用或停用文档；停用会提升版本并在事务后清空 ES 全部块。 */
    public DomainImportResult setEnabled(String sourceKey, boolean enabled) {
        return changeState(sourceKey, enabled ? 1 : 0, 0);
    }

    /** 逻辑删除文档并清空 ES 块；不物理删除 MySQL 正文，便于排查与人工恢复。 */
    public DomainImportResult deleteDocument(String sourceKey) {
        return changeState(sourceKey, 0, 1);
    }

    private DomainImportResult changeState(String sourceKey, int status, int deleted) {
        if (sourceKey == null || sourceKey.isBlank()) {
            throw new IllegalArgumentException("source_key 不能为空");
        }
        String key = sourceKey.trim();
        long started = System.nanoTime();
        return withLock(key, () -> {
            AiDomainDocument existing = documentMapper.selectBySourceKey(key);
            if (existing == null) {
                return new DomainImportResult(null, key, null, false, false, "文档不存在：" + key, null);
            }
            if (existing.getStatus() != null && existing.getStatus() == status
                    && existing.getDeleted() != null && existing.getDeleted() == deleted
                    && "SUCCESS".equals(existing.getSyncStatus())) {
                return new DomainImportResult(existing.getId(), key, existing.getVersion(), true, true, null,
                        DomainSyncReport.skipped("state", existing.getId(), key, existing.getVersion(),
                                elapsed(started)));
            }
            int expectedVersion = existing.getVersion();
            Integer newVersion = inTransaction(() -> {
                int updated = documentMapper.updateStatusAndBumpVersion(existing.getId(), status, deleted,
                        expectedVersion);
                if (updated == 0) {
                    return null;
                }
                AiDomainDocument fresh = documentMapper.selectAnyById(existing.getId());
                return fresh == null ? null : fresh.getVersion();
            });
            if (newVersion == null) {
                return new DomainImportResult(existing.getId(), key, existing.getVersion(), false, false,
                        "文档版本冲突，状态未更新", null);
            }
            DomainSyncReport sync = indexService.syncDocument(existing.getId(), newVersion);
            return new DomainImportResult(existing.getId(), key, newVersion, false, sync.success(), sync.error(),
                    sync);
        });
    }

    /**
     * 重试 FAILED 与超时 PENDING 文档，包括已停用/删除文档；从 MySQL 与 ES 两端重新算差集。
     *
     * @param limit 本次最多处理文档数
     * @return 每篇文档同步结果
     */
    public List<DomainSyncReport> retryFailed(int limit) {
        if (limit < 1 || limit > 1000) {
            throw new IllegalArgumentException("重试数量必须在 1-1000 之间");
        }
        LocalDateTime staleBefore = LocalDateTime.now()
                .minusSeconds(properties.sync().pendingTimeoutSeconds());
        List<AiDomainDocument> candidates = documentMapper.selectRetryCandidates(staleBefore, limit);
        List<DomainSyncReport> reports = new ArrayList<>(candidates.size());
        for (AiDomainDocument candidate : candidates) {
            if (candidate.getSourceKey() == null || candidate.getVersion() == null) {
                continue;
            }
            DomainSyncReport report = withLock(candidate.getSourceKey(), () -> {
                AiDomainDocument current = documentMapper.selectBySourceKey(candidate.getSourceKey());
                if (current == null || current.getDeleted() != null && current.getDeleted() == 1
                        && current.getSyncStatus() != null && "SUCCESS".equals(current.getSyncStatus())
                        && !hasAnyChunk(current.getId())) {
                    return null;
                }
                if (current == null) {
                    return DomainSyncReport.failed("retry", candidate.getId(), candidate.getSourceKey(),
                            candidate.getVersion(), "重试时文档不存在", 0);
                }
                return indexService.syncDocument(current.getId(), current.getVersion());
            });
            if (report != null) {
                reports.add(report);
            }
        }
        return List.copyOf(reports);
    }

    private boolean hasAnyChunk(long documentId) {
        return !chunkMapper.selectByDocumentId(documentId).isEmpty();
    }

    /** 只读对账全部文档，不写 MySQL、ES 或状态。 */
    public List<DomainReconcileReport> reconcileReadOnly() {
        return indexService.reconcileAll();
    }

    /** 显式初始化索引别名，不在启动时自动调用。 */
    public DomainSyncReport initializeIndex() {
        return indexService.initializeAlias();
    }

    private Prepared createNew(DomainDocumentInput input, String content, String hash, String sourceKey,
                               List<KnowledgeChunk> newChunks) {
        DomainChunkDiff.Plan plan = DomainChunkDiff.diff(List.of(), newChunks);
        Long documentId = inTransaction(() -> {
            AiDomainDocument document = new AiDomainDocument()
                    .setSourceKey(sourceKey).setTitle(input.title().trim()).setDomain(input.domain().trim())
                    .setContent(content).setContentHash(hash).setEmbeddingModel(properties.embedding().model())
                    .setChunkPolicy(properties.chunking().policy()).setStatus(1).setDeleted(0);
            documentMapper.insertDocument(document);
            if (document.getId() == null) {
                throw new IllegalStateException("创建领域文档未返回主键");
            }
            applyPlan(document.getId(), plan, true);
            return document.getId();
        });
        return new Prepared(documentId, 1, null);
    }

    private Prepared updateExisting(AiDomainDocument existing, DomainDocumentInput input, String content,
                                    String hash, String sourceKey, List<KnowledgeChunk> newChunks) {
        int expectedVersion = existing.getVersion();
        DomainChunkDiff.Plan plan = DomainChunkDiff.diff(chunkMapper.selectByDocumentId(existing.getId()),
                newChunks);
        Integer newVersion = inTransaction(() -> {
            int updated = documentMapper.updateContentAndBumpVersion(existing.getId(), input.title().trim(),
                    input.domain().trim(), content, hash, properties.embedding().model(),
                    properties.chunking().policy(), 1, 0, expectedVersion);
            if (updated == 0) {
                return null;
            }
            applyPlan(existing.getId(), plan, false);
            AiDomainDocument fresh = documentMapper.selectAnyById(existing.getId());
            return fresh == null ? null : fresh.getVersion();
        });
        if (newVersion == null) {
            return new Prepared(existing.getId(), expectedVersion, "文档版本已被抢先更新，本次未写入");
        }
        return new Prepared(existing.getId(), newVersion, null);
    }

    private void applyPlan(long documentId, DomainChunkDiff.Plan plan, boolean creating) {
        Map<String, Long> parentIds = new HashMap<>();
        for (DomainChunkDiff.Matched matched : plan.matchedParents()) {
            long id = matched.oldChunk().getId();
            parentIds.put(matched.newChunk().clientKey(), id);
            updateChunkMetadata(documentId, id, null, matched.newChunk());
        }
        for (KnowledgeChunk chunk : plan.newParents()) {
            AiDomainChunk row = toRow(documentId, null, chunk);
            chunkMapper.insertChunk(row);
            if (row.getId() == null) {
                throw new IllegalStateException("创建父块未返回主键");
            }
            parentIds.put(chunk.clientKey(), row.getId());
        }
        for (DomainChunkDiff.Matched matched : plan.matchedSearchable()) {
            KnowledgeChunk chunk = matched.newChunk();
            Long parentId = resolveParentId(chunk, parentIds);
            updateChunkMetadata(documentId, matched.oldChunk().getId(), parentId, chunk);
        }
        for (KnowledgeChunk chunk : plan.newSearchable()) {
            Long parentId = resolveParentId(chunk, parentIds);
            AiDomainChunk row = toRow(documentId, parentId, chunk);
            chunkMapper.insertChunk(row);
            if (row.getId() == null) {
                throw new IllegalStateException("创建检索块未返回主键");
            }
        }
        if (!plan.deleteIds().isEmpty()) {
            chunkMapper.deleteByDocumentAndIds(documentId, plan.deleteIds());
        }
        if (creating && plan.deleteIds().size() > 0) {
            throw new IllegalStateException("新建文档不应存在待删除旧块");
        }
    }

    private Long resolveParentId(KnowledgeChunk chunk, Map<String, Long> parentIds) {
        if (chunk.parentKey() == null) {
            return null;
        }
        Long parentId = parentIds.get(chunk.parentKey());
        if (parentId == null) {
            throw new IllegalStateException("子块引用了不存在的父块：" + chunk.parentKey());
        }
        return parentId;
    }

    private void updateChunkMetadata(long documentId, long id, Long parentId, KnowledgeChunk chunk) {
        int updated = chunkMapper.updateChunkMetadata(id, documentId, parentId, chunk.title(),
                chunk.sectionPath(), chunk.tokenCount(), chunk.sortOrder());
        if (updated == 0) {
            throw new IllegalStateException("更新领域块元数据失败 id=" + id);
        }
    }

    private AiDomainChunk toRow(long documentId, Long parentId, KnowledgeChunk chunk) {
        return new AiDomainChunk().setDocumentId(documentId).setParentId(parentId).setTitle(chunk.title())
                .setSectionPath(chunk.sectionPath()).setContent(chunk.content())
                .setContentHash(chunk.contentHash()).setTokenCount(chunk.tokenCount())
                .setSearchable(chunk.searchable() ? 1 : 0).setSortOrder(chunk.sortOrder());
    }

    private List<KnowledgeChunk> chunk(DomainDocumentInput input, String content) {
        DocumentSection root = parser.parse(content);
        AiDomainKnowledgeProperties.Chunking chunking = properties.chunking();
        ChunkingOptions options = new ChunkingOptions(chunking.policy(), chunking.parentMaxTokens(),
                chunking.childMaxTokens(), chunking.childMaxTokens(), chunking.overlapMaxTokens(),
                chunking.semanticWindowSize(), 0.80);
        List<KnowledgeChunk> chunks = chunker.chunk(root, options, TokenEstimator::estimate);
        if (chunks.isEmpty()) {
            throw new IllegalArgumentException("文档没有可索引正文：" + input.sourceKey());
        }
        return chunks;
    }

    /** 校验父键存在、无嵌套父块、无环、无孤儿，并确认顺序号从 1 严格递增。 */
    private void validateChunks(List<KnowledgeChunk> chunks) {
        Map<String, KnowledgeChunk> byKey = new LinkedHashMap<>();
        for (KnowledgeChunk chunk : chunks) {
            if (byKey.put(chunk.clientKey(), chunk) != null) {
                throw new IllegalStateException("临时块键重复：" + chunk.clientKey());
            }
        }
        Set<String> seen = new LinkedHashSet<>();
        int expectedOrder = 1;
        for (KnowledgeChunk chunk : chunks) {
            if (chunk.sortOrder() != expectedOrder++) {
                throw new IllegalStateException("块顺序号必须从 1 连续递增");
            }
            if (!chunk.searchable()) {
                if (chunk.parentKey() != null) {
                    throw new IllegalStateException("禁止嵌套父块：" + chunk.clientKey());
                }
                seen.add(chunk.clientKey());
                continue;
            }
            if (chunk.parentKey() != null) {
                KnowledgeChunk parent = byKey.get(chunk.parentKey());
                if (parent == null) {
                    throw new IllegalStateException("存在孤儿检索块：" + chunk.clientKey());
                }
                if (parent.searchable()) {
                    throw new IllegalStateException("检索块父引用必须是不可检索父块");
                }
                if (!seen.contains(parent.clientKey())) {
                    throw new IllegalStateException("父块必须排在子块之前");
                }
            }
            seen.add(chunk.clientKey());
        }
    }

    private boolean canSkip(AiDomainDocument existing, DomainDocumentInput input, String content, String hash) {
        return "SUCCESS".equals(existing.getSyncStatus())
                && existing.getStatus() != null && existing.getStatus() == 1
                && existing.getDeleted() != null && existing.getDeleted() == 0
                && Objects.equals(existing.getContentHash(), hash)
                && Objects.equals(existing.getTitle(), input.title().trim())
                && Objects.equals(existing.getDomain(), input.domain().trim())
                && Objects.equals(existing.getEmbeddingModel(), properties.embedding().model())
                && Objects.equals(existing.getChunkPolicy(), properties.chunking().policy())
                && Objects.equals(existing.getContent(), content);
    }

    private void validateInput(DomainDocumentInput input) {
        if (input == null) {
            throw new IllegalArgumentException("导入文档不能为空");
        }
        if (input.sourceKey() == null || input.sourceKey().isBlank()
                || input.sourceKey().trim().length() > MAX_SOURCE_KEY) {
            throw new IllegalArgumentException("source_key 必须非空且不超过 160 字符");
        }
        String sourceKey = input.sourceKey().trim();
        if (sourceKey.contains("/") || sourceKey.contains("\\") || sourceKey.contains("..")) {
            throw new IllegalArgumentException("source_key 必须是稳定文件名标识，不能包含路径");
        }
        if (input.title() == null || input.title().isBlank()
                || input.title().trim().length() > MAX_TITLE) {
            throw new IllegalArgumentException("title 必须非空且不超过 255 字符");
        }
        if (input.domain() == null || input.domain().isBlank()
                || input.domain().trim().length() > MAX_DOMAIN) {
            throw new IllegalArgumentException("domain 必须非空且不超过 48 字符");
        }
        if (input.content() == null || input.content().isBlank()) {
            throw new IllegalArgumentException("文档正文不能为空");
        }
    }

    private <T> T inTransaction(Supplier<T> action) {
        if (transactionTemplate == null) {
            return action.get();
        }
        return transactionTemplate.execute(status -> action.get());
    }

    private <T> T withLock(String sourceKey, Supplier<T> action) {
        if (redisson != null) {
            RLock lock = redisson.getLock("erp:ai:domain:source:" + sourceKey);
            lock.lock();
            try {
                return action.get();
            } finally {
                if (lock.isHeldByCurrentThread()) {
                    lock.unlock();
                }
            }
        }
        ReentrantLock lock = localLocks.computeIfAbsent(sourceKey, ignored -> new ReentrantLock());
        lock.lock();
        try {
            return action.get();
        } finally {
            lock.unlock();
        }
    }

    private static String safeMessage(Throwable error) {
        String message = error.getMessage();
        if (message == null || message.isBlank()) {
            return error.getClass().getSimpleName();
        }
        return message.length() > 1000 ? message.substring(0, 1000) : message;
    }

    private static long elapsed(long started) {
        return (System.nanoTime() - started) / 1_000_000;
    }

    /** 导入输入：source_key 稳定标识、标题、分类与完整 Markdown 正文。 */
    public record DomainDocumentInput(String sourceKey, String title, String domain, String content) {
    }

    /** 导入结果与同步报告。 */
    public record DomainImportResult(Long documentId, String sourceKey, Integer version, boolean skipped,
                                     boolean success, String error, DomainSyncReport syncReport) {
    }

    private record Prepared(Long documentId, Integer version, String error) {
    }
}
