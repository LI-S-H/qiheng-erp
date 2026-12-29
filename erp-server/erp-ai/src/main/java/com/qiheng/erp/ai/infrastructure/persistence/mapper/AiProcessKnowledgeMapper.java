package com.qiheng.erp.ai.infrastructure.persistence.mapper;

import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import com.qiheng.erp.ai.infrastructure.persistence.entity.AiProcessKnowledge;
import com.qiheng.erp.common.handler.JsonStringListTypeHandler;
import org.apache.ibatis.annotations.Insert;
import org.apache.ibatis.annotations.Options;
import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.annotations.Result;
import org.apache.ibatis.annotations.ResultMap;
import org.apache.ibatis.annotations.Results;
import org.apache.ibatis.annotations.Select;
import org.apache.ibatis.annotations.Update;

import java.time.LocalDateTime;
import java.util.Collection;
import java.util.List;

/** 操作流程知识文档数据访问；所有语句显式列出字段，不依赖自动逻辑删除过滤。 */
public interface AiProcessKnowledgeMapper extends BaseMapper<AiProcessKnowledge> {

    String COLUMNS = "id, knowledge_type, process_code, operation_code, name, aliases, description, content, "
            + "version, status, sync_status, sync_error, create_time, update_time";

    @Select("SELECT " + COLUMNS + " FROM ai_process_knowledge WHERE id = #{id}")
    @Results(id = "aiProcessKnowledgeResult", value = {
            @Result(column = "id", property = "id", id = true),
            @Result(column = "aliases", property = "aliases", typeHandler = JsonStringListTypeHandler.class)
    })
    AiProcessKnowledge selectAnyById(@Param("id") Long id);

    @Select("""
            <script>
            SELECT id, knowledge_type, process_code, operation_code, name, aliases, description, content,
                   version, status, sync_status, sync_error, create_time, update_time
            FROM ai_process_knowledge WHERE id IN
            <foreach collection="ids" item="id" open="(" separator="," close=")">#{id}</foreach>
            ORDER BY id
            </script>
            """)
    @ResultMap("aiProcessKnowledgeResult")
    List<AiProcessKnowledge> selectAnyByIds(@Param("ids") Collection<Long> ids);

    @Select("SELECT " + COLUMNS + " FROM ai_process_knowledge "
            + "WHERE knowledge_type = #{knowledgeType} AND process_code = #{processCode} "
            + "AND operation_code = #{operationCode}")
    @ResultMap("aiProcessKnowledgeResult")
    AiProcessKnowledge selectByBusinessKey(@Param("knowledgeType") String knowledgeType,
                                           @Param("processCode") String processCode,
                                           @Param("operationCode") String operationCode);

    /** 工具门禁精确读取某流程当前启用的流程公共规则与指定操作规则（MySQL 权威，不经过 ES）。 */
    @Select("""
            SELECT id, knowledge_type, process_code, operation_code, name, aliases, description, content,
                   version, status, sync_status, sync_error, create_time, update_time
            FROM ai_process_knowledge
            WHERE process_code = #{processCode} AND operation_code IN ('', #{operationCode}) AND status = 1
            ORDER BY CASE WHEN operation_code = '' THEN 0 ELSE 1 END
            """)
    @ResultMap("aiProcessKnowledgeResult")
    List<AiProcessKnowledge> selectEnabledRules(@Param("processCode") String processCode,
                                                @Param("operationCode") String operationCode);

    @Insert("""
            INSERT INTO ai_process_knowledge
                (knowledge_type, process_code, operation_code, name, aliases, description, content,
                 version, status, sync_status, sync_error)
            VALUES (#{knowledgeType}, #{processCode}, #{operationCode}, #{name},
                    #{aliases, typeHandler=com.qiheng.erp.common.handler.JsonStringListTypeHandler},
                    #{description}, #{content}, 1, #{status}, 'PENDING', NULL)
            """)
    @Options(useGeneratedKeys = true, keyProperty = "id", keyColumn = "id")
    int insertDocument(AiProcessKnowledge document);

    /** 版本条件更新内容与状态并递增版本；返回 0 表示旧版本任务被抢先更新。 */
    @Update("""
            UPDATE ai_process_knowledge
            SET name = #{name},
                aliases = #{aliases, typeHandler=com.qiheng.erp.common.handler.JsonStringListTypeHandler},
                description = #{description}, content = #{content}, status = #{status},
                version = version + 1, sync_status = 'PENDING', sync_error = NULL,
                update_time = CURRENT_TIMESTAMP(3)
            WHERE id = #{id} AND version = #{expectedVersion}
            """)
    int updateContentAndBumpVersion(@Param("id") long id, @Param("name") String name,
                                    @Param("aliases") List<String> aliases,
                                    @Param("description") String description, @Param("content") String content,
                                    @Param("status") int status, @Param("expectedVersion") int expectedVersion);

    /** 仅切换启用状态并提升版本，用于停用/逻辑删除后清理 ES。 */
    @Update("""
            UPDATE ai_process_knowledge
            SET status = #{status}, version = version + 1, sync_status = 'PENDING', sync_error = NULL,
                update_time = CURRENT_TIMESTAMP(3)
            WHERE id = #{id} AND version = #{expectedVersion}
            """)
    int updateStatusAndBumpVersion(@Param("id") long id, @Param("status") int status,
                                   @Param("expectedVersion") int expectedVersion);

    /** 只有当前版本任务能写回同步状态，防止旧任务覆盖新版本。 */
    @Update("""
            UPDATE ai_process_knowledge
            SET sync_status = #{syncStatus}, sync_error = #{syncError}, update_time = CURRENT_TIMESTAMP(3)
            WHERE id = #{id} AND version = #{expectedVersion}
            """)
    int updateSyncStatus(@Param("id") long id, @Param("expectedVersion") int expectedVersion,
                         @Param("syncStatus") String syncStatus, @Param("syncError") String syncError);

    @Select("""
            SELECT id, knowledge_type, process_code, operation_code, name, aliases, description, content,
                   version, status, sync_status, sync_error, create_time, update_time
            FROM ai_process_knowledge
            WHERE sync_status = 'FAILED'
               OR (sync_status = 'PENDING' AND update_time < #{staleBefore})
            ORDER BY update_time, id
            LIMIT #{limit}
            """)
    @ResultMap("aiProcessKnowledgeResult")
    List<AiProcessKnowledge> selectRetryCandidates(@Param("staleBefore") LocalDateTime staleBefore,
                                                   @Param("limit") int limit);

    @Select("SELECT " + COLUMNS + " FROM ai_process_knowledge WHERE id > #{lastId} ORDER BY id LIMIT #{limit}")
    @ResultMap("aiProcessKnowledgeResult")
    List<AiProcessKnowledge> selectPageAfter(@Param("lastId") long lastId, @Param("limit") int limit);

    @Select("SELECT " + COLUMNS + " FROM ai_process_knowledge ORDER BY id")
    @ResultMap("aiProcessKnowledgeResult")
    List<AiProcessKnowledge> selectAll();
}
