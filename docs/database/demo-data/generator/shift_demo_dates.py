# -*- coding: utf-8 -*-
"""把演示数据 SQL 的日期和单号整体平移，默认平移到昨天。

只改日期文本和单号中的日期段，不改业务数量、金额和关联关系。
"""
from __future__ import annotations

import argparse
import re
from datetime import date, datetime, timedelta
from pathlib import Path

BASE_DIR = Path(__file__).resolve().parent
DEFAULT_INPUT = BASE_DIR / "out" / "demo-data-v2.sql"
DEFAULT_OUTPUT = BASE_DIR / "out" / "demo-data-v2-shifted.sql"

# 单号格式：前缀 + yyyyMMdd + 5 位序号，例如 PO202612030001。
BILL_NO_PATTERN = re.compile(r"\b(PO|SO|IB|OB|SL|PR|SR)(\d{8})(\d{5})\b")
# 所有 yyyy-MM-dd 日期，包括日期时间里的一段。
DATE_PATTERN = re.compile(r"\b(\d{4}-\d{2}-\d{2})\b")


def parse_args() -> argparse.Namespace:
    parser = argparse.ArgumentParser(description="平移演示数据 SQL 的日期和单号")
    parser.add_argument("--input", default=str(DEFAULT_INPUT), help="输入 SQL 文件")
    parser.add_argument("--output", default=str(DEFAULT_OUTPUT), help="输出 SQL 文件")
    parser.add_argument("--from", dest="from_date", help="当前数据截止日，格式 yyyy-MM-dd")
    parser.add_argument("--target", help="目标截止日，默认昨天，格式 yyyy-MM-dd")
    parser.add_argument("--days", type=int, help="偏移天数；与 --from/--target 二选一")
    return parser.parse_args()


def main() -> int:
    args = parse_args()
    source = Path(args.input)
    if not source.exists():
        raise SystemExit(f"输入文件不存在：{source}")

    text = source.read_text(encoding="utf-8")

    if args.days is not None and (args.from_date or args.target):
        raise SystemExit("--days 与 --from/--target 只能选一组")
    if args.days is not None:
        days = args.days
    else:
        if not args.from_date:
            raise SystemExit("需要 --from 指定当前数据截止日，或直接给 --days")
        from_date = datetime.strptime(args.from_date, "%Y-%m-%d").date()
        target = (datetime.strptime(args.target, "%Y-%m-%d").date()
                  if args.target else date.today() - timedelta(days=1))
        days = (target - from_date).days

    if days == 0:
        print("偏移天数为 0，无需平移")
        if Path(args.output) != source:
            Path(args.output).write_text(text, encoding="utf-8")
        return 0

    def shift_bill_no(match: re.Match[str]) -> str:
        prefix, ymd, seq = match.groups()
        shifted = (datetime.strptime(ymd, "%Y%m%d").date() + timedelta(days=days)).strftime("%Y%m%d")
        return prefix + shifted + seq

    def shift_date(match: re.Match[str]) -> str:
        value = datetime.strptime(match.group(1), "%Y-%m-%d").date()
        return (value + timedelta(days=days)).isoformat()

    # 先改单号里的日期，再改普通日期，两者格式不同，不会互相误伤。
    text = BILL_NO_PATTERN.sub(shift_bill_no, text)
    text = DATE_PATTERN.sub(shift_date, text)

    output = Path(args.output)
    output.write_text(text, encoding="utf-8")
    print(f"平移 {days} 天")
    print(f"已输出：{output}")
    return 0


if __name__ == "__main__":
    raise SystemExit(main())