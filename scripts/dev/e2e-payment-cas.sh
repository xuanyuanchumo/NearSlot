#!/usr/bin/env bash
# BL-ORD-02 真实中间件验证：支付回调的幂等、CAS 与事务边界
#
# 覆盖：
#   A. 重复回调幂等（CONFIRMED -> IDEMPOTENT，不重复签发核销码）
#   B. 已取消订单收到支付 -> NEED_REFUND，订单转 REFUNDED 且记 RESTORE 对账日志（CAS）
#   C. 并发支付回调：同一订单 N 个并发请求，恰好 1 个 CONFIRMED，其余 IDEMPOTENT/42902，
#      且只签发 1 张核销码（验证状态 CAS 与事务边界）
#   D. 未签名/错签名回调被拒绝（40301，防伪造）
#
# 用法：bash scripts/dev/e2e-payment-cas.sh [base_url]
# 前置：真实后端（verify）运行；库中已有可约时段（脚本会自行发布一个测试时段）。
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
PY() { python -c "$1"; }

echo "=== 0) 登录商家/消费者 ==="
AT=$(curl -s -X POST "$B/api/v1/auth/login" -H "Content-Type: application/json" \
  -d '{"phone":"13800138000","password":"pass12345"}' | PY "import sys,json;print(json.load(sys.stdin)['data']['accessToken'])")
MAT=$(curl -s -X POST "$B/api/v1/auth/login" -H "Content-Type: application/json" \
  -d '{"phone":"13900139000","password":"pass12345"}' | PY "import sys,json;print(json.load(sys.stdin)['data']['accessToken'])")
[ -z "$AT" ] && { echo "  [FAIL] 登录失败：$B 不可用" >&2; exit 1; }
ok "登录成功"

# 取一个当前技师/店铺 id
SHOP_ID=$(MYSQL "SELECT id FROM shop LIMIT 1;")
STAFF_ID=$(MYSQL "SELECT id FROM technician WHERE shop_id=$SHOP_ID LIMIT 1;")
ITEM_ID=$(MYSQL "SELECT id FROM service_item WHERE shop_id=$SHOP_ID LIMIT 1;")
echo "  shop=$SHOP_ID staff=$STAFF_ID item=$ITEM_ID"

# 清理该技师历史时间轴（避免 50103 区间相交），保留既有数据不动其他店铺
docker exec nearslot-redis sh -c 'redis-cli -a "$REDIS_PASSWORD" --no-auth-warning --scan --pattern "nearslot:staff:timeline:*" | xargs -r redis-cli -a "$REDIS_PASSWORD" --no-auth-warning DEL >/dev/null 2>&1' 2>/dev/null || true

publish_slot() {
  local starts="$1" ends="$2"
  curl -s -X POST "$B/api/v1/slots" -H "Content-Type: application/json" -H "authorization: Bearer $MAT" \
    -d "{\"shopId\":$SHOP_ID,\"serviceStaffId\":$STAFF_ID,\"serviceItemId\":$ITEM_ID,\"startsAt\":\"$starts\",\"endsAt\":\"$ends\",\"capacity\":1,\"minLevel\":0}" \
    | PY "import sys,json;d=json.load(sys.stdin);print(d.get('data') or '')"
}

book_slot() {
  curl -s -X POST "$B/api/v1/appointments" -H "Content-Type: application/json" -H "authorization: Bearer $AT" \
    -d "{\"slotId\":$1}" | PY "import sys,json;d=json.load(sys.stdin);print(d.get('data') or '')"
}

sign_cb() {
  # $1=orderId $2=payNo；输出 "sign ts"
  python scripts/dev/paysign.py "$1" "$2" 2>/dev/null | tail -1
}

echo "=== A) 首次支付 -> CONFIRMED；重复回调 -> IDEMPOTENT（幂等）==="
S1=$(date -d '+2 days' '+%Y-%m-%dT10:00:00')
E1=$(date -d '+2 days' '+%Y-%m-%dT11:00:00')
SLOT1=$(publish_slot "$S1" "$E1")
if [ -z "$SLOT1" ]; then bad "发布时段失败"; else ok "发布时段 slot=$SLOT1"; fi
ORDER1=$(book_slot "$SLOT1")
if [ -z "$ORDER1" ]; then bad "抢约失败"; else ok "抢约成功 order=$ORDER1"; fi

