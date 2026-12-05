package com.qiheng.erp.ai.forecast;

import java.time.LocalDateTime;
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

    @Insert("""
            INSERT INTO demand_forecast_task(id, fingerprint, product_id, warehouse_scope, warehouse_id,
              method, forecast_periods, status, deadline)
            VALUES(#{taskId}, #{fingerprint}, #{productId}, #{scope}, #{warehouseId}, #{method}, #{periods}, 'PENDING', #{deadline})
            """)
    int insert(@Param("taskId") String taskId, @Param("fingerprint") String fingerprint,
               @Param("productId") String productId, @Param("scope") String scope,
               @Param("warehouseId") String warehouseId, @Param("method") String method,
               @Param("periods") int periods, @Param("deadline") LocalDateTime deadline);

    @Select("SELECT id FROM demand_forecast_task WHERE fingerprint = #{fingerprint} AND is_active = 1")
    String findActive(@Param("fingerprint") String fingerprint);

    @Select("""
            SELECT id AS taskId, fingerprint, product_id AS productId, warehouse_scope AS warehouseScope,
              warehouse_id AS warehouseId, status, result_json AS resultJson, NULL AS message, deadline
            FROM demand_forecast_task WHERE id = #{taskId}
            """)
    TaskRow find(@Param("taskId") String taskId);

    @Select("""
            SELECT id AS taskId, fingerprint, product_id AS productId, warehouse_scope AS warehouseScope,
              warehouse_id AS warehouseId, status, result_json AS resultJson, NULL AS message, deadline
            FROM demand_forecast_task WHERE fingerprint = #{fingerprint} AND status = 'COMPLETED'
            ORDER BY completed_at DESC, id DESC LIMIT 1
            """)
    TaskRow latest(@Param("fingerprint") String fingerprint);

    @Select("SELECT id FROM demand_forecast_task WHERE fingerprint = #{fingerprint} AND status = 'COMPLETED' ORDER BY completed_at DESC, id DESC LIMIT 1")
    String latestTask(@Param("fingerprint") String fingerprint);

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
