package com.qiheng.erp.ai.capability.knowledge.domain;


import com.qiheng.erp.ai.agent.knowledge.context.DomainKnowledgeRuntime;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.qiheng.erp.ai.infrastructure.config.properties.AiDomainKnowledgeProperties;
import com.qiheng.erp.ai.infrastructure.persistence.entity.AiDomainChunk;
import com.qiheng.erp.ai.infrastructure.persistence.entity.AiDomainDocument;
import com.qiheng.erp.ai.infrastructure.persistence.mapper.AiDomainChunkMapper;
import com.qiheng.erp.ai.infrastructure.persistence.mapper.AiDomainDocumentMapper;
import com.qiheng.erp.search.domain.KnowledgeTextUtils;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.Collection;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.atomic.AtomicBoolean;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyBoolean;
import static org.mockito.ArgumentMatchers.anyCollection;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

class DomainKnowledgeServiceTest {

    private static final ObjectMapper MAPPER = new ObjectMapper();

    private AiDomainKnowledgeProperties properties() {
        return new AiDomainKnowledgeProperties(true, "ai_domain_knowledge",
                new AiDomainKnowledgeProperties.Embedding("qwen3-embedding:0.6b", 1024, 8,
                        "http://127.0.0.1:11434", 5000),
                new AiDomainKnowledgeProperties.Chunking("domain-v1", 2000, 512, 64, 2),
                new AiDomainKnowledgeProperties.Query(2, 1500, 512),
                new AiDomainKnowledgeProperties.Retrieval(15, 100, 5000),
                new AiDomainKnowledgeProperties.Fusion(5, 0.2, 0.3, 0.2, 0.3, 0.4, 0.60),
                new AiDomainKnowledgeProperties.Llm("qwen3.5:2b-erp-10k", 10240, false, 0,
                        "http://127.0.0.1:11434", 5000, 1024),
                new AiDomainKnowledgeProperties.Rerank(15, 8500, 1024, 716, 1),
                new AiDomainKnowledgeProperties.Parent(0.70, 400),
                new AiDomainKnowledgeProperties.Context(17000, 2000, 6000),
                new AiDomainKnowledgeProperties.Sync(300));
    }

    private final class Fixture {
        final AiDomainDocumentMapper documentMapper = mock(AiDomainDocumentMapper.class);
        final AiDomainChunkMapper chunkMapper = mock(AiDomainChunkMapper.class);
        final DomainQueryRewriter rewriter = mock(DomainQueryRewriter.class);
        final DomainRetrievalService retrieval = mock(DomainRetrievalService.class);
        final DomainKnowledgeService service;
        final Map<Long, AiDomainDocument> docs = new LinkedHashMap<>();
        final Map<Long, AiDomainChunk> rows = new LinkedHashMap<>();
        final AtomicBoolean dbDown = new AtomicBoolean(false);

        Fixture() throws Exception {
            when(chunkMapper.selectValidByIds(anyCollection())).thenAnswer(invocation -> {
                if (dbDown.get()) {
                    throw new IllegalStateException("db down");
                }
                @SuppressWarnings("unchecked")
                Collection<Long> ids = invocation.getArgument(0);
                List<AiDomainChunk> result = new ArrayList<>();
                for (Long id : ids) {
                    AiDomainChunk row = rows.get(id);
                    if (row != null) {
                        AiDomainDocument doc = docs.get(row.getDocumentId());
                        if (doc != null && doc.getStatus() != null && doc.getStatus() == 1
                                && doc.getDeleted() != null && doc.getDeleted() == 0
                                && "SUCCESS".equals(doc.getSyncStatus())) {
                            result.add(row);
                        }
                    }
                }
                return result;
            });
            when(documentMapper.selectAnyByIds(anyCollection())).thenAnswer(invocation -> {
                @SuppressWarnings("unchecked")
                Collection<Long> ids = invocation.getArgument(0);
                List<AiDomainDocument> result = new ArrayList<>();
                for (Long id : ids) {
                    if (docs.containsKey(id)) {
                        result.add(docs.get(id));
                    }
                }
                return result;
            });
            service = new DomainKnowledgeService(properties(), documentMapper, chunkMapper, rewriter, retrieval,
                    MAPPER);
        }

