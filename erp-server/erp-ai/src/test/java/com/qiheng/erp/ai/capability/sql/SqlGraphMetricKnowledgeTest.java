package com.qiheng.erp.ai.capability.sql;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.qiheng.erp.ai.capability.dataset.DatasetManager;
import com.qiheng.erp.ai.capability.dataset.DatasetRecord;
import com.qiheng.erp.ai.capability.dataset.SqlDataDescription;
import com.qiheng.erp.ai.capability.dataset.SqlDataField;
import com.qiheng.erp.ai.capability.knowledge.metric.MetricKnowledgeRuntime;
import com.qiheng.erp.ai.capability.knowledge.metric.domain.MetricDefinition;
import com.qiheng.erp.ai.capability.knowledge.metric.domain.MetricDependency;
import com.qiheng.erp.ai.infrastructure.config.properties.AiSqlProperties;
import com.qiheng.erp.ai.capability.knowledge.CommonKnowledgeProvider;
import com.qiheng.erp.ai.shared.query.SqlQueryColumn;
import com.qiheng.erp.ai.shared.schema.AuthorizedSchemaSnapshot;
import com.qiheng.erp.security.domain.dto.LoginUser;
import com.qiheng.erp.security.service.LoginUserService;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.ai.chat.messages.AssistantMessage;
import org.springframework.ai.chat.model.ChatModel;
import org.springframework.ai.chat.model.ChatResponse;
import org.springframework.ai.chat.model.Generation;
import org.springframework.ai.chat.prompt.Prompt;

import java.sql.Types;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/** 验证 SQL 生成和结果检查模型确实收到指标口径，且未授权表依赖不会泄露。 */
class SqlGraphMetricKnowledgeTest {

    private final ObjectMapper mapper = new ObjectMapper();
    private final SchemaProvider schemas = mock(SchemaProvider.class);
    private final ChatModel model = mock(ChatModel.class);
    private final ReadOnlySqlExecutor executor = mock(ReadOnlySqlExecutor.class);
    private final LoginUserService users = mock(LoginUserService.class);
    private final DatasetManager datasets = mock(DatasetManager.class);
    private TestSqlOperations operations;

    private static final List<SqlQueryColumn> COLUMNS = List.of(
            new SqlQueryColumn("id", "id", Types.BIGINT, "BIGINT", false));

    @BeforeEach
    void setUp() throws java.io.IOException {
        LoginUser user = new LoginUser();
        user.setUserId(7L);
        user.setPermissionCodes(List.of("ai:assistant:use", "warehouse:query"));
        when(users.findByUserId(7L)).thenReturn(user);
        when(schemas.provideFreshSnapshot(anyList())).thenReturn(AuthorizedSchemaSnapshot.of(
                "stock_bill(id, change_qty)", List.of(new AuthorizedSchemaSnapshot.Table(
                "stock_bill", "库存流水", "warehouse", false, "id")),
                Map.of("stock_bill", List.of(new AuthorizedSchemaSnapshot.Column("id", false, true),
                        new AuthorizedSchemaSnapshot.Column("change_qty", false, false),
                        new AuthorizedSchemaSnapshot.Column("confirmed_at", false, false)))));
        CommonKnowledgeProvider knowledge = CommonKnowledgeProvider.load();
        when(datasets.readStaged("ds_stage", 7L, 9L, 5)).thenReturn(List.of());
        when(datasets.get("ds_stage", 7L, 9L)).thenReturn(new DatasetRecord("ds_stage", "sql_run_test", 7, 9,
                "指标结果", COLUMNS, 1, true, "STAGED", null, null));
        when(datasets.approve(eq("ds_stage"), eq(7L), eq(9L), any(SqlDataDescription.class)))
                .thenReturn(new DatasetRecord("ds_stage", "sql_run_test", 7, 9, "指标结果", COLUMNS, 1,
                        true, "READY", null, new SqlDataDescription("指标结果", "每行一条", List.of(
                        new SqlDataField(0, "id", "编号")), "")));
        operations = new TestSqlOperations(schemas, knowledge, model, mapper, new DruidSqlGuard(), executor,
                new AiSqlProperties(null, true, 200, 5000, 10, 10), users, datasets, 3);
    }