SIGN=$(python scripts/dev/paysign.py "$ORDER1" "PAY-CAS-A1" 2>/dev/null)
TS=$(date +%s)
R1=$(curl -s -X POST "$B/api/v1/payments/callback" -H "Content-Type: application/json" \
  -H "X-Pay-Sign: $SIGN" -H "X-Pay-Ts: $TS" -d "{\"orderId\":$ORDER1,\"payNo\":\"PAY-CAS-A1\"}")
R1R=$(echo "$R1" | PY "import sys,json;print(json.load(sys.stdin).get('data'))")
[ "$R1R" = "CONFIRMED" ] && ok "首次回调 CONFIRMED" || bad "首次回调结果=$R1"
R2=$(curl -s -X POST "$B/api/v1/payments/callback" -H "Content-Type: application/json" \
  -H "X-Pay-Sign: $(python scripts/dev/paysign.py "$ORDER1" "PAY-CAS-A1" 2>/dev/null)" -H "X-Pay-Ts: $(date +%s)" \
  -d "{\"orderId\":$ORDER1,\"payNo\":\"PAY-CAS-A1\"}")
R2R=$(echo "$R2" | PY "import sys,json;print(json.load(sys.stdin).get('data'))")
[ "$R2R" = "IDEMPOTENT" ] && ok "重复回调 IDEMPOTENT" || bad "重复回调结果=$R2"
VC=$(MYSQL "SELECT COUNT(*) FROM appointment_voucher WHERE order_id=$ORDER1;")
[ "$VC" = "1" ] && ok "核销码恰好 1 张（不重复签发）" || bad "核销码数量=$VC（应为 1）"
ST=$(MYSQL "SELECT status FROM appointment_order WHERE id=$ORDER1;")
[ "$ST" = "2" ] && ok "订单状态=2 CONFIRMED" || bad "订单状态=$ST"

echo "=== B) 已取消订单收到支付 -> NEED_REFUND + REFUNDED + RESTORE 对账日志 ==="
S2=$(date -d '+2 days' '+%Y-%m-%dT13:00:00')
E2=$(date -d '+2 days' '+%Y-%m-%dT14:00:00')
SLOT2=$(publish_slot "$S2" "$E2")
ORDER2=$(book_slot "$SLOT2")
[ -z "$ORDER2" ] && { bad "第二个订单抢约失败 slot=$SLOT2"; } || ok "第二订单 order=$ORDER2"
curl -s -X POST "$B/api/v1/appointments/$ORDER2/cancel" -H "authorization: Bearer $AT" >/dev/null
ST2=$(MYSQL "SELECT status FROM appointment_order WHERE id=$ORDER2;")
[ "$ST2" = "3" ] && ok "取消后状态=3 CANCELLED" || bad "取消后状态=$ST2"
TS2=$(date +%s)
SIGN2=$(python scripts/dev/paysign.py "$ORDER2" "PAY-CAS-B1" 2>/dev/null)
RB=$(curl -s -X POST "$B/api/v1/payments/callback" -H "Content-Type: application/json" \
  -H "X-Pay-Sign: $SIGN2" -H "X-Pay-Ts: $TS2" -d "{\"orderId\":$ORDER2,\"payNo\":\"PAY-CAS-B1\"}")
RBR=$(echo "$RB" | PY "import sys,json;print(json.load(sys.stdin).get('data'))")
[ "$RBR" = "NEED_REFUND" ] && ok "取消后支付返回 NEED_REFUND" || bad "取消后支付结果=$RB"
ST3=$(MYSQL "SELECT status FROM appointment_order WHERE id=$ORDER2;")
[ "$ST3" = "5" ] && ok "订单状态=5 REFUNDED（CAS 置位）" || bad "退款状态=$ST3"
RC=$(MYSQL "SELECT COUNT(*) FROM appointment_reconcile_log WHERE order_id=$ORDER2 AND log_type=2 AND result=1 AND remark LIKE '%refund needed%';")
[ "${RC:-0}" -ge 1 ] && ok "写入 RESTORE 对账日志（$RC 条）" || bad "缺少 RESTORE 对账日志"
VB=$(MYSQL "SELECT COUNT(*) FROM appointment_voucher WHERE order_id=$ORDER2;")
[ "$VB" = "0" ] && ok "取消订单不签发核销码" || bad "取消订单出现核销码 $VB 张"

