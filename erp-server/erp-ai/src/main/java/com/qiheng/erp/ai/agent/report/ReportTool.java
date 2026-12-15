package com.qiheng.erp.ai.agent.report;

import com.alibaba.cloud.ai.graph.agent.tools.ToolContextHelper;
import com.qiheng.erp.ai.agent.runtime.interceptor.TrustedToolContextInterceptor;
import com.qiheng.erp.ai.shared.context.AgentToolContext;
import com.qiheng.erp.ai.agent.report.graph.ReportService;
import org.springframework.ai.chat.model.ToolContext;
import org.springframework.ai.tool.annotation.Tool;
import org.springframework.ai.tool.annotation.ToolParam;
import java.util.List;
import java.util.Map;

/** 接收主智能体的分析交接并生成报告。 */
public final class ReportTool {
    private final ReportService reports;

    public ReportTool(ReportService reports) {
        this.reports = reports;
    }

    /** 使用服务端上下文交接任务，不允许模型指定用户或轮次。 */
    @Tool(name = "createReport", description = "在取数、计算和核对全部完成后，把多步骤分析整理成正式报告。"
            + "调用前必须已完成所有分析步骤；简单问题直接回答，无须调用。"
            + "返回标题占位符，需原样输出到答复中，完整报告由该位置的卡片展示。")
    public Map<String, Object> createReport(
            @ToolParam(description = "按顺序交接各步骤的目的、操作、具体发现及对应数据集和分析结果 ID") List<ReportAnalysisStep> analysisSteps,
            @ToolParam(required = false, description = "影响整体分析结论的数据范围、缺口或其他局限；没有时省略") String limitations,
            ToolContext context) throws Exception {
        AgentToolContext identity = ToolContextHelper.getMetadata(context, AgentToolContext.CONTEXT_KEY, AgentToolContext.class)
                .orElseThrow(() -> new IllegalStateException("缺少可信工具身份"));
        String runId = ToolContextHelper.getMetadata(context, AgentToolContext.CURRENT_RUN_ID, String.class)
                .orElseThrow(() -> new IllegalStateException("缺少当前运行标识"));
        var progress = ToolContextHelper.getMetadata(context, ReportProgress.METADATA_KEY, ReportProgress.class);
        if (progress.isPresent()) {
            return reports.runForMainAgent(analysisSteps, limitations, identity, runId, progress.get());
        }
        return reports.runForMainAgent(analysisSteps, limitations, identity, runId);
    }
}