    @Test
    void sqlGenerateAndInspectPromptsReceiveAuthorizedMetricKnowledgeOnly() {
        MetricDefinition definition = new MetricDefinition(1005L, "库存金额", "库存资金占用", "库存 × 参考价",
                List.of(new MetricDependency("受限依赖", List.of("stock_bill", "product"), "使用未授权表 product 的说明"),
                        new MetricDependency("授权依赖", List.of("stock_bill"), "按 confirmed_at 汇总 change_qty")),
                List.of("要求"), "元", "warehouse", 1, 1);
        var runtime = new MetricKnowledgeRuntime(MetricKnowledgeRuntime.AGENT_SQL,
                Map.of(1005L, definition), Set.of("stock_bill"), 12000);
        var input = new LinkedHashMap<String, Object>();
        input.put("sqlRunId", "sql_run_test");
        input.put("userId", 7L);
        input.put("conversationId", 9L);
        input.put("requirement", Map.of("goal", "计算库存金额", "dataRequirement", "LIMITED"));
        input.put("metricKnowledgeRuntime", runtime);
        when(model.call(any(Prompt.class))).thenReturn(reply(
                "{\"decision\":\"QUERY\",\"sql\":\"SELECT id FROM stock_bill\",\"needFullData\":false}"));

        var generated = operations.generate(operations.prepare(input));
        ArgumentCaptor<Prompt> generatePrompt = ArgumentCaptor.forClass(Prompt.class);
        verify(model).call(generatePrompt.capture());
        String generateText = generatePrompt.getValue().getContents();
        assertThat(generateText).contains("SQL 公共数据规则", "跨单位", "metricKnowledge", "库存 × 参考价", "授权依赖", "confirmed_at", "change_qty");
        assertThat(generateText).doesNotContain("受限依赖", "product", "使用未授权表 product");

        // 构造检查节点输入，继续携带可信指标上下文，结果检查模型应收到同一知识区
        var inspectWork = new LinkedHashMap<>(generated);
        inspectWork.put("datasetId", "ds_stage");
        inspectWork.put("columns", mapper.convertValue(COLUMNS, List.class));
        inspectWork.put("rowCount", 1);
        inspectWork.put("completed", true);
        inspectWork.put("limited", false);
        inspectWork.put("limitations", "");
        inspectWork.put("metricKnowledgeRuntime", runtime);
        when(model.call(any(Prompt.class))).thenReturn(reply(
                "{\"decision\":\"PASS\",\"message\":\"通过\",\"dataDescription\":{\"content\":\"库存金额\","
                        + "\"grain\":\"每行一条\",\"fields\":[{\"index\":0,\"meaning\":\"编号\"}],\"limitations\":\"\"}}"));
        operations.inspect(inspectWork);
        ArgumentCaptor<Prompt> prompts = ArgumentCaptor.forClass(Prompt.class);
        verify(model, org.mockito.Mockito.times(2)).call(prompts.capture());
        String inspectText = prompts.getAllValues().get(1).getContents();
        assertThat(inspectText).contains("SQL 公共数据规则", "跨单位", "metricKnowledge", "库存 × 参考价", "授权依赖", "confirmed_at");
        assertThat(inspectText).doesNotContain("受限依赖", "使用未授权表 product");
    }

    @Test
    void sqlSnapshotCannotBroadenUpstreamMetricAccess() {
        var runtime = new MetricKnowledgeRuntime(MetricKnowledgeRuntime.AGENT_SQL, Map.of(),
                Set.of("stock_bill"), 12000);
        var broader = AuthorizedSchemaSnapshot.of("", List.of(
                new AuthorizedSchemaSnapshot.Table("stock_bill", "库存流水", "warehouse", false, "id"),
                new AuthorizedSchemaSnapshot.Table("product", "商品", "product", false, "id")), Map.of());
        assertThat(runtime.withAuthorizedSchema(broader).authorizedTables()).containsExactly("stock_bill");
        assertThat(runtime.withAuthorizedSchema(AuthorizedSchemaSnapshot.empty()).authorizedTables()).isEmpty();
        assertThat(runtime.withAuthorizedTables(Set.of("product")).authorizedTables()).isEmpty();
        var upper = AuthorizedSchemaSnapshot.of("", List.of(
                new AuthorizedSchemaSnapshot.Table("STOCK_BILL", "库存流水", "warehouse", false, "id")),
                Map.of("STOCK_BILL", List.of(new AuthorizedSchemaSnapshot.Column("ID", false, true))));
        assertThat(runtime.withAuthorizedSchema(upper).authorizedTables()).containsExactly("stock_bill");
        var input = new LinkedHashMap<String, Object>();
        input.put("metricKnowledge", "过期内容");
        SqlNodeSupport.attachMetricKnowledge(input, Map.of(), AuthorizedSchemaSnapshot.empty());
        assertThat(input).doesNotContainKey("metricKnowledge");
    }

    private ChatResponse reply(String json) {
        return new ChatResponse(List.of(new Generation(new AssistantMessage(json))));
    }
}
