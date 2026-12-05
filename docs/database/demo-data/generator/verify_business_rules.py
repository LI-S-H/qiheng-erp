# -*- coding: utf-8 -*-
"""演示数据业务规则审计。

覆盖 102 项 SQL 检查、23 项后端前置条件之外的数据质量边界：
时间线、单号日期、数量金额、库存记录、状态时间字段和业务合理性。
每项结果应为 0；非 0 表示数据不符合系统规则或实际业务。
"""
from __future__ import annotations

import os

import pymysql

DB_HOST = os.environ.get("DEMO_DB_HOST", "127.0.0.1")
DB_PORT = int(os.environ.get("DEMO_DB_PORT", "3306"))
DB_USER = os.environ.get("DEMO_DB_USER", "root")
DB_PASSWORD = os.environ.get("DEMO_DB_PASSWORD", "")
DB_NAME = os.environ.get("DEMO_DB_NAME", "erp_demo")


def checks() -> list[tuple[str, str]]:
    """返回 (检查名, SQL)；SQL 结果应为 0。"""
    return [
        # 时间线：创建、提交、审核、确认必须单调。
        ("销售时间线倒挂", """
            SELECT COUNT(*) FROM sales_order WHERE deleted=0 AND (
              (submitted_at IS NOT NULL AND submitted_at<create_time)
              OR (approved_at IS NOT NULL AND approved_at<submitted_at)
              OR (locked_at IS NOT NULL AND locked_at<submitted_at))
        """),
        ("采购时间线倒挂", """
            SELECT COUNT(*) FROM purchase_order WHERE deleted=0 AND (
              (submitted_at IS NOT NULL AND submitted_at<create_time)
              OR (approved_at IS NOT NULL AND approved_at<submitted_at)
              OR (fully_received_at IS NOT NULL AND fully_received_at<approved_at))
        """),
        ("退货时间线倒挂", """
            SELECT COUNT(*) FROM return_order WHERE deleted=0 AND (
              (submitted_at IS NOT NULL AND submitted_at<create_time)
              OR (approved_at IS NOT NULL AND approved_at<submitted_at))
        """),
        ("出库确认早于创建", "SELECT COUNT(*) FROM outbound_bill WHERE deleted=0 AND confirmed_at IS NOT NULL AND confirmed_at<create_time"),
        ("入库确认早于创建", "SELECT COUNT(*) FROM inbound_bill WHERE deleted=0 AND confirmed_at IS NOT NULL AND confirmed_at<create_time"),

        # 单号日期必须与创建日期一致。
        ("销售单号日期不匹配", "SELECT COUNT(*) FROM sales_order WHERE deleted=0 AND SUBSTRING(sales_no,3,8)<>DATE_FORMAT(create_time,'%Y%m%d')"),
        ("采购单号日期不匹配", "SELECT COUNT(*) FROM purchase_order WHERE deleted=0 AND SUBSTRING(purchase_no,3,8)<>DATE_FORMAT(create_time,'%Y%m%d')"),
        ("入库单号日期不匹配", "SELECT COUNT(*) FROM inbound_bill WHERE deleted=0 AND SUBSTRING(inbound_no,3,8)<>DATE_FORMAT(create_time,'%Y%m%d')"),
        ("出库单号日期不匹配", "SELECT COUNT(*) FROM outbound_bill WHERE deleted=0 AND SUBSTRING(outbound_no,3,8)<>DATE_FORMAT(create_time,'%Y%m%d')"),
        ("流水单号日期不匹配", "SELECT COUNT(*) FROM stock_bill WHERE SUBSTRING(bill_no,3,8)<>DATE_FORMAT(confirmed_at,'%Y%m%d')"),

        # 数量、单价、金额。
        ("销售明细数量非正", "SELECT COUNT(*) FROM sales_order_item WHERE quantity<=0"),
        ("销售明细单价非正", "SELECT COUNT(*) FROM sales_order_item WHERE unit_price<=0"),
        ("销售明细金额不匹配", "SELECT COUNT(*) FROM sales_order_item WHERE total_amount<>quantity*unit_price/100"),
        ("采购明细数量非正", "SELECT COUNT(*) FROM purchase_order_item WHERE quantity<=0"),
        ("采购明细单价非正", "SELECT COUNT(*) FROM purchase_order_item WHERE unit_price<=0"),
        ("退货数量非正", "SELECT COUNT(*) FROM return_order_item WHERE requested_qty<=0 OR approved_qty<0 OR processed_qty<0"),
        ("退货已执行超批准", "SELECT COUNT(*) FROM return_order_item WHERE processed_qty>approved_qty"),
        ("退货批准超申请", "SELECT COUNT(*) FROM return_order_item WHERE approved_qty>requested_qty"),

        # 状态与时间字段。
        ("已审核销售缺审核时间", "SELECT COUNT(*) FROM sales_order WHERE deleted=0 AND status IN ('APPROVED','PARTIAL_OUTBOUND','OUTBOUND_DONE') AND approved_at IS NULL"),
        ("已审核采购缺审核时间", "SELECT COUNT(*) FROM purchase_order WHERE deleted=0 AND status IN ('APPROVED','PARTIAL_INBOUND','INBOUND_DONE') AND approved_at IS NULL"),
        ("已确认入库缺确认时间", "SELECT COUNT(*) FROM inbound_bill WHERE deleted=0 AND status='CONFIRMED' AND confirmed_at IS NULL"),
        ("已确认出库缺确认时间", "SELECT COUNT(*) FROM outbound_bill WHERE deleted=0 AND status='CONFIRMED' AND confirmed_at IS NULL"),
        ("已完成退货无执行数量", "SELECT COUNT(*) FROM return_order r WHERE r.deleted=0 AND r.status='COMPLETED' AND NOT EXISTS (SELECT 1 FROM return_order_item i WHERE i.return_order_id=r.id AND i.processed_qty>0)"),

        # 库存与流水。
        ("负库存或锁定超库存", "SELECT COUNT(*) FROM warehouse_stock WHERE stock_qty<0 OR locked_qty<0 OR locked_qty>stock_qty"),
        ("库存流水算术断链", "SELECT COUNT(*) FROM stock_bill_item WHERE before_qty+change_qty<>after_qty"),
        ("库存余额无对应流水", "SELECT COUNT(*) FROM warehouse_stock w WHERE NOT EXISTS (SELECT 1 FROM stock_bill_item i JOIN stock_bill b ON b.id=i.bill_id WHERE i.product_id=w.product_id AND b.warehouse_id=w.warehouse_id)"),
        ("流水商品缺库存记录", "SELECT COUNT(*) FROM (SELECT b.warehouse_id,i.product_id FROM stock_bill b JOIN stock_bill_item i ON i.bill_id=b.id GROUP BY b.warehouse_id,i.product_id) x WHERE NOT EXISTS (SELECT 1 FROM warehouse_stock w WHERE w.warehouse_id=x.warehouse_id AND w.product_id=x.product_id)"),
        ("重复库存记录", "SELECT COUNT(*) FROM (SELECT warehouse_id,product_id FROM warehouse_stock GROUP BY warehouse_id,product_id HAVING COUNT(*)>1) t"),

        # 未来时间：数据不应超过运行日。
        ("未来创建时间-销售", "SELECT COUNT(*) FROM sales_order WHERE deleted=0 AND create_time > CONCAT(CURDATE(),' 23:59:59')"),
        ("未来创建时间-采购", "SELECT COUNT(*) FROM purchase_order WHERE deleted=0 AND create_time > CONCAT(CURDATE(),' 23:59:59')"),
        ("未来创建时间-入库", "SELECT COUNT(*) FROM inbound_bill WHERE deleted=0 AND create_time > CONCAT(CURDATE(),' 23:59:59')"),
        ("未来创建时间-出库", "SELECT COUNT(*) FROM outbound_bill WHERE deleted=0 AND create_time > CONCAT(CURDATE(),' 23:59:59')"),
        ("未来创建时间-退货", "SELECT COUNT(*) FROM return_order WHERE deleted=0 AND create_time > CONCAT(CURDATE(),' 23:59:59')"),

        # 业务合理性。
        ("供应商评分越界", "SELECT COUNT(*) FROM supplier WHERE deleted=0 AND (overall_score NOT BETWEEN 0 AND 10000 OR delivery_score NOT BETWEEN 0 AND 10000 OR quality_score NOT BETWEEN 0 AND 10000 OR price_score NOT BETWEEN 0 AND 10000 OR service_score NOT BETWEEN 0 AND 10000)"),
        ("商品售价低于采购价", "SELECT COUNT(*) FROM product WHERE deleted=0 AND reference_sale_price<=reference_purchase_price"),
        ("客户信用额度非正", "SELECT COUNT(*) FROM customer WHERE deleted=0 AND credit_limit<=0"),
        ("销售明细产品不在订单仓库", "SELECT COUNT(*) FROM sales_order o JOIN sales_order_item i ON i.sales_order_id=o.id WHERE NOT EXISTS (SELECT 1 FROM warehouse_stock w WHERE w.warehouse_id=o.warehouse_id AND w.product_id=i.product_id)"),
        ("单商品单日出库异常", """
            SELECT COUNT(*) FROM (
                SELECT i.product_id, DATE(b.confirmed_at) d, SUM(i.change_qty) qty
                FROM stock_bill b JOIN stock_bill_item i ON i.bill_id=b.id
                WHERE b.bill_type='SALES_OUT'
                GROUP BY i.product_id, DATE(b.confirmed_at)
                HAVING qty > (SELECT p.safety_stock_qty * 6 FROM product p WHERE p.id=i.product_id)
            ) t
        """),

        # 长期未处理：未完成单据不应超过 20 天。
        ("未完成销售单超过20天", "SELECT COUNT(*) FROM sales_order WHERE deleted=0 AND status IN ('DRAFT','SUBMITTED','APPROVED') AND create_time < DATE_SUB(CURDATE(), INTERVAL 20 DAY)"),
        ("未完成采购单超过20天", "SELECT COUNT(*) FROM purchase_order WHERE deleted=0 AND status IN ('DRAFT','SUBMITTED') AND create_time < DATE_SUB(CURDATE(), INTERVAL 20 DAY)"),
        ("未完成退货单超过20天", "SELECT COUNT(*) FROM return_order WHERE deleted=0 AND status IN ('DRAFT','SUBMITTED','APPROVED','PARTIAL_EXECUTED') AND create_time < DATE_SUB(CURDATE(), INTERVAL 20 DAY)"),
        ("待确认出库超过20天", "SELECT COUNT(*) FROM outbound_bill WHERE deleted=0 AND status='PENDING_CONFIRM' AND create_time < DATE_SUB(CURDATE(), INTERVAL 20 DAY)"),
        ("待确认入库超过20天", "SELECT COUNT(*) FROM inbound_bill WHERE deleted=0 AND status='PENDING_CONFIRM' AND create_time < DATE_SUB(CURDATE(), INTERVAL 20 DAY)"),
    ]


def main() -> int:
    conn = pymysql.connect(host=DB_HOST, port=DB_PORT, user=DB_USER,
                           password=DB_PASSWORD, database=DB_NAME, charset="utf8mb4")
    cur = conn.cursor()
    cur.execute("SET time_zone='+08:00'")
    failed: list[tuple[str, object]] = []
    for name, sql in checks():
        cur.execute(sql)
        value = cur.fetchone()[0]
        if str(value) != "0":
            failed.append((name, value))
    conn.close()
    print(f"business checks: {len(checks())}, failed: {len(failed)}")
    for name, value in failed:
        print(f"FAIL {name} {value}")
    return 0 if not failed else 1


if __name__ == "__main__":
    raise SystemExit(main())