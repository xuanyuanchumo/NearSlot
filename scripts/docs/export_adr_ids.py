#!/usr/bin/env python3
# -*- coding: utf-8 -*-
"""导出 decisions.md 中已定义的 ADR 编号集合，供代码仓 CI 的 C7 门禁使用。

背景（BL-PROC-08.1）：docs/ 是独立私有仓库，代码仓 CI 拿不到 decisions.md 全文。
本脚本把「已定义 ADR 编号」镜像成一行一个的纯文本（scripts/docs/adr-ids.txt），
随代码仓入库；代码仓 CI 的 fake-gate-guard job 用它校验全仓 ADR 引用不超集。

维护义务：docs 仓 decisions.md 每次新增/补录 ADR 后，必须重跑：
    python scripts/docs/export_adr_ids.py
并连同生成的 adr-ids.txt 一起提交到代码仓（两侧同批提交，引用同一 backlog 编号）。
"""
from __future__ import annotations

import re
import sys
from pathlib import Path

HERE = Path(__file__).resolve().parent
OUT = HERE / "adr-ids.txt"


def main() -> int:
    decisions = HERE.parents[1] / "docs" / "architecture" / "decisions.md"
    if not decisions.exists():
        print(f"decisions.md 不存在：{decisions}", file=sys.stderr)
        return 1
    text = decisions.read_text(encoding="utf-8")
    ids = sorted(set(re.findall(r"^#{1,4}\s+ADR-(\d{3})\b", text, re.MULTILINE)))
    if not ids:
        print("decisions.md 中未发现任何 ADR 标题", file=sys.stderr)
        return 1
    OUT.write_text("\n".join(ids) + "\n", encoding="utf-8")
    print(f"已导出 {len(ids)} 个 ADR 编号 -> {OUT}")
    return 0


if __name__ == "__main__":
    sys.exit(main())