        void doc(long id, int version) {
            docs.put(id, new AiDomainDocument().setId(id).setVersion(version).setStatus(1).setDeleted(0)
                    .setSyncStatus("SUCCESS").setEmbeddingModel("qwen3-embedding:0.6b"));
        }

        void row(long id, long docId, Long parentId, boolean searchable, int tokenCount, String content,
                 String title, String path, int order) {
            rows.put(id, new AiDomainChunk().setId(id).setDocumentId(docId).setParentId(parentId).setTitle(title)
                    .setSectionPath(path).setContent(content).setContentHash(KnowledgeTextUtils.sha256(content))
                    .setTokenCount(tokenCount).setSearchable(searchable ? 1 : 0).setSortOrder(order));
        }
    }

    private DomainKnowledgeBlock stored(AiDomainChunk row, int documentVersion) {
        return new DomainKnowledgeBlock(row.getId(), row.getDocumentId(), documentVersion, row.getParentId(),
                row.getTitle(), row.getSectionPath(), row.getContent(), row.getContentHash(), row.getTokenCount(),
                row.getSortOrder(), row.getSearchable() == 1);
    }

    private DomainRetrievedCandidate candidate(AiDomainChunk row, double finalScore) {
        return new DomainRetrievedCandidate(row.getId(), row.getDocumentId(), row.getParentId(), row.getContent(),
                row.getContentHash(), "warehouse", "qwen3-embedding:0.6b", 0.8, 0.8, finalScore, List.of());
    }

    private DomainRetrievalResult retrieval(List<DomainRetrievedCandidate> passed, List<Long> rehitIds,
                                            List<DomainRetrievalTrace.HitTrace> rehitHits) {
        var route = new DomainRetrievalTrace.RouteTrace("RAW_BM25", false, null, 3, rehitHits);
        var trace = new DomainRetrievalTrace("user_turn", "问题", "改写", true, false, null, 0, 0,
                List.of(route), List.of(), List.of(), 0.6, rehitIds,
                passed.stream().map(DomainRetrievedCandidate::id).toList(), List.of(), "m", false, false, false,
                List.of(), 3, 5, 9);
        return new DomainRetrievalResult(passed, rehitIds,
                passed.stream().map(DomainRetrievedCandidate::id).toList(), trace, false, false, false, List.of());
    }

    private void decision(Fixture fixture, boolean needRetrieval) {
        var value = needRetrieval
                ? DomainQueryDecision.retrieve("改写问题", false, null, "m", 1)
                : DomainQueryDecision.noRetrieval("m", 1);
        when(fixture.rewriter.rewrite(anyString(), anyList(), anyList(), anyBoolean())).thenReturn(value);
    }

