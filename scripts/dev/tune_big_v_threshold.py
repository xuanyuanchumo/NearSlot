#!/usr/bin/env python3
# -*- coding: utf-8 -*-
"""大 V 阈值调优工具（BL-CONTENT-01）。

依据用户粉丝分布的分位数计算大 V 阈值建议值：
  - p90/p95/p99 分位（含零粉丝用户与不含零用户的两个口径）
  - 建议阈值 = P95（不含零）——即只有超过 95% 有粉丝用户的人才算大 V；
    若"有粉丝用户"不足 20 人则判定数据不足，输出 ERROR 并退出非零
    （backlog 验收：阈值必须由真实分布决定，拍脑袋即假调优）。

数据源：nearslot.user_social_stat.follower_count（冗余计数，ADR-028）。
连接参数复用 .env（MYSQL_HOST/PORT/USER/PASSWORD/DATABASE，缺省 dev 容器值）。

用法：python scripts/dev/tune_big_v_threshold.py [--apply]
  --apply  将建议阈值写回 nearslot.content.big-v-threshold（UPDATE application.yaml
  中 big-v-threshold 行）——默认只打印建议值（dry-run），由人确认后手动改。
"""
from __future__ import annotations

import argparse
import os
import sys
from pathlib import Path

HERE = Path(__file__).resolve().parent
REPO = HERE.parents[1]


def load_env() -> dict:
    env = {}
    env_file = REPO / ".env"
    if env_file.exists():
        for line in env_file.read_text(encoding="utf-8").splitlines():
            line = line.strip()
            if line and not line.startswith("#") and "=" in line:
                k, v = line.split("=", 1)
                env[k.strip()] = v.strip()
    return env


def main() -> int:
    ap = argparse.ArgumentParser(description="大 V 阈值分位数调优工具")
    ap.add_argument("--apply", action="store_true", help="把建议值写回 application.yaml")
    args = ap.parse_args()

    try:
        import pymysql  # type: ignore
    except ImportError:
        print("ERROR: 需要 pymysql（pip install pymysql）", file=sys.stderr)
        return 2

    env = load_env()
    conn = pymysql.connect(
        host=env.get("MYSQL_HOST", "localhost"),
        port=int(os.environ.get("MYSQL_PORT") or env.get("MYSQL_PORT", "3306")),
        user=env.get("MYSQL_USER", "nearslot"),
        password=env.get("MYSQL_PASSWORD", ""),
        database=env.get("MYSQL_DATABASE", "nearslot"),
        charset="utf8mb4",
    )
    try:
        with conn.cursor() as cur:
            cur.execute("SELECT follower_count FROM user_social_stat")
            counts = [row[0] for row in cur.fetchall()]
    finally:
        conn.close()

    nonzero = sorted(c for c in counts if c > 0)

    def pct(sorted_list, p):
        if not sorted_list:
            return 0
        idx = max(0, min(len(sorted_list) - 1, int(len(sorted_list) * p / 100)))
        return sorted_list[idx]

    print(f"总用户数（有 stat 行）: {len(counts)}")
    print(f"有粉丝用户数: {len(nonzero)}")
    print(f"最大粉丝数: {max(nonzero, default=0)}")
    if len(nonzero) >= 20:
        print(f"P50/P90/P95/P99（有粉丝口径）: "
              f"{pct(nonzero, 50)}/{pct(nonzero, 90)}/{pct(nonzero, 95)}/{pct(nonzero, 99)}")
        suggested = pct(nonzero, 95)
        print(f"建议大 V 阈值（P95，有粉丝口径）: {suggested}")
        if args.apply:
            yaml = REPO / "nearslot-app" / "src" / "main" / "resources" / "application.yaml"
            text = yaml.read_text(encoding="utf-8")
            old = "big-v-threshold: 1000"
            if old in text:
                yaml.write_text(text.replace(old, f"big-v-threshold: {suggested}"),
                                encoding="utf-8")
                print(f"已写回 application.yaml: big-v-threshold: {suggested}")
            else:
                print("WARN: 未找到 big-v-threshold: 1000 行，请手动更新", file=sys.stderr)
                return 1
        return 0
    print("ERROR: 有粉丝用户不足 20 人——真实分布数据不足，暂缓调优"
          "（backlog BL-CONTENT-01 验收条款：阈值必须由真实分布决定）", file=sys.stderr)
    return 1


if __name__ == "__main__":
    sys.exit(main())
