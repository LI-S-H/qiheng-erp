package com.qiheng.erp.search.rerank;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.qiheng.erp.search.config.RerankProperties;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;

import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

/** 真实本地 Qwen3-Reranker-0.6B 服务验证。 */
@EnabledIfEnvironmentVariable(named = "ERP_RERANK_IT", matches = "true")
class QwenRerankServiceIT {

    @Test
    void reranksRealCandidatesAndMapsScoresToCandidateIds() {
        String url = System.getenv().getOrDefault("ERP_RERANK_URL", "http://127.0.0.1:18087/v1/rerank");
        QwenRerankService service = new QwenRerankService(
                new RerankProperties(url, null, 2000, 10000), new ObjectMapper());
        RerankResult result = service.rerank(RerankRequest.builder()
                .query("哪些商品卖得慢，还占用很多库存资金？")
                .candidates(List.of(
                        new RerankCandidate("1001", "库存周转率：商品库存周转效率。业务词：动销慢、滞销。"),
                        new RerankCandidate("1002", "库存盘点准确率：账面库存与实际盘点一致程度。业务词：账实差异。")))
                .build());
        assertThat(result.scores()).hasSize(2);
        assertThat(result.scores().getFirst().id()).isEqualTo("1001");
        assertThat(result.scores().getFirst().score()).isBetween(0.9, 1.0);
        assertThat(result.scores().get(1).score()).isBetween(0.0, 0.1);
    }
}
