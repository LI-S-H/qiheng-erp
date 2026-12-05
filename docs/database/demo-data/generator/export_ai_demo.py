# -*- coding: utf-8 -*-
"""从开发库导出 AI 演示快照（会话、轨迹、数据集、结果、报告、经验、关系）。

只导出白名单内的表；不导出经验任务和系统异常。数据集与结果文件按
storage_file 引用复制，孤立文件不会进入快照。
"""
from __future__ import annotations

import argparse
import os
import re
import shutil
from datetime import date, datetime
from decimal import Decimal
from pathlib import Path

import pymysql

BASE_DIR = Path(__file__).resolve().parent
DEFAULT_OUTPUT = BASE_DIR.parent / "ai-demo"
DEFAULT_DATASETS = Path("erp-server/data/ai-datasets")
DEFAULT_RESULTS = Path("erp-server/data/ai-python-results")

# 导出顺序与说明；关系表由旧快照单独提取后追加。
TABLES = [
    ("ai_conversation", "会话", "id"),
    ("ai_message", "消息", "conversation_id, seq"),
    ("ai_agent_trace", "执行轨迹", "id"),
    ("ai_dataset", "数据集元信息", "created_at, dataset_id"),
    ("ai_analysis_result", "分析结果元信息", "created_at, result_id"),
    ("ai_report", "正式报告", "created_at, report_id"),
    ("ai_agent_experience", "经验", "id"),
    ("ai_agent_experience_summary", "经验目录摘要", "agent_type"),
]

RELATION_PATTERN = re.compile(
    r"INSERT INTO `ai_data_table_relation`.*?;\s*", re.S)
RELATION_DELETE = "DELETE FROM `ai_data_table_relation`;\n"


def parse_args() -> argparse.Namespace:
    parser = argparse.ArgumentParser(description="导出 AI 演示快照")
    parser.add_argument("--output", default=str(DEFAULT_OUTPUT), help="输出目录")
    parser.add_argument("--datasets", default=str(DEFAULT_DATASETS), help="数据集文件目录")
    parser.add_argument("--results", default=str(DEFAULT_RESULTS), help="分析结果文件目录")
    parser.add_argument("--relations-from", required=True,
                        help="包含 ai_data_table_relation INSERT 的旧快照 SQL")
    parser.add_argument("--clean-files", action="store_true",
                        help="导出前清空输出目录下的数据集和结果文件")
    parser.add_argument("--host", default=os.getenv("DEMO_DB_HOST", "127.0.0.1"))
    parser.add_argument("--port", type=int, default=int(os.getenv("DEMO_DB_PORT", "13307")))
    parser.add_argument("--user", default=os.getenv("DEMO_DB_USER", "root"))
    parser.add_argument("--password", default=os.getenv("DEMO_DB_PASSWORD", ""))
    parser.add_argument("--database", default=os.getenv("DEMO_DB_NAME", "erp"))
    return parser.parse_args()


def connect(args: argparse.Namespace) -> pymysql.connections.Connection:
    return pymysql.connect(host=args.host, port=args.port, user=args.user,
                           password=args.password, database=args.database,
                           charset="utf8mb4")


def columns_of(conn: pymysql.connections.Connection, table: str) -> list[str]:
    with conn.cursor() as cursor:
        cursor.execute(
            "SELECT column_name FROM information_schema.columns "
            "WHERE table_schema = DATABASE() AND table_name = %s "
            "ORDER BY ordinal_position", (table,))
        return [row[0] for row in cursor.fetchall()]


def sql_literal(value: object) -> str:
    if value is None:
        return "NULL"
    if isinstance(value, bool):
        return "1" if value else "0"
    if isinstance(value, (int, Decimal)):
        return str(value)
    if isinstance(value, float):
        return repr(value)
    if isinstance(value, datetime):
        return "'" + value.strftime("%Y-%m-%d %H:%M:%S.%f") + "'"
    if isinstance(value, date):
        return "'" + value.isoformat() + "'"
    if isinstance(value, (bytes, bytearray)):
        return "X'" + bytes(value).hex() + "'"
    text = str(value)
    text = (text.replace("\\", "\\\\").replace("'", "\\'")
            .replace("\0", "\\0").replace("\r", "\\r").replace("\n", "\\n"))
    return "'" + text + "'"


def fetch_rows(conn: pymysql.connections.Connection, table: str,
               order_by: str) -> tuple[list[str], list[tuple]]:
    columns = columns_of(conn, table)
    if not columns:
        raise SystemExit(f"表不存在：{table}")
    conditions = []
    if table == "ai_agent_experience":
        conditions.append("status = 'PUBLISHED'")
        if "deleted" in columns:
            # 兼容 040 迁移前的旧库；新结构没有该列。
            conditions.append("deleted = 0")
    where = " WHERE " + " AND ".join(conditions) if conditions else ""
    with conn.cursor() as cursor:
        cursor.execute(
            f"SELECT {', '.join(f'`{name}`' for name in columns)} "
            f"FROM `{table}`{where} ORDER BY {order_by}")
        return columns, list(cursor.fetchall())


