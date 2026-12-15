package com.qiheng.erp.ai.agent.analysis;

import com.qiheng.erp.ai.shared.context.AgentToolContext;
import com.qiheng.erp.ai.capability.python.AnalysisSandboxBusyException;
import com.qiheng.erp.ai.capability.python.AnalysisSandboxPool;
import com.qiheng.erp.ai.capability.python.AnalysisSandboxUnavailableException;
import com.qiheng.erp.ai.capability.python.PythonSandboxRuntime;
import com.qiheng.erp.ai.capability.python.PythonSandboxSession;
import com.qiheng.erp.ai.capability.python.PythonTaskContext;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Set;
import java.util.LinkedHashSet;
import java.util.List;

/**
 * 单次分析任务的数据及按需取得的沙箱租约，由任务入口负责关闭。
 *
 * <p>任务第一次需要 Python 时才从分析池借用沙箱；之后整个任务独占该租约。
 * 容器异常或执行超时后租约失效，后续调用会从池重新借用并触发数据集重备。</p>
 *
 * @author Li
 * @since 2026-11-10
 */
public final class AnalysisTaskContext implements AutoCloseable, PythonTaskContext {
    private final AgentToolContext identity;
    private final String taskId;
    private final PythonSandboxRuntime runtime;
    private final AnalysisSandboxPool pool;
    private final Map<String, Map<String, Object>> preparedDatasets = new LinkedHashMap<>();
    private final Set<String> usedDatasetIds = new LinkedHashSet<>();
    private AnalysisSandboxPool.Lease lease;
    private PythonSandboxSession sandbox;
    private boolean recreated;
    private boolean sandboxLost;
    private boolean closed;

    /** 不启用分析池的兼容构造器，供单元测试和未注入池的场景使用。 */
    public AnalysisTaskContext(AgentToolContext identity, String taskId, PythonSandboxRuntime runtime) {
        this(identity, taskId, runtime, null);
    }

    /** 创建轻量任务上下文，不启动沙箱；第一次需要 Python 时再借用。 */
    public AnalysisTaskContext(AgentToolContext identity, String taskId, PythonSandboxRuntime runtime,
                               AnalysisSandboxPool pool) {
        this.identity = identity;
        this.taskId = taskId;
        this.runtime = runtime;
        this.pool = pool;
        runtime.startTask(taskId);
    }

    /** 取得服务端提供的可信身份。 */
    public AgentToolContext identity() {
        return identity;
    }

    /** 取得本次分析任务 ID。 */
    public String taskId() {
        return taskId;
    }

    /** 分析过程发生变化时刷新沙箱活动时间。 */
    public void touch() {
        runtime.touchTask(taskId);
    }

    /** 取得本任务已准备的数据集，调用方须持有任务锁。 */
    public synchronized Map<String, Map<String, Object>> preparedDatasets() {
        if (closed) {
            throw new IllegalStateException("分析任务已结束");
        }
        return preparedDatasets;
    }

    /** 仅记录本次实际成功查询或读取的数据集。 */
    public synchronized void recordDataset(String id) {
        if (id != null && !id.isBlank()) {
            usedDatasetIds.add(id);
        }
    }

    /** 返回任务内的已使用数据集，不包含仅展示的目录。 */
    public synchronized List<String> usedDatasetIds() {
        return List.copyOf(usedDatasetIds);
    }

    /**
     * 取得当前任务的沙箱；第一次调用从池借用，之后复用同一租约。
     *
     * @return 当前任务的沙箱会话
     */
    public synchronized PythonSandboxSession sandbox() {
        if (closed) {
            throw new IllegalStateException("分析任务已结束");
        }
        if (pool == null) {
            if (sandbox == null || sandbox.isClosed()) {
                sandbox = runtime.openSession(taskId);
            }
            return sandbox;
        }
        if (lease == null || sandbox == null || sandbox.isClosed()) {
            if (sandbox != null && sandbox.isClosed()) {
                sandboxLost = true;
            }
            closeLease();
            try {
                lease = pool.borrow(AnalysisSandboxPool.BORROW_TIMEOUT);
                sandbox = lease.session();
                recreated = sandboxLost;
                sandboxLost = false;
            } catch (InterruptedException error) {
                Thread.currentThread().interrupt();
                throw new AnalysisSandboxBusyException("分析环境等待被中断，本次未执行。");
            } catch (AnalysisSandboxUnavailableException error) {
                closeLease();
                throw error;
            }
        }
        return sandbox;
    }

    /** 当前租约是否是在旧容器失效后重新取得的新容器。 */
    public synchronized boolean sandboxRecreated() {
        return recreated;
    }

    /** 是否使用分析池；兼容构造器下为 false。 */
    public boolean usesAnalysisPool() {
        return pool != null;
    }

    /** 执行超时或通讯失败后作废当前租约；后续调用会重新借用。 */
    public synchronized void invalidateSandbox() {
        if (pool == null) {
            if (sandbox != null) {
                sandbox.close();
                sandbox = null;
            }
            sandboxLost = true;
            return;
        }
        var old = lease;
        lease = null;
        sandbox = null;
        sandboxLost = true;
        if (old != null) {
            old.cancel();
            old.close();
        }
    }

    /** 任务结束时先释放租约，再解除任务登记；池容器不归本任务所有。 */
    @Override
    public synchronized void close() {
        if (closed) {
            return;
        }
        closed = true;
        try {
            if (pool == null) {
                if (sandbox != null) {
                    sandbox.close();
                    sandbox = null;
                }
            } else {
                closeLease();
            }
        } finally {
            runtime.finishTask(taskId);
        }
    }

    private void closeLease() {
        if (lease != null) {
            var old = lease;
            lease = null;
            sandbox = null;
            old.close();
        }
    }
}