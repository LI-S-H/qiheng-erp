package com.qiheng.erp.ai.infrastructure.config;

import com.qiheng.erp.ai.infrastructure.config.properties.AiChatProperties;
import com.qiheng.erp.ai.infrastructure.config.properties.AiContextProperties;
import com.qiheng.erp.ai.infrastructure.config.properties.AiDomainKnowledgeProperties;
import com.qiheng.erp.ai.infrastructure.config.properties.AiExperienceProperties;
import com.qiheng.erp.ai.infrastructure.config.properties.AiMetricProperties;
import com.qiheng.erp.ai.infrastructure.config.properties.AiProcessKnowledgeProperties;
import com.qiheng.erp.ai.infrastructure.config.properties.AiSchemaProperties;
import com.qiheng.erp.ai.infrastructure.config.properties.AiSkillProperties;
import com.qiheng.erp.ai.infrastructure.config.properties.AiSqlProperties;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.annotation.Configuration;

import com.qiheng.erp.ai.infrastructure.config.condition.AiSqlEnabledCondition;
/**
 * 配置属性类的统一注册入口。
 *
 * <p><b>刻意不带 {@code @Conditional}</b>：属性 Bean 必须无条件存在。
 * 如果把它挂在 {@link ChatModelConfiguration} 这类"模型可用才装配"的类上，
 * 没配 API Key 的环境里属性 Bean 就不会创建，而取数执行器只看
 * {@link AiSqlEnabledCondition}，启动时直接找不到依赖。</p>
 *
 * <p>属性 Bean 本身只是一份不可变的值对象，没有连接、没有线程，
 * 即使 AI 关闭也不会有运行成本。</p>
 *
 * @author Li
 * @since 2026-10-26
 */
@Configuration(proxyBeanMethods = false)
@EnableConfigurationProperties({
        AiSqlProperties.class,
        AiChatProperties.class,
        AiContextProperties.class,
        AiExperienceProperties.class,
        AiSchemaProperties.class,
        AiSkillProperties.class,
        AiMetricProperties.class,
        AiDomainKnowledgeProperties.class,
        AiProcessKnowledgeProperties.class
})
public class AiPropertiesConfiguration {
}
