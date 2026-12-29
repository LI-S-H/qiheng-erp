package com.qiheng.erp.ai.agent.knowledge.guard;

import com.alibaba.cloud.ai.graph.OverAllState;
import com.alibaba.cloud.ai.graph.RunnableConfig;
import com.alibaba.cloud.ai.graph.agent.ReactAgent;
import com.alibaba.cloud.ai.graph.checkpoint.savers.redis.RedisSaver;
import com.alibaba.cloud.ai.graph.serializer.plain_text.jackson.SpringAIJacksonStateSerializer;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.qiheng.erp.ai.agent.knowledge.context.ProcessKnowledgeRuntime;
import com.qiheng.erp.ai.agent.knowledge.hook.ProcessStateHook;
import com.qiheng.erp.ai.infrastructure.config.properties.AiProcessKnowledgeProperties;
import com.qiheng.erp.ai.infrastructure.persistence.entity.AiProcessKnowledge;
import com.qiheng.erp.ai.infrastructure.persistence.mapper.AiProcessKnowledgeMapper;
import org.apache.ibatis.session.SqlSessionFactory;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestInstance;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.mybatis.spring.SqlSessionFactoryBean;
import org.mybatis.spring.SqlSessionTemplate;
import org.mybatis.spring.transaction.SpringManagedTransactionFactory;
import org.redisson.Redisson;
import org.redisson.config.Config;
import org.springframework.ai.chat.messages.AssistantMessage;
import org.springframework.ai.chat.model.ChatModel;
import org.springframework.ai.chat.model.ChatResponse;
import org.springframework.ai.chat.model.Generation;
import org.springframework.ai.chat.prompt.Prompt;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import reactor.core.publisher.Flux;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.Statement;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * P8 隔离真实 MySQL + 真实 Redis 集成测试：验证门禁从 MySQL 精确取规则、版本变化重新拦截，
 * 以及预算已满时临时记录经真实 RedisSaver 持久化后恢复放行。
 */
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
@EnabledIfEnvironmentVariable(named = "ERP_PROCESS_REAL_IT", matches = "true")
class ProcessGuardIT {

    private static final ObjectMapper MAPPER = new ObjectMapper();

    private String serverUrl;
    private String dbUser;
    private String dbPassword;
    private String database;
    private DriverManagerDataSource dataSource;
    private AiProcessKnowledgeMapper mapper;

    @BeforeAll
    void setUp() throws Exception {
        serverUrl = System.getenv("ERP_PROCESS_IT_URL");
        dbUser = System.getenv("ERP_PROCESS_IT_USERNAME");
        dbPassword = System.getenv("ERP_PROCESS_IT_PASSWORD");
        assertThat(serverUrl).isNotBlank();
        assertThat(dbUser).isNotBlank();
        assertThat(dbPassword).isNotBlank();
        String withoutDb = serverUrl.replaceFirst("/[^/?]+(\\?|$)", "/$1");
        String query = serverUrl.contains("?") ? serverUrl.substring(serverUrl.indexOf('?')) : "";
        String base = withoutDb.substring(0, withoutDb.indexOf('?')) + query;
        database = "erp_process_guard_it_" + UUID.randomUUID().toString().replace("-", "").substring(0, 12);
        try (Connection connection = DriverManager.getConnection(base, dbUser, dbPassword);
             Statement statement = connection.createStatement()) {
            statement.execute("CREATE DATABASE `" + database + "` CHARACTER SET utf8mb4");
        }
        String dbUrl = "jdbc:mysql://" + hostOf(serverUrl) + "/" + database + query;
        dataSource = new DriverManagerDataSource(dbUrl, dbUser, dbPassword);
        String sql = Files.readString(Path.of("..", "..", "docs", "database", "sql", "044_ai_process_knowledge.sql"),
                StandardCharsets.UTF_8);
        StringBuilder ddl = new StringBuilder();
        for (String line : sql.split("\\R")) {
            if (!line.trim().startsWith("--")) {
                ddl.append(line).append('\n');
            }
        }
        try (Connection connection = DriverManager.getConnection(dataSource.getUrl(), dbUser, dbPassword);
             Statement statement = connection.createStatement()) {
            statement.execute(ddl.toString().trim());
        }
        var factoryBean = new SqlSessionFactoryBean();
        factoryBean.setDataSource(dataSource);
        factoryBean.setTransactionFactory(new SpringManagedTransactionFactory());
        var configuration = new org.apache.ibatis.session.Configuration();
        configuration.setMapUnderscoreToCamelCase(true);
        configuration.addMapper(AiProcessKnowledgeMapper.class);
        factoryBean.setConfiguration(configuration);
        SqlSessionFactory factory = factoryBean.getObject();
        mapper = new SqlSessionTemplate(factory).getMapper(AiProcessKnowledgeMapper.class);
    }

