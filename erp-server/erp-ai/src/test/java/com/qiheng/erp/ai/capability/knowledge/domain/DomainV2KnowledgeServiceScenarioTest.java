package com.qiheng.erp.ai.capability.knowledge.domain;






import com.qiheng.erp.ai.agent.knowledge.tool.ReadDomainKnowledgeTool;
import com.qiheng.erp.ai.agent.knowledge.tool.SearchDomainKnowledgeTool;
import com.qiheng.erp.ai.agent.knowledge.hook.DomainStateHook;
import com.qiheng.erp.ai.agent.knowledge.interceptor.DomainKnowledgeInterceptor;
import com.qiheng.erp.ai.agent.knowledge.context.DomainKnowledgeRuntime;
import com.alibaba.cloud.ai.graph.RunnableConfig;
import com.alibaba.cloud.ai.graph.agent.ReactAgent;
import com.alibaba.cloud.ai.graph.agent.tools.ToolContextConstants;
import com.alibaba.cloud.ai.graph.checkpoint.savers.MemorySaver;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.qiheng.erp.ai.agent.analysis.AnalysisAgentService;
import com.qiheng.erp.ai.agent.analysis.AnalysisCommand;
import com.qiheng.erp.ai.agent.analysis.AnalysisResult;
import com.qiheng.erp.ai.agent.analysis.AnalysisTool;
import com.qiheng.erp.ai.agent.runtime.interceptor.TrustedToolContextInterceptor;
import com.qiheng.erp.ai.infrastructure.config.properties.AiDomainKnowledgeProperties;
import com.qiheng.erp.ai.infrastructure.persistence.entity.AiDomainChunk;
import com.qiheng.erp.ai.infrastructure.persistence.entity.AiDomainDocument;
import com.qiheng.erp.ai.infrastructure.persistence.mapper.AiDomainChunkMapper;
import com.qiheng.erp.ai.infrastructure.persistence.mapper.AiDomainDocumentMapper;
import com.qiheng.erp.ai.shared.context.AgentToolContext;
import com.qiheng.erp.ai.shared.text.TokenEstimator;
import com.qiheng.erp.search.domain.KnowledgeTextUtils;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.ai.chat.messages.AssistantMessage;
import org.springframework.ai.chat.messages.Message;
import org.springframework.ai.chat.messages.ToolResponseMessage;
import org.springframework.ai.chat.model.ChatModel;
import org.springframework.ai.chat.model.ChatResponse;
import org.springframework.ai.chat.model.Generation;
import org.springframework.ai.chat.model.ToolContext;
import org.springframework.ai.chat.prompt.Prompt;
import reactor.core.publisher.Flux;

import java.time.Duration;
import java.util.ArrayList;
import java.util.Collection;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyBoolean;
import static org.mockito.ArgumentMatchers.anyCollection;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/** S02、S05、S06、S08、S11（历史保留）领域服务、工具预算与失败恢复补充场景。 */
class DomainV2KnowledgeServiceScenarioTest {

    private static final ObjectMapper MAPPER = new ObjectMapper();

    private AiDomainKnowledgeProperties properties() {
        return properties(new AiDomainKnowledgeProperties.Context(17000, 2000, 6000));
    }

