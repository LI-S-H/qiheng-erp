package com.qiheng.erp.ai.capability.knowledge.common.model;

/**
 * 已完成的一轮用户与助手对话，供各知识层判断指代和改写查询使用。
 *
 * <p>工具消息、系统消息与压缩摘要不进入该结构，知识业务层不直接操作智能体消息列表。</p>
 */
public record ConversationTurn(String user, String assistant) {

    public ConversationTurn {
        user = user == null ? "" : user.strip();
        assistant = assistant == null ? "" : assistant.strip();
    }

    public boolean isEmpty() {
        return user.isEmpty() && assistant.isEmpty();
    }
}
