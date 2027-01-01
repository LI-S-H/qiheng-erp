package com.qiheng.erp.ai.capability.knowledge.process;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.qiheng.erp.ai.capability.knowledge.domain.DomainRerankCandidate;
import com.qiheng.erp.ai.capability.knowledge.domain.DomainRerankService;
import com.qiheng.erp.ai.capability.knowledge.metric.config.MetricConfiguration;
import com.qiheng.erp.ai.infrastructure.config.properties.AiDomainKnowledgeProperties;
import com.qiheng.erp.ai.infrastructure.config.properties.AiMetricProperties;
import com.qiheng.erp.ai.infrastructure.config.properties.AiProcessKnowledgeProperties;
import com.qiheng.erp.search.rerank.RerankCandidate;
import com.qiheng.erp.search.rerank.RerankRequest;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

/** 显式运行本地模型协议验证，使用固定候选，不访问业务库。 */
class KnowledgeU3OllamaIT {
    @Test
    void scoresAllThreeLayers() throws Exception {
        var binder = KnowledgeU3ConfigurationTest.bind(new org.springframework.core.env.StandardEnvironment());
        var mapper = new ObjectMapper();
        var metric = binder.bind("erp.ai.metric", AiMetricProperties.class).get();
        var domain = binder.bind("erp.ai.domain-knowledge", AiDomainKnowledgeProperties.class).get();
        var process = binder.bind("erp.ai.process-knowledge", AiProcessKnowledgeProperties.class).get();
        assertThat(new String[]{metric.extractor().model(), domain.llm().model(), process.llm().model()})
                .containsOnly("qwen3:4b-instruct-2507-q4_K_M");
        assertThat(new int[]{metric.extractor().context(), domain.llm().context(), process.llm().context()})
                .containsOnly(8192);
        String question = "这个月采购订单有多少张？";
        var result = new MetricConfiguration().metricRerankService(metric, mapper).rerank(
                new RerankRequest(question, List.of(new RerankCandidate("1", "采购订单数"),
                        new RerankCandidate("2", "客户数量")), null), java.time.Duration.ofMillis(metric.extractor().timeoutMs()));
        assertThat(result.scores()).hasSize(2);
        assertThat(result.scores()).allMatch(s -> List.of(1.0, 0.8, 0.6, 0.3, 0.05).contains(s.score()));
        var knowledge = new DomainRerankService(domain, mapper).score("为什么库存积压？", null, List.of(
                new DomainRerankCandidate(1, "采购超过实际需求会导致库存积压。"),
                new DomainRerankCandidate(2, "客户评级用于管理客户关系。")));
        assertThat(knowledge.scores()).containsOnlyKeys(1L, 2L);
        var scores = new ProcessRerankService(process).score("采购订单如何提交审核？", "", List.of(
                new ProcessRerankService.Candidate(1, "提交采购订单", "OPERATION", "提交草稿进入审核"),
                new ProcessRerankService.Candidate(2, "销售出库", "PROCESS", "销售发货出库")), null);
        assertThat(scores).containsOnlyKeys(1L, 2L);
    }
}
