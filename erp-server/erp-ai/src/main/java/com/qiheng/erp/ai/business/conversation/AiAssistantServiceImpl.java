package com.qiheng.erp.ai.business.conversation;

import com.qiheng.erp.ai.shared.constant.ConversationDefaults;
import com.qiheng.erp.ai.infrastructure.persistence.entity.AiConversation;
import com.qiheng.erp.ai.infrastructure.persistence.entity.AiMessage;
import com.qiheng.erp.ai.business.conversation.api.vo.AssistantOverviewVO;
import com.qiheng.erp.ai.business.conversation.api.vo.ChatMessageVO;
import com.qiheng.erp.ai.business.conversation.api.vo.ConversationCursorPageVO;
import com.qiheng.erp.ai.business.conversation.api.vo.ConversationDetailVO;
import com.qiheng.erp.ai.business.conversation.api.vo.ConversationMessagePageVO;
import com.qiheng.erp.ai.business.conversation.api.vo.ConversationSummaryVO;
import com.qiheng.erp.ai.infrastructure.persistence.mapper.AiAgentTraceMapper;
import com.qiheng.erp.ai.infrastructure.persistence.mapper.AiConversationMapper;
import com.qiheng.erp.ai.infrastructure.persistence.mapper.AiMessageMapper;
import com.qiheng.erp.ai.business.conversation.AiAssistantService;
import com.qiheng.erp.ai.business.conversation.VisibleMessageCodec;
import com.qiheng.erp.ai.business.conversation.ConversationExecutionLock;
import com.qiheng.erp.common.exception.BizException;
import com.qiheng.erp.common.exception.ErrorCode;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionTemplate;
import org.redisson.api.RLock;

import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.time.format.DateTimeParseException;
import java.util.List;

