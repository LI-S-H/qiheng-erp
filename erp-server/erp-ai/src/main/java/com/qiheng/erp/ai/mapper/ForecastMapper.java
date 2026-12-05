package com.qiheng.erp.ai.mapper;

import java.time.LocalDate;
import java.time.LocalDateTime;
import java.util.List;
import org.apache.ibatis.annotations.Insert;
import org.apache.ibatis.annotations.Options;
import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.annotations.Select;

/** 批量读取出库事实和按用户隔离的预测计算缓存。 */
public interface ForecastMapper {
    record ProductRow(Long id, String name, String unitName) {}
    record WarehouseRow(Long id, String name, Integer status) {}
    record HistoryRow(Long productId, Long warehouseId, LocalDate date, String unitName,
                      Integer quantityPrecision, Long quantity) {}
    record CacheRow(String cacheKey, String resultJson) {}
    record CacheWrite(String cacheKey, String resultJson) {}

    @Select("""
            <script>
            SELECT id, product_name AS name, unit_name AS unitName FROM product WHERE deleted = 0 AND id IN
            <foreach collection="ids" item="id" open="(" separator="," close=")">#{id}</foreach>
            </script>
            """)
    List<ProductRow> products(@Param("ids") List<Long> ids);

    @Select("""
            <script>
            SELECT id, warehouse_name AS name, status FROM warehouse WHERE deleted = 0 AND id IN
            <foreach collection="ids" item="id" open="(" separator="," close=")">#{id}</foreach>
            </script>
            """)
    List<WarehouseRow> warehouses(@Param("ids") List<Long> ids);

    /** 只统计实际确认的销售出库；ALL 不纳入已删除仓库，包含启用与停用仓库。 */
    @Select("""
            <script>
            SELECT i.product_id AS productId, b.warehouse_id AS warehouseId, DATE(b.confirmed_at) AS date,
                   i.unit_name AS unitName, i.quantity_precision AS quantityPrecision, SUM(i.current_qty) AS quantity
            FROM outbound_bill b
            JOIN outbound_bill_item i ON i.outbound_bill_id = b.id
            JOIN warehouse w ON w.id = b.warehouse_id AND w.deleted = 0
            WHERE b.deleted = 0 AND b.status = 'CONFIRMED' AND b.outbound_type = 'SALES_OUT'
              AND b.confirmed_at &gt;= #{start} AND b.confirmed_at &lt; #{end}
              AND i.product_id IN
              <foreach collection="products" item="id" open="(" separator="," close=")">#{id}</foreach>
            <if test="warehouses != null and !warehouses.isEmpty()">
              AND b.warehouse_id IN
              <foreach collection="warehouses" item="id" open="(" separator="," close=")">#{id}</foreach>
            </if>
            GROUP BY i.product_id, b.warehouse_id, DATE(b.confirmed_at), i.unit_name, i.quantity_precision
            ORDER BY i.product_id, b.warehouse_id, date
            </script>
            """)
    @Options(timeout = 30)
    List<HistoryRow> history(@Param("products") List<Long> products, @Param("start") LocalDateTime start,
                             @Param("end") LocalDateTime end, @Param("warehouses") List<Long> warehouses);

    @Select("""
            <script>
            SELECT cache_key AS cacheKey, result_json AS resultJson FROM demand_forecast_result
            WHERE user_id = #{userId} AND cache_key IN
            <foreach collection="keys" item="key" open="(" separator="," close=")">#{key}</foreach>
            </script>
            """)
    List<CacheRow> cached(@Param("userId") long userId, @Param("keys") List<String> keys);

    @Insert("""
            <script>
            INSERT INTO demand_forecast_result (user_id, cache_key, result_json, created_at)
            VALUES
            <foreach collection="rows" item="row" separator=",">
              (#{userId}, #{row.cacheKey}, #{row.resultJson}, CURRENT_TIMESTAMP)
            </foreach>
            ON DUPLICATE KEY UPDATE result_json = VALUES(result_json), created_at = VALUES(created_at)
            </script>
            """)
    int save(@Param("userId") long userId, @Param("rows") List<CacheWrite> rows);
}
