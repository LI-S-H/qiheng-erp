package com.qiheng.erp.ai.capability.knowledge.domain;

import com.qiheng.erp.ai.infrastructure.persistence.entity.AiDomainChunk;
import com.qiheng.erp.search.domain.KnowledgeChunk;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.Deque;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * 按文档比较旧块与新切块，输出保留 ID、新增和删除计划。
 *
 * <p>Hash 按父块与可检索块分组，以多重集合一对一消费；同正文优先同章节路径，剩余按稳定顺序匹配。
 * 不跨文档偷用 ID，父块永不被匹配为可检索块。</p>
 */
public final class DomainChunkDiff {

    private DomainChunkDiff() {
    }

    /**
     * 计算文档级差异。
     *
     * @param oldChunks 当前 MySQL 中的旧块
     * @param newChunks 重新切分得到的临时块
     * @return 保留、新增、删除计划
     */
    public static Plan diff(List<AiDomainChunk> oldChunks, List<KnowledgeChunk> newChunks) {
        List<AiDomainChunk> oldParents = new ArrayList<>();
        List<AiDomainChunk> oldSearchable = new ArrayList<>();
        if (oldChunks != null) {
            for (AiDomainChunk chunk : oldChunks) {
                if (chunk == null || chunk.getId() == null) {
                    continue;
                }
                if (chunk.getSearchable() != null && chunk.getSearchable() == 0) {
                    oldParents.add(chunk);
                } else {
                    oldSearchable.add(chunk);
                }
            }
        }
        Comparator<AiDomainChunk> oldOrder = Comparator
                .comparing((AiDomainChunk chunk) -> chunk.getSortOrder() == null ? Integer.MAX_VALUE
                        : chunk.getSortOrder())
                .thenComparing(AiDomainChunk::getId);
        oldParents.sort(oldOrder);
        oldSearchable.sort(oldOrder);

        Map<String, Deque<AiDomainChunk>> parentByHash = group(oldParents);
        Map<String, Deque<AiDomainChunk>> searchableByHash = group(oldSearchable);

        List<KnowledgeChunk> newParents = new ArrayList<>();
        List<KnowledgeChunk> newSearchable = new ArrayList<>();
        List<Matched> matchedParents = new ArrayList<>();
        List<Matched> matchedSearchable = new ArrayList<>();
        Set<Long> keptIds = new LinkedHashSet<>();

        List<KnowledgeChunk> orderedNew = new ArrayList<>(newChunks == null ? List.of() : newChunks);
        orderedNew.sort(Comparator.comparingInt(KnowledgeChunk::sortOrder));
        for (KnowledgeChunk chunk : orderedNew) {
            if (chunk == null) {
                continue;
            }
            if (!chunk.searchable()) {
                if (chunk.parentKey() != null) {
                    throw new IllegalArgumentException("禁止嵌套父块：" + chunk.clientKey());
                }
                AiDomainChunk old = consume(parentByHash, chunk.contentHash(), chunk.sectionPath());
                if (old != null) {
                    keptIds.add(old.getId());
                    matchedParents.add(new Matched(old, chunk));
                } else {
                    newParents.add(chunk);
                }
            } else {
                AiDomainChunk old = consume(searchableByHash, chunk.contentHash(), chunk.sectionPath());
                if (old != null) {
                    keptIds.add(old.getId());
                    matchedSearchable.add(new Matched(old, chunk));
                } else {
                    newSearchable.add(chunk);
                }
            }
        }
        List<Long> deletedIds = new ArrayList<>();
        for (AiDomainChunk chunk : oldParents) {
            if (!keptIds.contains(chunk.getId())) {
                deletedIds.add(chunk.getId());
            }
        }
        for (AiDomainChunk chunk : oldSearchable) {
            if (!keptIds.contains(chunk.getId())) {
                deletedIds.add(chunk.getId());
            }
        }
        return new Plan(List.copyOf(matchedParents), List.copyOf(matchedSearchable), List.copyOf(newParents),
                List.copyOf(newSearchable), List.copyOf(deletedIds));
    }

    private static Map<String, Deque<AiDomainChunk>> group(List<AiDomainChunk> chunks) {
        Map<String, Deque<AiDomainChunk>> grouped = new LinkedHashMap<>();
        for (AiDomainChunk chunk : chunks) {
            grouped.computeIfAbsent(chunk.getContentHash(), ignored -> new ArrayDeque<>()).addLast(chunk);
        }
        return grouped;
    }

    private static AiDomainChunk consume(Map<String, Deque<AiDomainChunk>> grouped, String hash, String path) {
        Deque<AiDomainChunk> candidates = grouped.get(hash);
        if (candidates == null || candidates.isEmpty()) {
            return null;
        }
        for (AiDomainChunk candidate : candidates) {
            if (path != null && path.equals(candidate.getSectionPath())) {
                candidates.remove(candidate);
                return candidate;
            }
        }
        AiDomainChunk first = candidates.removeFirst();
        return first;
    }

    /** 一对保留 ID 的旧块与新块。 */
    public record Matched(AiDomainChunk oldChunk, KnowledgeChunk newChunk) {
    }

    /** 文档级差异计划。 */
    public record Plan(List<Matched> matchedParents, List<Matched> matchedSearchable,
                       List<KnowledgeChunk> newParents, List<KnowledgeChunk> newSearchable,
                       List<Long> deleteIds) {

        public Plan {
            matchedParents = matchedParents == null ? List.of() : List.copyOf(matchedParents);
            matchedSearchable = matchedSearchable == null ? List.of() : List.copyOf(matchedSearchable);
            newParents = newParents == null ? List.of() : List.copyOf(newParents);
            newSearchable = newSearchable == null ? List.of() : List.copyOf(newSearchable);
            deleteIds = deleteIds == null ? List.of() : List.copyOf(deleteIds);
        }

        public boolean hasChanges() {
            return !matchedParents.isEmpty() || !matchedSearchable.isEmpty() || !newParents.isEmpty()
                    || !newSearchable.isEmpty() || !deleteIds.isEmpty();
        }
    }
}
