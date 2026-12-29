package com.qiheng.erp.ai.capability.knowledge.process.config;

import co.elastic.clients.elasticsearch.ElasticsearchClient;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.qiheng.erp.ai.capability.knowledge.process.ProcessDocumentService;
import com.qiheng.erp.ai.capability.knowledge.process.index.ProcessIndexService;
import com.qiheng.erp.ai.infrastructure.config.AiPropertiesConfiguration;
import com.qiheng.erp.ai.infrastructure.config.properties.AiProcessKnowledgeProperties;
import com.qiheng.erp.ai.infrastructure.persistence.mapper.AiProcessKnowledgeMapper;
import com.qiheng.erp.search.SearchDocumentService;
import com.qiheng.erp.search.SearchIndexService;
import com.qiheng.erp.search.config.SearchProperties;
import org.junit.jupiter.api.Test;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;

import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;

class ProcessConfigurationAssemblyTest {

    private ApplicationContextRunner runner(boolean enabled) {
        return new ApplicationContextRunner()
                .withUserConfiguration(AiPropertiesConfiguration.class, ProcessConfiguration.class)
                .withPropertyValues("erp.ai.enabled=true", "erp.ai.api-key=test-key",
                        "erp.ai.process-knowledge.enabled=" + enabled)
                .withBean(ObjectMapper.class, ObjectMapper::new)
                .withBean(com.qiheng.erp.search.SearchService.class,
                        () -> mock(com.qiheng.erp.search.SearchService.class))
                .withBean(SearchIndexService.class, () -> mock(SearchIndexService.class))
                .withBean(SearchDocumentService.class, () -> mock(SearchDocumentService.class))
                .withBean(ElasticsearchClient.class, () -> mock(ElasticsearchClient.class))
                .withBean(AiProcessKnowledgeMapper.class, () -> mock(AiProcessKnowledgeMapper.class))
                .withBean(SearchProperties.class, () -> new SearchProperties("http://127.0.0.1:9200", "elastic",
                        "secret", 3000, 5000, 10, 50, 20, List.of("ai_process_knowledge"),
                        Map.of("ai_process_knowledge", List.of("id", "knowledgeType", "name", "aliases",
                                "description", "embedding", "version", "status"))));
    }

    @Test
    void wiresProcessServicesWhenEnabled() {
        runner(true).run(context -> {
            assertThat(context).hasNotFailed();
            assertThat(context).hasSingleBean(AiProcessKnowledgeProperties.class);
            assertThat(context).hasSingleBean(ProcessIndexService.class);
            assertThat(context).hasSingleBean(ProcessDocumentService.class);
        });
    }

    @Test
    void disabledProcessLeavesNoProcessBeans() {
        runner(false).run(context -> {
            assertThat(context).hasNotFailed();
            assertThat(context).doesNotHaveBean(ProcessIndexService.class);
            assertThat(context).doesNotHaveBean(ProcessDocumentService.class);
        });
    }
}