    @Test
    void sectionEightExampleUpgradesCoverageAndReplacesGroupWhileKeepingOtherHistory() throws Exception {
        var f = new Fixture();
        f.doc(1, 1);
        f.doc(2, 1);
        // 历史：201 完整父；401/402 属 202（各 300/250）；501 独立
        f.row(201, 1, null, false, 500, "父块201正文", "父201", "文档 > 父201", 1);
        f.row(401, 2, 202L, true, 300, "子块401", "原因401", "文档 > 主题202 > 原因401", 1);
        f.row(402, 2, 202L, true, 250, "子块402", "策略402", "文档 > 主题202 > 策略402", 2);
        f.row(501, 2, null, true, 200, "独立501", "独立501", "文档 > 独立501", 3);
        // 本轮：403 属 202（300），601 独立，701 低分未通过；202 父块 1100
        f.row(202, 2, null, false, 1100, "父块202完整正文", "主题202", "文档 > 主题202", 0);
        f.row(403, 2, 202L, true, 300, "子块403", "补充403", "文档 > 主题202 > 补充403", 4);
        f.row(601, 2, null, true, 180, "独立601", "独立601", "文档 > 独立601", 5);
        Map<Long, DomainKnowledgeBlock> existing = new LinkedHashMap<>();
        existing.put(201L, stored(f.rows.get(201L), 1));
        existing.put(401L, stored(f.rows.get(401L), 1));
        existing.put(402L, stored(f.rows.get(402L), 1));
        existing.put(501L, stored(f.rows.get(501L), 1));
        decision(f, true);
        when(f.retrieval.retrieveByVisibleRefs(any(), anyString(), anyString(), any(), anyInt(), anyInt())).thenReturn(
                retrieval(List.of(candidate(f.rows.get(403L), 0.8), candidate(f.rows.get(601L), 0.75)),
                        List.of(301L, 401L, 501L),
                        List.of(new DomainRetrievalTrace.HitTrace(301L, 1, 1.0, 2L, 201L,
                                KnowledgeTextUtils.sha256("新命中301")))));
        var result = f.service.prepareTurn("为什么积压", List.of(), existing, "user_turn", false);
        assertThat(result.domainContext().keySet()).containsExactly(202L, 601L, 201L, 501L);
        assertThat(DomainKnowledgeRuntime.from(result).blocks().get(202L).searchable()).isFalse();
        assertThat(DomainKnowledgeRuntime.from(result).blocks().get(202L).content()).isEqualTo("父块202完整正文");
        assertThat(result.domainContext()).doesNotContainKeys(401L, 402L, 403L);
        assertThat(result.trace().coverageByParent().get(202L)).isCloseTo(850.0 / 1100.0,
                org.assertj.core.data.Offset.offset(1e-9));
        assertThat(result.trace().addedIds()).containsExactly(601L);
        assertThat(result.trace().upgradedIds()).containsExactly(202L);
        assertThat(result.trace().rehitIds()).containsExactly(301L, 401L, 501L);
        assertThat(DomainKnowledgeRuntime.from(result).stateReplace()).isTrue();
        String rendered = DomainKnowledgeRuntime.from(result).rendered().text();
        assertThat(rendered).contains("父块202完整正文", "独立601", "父块201正文", "独立501")
                .doesNotContain("子块403", "子块401");
        // read_domain_knowledge 可按升级映射从子块 403 读取完整父 202
        var read = f.service.readBlocks(List.of(403L), result.domainContext(), DomainKnowledgeRuntime.from(result).references(), DomainKnowledgeRuntime.from(result).upgradedMappings());
        assertThat(read.error()).isNull();
        assertThat(read.blocks()).singleElement().extracting(DomainKnowledgeBlock::id).isEqualTo(202L);
        // 跨轮/恢复后无内存映射时，通过 MySQL parent_id 仍能把旧子块 ID 映射到会话完整父块。
        var readWithoutMapping = f.service.readBlocks(List.of(403L), result.domainContext(),
                Map.of(), Map.of());
        assertThat(readWithoutMapping.error()).isNull();
        assertThat(readWithoutMapping.blocks()).singleElement().extracting(DomainKnowledgeBlock::id)
                .isEqualTo(202L);
        var unrelated = f.service.readBlocks(List.of(9999L), result.domainContext(), DomainKnowledgeRuntime.from(result).references(), DomainKnowledgeRuntime.from(result).upgradedMappings());
        assertThat(unrelated.blocks()).isEmpty();
        assertThat(unrelated.invalidIds()).containsExactly(9999L);
        assertThat(unrelated.error()).contains("不在当前会话");
        assertThat(f.service.readBlocks(List.of(1L, 2L, 3L, 4L, 5L, 6L), result.domainContext(),
                Map.of(), Map.of()).error()).contains("最多");
        assertThat(f.service.readBlocks(List.of(1L, 1L), result.domainContext(), DomainKnowledgeRuntime.from(result).references(), DomainKnowledgeRuntime.from(result).upgradedMappings()).error())
                .contains("重复");
    }