def write_insert(lines: list[str], table: str, columns: list[str],
                 rows: list[tuple]) -> None:
    if not rows:
        return
    column_text = ", ".join(f"`{name}`" for name in columns)
    for offset in range(0, len(rows), 200):
        batch = rows[offset:offset + 200]
        values = ",\n".join(
            "(" + ", ".join(sql_literal(value) for value in row) + ")"
            for row in batch)
        lines.append(f"INSERT INTO `{table}` ({column_text}) VALUES\n{values};\n")


def extract_relations(path: Path) -> str:
    if not path.exists():
        raise SystemExit(f"关系来源文件不存在：{path}")
    match = RELATION_PATTERN.search(path.read_text(encoding="utf-8"))
    if not match:
        raise SystemExit(f"未找到关系数据：{path}")
    return match.group(0).strip().rstrip(";") + ";\n"


def copy_files(conn: pymysql.connections.Connection, datasets_dir: Path,
               results_dir: Path, output_dir: Path) -> tuple[int, int]:
    dataset_dir = output_dir / "files" / "datasets"
    result_dir = output_dir / "files" / "results"
    dataset_dir.mkdir(parents=True, exist_ok=True)
    result_dir.mkdir(parents=True, exist_ok=True)

    with conn.cursor() as cursor:
        cursor.execute("SELECT storage_file FROM ai_dataset ORDER BY dataset_id")
        dataset_files = [row[0] for row in cursor.fetchall()]
        cursor.execute("SELECT storage_file FROM ai_analysis_result ORDER BY result_id")
        result_files = [row[0] for row in cursor.fetchall()]

    copied_datasets = 0
    for name in dataset_files:
        source = datasets_dir / name
        if not source.is_file():
            raise SystemExit(f"数据集文件不存在：{source}")
        shutil.copy2(source, dataset_dir / Path(name).name)
        copied_datasets += 1

    copied_results = 0
    for relative in result_files:
        source = results_dir / relative
        if not source.is_file():
            raise SystemExit(f"分析结果文件不存在：{source}")
        target = result_dir / relative
        target.parent.mkdir(parents=True, exist_ok=True)
        shutil.copy2(source, target)
        copied_results += 1
    return copied_datasets, copied_results


def verify_files(conn: pymysql.connections.Connection, output_dir: Path) -> None:
    """核对数据集行数与结果文件大小，避免元数据和文件不一致。"""
    with conn.cursor() as cursor:
        cursor.execute("SELECT storage_file, row_count FROM ai_dataset ORDER BY dataset_id")
        datasets = cursor.fetchall()
        cursor.execute("SELECT storage_file, file_size FROM ai_analysis_result ORDER BY result_id")
        results = cursor.fetchall()

    for name, row_count in datasets:
        path = output_dir / "files" / "datasets" / Path(name).name
        actual = sum(1 for _ in path.open("r", encoding="utf-8"))
        if actual != row_count:
            raise SystemExit(f"数据集行数不一致：{name} 期望 {row_count} 实际 {actual}")
    for relative, file_size in results:
        path = output_dir / "files" / "results" / relative
        if path.stat().st_size != file_size:
            raise SystemExit(f"结果文件大小不一致：{relative} 期望 {file_size} 实际 {path.stat().st_size}")


def main() -> int:
    args = parse_args()
    output_dir = Path(args.output)
    output_dir.mkdir(parents=True, exist_ok=True)
    conn = connect(args)
    if args.clean_files:
        for name in ("files/datasets", "files/results"):
            target = output_dir / name
            if target.exists():
                shutil.rmtree(target)
    try:
        lines = [
            "-- AI 演示数据：会话、消息、轨迹、数据集、结果、报告、经验、业务图谱关系\n",
            "-- 由 export_ai_demo.py 从开发库导出；导入前请先完成 01/02/03 和业务数据。\n",
            "SET NAMES utf8mb4;\n",
            "SET FOREIGN_KEY_CHECKS=0;\n\n",
        ]
        counts = {}
        for table, label, order_by in TABLES:
            columns, rows = fetch_rows(conn, table, order_by)
            counts[table] = len(rows)
            lines.append(f"-- {label} {table}: {len(rows)} 行\n")
            write_insert(lines, table, columns, rows)
            lines.append("\n")

        relations = extract_relations(Path(args.relations_from))
        relation_count = len(re.findall(r"^\(", relations, re.M))
        counts["ai_data_table_relation"] = relation_count
        lines.append(f"-- 业务图谱关系 ai_data_table_relation: {relation_count} 行，可重复执行\n")
        lines.append(RELATION_DELETE)
        lines.append(relations)
        lines.append("\nSET FOREIGN_KEY_CHECKS=1;\n")

        sql_path = output_dir / "ai-demo-data.sql"
        sql_path.write_text("".join(lines), encoding="utf-8")

        copied_datasets, copied_results = copy_files(
            conn, Path(args.datasets), Path(args.results), output_dir)
        verify_files(conn, output_dir)
    finally:
        conn.close()

    print(f"SQL: {sql_path} ({sql_path.stat().st_size / 1048576:.2f} MB)")
    for table, count in counts.items():
        print(f"  {table}: {count}")
    print(f"files: datasets={copied_datasets} results={copied_results}")
    return 0


if __name__ == "__main__":
    raise SystemExit(main())