package com.qiheng.erp.ai.capability.knowledge.metric.config;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.qiheng.erp.ai.capability.knowledge.metric.MetricKnowledgeService;
import com.qiheng.erp.ai.capability.knowledge.metric.OllamaMetricExtractor;
import com.qiheng.erp.ai.capability.sql.SchemaProvider;
import com.qiheng.erp.ai.infrastructure.config.AiPropertiesConfiguration;
import com.qiheng.erp.ai.infrastructure.persistence.mapper.AiMetricMapper;
import com.qiheng.erp.search.SearchDocumentService;
import com.qiheng.erp.search.SearchIndexService;
import com.qiheng.erp.search.SearchService;
import com.qiheng.erp.search.rerank.OllamaRerankService;
import com.qiheng.erp.search.rerank.QwenRerankService;
import com.qiheng.erp.search.rerank.RerankService;
import org.junit.jupiter.api.Test;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;

/** 验证新 Ollama 评分实现是唯一线上 RerankService，旧实现不被静默装配。 */
class MetricConfigurationAssemblyTest {

    @Test
    void wiresOnlyOllamaRerankAndKeepsMetricService() {
        ApplicationContextRunner runner = new ApplicationContextRunner()
                .withUserConfiguration(AiPropertiesConfiguration.class, MetricConfiguration.class)
                .withPropertyValues("erp.ai.enabled=true", "erp.ai.api-key=test-key",
                        "erp.ai.metric.enabled=true", "erp.ai.metric.extractor.url=http://127.0.0.1:11434",
                        "erp.ai.metric.extractor.model=qwen3.5:2b")
                .withBean(SearchService.class, () -> mock(SearchService.class))
                .withBean(SearchIndexService.class, () -> mock(SearchIndexService.class))
                .withBean(SearchDocumentService.class, () -> mock(SearchDocumentService.class))
                .withBean(AiMetricMapper.class, () -> mock(AiMetricMapper.class))
                .withBean(SchemaProvider.class, () -> mock(SchemaProvider.class))
                .withBean(ObjectMapper.class, ObjectMapper::new);

        runner.run(context -> {
            assertThat(context).hasNotFailed();
            assertThat(context).hasSingleBean(RerankService.class);
            assertThat(context.getBean(RerankService.class)).isInstanceOf(OllamaRerankService.class)
                    .isNotInstanceOf(QwenRerankService.class);
            assertThat(context).hasSingleBean(MetricKnowledgeService.class);
            assertThat(context).hasSingleBean(OllamaMetricExtractor.class);
        });
    }

    @Test
    void disabledMetricLeavesOriginalPathWithoutMetricService() {
        ApplicationContextRunner runner = new ApplicationContextRunner()
                .withUserConfiguration(AiPropertiesConfiguration.class, MetricConfiguration.class)
                .withPropertyValues("erp.ai.enabled=true", "erp.ai.api-key=test-key",
                        "erp.ai.metric.enabled=false")
                .withBean(SearchService.class, () -> mock(SearchService.class))
                .withBean(SearchIndexService.class, () -> mock(SearchIndexService.class))
                .withBean(SearchDocumentService.class, () -> mock(SearchDocumentService.class))
                .withBean(AiMetricMapper.class, () -> mock(AiMetricMapper.class))
                .withBean(ObjectMapper.class, ObjectMapper::new);
        runner.run(context -> {
            assertThat(context).hasNotFailed();
            assertThat(context).doesNotHaveBean(MetricKnowledgeService.class);
            assertThat(context).doesNotHaveBean(RerankService.class);
        });
    }
}
