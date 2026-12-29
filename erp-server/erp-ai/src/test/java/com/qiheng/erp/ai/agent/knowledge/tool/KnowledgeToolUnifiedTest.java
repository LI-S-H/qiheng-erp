package com.qiheng.erp.ai.agent.knowledge.tool;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.qiheng.erp.ai.agent.knowledge.context.DomainKnowledgeRuntime;
import com.qiheng.erp.ai.agent.knowledge.context.MetricKnowledgeRuntime;
import com.qiheng.erp.ai.capability.knowledge.domain.DomainReadResult;
import com.qiheng.erp.ai.capability.knowledge.domain.DomainToolOutcome;
import com.qiheng.erp.ai.capability.knowledge.domain.DomainTurnTrace;
import com.qiheng.erp.ai.capability.knowledge.metric.MetricKnowledgeService;
import com.qiheng.erp.ai.capability.knowledge.metric.MetricToolOutcome;
import com.qiheng.erp.ai.capability.knowledge.metric.domain.MetricDefinition;
import com.qiheng.erp.ai.capability.sql.PermissionCodes;
import com.qiheng.erp.ai.shared.context.AgentToolContext;
import com.qiheng.erp.security.domain.dto.LoginUser;
import com.qiheng.erp.security.service.LoginUserService;
import org.junit.jupiter.api.Test;
import org.springframework.ai.chat.model.ToolContext;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

class KnowledgeToolUnifiedTest {

    private static final ObjectMapper MAPPER = new ObjectMapper();

    private ToolContext context(RunnableConfigHolder holder) {
        Map<String, Object> values = new HashMap<>();
        values.put(AgentToolContext.CONTEXT_KEY, new AgentToolContext(7L, 9L, "2026-12-30"));
        values.put(AgentToolContext.CURRENT_RUN_ID, "run-1");
        if (holder.metricRuntime != null) {
            values.put(MetricKnowledgeRuntime.METADATA_KEY, holder.metricRuntime);
        }
        if (holder.domainRuntime != null) {
            values.put(DomainKnowledgeRuntime.METADATA_KEY, holder.domainRuntime);
        }
        return new ToolContext(values);
    }

    private static final class RunnableConfigHolder {
        MetricKnowledgeRuntime metricRuntime;
        DomainKnowledgeRuntime domainRuntime;
    }

    private LoginUserService users() {
        LoginUserService users = mock(LoginUserService.class);
        LoginUser user = new LoginUser();
        user.setPermissionCodes(List.of("warehouse:query", "ai:assistant:use"));
        when(users.findByUserId(7L)).thenReturn(user);
        return users;
    }

    @Test
    void metricToolOnlyReturnsNewMetricsByVisibleVersionAndSeparatesAgents() throws Exception {
        MetricDefinition definition = new MetricDefinition(1005L, "库存金额", "库存资金占用", "数量 × 单价",
                List.of(), List.of("按参考价"), "元", "warehouse", 1, 2);
        MetricKnowledgeService service = mock(MetricKnowledgeService.class);
        List<Map<Long, Integer>> visibleCalls = new ArrayList<>();
        when(service.searchForTool(anyList(), anyString(), any())).thenAnswer(invocation -> {
            @SuppressWarnings("unchecked")
            Map<Long, Integer> visible = (Map<Long, Integer>) invocation.getArgument(2);
            visibleCalls.add(Map.copyOf(visible));
            if (visible.containsKey(1005L) && visible.get(1005L) == 2) {
                return new MetricToolOutcome(List.of(), List.of(1005L), List.of(), List.of(), null, null);
            }
            return new MetricToolOutcome(List.of(definition), List.of(), List.of(), List.of(), null, null);
        });
        var tool = new SearchMetricKnowledgeTool(service, users(), MAPPER, null);
        var holder = new RunnableConfigHolder();
        holder.metricRuntime = new MetricKnowledgeRuntime("MAIN", Map.of(), Set.of(), 12000);
        JsonNode first = MAPPER.readTree(tool.search("库存金额怎么算", context(holder)));
        assertThat(first.get("status").asText()).isEqualTo("OK");
        assertThat(first.at("/metrics/0/id").asLong()).isEqualTo(1005L);
        assertThat(first.at("/metrics/0/formula").asText()).isEqualTo("数量 × 单价");
        assertThat(holder.metricRuntime.visibleVersions()).containsEntry(1005L, 2);
        assertThat(holder.metricRuntime.definitions()).isEmpty();

        JsonNode second = MAPPER.readTree(tool.search("库存金额怎么算", context(holder)));
        assertThat(second.get("status").asText()).isEqualTo("ALREADY_PRESENT");
        assertThat(second.get("message").asText())
                .isEqualTo("对应知识已在当前上下文或前文中存在，无需重复查看。");
        assertThat(second.has("metrics")).isFalse();

        // 分析子图有独立工具展示记录，不被主图工具结果污染
        holder.metricRuntime = holder.metricRuntime.forAgent(MetricKnowledgeRuntime.AGENT_ANALYSIS);
        JsonNode analysis = MAPPER.readTree(tool.search("库存金额怎么算", context(holder)));
        assertThat(analysis.get("status").asText()).isEqualTo("OK");
        assertThat(visibleCalls.getLast()).isEmpty();

        // 工具消息压缩后可再次获取
        holder.metricRuntime.clearToolShown();
        assertThat(holder.metricRuntime.visibleVersions()).doesNotContainKey(1005L);
    }

