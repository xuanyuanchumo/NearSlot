#!/usr/bin/env bash
# BL-FE-05 / BL-WAIT-01 / BL-MQ-01 / 资金闭环 / BL-OPS-03 迭代真实中间件验证
#
# 覆盖（真实 MySQL + Redis + 运行中的 verify 应用）：
#   A. 访问令牌过期 → 401 + X-Auth-Reason: token-expired；无令牌/非法令牌 → no-session
#   B. 旧 RT 换新 AT 后可访问私有接口
#   C. 延迟队列跨实例重试计数落 Redis（RMapCache 键存在且带 TTL）
#   D. 已支付订单取消 → 状态 REFUNDED + 退款对账日志 + 核销码作废
#   E. 经营报表 summary 接口 smoke（口径窗口由单测锁定）
#
# 用法：bash scripts/dev/e2e-iteration-closure.sh [base_url]
set -uo pipefail
cd "$(dirname "$0")/../.." || exit 1
B="${1:-http://localhost:48081}"
fail=0
ok() { echo "  [PASS] $1"; }
bad() { echo "  [FAIL] $1" >&2; fail=1; }

MYSQL() {
  docker exec nearslot-mysql sh -c \
    'mysql --default-character-set=utf8mb4 -uroot -p"$MYSQL_ROOT_PASSWORD" nearslot -N -B -e "$1"' _ "$1" 2>/dev/null
}
# Redis 密码由宿主 .env 注入（容器内 redis:7-alpine 无该环境变量，不能用 $REDIS_PASSWORD）
RP=$(grep -E '^REDIS_PASSWORD=' .env | head -1 | cut -d= -f2- | tr -d '\r"'"'"'')
RCLI() { docker exec nearslot-redis redis-cli -a "$RP" --no-auth-warning "$@" 2>/dev/null; }
PY() { python -c "$1"; }

echo "=== A) 鉴权原因边界 ==="
JWT_SECRET=$(grep -E '^JWT_SECRET=' .env | head -1 | cut -d= -f2- | tr -d '\r"'"'"'')
EXPIRED_AT=$(JWT_SECRET="$JWT_SECRET" python - <<'PY'
import base64, hashlib, hmac, json, os, time
def b64(b): return base64.urlsafe_b64encode(b).rstrip(b"=").decode()
now = int(time.time())
h = {"alg": "HS256"}
p = {"sub": "1001", "version": 1, "role": "CONSUMER", "iat": now - 120, "exp": now - 60}
s = b64(json.dumps(h, separators=(",", ":")).encode()) + "." + b64(json.dumps(p, separators=(",", ":")).encode())
sig = b64(hmac.new(os.environ["JWT_SECRET"].encode(), s.encode(), hashlib.sha256).digest())
print(s + "." + sig)
PY
)
HDR=$(mktemp)
HTTP=$(curl -s -D "$HDR" -o /dev/null -X GET "$B/api/v1/appointments" -H "authorization: Bearer $EXPIRED_AT" -w '%{http_code}')
REASON=$(grep -i '^x-auth-reason:' "$HDR" | head -1 | awk '{print $2}' | tr -d '\r')
rm -f "$HDR"
[ "$HTTP" = "401" ] && ok "过期 AT → HTTP 401" || bad "过期 AT HTTP=$HTTP"
[ "$REASON" = "token-expired" ] && ok "X-Auth-Reason=token-expired（前端据此静默刷新）" || bad "reason=$REASON"
for spec in "no-token:" "bad-token:authorization: Bearer not.a.valid.token"; do
  name="${spec%%:*}"; rest="${spec#*:}"
  if [ "$name" = "no-token" ]; then
    H=$(curl -s -D - -o /dev/null "$B/api/v1/appointments" | grep -i '^x-auth-reason:' | head -1 | awk '{print $2}' | tr -d '\r')
  else
    H=$(curl -s -D - -o /dev/null "$B/api/v1/appointments" -H "$rest" | grep -i '^x-auth-reason:' | head -1 | awk '{print $2}' | tr -d '\r')
  fi
  [ "$H" = "no-session" ] && ok "$name → no-session" || bad "$name reason=$H"
done

echo "=== B) 旧 RT 换新 AT 后可访问私有接口 ==="
CJ="_e2e_tmp/cj-iter.txt"
rm -f "$CJ"; mkdir -p _e2e_tmp
curl -s -c "$CJ" -X POST "$B/api/v1/auth/login" -H "Content-Type: application/json" \
  -d '{"phone":"13800138000","password":"pass12345"}' >/dev/null
RT=$(grep Refresh-Token "$CJ" | awk '{print $7}' | tr -d '\r')
if [ -n "$RT" ]; then
  NEW_AT=$(curl -s -X POST "$B/api/v1/auth/refresh" -H "Refresh-Token: $RT" | PY "import sys,json;print(json.load(sys.stdin).get('data',{}).get('accessToken',''))" 2>/dev/null)
  C=$(curl -s "$B/api/v1/appointments" -H "authorization: Bearer $NEW_AT" | PY "import sys,json;print(json.load(sys.stdin).get('code'))" 2>/dev/null)
  [ "$C" = "200" ] && ok "刷新后新 AT 访问私有接口 → 200" || bad "刷新后 code=$C"
else
  bad "未取得 Refresh-Token Cookie"
fi

