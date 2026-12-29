package com.qiheng.erp.ai.agent.analysis.config;

import com.alibaba.cloud.ai.graph.skills.registry.SkillRegistry;
import com.qiheng.erp.ai.agent.analysis.AnalysisAgentService;
import com.qiheng.erp.ai.capability.skill.ReadSkillFileTool;
import com.qiheng.erp.ai.capability.python.PythonAnalysisTool;
import com.qiheng.erp.ai.capability.python.AnalysisSandboxPool;
import com.qiheng.erp.ai.capability.python.PythonSandboxRuntime;
import com.qiheng.erp.ai.infrastructure.persistence.mapper.AiAgentTraceMapper;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.qiheng.erp.ai.agent.runtime.context.ContextCompressionFactory;
import com.qiheng.erp.ai.agent.runtime.interceptor.ToolJsonInterceptor;
import com.qiheng.erp.ai.capability.experience.ExperienceInjectionFactory;
import com.qiheng.erp.ai.capability.experience.SearchExperienceToolFactory;
import com.qiheng.erp.ai.agent.runtime.interceptor.BusinessGraphInterceptor;
import com.qiheng.erp.ai.capability.knowledge.BusinessGraphProvider;
import com.qiheng.erp.ai.capability.dataset.ReadDatasetTool;
import com.qiheng.erp.ai.capability.dataset.ListDatasetsTool;
import com.qiheng.erp.ai.capability.python.AnalysisResultTool;
import com.qiheng.erp.ai.capability.dataset.DatasetManager;
import com.qiheng.erp.ai.capability.python.AnalysisResultStore;
import com.qiheng.erp.ai.capability.sql.SqlQueryTool;
import com.qiheng.erp.common.mq.SystemExceptionMqPublisher;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.ai.chat.model.ChatModel;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Conditional;
import org.springframework.context.annotation.Configuration;
import org.springframework.core.io.ClassPathResource;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import com.qiheng.erp.ai.capability.experience.ExperienceTaskService;
import com.qiheng.erp.ai.business.forecast.tool.ForecastAnalysisTool;
import com.qiheng.erp.ai.agent.knowledge.tool.ReadDomainKnowledgeTool;
import com.qiheng.erp.ai.agent.knowledge.tool.SearchDomainKnowledgeTool;

import com.qiheng.erp.ai.infrastructure.config.condition.AiModelEnabledCondition;
import com.qiheng.erp.ai.capability.knowledge.BusinessGraphProvider;
/** 配置独立数据分析智能体；暂不向主智能体注册。 */
@Configuration(proxyBeanMethods = false)
@Conditional(AiModelEnabledCondition.class)
public class AnalysisAgentConfiguration {
    @Autowired(required = false)
    private ExperienceInjectionFactory experienceInjection;
    @Autowired(required = false)
    private SearchExperienceToolFactory experienceTools;

    /** 分析专用双容器池；预测池独立管理，不复用这里的容器。 */
    @Bean(destroyMethod = "close")
    public AnalysisSandboxPool analysisSandboxPool(
            PythonSandboxRuntime sandboxRuntime,
            @Value("${erp.ai.python.analysis-pool-size:2}") int size,
            @Value("${erp.ai.python.sandbox-idle-timeout:PT1H}") Duration idleTimeout) {
        return new AnalysisSandboxPool(sandboxRuntime, size, idleTimeout);
    }

    /** 使用基础 Pro 模型和独立任务工具创建分析入口。 */
    @Bean
    public AnalysisAgentService analysisAgentService(
            @Qualifier("proChatModel") ChatModel model,
            PythonAnalysisTool tools, PythonSandboxRuntime sandboxRuntime, AiAgentTraceMapper traces, ObjectMapper mapper,
            ObjectProvider<SqlQueryTool> sql, ObjectProvider<ReadDatasetTool> datasets,
            ObjectProvider<SystemExceptionMqPublisher> publisher, ObjectProvider<ListDatasetsTool> datasetList,
            AnalysisResultTool results, DatasetManager datasetManager, AnalysisResultStore resultStore,
            BusinessGraphProvider businessGraph, ContextCompressionFactory compression,
            @Qualifier("analysisSkillRegistry") SkillRegistry skills,
            @Qualifier("analysisReadSkillFileTool") ReadSkillFileTool skillFileTool,
            ExperienceTaskService experienceTasks, AnalysisSandboxPool sandboxPool,
            ForecastAnalysisTool forecastTool,
            ObjectProvider<SearchDomainKnowledgeTool> domainSearchTool,
            ObjectProvider<ReadDomainKnowledgeTool> domainReadTool,
            ObjectProvider<com.qiheng.erp.ai.agent.knowledge.tool.SearchMetricKnowledgeTool> metricSearchTool)
            throws IOException {
        String prompt = new ClassPathResource("prompts/analysis-agent.md")
                .getContentAsString(StandardCharsets.UTF_8);
        AnalysisAgentService service = new AnalysisAgentService(model, tools, sandboxRuntime, prompt, traces, mapper,
                sql.getIfAvailable(), datasets.getIfAvailable(), new ToolJsonInterceptor(mapper, publisher.getIfAvailable()),
                datasetList.getIfAvailable(), results, datasetManager, resultStore, compression,
                experienceInjection, experienceTools, skills, skillFileTool, forecastTool,
                domainSearchTool.getIfAvailable(), domainReadTool.getIfAvailable(),
                metricSearchTool.getIfAvailable(), new BusinessGraphInterceptor(businessGraph));
        service.setExperienceTasks(experienceTasks);
        service.setSandboxPool(sandboxPool);
        return service;
    }
}
