package com.qiheng.erp.ai.business.order.confirmation;

import com.alibaba.cloud.ai.graph.OverAllState;
import com.alibaba.cloud.ai.graph.RunnableConfig;
import com.alibaba.cloud.ai.graph.agent.ReactAgent;
import com.alibaba.cloud.ai.graph.checkpoint.Checkpoint;
import com.alibaba.cloud.ai.graph.checkpoint.savers.redis.RedisSaver;
import com.alibaba.cloud.ai.graph.serializer.plain_text.jackson.SpringAIJacksonStateSerializer;
import com.baomidou.mybatisplus.core.MybatisConfiguration;
import com.baomidou.mybatisplus.core.toolkit.GlobalConfigUtils;
import com.baomidou.mybatisplus.extension.spring.MybatisSqlSessionFactoryBean;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.github.yulichang.injector.MPJSqlInjector;
import com.qiheng.erp.ai.agent.knowledge.guard.ProcessKnowledgeGuard;
import com.qiheng.erp.ai.agent.knowledge.guard.ProcessOperationRegistry;
import com.qiheng.erp.ai.agent.main.MainAgentService;
import com.qiheng.erp.ai.business.conversation.ConversationMessageStore;
import com.qiheng.erp.ai.business.order.purchase.PurchaseConfirmationKeys;
import com.qiheng.erp.ai.business.order.purchase.PurchaseDraftConfirmRequest;
import com.qiheng.erp.ai.business.order.purchase.PurchaseOrderConfirmationStrategy;
import com.qiheng.erp.ai.capability.sql.PermissionCodes;
import com.qiheng.erp.ai.infrastructure.config.properties.AiProcessKnowledgeProperties;
import com.qiheng.erp.ai.infrastructure.persistence.entity.AiConversation;
import com.qiheng.erp.ai.infrastructure.persistence.entity.AiProcessKnowledge;
import com.qiheng.erp.ai.infrastructure.persistence.mapper.AiAgentTraceMapper;
import com.qiheng.erp.ai.infrastructure.persistence.mapper.AiConversationMapper;
import com.qiheng.erp.ai.infrastructure.persistence.mapper.AiProcessKnowledgeMapper;
import com.qiheng.erp.ai.shared.agent.AgentRunResumePort;
import com.qiheng.erp.ai.shared.agent.ConfirmationApplier;
import com.qiheng.erp.ai.shared.agent.ConfirmationLease;
import com.qiheng.erp.common.exception.BizException;
import com.qiheng.erp.common.operation.BizOperationReceiptStore;
import com.qiheng.erp.common.operation.mapper.BizOperationReceiptMapper;
import com.qiheng.erp.common.util.BillNoGenerator;
import com.qiheng.erp.product.mapper.ProductMapper;
import com.qiheng.erp.purchase.domain.purchaseorder.dto.PurchaseOrderCreateDto;
import com.qiheng.erp.purchase.domain.purchaseorder.dto.PurchaseOrderItemDto;
import com.qiheng.erp.purchase.domain.purchaseorder.vo.PurchaseOrderDetailVo;
import com.qiheng.erp.purchase.mapper.PurchaseOrderItemMapper;
import com.qiheng.erp.purchase.mapper.PurchaseOrderMapper;
import com.qiheng.erp.purchase.mapper.SupplierMapper;
import com.qiheng.erp.purchase.mapper.SupplierProductMapper;
import com.qiheng.erp.purchase.service.IPurchaseOrderService;
import com.qiheng.erp.purchase.service.impl.PurchaseOrderItemServiceImpl;
import com.qiheng.erp.purchase.service.impl.PurchaseOrderServiceImpl;
import com.qiheng.erp.purchase.service.support.ScoreRecalcPendingService;
import com.qiheng.erp.returnorder.domain.port.ReturnOrderApprovalSummaryProvider;
import com.qiheng.erp.security.domain.dto.LoginUser;
import com.qiheng.erp.security.service.LoginUserService;
import com.qiheng.erp.warehouse.mapper.InboundBillMapper;
import com.qiheng.erp.warehouse.mapper.WarehouseMapper;
import com.qiheng.erp.warehouse.service.support.SourceOperationLockSupport;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestInstance;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.mybatis.spring.SqlSessionTemplate;
import org.redisson.Redisson;
import org.redisson.config.Config;
import org.springframework.ai.chat.messages.AssistantMessage;
import org.springframework.ai.chat.messages.ToolResponseMessage;
import org.springframework.ai.chat.model.ChatModel;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.test.util.ReflectionTestUtils;
import reactor.core.publisher.Flux;

