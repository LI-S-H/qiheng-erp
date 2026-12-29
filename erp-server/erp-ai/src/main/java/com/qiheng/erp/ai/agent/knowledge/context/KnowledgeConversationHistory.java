package com.qiheng.erp.ai.agent.knowledge.context;

import com.qiheng.erp.ai.capability.knowledge.common.model.ConversationTurn;
import com.qiheng.erp.ai.shared.text.CompressionTranscript;
import org.springframework.ai.chat.messages.AssistantMessage;
import org.springframework.ai.chat.messages.Message;
import org.springframework.ai.chat.messages.UserMessage;

import java.util.ArrayList;
import java.util.List;

/**
 * 智能体接入层的消息历史适配：只提取已完成的普通用户/助手轮次。
 *
 * <p>工具消息、系统消息、带工具调用的中间助手消息、压缩摘要与经验目录不进入知识查询历史，
 * 避免把系统知识或工具正文重复送入本地小模型。</p>
 */
public final class KnowledgeConversationHistory {

    private KnowledgeConversationHistory() {
    }

    /**
     * 提取当前问题之前的已完成轮次。
     *
     * @param messages        检查点中的消息
     * @param currentQuestion 当前用户问题
     * @return 按时间顺序排列的已完成轮次
     */
    public static List<ConversationTurn> completedTurns(List<Message> messages, String currentQuestion) {
        if (messages == null || messages.isEmpty()) {
            return List.of();
        }
        String current = currentQuestion == null ? "" : currentQuestion.strip();
        List<ConversationTurn> turns = new ArrayList<>();
        String pendingUser = null;
        for (Message message : messages) {
            if (message instanceof UserMessage user) {
                String text = user.getText() == null ? "" : user.getText().strip();
                if (text.startsWith(CompressionTranscript.SUMMARY_PREFIX)
                        || text.startsWith(CompressionTranscript.EXPERIENCE_PREFIX)) {
                    pendingUser = null;
                    continue;
                }
                pendingUser = text;
            } else if (message instanceof AssistantMessage assistant) {
                if (assistant.hasToolCalls() || assistant.getText() == null || assistant.getText().isBlank()) {
                    continue;
                }
                if (pendingUser != null && !pendingUser.isBlank()) {
                    turns.add(new ConversationTurn(pendingUser, assistant.getText().strip()));
                    pendingUser = null;
                }
            }
        }
        if (!turns.isEmpty() && turns.getLast().user().equals(current)) {
            turns.removeLast();
        }
        return List.copyOf(turns);
    }
}
