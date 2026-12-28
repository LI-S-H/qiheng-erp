package com.qiheng.erp.ai.infrastructure.config;

import com.qiheng.erp.ai.infrastructure.config.properties.AiDomainKnowledgeProperties;
import org.junit.jupiter.api.Test;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;

import static org.assertj.core.api.Assertions.assertThat;

class AiDomainKnowledgePropertiesBindingTest {

    private final ApplicationContextRunner runner = new ApplicationContextRunner()
            .withUserConfiguration(AiPropertiesConfiguration.class);

    @Test
    void bindsDefaultsAndOverrides() {
        runner.run(context -> {
            AiDomainKnowledgeProperties defaults = context.getBean(AiDomainKnowledgeProperties.class);
            assertThat(defaults.enabled()).isTrue();
            assertThat(defaults.indexName()).isEqualTo("ai_domain_knowledge");
            assertThat(defaults.embedding().model()).isEqualTo("qwen3-embedding:0.6b");
            assertThat(defaults.embedding().dimensions()).isEqualTo(1024);
            assertThat(defaults.embedding().batchSize()).isEqualTo(8);
            assertThat(defaults.chunking().policy()).isEqualTo("domain-v1");
            assertThat(defaults.chunking().parentMaxTokens()).isEqualTo(2000);
            assertThat(defaults.chunking().childMaxTokens()).isEqualTo(512);
            assertThat(defaults.query().historyTurns()).isEqualTo(2);
            assertThat(defaults.query().historyTokens()).isEqualTo(1500);
            assertThat(defaults.query().topicTokens()).isEqualTo(512);
            assertThat(defaults.retrieval().topKPerRoute()).isEqualTo(15);
            assertThat(defaults.retrieval().numCandidates()).isEqualTo(100);
            assertThat(defaults.fusion().threshold()).isEqualTo(0.60);
            assertThat(defaults.llm().model()).isEqualTo("qwen3.5:2b-erp-10k");
            assertThat(defaults.llm().context()).isEqualTo(10240);
            assertThat(defaults.llm().think()).isFalse();
            assertThat(defaults.rerank().inputBudget()).isEqualTo(8500);
            assertThat(defaults.parent().coverageThreshold()).isEqualTo(0.70);
            assertThat(defaults.parent().shortParentTokens()).isEqualTo(400);
            assertThat(defaults.context().maxTokens()).isEqualTo(17000);
            assertThat(defaults.context().overflowTokens()).isEqualTo(2000);
            assertThat(defaults.context().toolMaxTokens()).isEqualTo(6000);
        });
        runner.withPropertyValues(
                        "erp.ai.domain-knowledge.enabled=false",
                        "erp.ai.domain-knowledge.index-name=custom_domain",
                        "erp.ai.domain-knowledge.embedding.model=custom-embedding",
                        "erp.ai.domain-knowledge.llm.model=custom-2b",
                        "erp.ai.domain-knowledge.llm.context=12288",
                        "erp.ai.domain-knowledge.fusion.threshold=0.65")
                .run(context -> {
                    AiDomainKnowledgeProperties properties = context.getBean(AiDomainKnowledgeProperties.class);
                    assertThat(properties.enabled()).isFalse();
                    assertThat(properties.indexName()).isEqualTo("custom_domain");
                    assertThat(properties.embedding().model()).isEqualTo("custom-embedding");
                    assertThat(properties.llm().model()).isEqualTo("custom-2b");
                    assertThat(properties.llm().context()).isEqualTo(12288);
                    assertThat(properties.fusion().threshold()).isEqualTo(0.65);
                });
    }

    @Test
    void rejectsInvalidBudgetsAndDimensions() {
        runner.withPropertyValues("erp.ai.domain-knowledge.embedding.dimensions=0")
                .run(context -> assertThat(context).hasFailed());
        runner.withPropertyValues("erp.ai.domain-knowledge.chunking.overlap-max-tokens=600")
                .run(context -> assertThat(context).hasFailed());
        runner.withPropertyValues("erp.ai.domain-knowledge.llm.context=512")
                .run(context -> assertThat(context).hasFailed());
        runner.withPropertyValues("erp.ai.domain-knowledge.fusion.threshold=1.5")
                .run(context -> assertThat(context).hasFailed());
        runner.withPropertyValues("erp.ai.domain-knowledge.parent.coverage-threshold=-0.1")
                .run(context -> assertThat(context).hasFailed());
        runner.withPropertyValues("erp.ai.domain-knowledge.rerank.input-budget=10000")
                .run(context -> assertThat(context).hasFailed());
    }
}