import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.mockStatic;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * 第二轮隔离真实全链路：随机 MySQL 库内使用真实采购表、真实采购服务/MyBatis Mapper、真实业务回执、
 * 真实 MySQL 流程门禁规则、真实 Redis 检查点与真实 ai_agent_trace 表，覆盖人工确认权限、门禁阻断、
 * 创建落库次数、重复确认、回执恢复与驳回。只读开发库结构脚本，不触碰开发库与主索引。
 *
 * <p>真实组件：MySQL 表与事务、PurchaseOrderServiceImpl/PurchaseOrderItemServiceImpl、
 * BizOperationReceiptStore、ProcessKnowledgeGuard、RedisSaver、AiAgentTraceMapper。
 * 替身组件：模型 ChatModel、会话锁/恢复运行端口（AgentRunResumePort）、
 * LoginUserService/AiConversationMapper/ConversationMessageStore、单号生成器与外部事件/评分端口。</p>
 */
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
@EnabledIfEnvironmentVariable(named = "ERP_PROCESS_REAL_IT", matches = "true")
class OrderConfirmationPurchaseChainIT {

    private static final ObjectMapper MAPPER = new ObjectMapper();
    private static final long USER_ID = 1L;
    private static final long NO_PERMISSION_USER_ID = 2L;
    private static final String RUN_ID = "run-purchase-chain";

    private String serverUrl;
    private String dbUser;
    private String dbPassword;
    private String database;
    private String dbUrl;
    private DriverManagerDataSource dataSource;
    private JdbcTemplate jdbc;
    private AiProcessKnowledgeMapper knowledgeMapper;
    private AiAgentTraceMapper traceMapper;
    private ProcessKnowledgeGuard processGuard;
    private IPurchaseOrderService purchaseOrders;
    private BizOperationReceiptStore receiptStore;
    private RedisSaver saver;
    private org.redisson.api.RedissonClient redis;
    private ReactAgent agent;
    private OrderConfirmationService service;
    private long conversationId;
    private String threadId;
    private RunnableConfig config;
    private LoginUser completeUser;
    private LoginUser readOnlyUser;
    private final java.util.concurrent.atomic.AtomicReference<LoginUser> effectiveUser =
            new java.util.concurrent.atomic.AtomicReference<>();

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
        database = "erp_purchase_chain_it_" + UUID.randomUUID().toString().replace("-", "").substring(0, 12);
        try (Connection connection = DriverManager.getConnection(base, dbUser, dbPassword);
             Statement statement = connection.createStatement()) {
            statement.execute("CREATE DATABASE `" + database + "` CHARACTER SET utf8mb4");
        }
        dbUrl = "jdbc:mysql://" + hostOf(serverUrl) + "/" + database + query;
        dataSource = new DriverManagerDataSource(dbUrl, dbUser, dbPassword);
        jdbc = new JdbcTemplate(dataSource);
        createSchema();
        seedMasterData();

        MybatisConfiguration configuration = new MybatisConfiguration();
        configuration.setMapUnderscoreToCamelCase(true);
        com.baomidou.mybatisplus.core.config.GlobalConfig globalConfig = buildGlobalConfig();
        GlobalConfigUtils.setGlobalConfig(configuration, globalConfig);
        configuration.addInterceptor(new com.github.yulichang.interceptor.MPJInterceptor());
        configuration.addMapper(PurchaseOrderMapper.class);
        configuration.addMapper(PurchaseOrderItemMapper.class);
        configuration.addMapper(SupplierMapper.class);
        configuration.addMapper(SupplierProductMapper.class);
        configuration.addMapper(ProductMapper.class);
        configuration.addMapper(WarehouseMapper.class);
        configuration.addMapper(InboundBillMapper.class);
        configuration.addMapper(BizOperationReceiptMapper.class);
        configuration.addMapper(AiProcessKnowledgeMapper.class);
        configuration.addMapper(AiAgentTraceMapper.class);
        MybatisSqlSessionFactoryBean factoryBean = new MybatisSqlSessionFactoryBean();
        factoryBean.setDataSource(dataSource);
        factoryBean.setConfiguration(configuration);
        factoryBean.setGlobalConfig(globalConfig);
        SqlSessionTemplate sessionTemplate = new SqlSessionTemplate(factoryBean.getObject());

