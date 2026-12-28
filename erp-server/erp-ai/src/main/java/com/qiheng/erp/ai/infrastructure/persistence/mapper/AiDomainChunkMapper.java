package com.qiheng.erp.ai.infrastructure.persistence.mapper;

import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import com.qiheng.erp.ai.infrastructure.persistence.entity.AiDomainChunk;
import org.apache.ibatis.annotations.Delete;
import org.apache.ibatis.annotations.Insert;
import org.apache.ibatis.annotations.Options;
import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.annotations.Select;
import org.apache.ibatis.annotations.Update;

import java.util.Collection;
import java.util.List;

/** 领域知识块数据访问，全部查询显式列出字段并支持按文档批量读取。 */
public interface AiDomainChunkMapper extends BaseMapper<AiDomainChunk> {

    String COLUMNS = "id, document_id, parent_id, title, section_path, content, content_hash, token_count, "
            + "searchable, sort_order, created_at, updated_at";

    @Select("SELECT " + COLUMNS + " FROM ai_domain_chunk WHERE document_id = #{documentId} "
            + "ORDER BY sort_order, id")
    List<AiDomainChunk> selectByDocumentId(@Param("documentId") long documentId);

    @Select("""
            <script>
            SELECT id, document_id, parent_id, title, section_path, content, content_hash, token_count,
                   searchable, sort_order, created_at, updated_at
            FROM ai_domain_chunk WHERE document_id IN
            <foreach collection="documentIds" item="documentId" open="(" separator="," close=")">#{documentId}</foreach>
            ORDER BY document_id, sort_order, id
            </script>
            """)
    List<AiDomainChunk> selectByDocumentIds(@Param("documentIds") Collection<Long> documentIds);

    @Select("""
            <script>
            SELECT c.id, c.document_id, c.parent_id, c.title, c.section_path, c.content, c.content_hash,
                   c.token_count, c.searchable, c.sort_order, c.created_at, c.updated_at
            FROM ai_domain_chunk c
            JOIN ai_domain_document d ON d.id = c.document_id
            WHERE c.id IN
            <foreach collection="ids" item="id" open="(" separator="," close=")">#{id}</foreach>
              AND d.status = 1 AND d.deleted = 0 AND d.sync_status = 'SUCCESS'
            ORDER BY c.id
            </script>
            """)
    List<AiDomainChunk> selectValidByIds(@Param("ids") Collection<Long> ids);

    @Select("""
            <script>
            SELECT c.id, c.document_id, c.parent_id, c.title, c.section_path, c.content, c.content_hash,
                   c.token_count, c.searchable, c.sort_order, c.created_at, c.updated_at
            FROM ai_domain_chunk c
            JOIN ai_domain_document d ON d.id = c.document_id
            WHERE c.id IN
            <foreach collection="ids" item="id" open="(" separator="," close=")">#{id}</foreach>
              AND c.searchable = 1 AND d.status = 1 AND d.deleted = 0 AND d.sync_status = 'SUCCESS'
            ORDER BY c.id
            </script>
            """)
    List<AiDomainChunk> selectValidSearchableByIds(@Param("ids") Collection<Long> ids);

    @Select("""
            <script>
            SELECT id, document_id, parent_id, title, section_path, content, content_hash, token_count,
                   searchable, sort_order, created_at, updated_at
            FROM ai_domain_chunk WHERE parent_id IN
            <foreach collection="parentIds" item="parentId" open="(" separator="," close=")">#{parentId}</foreach>
              AND searchable = 1
            ORDER BY parent_id, sort_order, id
            </script>
            """)
    List<AiDomainChunk> selectSearchableByParentIds(@Param("parentIds") Collection<Long> parentIds);

    @Insert("""
            INSERT INTO ai_domain_chunk
                (document_id, parent_id, title, section_path, content, content_hash, token_count, searchable, sort_order)
            VALUES (#{documentId}, #{parentId}, #{title}, #{sectionPath}, #{content}, #{contentHash},
                    #{tokenCount}, #{searchable}, #{sortOrder})
            """)
    @Options(useGeneratedKeys = true, keyProperty = "id", keyColumn = "id")
    int insertChunk(AiDomainChunk chunk);

    @Update("""
            UPDATE ai_domain_chunk
            SET parent_id = #{parentId}, title = #{title}, section_path = #{sectionPath},
                token_count = #{tokenCount}, sort_order = #{sortOrder}, updated_at = CURRENT_TIMESTAMP(3)
            WHERE id = #{id} AND document_id = #{documentId}
            """)
    int updateChunkMetadata(@Param("id") long id, @Param("documentId") long documentId,
                            @Param("parentId") Long parentId, @Param("title") String title,
                            @Param("sectionPath") String sectionPath, @Param("tokenCount") int tokenCount,
                            @Param("sortOrder") int sortOrder);

    @Delete("""
            <script>
            DELETE FROM ai_domain_chunk WHERE document_id = #{documentId} AND id IN
            <foreach collection="ids" item="id" open="(" separator="," close=")">#{id}</foreach>
            </script>
            """)
    int deleteByDocumentAndIds(@Param("documentId") long documentId, @Param("ids") Collection<Long> ids);

    @Delete("DELETE FROM ai_domain_chunk WHERE document_id = #{documentId}")
    int deleteByDocumentId(@Param("documentId") long documentId);
}
