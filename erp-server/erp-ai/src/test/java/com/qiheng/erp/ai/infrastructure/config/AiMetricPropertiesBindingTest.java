package com.qiheng.erp.ai.infrastructure.config;

import com.qiheng.erp.ai.infrastructure.config.properties.AiMetricProperties;
import org.junit.jupiter.api.Test;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;

import static org.assertj.core.api.Assertions.assertThat;

/** V1.3 指标配置绑定契约：正常预算、末块宽限与整轮准备超时。 */
class AiMetricPropertiesBindingTest {

    private final ApplicationContextRunner runner = new ApplicationContextRunner()
            .withUserConfiguration(AiPropertiesConfiguration.class);

    @Test
    void bindsNewV13FieldsAndDefaults() {
        runner.run(context -> {
            AiMetricProperties defaults = context.getBean(AiMetricProperties.class);
            assertThat(defaults.enabled()).isTrue();
            assertThat(defaults.tableOnlyAuthorization()).isTrue();
            assertThat(defaults.contextMaxTokens()).isEqualTo(12000);
            assertThat(defaults.contextOverflowTokens()).isEqualTo(256);
            assertThat(defaults.prepareTimeoutMs()).isEqualTo(5000);
            assertThat(defaults.extractor().url()).isEqualTo("http://127.0.0.1:11434");
            assertThat(defaults.extractor().model()).isEqualTo("qwen3:4b-instruct-2507-q4_K_M");
        });
        runner.withPropertyValues(
                        "erp.ai.metric.context-max-tokens=8000",
                        "erp.ai.metric.context-overflow-tokens=128",
                        "erp.ai.metric.prepare-timeout-ms=4200",
                        "erp.ai.metric.fusion.threshold=0.75",
                        "erp.ai.metric.extractor.url=http://127.0.0.1:11435",
                        "erp.ai.metric.extractor.model=qwen3.5:4b")
                .run(context -> {
                    AiMetricProperties properties = context.getBean(AiMetricProperties.class);
                    assertThat(properties.contextMaxTokens()).isEqualTo(8000);
                    assertThat(properties.contextOverflowTokens()).isEqualTo(128);
                    assertThat(properties.prepareTimeoutMs()).isEqualTo(4200);
                    assertThat(properties.fusion().threshold()).isEqualTo(0.75);
                    assertThat(properties.extractor().url()).isEqualTo("http://127.0.0.1:11435");
                    assertThat(properties.extractor().model()).isEqualTo("qwen3.5:4b");
                });
    }

    @Test
    void rejectsNegativeOverflowAndNonPositiveTimeout() {
        runner.withPropertyValues("erp.ai.metric.context-overflow-tokens=-1")
                .run(context -> assertThat(context).hasFailed());
        runner.withPropertyValues("erp.ai.metric.prepare-timeout-ms=0")
                .run(context -> assertThat(context).hasFailed());
        runner.withPropertyValues("erp.ai.metric.fusion.threshold=1.2")
                .run(context -> assertThat(context).hasFailed());
    }
}
