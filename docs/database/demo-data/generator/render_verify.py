# -*- coding: utf-8 -*-
"""按新的数据截止日重新渲染 verify-data-v2.sql 的日期占位符。"""
from __future__ import annotations

import argparse
from datetime import date, timedelta
from pathlib import Path

BASE_DIR = Path(__file__).resolve().parent
TEMPLATE = BASE_DIR / "verify-data-v2.sql"
OUTPUT = BASE_DIR / "out" / "verify-data-v2.sql"


def parse_args() -> argparse.Namespace:
    parser = argparse.ArgumentParser(description="渲染业务规则检查脚本的日期")
    parser.add_argument("--cutoff", required=True, help="数据截止日，格式 yyyy-MM-dd；检查口径按截止日次日计算")
    return parser.parse_args()


def main() -> int:
    args = parse_args()
    cutoff = date.fromisoformat(args.cutoff)
    today = cutoff + timedelta(days=1)
    replacements = {
        "{{TODAY}}": today.isoformat(),
        "{{TODAY_MINUS_180}}": (today - timedelta(days=180)).isoformat(),
        "{{TODAY_MINUS_90}}": (today - timedelta(days=90)).isoformat(),
        "{{WINDOW_START}}": date(today.year - 1, today.month, 1).isoformat(),
        "{{CURRENT_MONTH_START}}": today.replace(day=1).isoformat(),
    }
    text = TEMPLATE.read_text(encoding="utf-8")
    for key, value in replacements.items():
        text = text.replace(key, value)
    OUTPUT.write_text(text, encoding="utf-8")
    print(f"检查口径：截止 {cutoff}，today={today}，已输出 {OUTPUT}")
    return 0


if __name__ == "__main__":
    raise SystemExit(main())