    @Test
    void parentLoadFailureKeepsOldAndNewChildrenWithoutDroppingHistory() throws Exception {
        var f = new Fixture();
        f.doc(1, 1);
        f.doc(2, 1);
        f.row(201, 1, null, false, 500, "父块201正文", "父201", "文档 > 父201", 1);
        f.row(401, 2, 202L, true, 300, "子块401", "原因401", "文档 > 主题202 > 原因401", 1);
        f.row(402, 2, 202L, true, 250, "子块402", "策略402", "文档 > 主题202 > 策略402", 2);
        f.row(501, 2, null, true, 200, "独立501", "独立501", "文档 > 独立501", 3);
        f.row(403, 2, 202L, true, 300, "子块403", "补充403", "文档 > 主题202 > 补充403", 4);
        f.row(601, 2, null, true, 180, "独立601", "独立601", "文档 > 独立601", 5);
        // 不提供父块 202 行，模拟父加载失败
        Map<Long, DomainKnowledgeBlock> existing = new LinkedHashMap<>();
        existing.put(201L, stored(f.rows.get(201L), 1));
        existing.put(401L, stored(f.rows.get(401L), 1));
        existing.put(402L, stored(f.rows.get(402L), 1));
        existing.put(501L, stored(f.rows.get(501L), 1));
        decision(f, true);
        when(f.retrieval.retrieveByVisibleRefs(any(), anyString(), anyString(), any(), anyInt(), anyInt())).thenReturn(
                retrieval(List.of(candidate(f.rows.get(403L), 0.8), candidate(f.rows.get(601L), 0.75)),
                        List.of(401L, 501L), List.of()));
        var result = f.service.prepareTurn("问题", List.of(), existing, "user_turn", false);
        assertThat(result.domainContext().keySet()).containsExactlyInAnyOrder(201L, 401L, 402L, 403L, 501L, 601L);
        assertThat(result.trace().upgradedIds()).isEmpty();
        assertThat(result.trace().warnings()).anyMatch(warning -> warning.contains("停止升级"));
        assertThat(DomainKnowledgeRuntime.from(result).blocks().keySet()).containsAll(Set.of(401L, 402L, 403L, 501L, 601L));
    }

    @Test
    void coverageBoundaries699And70AndShortParentAndMultipleNewChildren() throws Exception {
        // 69.9%：不升级
        var f1 = new Fixture();
        f1.doc(1, 1);
        f1.row(202, 1, null, false, 1000, "父202", "主题", "文档 > 主题", 0);
        f1.row(401, 1, 202L, true, 698, "历史子块", "历史", "文档 > 主题 > 历史", 1);
        f1.row(402, 1, 202L, true, 1, "新子块", "新", "文档 > 主题 > 新", 2);
        decision(f1, true);
        when(f1.retrieval.retrieveByVisibleRefs(any(), anyString(), anyString(), any(), anyInt(), anyInt())).thenReturn(
                retrieval(List.of(candidate(f1.rows.get(402L), 0.8)), List.of(), List.of()));
        var noUpgrade = f1.service.prepareTurn("问题", List.of(), Map.of(401L, stored(f1.rows.get(401L), 1)),
                "user_turn", false);
        assertThat(noUpgrade.domainContext()).containsKeys(401L, 402L).doesNotContainKey(202L);
        assertThat(noUpgrade.trace().coverageByParent().get(202L)).isCloseTo(0.699,
                org.assertj.core.data.Offset.offset(1e-9));

        // 70%：升级
        var f2 = new Fixture();
        f2.doc(1, 1);
        f2.row(202, 1, null, false, 1000, "父202", "主题", "文档 > 主题", 0);
        f2.row(401, 1, 202L, true, 699, "历史子块", "历史", "文档 > 主题 > 历史", 1);
        f2.row(402, 1, 202L, true, 1, "新子块", "新", "文档 > 主题 > 新", 2);
        decision(f2, true);
        when(f2.retrieval.retrieveByVisibleRefs(any(), anyString(), anyString(), any(), anyInt(), anyInt())).thenReturn(
                retrieval(List.of(candidate(f2.rows.get(402L), 0.8)), List.of(), List.of()));
        var upgraded = f2.service.prepareTurn("问题", List.of(), Map.of(401L, stored(f2.rows.get(401L), 1)),
                "user_turn", false);
        assertThat(upgraded.domainContext()).containsOnlyKeys(202L);
        assertThat(upgraded.trace().coverageByParent().get(202L)).isEqualTo(0.70);

        // 短父块 ≤400：覆盖率不足仍升级
        var f3 = new Fixture();
        f3.doc(1, 1);
        f3.row(202, 1, null, false, 300, "短父块", "短父", "文档 > 短父", 0);
        f3.row(401, 1, 202L, true, 10, "历史子块", "历史", "文档 > 短父 > 历史", 1);
        f3.row(402, 1, 202L, true, 10, "新子块", "新", "文档 > 短父 > 新", 2);
        decision(f3, true);
        when(f3.retrieval.retrieveByVisibleRefs(any(), anyString(), anyString(), any(), anyInt(), anyInt())).thenReturn(
                retrieval(List.of(candidate(f3.rows.get(402L), 0.8)), List.of(), List.of()));
        var shortUpgrade = f3.service.prepareTurn("问题", List.of(), Map.of(401L, stored(f3.rows.get(401L), 1)),
                "user_turn", false);
        assertThat(shortUpgrade.domainContext()).containsOnlyKeys(202L);

        // 同父多个新块：一起计入覆盖率并一次性替换；多个父共祖先时各自升级互不影响
        var f4 = new Fixture();
        f4.doc(1, 1);
        f4.row(202, 1, null, false, 1000, "父202", "主题", "文档 > 主题", 0);
        f4.row(401, 1, 202L, true, 300, "历史子块401", "历史401", "文档 > 主题 > 历史401", 1);
        f4.row(403, 1, 202L, true, 300, "新子块403", "新403", "文档 > 主题 > 新403", 2);
        f4.row(404, 1, 202L, true, 300, "新子块404", "新404", "文档 > 主题 > 新404", 3);
        f4.row(203, 1, null, false, 300, "父203短父", "主题203", "文档 > 主题203", 4);
        f4.row(405, 1, 203L, true, 50, "新子块405", "新405", "文档 > 主题203 > 新405", 5);
        decision(f4, true);
        when(f4.retrieval.retrieveByVisibleRefs(any(), anyString(), anyString(), any(), anyInt(), anyInt())).thenReturn(
                retrieval(List.of(candidate(f4.rows.get(403L), 0.8), candidate(f4.rows.get(404L), 0.8),
                                candidate(f4.rows.get(405L), 0.8)),
                        List.of(), List.of()));
        var multi = f4.service.prepareTurn("问题", List.of(), Map.of(401L, stored(f4.rows.get(401L), 1)),
                "user_turn", false);
        assertThat(multi.domainContext()).containsOnlyKeys(202L, 203L);
        assertThat(multi.trace().coverageByParent().get(202L)).isCloseTo(0.90,
                org.assertj.core.data.Offset.offset(1e-9));
        assertThat(multi.trace().upgradedIds()).containsExactlyInAnyOrder(202L, 203L);
        assertThat(multi.trace().rehitIds()).isEmpty();
    }

