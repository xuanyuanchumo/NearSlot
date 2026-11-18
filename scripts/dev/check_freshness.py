#!/usr/bin/env python3
# -*- coding: utf-8 -*-
"""构建产物新鲜度校验（BL-BUILD-01）。

背景：本项目多次踩到"改了代码、跑了构建、行为没变"。两种形态：
  A. 改完源码后**没有重新构建**就使用旧产物 —— 源码 mtime > 对应 class mtime。
     本脚本按「每个 .java 对应的 .class 必须存在且 mtime >= 源码 mtime」逐文件比对，
     该形态**必然被拦下**。
  B. 编辑工具改写源码但 mtime 未前进，Maven 误判 class 新鲜而跳过编译。
     纯时间戳无法感知内容变化，本脚本**不能**检测该形态；防线是
     scripts/dev/build.sh 与 CI build job 一律 clean（CI 全新 checkout 本就无陈旧产物）。

规则（逐文件）：
  src/main/java/.../Foo.java  ->  target/classes/.../Foo.class 必须存在，
  且 class mtime >= java mtime（允许 1e-6 容差）。src/test 不在产物范围。

用法：
  python scripts/dev/check_freshness.py            # 全量，输出每模块结果
  python scripts/dev/check_freshness.py --quiet    # 只输出失败项
退出码：0 = 新鲜；1 = 存在陈旧/缺失产物。
"""
from __future__ import annotations

import argparse
import sys
from pathlib import Path

HERE = Path(__file__).resolve().parent
REPO = HERE.parents[1]
MODULES = [
    "nearslot-app", "nearslot-common", "nearslot-framework",
    "nearslot-module-agent", "nearslot-module-appointment",
    "nearslot-module-auth", "nearslot-module-content",
    "nearslot-module-order", "nearslot-module-shop",
]
EPS = 1e-6


def class_path_for(base: Path, java: Path) -> Path:
    rel = java.relative_to(base / "src" / "main" / "java")
    return base / "target" / "classes" / rel.with_suffix(".class")


def check_module(base: Path) -> list:
    """返回失败原因列表（空 = 新鲜）。"""
    failures: list = []
    src = base / "src" / "main" / "java"
    classes_dir = base / "target" / "classes"
    java_files = list(src.rglob("*.java")) if src.exists() else []
    class_files = list(classes_dir.rglob("*.class")) if classes_dir.exists() else []
    if not java_files and not class_files:
        return []  # 空模块：交给编译器/覆盖率门禁判定
    if not class_files:
        return [f"{base.name}: 有 {len(java_files)} 个源码但无编译产物（构建未执行）"]
    for java in java_files:
        cls = class_path_for(base, java)
        if not cls.exists():
            failures.append(f"{base.name}: {java.relative_to(base)} 无对应 class（构建跳过）")
            continue
        src_mtime = java.stat().st_mtime
        cls_mtime = cls.stat().st_mtime
        if src_mtime > cls_mtime + EPS:
            failures.append(
                f"{base.name}: {java.relative_to(base)} 比产物新 "
                f"({src_mtime:.0f} > {cls_mtime:.0f}) —— 改码后未重新构建")
    return failures


def main() -> int:
    ap = argparse.ArgumentParser(description="构建产物新鲜度校验（BL-BUILD-01）")
    ap.add_argument("--quiet", action="store_true", help="只输出失败项")
    args = ap.parse_args()

    failures: list = []
    checked = 0
    for mod in MODULES:
        base = REPO / mod
        if not base.exists():
            continue
        checked += 1
        failures.extend(check_module(base))

    if not args.quiet:
        print(f"新鲜度校验：{checked} 模块，失败 {len(failures)}")
    for f in failures[:50]:
        print("  - " + f)
    if failures:
        print("FRESHNESS_FAIL")
        return 1
    if not args.quiet:
        print("FRESHNESS_OK")
    return 0


if __name__ == "__main__":
    sys.exit(main())
