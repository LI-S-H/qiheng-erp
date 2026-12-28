package com.qiheng.erp.ai.infrastructure.persistence.mapper;

import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import com.qiheng.erp.ai.infrastructure.persistence.entity.AiDomainDocument;
import org.apache.ibatis.annotations.Insert;
import org.apache.ibatis.annotations.Options;
import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.annotations.Select;
import org.apache.ibatis.annotations.Update;

import java.time.LocalDateTime;
import java.util.Collection;
import java.util.List;

/** 领域文档数据访问，所有语句显式列出字段，不依赖自动逻辑删除过滤。 */
public interface AiDomainDocumentMapper extends BaseMapper<AiDomainDocument> {

    String COLUMNS = "id, source_key, title, domain, content, content_hash, version, sync_status, sync_error, "
            + "embedding_model, chunk_policy, status, deleted, created_at, updated_at";

    @Select("SELECT " + COLUMNS + " FROM ai_domain_document WHERE source_key = #{sourceKey}")
    AiDomainDocument selectBySourceKey(@Param("sourceKey") String sourceKey);

    @Select("SELECT " + COLUMNS + " FROM ai_domain_document WHERE id = #{id}")
    AiDomainDocument selectAnyById(@Param("id") long id);

    @Select("""
            <script>
            SELECT id, source_key, title, domain, content, content_hash, version, sync_status, sync_error,
                   embedding_model, chunk_policy, status, deleted, created_at, updated_at
            FROM ai_domain_document WHERE id IN
            <foreach collection="ids" item="id" open="(" separator="," close=")">#{id}</foreach>
            ORDER BY id
            </script>
            """)
    List<AiDomainDocument> selectAnyByIds(@Param("ids") Collection<Long> ids);

    @Insert("""
            INSERT INTO ai_domain_document
                (source_key, title, domain, content, content_hash, version, sync_status, sync_error,
                 embedding_model, chunk_policy, status, deleted)
            VALUES (#{sourceKey}, #{title}, #{domain}, #{content}, #{contentHash}, 1, 'PENDING', NULL,
                    #{embeddingModel}, #{chunkPolicy}, #{status}, #{deleted})
            """)
    @Options(useGeneratedKeys = true, keyProperty = "id", keyColumn = "id")
    int insertDocument(AiDomainDocument document);

    /**
     * 版本条件更新文档正文与元数据并进入 PENDING；返回 0 表示版本被抢先更新。
     */
    @Update("""
            UPDATE ai_domain_document
            SET title = #{title}, domain = #{domain}, content = #{content}, content_hash = #{contentHash},
                embedding_model = #{embeddingModel}, chunk_policy = #{chunkPolicy}, status = #{status},
                deleted = #{deleted}, version = version + 1, sync_status = 'PENDING', sync_error = NULL,
                updated_at = CURRENT_TIMESTAMP(3)
            WHERE id = #{id} AND version = #{expectedVersion}
            """)
    int updateContentAndBumpVersion(@Param("id") long id, @Param("title") String title,
                                    @Param("domain") String domain, @Param("content") String content,
                                    @Param("contentHash") String contentHash,
                                    @Param("embeddingModel") String embeddingModel,
                                    @Param("chunkPolicy") String chunkPolicy, @Param("status") int status,
                                    @Param("deleted") int deleted,
                                    @Param("expectedVersion") int expectedVersion);

    /** 仅切换启用/停用/删除状态并提升版本，正文与正文 Hash 不变。 */
    @Update("""
            UPDATE ai_domain_document
            SET status = #{status}, deleted = #{deleted}, version = version + 1, sync_status = 'PENDING',
                sync_error = NULL, updated_at = CURRENT_TIMESTAMP(3)
            WHERE id = #{id} AND version = #{expectedVersion}
            """)
    int updateStatusAndBumpVersion(@Param("id") long id, @Param("status") int status,
                                   @Param("deleted") int deleted, @Param("expectedVersion") int expectedVersion);

    /** 只有当前版本任务能写回同步状态，防止旧任务覆盖新版本。 */
    @Update("""
            UPDATE ai_domain_document
            SET sync_status = #{syncStatus}, sync_error = #{syncError}, updated_at = CURRENT_TIMESTAMP(3)
            WHERE id = #{id} AND version = #{expectedVersion}
            """)
    int updateSyncStatus(@Param("id") long id, @Param("expectedVersion") int expectedVersion,
                         @Param("syncStatus") String syncStatus, @Param("syncError") String syncError);

    /** 扫描 FAILED、超时 PENDING，以及停用/删除后尚未清理同步状态的文档。 */
    @Select("""
            SELECT id, source_key, title, domain, content, content_hash, version, sync_status, sync_error,
                   embedding_model, chunk_policy, status, deleted, created_at, updated_at
            FROM ai_domain_document
            WHERE sync_status = 'FAILED'
               OR (sync_status = 'PENDING' AND updated_at < #{staleBefore})
               OR ((status = 0 OR deleted = 1) AND (sync_status <> 'SUCCESS' OR EXISTS (
                   SELECT 1 FROM ai_domain_chunk c WHERE c.document_id = ai_domain_document.id LIMIT 1)))
            ORDER BY updated_at, id
            LIMIT #{limit}
            """)
    List<AiDomainDocument> selectRetryCandidates(@Param("staleBefore") LocalDateTime staleBefore,
                                                 @Param("limit") int limit);

    @Select("""
            SELECT id, source_key, title, domain, content, content_hash, version, sync_status, sync_error,
                   embedding_model, chunk_policy, status, deleted, created_at, updated_at
            FROM ai_domain_document WHERE id > #{lastId} ORDER BY id LIMIT #{limit}
            """)
    List<AiDomainDocument> selectPageAfter(@Param("lastId") long lastId, @Param("limit") int limit);
}
