package com.qiheng.erp.ai.capability.python;

import com.qiheng.erp.ai.shared.context.AgentToolContext;

import java.util.Map;

/**
 * Python 工具所需的最小任务上下文。
 *
 * <p>分析智能体持有完整任务状态；Python 能力只依赖这里的读取、沙箱和失效方法，
 * 避免能力包反向依赖智能体包。</p>
 *
 * @author Li
 * @since 2026-12-15
 */
public interface PythonTaskContext {
    /** 工具元数据中的任务上下文键，分析入口和拦截器共用。 */
    String CONTEXT_KEY = "analysisTask";

    /**
     * 取得服务端提供的可信身份。
     *
     * @return 当前任务的可信用户与会话信息
     */
    AgentToolContext identity();

    /**
     * 取得本次分析任务 ID。
     *
     * @return 任务 ID
     */
    String taskId();

    /**
     * 取得当前任务的沙箱会话；首次调用时按需借用。
     *
     * @return 当前任务独占的沙箱会话
     */
    PythonSandboxSession sandbox();

    /**
     * 当前沙箱是否是在旧容器失效后重新取得的。
     *
     * @return 重新取得时为 true
     */
    boolean sandboxRecreated();

    /**
     * 取得本任务已准备的数据集；调用方须持有任务锁。
     *
     * @return 数据集 ID 到文件信息的映射
     */
    Map<String, Map<String, Object>> preparedDatasets();

    /**
     * 执行超时或通讯失败后作废当前沙箱租约。
     */
    void invalidateSandbox();

    /**
     * 当前任务是否使用分析沙箱池。
     *
     * @return 使用池时为 true
     */
    boolean usesAnalysisPool();
}
