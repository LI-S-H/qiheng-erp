package com.qiheng.erp.ai.infrastructure.persistence.mapper;

import com.baomidou.mybatisplus.annotation.IdType;
import com.baomidou.mybatisplus.annotation.TableId;
import com.baomidou.mybatisplus.annotation.TableName;
import com.github.yulichang.base.MPJBaseMapper;
import com.qiheng.erp.ai.infrastructure.persistence.entity.AiConversation;
import org.apache.ibatis.annotations.Options;
import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.annotations.Select;
import org.apache.ibatis.annotations.Update;

import java.time.LocalDateTime;
import java.util.List;

/**
 * <p>
 * AI 会话表 Mapper 接口
 * </p>
 *
 * @author Li
 * @since 2026-10-08
 */
public interface AiConversationMapper extends MPJBaseMapper<AiConversation> {

    /**
     * 历史读取只校验归属和存活状态，不再持有旧聊天轮次的写锁。
     */
    @Select("SELECT * FROM ai_conversation WHERE id=#{id} AND user_id=#{userId} AND deleted=0")
    @Options(timeout = 30)
    AiConversation selectOwned(@Param("id") Long id, @Param("userId") Long userId);

    /**
     * 当前用户的会话列表，按最近一次活动倒序。
     *
     * <p>刚建好、还没发过消息的会话按创建时间参与排序，否则会在列表里沉底。</p>
     */
    @Select("""
        SELECT c.id, c.user_id, c.title, c.description, c.last_message_at, c.create_time,
               c.update_time, c.deleted, c.version,
               (SELECT m.run_status FROM ai_message m
                 WHERE m.conversation_id = c.id AND m.user_id = c.user_id
                   AND m.kind = 'USER_INPUT' AND m.deleted = 0
                 ORDER BY m.seq DESC LIMIT 1) AS last_run_status
        FROM ai_conversation c
        WHERE c.user_id = #{userId} AND c.deleted = 0
        ORDER BY COALESCE(c.last_message_at, c.create_time) DESC, c.id DESC
        LIMIT 50
        """)
    @Options(timeout = 30)
    List<AiConversation> selectOverviewByUser(@Param("userId") Long userId);

    /** 按活动时间和 ID 倒序读取游标页；旧活动时间与消息时间不一致时取较新值。 */
    @Select("""
        <script>
        SELECT history.id, history.user_id, history.title, history.description, history.create_time,
               history.update_time, history.deleted, history.version, history.last_message_at,
               (SELECT m.run_status FROM ai_message m
                 WHERE m.conversation_id = history.id AND m.user_id = history.user_id
                   AND m.kind = 'USER_INPUT' AND m.deleted = 0
                 ORDER BY m.seq DESC LIMIT 1) AS last_run_status
        FROM (
          SELECT c.id, c.user_id, c.title, c.description, c.create_time, c.update_time, c.deleted, c.version,
                 GREATEST(COALESCE(c.last_message_at, c.create_time), COALESCE((SELECT MAX(m.create_time) FROM ai_message m
                   WHERE m.conversation_id = c.id AND m.deleted = 0), c.create_time)) AS last_message_at
          FROM ai_conversation c WHERE c.user_id = #{userId} AND c.deleted = 0
        ) history
        <if test="beforeTime != null">
          WHERE history.last_message_at &lt; #{beforeTime} OR (history.last_message_at = #{beforeTime} AND history.id &lt; #{beforeId})
        </if>
        ORDER BY history.last_message_at DESC, history.id DESC LIMIT 51
        </script>
        """)
    List<AiConversation> selectPage(@Param("userId") long userId, @Param("beforeTime") LocalDateTime beforeTime,
                                    @Param("beforeId") Long beforeId);

    /**
     * 追加消息后刷新会话的最近活动时间，会话列表据此排序。
     */
    @Update("""
        UPDATE ai_conversation
        SET last_message_at = #{lastMessageAt},
            version = version + 1
        WHERE id = #{id} AND deleted = 0
        """)
    @Options(timeout = 30)
    int touchLastMessageAt(@Param("id") Long id, @Param("lastMessageAt") LocalDateTime lastMessageAt);

    /**
     * 只改标题：首条需求自动命名和用户手动重命名共用。
     */
    @Update("""
        UPDATE ai_conversation
        SET title = #{title},
            version = version + 1
        WHERE id = #{id} AND deleted = 0
        """)
    @Options(timeout = 30)
    int updateTitle(@Param("id") Long id, @Param("title") String title);

    /**
     * 软删除会话，乐观锁自增。
     */
    @Update("""
        UPDATE ai_conversation
        SET deleted = 1, version = version + 1
        WHERE id = #{id} AND deleted = 0
        """)
    @Options(timeout = 30)
    int softDelete(@Param("id") Long id);
}
