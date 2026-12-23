#!/usr/bin/env bash
# BL-AUTH-02 / BL-REVIEW-05 真实中间件验证：
#   A. 公开前缀下的私有 GET（/blogs/mine、/reviews/mine）匿名必须 401，已登录 200；
#   B. 公开只读端点匿名仍 200（不误伤 /blogs/hot、/reviews/technicians/1 等）；
#   C. 评价正文命中敏感词被拒 40001（BL-REVIEW-05，需存在可评价订单）；
#   D. 商家回复命中敏感词被拒 40001。
#
# 用法：bash scripts/dev/e2e-content-auth.sh [base_url]
# 前置：真实 verify 后端；种子账号 13800138000/13900139000 存在。
set -uo pipefail
cd "$(dirname "$0")/../.." || exit 1
B="${1:-http://localhost:48081}"
fail=0
ok() { echo "  [PASS] $1"; }
bad() { echo "  [FAIL] $1" >&2; fail=1; }

echo "=== 0) 登录消费者/商家 ==="
AT=$(curl -s -X POST "$B/api/v1/auth/login" -H "Content-Type: application/json" \
  -d '{"phone":"13800138000","password":"pass12345"}' | python -c "import sys,json;print(json.load(sys.stdin)['data']['accessToken'])" 2>/dev/null)
MAT=$(curl -s -X POST "$B/api/v1/auth/login" -H "Content-Type: application/json" \
  -d '{"phone":"13900139000","password":"pass12345"}' | python -c "import sys,json;print(json.load(sys.stdin)['data']['accessToken'])" 2>/dev/null)
[ -z "$AT" ] && { echo "  [FAIL] 登录失败：$B 不可用" >&2; exit 1; }
ok "登录成功"

echo "=== A) 公开前缀下的私有 GET 匿名必须 401 ==="
for u in /api/v1/blogs/mine /api/v1/reviews/mine; do
  C=$(curl -s -m 8 -o /dev/null -w '%{http_code}' "$B$u")
  [ "$C" = "401" ] && ok "匿名 $u -> 401" || bad "匿名 $u -> HTTP $C（应为 401）"
done

echo "=== B) 已登录访问私有 GET -> 200 ==="
for u in /api/v1/blogs/mine /api/v1/reviews/mine; do
  R=$(curl -s -m 8 "$B$u" -H "authorization: Bearer $AT")
  C=$(echo "$R" | python -c "import sys,json;print(json.load(sys.stdin).get('code'))" 2>/dev/null)
  [ "$C" = "200" ] && ok "已登录 $u -> 200" || bad "已登录 $u -> code=$C"
done

echo "=== C) 公开只读端点匿名仍 200（不误伤）==="
for u in /api/v1/blogs/hot /api/v1/reviews/technicians/1 /api/v1/reviews/shops/1 /api/v1/shops/1 "/api/v1/slots?shopId=1"; do
  C=$(curl -s -m 8 -o /dev/null -w '%{http_code}' "$B$u")
  [ "$C" = "200" ] && ok "匿名 $u -> 200" || bad "匿名 $u -> HTTP $C（应为 200）"
done

echo "=== D) 评价正文命中敏感词 -> 40001（BL-REVIEW-05）==="
# 取一个已完成订单：从 DB 查（E2E 已支付/核销的订单）——用测试账号最近 DONE 订单
ORDER_ID=$(docker exec nearslot-mysql sh -c \
  'mysql --default-character-set=utf8mb4 -uroot -p"$MYSQL_ROOT_PASSWORD" nearslot -N -B -e "SELECT id FROM appointment_order WHERE status=4 AND user_id=1001 ORDER BY id DESC LIMIT 1;"' 2>/dev/null | tail -1)
if [ -z "$ORDER_ID" ]; then
  echo "  [SKIP] 无已完成订单（status=4），跳过评价敏感词 live 验证"
else
  R=$(curl -s -X POST "$B/api/v1/reviews" -H "Content-Type: application/json" -H "authorization: Bearer $AT" \
    -d "{\"orderId\":$ORDER_ID,\"rating\":5,\"content\":\"这里有赌博内容\",\"images\":\"\",\"anonymous\":false}")
  C=$(echo "$R" | python -c "import sys,json;print(json.load(sys.stdin).get('code'))" 2>/dev/null)
  [ "$C" = "40001" ] && ok "评价正文含敏感词 -> 40001（订单 $ORDER_ID）" || bad "评价敏感词响应：$R"
  R2=$(curl -s -X POST "$B/api/v1/reviews" -H "Content-Type: application/json" -H "authorization: Bearer $AT" \
    -d "{\"orderId\":$ORDER_ID,\"rating\":5,\"content\":\"手法专业环境干净\",\"images\":\"\",\"anonymous\":false}")
  echo "  正常内容响应：$(echo "$R2" | head -c 160)"
fi

echo "=== E) 商家回复命中敏感词 -> 40001 ==="
RID=$(docker exec nearslot-mysql sh -c \
  'mysql --default-character-set=utf8mb4 -uroot -p"$MYSQL_ROOT_PASSWORD" nearslot -N -B -e "SELECT id FROM appointment_review WHERE status=1 ORDER BY id DESC LIMIT 1;"' 2>/dev/null | tail -1)
if [ -z "$RID" ]; then
  echo "  [SKIP] 无有效评价，跳过商家回复敏感词 live 验证"
else
  R=$(curl -s -X POST "$B/api/v1/reviews/$RID/reply" -H "Content-Type: application/json" -H "authorization: Bearer $MAT" \
    -d '{"reply":"再发就诈骗你"}')
  C=$(echo "$R" | python -c "import sys,json;print(json.load(sys.stdin).get('code'))" 2>/dev/null)
  [ "$C" = "40001" ] && ok "商家回复含敏感词 -> 40001（评价 $RID）" || bad "商家回复敏感词响应：$R"
fi

if [ "$fail" -ne 0 ]; then echo "CONTENT_AUTH_E2E_FAIL" >&2; exit 1; fi
echo "CONTENT_AUTH_E2E_OK"
exit 0
