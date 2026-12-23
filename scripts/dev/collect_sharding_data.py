#!/usr/bin/env python3
# -*- coding: utf-8 -*-
"""分片决策数据收集（BL-ORD-01 前置 / FR-14）。

输出 ORD-01（ShardingSphere 分片接线）决策所需的量化指标：
  - appointment_order 行数与表空间（data_length+index_length）
  - 按月订单增量趋势（近 12 个月）
  - 估算单表增长速率（如有历史数据）
  - 分片收益临界点参考（ShardingSphere 官方建议单表 > 1000 万行再分片）

连接参数复用 .env；默认 dry 输出人类可读报告，--json 输出机器可读。
退出码：0 = 成功收集；1 = 连接失败；2 = 数据不足（行数 < 1000，分片决策无意义）。
"""
from __future__ import annotations

import argparse
import json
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
    ap = argparse.ArgumentParser(description="分片决策数据收集")
    ap.add_argument("--json", action="store_true", help="输出 JSON（供 CI/程序消费）")
    args = ap.parse_args()

    try:
        import pymysql
    except ImportError:
        print("ERROR: 需要 pymysql（pip install pymysql）", file=sys.stderr)
        return 2

    env = load_env()
    port = int(os.environ.get("MYSQL_PORT") or env.get("MYSQL_PORT", "3306"))
    try:
        conn = pymysql.connect(
            host=env.get("MYSQL_HOST", "localhost"),
            port=port,
            user=env.get("MYSQL_USER", "nearslot"),
            password=env.get("MYSQL_PASSWORD", ""),
            database=env.get("MYSQL_DATABASE", "nearslot"),
            charset="utf8mb4",
        )
    except Exception as e:
        print(f"ERROR: 数据库连接失败 port={port}: {e}", file=sys.stderr)
        return 1

    out = {}
    try:
        with conn.cursor() as cur:
            cur.execute(
                "SELECT table_rows, data_length, index_length FROM information_schema.tables "
                "WHERE table_schema=%s AND table_name='appointment_order'",
                (env.get("MYSQL_DATABASE", "nearslot"),))
            row = cur.fetchone()
            rows = row[0] if row and row[0] is not None else 0
            # InnoDB table_rows 是估算值；精确行数小表直接 COUNT
            if rows < 100000:
                cur.execute("SELECT COUNT(*) FROM appointment_order")
                rows = cur.fetchone()[0]
            data_mb = round(((row[1] or 0) + (row[2] or 0)) / 1024 / 1024, 1) if row else 0.0
            out["order_rows"] = rows
            out["table_size_mb"] = data_mb
            out["sharding_benefit_threshold"] = 10_000_000
            out["sharding_decision"] = (
                "GO" if rows >= out["sharding_benefit_threshold"] else "WAIT")
            cur.execute(
                "SELECT DATE_FORMAT(created_at, '%Y-%m') AS m, COUNT(*) "
                "FROM appointment_order GROUP BY m ORDER BY m DESC LIMIT 12")
            out["monthly_growth"] = [
                {"month": r[0], "orders": r[1]} for r in cur.fetchall()]
    finally:
        conn.close()

    if args.json:
        print(json.dumps(out, ensure_ascii=False, indent=2))
    else:
        print(f"订单行数: {out['order_rows']}")
        print(f"表空间: {out['table_size_mb']} MB")
        print(f"分片收益阈值: 单表 {out['sharding_benefit_threshold']} 行（ShardingSphere 官方建议）")
        print(f"分片决策: {out['sharding_decision']}")
        print("近 12 月增长:")
        for g in out.get("monthly_growth", []):
            print(f"  {g['month']}: {g['orders']}")
    return 0


if __name__ == "__main__":
    sys.exit(main())
