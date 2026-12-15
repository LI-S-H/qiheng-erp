package com.qiheng.erp.ai.infrastructure.persistence.mapper;

import com.github.yulichang.base.MPJBaseMapper;
import com.qiheng.erp.ai.infrastructure.persistence.entity.AiExperience;
import org.apache.ibatis.annotations.Options;
import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.annotations.Select;
import org.apache.ibatis.annotations.Delete;
import org.apache.ibatis.annotations.Insert;

import java.util.List;

/**
 * <p>
 * AI 长期经验表 Mapper 接口
 * </p>
 *
 * @author Li
 * @since 2026-10-15
 */
public interface AiExperienceMapper extends MPJBaseMapper<AiExperience> {

    /** 按主键分页读取全部有效经验，避免把全部正文加载到内存。 */
    @Select("""
        <script>
        SELECT id, agent_type, experience_text, source_task_id, status, effective_from, create_time, update_time
        FROM ai_agent_experience WHERE agent_type = #{agentType} AND status = 'PUBLISHED'
        <if test="afterId != null">AND id &gt; #{afterId}</if>
        ORDER BY id LIMIT #{limit}
        </script>
        """)
    List<AiExperience> selectPublishedPage(@Param("agentType") String agentType,
                                           @Param("afterId") Long afterId, @Param("limit") int limit);

    /** 提交前锁定当前有效集，检查模型处理期间是否发生并发修改。 */
    @Select("""
        <script>
        SELECT id, experience_text FROM ai_agent_experience
        WHERE agent_type = #{agentType} AND status = 'PUBLISHED'
        <if test="afterId != null">AND id &gt; #{afterId}</if>
        ORDER BY id LIMIT #{limit} FOR UPDATE
        </script>
        """)
    List<AiExperience> selectPublishedForUpdatePage(@Param("agentType") String agentType,
                                                    @Param("afterId") Long afterId, @Param("limit") int limit);

    /** 合并时整体物理替换旧经验，删除范围限定本次快照编号。 */
    @Delete("""
        <script>
        DELETE FROM ai_agent_experience WHERE agent_type = #{agentType} AND status = 'PUBLISHED'
        AND id IN <foreach collection="ids" item="id" open="(" separator="," close=")">#{id}</foreach>
        </script>
        """)
    int deletePublishedByIds(@Param("agentType") String agentType, @Param("ids") List<Long> ids);

    /** 批量写入合并结果，调用方预先分配主键。 */
    @Insert("""
        <script>
        INSERT INTO ai_agent_experience
          (id, agent_type, experience_text, source_task_id, status, effective_from, create_time, update_time)
        VALUES <foreach collection="items" item="item" separator=",">
          (#{item.id}, #{item.agentType}, #{item.experienceText}, #{item.sourceTaskId}, #{item.status},
           #{item.effectiveFrom}, #{item.createTime}, #{item.updateTime})
        </foreach>
        </script>
        """)
    int insertPublishedBatch(@Param("items") List<AiExperience> items);

    /**
     * 按智能体类型读取已发布经验，最新的在前。
     *
     * @param agentType 智能体类型
     * @param limit     最多返回条数
     * @return 已发布经验
     */
    @Select("""
        SELECT id, agent_type, experience_text, source_task_id, status, effective_from,
               create_time, update_time
        FROM ai_agent_experience
        WHERE agent_type = #{agentType}
          AND status = 'PUBLISHED'
        ORDER BY id DESC
        LIMIT #{limit}
        """)
    @Options(timeout = 30)
    List<AiExperience> selectPublished(@Param("agentType") String agentType,
                                       @Param("limit") int limit);

    /**
     * 按关键词检索已发布经验。
     *
     * @param agentType 智能体类型
     * @param keyword   关键词
     * @param limit     最多返回条数
     * @return 匹配的经验，最新的在前
     */
    @Select("""
        SELECT id, agent_type, experience_text, source_task_id, status, effective_from,
               create_time, update_time
        FROM ai_agent_experience
        WHERE agent_type = #{agentType}
          AND status = 'PUBLISHED'
          AND experience_text LIKE CONCAT('%', #{keyword}, '%')
        ORDER BY id DESC
        LIMIT #{limit}
        """)
    @Options(timeout = 30)
    List<AiExperience> search(@Param("agentType") String agentType,
                              @Param("keyword") String keyword,
                              @Param("limit") int limit);
}
