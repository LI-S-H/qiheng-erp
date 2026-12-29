package com.qiheng.erp.ai.capability.knowledge.process.config;

import co.elastic.clients.elasticsearch.ElasticsearchClient;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.qiheng.erp.ai.capability.knowledge.process.ProcessDocumentService;
import com.qiheng.erp.ai.capability.knowledge.process.ProcessKnowledgeService;
import com.qiheng.erp.ai.capability.knowledge.process.ProcessQueryRewriter;
import com.qiheng.erp.ai.capability.knowledge.process.ProcessRetrievalService;
import com.qiheng.erp.ai.capability.knowledge.process.index.ProcessIndexService;
import com.qiheng.erp.ai.infrastructure.config.condition.AiModelEnabledCondition;
import com.qiheng.erp.ai.infrastructure.config.properties.AiProcessKnowledgeProperties;
import com.qiheng.erp.ai.infrastructure.persistence.mapper.AiProcessKnowledgeMapper;
import com.qiheng.erp.search.SearchDocumentService;
import com.qiheng.erp.search.SearchIndexService;
import com.qiheng.erp.search.SearchService;
import com.qiheng.erp.search.config.SearchProperties;
import com.qiheng.erp.search.domain.EmbeddingService;
import com.qiheng.erp.search.domain.OllamaEmbeddingModel;
import com.qiheng.erp.search.domain.SearchTermQueryService;
import com.qiheng.erp.search.domain.SpringAiEmbeddingService;
import com.qiheng.erp.search.domain.VectorSearchService;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Conditional;
import org.springframework.context.annotation.Configuration;

/**
 * 操作流程知识层装配；关闭开关时不创建流程服务，保留原指标/领域/业务路径。
 * 启动不自动扫描目录、导入或全量重建数据。
 */
@Configuration(proxyBeanMethods = false)
@Conditional(AiModelEnabledCondition.class)
@ConditionalOnProperty(prefix = "erp.ai.process-knowledge", name = "enabled", havingValue = "true",
        matchIfMissing = true)
public class ProcessConfiguration {

    @Bean
    public EmbeddingService processEmbeddingService(AiProcessKnowledgeProperties properties, ObjectMapper mapper) {
        var embedding = properties.embedding();
        var model = new OllamaEmbeddingModel(embedding.url(), embedding.model(), embedding.dimensions(),
                embedding.timeoutMs(), mapper);
        return new SpringAiEmbeddingService(model, embedding.model(), embedding.dimensions(), embedding.batchSize());
    }

    @Bean
    public SearchTermQueryService processSearchTermQueryService(ElasticsearchClient client,
                                                                 SearchProperties searchProperties) {
        return new SearchTermQueryService(client, searchProperties);
    }

    @Bean
    public ProcessIndexService processIndexService(AiProcessKnowledgeProperties properties,
                                                   AiProcessKnowledgeMapper mapper,
                                                   SearchIndexService searchIndexService,
                                                   SearchDocumentService searchDocumentService,
                                                   @Qualifier("processSearchTermQueryService")
                                                   SearchTermQueryService terms,
                                                   @Qualifier("processEmbeddingService") EmbeddingService embeddings,
                                                   ObjectMapper objectMapper) {
        return new ProcessIndexService(properties, mapper, searchIndexService, searchDocumentService, terms,
                embeddings, objectMapper);
    }

    @Bean
    public ProcessDocumentService processDocumentService(AiProcessKnowledgeProperties properties,
                                                         AiProcessKnowledgeMapper mapper,
                                                         ProcessIndexService processIndexService) {
        return new ProcessDocumentService(properties, mapper, processIndexService);
    }

    @Bean
    public ProcessQueryRewriter processQueryRewriter(AiProcessKnowledgeProperties properties,
                                                     ObjectMapper mapper) {
        return new ProcessQueryRewriter(properties, mapper);
    }

    @Bean
    public VectorSearchService processVectorSearchService(ElasticsearchClient client,
                                                          SearchProperties searchProperties) {
        return new VectorSearchService(client, searchProperties);
    }

    @Bean
    public ProcessRetrievalService processRetrievalService(
            AiProcessKnowledgeProperties properties, SearchService searchService,
            @Qualifier("processVectorSearchService") VectorSearchService vectorSearchService,
            @Qualifier("processEmbeddingService") EmbeddingService embeddingService) {
        return new ProcessRetrievalService(properties, searchService, vectorSearchService, embeddingService);
    }

    @Bean
    public ProcessKnowledgeService processKnowledgeService(
            AiProcessKnowledgeProperties properties, AiProcessKnowledgeMapper mapper,
            ProcessQueryRewriter rewriter, ProcessRetrievalService retrievalService,
            ObjectMapper objectMapper) {
        return new ProcessKnowledgeService(properties, mapper, rewriter, retrievalService, objectMapper);
    }
}