echo "=== C) 延迟队列重试计数（由 RedissonDelayQueueIntegrationTest 真实 Redis 覆盖） ==="
# 说明：Redisson 队列使用二进制序列化，直接 RPUSH 原生字符串会污染队列并导致
# BLPOP 解码失败。跨实例计数/TTL/死信语义由 -Pintegration 下的
# RedissonDelayQueueIntegrationTest（真实 Redis）验证，此处只做健康探测。
HKEY="nearslot:delay:attempts:nearslot:delay:hold"
RAW=$(RCLI --scan --pattern 'nearslot:delay:attempts:*' | head -1 | tr -d '\r')
[ -z "$RAW" ] && ok "计数键空间无残留探针（干净）" || echo "  [INFO] 存在历史计数键 $RAW（TTL 到期自动清理）"
echo "=== D) 已支付订单取消 → REFUNDED + 退款对账 + 核销码作废 ==="
AT=$(curl -s -X POST "$B/api/v1/auth/login" -H "Content-Type: application/json" \
  -d '{"phone":"13800138000","password":"pass12345"}' | PY "import sys,json;print(json.load(sys.stdin)['data']['accessToken'])")
MAT=$(curl -s -X POST "$B/api/v1/auth/login" -H "Content-Type: application/json" \
  -d '{"phone":"13900139000","password":"pass12345"}' | PY "import sys,json;print(json.load(sys.stdin)['data']['accessToken'])")
SHOP_ID=$(MYSQL "SELECT id FROM shop LIMIT 1;")
STAFF_ID=$(MYSQL "SELECT id FROM technician WHERE shop_id=$SHOP_ID LIMIT 1;")
ITEM_ID=$(MYSQL "SELECT id FROM service_item WHERE shop_id=$SHOP_ID LIMIT 1;")
# 清技师时间轴，避免历史占用导致 50103
RCLI --scan --pattern 'nearslot:staff:timeline:*' | tr -d '\r' | while read -r k; do [ -n "$k" ] && RCLI DEL "$k" >/dev/null; done
# 用随机分钟偏移生成唯一时段，避免与历史 E2E 时段撞 uq_slot_occupy 唯一键
S=$(python -c "import datetime,random;d=datetime.datetime.now()+datetime.timedelta(days=8,minutes=random.randint(0,600));d=d.replace(second=0,microsecond=0);print(d.strftime('%Y-%m-%dT%H:%M:00'))")
E=$(python -c "import datetime;s=datetime.datetime.strptime('$S','%Y-%m-%dT%H:%M:%S');print((s+datetime.timedelta(hours=1)).strftime('%Y-%m-%dT%H:%M:00'))")
SLOT=$(curl -s -X POST "$B/api/v1/slots" -H "Content-Type: application/json" -H "authorization: Bearer $MAT" \
  -d "{\"shopId\":$SHOP_ID,\"serviceStaffId\":$STAFF_ID,\"serviceItemId\":$ITEM_ID,\"startsAt\":\"$S\",\"endsAt\":\"$E\",\"capacity\":1,\"minLevel\":0}" | PY "import sys,json;d=json.load(sys.stdin);print(d.get('data') or '')")
ORDER=$(curl -s -X POST "$B/api/v1/appointments" -H "Content-Type: application/json" -H "authorization: Bearer $AT" \
  -d "{\"slotId\":$SLOT}" | PY "import sys,json;d=json.load(sys.stdin);print(d.get('data') or '')")
if [ -n "$SLOT" ] && [ -n "$ORDER" ]; then
  ok "发布时段 slot=$SLOT，抢约 order=$ORDER"
  TS=$(date +%s)
  SIGN=$(python scripts/dev/paysign.py "$ORDER" "PAY-ITER-$TS" "$TS" 2>/dev/null | tail -1)
  PR=$(curl -s -X POST "$B/api/v1/payments/callback" -H "Content-Type: application/json" -H "X-Pay-Sign: $SIGN" -H "X-Pay-Ts: $TS" \
    -d "{\"orderId\":$ORDER,\"payNo\":\"PAY-ITER-$TS\"}" | PY "import sys,json;print(json.load(sys.stdin).get('data'))")
  [ "$PR" = "CONFIRMED" ] && ok "支付回调 CONFIRMED" || bad "支付回调结果=$PR"
  CR=$(curl -s -X POST "$B/api/v1/appointments/$ORDER/cancel" -H "authorization: Bearer $AT")
  CC=$(echo "$CR" | PY "import sys,json;print(json.load(sys.stdin).get('code'))" 2>/dev/null)
  [ "$CC" = "200" ] && ok "已支付订单取消 → 200" || bad "取消失败：$CR"
  ST=$(MYSQL "SELECT status FROM appointment_order WHERE id=$ORDER;")
  [ "$ST" = "5" ] && ok "取消后订单状态=5 REFUNDED" || bad "取消后状态=$ST（应为 5 REFUNDED）"
  RC=$(MYSQL "SELECT COUNT(*) FROM appointment_reconcile_log WHERE order_id=$ORDER AND remark LIKE '%refund required%';")
  [ "${RC:-0}" -ge 1 ] && ok "写入退款对账日志（$RC 条）" || bad "缺少退款对账日志"
  VS=$(MYSQL "SELECT status FROM appointment_voucher WHERE order_id=$ORDER;")
  [ "$VS" = "3" ] && ok "核销码已作废 status=3" || bad "核销码状态=$VS（应为 3 作废）"
else
  bad "发布/抢约失败 slot=$SLOT order=$ORDER"
fi

echo "=== E) 报表接口 smoke ==="
RS=$(curl -s "$B/api/v1/admin/reports/summary" -H "authorization: Bearer $MAT")
RSC=$(echo "$RS" | PY "import sys,json;print(json.load(sys.stdin).get('code'))" 2>/dev/null)
[ "$RSC" = "200" ] && ok "商家报表 summary → 200" || bad "报表 code=$RSC resp=$(echo "$RS" | head -c 120)"

if [ "$fail" -ne 0 ]; then echo "ITERATION_CLOSURE_E2E_FAIL" >&2; exit 1; fi
echo "ITERATION_CLOSURE_E2E_OK"
exit 0