    private AiDomainKnowledgeProperties properties(AiDomainKnowledgeProperties.Context context) {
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
                new AiDomainKnowledgeProperties.Parent(0.70, 400), context,
                new AiDomainKnowledgeProperties.Sync(300));
    }

    private final class Fixture {
        final AiDomainKnowledgeProperties properties;
        final AiDomainDocumentMapper documentMapper = mock(AiDomainDocumentMapper.class);
        final AiDomainChunkMapper chunkMapper = mock(AiDomainChunkMapper.class);
        final DomainQueryRewriter rewriter = mock(DomainQueryRewriter.class);
        final DomainRetrievalService retrieval = mock(DomainRetrievalService.class);
        final DomainKnowledgeService service;
        final Map<Long, AiDomainDocument> docs = new LinkedHashMap<>();
        final Map<Long, AiDomainChunk> rows = new LinkedHashMap<>();
        final AtomicInteger validationFailures = new AtomicInteger();

        Fixture() throws Exception {
            this(properties());
        }

        Fixture(AiDomainKnowledgeProperties properties) throws Exception {
            this.properties = properties;
            when(chunkMapper.selectValidByIds(anyCollection())).thenAnswer(invocation -> {
                if (validationFailures.getAndUpdate(value -> Math.max(0, value - 1)) > 0) {
                    throw new IllegalStateException("simulated revalidation timeout");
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
            service = new DomainKnowledgeService(properties, documentMapper, chunkMapper, rewriter, retrieval, MAPPER);
        }

        void doc(long id, int version) {
            docs.put(id, new AiDomainDocument().setId(id).setVersion(version).setStatus(1).setDeleted(0)
                    .setSyncStatus("SUCCESS").setEmbeddingModel("qwen3-embedding:0.6b"));
        }

        void row(long id, long docId, Long parentId, boolean searchable, int tokenCount, String content,
                 String title) {
            rows.put(id, new AiDomainChunk().setId(id).setDocumentId(docId).setParentId(parentId).setTitle(title)
                    .setSectionPath("文档 > " + title).setContent(content)
                    .setContentHash(KnowledgeTextUtils.sha256(content)).setTokenCount(tokenCount)
                    .setSearchable(searchable ? 1 : 0).setSortOrder((int) (id % 1000)));
        }
    }

    private DomainKnowledgeBlock stored(AiDomainChunk row, int version) {
        return new DomainKnowledgeBlock(row.getId(), row.getDocumentId(), version, row.getParentId(),
                row.getTitle(), row.getSectionPath(), row.getContent(), row.getContentHash(), row.getTokenCount(),
                row.getSortOrder(), row.getSearchable() == 1);
    }

    private DomainRetrievedCandidate candidate(AiDomainChunk row, double finalScore) {
        return new DomainRetrievedCandidate(row.getId(), row.getDocumentId(), row.getParentId(), row.getContent(),
                row.getContentHash(), "warehouse", "qwen3-embedding:0.6b", 0.8, 0.8, finalScore, List.of());
    }

    private DomainRetrievalResult retrieval(List<DomainRetrievedCandidate> passed, List<Long> rehitIds) {
        var route = new DomainRetrievalTrace.RouteTrace("RAW_BM25", false, null, 3, List.of());
        var trace = new DomainRetrievalTrace("user_turn", "问题", "改写", true, false, null, 0, 0,
                List.of(route), List.of(), List.of(), 0.6, rehitIds,
                passed.stream().map(DomainRetrievedCandidate::id).toList(), List.of(), "m", false, false, false,
                List.of(), 3, 5, 9);
        return new DomainRetrievalResult(passed, rehitIds, passed.stream().map(DomainRetrievedCandidate::id).toList(),
                trace, false, false, false, List.of());
    }

    private DomainRetrievalResult degradation(boolean unavailable, boolean rerankAllFailed) {
        var trace = new DomainRetrievalTrace("user_turn", "问题", "改写", true, false, null, 0, 0, List.of(),
                List.of(), List.of(), 0.6, List.of(), List.of(), List.of(), "m", unavailable, rerankAllFailed,
                false, List.of(unavailable ? "领域知识检索服务暂不可用" : "领域知识评分暂不可用"), 1, 1, 2);
        return new DomainRetrievalResult(List.of(), List.of(), List.of(), trace, unavailable, false,
                rerankAllFailed, trace.warnings());
    }

    private void decision(Fixture fixture, boolean needRetrieval) {
        var value = needRetrieval
                ? DomainQueryDecision.retrieve("改写问题", false, null, "m", 1)
                : DomainQueryDecision.noRetrieval("m", 1);
        when(fixture.rewriter.rewrite(anyString(), anyList(), anyList(), anyBoolean())).thenReturn(value);
    }

    private ToolContext toolContext(DomainKnowledgeRuntime runtime) {
        Map<String, Object> context = new HashMap<>();
        context.put(AgentToolContext.CONTEXT_KEY, new AgentToolContext(7L, 9L, "2026-12-29"));
        context.put(AgentToolContext.CURRENT_RUN_ID, "run-v2");
        if (runtime != null) {
            context.put(DomainKnowledgeRuntime.METADATA_KEY, runtime);
        }
        context.put(ToolContextConstants.AGENT_STATE_FOR_UPDATE_CONTEXT_KEY, new LinkedHashMap<>());
        return new ToolContext(context);
    }

    @Test
    void s05BudgetOmittedParentAllowsChildRecallAndExplicitReadReturnsChildNotParent() throws Exception {
        var props = properties(new AiDomainKnowledgeProperties.Context(1000, 0, 6000));
        var f = new Fixture(props);
        f.doc(1, 1);
        String parentContent = "父块正文".repeat(400);
        f.row(202, 1, null, false, 1600, parentContent, "父主题");
        f.row(402, 1, 202L, true, 50, "子块C正文", "子主题");
        Map<Long, DomainKnowledgeBlock> existing = Map.of(202L, stored(f.rows.get(202L), 1));
        var revalidated = f.service.revalidateOnly(existing);
        var runtime = DomainKnowledgeRuntime.from(revalidated);
        assertThat(runtime.rendered().omittedIds()).containsExactly(202L);
        assertThat(runtime.visibleIds()).isEmpty();

        decision(f, true);
        ArgumentCaptor<Map<Long, com.qiheng.erp.ai.capability.knowledge.domain.DomainBlockReference>> visibleCaptor = ArgumentCaptor.forClass(Map.class);
        when(f.retrieval.retrieveByVisibleRefs(any(), anyString(), anyString(), visibleCaptor.capture(), anyInt(), anyInt()))
                .thenReturn(retrieval(List.of(candidate(f.rows.get(402L), 0.9)), List.of()));
        var searchTool = new SearchDomainKnowledgeTool(f.service, props, MAPPER, null);
        String searchPayload = searchTool.search("查询子块C", toolContext(runtime));
        assertThat(visibleCaptor.getValue()).doesNotContainKey(202L);
        JsonNode searchJson = MAPPER.readTree(searchPayload);
        assertThat(searchJson.get("blocks")).hasSize(1);
        assertThat(searchJson.get("blocks").get(0).get("id").asLong()).isEqualTo(402L);
        assertThat(searchPayload).doesNotContain(parentContent);
        // 模拟历史轮已把子块 C 升级映射到父块 P；本轮工具明确列出 C，补读仍应得到 C。
        runtime.recordUpgradeMapping(Map.of(402L, 202L));
        var readTool = new ReadDomainKnowledgeTool(f.service, props, MAPPER, null);
        JsonNode readJson = MAPPER.readTree(readTool.read(List.of(402L), toolContext(runtime)));
        assertThat(readJson.get("status").asText()).isEqualTo("OK");
        assertThat(readJson.get("blocks")).hasSize(1);
        assertThat(readJson.get("blocks").get(0).get("id").asLong()).isEqualTo(402L);
        assertThat(readJson.get("blocks").get(0).get("content").asText()).isEqualTo("子块C正文");
    }

    @Test
    void s06Parent1000History450New250ToolVsAuto699AndParentUnavailable() throws Exception {
        // 工具路径：只返回新增子块，Map 不变
        var toolFixture = new Fixture();
        toolFixture.doc(1, 1);
        toolFixture.row(202, 1, null, false, 1000, "父块1000正文", "主题202");
        toolFixture.row(401, 1, 202L, true, 450, "历史子块401正文", "历史401");
        toolFixture.row(402, 1, 202L, true, 250, "新增子块402正文", "新增402");
        var historyBlock = stored(toolFixture.rows.get(401L), 1);
        var runtime = new DomainKnowledgeRuntime("MAIN", Map.of(401L, historyBlock), 17000, 2000,
                List.of(), true, Set.of(), Set.of(), Set.of());
        decision(toolFixture, true);
        when(toolFixture.retrieval.retrieveByVisibleRefs(any(), anyString(), anyString(), any(), anyInt(), anyInt()))
                .thenReturn(retrieval(List.of(candidate(toolFixture.rows.get(402L), 0.9)), List.of()));
        var searchTool = new SearchDomainKnowledgeTool(toolFixture.service, toolFixture.properties, MAPPER, null);
        String payload = searchTool.search("工具查询", toolContext(runtime));
        JsonNode json = MAPPER.readTree(payload);
        assertThat(json.get("blocks")).hasSize(1);
        assertThat(json.get("blocks").get(0).get("id").asLong()).isEqualTo(402L);
        assertThat(runtime.blocks().keySet()).containsExactly(401L);
        assertThat(payload).doesNotContain("父块1000正文");

        // 自动路径：450 + 250 = 700 / 1000 达到 70% 升级为完整父块
        var autoFixture = new Fixture();
        autoFixture.doc(1, 1);
        autoFixture.row(202, 1, null, false, 1000, "父块1000正文", "主题202");
        autoFixture.row(401, 1, 202L, true, 450, "历史子块401正文", "历史401");
        autoFixture.row(402, 1, 202L, true, 250, "新增子块402正文", "新增402");
        decision(autoFixture, true);
        when(autoFixture.retrieval.retrieveByVisibleRefs(any(), anyString(), anyString(), any(), anyInt(), anyInt()))
                .thenReturn(retrieval(List.of(candidate(autoFixture.rows.get(402L), 0.9)), List.of()));
        var upgraded = autoFixture.service.prepareTurn("自动查询", List.of(), Map.of(401L, historyBlock),
                "user_turn", false);
        assertThat(upgraded.domainContext()).containsOnlyKeys(202L);
        assertThat(upgraded.trace().coverageByParent().get(202L)).isEqualTo(0.70);
        assertThat(DomainKnowledgeRuntime.from(upgraded).rendered().text()).contains("父块1000正文");

        // 699 / 1000 不升级，保留子块
        var belowFixture = new Fixture();
        belowFixture.doc(1, 1);
        belowFixture.row(202, 1, null, false, 1000, "父块1000正文", "主题202");
        belowFixture.row(401, 1, 202L, true, 449, "历史子块401正文", "历史401");
        belowFixture.row(402, 1, 202L, true, 250, "新增子块402正文", "新增402");
        decision(belowFixture, true);
        when(belowFixture.retrieval.retrieveByVisibleRefs(any(), anyString(), anyString(), any(), anyInt(), anyInt()))
                .thenReturn(retrieval(List.of(candidate(belowFixture.rows.get(402L), 0.9)), List.of()));
        var notUpgraded = belowFixture.service.prepareTurn("自动查询", List.of(), Map.of(401L, historyBlock),
                "user_turn", false);
        assertThat(notUpgraded.domainContext()).containsOnlyKeys(401L, 402L).doesNotContainKey(202L);
        assertThat(notUpgraded.trace().coverageByParent().get(202L)).isCloseTo(0.699,
                org.assertj.core.data.Offset.offset(1e-9));

        // 父块不可用（行缺失）保留子块与历史
        var missingParent = new Fixture();
        missingParent.doc(1, 1);
        missingParent.row(401, 1, 202L, true, 450, "历史子块401正文", "历史401");
        missingParent.row(402, 1, 202L, true, 250, "新增子块402正文", "新增402");
        decision(missingParent, true);
        when(missingParent.retrieval.retrieveByVisibleRefs(any(), anyString(), anyString(), any(), anyInt(), anyInt()))
                .thenReturn(retrieval(List.of(candidate(missingParent.rows.get(402L), 0.9)), List.of()));
        var keptChildren = missingParent.service.prepareTurn("自动查询", List.of(), Map.of(401L, historyBlock),
                "user_turn", false);
        assertThat(keptChildren.domainContext()).containsOnlyKeys(401L, 402L);
        assertThat(keptChildren.trace().warnings()).anyMatch(warning -> warning.contains("停止升级"));
    }

    @Test
    void s08Tool6000BudgetNormalEligibilityCrossAgentAndVersionExpiry() throws Exception {
        var f = new Fixture();
        f.doc(1, 1);
        String longA = "甲".repeat(3000);
        String longB = "乙".repeat(3000);
        f.row(301, 1, null, true, 3000, longA, "块301");
        f.row(302, 1, null, true, 3000, longB, "块302");
        decision(f, true);
        when(f.retrieval.retrieveByVisibleRefs(any(), anyString(), anyString(), any(), anyInt(), anyInt()))
                .thenReturn(retrieval(List.of(candidate(f.rows.get(301L), 0.9),
                        candidate(f.rows.get(302L), 0.8)), List.of()));
        var runtime = new DomainKnowledgeRuntime("MAIN", Map.of(), 17000);
        var searchTool = new SearchDomainKnowledgeTool(f.service, f.properties, MAPPER, null);
        String normalPayload = searchTool.search("预算查询", toolContext(runtime));
        JsonNode normal = MAPPER.readTree(normalPayload);
        assertThat(TokenEstimator.estimate(normalPayload)).isLessThanOrEqualTo(6000);
        assertThat(normal.get("blocks")).hasSize(1);
        assertThat(normal.get("blocks").get(0).get("id").asLong()).isEqualTo(301L);
        assertThat(normal.get("omitted").toString()).contains("302");
        var readTool = new ReadDomainKnowledgeTool(f.service, f.properties, MAPPER, null);
        // 本轮明确列出的被省略 ID 可补读
        JsonNode listedRead = MAPPER.readTree(readTool.read(List.of(302L), toolContext(runtime)));
        assertThat(listedRead.get("status").asText()).isEqualTo("OK");
        assertThat(listedRead.get("blocks").get(0).get("content").asText()).isEqualTo(longB);
        // 陌生 ID 拒绝
        JsonNode unknown = MAPPER.readTree(readTool.read(List.of(999L), toolContext(runtime)));
        assertThat(unknown.get("status").asText()).isEqualTo("ERROR");
        assertThat(unknown.get("invalidIds").toString()).contains("999");
        // 换子图（分析）不沿用主图工具补读资格
        var analysisRuntime = runtime.forAgent(DomainKnowledgeRuntime.AGENT_ANALYSIS);
        JsonNode crossAgent = MAPPER.readTree(readTool.read(List.of(302L), toolContext(analysisRuntime)));
        assertThat(crossAgent.get("status").asText()).isEqualTo("ERROR");
        assertThat(crossAgent.get("invalidIds").toString()).contains("302");
        // 版本变化后旧资格失效
        f.doc(1, 2);
        JsonNode expired = MAPPER.readTree(readTool.read(List.of(302L), toolContext(runtime)));
        assertThat(expired.get("status").asText()).isEqualTo("ERROR");
        assertThat(expired.get("invalidIds").toString()).contains("302");
    }

    /**
     * S08 精简返回：预算极小导致省略 ID 列表被裁剪；未列出的 ID 不能补读，会话原有合法 ID 仍可读。
     */
    @Test
    void s08CompactFallbackTrimsListedIdsWithoutCrashAndKeepsReadEligibility() throws Exception {
        // 精简返回：预算极小导致省略 ID 列表被裁剪；未列出的 ID 不能补读，会话原有合法 ID 仍可读
        var compactFixture = new Fixture();
        compactFixture.doc(1, 1);
        compactFixture.row(201, 1, null, true, 50, "会话合法块正文", "会话块");
        List<AiDomainChunk> many = new ArrayList<>();
        List<DomainRetrievedCandidate> passed = new ArrayList<>();
        for (int i = 0; i < 12; i++) {
            long id = 1000001L + i;
            compactFixture.row(id, 1, null, true, 50, "候选正文" + i, "候选" + i);
            many.add(compactFixture.rows.get(id));
            passed.add(candidate(compactFixture.rows.get(id), 0.9 - i * 0.01));
        }
        decision(compactFixture, true);
        when(compactFixture.retrieval.retrieveByVisibleRefs(any(), anyString(), anyString(), any(), anyInt(), anyInt()))
                .thenReturn(retrieval(passed, List.of()));
        var sessionBlock = stored(compactFixture.rows.get(201L), 1);
        var compactRuntime = new DomainKnowledgeRuntime("MAIN", Map.of(201L, sessionBlock), 17000);
        compactRuntime.setAvailableTokens(60);
        var compactSearch = new SearchDomainKnowledgeTool(compactFixture.service, compactFixture.properties, MAPPER, null);
        String compactPayload = compactSearch.search("大量候选", toolContext(compactRuntime));
        assertThat(TokenEstimator.estimate(compactPayload)).isLessThanOrEqualTo(60);
        JsonNode compactJson = MAPPER.readTree(compactPayload);
        assertThat(compactJson.get("status").asText()).isEqualTo("TRUNCATED");
        List<Long> listed = new ArrayList<>();
        compactJson.path("omittedIds").forEach(node -> listed.add(node.asLong()));
        assertThat(listed).isNotEmpty().hasSizeLessThan(12);
        // 下轮调用有独立的可用窗口，不能拿上一条只有 60 Token 的提示预算读取完整正文。
        compactRuntime.setAvailableTokens(6000);
        long trimmedId = many.stream().map(AiDomainChunk::getId).filter(id -> !listed.contains(id)).findFirst().orElseThrow();
        var compactRead = new ReadDomainKnowledgeTool(compactFixture.service, compactFixture.properties, MAPPER, null);
        JsonNode accepted = MAPPER.readTree(compactRead.read(List.of(listed.getFirst()), toolContext(compactRuntime)));
        assertThat(accepted.path("blocks").get(0).path("id").asLong()).isEqualTo(listed.getFirst());
        JsonNode trimmed = MAPPER.readTree(compactRead.read(List.of(trimmedId), toolContext(compactRuntime)));
        assertThat(trimmed.get("status").asText()).isEqualTo("ERROR");
        assertThat(trimmed.get("invalidIds").toString()).contains(String.valueOf(trimmedId));
        JsonNode sessionRead = MAPPER.readTree(compactRead.read(List.of(201L), toolContext(compactRuntime)));
        assertThat(sessionRead.get("status").asText()).isEqualTo("OK");
        assertThat(sessionRead.get("blocks").get(0).get("content").asText()).isEqualTo("会话合法块正文");
    }

    @Test
    void s11RetrievalOrRerankFailureKeepsExistingHistoryInsteadOfClearing() throws Exception {
        for (boolean rerankFailure : new boolean[]{false, true}) {
            var f = new Fixture();
            f.doc(1, 1);
            f.row(501, 1, null, true, 200, "已有正文501", "已有501");
            Map<Long, DomainKnowledgeBlock> existing = Map.of(501L, stored(f.rows.get(501L), 1));
            decision(f, true);
            when(f.retrieval.retrieveByVisibleRefs(any(), anyString(), anyString(), any(), anyInt(), anyInt()))
                    .thenReturn(degradation(!rerankFailure, rerankFailure));
            var result = f.service.prepareTurn("新问题", List.of(), existing, "user_turn", false);
            assertThat(result.domainContext()).containsOnlyKeys(501L);
            assertThat(DomainKnowledgeRuntime.from(result).stateReplace()).isTrue();
            assertThat(DomainKnowledgeRuntime.from(result).blocks()).containsOnlyKeys(501L);
            String rendered = DomainKnowledgeRuntime.from(result).rendered().text();
            assertThat(rendered).contains("已有正文501");
            assertThat(rendered).contains(rerankFailure ? "评分暂不可用" : "暂不可用");
            assertThat(DomainKnowledgeRuntime.from(result).notices()).isNotEmpty();
        }
    }

    @Test
    void s02RevalidationTimeoutKeepsCheckpointToolsDoNotOverwriteAndNextTurnRecovers() throws Exception {
        var f = new Fixture();
        f.doc(1, 1);
        f.row(501, 1, null, true, 50, "原有知识501", "原有501");
        f.row(502, 1, null, true, 50, "原有知识502", "原有502");
        f.row(503, 1, null, true, 50, "工具新知识503", "工具503");
        Map<Long, DomainKnowledgeBlock> existing = new LinkedHashMap<>();
        existing.put(501L, stored(f.rows.get(501L), 1));
        existing.put(502L, stored(f.rows.get(502L), 1));
        // 第一次复核模拟超时/数据库异常
        f.validationFailures.set(1);
        var failed = f.service.prepareTurn("本轮问题", List.of(), existing, "user_turn", false);
        assertThat(failed.domainContext()).isEmpty();
        assertThat(DomainKnowledgeRuntime.from(failed).stateReplace()).isFalse();
        assertThat(DomainKnowledgeRuntime.from(failed).rendered().text()).contains("暂时无法核实");
        assertThat(DomainKnowledgeRuntime.from(failed).rendered().text()).doesNotContain("原有知识501", "原有知识502");

        // 工具轮：真实 ReactAgent + DomainStateHook + 两个工具；失败轮 runtime 不得覆盖原 checkpoint
        decision(f, true);
        when(f.rewriter.rewrite(anyString(), anyList(), anyList(), eq(true)))
                .thenReturn(DomainQueryDecision.retrieve("工具改写", false, null, "m", 1));
        when(f.retrieval.retrieveByVisibleRefs(any(), anyString(), anyString(), any(), anyInt(), anyInt()))
                .thenReturn(retrieval(List.of(candidate(f.rows.get(503L), 0.9)), List.of()));
        var runtime = DomainKnowledgeRuntime.from(failed);
        var searchTool = new SearchDomainKnowledgeTool(f.service, f.properties, MAPPER, null);
        AnalysisAgentService analysisService = mock(AnalysisAgentService.class);
        ArgumentCaptor<AnalysisCommand> analysisCaptor = ArgumentCaptor.forClass(AnalysisCommand.class);
        when(analysisService.analyzeForMainAgent(analysisCaptor.capture()))
                .thenReturn(new AnalysisResult("COMPLETED", "t", "ok", List.of(), List.of(), List.of(), null));
        var analysisTool = new AnalysisTool(analysisService);
        List<Prompt> prompts = new CopyOnWriteArrayList<>();
        ChatModel model = mock(ChatModel.class);
        when(model.stream(any(Prompt.class))).thenAnswer(invocation -> {
            Prompt prompt = invocation.getArgument(0);
            prompts.add(prompt);
            long toolResponses = prompt.getInstructions().stream().filter(ToolResponseMessage.class::isInstance).count();
            if (toolResponses == 0) {
                var call = new AssistantMessage.ToolCall("call-search", "function", "search_domain_knowledge",
                        "{\"query\":\"查询新知识\"}");
                return Flux.just(new ChatResponse(List.of(new Generation(AssistantMessage.builder()
                        .content("搜索").toolCalls(List.of(call)).build()))));
            }
            if (toolResponses == 1) {
                var call = new AssistantMessage.ToolCall("call-analysis", "function", "analyzeData",
                        "{\"goal\":\"分析库存\"}");
                return Flux.just(new ChatResponse(List.of(new Generation(AssistantMessage.builder()
                        .content("分析").toolCalls(List.of(call)).build()))));
            }
            return Flux.just(new ChatResponse(List.of(new Generation(new AssistantMessage("完成")))));
        });
        MemorySaver memorySaver = new MemorySaver();
        var agent = ReactAgent.builder().name("domain-v2-s02").model(model).systemPrompt("主系统")
                .methodTools(searchTool, analysisTool)
                .hooks(new DomainStateHook())
                .interceptors(new TrustedToolContextInterceptor(),
                        new DomainKnowledgeInterceptor(DomainKnowledgeRuntime.AGENT_MAIN))
                .saver(memorySaver).releaseThread(false).build();
        String threadId = "domain-v2-s02:" + System.nanoTime();
        var config = RunnableConfig.builder().threadId(threadId)
                .addMetadata(AgentToolContext.TRUSTED_CONTEXT, new AgentToolContext(7L, 9L, "2026-12-29"))
                .addMetadata(DomainKnowledgeRuntime.METADATA_KEY, runtime)
                .addMetadata("runId", "run-s02").build();
        Map<String, Object> seedState = new LinkedHashMap<>();
        existing.forEach((id, block) -> seedState.put(String.valueOf(id), MAPPER.convertValue(block, Map.class)));
        memorySaver.put(config, com.alibaba.cloud.ai.graph.checkpoint.Checkpoint.builder()
                .id("seed-s02").nodeId("seed").nextNodeId("__START__")
                .state(Map.of(DomainKnowledgeRuntime.STATE_KEY, seedState)).build());
        agent.stream("本轮继续", config).collectList().block(Duration.ofSeconds(20));
        assertThat(prompts).hasSize(3);
        String firstSystem = prompts.get(0).getSystemMessage().getText();
        assertThat(firstSystem).contains("暂时无法核实").doesNotContain("原有知识501", "原有知识502");
        List<Message> secondMessages = new ArrayList<>(prompts.get(1).getInstructions());
        ToolResponseMessage toolResponse = secondMessages.stream().filter(ToolResponseMessage.class::isInstance)
                .map(ToolResponseMessage.class::cast).findFirst().orElseThrow();
        assertThat(toolResponse.getResponses().getFirst().responseData()).contains("工具新知识503");
        assertThat(analysisCaptor.getValue().domainKnowledge()).isNotNull();
        assertThat(analysisCaptor.getValue().domainKnowledge().agentType())
                .isEqualTo(DomainKnowledgeRuntime.AGENT_ANALYSIS);
        assertThat(analysisCaptor.getValue().domainKnowledge().blocks()).isEmpty();
        Object persisted = agent.getAndCompileGraph().getState(config).state().data()
                .get(DomainKnowledgeRuntime.STATE_KEY);
        Map<Long, DomainKnowledgeBlock> restored = DomainContextState.read(persisted, MAPPER);
        assertThat(restored.keySet()).containsExactly(501L, 502L);
        assertThat(restored).doesNotContainKey(503L);

        // 下轮恢复：复核成功，原有两个块重新可见
        decision(f, false);
        var recovered = f.service.prepareTurn("下一轮问题", List.of(), existing, "user_turn", false);
        assertThat(recovered.domainContext().keySet()).containsExactly(501L, 502L);
        assertThat(DomainKnowledgeRuntime.from(recovered).stateReplace()).isTrue();
        assertThat(DomainKnowledgeRuntime.from(recovered).rendered().text()).contains("原有知识501", "原有知识502");
    }
}
