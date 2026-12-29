package com.qiheng.erp.ai.agent.knowledge.config;

import com.qiheng.erp.ai.agent.knowledge.guard.ProcessKnowledgeGuard;
import com.qiheng.erp.ai.agent.knowledge.guard.ProcessOperationRegistry;
import com.qiheng.erp.ai.infrastructure.config.condition.AiModelEnabledCondition;
import com.qiheng.erp.ai.infrastructure.config.properties.AiProcessKnowledgeProperties;
import com.qiheng.erp.ai.infrastructure.persistence.mapper.AiProcessKnowledgeMapper;
import com.qiheng.erp.returnorder.service.IReturnOrderService;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Conditional;
import org.springframework.context.annotation.Configuration;

/** 业务写操作流程知识门禁装配；流程知识关闭时不创建门禁，保持原业务写入路径。 */
@Configuration(proxyBeanMethods = false)
@Conditional(AiModelEnabledCondition.class)
@ConditionalOnProperty(prefix = "erp.ai.process-knowledge", name = "enabled", havingValue = "true",
        matchIfMissing = true)
public class ProcessGuardConfiguration {

    @Bean
    public ProcessOperationRegistry processOperationRegistry(
            ObjectProvider<IReturnOrderService> returnOrders) {
        return new ProcessOperationRegistry(returnOrders.getIfAvailable());
    }

    @Bean
    public ProcessKnowledgeGuard processKnowledgeGuard(AiProcessKnowledgeMapper mapper,
                                                       ProcessOperationRegistry registry,
                                                       AiProcessKnowledgeProperties properties) {
        return new ProcessKnowledgeGuard(mapper, registry, properties);
    }
}