        PurchaseOrderMapper purchaseOrderMapper = sessionTemplate.getMapper(PurchaseOrderMapper.class);
        PurchaseOrderItemMapper purchaseOrderItemMapper = sessionTemplate.getMapper(PurchaseOrderItemMapper.class);
        SupplierMapper supplierMapper = sessionTemplate.getMapper(SupplierMapper.class);
        SupplierProductMapper supplierProductMapper = sessionTemplate.getMapper(SupplierProductMapper.class);
        ProductMapper productMapper = sessionTemplate.getMapper(ProductMapper.class);
        WarehouseMapper warehouseMapper = sessionTemplate.getMapper(WarehouseMapper.class);
        InboundBillMapper inboundBillMapper = sessionTemplate.getMapper(InboundBillMapper.class);
        receiptStore = new BizOperationReceiptStore(sessionTemplate.getMapper(BizOperationReceiptMapper.class));
        knowledgeMapper = sessionTemplate.getMapper(AiProcessKnowledgeMapper.class);
        traceMapper = sessionTemplate.getMapper(AiAgentTraceMapper.class);
        purchaseOrders = realPurchaseOrderService(purchaseOrderMapper, purchaseOrderItemMapper, supplierMapper,
                supplierProductMapper, productMapper, warehouseMapper, inboundBillMapper);

        AiProcessKnowledgeProperties properties = new AiProcessKnowledgeProperties(true, "ai_process_knowledge",
                null, null, null, null, null,
                new AiProcessKnowledgeProperties.Context(10000, 2000, 6000), null);
        processGuard = new ProcessKnowledgeGuard(knowledgeMapper, new ProcessOperationRegistry(null), properties);

        Config redisConfig = new Config();
        redisConfig.useSingleServer().setAddress(System.getenv().getOrDefault("ERP_PROCESS_REDIS_URL",
                "redis://127.0.0.1:6379"));
        redis = Redisson.create(redisConfig);
        saver = RedisSaver.builder().redisson(redis)
                .stateSerializer(new SpringAIJacksonStateSerializer(OverAllState::new)).build();
        ChatModel model = mock(ChatModel.class);
        agent = ReactAgent.builder().name("purchase-chain-it").model(model)
                .systemPrompt("你是启衡 ERP 主智能体。").saver(saver).releaseThread(false).build();

        conversationId = Math.abs(UUID.randomUUID().getLeastSignificantBits() / 2);
        threadId = "main:" + USER_ID + ":" + conversationId;
        config = RunnableConfig.builder().threadId(threadId).build();

