#!/usr/bin/env python3
# -*- coding: utf-8 -*-
"""计算支付回调签名（BL-PAY-01）：E2E 脚本与网关共用同一 HMAC 协议。

用法：python scripts/dev/paysign.py <orderId> <payNo> [timestamp]
签名串 = orderId\npayNo\ntimestamp；密钥取 .env 的 NEARSLOT_PAY_SIGNING_KEY。
输出：X-Pay-Sign 的十六进制值；timestamp 缺省取当前 Unix 秒。
"""
import hashlib
import hmac
import io
import sys
import time
from pathlib import Path

REPO = Path(__file__).resolve().parents[2]  # scripts/dev/ -> NearSlot 仓库根


def signing_key() -> str:
    env = REPO / ".env"
    if env.exists():
        for line in io.open(env, encoding="utf-8"):
            if line.strip().startswith("NEARSLOT_PAY_SIGNING_KEY="):
                return line.split("=", 1)[1].strip()
    return ""


def main() -> int:
    if len(sys.argv) < 3:
        print("usage: paysign.py <orderId> <payNo> [timestamp]", file=sys.stderr)
        return 2
    order_id, pay_no = sys.argv[1], sys.argv[2]
    ts = sys.argv[3] if len(sys.argv) > 3 else str(int(time.time()))
    key = signing_key()
    if not key:
        print("NEARSLOT_PAY_SIGNING_KEY 未配置", file=sys.stderr)
        return 1
    payload = f"{order_id}\n{pay_no}\n{ts}".encode("utf-8")
    print(hmac.new(key.encode("utf-8"), payload, hashlib.sha256).hexdigest())
    return 0


if __name__ == "__main__":
    sys.exit(main())
