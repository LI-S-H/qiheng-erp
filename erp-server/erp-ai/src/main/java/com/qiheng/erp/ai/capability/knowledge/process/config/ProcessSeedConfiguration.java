package com.qiheng.erp.ai.capability.knowledge.process.config;

import com.qiheng.erp.ai.capability.knowledge.process.ProcessDocumentService;
import com.qiheng.erp.ai.capability.knowledge.process.ProcessKnowledgeSeedRunner;
import com.qiheng.erp.ai.infrastructure.config.condition.AiModelEnabledCondition;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Conditional;
import org.springframework.context.annotation.Configuration;

import java.nio.file.Path;

/** 流程知识文档种子导入配置；默认关闭，只有显式开启 seed.enabled 后才在启动完成后执行幂等导入。 */
@Configuration(proxyBeanMethods = false)
@Conditional(AiModelEnabledCondition.class)
@ConditionalOnProperty(prefix = "erp.ai.process-knowledge", name = "enabled", havingValue = "true",
        matchIfMissing = true)
public class ProcessSeedConfiguration {

    @Bean
    @ConditionalOnProperty(prefix = "erp.ai.process-knowledge.seed", name = "enabled", havingValue = "true")
    public ProcessKnowledgeSeedRunner processKnowledgeSeedRunner(
            ProcessDocumentService documentService,
            @Value("${erp.ai.process-knowledge.seed.directory:docs/knowledge/process}") String directory) {
        return new ProcessKnowledgeSeedRunner(documentService, Path.of(directory));
    }
}
