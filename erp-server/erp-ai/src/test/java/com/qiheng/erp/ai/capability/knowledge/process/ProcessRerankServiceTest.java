package com.qiheng.erp.ai.capability.knowledge.process;

import com.fasterxml.jackson.databind.node.ObjectNode;
import com.qiheng.erp.ai.capability.knowledge.process.ProcessRerankService.Candidate;
import com.qiheng.erp.ai.infrastructure.config.properties.AiProcessKnowledgeProperties;
import org.junit.jupiter.api.Test;

import java.time.Duration;
import java.util.List;
import java.util.concurrent.atomic.AtomicLong;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class ProcessRerankServiceTest {
    private final List<Candidate> pool = List.of(new Candidate(1, "提交", "OPERATION", "提交订单"),
            new Candidate(2, "撤回", "OPERATION", "撤回订单"));
    private static final String RESPONSE = """
            {"scores":[{"id":2,"score":0.05},{"id":1,"score":1.0}]}
            """;

    @Test
    void acceptsReorderingOnlyWithCompleteValidIdsAndGrades() {
        assertThat(ProcessRerankService.parse(RESPONSE, pool)).containsEntry(1L, 1.0).containsEntry(2L, 0.05);
        for (String invalid : List.of(RESPONSE.replace("2,", "1,"), RESPONSE.replace("2,", "3,"),
                RESPONSE.replace("0.05", "0.55"), RESPONSE.replace("0.05", "\"0.05\""),
                RESPONSE.replace("0.05", "0.05,\"score\":1"), RESPONSE + "{}", "{\"scores\":[]}")) {
            assertThatThrownBy(() -> ProcessRerankService.parse(invalid, pool))
                    .isInstanceOfAny(IllegalArgumentException.class, ProcessModelException.class);
        }
    }

    @Test
    void boundsSchemaPerBatchAndRejectsPartialResultsWithoutRetry() throws Exception {
        var client = mock(ProcessOllamaClient.class);
        when(client.llm()).thenReturn(KnowledgeU3ConfigurationTest.defaults()
                .bind("erp.ai.process-knowledge", AiProcessKnowledgeProperties.class).get().llm());
        var clock = new AtomicLong();
        var deadline = ProcessPrepareDeadline.start(500, clock::get);
        when(client.generate(any(), any(), any(), anyInt(), any())).thenAnswer(call -> {
            ObjectNode schema = call.getArgument(2);
            var scores = schema.at("/properties/scores");
            assertThat(scores.get("minItems").asInt()).isOne();
            assertThat(scores.get("maxItems").asInt()).isOne();
            assertThat((Duration) call.getArgument(4)).isEqualTo(Duration.ofMillis(clock.get() == 0 ? 500 : 100));
            return clock.getAndSet(400_000_000) == 0
                    ? "{\"scores\":[{\"id\":1,\"score\":0.8}]}" : "{\"scores\":[]}";
        });
        var service = new ProcessRerankService(client, 1);
        assertThatThrownBy(() -> service.score("提交订单", "", pool, deadline))
                .isInstanceOfAny(IllegalArgumentException.class, ProcessModelException.class);
        clock.set(501_000_000);
        assertThatThrownBy(() -> service.score("提交订单", "", pool, deadline))
                .isInstanceOf(IllegalStateException.class);
        verify(client, times(2)).generate(any(), any(), any(), anyInt(), any());
    }
}
