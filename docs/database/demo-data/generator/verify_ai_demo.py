# -*- coding: utf-8 -*-
"""校验已导入的 AI 演示快照：数量、文件、业务引用和关系。

用法：先按 ai-demo/README 完成导入，再在仓库根目录执行：

    $env:DEMO_DB_PORT='13307'
    $env:DEMO_DB_NAME='erp_pkg_verify'
    python docs/database/demo-data/generator/verify_ai_demo.py

检查只读，失败时返回非 0。
"""
from __future__ import annotations

import argparse
import os
import pathlib
import re

import pymysql

BASE_DIR = pathlib.Path(__file__).resolve().parent
DEFAULT_AI_DIR = BASE_DIR.parent / "ai-demo"

EXPECTED = {
    "ai_conversation": 7,
    "ai_message": 139,
    "ai_agent_trace": 2201,
    "ai_dataset": 136,
    "ai_analysis_result": 160,
    "ai_report": 5,
    "ai_agent_experience": 95,
    "ai_agent_experience_summary": 2,
    "ai_data_table_relation": 29,
    "ai_agent_experience_task": 0,
}


def parse_args() -> argparse.Namespace:
    parser = argparse.ArgumentParser(description="校验 AI 演示快照")
    parser.add_argument("--ai-dir", default=str(DEFAULT_AI_DIR), help="ai-demo 目录")
    parser.add_argument("--host", default=os.getenv("DEMO_DB_HOST", "127.0.0.1"))
    parser.add_argument("--port", type=int, default=int(os.getenv("DEMO_DB_PORT", "3306")))
    parser.add_argument("--user", default=os.getenv("DEMO_DB_USER", "root"))
    parser.add_argument("--password", default=os.getenv("DEMO_DB_PASSWORD", ""))
    parser.add_argument("--database", default=os.getenv("DEMO_DB_NAME", "erp_demo"))
    return parser.parse_args()


def check_counts(cursor: pymysql.cursors.Cursor) -> list[str]:
    failures = []
    for table, expected in EXPECTED.items():
        cursor.execute(f"SELECT COUNT(*) FROM {table}")
        actual = cursor.fetchone()[0]
        if actual != expected:
            failures.append(f"{table} 期望 {expected} 实际 {actual}")
    return failures


def check_schema(cursor: pymysql.cursors.Cursor) -> list[str]:
    cursor.execute("SELECT column_name FROM information_schema.columns "
                   "WHERE table_schema = DATABASE() AND table_name = 'ai_agent_experience'")
    columns = {row[0] for row in cursor.fetchall()}
    if "deleted" in columns:
        return ["ai_agent_experience 仍存在 deleted 列"]
    return []


def check_files(cursor: pymysql.cursors.Cursor, ai_dir: pathlib.Path) -> list[str]:
    failures = []
    cursor.execute("SELECT storage_file, row_count FROM ai_dataset ORDER BY dataset_id")
    for name, row_count in cursor.fetchall():
        path = ai_dir / "files" / "datasets" / pathlib.Path(name).name
        if not path.is_file():
            failures.append(f"数据集文件缺失：{name}")
            continue
        actual = sum(1 for _ in path.open("r", encoding="utf-8"))
        if actual != row_count:
            failures.append(f"数据集行数不一致：{name} 期望 {row_count} 实际 {actual}")

    cursor.execute("SELECT storage_file, file_size FROM ai_analysis_result ORDER BY result_id")
    for relative, file_size in cursor.fetchall():
        path = ai_dir / "files" / "results" / relative
        if not path.is_file():
            failures.append(f"结果文件缺失：{relative}")
            continue
        if path.stat().st_size != file_size:
            failures.append(f"结果文件大小不一致：{relative} 期望 {file_size} 实际 {path.stat().st_size}")
    return failures


def check_citations(cursor: pymysql.cursors.Cursor) -> list[str]:
    texts = []
    for table in ("ai_message", "ai_agent_trace", "ai_report"):
        cursor.execute(f"SELECT content FROM {table}")
        texts.extend(row[0] or "" for row in cursor.fetchall())
    blob = "\n".join(texts)
    so = set(re.findall(r"SO\d{13}", blob))
    sr = set(re.findall(r"SR\d{13}", blob))
    po = set(re.findall(r"PO\d{13}", blob))
    products = set(re.findall(r"P\d{6}", blob))
    warehouses = set(re.findall(r"WH\d{6}", blob))

    failures = []
    for label, table, column, values in (
            ("销售单", "sales_order", "sales_no", so),
            ("退货单", "return_order", "return_no", sr),
            ("采购单", "purchase_order", "purchase_no", po),
            ("商品", "product", "product_code", products),
            ("仓库", "warehouse", "warehouse_code", warehouses)):
        if not values:
            continue
        marks = ",".join(["%s"] * len(values))
        cursor.execute(f"SELECT {column} FROM {table} WHERE {column} IN ({marks})", list(values))
        found = {row[0] for row in cursor.fetchall()}
        missing = sorted(set(values) - found)
        if missing:
            failures.append(f"{label}引用不存在：{missing[:5]}")
    return failures


def check_relations(cursor: pymysql.cursors.Cursor) -> list[str]:
    """同时校验物理列和 AI 元数据登记，避免关系指向模型不可见的列。"""
    cursor.execute("SELECT table_name, column_name FROM information_schema.columns "
                   "WHERE table_schema = DATABASE()")
    physical = {(row[0], row[1]) for row in cursor.fetchall()}
    cursor.execute("SELECT table_name FROM ai_data_table")
    registered_tables = {row[0] for row in cursor.fetchall()}
    cursor.execute("SELECT table_name, column_name FROM ai_data_table_column")
    registered_columns = {(row[0], row[1]) for row in cursor.fetchall()}
    cursor.execute("SELECT from_table, from_column, to_table, to_column "
                   "FROM ai_data_table_relation")
    failures = []
    for row in cursor.fetchall():
        if (row[0], row[1]) not in physical or (row[2], row[3]) not in physical:
            failures.append(f"关系引用物理列不存在：{row}")
        elif row[0] not in registered_tables or row[2] not in registered_tables:
            failures.append(f"关系引用的表未登记为 AI 可查询：{row}")
        elif (row[0], row[1]) not in registered_columns or (row[2], row[3]) not in registered_columns:
            failures.append(f"关系引用的列未登记为 AI 可查询：{row}")
    return failures


def main() -> int:
    args = parse_args()
    ai_dir = pathlib.Path(args.ai_dir)
    if not (ai_dir / "ai-demo-data.sql").is_file():
        raise SystemExit(f"未找到 AI 快照：{ai_dir}")
    conn = pymysql.connect(host=args.host, port=args.port, user=args.user,
                           password=args.password, database=args.database,
                           charset="utf8mb4")
    try:
        with conn.cursor() as cursor:
            failures = []
            failures += check_counts(cursor)
            failures += check_schema(cursor)
            failures += check_files(cursor, ai_dir)
            failures += check_citations(cursor)
            failures += check_relations(cursor)
    finally:
        conn.close()

    if failures:
        print("AI 快照校验未通过：")
        for item in failures:
            print("  -", item)
        return 1
    print("AI 快照校验通过：数量、文件、业务引用和关系均一致")
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
