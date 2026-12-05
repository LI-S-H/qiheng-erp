# -*- coding: utf-8 -*-
"""演示数据统一检查入口。

依次执行三类检查，任一失败即返回非 0：
1. 业务规则 102 项（out/verify-data-v2.sql，逐条执行）；
2. 后端前置条件 23 项；
3. 业务合理性 42 项。
"""
from __future__ import annotations

import subprocess
import sys
from pathlib import Path

BASE_DIR = Path(__file__).resolve().parent
SCRIPTS = [
    ("业务规则", "verify_data_each.py"),
    ("后端前置条件", "verify_backend_rules.py"),
    ("业务合理性", "verify_business_rules.py"),
]


def main() -> int:
    failed: list[str] = []
    for label, script in SCRIPTS:
        print(f"== {label} ==")
        result = subprocess.run([sys.executable, str(BASE_DIR / script)], cwd=str(BASE_DIR))
        if result.returncode != 0:
            failed.append(label)
    if failed:
        print("检查未通过：" + "、".join(failed))
        return 1
    print("全部检查通过")
    return 0


if __name__ == "__main__":
    raise SystemExit(main())