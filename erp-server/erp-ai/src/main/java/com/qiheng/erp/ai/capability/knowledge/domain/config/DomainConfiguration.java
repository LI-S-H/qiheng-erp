package com.qiheng.erp.ai.capability.knowledge.domain.config;

import co.elastic.clients.elasticsearch.ElasticsearchClient;
import co.elastic.clients.transport.rest5_client.low_level.Rest5Client;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.qiheng.erp.ai.capability.knowledge.domain.DomainDocumentService;
import com.qiheng.erp.ai.capability.knowledge.domain.DomainIndexService;
import com.qiheng.erp.ai.capability.knowledge.domain.DomainIndexCleanupJob;
import com.qiheng.erp.ai.capability.knowledge.domain.DomainKnowledgeService;
import com.qiheng.erp.ai.capability.knowledge.domain.DomainQueryRewriter;
import com.qiheng.erp.ai.capability.knowledge.domain.DomainRerankService;
import com.qiheng.erp.ai.capability.knowledge.domain.DomainRetrievalService;
import com.qiheng.erp.ai.capability.knowledge.domain.ReadDomainKnowledgeTool;
import com.qiheng.erp.ai.capability.knowledge.domain.SearchDomainKnowledgeTool;
import com.qiheng.erp.ai.infrastructure.config.condition.AiModelEnabledCondition;
import com.qiheng.erp.ai.infrastructure.config.properties.AiDomainKnowledgeProperties;
import com.qiheng.erp.ai.infrastructure.persistence.mapper.AiAgentTraceMapper;
import com.qiheng.erp.ai.infrastructure.persistence.mapper.AiDomainChunkMapper;
import com.qiheng.erp.ai.infrastructure.persistence.mapper.AiDomainDocumentMapper;
import com.qiheng.erp.search.SearchDocumentService;
import com.qiheng.erp.search.SearchIndexService;
import com.qiheng.erp.search.SearchService;
import com.qiheng.erp.search.config.SearchProperties;
import com.qiheng.erp.search.domain.EmbeddingService;
import com.qiheng.erp.search.domain.OllamaEmbeddingModel;
import com.qiheng.erp.search.domain.SearchDocumentPatchService;
import com.qiheng.erp.search.domain.SearchTermQueryService;
import com.qiheng.erp.search.domain.SpringAiEmbeddingService;
import com.qiheng.erp.search.domain.VectorSearchService;
import org.redisson.api.RedissonClient;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Conditional;
import org.springframework.context.annotation.Configuration;
import org.springframework.transaction.PlatformTransactionManager;

/**
 * 领域知识 RAG 装配；关闭开关时不创建领域服务，保留原有指标和业务路径。
 * 启动不扫描正文目录、不自动导入或全量重建首批数据。
 */
@Configuration(proxyBeanMethods = false)
@Conditional(AiModelEnabledCondition.class)
@ConditionalOnProperty(prefix = "erp.ai.domain-knowledge", name = "enabled", havingValue = "true",
        matchIfMissing = true)
public class DomainConfiguration {

    @Bean
    public EmbeddingService domainEmbeddingService(AiDomainKnowledgeProperties properties, ObjectMapper mapper) {
        var embedding = properties.embedding();
        var model = new OllamaEmbeddingModel(embedding.url(), embedding.model(), embedding.dimensions(),
                embedding.timeoutMs(), mapper);
        return new SpringAiEmbeddingService(model, embedding.model(), embedding.dimensions(), embedding.batchSize());
    }

    @Bean
    public DomainQueryRewriter domainQueryRewriter(AiDomainKnowledgeProperties properties, ObjectMapper mapper) {
        return new DomainQueryRewriter(properties, mapper);
    }

    @Bean
    public DomainRerankService domainRerankService(AiDomainKnowledgeProperties properties, ObjectMapper mapper) {
        return new DomainRerankService(properties, mapper);
    }

    @Bean
    public SearchDocumentPatchService domainSearchDocumentPatchService(Rest5Client rest5Client,
                                                                       ObjectMapper mapper) {
        return new SearchDocumentPatchService(rest5Client, mapper);
    }

    @Bean
    public SearchTermQueryService domainSearchTermQueryService(ElasticsearchClient client,
                                                               SearchProperties searchProperties) {
        return new SearchTermQueryService(client, searchProperties);
    }

    @Bean
    public VectorSearchService domainVectorSearchService(ElasticsearchClient client,
                                                         SearchProperties searchProperties) {
        return new VectorSearchService(client, searchProperties);
    }

    @Bean
    public DomainRetrievalService domainRetrievalService(AiDomainKnowledgeProperties properties,
                                                         SearchService searchService,
                                                         VectorSearchService domainVectorSearchService,
                                                         EmbeddingService domainEmbeddingService,
                                                         DomainRerankService domainRerankService) {
        return new DomainRetrievalService(properties, searchService, domainVectorSearchService,
                domainEmbeddingService, domainRerankService);
    }

    @Bean
    public DomainIndexService domainIndexService(AiDomainKnowledgeProperties properties,
                                                 AiDomainDocumentMapper documentMapper,
                                                 AiDomainChunkMapper chunkMapper,
                                                 SearchIndexService searchIndexService,
                                                 SearchDocumentService searchDocumentService,
                                                 SearchDocumentPatchService domainSearchDocumentPatchService,
                                                 SearchTermQueryService domainSearchTermQueryService,
                                                 EmbeddingService domainEmbeddingService,
                                                 ObjectMapper mapper) {
        return new DomainIndexService(properties, documentMapper, chunkMapper, searchIndexService,
                searchDocumentService, domainSearchDocumentPatchService, domainSearchTermQueryService,
                domainEmbeddingService, mapper);
    }

    @Bean
    public DomainIndexCleanupJob domainIndexCleanupJob(DomainIndexService service, SearchIndexService indices,
            @Value("${erp.ai.domain-knowledge.cleanup.protection-ms:7200000}") long protectionMs) {
        return new DomainIndexCleanupJob(service, indices, protectionMs);
    }

    @Bean
    public DomainDocumentService domainDocumentService(AiDomainKnowledgeProperties properties,
                                                       AiDomainDocumentMapper documentMapper,
                                                       AiDomainChunkMapper chunkMapper,
                                                       DomainIndexService domainIndexService,
                                                       ObjectProvider<RedissonClient> redissonProvider,
                                                       PlatformTransactionManager transactionManager) {
        return new DomainDocumentService(properties, documentMapper, chunkMapper, domainIndexService,
                redissonProvider, transactionManager);
    }

    @Bean
    public DomainKnowledgeService domainKnowledgeService(AiDomainKnowledgeProperties properties,
                                                         AiDomainDocumentMapper documentMapper,
                                                         AiDomainChunkMapper chunkMapper,
                                                         DomainQueryRewriter domainQueryRewriter,
                                                         DomainRetrievalService domainRetrievalService,
                                                         ObjectMapper mapper) {
        return new DomainKnowledgeService(properties, documentMapper, chunkMapper, domainQueryRewriter,
                domainRetrievalService, mapper);
    }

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
