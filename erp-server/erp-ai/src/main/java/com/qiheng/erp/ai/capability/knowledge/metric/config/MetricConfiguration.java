package com.qiheng.erp.ai.capability.knowledge.metric.config;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.qiheng.erp.ai.capability.knowledge.metric.MetricIndexService;
import com.qiheng.erp.ai.capability.knowledge.metric.MetricKnowledgeService;
import com.qiheng.erp.ai.capability.knowledge.metric.MetricRerankPrompt;
import com.qiheng.erp.ai.capability.knowledge.metric.OllamaMetricExtractor;
import com.qiheng.erp.ai.capability.sql.SchemaProvider;
import com.qiheng.erp.ai.infrastructure.config.condition.AiModelEnabledCondition;
import com.qiheng.erp.ai.infrastructure.config.properties.AiMetricProperties;
import com.qiheng.erp.ai.infrastructure.persistence.mapper.AiMetricMapper;
import com.qiheng.erp.search.SearchDocumentService;
import com.qiheng.erp.search.SearchIndexService;
import com.qiheng.erp.search.SearchService;
import com.qiheng.erp.search.rerank.OllamaRerankService;
import com.qiheng.erp.search.rerank.RerankService;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Conditional;
import org.springframework.context.annotation.Configuration;

/** 指标知识层装配；关闭开关时不创建服务、保留原有业务路径。 */
@Configuration(proxyBeanMethods = false)
@Conditional(AiModelEnabledCondition.class)
@ConditionalOnProperty(prefix = "erp.ai.metric", name = "enabled", havingValue = "true", matchIfMissing = true)
public class MetricConfiguration {

    @Bean
    public OllamaMetricExtractor ollamaMetricExtractor(AiMetricProperties properties, ObjectMapper mapper) {
        return new OllamaMetricExtractor(properties, mapper);
    }

    /** 指标专用独立评分实现；使用 Ollama 生成接口与 erp-ai 维护的可信评分指令。 */
    @Bean(name = "metricRerankService")
    public RerankService metricRerankService(AiMetricProperties properties, ObjectMapper mapper) {
        AiMetricProperties.Extractor extractor = properties.extractor();
        boolean experimental = properties.fusion().enabled();
        return new OllamaRerankService(extractor.url(), extractor.model(), extractor.timeoutMs(),
                experimental ? MetricRerankPrompt.EXPERIMENTAL_SYSTEM_PROMPT : MetricRerankPrompt.SYSTEM_PROMPT,
                mapper, experimental);
    }

    @Bean
    public MetricIndexService metricIndexService(AiMetricMapper mapper, SearchIndexService indices,
                                                 SearchDocumentService documents, AiMetricProperties properties) {
        return new MetricIndexService(mapper, indices, documents, properties);
    }

    @Bean(destroyMethod = "close")
    public MetricKnowledgeService metricKnowledgeService(
            AiMetricProperties properties, SearchService searchService,
            @Qualifier("metricRerankService") RerankService rerankService, AiMetricMapper mapper,
            OllamaMetricExtractor extractor, ObjectProvider<SchemaProvider> schemaProvider,
            ObjectMapper objectMapper) {
        return new MetricKnowledgeService(properties, searchService, rerankService, mapper, extractor,
                schemaProvider.getIfAvailable(), objectMapper);
    }

    @Bean
    public MetricIndexStartupRunner metricIndexStartupRunner(MetricIndexService indices,
                                                             AiMetricProperties properties) {
        return new MetricIndexStartupRunner(indices, properties);
    }
}