        completeUser = user(USER_ID, List.of("ai:assistant:use", "purchase:create"));
        readOnlyUser = user(USER_ID, List.of("ai:assistant:use"));
        effectiveUser.set(completeUser);
        AiConversationMapper conversations = mock(AiConversationMapper.class);
        when(conversations.selectOwned(eq(conversationId), any(Long.class))).thenReturn(new AiConversation());
        LoginUserService users = mock(LoginUserService.class);
        when(users.findByUserId(USER_ID)).thenAnswer(invocation -> effectiveUser.get());
        when(users.findByUserId(NO_PERMISSION_USER_ID)).thenReturn(readOnlyUser);
        ConversationMessageStore messages = mock(ConversationMessageStore.class);
        AgentRunResumePort runs = new AgentRunResumePort() {
            @Override
            public String currentRunIdForUser(long userId, long convId) {
                return RUN_ID;
            }

            @Override
            public Flux<com.alibaba.cloud.ai.graph.NodeOutput> resumeAfterConfirmation(
                    long userId, long convId, String runId, ConfirmationApplier applier) {
                return Flux.never();
            }

            @Override
            public ConfirmationLease acquireConfirmationLease(long userId, long convId, String runId) {
                Checkpoint checkpoint = saver.get(config).orElseThrow();
                return new ConfirmationLease() {
                    @Override
                    public RunnableConfig config() {
                        return config;
                    }

                    @Override
                    public Checkpoint checkpoint() {
                        return checkpoint;
                    }

                    @Override
                    public Flux<com.alibaba.cloud.ai.graph.NodeOutput> startRun() {
                        return Flux.never();
                    }

                    @Override
                    public void release() {
                    }
                };
            }
        };
        service = new OrderConfirmationService(agent, saver, runs, conversations, users, MAPPER, messages,
                List.of(new PurchaseOrderConfirmationStrategy()), receiptStore, purchaseOrders, processGuard,
                traceMapper);
    }

    @AfterAll
    void tearDown() {
        try {
            if (redis != null) {
                redis.getKeys().deleteByPattern("*" + threadId + "*");
                redis.shutdown();
            }
        } catch (Exception ignored) {
            // Redis 清理失败不覆盖测试结果
        }
        try (Connection connection = DriverManager.getConnection("jdbc:mysql://" + hostOf(serverUrl) + "/?",
                dbUser, dbPassword); Statement statement = connection.createStatement()) {
            statement.execute("DROP DATABASE IF EXISTS `" + database + "`");
        } catch (Exception ignored) {
            // 隔离库清理失败不覆盖测试结果
        }
    }

    private com.baomidou.mybatisplus.core.config.GlobalConfig buildGlobalConfig() {
        com.baomidou.mybatisplus.core.config.GlobalConfig globalConfig =
                new com.baomidou.mybatisplus.core.config.GlobalConfig();
        globalConfig.setBanner(false);
        globalConfig.setSqlInjector(new MPJSqlInjector());
        com.baomidou.mybatisplus.core.config.GlobalConfig.DbConfig dbConfig =
                new com.baomidou.mybatisplus.core.config.GlobalConfig.DbConfig();
        dbConfig.setIdType(com.baomidou.mybatisplus.annotation.IdType.ASSIGN_ID);
        dbConfig.setLogicDeleteField("deleted");
        dbConfig.setLogicDeleteValue("1");
        dbConfig.setLogicNotDeleteValue("0");
        globalConfig.setDbConfig(dbConfig);
        return globalConfig;
    }

    private IPurchaseOrderService realPurchaseOrderService(PurchaseOrderMapper orderMapper,
                                                           PurchaseOrderItemMapper itemMapper,
                                                           SupplierMapper supplierMapper,
                                                           SupplierProductMapper supplierProductMapper,
                                                           ProductMapper productMapper,
                                                           WarehouseMapper warehouseMapper,
                                                           InboundBillMapper inboundBillMapper) {
        PurchaseOrderServiceImpl service = new PurchaseOrderServiceImpl();
        PurchaseOrderItemServiceImpl itemService = new PurchaseOrderItemServiceImpl();
        ReflectionTestUtils.setField(itemService, "baseMapper", itemMapper);
        ReflectionTestUtils.setField(service, "baseMapper", orderMapper);
        ReflectionTestUtils.setField(service, "purchaseOrderMapper", orderMapper);
        ReflectionTestUtils.setField(service, "purchaseOrderItemMapper", itemMapper);
        ReflectionTestUtils.setField(service, "purchaseOrderItemService", itemService);
        ReflectionTestUtils.setField(service, "supplierMapper", supplierMapper);
        ReflectionTestUtils.setField(service, "warehouseMapper", warehouseMapper);
        ReflectionTestUtils.setField(service, "productMapper", productMapper);
        ReflectionTestUtils.setField(service, "supplierProductMapper", supplierProductMapper);
        ReflectionTestUtils.setField(service, "inboundBillMapper", inboundBillMapper);
        ReflectionTestUtils.setField(service, "inboundBillItemMapper", mock(com.qiheng.erp.warehouse.mapper
                .InboundBillItemMapper.class));
        ReflectionTestUtils.setField(service, "sourceOperationLockSupport", mock(SourceOperationLockSupport.class));
        BillNoGenerator billNoGenerator = mock(BillNoGenerator.class);
        String day = java.time.LocalDate.now().format(java.time.format.DateTimeFormatter.ofPattern("yyyyMMdd"));
        when(billNoGenerator.nextNo(eq("PO"), any())).thenReturn("PO" + day + "00001", "PO" + day + "00002",
                "PO" + day + "00003");
        ReflectionTestUtils.setField(service, "billNoGenerator", billNoGenerator);
        ReturnOrderApprovalSummaryProvider returnProvider = mock(ReturnOrderApprovalSummaryProvider.class);
        when(returnProvider.summarize(any(), any())).thenReturn(Map.of());
        ReflectionTestUtils.setField(service, "returnOrderApprovalSummaryProvider", returnProvider);
        ReflectionTestUtils.setField(service, "applicationEventPublisher", mock(ApplicationEventPublisher.class));
        @SuppressWarnings("unchecked")
        var scoreProvider = (org.springframework.beans.factory.ObjectProvider<ScoreRecalcPendingService>)
                mock(org.springframework.beans.factory.ObjectProvider.class);
        ReflectionTestUtils.setField(service, "scorePendingServiceProvider", scoreProvider);
        ReflectionTestUtils.setField(service, "operationReceiptStore", receiptStore);
        ReflectionTestUtils.setField(service, "transactionManager", new DataSourceTransactionManager(dataSource));
        return service;
    }

    private void createSchema() throws Exception {
        String schema = Files.readString(Path.of("..", "..", "docs", "database", "init", "01-schema.sql"),
                StandardCharsets.UTF_8);
        String knowledgeSql = Files.readString(Path.of("..", "..", "docs", "database", "sql",
                "044_ai_process_knowledge.sql"), StandardCharsets.UTF_8);
        List<String> statements = new ArrayList<>(extractTables(schema, Set.of("supplier", "warehouse", "product",
                "supplier_product", "purchase_order", "purchase_order_item", "inbound_bill", "biz_operation_receipt",
                "ai_agent_trace")));
        String cleanedKnowledge = knowledgeSql.lines().filter(line -> !line.trim().startsWith("--"))
                .reduce("", (a, b) -> a + b + "\n").trim();
        statements.add(cleanedKnowledge);
        try (Connection connection = DriverManager.getConnection(dbUrl, dbUser, dbPassword);
             Statement statement = connection.createStatement()) {
            for (String ddl : statements) {
                if (!ddl.isBlank()) {
                    statement.execute(ddl);
                }
            }
        }
    }

    private List<String> extractTables(String schema, Set<String> names) {
        List<String> statements = new ArrayList<>();
        String[] lines = schema.split("\\R");
        for (int index = 0; index < lines.length; index++) {
            String line = lines[index];
            if (!line.startsWith("CREATE TABLE `")) {
                continue;
            }
            int close = line.indexOf('`', "CREATE TABLE `".length());
            String name = line.substring("CREATE TABLE `".length(), close);
            int end = index;
            while (end < lines.length && !lines[end].startsWith(") ENGINE=")) {
                end++;
            }
            if (names.contains(name)) {
                statements.add(String.join("\n", java.util.Arrays.copyOfRange(lines, index, end + 1)));
            }
            index = end;
        }
        return statements;
    }

    private void seedMasterData() {
        jdbc.update("INSERT INTO supplier (id,supplier_code,supplier_name,status,deleted) VALUES (5,'S00001','测试供应商',1,0)");
        jdbc.update("INSERT INTO warehouse (id,warehouse_code,warehouse_name,status,deleted) VALUES (6,'W00001','测试仓库',1,0)");
        jdbc.update("INSERT INTO product (id,product_code,product_name,unit_name,quantity_precision,status,deleted) "
                + "VALUES (4,'P00001','测试商品','个',0,1,0)");
        jdbc.update("INSERT INTO supplier_product (id,supplier_id,product_id,latest_purchase_price,status,deleted) "
                + "VALUES (7,5,4,1000,1,0)");
    }

    private LoginUser user(long userId, List<String> permissions) {
        LoginUser user = new LoginUser();
        user.setUserId(userId);
        user.setRealName("测试用户" + userId);
        user.setPermissionCodes(permissions);
        return user;
    }

    private Map<String, Object> purchaseParams() {
        Map<String, Object> params = new LinkedHashMap<>();
        params.put("supplierId", "5");
        params.put("warehouseId", "6");
        params.put("expectedArrivalDate", "2026-12-31");
        params.put("remark", "自动化集成确认");
        Map<String, Object> item = new LinkedHashMap<>();
        item.put("supplierProductId", "7");
        item.put("productId", "4");
        item.put("quantityPrecision", 0);
        item.put("quantity", new BigDecimal("2"));
        item.put("unitPrice", new BigDecimal("10.00"));
        item.put("remark", "");
        params.put("items", List.of(item));
        return params;
    }

    private PurchaseOrderCreateDto createDto(String operationKey) {
        PurchaseOrderCreateDto dto = new PurchaseOrderCreateDto();
        dto.setIdempotencyKey(operationKey);
        dto.setSupplierId("5");
        dto.setWarehouseId("6");
        dto.setExpectedArrivalDate(java.time.LocalDate.of(2026, 12, 31));
        dto.setRemark("自动化集成确认");
        PurchaseOrderItemDto item = new PurchaseOrderItemDto();
        item.setSupplierProductId("7");
        item.setProductId("4");
        item.setQuantityPrecision(0);
        item.setQuantity(new BigDecimal("2"));
        item.setUnitPrice(new BigDecimal("10.00"));
        item.setRemark("");
        dto.setItems(List.of(item));
        return dto;
    }

    private AssistantMessage.ToolCall purchaseCall(String callId) throws Exception {
        String args = MAPPER.writeValueAsString(Map.of("request", purchaseParams()));
        return new AssistantMessage.ToolCall(callId, "function", "prepare_purchase_order_draft", args);
    }

    private void seedPending(String callId, Map<String, Object> existingState) throws Exception {
        AssistantMessage.ToolCall call = purchaseCall(callId);
        Map<String, Object> state = new LinkedHashMap<>();
        if (existingState != null) {
            state.putAll(existingState);
        }
        state.remove("messages");
        state.put("messages", List.of(AssistantMessage.builder().content("").toolCalls(List.of(call)).build()));
        Checkpoint checkpoint = Checkpoint.builder().id(UUID.randomUUID().toString()).nodeId("model")
                .nextNodeId("_AGENT_HOOK_HITL").state(state).build();
        saver.put(config, checkpoint);
        Checkpoint stored = saver.get(config).orElseThrow();
        assertThat(stored.getNextNodeId()).startsWith("_AGENT_HOOK_HITL");
    }

    private Map<String, Object> currentState() {
        return saver.get(config).orElseThrow().getState();
    }

    private long count(String table) {
        Long value = jdbc.queryForObject("SELECT COUNT(*) FROM `" + table + "`", Long.class);
        return value == null ? 0L : value;
    }

    private List<JsonNode> guardTraces() throws Exception {
        List<JsonNode> result = new ArrayList<>();
        for (AiAgentTraceMapper.TraceEvent event : traceMapper.selectEvents(USER_ID, conversationId, RUN_ID,
                "MAIN")) {
            if ("PROCESS_GUARD".equals(event.eventType())) {
                result.add(MAPPER.readTree(event.content()));
            }
        }
        return result;
    }

    private void insertRuleIfAbsent(String type, String operationCode, String name, String content) {
        long exists = jdbc.queryForObject("SELECT COUNT(*) FROM ai_process_knowledge WHERE knowledge_type=? "
                + "AND process_code='PURCHASE_ORDER' AND operation_code=?", Long.class, type, operationCode);
        if (exists == 0) {
            AiProcessKnowledge row = new AiProcessKnowledge().setKnowledgeType(type)
                    .setProcessCode("PURCHASE_ORDER").setOperationCode(operationCode).setName(name)
                    .setAliases(List.of()).setDescription("说明").setContent(content).setVersion(1).setStatus(1);
            knowledgeMapper.insertDocument(row);
        }
    }

    @Test
    void realPurchaseConfirmationChainWithGuardPermissionReceiptRecoveryAndReject() throws Exception {
        try (var userContext = mockStatic(com.qiheng.erp.security.context.UserContext.class)) {
            userContext.when(com.qiheng.erp.security.context.UserContext::requireCurrentUser)
                    .thenReturn(completeUser);

            // 1) 缺规则：门禁阻断，真实采购表与回执零副作用
            seedPending("call-missing-rules", Map.of());
            var missingRules = service.confirmPurchaseCreateForUser(USER_ID, conversationId, "call-missing-rules",
                    new PurchaseDraftConfirmRequest(PurchaseDraftConfirmRequest.DECISION_APPROVE, null,
                            purchaseParams(), null, null));
            assertThat(missingRules.response().outcome()).isEqualTo("FAILED_REPORTED");
            assertThat(missingRules.response().confirmationStatus()).isEqualTo("RESOLVED");
            assertZeroPurchaseWrites();
            List<JsonNode> traces = guardTraces();
            assertThat(traces).hasSize(1);
            assertThat(traces.getFirst().path("allowed").asBoolean()).isFalse();
            assertThat(traces.getFirst().path("executed").asBoolean()).isFalse();
            assertThat(traces.getFirst().path("outcome").asText()).isEqualTo("BLOCKED");

            // 2) 补齐规则后首次确认：门禁先返回规则并准入，不执行业务
            insertRuleIfAbsent("PROCESS", "", "采购订单流程", "采购订单从草稿开始，支持提交、审核与入库。");
            insertRuleIfAbsent("OPERATION", "CREATE", "创建采购订单", "创建采购订单必须选择可用供应商、仓库、商品和数量。");
            seedPending("call-gate-admit", currentState());
            var admitted = service.confirmPurchaseCreateForUser(USER_ID, conversationId, "call-gate-admit",
                    new PurchaseDraftConfirmRequest(PurchaseDraftConfirmRequest.DECISION_APPROVE, null,
                            purchaseParams(), null, null));
            assertThat(admitted.response().outcome()).isEqualTo("FAILED_REPORTED");
            assertZeroPurchaseWrites();
            traces = guardTraces();
            assertThat(traces).hasSize(2);
            assertThat(traces.get(1).path("allowed").asBoolean()).isFalse();
            assertThat(traces.get(1).path("executed").asBoolean()).isFalse();
            Map<String, Object> admittedState = currentState();
            assertThat(admittedState).containsKey("processContext");

            // 3) 规则已准入后人工确认：真实采购表与真实业务回执各写入 1 次
            seedPending("call-created", admittedState);
            var created = service.confirmPurchaseCreateForUser(USER_ID, conversationId, "call-created",
                    new PurchaseDraftConfirmRequest(PurchaseDraftConfirmRequest.DECISION_APPROVE, null,
                            purchaseParams(), null, null));
            assertThat(created.response().outcome()).isEqualTo("CONFIRMED");
            assertThat(created.response().orderNo()).startsWith("PO");
            assertThat(count("purchase_order")).isEqualTo(1);
            assertThat(count("purchase_order_item")).isEqualTo(1);
            assertThat(count("biz_operation_receipt")).isEqualTo(1);
            String orderId = jdbc.queryForObject("SELECT CAST(id AS CHAR) FROM purchase_order LIMIT 1", String.class);
            String receiptKey = PurchaseConfirmationKeys.createOperationKey(conversationId, "call-created");
            Map<String, Object> receipt = jdbc.queryForMap("SELECT request_hash,business_id,business_no,execution_result "
                    + "FROM biz_operation_receipt WHERE operation_key=?", receiptKey);
            assertThat(String.valueOf(receipt.get("business_id"))).isEqualTo(orderId);
            assertThat(String.valueOf(receipt.get("execution_result"))).contains("\"finalParams\"");
            traces = guardTraces();
            assertThat(traces).hasSize(3);
            assertThat(traces.get(2).path("stage").asText()).isEqualTo("confirmation_direct");
            assertThat(traces.get(2).path("allowed").asBoolean()).isTrue();
            assertThat(traces.get(2).path("executed").asBoolean()).isTrue();
            assertThat(traces.get(2).path("outcome").asText()).isEqualTo("CREATED");

            // 4) 重复确认：幂等返回已确认，不再写采购表/明细/回执，也不重复追加 Trace
            Map<String, Object> createdState = currentState();
            var duplicate = service.confirmPurchaseCreateForUser(USER_ID, conversationId, "call-created",
                    new PurchaseDraftConfirmRequest(PurchaseDraftConfirmRequest.DECISION_APPROVE, null,
                            purchaseParams(), null, null));
            assertThat(duplicate.response().outcome()).isEqualTo("ALREADY_CONFIRMED");
            assertThat(duplicate.response().alreadyResolved()).isTrue();
            assertThat(count("purchase_order")).isEqualTo(1);
            assertThat(count("purchase_order_item")).isEqualTo(1);
            assertThat(count("biz_operation_receipt")).isEqualTo(1);
            assertThat(guardTraces()).hasSize(3);

            // 5) 确认恢复：业务已真实落库并存在回执但 Checkpoint 仍待确认，复用回执不再创建订单
            String recoveryKey = PurchaseConfirmationKeys.createOperationKey(conversationId, "call-recovery");
            var preExecuted = purchaseOrders.createDraftFromConfirmation(createDto(recoveryKey));
            assertThat(preExecuted.getPurchaseOrderId()).isNotNull();
            assertThat(count("purchase_order")).isEqualTo(2);
            assertThat(count("purchase_order_item")).isEqualTo(2);
            assertThat(count("biz_operation_receipt")).isEqualTo(2);
            seedPending("call-recovery", createdState);
            var recovered = service.confirmPurchaseCreateForUser(USER_ID, conversationId, "call-recovery",
                    new PurchaseDraftConfirmRequest(PurchaseDraftConfirmRequest.DECISION_APPROVE, null,
                            null, null, null));
            assertThat(recovered.response().outcome()).isEqualTo("CONFIRMED");
            assertThat(recovered.response().orderNo()).isEqualTo(preExecuted.getPurchaseNo());
            assertThat(count("purchase_order")).isEqualTo(2);
            assertThat(count("purchase_order_item")).isEqualTo(2);
            assertThat(count("biz_operation_receipt")).isEqualTo(2);
            traces = guardTraces();
            assertThat(traces).hasSize(4);
            assertThat(traces.get(3).path("stage").asText()).isEqualTo("confirmation_recovery");
            assertThat(traces.get(3).path("executed").asBoolean()).isTrue();
            assertThat(traces.get(3).path("outcome").asText()).isEqualTo("RECOVERED_RECEIPT");
            assertThat(traces.get(3).path("recoveredReceipt").asBoolean()).isTrue();

            // 6) 无采购创建权限：校验失败且无采购表/回执/Trace 副作用
            seedPending("call-no-permission", currentState());
            effectiveUser.set(readOnlyUser);
            try {
                assertThatThrownBy(() -> service.confirmPurchaseCreateForUser(USER_ID, conversationId,
                        "call-no-permission", new PurchaseDraftConfirmRequest(PurchaseDraftConfirmRequest.DECISION_APPROVE,
                                null, purchaseParams(), null, null)))
                        .isInstanceOf(BizException.class)
                        .hasMessageContaining("采购创建权限");
            } finally {
                effectiveUser.set(completeUser);
            }
            assertThat(count("purchase_order")).isEqualTo(2);
            assertThat(count("purchase_order_item")).isEqualTo(2);
            assertThat(count("biz_operation_receipt")).isEqualTo(2);
            assertThat(guardTraces()).hasSize(4);

            // 7) 驳回：写回确认结果，不创建采购单与回执，也不追加 PROCESS_GUARD Trace
            seedPending("call-rejected", currentState());
            var rejected = service.confirmPurchaseCreateForUser(USER_ID, conversationId, "call-rejected",
                    new PurchaseDraftConfirmRequest(PurchaseDraftConfirmRequest.DECISION_REJECT, null, null,
                            List.of("不需要了"), null));
            assertThat(rejected.response().outcome()).isEqualTo("REJECTED");
            assertThat(count("purchase_order")).isEqualTo(2);
            assertThat(count("purchase_order_item")).isEqualTo(2);
            assertThat(count("biz_operation_receipt")).isEqualTo(2);
            assertThat(guardTraces()).hasSize(4);
        }
    }

    private void assertZeroPurchaseWrites() {
        assertThat(count("purchase_order")).isZero();
        assertThat(count("purchase_order_item")).isZero();
        assertThat(count("biz_operation_receipt")).isZero();
    }

    private String hostOf(String url) {
        String rest = url.substring("jdbc:mysql://".length());
        int slash = rest.indexOf('/');
        return slash < 0 ? rest : rest.substring(0, slash);
    }
}