    @Test
    void noNewKnowledgeExpiredVersionDatabaseUnavailableAndShortReadAreDegradedSafely() throws Exception {
        var f = new Fixture();
        f.doc(1, 1);
        f.row(501, 1, null, true, 200, "独立501", "独立501", "文档 > 独立501", 1);
        decision(f, true);
        when(f.retrieval.retrieveByVisibleRefs(any(), anyString(), anyString(), any(), anyInt(), anyInt())).thenReturn(
                retrieval(List.of(), List.of(501L), List.of(new DomainRetrievalTrace.HitTrace(501L, 1, 1.0, 1L,
                        null, KnowledgeTextUtils.sha256("独立501")))));
        var history = f.service.prepareTurn("重复问题", List.of(), Map.of(501L, stored(f.rows.get(501L), 1)),
                "user_turn", false);
        assertThat(history.domainContext()).containsOnlyKeys(501L);
        assertThat(DomainKnowledgeRuntime.from(history).notices()).contains("本轮未新增领域知识。");
        assertThat(DomainKnowledgeRuntime.from(history).rendered().text()).contains("本轮未新增领域知识");

        // 过期版本：复核剔除，不遮挡新内容
        var f2 = new Fixture();
        f2.doc(1, 2);
        f2.row(501, 1, null, true, 200, "独立501", "独立501", "文档 > 独立501", 1);
        decision(f2, false);
        when(f2.retrieval.retrieveByVisibleRefs(any(), anyString(), anyString(), any(), anyInt(), anyInt())).thenReturn(
                new DomainRetrievalResult(List.of(), List.of(), List.of(),
                        new DomainRetrievalTrace("user_turn", "查昨天销售额", null, false, false, null, 0, 0,
                                List.of(), List.of(), List.of(), 0.6, List.of(), List.of(), List.of(), "m",
                                false, false, false, List.of(), 0, 0, 1),
                        false, false, false, List.of()));
        var expired = f2.service.prepareTurn("查昨天销售额", List.of(), Map.of(501L, stored(f2.rows.get(501L), 1)),
                "user_turn", false);
        assertThat(expired.domainContext()).isEmpty();
        assertThat(expired.trace().warnings()).anyMatch(warning -> warning.contains("剔除"));

        // MySQL 不可用：禁用未核实内容，保留旧 checkpoint
        var f3 = new Fixture();
        f3.dbDown.set(true);
        decision(f3, false);
        var unavailable = f3.service.prepareTurn("查销售额", List.of(), Map.of(501L, stored(f.rows.get(501L), 1)),
                "user_turn", false);
        assertThat(DomainKnowledgeRuntime.from(unavailable).stateReplace()).isFalse();
        assertThat(unavailable.domainContext()).isEmpty();
        assertThat(DomainKnowledgeRuntime.from(unavailable).notices()).anyMatch(notice -> notice.contains("暂时无法核实"));
        var revalidate = f3.service.revalidateOnly(Map.of(501L, stored(f.rows.get(501L), 1)));
        assertThat(DomainKnowledgeRuntime.from(revalidate).stateReplace()).isFalse();

        // readBlocks 数据库异常返回可重试提示，不调用 ES/评分
        var f4 = new Fixture();
        f4.doc(1, 1);
        f4.row(501, 1, null, true, 200, "独立501", "独立501", "文档 > 独立501", 1);
        f4.dbDown.set(true);
        var readError = f4.service.readBlocks(List.of(501L), Map.of(501L, stored(f4.rows.get(501L), 1)),
                Map.of(), Map.of());
        assertThat(readError.blocks()).isEmpty();
        assertThat(readError.error()).contains("暂时无法核实");
    }

