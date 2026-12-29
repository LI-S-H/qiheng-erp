package com.qiheng.erp.ai.agent.knowledge.config;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.qiheng.erp.ai.agent.knowledge.tool.SearchProcessKnowledgeTool;
import com.qiheng.erp.ai.capability.knowledge.process.ProcessKnowledgeService;
import com.qiheng.erp.ai.infrastructure.config.condition.AiModelEnabledCondition;
import com.qiheng.erp.ai.infrastructure.config.properties.AiProcessKnowledgeProperties;
import com.qiheng.erp.ai.infrastructure.persistence.mapper.AiAgentTraceMapper;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Conditional;
import org.springframework.context.annotation.Configuration;

/** 操作流程知识搜索工具装配：仅注册给主智能体，分析/SQL/报告不使用。 */
@Configuration(proxyBeanMethods = false)
@Conditional(AiModelEnabledCondition.class)
@ConditionalOnProperty(prefix = "erp.ai.process-knowledge", name = "enabled", havingValue = "true",
        matchIfMissing = true)
public class ProcessKnowledgeToolConfiguration {

    @Bean
    public SearchProcessKnowledgeTool searchProcessKnowledgeTool(ProcessKnowledgeService service,
                                                                 AiProcessKnowledgeProperties properties,
                                                                 ObjectMapper mapper,
                                                                 AiAgentTraceMapper traceMapper) {
        return new SearchProcessKnowledgeTool(service, properties, mapper, traceMapper);
    }
}
