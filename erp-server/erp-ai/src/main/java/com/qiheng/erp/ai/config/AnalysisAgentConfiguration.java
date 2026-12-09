package com.qiheng.erp.ai.config;

import com.alibaba.cloud.ai.graph.skills.registry.SkillRegistry;
import com.qiheng.erp.ai.analysis.AnalysisAgentService;
import com.qiheng.erp.ai.skill.tool.ReadSkillFileTool;
import com.qiheng.erp.ai.python.tool.PythonAnalysisTool;
import com.qiheng.erp.ai.python.sandbox.AnalysisSandboxPool;
import com.qiheng.erp.ai.python.sandbox.PythonSandboxRuntime;
import com.qiheng.erp.ai.mapper.AiAgentTraceMapper;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.qiheng.erp.ai.agent.context.ContextCompressionFactory;
import com.qiheng.erp.ai.agent.interceptor.ToolJsonInterceptor;
import com.qiheng.erp.ai.experience.ExperienceInjectionFactory;
import com.qiheng.erp.ai.experience.tool.SearchExperienceToolFactory;
import com.qiheng.erp.ai.agent.interceptor.BusinessGraphInterceptor;
import com.qiheng.erp.ai.knowledge.graph.BusinessGraphProvider;
import com.qiheng.erp.ai.dataset.tool.ReadDatasetTool;
import com.qiheng.erp.ai.dataset.tool.ListDatasetsTool;
import com.qiheng.erp.ai.python.tool.AnalysisResultTool;
import com.qiheng.erp.ai.dataset.DatasetManager;
import com.qiheng.erp.ai.python.result.AnalysisResultStore;
import com.qiheng.erp.ai.sql.tool.SqlQueryTool;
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
import com.qiheng.erp.ai.experience.ExperienceTaskService;
import com.qiheng.erp.ai.forecast.ForecastAnalysisTool;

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
            ForecastAnalysisTool forecastTool) throws IOException {
        String prompt = new ClassPathResource("prompts/analysis-agent.md")
                .getContentAsString(StandardCharsets.UTF_8);
        AnalysisAgentService service = new AnalysisAgentService(model, tools, sandboxRuntime, prompt, traces, mapper,
                sql.getIfAvailable(), datasets.getIfAvailable(), new ToolJsonInterceptor(mapper, publisher.getIfAvailable()),
                datasetList.getIfAvailable(), results, datasetManager, resultStore, compression,
                experienceInjection, experienceTools, skills, skillFileTool, forecastTool,
                new BusinessGraphInterceptor(businessGraph));
        service.setExperienceTasks(experienceTasks);
        service.setSandboxPool(sandboxPool);
        return service;
    }
}