/**
 * AI 助手业务实现。
 *
 * @author Li
 * @since 2026-10-15
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class AiAssistantServiceImpl implements AiAssistantService {

    private static final DateTimeFormatter TIME_FORMATTER = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss");

    private final AiConversationMapper conversationMapper;
    private final AiMessageMapper messageMapper;
    private final VisibleMessageCodec messageCodec;
    private final ConversationExecutionLock executionLock;
    private final TransactionTemplate transactions;
    private final AiAgentTraceMapper traceMapper;
    private final ConversationCheckpointCleaner checkpointCleaner;

    /**
     *  会话列表，按最近一次活动倒序。
     */
    @Override
    public AssistantOverviewVO overview(Long userId) {
        List<AiConversation> rows = conversationMapper.selectOverviewByUser(userId);
        List<ConversationSummaryVO> summaries = rows.stream()
                .map(this::toSummary)
                .toList();
        return new AssistantOverviewVO(currentTime(), summaries);
    }

    /** 读取最近活动的会话，额外取一条判断是否存在下一页。 */
    @Override
    public ConversationCursorPageVO pageConversations(Long userId, String beforeTime, Long beforeId) {
        if ((beforeTime == null) != (beforeId == null)) {
            throw new BizException(ErrorCode.PARAM_ERROR.getCode(), "会话分页游标不完整");
        }
        LocalDateTime time;
        try {
            time = beforeTime == null ? null : LocalDateTime.parse(beforeTime, TIME_FORMATTER);
        } catch (DateTimeParseException error) {
            throw new BizException(ErrorCode.PARAM_ERROR.getCode(), "会话分页时间格式错误");
        }
        var rows = conversationMapper.selectPage(userId, time, beforeId);
        boolean hasMore = rows.size() > 50;
        var page = hasMore ? rows.subList(0, 50) : rows;
        var last = hasMore ? page.getLast() : null;
        return new ConversationCursorPageVO(page.stream().map(this::toSummary).toList(), hasMore,
                last == null ? null : format(last.getLastMessageAt()), last == null ? null : String.valueOf(last.getId()));
    }

    /**
     *  创建会话。
     */
    @Override
    public ConversationDetailVO create(Long userId) {
        AiConversation conversation = new AiConversation()
                .setUserId(userId)
                .setTitle(ConversationDefaults.TITLE)
                .setDescription(ConversationDefaults.DESCRIPTION)
                .setCreateTime(LocalDateTime.now())
                .setUpdateTime(LocalDateTime.now());
        transactions.executeWithoutResult(status -> conversationMapper.insert(conversation));
        return toDetail(conversation);
    }

    /**
     *  会话详情。
     */
    @Override
    public ConversationDetailVO detail(Long conversationId, Long userId) {
        AiConversation conversation = conversationMapper.selectOwned(conversationId, userId);
        if (conversation == null) {
            throw new BizException(ErrorCode.DATA_NOT_FOUND);
        }
        return toDetail(conversation);
    }

    /** 在短事务内修改当前用户的会话标题。 */
    @Override
    public void rename(Long conversationId, Long userId, String title) {
        AiConversation conversation = conversationMapper.selectOwned(conversationId, userId);
        if (conversation == null) {
            throw new BizException(ErrorCode.DATA_NOT_FOUND);
        }
        transactions.executeWithoutResult(status -> conversationMapper.updateTitle(conversationId, title));
    }

    /** 在会话锁内提交逻辑删除，不触碰原始记忆和经验数据。 */
    @Override
    public void delete(Long conversationId, Long userId) {
        if (conversationMapper.selectOwned(conversationId, userId) == null) {
            throw new BizException(ErrorCode.DATA_NOT_FOUND);
        }
        RLock lock = executionLock.of(conversationId);
        if (!lock.tryLock()) {
            throw new BizException("会话正在执行，请结束后再删除");
        }
        try {
            // 事务提交完成后才释放锁，执行入口不会读到尚未提交的删除状态。
            transactions.executeWithoutResult(status -> {
                if (conversationMapper.selectOwned(conversationId, userId) == null) {
                    throw new BizException(ErrorCode.DATA_NOT_FOUND);
                }
                messageMapper.softDeleteByConversation(conversationId, userId);
                // 流水是审计事实，没有软删语义，随会话一并物理删除。
                traceMapper.deleteByConversation(userId, conversationId);
                conversationMapper.softDelete(conversationId);
            });
            // 事务提交后再清 Redis；失败只记日志，不回滚已完成的数据库删除。
            checkpointCleaner.clearConversation(userId, conversationId);
        } finally {
            lock.unlock();
        }
    }

    /** 按原展示协议读取历史消息，旧问题和计划仍可回看。 */
    @Override
    public ConversationMessagePageVO pageMessages(Long conversationId, Long userId, int pageNum, int pageSize) {
        AiConversation conversation = conversationMapper.selectOwned(conversationId, userId);
        if (conversation == null) {
            throw new BizException(ErrorCode.DATA_NOT_FOUND);
        }
        int safePageNum = Math.max(pageNum, 1);
        int safePageSize = Math.min(Math.max(pageSize, 1), 100);
        int offset = (safePageNum - 1) * safePageSize;
        // 按轮次分页：先取本页涉及的轮次，再取这些轮次的全部消息，避免把一轮切在两页。
        long total = messageMapper.countVisibleTurns(conversationId, userId);
        List<AiMessage> rows = List.of();
        if (total > 0) {
            List<String> turnKeys = messageMapper.selectVisibleTurnKeys(conversationId, userId, offset, safePageSize);
            if (!turnKeys.isEmpty()) {
                rows = messageMapper.selectMessagesByTurnKeys(conversationId, userId, turnKeys);
            }
        }
        List<ChatMessageVO> records = rows.stream().map(messageCodec::toView).toList();
        return new ConversationMessagePageVO(records, total, safePageNum, safePageSize);
    }

    /** 使用最近消息时间生成会话列表摘要。 */
    private ConversationSummaryVO toSummary(AiConversation conversation) {
        String updatedAt = conversation.getLastMessageAt() == null
                ? format(conversation.getUpdateTime())
                : format(conversation.getLastMessageAt());
        return new ConversationSummaryVO(
                String.valueOf(conversation.getId()),
                conversation.getTitle(),
                conversation.getDescription(),
                updatedAt,
                "WAITING_USER".equals(conversation.getLastRunStatus())
        );
    }

    /**
     *  转换为会话详情。
     */
    private ConversationDetailVO toDetail(AiConversation conversation) {
        String updatedAt = format(conversation.getLastMessageAt() == null ? conversation.getUpdateTime() : conversation.getLastMessageAt());
        boolean awaitingUser = "WAITING_USER".equals(
                messageMapper.latestRunStatus(conversation.getId(), conversation.getUserId()));
        return new ConversationDetailVO(
                String.valueOf(conversation.getId()),
                conversation.getTitle(),
                conversation.getDescription(),
                updatedAt,
                awaitingUser
        );
    }

    /** 返回页面概览使用的当前时间。 */
    private String currentTime() {
        return format(LocalDateTime.now());
    }

    /** 按现有展示格式输出时间，未产生消息时允许为空。 */
    private String format(LocalDateTime time) {
        return time == null ? null : time.format(TIME_FORMATTER);
    }
}