    @Test
    void metricToolFormatsNoHitErrorAndRespectsBodyBudget() throws Exception {
        MetricKnowledgeService service = mock(MetricKnowledgeService.class);
        when(service.searchForTool(anyList(), anyString(), any())).thenAnswer(invocation -> {
            String query = invocation.getArgument(1);
            if (query.contains("异常")) {
                return MetricToolOutcome.unavailable(null, "es down");
            }
            if (query.contains("很大")) {
                MetricDefinition large = new MetricDefinition(1L, "大指标", "定义".repeat(5000), "公式".repeat(2000),
                        List.of(), List.of("要求".repeat(1000)), "元", "warehouse", 1, 1);
                return new MetricToolOutcome(List.of(large), List.of(), List.of(), List.of(), null, null);
            }
            return new MetricToolOutcome(List.of(), List.of(), List.of(), List.of(), null, null);
        });
        var tool = new SearchMetricKnowledgeTool(service, users(), MAPPER, null);
        var holder = new RunnableConfigHolder();
        holder.metricRuntime = new MetricKnowledgeRuntime("MAIN", Map.of(), Set.of(), 12000);
        JsonNode noHit = MAPPER.readTree(tool.search("不存在指标", context(holder)));
        assertThat(noHit.get("status").asText()).isEqualTo("NO_HIT");
        assertThat(noHit.get("message").asText()).isEqualTo("当前搜索未搜寻到对应知识。");

        JsonNode error = MAPPER.readTree(tool.search("异常查询", context(holder)));
        assertThat(error.get("status").asText()).isEqualTo("ERROR");
        assertThat(error.get("message").asText()).isEqualTo("当前知识检索服务暂时不可用，请稍后重试。");

        JsonNode limited = MAPPER.readTree(tool.search("很大指标", context(holder)));
        assertThat(limited.get("status").asText()).isEqualTo("OK");
        assertThat(limited.get("omittedIds").get(0).asLong()).isEqualTo(1L);
    }

    @Test
    void domainFormatterUsesOnlyUnifiedStatusesAndExactMessages() throws Exception {
        DomainToolOutcome already = new DomainToolOutcome(List.of(), traceWithRehit(List.of(301L)), List.of(), null,
                null, false);
        JsonNode present = MAPPER.readTree(DomainToolFormatter.formatSearch("查询", already, 6000).payload());
        assertThat(present.get("status").asText()).isEqualTo("ALREADY_PRESENT");
        assertThat(present.get("message").asText())
                .isEqualTo("对应知识已在当前上下文或前文中存在，无需重复查看。");
        DomainToolOutcome noHit = new DomainToolOutcome(List.of(), traceWithRehit(List.of()), List.of(), null, null,
                false);
        JsonNode none = MAPPER.readTree(DomainToolFormatter.formatSearch("查询", noHit, 6000).payload());
        assertThat(none.get("status").asText()).isEqualTo("NO_HIT");
        assertThat(none.get("message").asText()).isEqualTo("当前搜索未搜寻到对应知识。");
        DomainToolOutcome error = DomainToolOutcome.unavailable(null, "es down");
        JsonNode failed = MAPPER.readTree(DomainToolFormatter.formatSearch("查询", error, 6000).payload());
        assertThat(failed.get("status").asText()).isEqualTo("ERROR");
        assertThat(failed.get("message").asText()).isEqualTo("当前知识检索服务暂时不可用，请稍后重试。");
        assertThat(failed.has("error")).isFalse();
    }

    private DomainTurnTrace traceWithRehit(List<Long> rehitIds) {
        return new DomainTurnTrace("tool", null, null, List.of(), List.of(), rehitIds, Map.of(), List.of(), 0, 0,
                List.of(), 1);
    }
}
