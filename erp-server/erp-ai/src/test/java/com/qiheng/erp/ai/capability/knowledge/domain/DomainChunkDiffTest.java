package com.qiheng.erp.ai.capability.knowledge.domain;

import com.qiheng.erp.ai.infrastructure.persistence.entity.AiDomainChunk;
import com.qiheng.erp.search.domain.KnowledgeChunk;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

class DomainChunkDiffTest {

    private static AiDomainChunk old(long id, Long parentId, String hash, String path, boolean searchable,
                                     int order) {
        return new AiDomainChunk().setId(id).setDocumentId(1L).setParentId(parentId).setTitle("旧标题")
                .setSectionPath(path).setContent("内容" + id).setContentHash(hash).setTokenCount(1)
                .setSearchable(searchable ? 1 : 0).setSortOrder(order);
    }

    private static KnowledgeChunk newChunk(String key, String parentKey, String content, String path,
                                           boolean searchable, int order) {
        return new KnowledgeChunk(key, parentKey, "标题", path, content, 1, searchable, order);
    }

    private static String hash(String content) {
        return com.qiheng.erp.search.domain.KnowledgeTextUtils.sha256(content);
    }

    @Test
    void preservesIdsForSameHashAndPrefersSamePathAndHandlesMultisetDuplicates() {
        String shared = "同一正文";
        List<AiDomainChunk> old = List.of(
                old(10, null, hash(shared), "A > X", true, 1),
                old(11, null, hash(shared), "B > X", true, 2),
                old(12, null, hash(shared), "A > X", true, 3));
        List<KnowledgeChunk> fresh = List.of(
                newChunk("n1", null, shared, "B > X", true, 1),
                newChunk("n2", null, shared, "A > X", true, 2),
                newChunk("n3", null, shared, "A > X", true, 3));
        DomainChunkDiff.Plan plan = DomainChunkDiff.diff(old, fresh);
        assertThat(plan.newSearchable()).isEmpty();
        assertThat(plan.deleteIds()).isEmpty();
        assertThat(plan.matchedSearchable()).hasSize(3);
        assertThat(plan.matchedSearchable().get(0).oldChunk().getId()).isEqualTo(11);
        assertThat(plan.matchedSearchable().get(1).oldChunk().getId()).isEqualTo(10);
        assertThat(plan.matchedSearchable().get(2).oldChunk().getId()).isEqualTo(12);
    }

    @Test
    void parentAndSearchableGroupsNeverCrossMatchAndParentChangeMovesChildId() {
        String parentContent = "完整父块内容";
        String childContent = "保留的子块";
        List<AiDomainChunk> old = List.of(
                old(201, null, hash(parentContent), "文档 > 主题", false, 1),
                old(301, 201L, hash(childContent), "文档 > 主题 > 原因", true, 2));
        List<KnowledgeChunk> fresh = List.of(
                newChunk("p-new", null, "新的父块内容", "文档 > 主题", false, 1),
                newChunk("c-keep", "p-new", childContent, "文档 > 主题 > 原因", true, 2));
        DomainChunkDiff.Plan plan = DomainChunkDiff.diff(old, fresh);
        assertThat(plan.deleteIds()).containsExactly(201L);
        assertThat(plan.newParents()).hasSize(1);
        assertThat(plan.matchedSearchable()).singleElement().satisfies(matched -> {
            assertThat(matched.oldChunk().getId()).isEqualTo(301L);
            assertThat(matched.newChunk().parentKey()).isEqualTo("p-new");
        });
    }

    @Test
    void deletesOnlyUnmatchedOldAndDoesNotMatchParentToSearchable() {
        String content = "相同正文但在旧数据是父块";
        List<AiDomainChunk> old = List.of(old(1, null, hash(content), "P", false, 1),
                old(2, null, "hash-extra", "Q", true, 2));
        List<KnowledgeChunk> fresh = List.of(newChunk("n", null, content, "P", true, 1));
        DomainChunkDiff.Plan plan = DomainChunkDiff.diff(old, fresh);
        assertThat(plan.newSearchable()).hasSize(1);
        assertThat(plan.deleteIds()).containsExactlyInAnyOrder(1L, 2L);
        assertThat(plan.matchedSearchable()).isEmpty();
    }
}
