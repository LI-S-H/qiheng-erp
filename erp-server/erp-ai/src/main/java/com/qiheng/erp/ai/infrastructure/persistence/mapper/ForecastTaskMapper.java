package com.qiheng.erp.ai.infrastructure.persistence.mapper;

import java.time.LocalDateTime;
import java.util.List;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Insert;
import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.annotations.Select;
import org.apache.ibatis.annotations.Update;

/** 预测轮次与活动指纹的持久化，唯一活动键负责跨实例去重。 */
@Mapper
public interface ForecastTaskMapper {
    record TaskRow(String taskId, String fingerprint, String productId, String warehouseScope,
                   String warehouseId, String status, String resultJson, String message, LocalDateTime deadline) {}
    record BatchTaskRow(String taskId, String status, String resultJson, LocalDateTime completedAt) {}

    @Insert("""
            INSERT INTO demand_forecast_task(id, fingerprint, product_id, warehouse_scope, warehouse_id,
              method, forecast_periods, status, deadline)
            VALUES(#{taskId}, #{fingerprint}, #{productId}, #{scope}, #{warehouseId}, #{method}, #{periods}, 'PENDING',
              DATE_ADD(CURRENT_TIMESTAMP(3), INTERVAL #{deadlineSeconds} SECOND))
            """)
    int insert(@Param("taskId") String taskId, @Param("fingerprint") String fingerprint,
               @Param("productId") String productId, @Param("scope") String scope,
               @Param("warehouseId") String warehouseId, @Param("method") String method,
               @Param("periods") int periods, @Param("deadlineSeconds") long deadlineSeconds);

    @Select("SELECT id FROM demand_forecast_task WHERE fingerprint = #{fingerprint} AND is_active = 1")
    String findActive(@Param("fingerprint") String fingerprint);

    /** 冲突后使用当前读，避免可重复读事务持续看到旧快照。 */
    @Select("SELECT id FROM demand_forecast_task WHERE fingerprint = #{fingerprint} AND is_active = 1 FOR UPDATE")
    String findActiveCurrent(@Param("fingerprint") String fingerprint);

    @Select("""
            SELECT id AS taskId, fingerprint, product_id AS productId, warehouse_scope AS warehouseScope,
              warehouse_id AS warehouseId, status, result_json AS resultJson, NULL AS message, deadline
            FROM demand_forecast_task WHERE id = #{taskId}
            """)
    TaskRow find(@Param("taskId") String taskId);

    /** 批量查询本次请求关联的任务，避免逐项访问数据库。 */
    @Select("""
            <script>
            SELECT id AS taskId, status, result_json AS resultJson, completed_at AS completedAt
            FROM demand_forecast_task WHERE id IN
            <foreach collection="ids" item="id" open="(" separator="," close=")">#{id}</foreach>
            </script>
            """)
    List<BatchTaskRow> findMany(@Param("ids") List<String> ids);

    @Update("""
            <script>
            UPDATE demand_forecast_task SET status = 'TIMEOUT', completed_at = CURRENT_TIMESTAMP(3),
              result_json = JSON_OBJECT('error', JSON_OBJECT('code', 'TIMEOUT', 'message', '预测任务已超时'))
            WHERE deadline &lt;= CURRENT_TIMESTAMP(3) AND status IN ('PENDING', 'RUNNING') AND id IN
            <foreach collection="ids" item="id" open="(" separator="," close=")">#{id}</foreach>
            </script>
            """)
    int expireMany(@Param("ids") List<String> ids);

    @Select("""
            SELECT id AS taskId, fingerprint, product_id AS productId, warehouse_scope AS warehouseScope,
              warehouse_id AS warehouseId, status, result_json AS resultJson, NULL AS message, deadline
            FROM demand_forecast_task WHERE fingerprint = #{fingerprint} AND status = 'COMPLETED'
            ORDER BY completed_at DESC, id DESC LIMIT 1
            """)
    TaskRow latest(@Param("fingerprint") String fingerprint);

    @Update("UPDATE demand_forecast_task SET status = 'RUNNING', started_at = CURRENT_TIMESTAMP(3) WHERE id = #{taskId} AND status = 'PENDING' AND deadline > CURRENT_TIMESTAMP(3)")
    int start(@Param("taskId") String taskId);

    @Update("""
            UPDATE demand_forecast_task SET status = #{status}, result_json = #{result}, completed_at = CURRENT_TIMESTAMP(3)
            WHERE id = #{taskId} AND status IN ('PENDING', 'RUNNING') AND deadline > CURRENT_TIMESTAMP(3)
            """)
    int finish(@Param("taskId") String taskId, @Param("status") String status,
               @Param("result") String result);

    @Update("""
            UPDATE demand_forecast_task SET status = 'TIMEOUT', completed_at = CURRENT_TIMESTAMP(3),
              result_json = JSON_OBJECT('error', JSON_OBJECT('code', 'TIMEOUT', 'message', '预测任务已超时'))
            WHERE fingerprint = #{fingerprint} AND deadline <= CURRENT_TIMESTAMP(3)
              AND status IN ('PENDING', 'RUNNING')
            """)
    int expire(@Param("fingerprint") String fingerprint);

    @Update("""
            UPDATE demand_forecast_task SET status = 'TIMEOUT', completed_at = CURRENT_TIMESTAMP(3),
              result_json = JSON_OBJECT('error', JSON_OBJECT('code', 'TIMEOUT', 'message', '预测任务已超时'))
            WHERE id = #{taskId} AND deadline <= CURRENT_TIMESTAMP(3) AND status IN ('PENDING', 'RUNNING')
            """)
    int expireTask(@Param("taskId") String taskId);
}
