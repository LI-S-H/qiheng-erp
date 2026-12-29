package com.qiheng.erp.ai.agent.knowledge.config;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.qiheng.erp.ai.agent.knowledge.tool.SearchMetricKnowledgeTool;
import com.qiheng.erp.ai.capability.knowledge.metric.MetricKnowledgeService;
import com.qiheng.erp.ai.infrastructure.config.condition.AiModelEnabledCondition;
import com.qiheng.erp.ai.infrastructure.persistence.mapper.AiAgentTraceMapper;
import com.qiheng.erp.security.service.LoginUserService;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Conditional;
import org.springframework.context.annotation.Configuration;

/** 指标知识主动搜索工具装配。 */
@Configuration(proxyBeanMethods = false)
@Conditional(AiModelEnabledCondition.class)
@ConditionalOnProperty(prefix = "erp.ai.metric", name = "enabled", havingValue = "true", matchIfMissing = true)
public class MetricKnowledgeToolConfiguration {

    @Bean
    public SearchMetricKnowledgeTool searchMetricKnowledgeTool(MetricKnowledgeService service,
                                                               LoginUserService users,
                                                               ObjectMapper mapper,
                                                               AiAgentTraceMapper traceMapper) {
        return new SearchMetricKnowledgeTool(service, users, mapper, traceMapper);
    }
}
