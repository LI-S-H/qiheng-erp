# -*- coding: utf-8 -*-
"""逐条执行 verify-data-v2.sql，输出失败项，失败时以非 0 退出。"""
from __future__ import annotations

import os
import re
import time
from pathlib import Path

import pymysql

DB_HOST = os.environ.get("DEMO_DB_HOST", "127.0.0.1")
DB_PORT = int(os.environ.get("DEMO_DB_PORT", "3306"))
DB_USER = os.environ.get("DEMO_DB_USER", "root")
DB_PASSWORD = os.environ.get("DEMO_DB_PASSWORD", "")
DB_NAME = os.environ.get("DEMO_DB_NAME", "erp_demo")

SQL_FILE = Path(__file__).resolve().parent / "out" / "verify-data-v2.sql"


def load_checks() -> list[tuple[str, str]]:
    text = SQL_FILE.read_text(encoding="utf-8")
    parts = re.split(r"(?=(?:UNION\s+ALL\s+)?SELECT\s+'[\u4e00-\u9fa5]+')", text)
    checks: list[tuple[str, str]] = []
    for part in parts:
        match = re.match(r"\s*(?:UNION\s+ALL\s+)?SELECT\s+'([\u4e00-\u9fa5]+)'", part, re.I)
        if not match:
            continue
        body = re.sub(r"^\s*UNION\s+ALL\s+", "", part, flags=re.I).strip().rstrip()
        if body.endswith(";"):
            body = body[:-1]
        body = "\n".join(line for line in body.splitlines()
                         if not line.strip().startswith("--")).strip()
        checks.append((match.group(1), body))
    return checks


def main() -> int:
    checks = load_checks()
    print(f"checks parsed: {len(checks)}")
    conn = pymysql.connect(host=DB_HOST, port=DB_PORT, user=DB_USER,
                           password=DB_PASSWORD, database=DB_NAME, charset="utf8mb4")
    cur = conn.cursor()
    cur.execute("SET time_zone='+08:00'")
    failed: list[tuple[str, object]] = []
    slow: list[tuple[str, float]] = []
    for name, sql in checks:
        begin = time.time()
        try:
            cur.execute(sql)
            row = cur.fetchone()
            value = row[1] if row and len(row) > 1 else row
        except Exception as exc:  # noqa: BLE001
            failed.append((name, f"ERROR: {exc}"))
            continue
        elapsed = time.time() - begin
        if elapsed > 2:
            slow.append((name, round(elapsed, 1)))
        if str(value) != "0":
            failed.append((name, value))
    conn.close()

    print(f"failed: {len(failed)}")
    for name, value in failed:
        print(f"FAIL {name} {value}")
    if slow:
        print("slow(>2s):", ", ".join(f"{name}={elapsed}s" for name, elapsed in slow))
    return 0 if not failed else 1


if __name__ == "__main__":
    raise SystemExit(main())