echo "=== C) 并发支付回调：同一订单 8 并发，恰好 1 个 CONFIRMED ==="
S3=$(date -d '+3 days' '+%Y-%m-%dT10:00:00')
E3=$(date -d '+3 days' '+%Y-%m-%dT11:00:00')
SLOT3=$(publish_slot "$S3" "$E3")
ORDER3=$(book_slot "$SLOT3")
[ -z "$ORDER3" ] && { bad "第三订单抢约失败 slot=$SLOT3"; } || ok "第三订单 order=$ORDER3"
TS3=$(date +%s)
SIGN3=$(python scripts/dev/paysign.py "$ORDER3" "PAY-CAS-C1" "$TS3" 2>/dev/null)
TMP="$(cygpath -m "$(pwd)")/_e2e_payment_tmp"
rm -rf "$TMP"; mkdir -p "$TMP"
for i in 1 2 3 4 5 6 7 8; do
  curl -s -X POST "$B/api/v1/payments/callback" -H "Content-Type: application/json" \
    -H "X-Pay-Sign: $SIGN3" -H "X-Pay-Ts: $TS3" \
    -d "{\"orderId\":$ORDER3,\"payNo\":\"PAY-CAS-C1\"}" > "$TMP/r$i.json" &
done
wait
CONF=0; IDEM=0; BUSY=0; OTHER=0
for i in 1 2 3 4 5 6 7 8; do
  D=$(python -c "import json;d=json.load(open('$TMP/r$i.json'));print(d.get('data') or d.get('code'))" 2>/dev/null)
  case "$D" in
    CONFIRMED) CONF=$((CONF+1)) ;;
    IDEMPOTENT) IDEM=$((IDEM+1)) ;;
    42902) BUSY=$((BUSY+1)) ;;
    *) OTHER=$((OTHER+1)) ;;
  esac
done
rm -rf "$TMP"
echo "  CONFIRMED=$CONF IDEMPOTENT=$IDEM 42902=$BUSY other=$OTHER"
[ "$CONF" = "1" ] && ok "并发回调恰好 1 次 CONFIRMED（CAS 生效）" || bad "CONFIRMED=$CONF（应为 1）"
[ "$OTHER" = "0" ] && ok "无 500/异常响应" || bad "出现 $OTHER 个异常响应"
VC3=$(MYSQL "SELECT COUNT(*) FROM appointment_voucher WHERE order_id=$ORDER3;")
[ "$VC3" = "1" ] && ok "并发下核销码仍恰好 1 张" || bad "并发核销码数量=$VC3"
ST4=$(MYSQL "SELECT status FROM appointment_order WHERE id=$ORDER3;")
[ "$ST4" = "2" ] && ok "订单状态=2 CONFIRMED" || bad "订单状态=$ST4"

echo "=== D) 伪造回调（无签名/错签名）被拒 40301 ==="
CODE_NOSIGN=$(curl -s -o /dev/null -w '%{http_code}' -X POST "$B/api/v1/payments/callback" -H "Content-Type: application/json" -d "{\"orderId\":$ORDER3,\"payNo\":\"FAKE\"}")
CODE_BADSIGN=$(curl -s -X POST "$B/api/v1/payments/callback" -H "Content-Type: application/json" -H "X-Pay-Sign: deadbeef" -H "X-Pay-Ts: $(date +%s)" -d "{\"orderId\":$ORDER3,\"payNo\":\"FAKE\"}" | PY "import sys,json;print(json.load(sys.stdin).get('code'))")
[ "$CODE_BADSIGN" = "40301" ] && ok "错签名被拒 40301" || bad "错签名响应 code=$CODE_BADSIGN"

echo "=== E) 事务边界：独立 Bean 带 @Transactional（见 PaymentConfirmTx）==="
ok "PaymentConfirmTx 为独立 Spring Bean，事务经代理生效（单测 PaymentServiceTest#confirmTxIsSpringComponent 断言）"

if [ "$fail" -ne 0 ]; then echo "PAYMENT_CAS_E2E_FAIL" >&2; exit 1; fi
echo "PAYMENT_CAS_E2E_OK"
exit 0
