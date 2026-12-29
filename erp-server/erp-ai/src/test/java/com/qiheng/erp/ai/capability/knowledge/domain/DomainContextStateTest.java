package com.qiheng.erp.ai.capability.knowledge.domain;


import com.qiheng.erp.ai.agent.knowledge.context.DomainKnowledgeRuntime;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

import static org.assertj.core.api.Assertions.assertThat;

class DomainContextStateTest {

    private DomainKnowledgeBlock block(long id, Long parentId, boolean searchable) {
        return new DomainKnowledgeBlock(id, 5, 2, parentId, "标题" + id, "文档 > 标题" + id, "正文" + id,
                com.qiheng.erp.search.domain.KnowledgeTextUtils.sha256("正文" + id), 3, 1, searchable);
    }

    @Test
    void restoresStringKeysAndMapValuesIntoLongKeySingleLayerMap() throws Exception {
        Map<String, Object> json = new LinkedHashMap<>();
        Map<String, Object> value = new LinkedHashMap<>();
        value.put("id", "301");
        value.put("documentId", 5);
        value.put("documentVersion", 2);
        value.put("parentId", 201);
        value.put("title", "标题301");
        value.put("sectionPath", "文档 > 标题301");
        value.put("content", "正文301");
        value.put("contentHash", com.qiheng.erp.search.domain.KnowledgeTextUtils.sha256("正文301"));
        value.put("tokenCount", 3);
        value.put("sortOrder", 2);
        value.put("searchable", true);
        json.put("301", value);
        json.put("bad", Map.of("id", 999));
        json.put("202", block(202, null, false));
        Map<Long, DomainKnowledgeBlock> restored = DomainContextState.read(json, new ObjectMapper());
        assertThat(restored).containsOnlyKeys(301L, 202L);
        assertThat(restored.get(301L).parentId()).isEqualTo(201L);
        assertThat(restored.get(301L).searchable()).isTrue();
        assertThat(restored.get(202L).parentId()).isNull();
        assertThat(restored.get(202L).searchable()).isFalse();
    }

    @Test
    void preservesInsertionOrderForRecencyOrdering() {
        Map<Long, DomainKnowledgeBlock> map = new LinkedHashMap<>();
        map.put(3L, block(3, null, true));
        map.put(1L, block(1, null, true));
        map.put(2L, block(2, null, true));
        assertThat(DomainContextState.read(map, new ObjectMapper()).keySet()).containsExactly(3L, 1L, 2L);
    }

    @Test
    void runtimeHidesToolShownBlocksAndAnalyzerAgentUsesSameBlocks() {
        DomainKnowledgeRuntime runtime = new DomainKnowledgeRuntime(DomainKnowledgeRuntime.AGENT_MAIN,
                Map.of(301L, block(301, null, true), 302L, block(302, null, true)), 17000, 2000,
                List.of("提示"), true, Set.of(301L), Set.of(), Set.of());
        assertThat(runtime.rendered().includedIds()).contains(301L, 302L);
        runtime.markToolShown(List.of(301L));
        assertThat(runtime.rendered().includedIds()).containsExactly(302L);
        assertThat(runtime.rendered().text()).doesNotContain("正文301");
        DomainKnowledgeRuntime analysis = runtime.forAgent(DomainKnowledgeRuntime.AGENT_ANALYSIS);
        assertThat(analysis.rendered().includedIds()).containsExactlyInAnyOrder(301L, 302L);
        assertThat(runtime.visibleIds()).containsExactlyInAnyOrder(301L, 302L);
        analysis.setAvailableTokens(1);
        assertThat(analysis.visibleIds()).isEmpty();
        runtime.markToolShown(List.of(302L));
        assertThat(runtime.rendered().includedIds()).isEmpty();
    }
}
