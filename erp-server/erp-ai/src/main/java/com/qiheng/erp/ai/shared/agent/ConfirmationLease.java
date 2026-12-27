package com.qiheng.erp.ai.shared.agent;

import com.alibaba.cloud.ai.graph.NodeOutput;
import com.alibaba.cloud.ai.graph.RunnableConfig;
import com.alibaba.cloud.ai.graph.checkpoint.Checkpoint;
import reactor.core.publisher.Flux;

/**
 * 同步确认阶段持有的会话锁租约。
 *
 * <p>调用方在 HTTP 线程内完成校验、业务执行和 Tool Response 写入，
 * 确认需要继续运行时通过 {@link #startRun()} 把同一把锁交给后台模型运行；
 * 不需要运行时必须调用 {@link #release()} 释放锁。</p>
 *
 * @author Li
 * @since 2026-12-27
 */
public interface ConfirmationLease {

    /** 与主智能体一致的本轮运行配置。 */
    RunnableConfig config();

    /** 锁内读取的最新检查点。 */
    Checkpoint checkpoint();

    /**
     * 使用当前持有的锁返回模型运行流；订阅后执行，运行结束或失败时释放锁。
     *
     * @return 模型运行事件流
     */
    Flux<NodeOutput> startRun();

    /** 释放会话锁；重复调用无副作用。 */
    void release();
}
