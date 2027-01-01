package com.qiheng.erp.ai.capability.knowledge.process;

import com.qiheng.erp.ai.capability.knowledge.metric.MetricRerankPrompt;
import com.qiheng.erp.ai.infrastructure.config.properties.AiDomainKnowledgeProperties;
import com.qiheng.erp.ai.infrastructure.config.properties.AiMetricProperties;
import com.qiheng.erp.ai.infrastructure.config.properties.AiProcessKnowledgeProperties;
import org.junit.jupiter.api.Test;
import org.springframework.boot.context.properties.bind.Binder;
import org.springframework.boot.env.YamlPropertySourceLoader;
import org.springframework.core.env.StandardEnvironment;
import org.springframework.core.io.ClassPathResource;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.HexFormat;

import static org.assertj.core.api.Assertions.assertThat;

class KnowledgeU3ConfigurationTest {
    static Binder defaults() throws IOException {
        var environment = new StandardEnvironment();
        var sources = environment.getPropertySources();
        sources.remove(StandardEnvironment.SYSTEM_ENVIRONMENT_PROPERTY_SOURCE_NAME);
        sources.remove(StandardEnvironment.SYSTEM_PROPERTIES_PROPERTY_SOURCE_NAME);
        return bind(environment);
    }

    static Binder bind(StandardEnvironment environment) throws IOException {
        var sources = environment.getPropertySources();
        new YamlPropertySourceLoader().load("ai", new ClassPathResource("application-ai.yml"))
                .forEach(sources::addLast);
        return Binder.get(environment);
    }

    @Test
    void bindsFinalMatrixWithoutHostOverrides() throws Exception {
        Binder defaults = defaults();
        var metric = defaults.bind("erp.ai.metric", AiMetricProperties.class).get();
        var domain = defaults.bind("erp.ai.domain-knowledge", AiDomainKnowledgeProperties.class).get();
        var process = defaults.bind("erp.ai.process-knowledge", AiProcessKnowledgeProperties.class).get();
        assertThat(new String[]{metric.extractor().model(), domain.llm().model(), process.llm().model()})
                .containsOnly("qwen3:4b-instruct-2507-q4_K_M");
        assertThat(new int[]{metric.extractor().context(), domain.llm().context(), process.llm().context()})
                .containsOnly(8192);
        assertThat(metric.rerankBatchSize()).isEqualTo(10);
        assertThat(metric.fusion()).extracting("k", "retrievalWeight", "threshold", "finalTopK")
                .containsExactly(5, 0.3, 0.7, 6);
        assertThat(domain.fusion()).extracting("k", "retrievalWeight", "threshold", "finalTopK")
                .containsExactly(5, 0.6, 0.6, 5);
        assertThat(domain.rerank().inputBudget() + domain.rerank().outputReserve() + domain.rerank().margin())
                .isEqualTo(domain.llm().context());
        assertThat(process.fusion()).extracting("k", "retrievalWeight", "threshold", "finalTopK",
                "candidateLimit", "batchSize").containsExactly(60, 0.5, 0.75, 3, 15, 5);
        var sha = MessageDigest.getInstance("SHA-256");
        assertThat(HexFormat.of().formatHex(sha.digest(
                MetricRerankPrompt.SYSTEM_PROMPT.getBytes(StandardCharsets.UTF_8))))
                .isEqualTo("0ac6749079e158d6c466e816111f006a86930006b7657377806093e6cf4970a9");
        assertThat(HexFormat.of().formatHex(sha.digest(
                new ClassPathResource("prompts/process-rerank.md").getContentAsByteArray())))
                .isEqualTo("7e83436bfe368304d2838ac5fc14e9c8fc07a8db5a56e3e012ea3590ea940da4");
    }
}
