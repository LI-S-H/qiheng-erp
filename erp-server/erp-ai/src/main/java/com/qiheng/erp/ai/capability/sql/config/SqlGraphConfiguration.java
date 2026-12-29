package com.qiheng.erp.ai.capability.sql.config;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.qiheng.erp.ai.infrastructure.config.properties.AiSqlProperties;
import com.qiheng.erp.ai.capability.sql.SqlGraph;
import com.qiheng.erp.ai.capability.sql.SqlNodeSupport;
import com.qiheng.erp.ai.capability.sql.SqlRetryReporter;
import com.qiheng.erp.ai.capability.sql.SqlTraceSupport;
import com.qiheng.erp.ai.capability.sql.SqlModelClient;
import com.qiheng.erp.ai.capability.sql.SqlPrepareNode;
import com.qiheng.erp.ai.capability.sql.SqlGenerateNode;
import com.qiheng.erp.ai.capability.sql.SqlExecuteNode;
import com.qiheng.erp.ai.capability.sql.SqlInspectNode;
import com.qiheng.erp.ai.capability.sql.SqlGraphService;
import com.qiheng.erp.ai.infrastructure.persistence.mapper.AiConversationMapper;
import com.qiheng.erp.ai.infrastructure.persistence.mapper.AiAgentTraceMapper;
import com.qiheng.erp.ai.capability.sql.SqlQueryTool;
import com.qiheng.erp.ai.capability.dataset.ReadDatasetTool;
import com.qiheng.erp.ai.capability.dataset.ListDatasetsTool;
import com.qiheng.erp.ai.capability.dataset.DatasetManager;
import com.qiheng.erp.ai.capability.sql.SchemaProvider;
import com.qiheng.erp.ai.capability.sql.ReadOnlySqlExecutor;
import com.qiheng.erp.ai.capability.sql.SqlGuard;
import com.qiheng.erp.ai.capability.knowledge.CommonKnowledgeProvider;
import com.qiheng.erp.security.service.LoginUserService;
import org.springframework.ai.chat.model.ChatModel;
import org.springframework.ai.openai.OpenAiChatModel;
import org.springframework.ai.openai.OpenAiChatOptions;
import org.springframework.ai.openai.api.ResponseFormat;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Conditional;
import org.springframework.context.annotation.Configuration;
import java.io.IOException;
import java.time.Duration;

import com.qiheng.erp.ai.infrastructure.config.condition.AiModelEnabledCondition;
import com.qiheng.erp.ai.infrastructure.config.condition.AiSqlEnabledCondition;
/** 只在模型和只读取数均启用时装配 SQL 子图，不改变旧入口的停用状态。 */
@Configuration(proxyBeanMethods = false)
@Conditional({AiModelEnabledCondition.class, AiSqlEnabledCondition.class})
public class SqlGraphConfiguration {

    /** SQL 生成和复核共用同一份公共口径，资源缺失时在装配期报告错误。 */
    @Bean
    CommonKnowledgeProvider commonKnowledgeProvider() throws IOException {
        return CommonKnowledgeProvider.load();
    }

    @Bean
    public SqlGraph sqlGraph(SchemaProvider schema,
                             CommonKnowledgeProvider knowledge,
                             @Qualifier("flashChatModel") OpenAiChatModel model,
                             ObjectMapper mapper,
                             SqlGuard guard,
                             ReadOnlySqlExecutor executor,
                             AiSqlProperties properties,
                             LoginUserService users,
                             DatasetManager datasets,
                             SqlRetryReporter retryReporter,
                             AiAgentTraceMapper traces,
                             @Value("${erp.ai.sql.graph.max-attempts:5}") int maxAttempts) throws Exception {
        var support = new SqlNodeSupport(schema, knowledge, users, maxAttempts, retryReporter,
                new SqlTraceSupport(traces, mapper));
        var modelClient = new SqlModelClient(sqlModel(model), mapper);
        return new SqlGraph(
                new SqlPrepareNode(support),
                new SqlGenerateNode(support, modelClient, properties),
                new SqlExecuteNode(support, guard, executor, properties, datasets, mapper),
                new SqlInspectNode(support, modelClient, guard, properties, datasets, mapper));
    }

    /** 在 SQL 子图独立配置 JSON 输出，不改变共享基础模型。 */
    static ChatModel sqlModel(OpenAiChatModel model) {
        var options = ((OpenAiChatOptions) model.getDefaultOptions()).copy();
        options.setResponseFormat(ResponseFormat.builder().type(ResponseFormat.Type.JSON_OBJECT).build());
        return model.mutate().defaultOptions(options).build();
    }

    /** 只注册工具对象，主智能体接入时再绑定到工具回调。 */
    @Bean
    public SqlQueryTool sqlQueryTool(SqlGraphService service) {
        return new SqlQueryTool(service);
    }

    /** 为主智能体提供受控的数据集分页读取。 */
    @Bean
    public ReadDatasetTool readDatasetTool(DatasetManager datasets) {
        return new ReadDatasetTool(datasets);
    }

    /** 为智能体提供当前会话已发布的数据集说明。 */
    @Bean
    public ListDatasetsTool listDatasetsTool(DatasetManager datasets) {
        return new ListDatasetsTool(datasets);
    }

    @Bean
    public SqlGraphService sqlGraphService(SqlGraph graph, AiConversationMapper conversations, DatasetManager datasets,
                                           ReadOnlySqlExecutor executor,
                                           @Value("${erp.ai.sql.graph.worker-threads:8}") int workerThreads,
                                           @Value("${erp.ai.sql.graph.queue-capacity:8}") int queueCapacity,
                                           @Value("${erp.ai.sql.graph.timeout-seconds:600}") long timeoutSeconds) {
        return new SqlGraphService(graph, conversations, datasets, executor::cancel,
                workerThreads, queueCapacity, Duration.ofSeconds(timeoutSeconds));
    }
}
