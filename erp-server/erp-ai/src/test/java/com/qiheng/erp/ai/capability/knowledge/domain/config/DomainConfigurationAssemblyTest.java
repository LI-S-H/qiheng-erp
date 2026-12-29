package com.qiheng.erp.ai.capability.knowledge.domain.config;

import co.elastic.clients.elasticsearch.ElasticsearchClient;
import co.elastic.clients.transport.rest5_client.low_level.Rest5Client;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.qiheng.erp.ai.capability.knowledge.domain.DomainDocumentService;
import com.qiheng.erp.ai.capability.knowledge.domain.DomainIndexService;
import com.qiheng.erp.ai.capability.knowledge.domain.DomainKnowledgeService;
import com.qiheng.erp.ai.capability.knowledge.domain.DomainQueryRewriter;
import com.qiheng.erp.ai.capability.knowledge.domain.DomainRerankService;
import com.qiheng.erp.ai.capability.knowledge.domain.DomainRetrievalService;
import com.qiheng.erp.ai.agent.knowledge.config.KnowledgeToolConfiguration;
import com.qiheng.erp.ai.agent.knowledge.tool.ReadDomainKnowledgeTool;
import com.qiheng.erp.ai.agent.knowledge.tool.SearchDomainKnowledgeTool;
import com.qiheng.erp.ai.infrastructure.config.AiPropertiesConfiguration;
import com.qiheng.erp.ai.infrastructure.persistence.mapper.AiAgentTraceMapper;
import com.qiheng.erp.ai.infrastructure.persistence.mapper.AiDomainChunkMapper;
import com.qiheng.erp.ai.infrastructure.persistence.mapper.AiDomainDocumentMapper;
import com.qiheng.erp.search.SearchDocumentService;
import com.qiheng.erp.search.SearchIndexService;
import com.qiheng.erp.search.SearchService;
import com.qiheng.erp.search.config.SearchProperties;
import org.junit.jupiter.api.Test;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import org.springframework.transaction.PlatformTransactionManager;

import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;

class DomainConfigurationAssemblyTest {

    private ApplicationContextRunner runner(boolean enabled) {
        ApplicationContextRunner runner = new ApplicationContextRunner()
                .withUserConfiguration(AiPropertiesConfiguration.class, DomainConfiguration.class, KnowledgeToolConfiguration.class)
                .withPropertyValues("erp.ai.enabled=true", "erp.ai.api-key=test-key",
                        "erp.ai.domain-knowledge.enabled=" + enabled)
                .withBean(ObjectMapper.class, ObjectMapper::new)
                .withBean(SearchService.class, () -> mock(SearchService.class))
                .withBean(SearchIndexService.class, () -> mock(SearchIndexService.class))
                .withBean(SearchDocumentService.class, () -> mock(SearchDocumentService.class))
                .withBean(Rest5Client.class, () -> mock(Rest5Client.class))
                .withBean(ElasticsearchClient.class, () -> mock(ElasticsearchClient.class))
                .withBean(SearchProperties.class, () -> new SearchProperties("http://127.0.0.1:9200", "elastic",
                        "secret", 3000, 5000, 10, 50, 20, List.of("ai_domain_knowledge"),
                        Map.of("ai_domain_knowledge", List.of("chunkId", "documentId", "parentId", "content",
                                "contentHash", "domain", "status", "embeddingModel", "embedding"))))
                .withBean(AiDomainDocumentMapper.class, () -> mock(AiDomainDocumentMapper.class))
                .withBean(AiDomainChunkMapper.class, () -> mock(AiDomainChunkMapper.class))
                .withBean(AiAgentTraceMapper.class, () -> mock(AiAgentTraceMapper.class))
                .withBean(PlatformTransactionManager.class, () -> mock(PlatformTransactionManager.class));
        return runner;
    }

    @Test
    void wiresDomainServicesAndToolsWhenEnabled() {
        runner(true).run(context -> {
            assertThat(context).hasNotFailed();
            assertThat(context).hasSingleBean(DomainQueryRewriter.class);
            assertThat(context).hasSingleBean(DomainRerankService.class);
            assertThat(context).hasSingleBean(DomainRetrievalService.class);
            assertThat(context).hasSingleBean(DomainIndexService.class);
            assertThat(context).hasSingleBean(DomainDocumentService.class);
            assertThat(context).hasSingleBean(DomainKnowledgeService.class);
            assertThat(context).hasSingleBean(SearchDomainKnowledgeTool.class);
            assertThat(context).hasSingleBean(ReadDomainKnowledgeTool.class);
        });
    }

    @Test
    void disabledDomainLeavesNoDomainBeansAndKeepsExistingPath() {
        runner(false).run(context -> {
            assertThat(context).hasNotFailed();
            assertThat(context).doesNotHaveBean(DomainKnowledgeService.class);
            assertThat(context).doesNotHaveBean(DomainRetrievalService.class);
            assertThat(context).doesNotHaveBean(SearchDomainKnowledgeTool.class);
            assertThat(context).doesNotHaveBean(ReadDomainKnowledgeTool.class);
        });
    }
}
