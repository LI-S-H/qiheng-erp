package com.qiheng.erp.ai.agent.knowledge.config;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.qiheng.erp.ai.agent.knowledge.tool.ReadDomainKnowledgeTool;
import com.qiheng.erp.ai.agent.knowledge.tool.SearchDomainKnowledgeTool;
import com.qiheng.erp.ai.capability.knowledge.domain.DomainKnowledgeService;
import com.qiheng.erp.ai.infrastructure.config.condition.AiModelEnabledCondition;
import com.qiheng.erp.ai.infrastructure.config.properties.AiDomainKnowledgeProperties;
import com.qiheng.erp.ai.infrastructure.persistence.mapper.AiAgentTraceMapper;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Conditional;
import org.springframework.context.annotation.Configuration;

/**
 * 智能体知识工具装配：工具属于智能体接入层，不放进知识业务配置。
 */
@Configuration(proxyBeanMethods = false)
@Conditional(AiModelEnabledCondition.class)
@ConditionalOnProperty(prefix = "erp.ai.domain-knowledge", name = "enabled", havingValue = "true",
        matchIfMissing = true)
public class KnowledgeToolConfiguration {

    @Bean
    public SearchDomainKnowledgeTool searchDomainKnowledgeTool(DomainKnowledgeService service,
                                                               AiDomainKnowledgeProperties properties,
                                                               ObjectMapper mapper,
                                                               AiAgentTraceMapper traceMapper) {
        return new SearchDomainKnowledgeTool(service, properties, mapper, traceMapper);
    }

    @Bean
    public ReadDomainKnowledgeTool readDomainKnowledgeTool(DomainKnowledgeService service,
                                                           AiDomainKnowledgeProperties properties,
                                                           ObjectMapper mapper,
                                                           AiAgentTraceMapper traceMapper) {
        return new ReadDomainKnowledgeTool(service, properties, mapper, traceMapper);
    }
}
