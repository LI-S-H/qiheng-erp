package com.qiheng.erp.ai.infrastructure.persistence.mapper;

import java.time.LocalDate;
import java.time.LocalDateTime;
import java.util.List;
import org.apache.ibatis.annotations.Options;
import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.annotations.Select;

/** 批量读取出库事实，为商品需求预测提供冻结历史。 */
public interface ForecastMapper {
    record ProductRow(Long id, String name, String unitName) {}
    record WarehouseRow(Long id, String name, Integer status) {}
    record HistoryRow(Long productId, Long warehouseId, LocalDate date, String unitName,
                      Integer quantityPrecision, Long quantity) {}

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

    /**
     * 只统计实际确认的销售出库；ALL 不纳入已删除仓库，包含启用与停用仓库。
     *
     * <p>按“商品 + 仓库范围 + 仓库”逐组查询：指定仓库使用精确组合，ALL 不限制仓库并在内存汇总。
     * 逐组查询可让每组使用自己的历史窗口；开发库 EXPLAIN ANALYZE 实测总耗时约为 OR 组合查询的 1/25，
     * 且不返回未请求的仓库组合，记录见 docs/testing/evidence/forecast-20261208/sql-benchmark.md。</p>
     */
    @Select("""
            <script>
            SELECT i.product_id AS productId, b.warehouse_id AS warehouseId, DATE(b.confirmed_at) AS date,
                   i.unit_name AS unitName, i.quantity_precision AS quantityPrecision, SUM(i.current_qty) AS quantity
            FROM outbound_bill b
            JOIN outbound_bill_item i ON i.outbound_bill_id = b.id
            JOIN warehouse w ON w.id = b.warehouse_id AND w.deleted = 0
            WHERE b.deleted = 0 AND b.status = 'CONFIRMED' AND b.outbound_type = 'SALES_OUT'
              AND b.confirmed_at &gt;= #{start} AND b.confirmed_at &lt; #{end}
              AND i.product_id = #{product}
            <if test="warehouse != null">
              AND b.warehouse_id = #{warehouse}
            </if>
            GROUP BY i.product_id, b.warehouse_id, DATE(b.confirmed_at), i.unit_name, i.quantity_precision
            ORDER BY i.product_id, b.warehouse_id, date
            </script>
            """)
    @Options(timeout = 30)
    List<HistoryRow> history(@Param("product") Long product, @Param("start") LocalDateTime start,
                             @Param("end") LocalDateTime end, @Param("warehouse") Long warehouse);

}
