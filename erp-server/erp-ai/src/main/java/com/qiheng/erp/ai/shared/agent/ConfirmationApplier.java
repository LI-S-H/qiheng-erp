package com.qiheng.erp.ai.shared.agent;

import com.alibaba.cloud.ai.graph.RunnableConfig;
import com.alibaba.cloud.ai.graph.checkpoint.Checkpoint;

/**
 * 锁内执行的确认写入；由业务服务提供回执内容，主智能体负责检查点与恢复。
 *
 * @author Li
 * @since 2026-12-15
 */
@FunctionalInterface
public interface ConfirmationApplier {
    /**
     * 在会话锁内写入工具结果并保存记录。
     *
     * @param config     本轮运行配置
     * @param checkpoint 当前检查点
     * @throws Exception 写入失败
     */
    void apply(RunnableConfig config, Checkpoint checkpoint) throws Exception;
}
