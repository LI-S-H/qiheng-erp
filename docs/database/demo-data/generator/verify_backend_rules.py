# -*- coding: utf-8 -*-
"""按后端业务校验规则核对演示数据。

每条 SQL 的 errors 必须为 0，表示数据可以通过后端对应操作的前置校验。
规则来源：
- SalesOrderServiceImpl.submit / approve
- OutboundBillServiceImpl.confirm
- InboundBillServiceImpl.confirm
"""
import os

import pymysql

DB_HOST = os.environ.get("DEMO_DB_HOST", "127.0.0.1")
DB_PORT = int(os.environ.get("DEMO_DB_PORT", "3306"))
DB_USER = os.environ.get("DEMO_DB_USER", "root")
DB_PASSWORD = os.environ.get("DEMO_DB_PASSWORD", "")
DB_NAME = os.environ.get("DEMO_DB_NAME", "erp_demo")

CHECKS = [
    # 销售提交：SalesOrderServiceImpl.submit
    ("草稿销售单必须有正数量明细", """
        SELECT COUNT(*) FROM sales_order o
        WHERE o.status='DRAFT'
          AND NOT EXISTS (SELECT 1 FROM sales_order_item i
                          WHERE i.sales_order_id=o.id AND i.quantity>0)
    """),
    ("草稿销售单预计发货日期不早于今天", """
        SELECT COUNT(*) FROM sales_order
        WHERE status='DRAFT'
          AND (expected_delivery_date IS NULL OR expected_delivery_date < CURDATE())
    """),
    ("草稿销售单明细锁定数量必须为0", """
        SELECT COUNT(*) FROM sales_order o
        JOIN sales_order_item i ON i.sales_order_id=o.id
        WHERE o.status='DRAFT' AND i.locked_qty<>0
    """),
    ("草稿销售单产品必须在该仓有库存记录", """
        SELECT COUNT(*) FROM sales_order o
        JOIN sales_order_item i ON i.sales_order_id=o.id
        LEFT JOIN warehouse_stock w
               ON w.warehouse_id=o.warehouse_id AND w.product_id=i.product_id
        WHERE o.status='DRAFT' AND w.id IS NULL
    """),
    ("草稿销售单可用库存足够提交时锁定", """
        SELECT COUNT(*) FROM sales_order o
        JOIN sales_order_item i ON i.sales_order_id=o.id
        JOIN warehouse_stock w
             ON w.warehouse_id=o.warehouse_id AND w.product_id=i.product_id
        WHERE o.status='DRAFT' AND (w.stock_qty - w.locked_qty) < i.quantity
    """),
    # 销售审核：SalesOrderServiceImpl.approve
    ("待审核/已审核销售单锁定量等于销售数量", """
        SELECT COUNT(*) FROM sales_order o
        JOIN sales_order_item i ON i.sales_order_id=o.id
        WHERE o.status IN ('SUBMITTED','APPROVED') AND i.locked_qty<>i.quantity
    """),
    # 出库确认：OutboundBillServiceImpl.confirm
    ("待确认出库单库存量足够出库", """
        SELECT COUNT(*) FROM outbound_bill b
        JOIN outbound_bill_item i ON i.outbound_bill_id=b.id
        JOIN warehouse_stock w
             ON w.warehouse_id=b.warehouse_id AND w.product_id=i.product_id
        WHERE b.status='PENDING_CONFIRM' AND b.deleted=0
          AND w.stock_qty < i.pending_qty
    """),
    ("待确认出库单锁定量足够出库", """
        SELECT COUNT(*) FROM outbound_bill b
        JOIN outbound_bill_item i ON i.outbound_bill_id=b.id
        JOIN warehouse_stock w
             ON w.warehouse_id=b.warehouse_id AND w.product_id=i.product_id
        WHERE b.status='PENDING_CONFIRM' AND b.deleted=0
          AND w.locked_qty < i.pending_qty
    """),
    ("待确认出库单计划数量必须大于0", """
        SELECT COUNT(*) FROM outbound_bill_item i
        JOIN outbound_bill b ON b.id=i.outbound_bill_id
        WHERE b.status='PENDING_CONFIRM' AND b.deleted=0
          AND i.plan_qty<=0
    """),
    ("待确认出库单剩余出库数量必须大于0", """
        SELECT COUNT(*) FROM outbound_bill_item i
        JOIN outbound_bill b ON b.id=i.outbound_bill_id
        WHERE b.status='PENDING_CONFIRM' AND b.deleted=0
          AND i.pending_qty<=0
    """),
    # 入库确认：InboundBillServiceImpl.confirm
    ("待确认采购入库单价快照完整且一致", """
        SELECT COUNT(*) FROM inbound_bill b
        JOIN inbound_bill_item i ON i.inbound_bill_id=b.id
        JOIN purchase_order_item p ON p.id=i.source_item_id
        WHERE b.status='PENDING_CONFIRM' AND b.deleted=0
          AND b.inbound_type='PURCHASE_IN'
          AND (i.unit_price<=0 OR i.unit_price<>p.unit_price)
    """),
    ("入库明细合格与次品数量之和等于本次入库", """
        SELECT COUNT(*) FROM inbound_bill_item i
        JOIN inbound_bill b ON b.id=i.inbound_bill_id
        WHERE b.status='PENDING_CONFIRM' AND b.deleted=0
          AND i.qualified_qty+i.defective_qty<>i.current_qty
    """),
    ("待确认入库单计划数量必须大于0", """
        SELECT COUNT(*) FROM inbound_bill b
        JOIN inbound_bill_item i ON i.inbound_bill_id=b.id
        WHERE b.status='PENDING_CONFIRM' AND b.deleted=0
          AND i.plan_qty<=0
    """),
    ("待确认入库单剩余入库数量必须大于0", """
        SELECT COUNT(*) FROM inbound_bill b
        JOIN inbound_bill_item i ON i.inbound_bill_id=b.id
        WHERE b.status='PENDING_CONFIRM' AND b.deleted=0
          AND i.pending_qty<=0
    """),
    # 业务合理性：未完成单据不应长期挂账。
    ("草稿或待审核采购单预计到货日期不早于今天", """
        SELECT COUNT(*) FROM purchase_order
        WHERE deleted=0 AND status IN ('DRAFT','SUBMITTED')
          AND (expected_arrival_date IS NULL OR expected_arrival_date < CURDATE())
    """),
    ("未完成销售单不超过20天", """
        SELECT COUNT(*) FROM sales_order
        WHERE deleted=0 AND status IN ('DRAFT','SUBMITTED','APPROVED')
          AND create_time < DATE_SUB(CURDATE(), INTERVAL 20 DAY)
    """),
    ("未完成采购单不超过20天", """
        SELECT COUNT(*) FROM purchase_order
        WHERE deleted=0 AND status IN ('DRAFT','SUBMITTED')
          AND create_time < DATE_SUB(CURDATE(), INTERVAL 20 DAY)
    """),
    ("未完成退货单不超过20天", """
        SELECT COUNT(*) FROM return_order
        WHERE deleted=0 AND status IN ('DRAFT','SUBMITTED','APPROVED','PARTIAL_EXECUTED')
          AND create_time < DATE_SUB(CURDATE(), INTERVAL 20 DAY)
    """),
    # 主数据有效性：validateOrderBusiness / validateCustomerAndWarehouse
    ("销售单引用的客户和仓库必须启用", """
        SELECT COUNT(*) FROM sales_order o
        LEFT JOIN customer c ON c.id=o.customer_id
        LEFT JOIN warehouse w ON w.id=o.warehouse_id
        WHERE c.id IS NULL OR w.id IS NULL OR c.status<>1 OR w.status<>1
    """),
    ("销售明细引用的产品必须启用", """
        SELECT COUNT(*) FROM sales_order_item i
        LEFT JOIN product p ON p.id=i.product_id
        WHERE p.id IS NULL OR p.status<>1
    """),
    ("采购单引用的供应商和仓库必须启用", """
        SELECT COUNT(*) FROM purchase_order o
        LEFT JOIN supplier s ON s.id=o.supplier_id
        LEFT JOIN warehouse w ON w.id=o.warehouse_id
        WHERE s.id IS NULL OR w.id IS NULL OR s.status<>1 OR w.status<>1
    """),
    # 出库/入库明细与库存流水一一对应
    ("已确认出库明细必须生成库存流水", """
        SELECT COUNT(*) FROM outbound_bill b
        JOIN outbound_bill_item i ON i.outbound_bill_id=b.id
        LEFT JOIN stock_bill_item s ON s.id=i.stock_bill_item_id
        WHERE b.status='CONFIRMED' AND b.deleted=0
          AND (s.id IS NULL OR s.work_bill_item_id<>i.id OR s.change_qty<>-i.current_qty)
    """),
    ("已确认入库明细必须生成库存流水", """
        SELECT COUNT(*) FROM inbound_bill b
        JOIN inbound_bill_item i ON i.inbound_bill_id=b.id
        LEFT JOIN stock_bill_item s ON s.id=i.stock_bill_item_id
        WHERE b.status='CONFIRMED' AND b.deleted=0
          AND (s.id IS NULL OR s.work_bill_item_id<>i.id OR s.change_qty<>i.current_qty)
    """),
]


def main() -> int:
    conn = pymysql.connect(host=DB_HOST, port=DB_PORT, user=DB_USER,
                           password=DB_PASSWORD, database=DB_NAME,
                           charset="utf8mb4")
    cur = conn.cursor()
    # 业务日期口径固定为东八区，避免目标库时区不同导致 CURDATE() 偏移。
    cur.execute("SET time_zone='+08:00'")
    failed = 0
    for name, sql in CHECKS:
        cur.execute(sql)
        value = cur.fetchone()[0]
        status = "OK" if value == 0 else "FAIL"
        if value != 0:
            failed += 1
        print(f"{status:4} {name}: {value}")
    print(f"total={len(CHECKS)} failed={failed}")
    conn.close()
    return 0 if failed == 0 else 1


if __name__ == "__main__":
    raise SystemExit(main())