package com.qiheng.erp.ai.agent.knowledge.guard;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.qiheng.erp.ai.agent.knowledge.context.ProcessKnowledgeRuntime;
import com.qiheng.erp.ai.capability.knowledge.process.model.ProcessKnowledge;
import com.qiheng.erp.ai.infrastructure.config.properties.AiProcessKnowledgeProperties;
import com.qiheng.erp.ai.infrastructure.persistence.entity.AiProcessKnowledge;
import com.qiheng.erp.ai.infrastructure.persistence.mapper.AiProcessKnowledgeMapper;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;
import java.util.Set;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyMap;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class ProcessKnowledgeGuardTest {

    private static final ObjectMapper MAPPER = new ObjectMapper();
    private static final AiProcessKnowledgeProperties PROPERTIES = new AiProcessKnowledgeProperties(true,
            "ai_process_knowledge", null, null, null, null, null,
            new AiProcessKnowledgeProperties.Context(10000, 2000, 6000), null);

    private final AiProcessKnowledgeMapper mapper = mock(AiProcessKnowledgeMapper.class);
    private final ProcessOperationRegistry registry = new ProcessOperationRegistry(null);
    private final ProcessKnowledgeGuard guard = new ProcessKnowledgeGuard(mapper, registry, PROPERTIES);

    private static AiProcessKnowledge rule(long id, String type, String name, int version, String content) {
        return new AiProcessKnowledge().setId(id).setKnowledgeType(type)
                .setProcessCode("PURCHASE_ORDER").setOperationCode("OPERATION".equals(type) ? "CANCEL" : "")
                .setName(name).setAliases(List.of()).setDescription("说明").setContent(content)
                .setVersion(version).setStatus(1);
    }

    private static ProcessKnowledgeRuntime runtime(int maxTokens, int overflow, ProcessKnowledge... existing) {
        java.util.Map<Long, ProcessKnowledge> map = new java.util.LinkedHashMap<>();
        for (ProcessKnowledge item : existing) {
            map.put(item.id(), item);
        }
        return new ProcessKnowledgeRuntime(ProcessKnowledgeRuntime.AGENT_MAIN, map, maxTokens, overflow,
                List.of(), true, Set.of(), Set.of(), List.of());
    }

    private static Map<String, Object> args(String orderId) {
        return Map.of("orderId", orderId);
    }

    private static ProcessKnowledge knowledge(long id, String type, String name, int version, String content) {
        return new ProcessKnowledge(id, type, "PURCHASE_ORDER", "OPERATION".equals(type) ? "CANCEL" : "",
                name, List.of(), "说明", content, version, 1);
    }

    @Test
    void missingRulesAreAdmittedToMapAndReturnedAsNeedPrerequisiteWithoutInternalFields() throws Exception {
        when(mapper.selectEnabledRules("PURCHASE_ORDER", "CANCEL")).thenReturn(List.of(
                rule(3001, "PROCESS", "采购订单流程", 2, "采购订单完整流程规则"),
                rule(3005, "OPERATION", "取消采购订单", 3, "仅草稿状态可以取消采购订单")));
        var runtime = runtime(10000, 2000);
        var result = guard.check("cancel_purchase_order", args("1001"), runtime, "run-1");

        assertThat(result.allowed()).isFalse();
        assertThat(result.status()).isEqualTo("NEED_PREREQUISITE_KNOWLEDGE");
        assertThat(result.message()).isEqualTo("本次取消采购订单操作尚未执行，请先阅读以下操作规则，并重新确认操作条件。");
        assertThat(result.content()).contains("采购订单流程", "采购订单完整流程规则", "取消采购订单操作规则",
                "仅草稿状态可以取消采购订单");
        assertThat(runtime.contextMap()).containsOnlyKeys(3001L, 3005L);
        assertThat(runtime.contextMap().get(3005L).version()).isEqualTo(3);
        JsonNode json = MAPPER.readTree(result.toToolResponseJson());
        assertThat(json.get("status").asText()).isEqualTo("NEED_PREREQUISITE_KNOWLEDGE");
        assertThat(json.get("executed").asBoolean()).isFalse();
        assertThat(json.get("content").asText()).contains("仅草稿状态可以取消采购订单");
        assertThat(result.toToolResponseJson()).doesNotContain("3001", "3005", "PURCHASE_ORDER", "CANCEL");

        // 规则已进入 Map 后再次检查放行
        var second = guard.check("cancel_purchase_order", args("1001"), runtime, "run-1");
        assertThat(second.allowed()).isTrue();
        assertThat(second.status()).isEqualTo("OK");
        assertThat(second.toToolResponseJson()).contains("\"status\":\"OK\"");
    }

    @Test
    void versionChangeReAdmitsOnlyOutdatedRuleAndNormalSearchResultDoesNotGrantPermission() {
        when(mapper.selectEnabledRules("PURCHASE_ORDER", "CANCEL")).thenReturn(List.of(
                rule(3001, "PROCESS", "采购订单流程", 2, "流程正文"),
                rule(3005, "OPERATION", "取消采购订单", 3, "新版取消规则")));
        var runtime = runtime(10000, 2000, knowledge(3001, "PROCESS", "采购订单流程", 2, "流程正文"),
                knowledge(3005, "OPERATION", "取消采购订单", 2, "旧版取消规则"));
        // 模拟普通搜索工具只标记已展示版本，不写共享 Map
        runtime.markToolShown(Map.of(3005L, 3));

        var result = guard.check("cancel_purchase_order", args("1001"), runtime, "run-1");
        assertThat(result.allowed()).isFalse();
        assertThat(result.admittedRules()).extracting(ProcessKnowledge::id).containsExactly(3005L);
        assertThat(result.content()).contains("新版取消规则").doesNotContain("采购订单完整流程规则");
        assertThat(runtime.contextMap().get(3005L).version()).isEqualTo(3);
    }

    @Test
    void budgetFullUsesControlledTempRecordWithVersionTaskBusinessKeyAndAttemptLimits() {
        when(mapper.selectEnabledRules("PURCHASE_ORDER", "CANCEL")).thenReturn(List.of(
                rule(3001, "PROCESS", "采购订单流程", 2, "流程"),
                rule(3005, "OPERATION", "取消采购订单", 3, "规则".repeat(200))));
        var runtime = runtime(100, 0, knowledge(1, "PROCESS", "已有流程", 1, "正文"));
        var args = args("1001");

        var first = guard.check("cancel_purchase_order", args, runtime, "run-1");
        assertThat(first.allowed()).isFalse();
        assertThat(first.temporaryProvided()).isTrue();
        assertThat(first.content()).contains("规则".repeat(200));
        assertThat(runtime.contextMap()).containsOnlyKeys(1L);
        assertThat(runtime.guardTemp("cancel_purchase_order", ProcessKnowledgeGuard.businessKey(args))).isNotNull();

        // 同一任务同一参数同一版本：预检/确认阶段使用临时记录放行，直到执行成功后显式消费才清理
        var retry = guard.check("cancel_purchase_order", args, runtime, "run-1");
        assertThat(retry.allowed()).isTrue();
        assertThat(runtime.guardTemp("cancel_purchase_order", ProcessKnowledgeGuard.businessKey(args))).isNotNull();
        // 人工确认再次校验仍可放行，避免预算满时确认阶段丢失凭证导致循环
        assertThat(guard.check("cancel_purchase_order", args, runtime, "run-1").allowed()).isTrue();
        guard.consumeTemp(runtime, "cancel_purchase_order", args);
        assertThat(runtime.guardTemp("cancel_purchase_order", ProcessKnowledgeGuard.businessKey(args))).isNull();

        // 任务变化后临时记录无效
        var newRun = guard.check("cancel_purchase_order", args, runtime, "run-2");
        assertThat(newRun.allowed()).isFalse();
        assertThat(newRun.temporaryProvided()).isTrue();

        // 参数对应业务对象变化时清理旧记录
        var changedArgs = args("2002");
        var changedBusiness = guard.check("cancel_purchase_order", changedArgs, runtime, "run-2");
        assertThat(changedBusiness.allowed()).isFalse();
        assertThat(runtime.guardTemp("cancel_purchase_order",
                ProcessKnowledgeGuard.businessKey(args))).isNull();

        // 同任务内连续版本变化重新提供并累计次数，超过上限拒绝且不再返回正文
        for (int version = 4; version <= 6; version++) {
            when(mapper.selectEnabledRules("PURCHASE_ORDER", "CANCEL")).thenReturn(List.of(
                    rule(3001, "PROCESS", "采购订单流程", 2, "流程"),
                    rule(3005, "OPERATION", "取消采购订单", version, "更新规则v" + version)));
            var result = guard.check("cancel_purchase_order", changedArgs, runtime, "run-2");
            if (version < 6) {
                assertThat(result.allowed()).isFalse();
                assertThat(result.temporaryProvided()).isTrue();
                assertThat(result.content()).contains("更新规则v" + version);
            } else {
                assertThat(result.allowed()).isFalse();
                assertThat(result.content()).isNull();
                assertThat(result.message()).contains("上限");
            }
        }
    }

    @Test
    void deniesWhenCatalogUnavailableRulesMissingOrBindingUnresolved() {
        var runtime = runtime(10000, 2000);
        var unresolved = guard.check("submit_return_order", Map.of("returnOrderId", "88"), runtime, "run-1");
        assertThat(unresolved.allowed()).isFalse();
        assertThat(unresolved.message()).contains("无法确定");
        verify(mapper, never()).selectEnabledRules(any(), any());

        org.mockito.Mockito.doThrow(new IllegalStateException("db down"))
                .when(mapper).selectEnabledRules(any(), any());
        var unavailable = guard.check("cancel_purchase_order", args("1"), runtime, "run-1");
        assertThat(unavailable.allowed()).isFalse();
        assertThat(unavailable.message()).contains("暂不可用");
        assertThat(unavailable.content()).isNull();

        org.mockito.Mockito.doReturn(List.of(rule(3001, "PROCESS", "采购订单流程", 2, "流程")))
                .when(mapper).selectEnabledRules(any(), any());
        var incomplete = guard.check("cancel_purchase_order", args("1"), runtime, "run-1");
        assertThat(incomplete.allowed()).isFalse();
        assertThat(incomplete.message()).contains("未配置完整");
        verify(mapper, never()).insertDocument(any());
    }

    @Test
    void restoresRuntimeAndTempRecordsFromCheckpointState() {
        var smallGuard = new ProcessKnowledgeGuard(mapper, registry, new AiProcessKnowledgeProperties(true,
                "ai_process_knowledge", null, null, null, null, null,
                new AiProcessKnowledgeProperties.Context(100, 0, 6000), null));
        when(mapper.selectEnabledRules("PURCHASE_ORDER", "CANCEL")).thenReturn(List.of(
                rule(3001, "PROCESS", "采购订单流程", 2, "流程"),
                rule(3005, "OPERATION", "取消采购订单", 3, "规则".repeat(200))));
        var args = args("1001");
        String businessKey = ProcessKnowledgeGuard.businessKey(args);
        String tempKey = "cancel_purchase_order|" + businessKey;
        Map<String, Object> state = Map.of(
                ProcessKnowledgeRuntime.STATE_KEY,
                Map.of("1", Map.of("id", 1, "knowledgeType", "PROCESS", "processCode", "PURCHASE_ORDER",
                        "operationCode", "", "name", "已有流程", "aliases", List.of(), "description", "说明",
                        "content", "正文", "version", 1, "status", 1)),
                ProcessKnowledgeRuntime.GUARD_TEMP_STATE_KEY,
                Map.of(tempKey, Map.of("runId", "run-1", "processCode", "PURCHASE_ORDER",
                        "operationCode", "CANCEL", "processVersion", 2, "operationVersion", 3,
                        "attempts", 1)));
        var restored = smallGuard.runtimeFromState(state, MAPPER);
        assertThat(restored.contextMap()).containsOnlyKeys(1L);
        var result = smallGuard.check("cancel_purchase_order", args, restored, "run-1");
        assertThat(result.allowed()).isTrue();
    }
}
