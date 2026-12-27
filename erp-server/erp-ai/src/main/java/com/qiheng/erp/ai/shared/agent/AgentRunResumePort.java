package com.qiheng.erp.ai.shared.agent;

import com.alibaba.cloud.ai.graph.NodeOutput;
import reactor.core.publisher.Flux;

/**
 * 单据确认恢复运行所需的主智能体入口。
 *
 * <p>订单业务只依赖这个端口；具体会话锁、检查点和事件流仍由主智能体实现。</p>
 *
 * @author Li
 * @since 2026-12-15
 */
public interface AgentRunResumePort {
    /**
     * 读取当前会话最近的运行标识。
     *
     * @param userId         会话所属用户
     * @param conversationId 会话编号
     * @return 最近的运行标识；没有运行记录时返回 null
     */
    String currentRunIdForUser(long userId, long conversationId);

    /**
     * 在会话锁内写回确认结果并恢复运行。
     *
     * @param userId         会话所属用户
     * @param conversationId 会话编号
     * @param runId          本轮运行标识
     * @param applier        锁内确认写入
     * @return 恢复后的图事件流
     */
    Flux<NodeOutput> resumeAfterConfirmation(long userId, long conversationId, String runId,
                                             ConfirmationApplier applier);

    /**
     * 同步获取会话锁，供确认接口在返回 HTTP 响应前完成校验和结果写入。
     *
     * @param userId 会话所属用户
     * @param conversationId 会话编号
     * @param runId 本轮运行标识
     * @return 已持有会话锁的确认租约；拿不到锁或检查点缺失时抛异常
     */
    ConfirmationLease acquireConfirmationLease(long userId, long conversationId, String runId);
}