    @Test
    void toolReturnsOnlyChildAndAllowsLocalVersionCheckedReadWithoutPersisting() throws Exception {
        var f = new Fixture();
        f.doc(1, 1);
        f.row(202, 1, null, false, 300, "短父块", "父", "父", 0);
        f.row(402, 1, 202L, true, 10, "新子块", "新", "父 > 新", 2);
        decision(f, true);
        when(f.retrieval.retrieveByVisibleRefs(any(), anyString(), anyString(), any(), anyInt(), anyInt())).thenReturn(
                retrieval(List.of(candidate(f.rows.get(402L), 0.8)), List.of(401L), List.of()));
        var main = new DomainKnowledgeRuntime("MAIN", Map.of(), 17000);
        var result = f.service.searchForTool("查询", Set.of(401L));
        assertThat(result.resultBlocks()).extracting(DomainKnowledgeBlock::id).containsExactly(402L);
        main.recordUpgradeMapping(Map.of(402L, 202L));
        main.rememberToolResults(result.resultBlocks());
        assertThat(main.blocks()).isEmpty();
        assertThat(f.service.readBlocks(List.of(402L), Map.of(), main.references(), main.upgradedMappings()).blocks()).hasSize(1);
        var child = main.forAgent(DomainKnowledgeRuntime.AGENT_ANALYSIS);
        assertThat(f.service.readBlocks(List.of(402L), Map.of(), child.references(), child.upgradedMappings()).blocks()).isEmpty();
        f.doc(1, 2);
        assertThat(f.service.readBlocks(List.of(402L), Map.of(), main.references(), main.upgradedMappings()).blocks()).isEmpty();
    }

    @Test
    void trustedPromptReferenceReadsOmittedBlockWithoutEnteringAuthoritativeMap() throws Exception {
        var f = new Fixture();
        f.doc(1, 1);
        f.row(601, 1, null, true, 80, "提示块完整正文", "提示块", "文档 > 提示块", 1);
        DomainKnowledgeBlock omitted = stored(f.rows.get(601L), 1);
        var runtime = new DomainKnowledgeRuntime("MAIN", Map.of(), 17000);
        runtime.rememberToolResults(List.of(omitted));
        assertThat(runtime.blocks()).isEmpty();
        var read = f.service.readBlocks(List.of(601L), runtime.blocks(), runtime.references(),
                runtime.upgradedMappings());
        assertThat(read.error()).isNull();
        assertThat(read.blocks()).singleElement().extracting(DomainKnowledgeBlock::content)
                .isEqualTo("提示块完整正文");
        // 正文版本变化后，可信提示引用不能再读取旧正文
        f.doc(1, 2);
        var expired = f.service.readBlocks(List.of(601L), runtime.blocks(), runtime.references(),
                runtime.upgradedMappings());
        assertThat(expired.blocks()).isEmpty();
        assertThat(expired.invalidIds()).containsExactly(601L);
    }
}