    @AfterAll
    void tearDown() {
        try (Connection connection = DriverManager.getConnection("jdbc:mysql://" + hostOf(serverUrl) + "/?",
                dbUser, dbPassword); Statement statement = connection.createStatement()) {
            statement.execute("DROP DATABASE IF EXISTS `" + database + "`");
        } catch (Exception ignored) {
            // 隔离库清理失败不覆盖测试结果
        }
    }

    private String hostOf(String url) {
        String rest = url.substring("jdbc:mysql://".length());
        int slash = rest.indexOf('/');
        return slash < 0 ? rest : rest.substring(0, slash);
    }

    private long insertRule(String type, String processCode, String operationCode, String name, String content) {
        AiProcessKnowledge row = new AiProcessKnowledge().setKnowledgeType(type).setProcessCode(processCode)
                .setOperationCode(operationCode).setName(name).setAliases(List.of()).setDescription("说明")
                .setContent(content).setVersion(1).setStatus(1);
        mapper.insertDocument(row);
        return row.getId();
    }

    @Test
    void realMysqlRulesAndRedisTempRecordDriveGateDecisions() throws Exception {
        insertRule("PROCESS", "PURCHASE_ORDER", "", "采购订单流程", "采购订单从草稿到入库完成。");
        long operationId = insertRule("OPERATION", "PURCHASE_ORDER", "CANCEL", "取消采购订单",
                "仅草稿状态可以取消采购订单。");
        var properties = new AiProcessKnowledgeProperties(true, "ai_process_knowledge", null, null, null, null,
                null, new AiProcessKnowledgeProperties.Context(10000, 2000, 6000), null);
        var guard = new ProcessKnowledgeGuard(mapper, new ProcessOperationRegistry(null), properties);
        var runtime = new ProcessKnowledgeRuntime(ProcessKnowledgeRuntime.AGENT_MAIN, Map.of(), 10000, 2000,
                List.of(), true, java.util.Set.of(), java.util.Set.of(), List.of());
        Map<String, Object> args = Map.of("orderId", "1001");

        var first = guard.check("cancel_purchase_order", args, runtime, "run-real");
        assertThat(first.allowed()).isFalse();
        assertThat(first.status()).isEqualTo("NEED_PREREQUISITE_KNOWLEDGE");
        assertThat(first.content()).contains("仅草稿状态可以取消采购订单");
        assertThat(runtime.contextMap()).hasSize(2);
        assertThat(guard.check("cancel_purchase_order", args, runtime, "run-real").allowed()).isTrue();

        // 真实 MySQL 版本更新后门禁重新拦截并准入新版本
        int updated = mapper.updateContentAndBumpVersion(operationId, "取消采购订单", List.of(), "说明",
                "新版规则：已入库不可取消。", 1, 1);
        assertThat(updated).isEqualTo(1);
        var changed = guard.check("cancel_purchase_order", args, runtime, "run-real");
        assertThat(changed.allowed()).isFalse();
        assertThat(changed.content()).contains("新版规则：已入库不可取消");
        assertThat(runtime.contextMap().values()).anyMatch(item -> item.id() == operationId && item.version() == 2);
        assertThat(guard.check("cancel_purchase_order", args, runtime, "run-real").allowed()).isTrue();

        // 预算已满：不写 Map，临时记录经真实 RedisSaver 持久化后在新运行时放行
        insertRule("OPERATION", "PURCHASE_ORDER", "CREATE", "创建采购订单", "规则".repeat(200));
        var smallGuard = new ProcessKnowledgeGuard(mapper, new ProcessOperationRegistry(null),
                new AiProcessKnowledgeProperties(true, "ai_process_knowledge", null, null, null, null, null,
                        new AiProcessKnowledgeProperties.Context(100, 0, 6000), null));
        var smallRuntime = new ProcessKnowledgeRuntime(ProcessKnowledgeRuntime.AGENT_MAIN,
                Map.of(operationId, runtime.contextMap().get(operationId)), 100, 0, List.of(), true,
                java.util.Set.of(), java.util.Set.of(), List.of());
        Map<String, Object> createArgs = Map.of("supplierId", "5", "warehouseId", "6", "items", List.of());
        var budgetFull = smallGuard.check("prepare_purchase_order_draft", createArgs, smallRuntime, "run-real");
        assertThat(budgetFull.allowed()).isFalse();
        assertThat(budgetFull.temporaryProvided()).isTrue();
        assertThat(smallRuntime.contextMap()).hasSize(1);

        Config redisConfig = new Config();
        redisConfig.useSingleServer().setAddress(System.getenv().getOrDefault("ERP_PROCESS_REDIS_URL",
                "redis://127.0.0.1:6379"));
        var redis = Redisson.create(redisConfig);
        try {
            var saver = RedisSaver.builder().redisson(redis)
                    .stateSerializer(new SpringAIJacksonStateSerializer(OverAllState::new)).build();
            ChatModel model = mock(ChatModel.class);
            when(model.stream(any(Prompt.class))).thenReturn(
                    Flux.just(new ChatResponse(List.of(new Generation(new AssistantMessage("完成"))))));
            ReactAgent agent = ReactAgent.builder().name("process-guard-it").model(model)
                    .systemPrompt("你是启衡 ERP 主智能体。").hooks(new ProcessStateHook()).saver(saver)
                    .releaseThread(false).build();
            var config = RunnableConfig.builder().threadId("process-guard-it:" + UUID.randomUUID())
                    .addMetadata(ProcessKnowledgeRuntime.METADATA_KEY, smallRuntime)
                    .addMetadata("runId", "run-real").build();
            agent.stream("测试", config).collectList().block(Duration.ofSeconds(20));

            var restartedSaver = RedisSaver.builder().redisson(redis)
                    .stateSerializer(new SpringAIJacksonStateSerializer(OverAllState::new)).build();
            Map<String, Object> state = restartedSaver.get(config).orElseThrow().getState();
            assertThat(state).containsKey(ProcessKnowledgeRuntime.GUARD_TEMP_STATE_KEY);
            var restoredRuntime = smallGuard.runtimeFromState(state, MAPPER);
            assertThat(restoredRuntime.guardTempStateMap()).isNotEmpty();
            var allowed = smallGuard.check("prepare_purchase_order_draft", createArgs, restoredRuntime, "run-real");
            assertThat(allowed.allowed()).isTrue();
            // 预检/确认阶段保留临时凭证，真正执行成功后消费清理
            assertThat(restoredRuntime.guardTempStateMap()).isNotEmpty();
            smallGuard.consumeTemp(restoredRuntime, "prepare_purchase_order_draft", createArgs);
            assertThat(restoredRuntime.guardTempStateMap()).isEmpty();
        } finally {
            redis.shutdown();
        }
    }
}
