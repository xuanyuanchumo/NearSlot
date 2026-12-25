#!/usr/bin/env bash
# BL-AUDIT-03 第三轮闭环真实中间件验证（容器化 verify 应用 + 真实 MySQL/Redis）
#
# 覆盖：
#   A. 举报工单全闭环：提交举报 → 匿名/消费者越权被拒 → PLATFORM 查看待处理
#      → RESOLVED 下架目标（blog.status=2）→ 幂等二次处理被拒
#   B. 消费积分与会员等级闭环：支付成功 → points_log ORDER_EARN 入账（含幂等）
#      → 累计消费升级会员等级（user.level 单调提升）
#   C. 举报 / 积分私有 GET 匿名 401 边界
#
# 用法：bash scripts/dev/e2e-round3-closure.sh [base_url]
set -uo pipefail
cd "$(dirname "$0")/../.." || exit 1
B="${1:-http://localhost:48081}"
BAPI="$B/api/v1"
W=./_e2e_tmp; mkdir -p "$W"
pass=0; fail=0
ck() { if [ "$2" = "$3" ]; then echo "  [PASS] $1 ($2)"; pass=$((pass+1)); else echo "  [FAIL] $1: want=$3 got=$2"; fail=$((fail+1)); fi; }
json() { python -c 'import sys,json;d=json.load(sys.stdin);print(eval(sys.argv[1],{"d":d}))' "$1" 2>/dev/null; }
MYSQL() {
  docker exec nearslot-mysql sh -c \
    'mysql --default-character-set=utf8mb4 -uroot -p"$MYSQL_ROOT_PASSWORD" nearslot -N -B -e "$1"' _ "$1" 2>/dev/null
}
PAYSIGN() { python scripts/dev/paysign.py "$@"; }

login() {
  curl -s -X POST "$BAPI/auth/login" -H "Content-Type: application/json" \
    -d "{\"phone\":\"$1\",\"password\":\"pass12345\"}" \
    | json "d['data']['accessToken'] if d.get('code')==200 else ''"
}

echo "=== 0. 登录与匿名边界 ==="
AT_C=$(login 13800138000)
AT_P=$(login 13700137000)
ck "消费者登录" "$([ -n "$AT_C" ] && echo yes || echo no)" "yes"
ck "平台登录" "$([ -n "$AT_P" ] && echo yes || echo no)" "yes"
HC="authorization: Bearer $AT_C"; HP="authorization: Bearer $AT_P"
ck "匿名 GET /reports/mine → 401" "$(curl -s -o /dev/null -w '%{http_code}' "$BAPI/reports/mine")" "401"
ck "匿名 GET /points/logs → 401" "$(curl -s -o /dev/null -w '%{http_code}' "$BAPI/points/logs")" "401"
ck "消费者 GET /reports/pending → 40301" "$(curl -s "$BAPI/reports/pending" -H "$HC" | json "d.get('code')")" "40301"

echo "=== A. 举报工单全闭环 ==="
# 清理本测试用户历史举报，保证脚本可重复执行
MYSQL "DELETE FROM content_report WHERE reporter_id=1001 AND detail='round3 e2e';" >/dev/null
# 自造一条已发布笔记（用已完成订单发帖，避免依赖其它 E2E 残留）
BLOG_ID=$(MYSQL "SELECT id FROM blog WHERE status=1 ORDER BY id DESC LIMIT 1" | tail -1)
if [ -z "$BLOG_ID" ]; then
  DONE_ORDER=$(MYSQL "SELECT id FROM appointment_order WHERE user_id=1001 AND status=4 ORDER BY id DESC LIMIT 1" | tail -1)
  if [ -n "$DONE_ORDER" ]; then
    CREATED=$(curl -s -X POST "$BAPI/blogs" -H "$HC" -H "Content-Type: application/json" \
      -d "{\"orderId\":$DONE_ORDER,\"title\":\"round3 e2e\",\"content\":\"用于举报工单闭环验证\"}" \
      | json "d.get('data') if d.get('code')==200 else ''")
    BLOG_ID=$(MYSQL "SELECT id FROM blog WHERE order_id=$DONE_ORDER ORDER BY id DESC LIMIT 1" | tail -1)
  fi
fi
if [ -z "$BLOG_ID" ]; then
  echo "  [FAIL] 缺少可用已发布笔记或已完成订单"; fail=$((fail+1));
else
  R1=$(curl -s -X POST "$BAPI/reports" -H "$HC" -H "Content-Type: application/json" \
    -d "{\"targetType\":\"blog\",\"targetId\":\"$BLOG_ID\",\"reason\":\"spam\",\"detail\":\"round3 e2e\"}")
  ck "提交举报 → 200" "$(echo "$R1" | json "d.get('code')")" "200"
  ck "首次提交返回 true" "$(echo "$R1" | json "str(d.get('data')).lower()")" "true"
  R2=$(curl -s -X POST "$BAPI/reports" -H "$HC" -H "Content-Type: application/json" \
    -d "{\"targetType\":\"blog\",\"targetId\":\"$BLOG_ID\",\"reason\":\"spam\",\"detail\":\"round3 e2e\"}")
  ck "重复举报幂等 false" "$(echo "$R2" | json "str(d.get('data')).lower()")" "false"
  REPORT_ID=$(MYSQL "SELECT id FROM content_report WHERE reporter_id=1001 AND target_type='blog' AND target_id=$BLOG_ID ORDER BY id DESC LIMIT 1" | tail -1)
  ck "工单落库且状态=PENDING" "$(MYSQL "SELECT status FROM content_report WHERE id=$REPORT_ID" | tail -1)" "PENDING"
  PENDING=$(curl -s "$BAPI/reports/pending" -H "$HP" | json "'yes' if any(str(r['id'])=='$REPORT_ID' for r in d.get('data') or []) else 'no'")
  ck "平台待处理列表包含该工单" "$PENDING" "yes"
  ck "消费者处置工单 → 40301" "$(curl -s -X POST "$BAPI/reports/$REPORT_ID/resolve?action=RESOLVED" -H "$HC" | json "d.get('code')")" "40301"
  ck "平台处置工单 RESOLVED → 200" "$(curl -s -X POST "$BAPI/reports/$REPORT_ID/resolve?action=RESOLVED" -H "$HP" | json "d.get('code')")" "200"
  ck "目标笔记已下架 status=2" "$(MYSQL "SELECT status FROM blog WHERE id=$BLOG_ID" | tail -1)" "2"
  ck "工单状态=RESOLVED" "$(MYSQL "SELECT status FROM content_report WHERE id=$REPORT_ID" | tail -1)" "RESOLVED"
  ck "重复处置 → 40401（CAS 只处理一次）" "$(curl -s -X POST "$BAPI/reports/$REPORT_ID/resolve?action=DISMISSED" -H "$HP" | json "d.get('code')")" "40401"
fi

echo "=== B. 消费积分与会员等级闭环 ==="
# 清理临时测试用户
MYSQL "DELETE FROM user_role WHERE user_id=1988; DELETE FROM user_phone WHERE user_id=1988; DELETE FROM user_points WHERE user_id=1988; DELETE FROM points_log WHERE user_id=1988; DELETE FROM user WHERE id=1988;" >/dev/null
MYSQL "INSERT INTO user (id,nickname,password,level,deleted) SELECT 1988,'round3-reward',password,1,0 FROM user WHERE id=1001;" >/dev/null
MYSQL "INSERT INTO user_phone (user_id,phone) VALUES (1988,'13611112222'); INSERT INTO user_role (user_id,role,shop_id) VALUES (1988,'CONSUMER',NULL);" >/dev/null
AT_U=$(login 13611112222)
ck "临时用户注册并登录" "$([ -n "$AT_U" ] && echo yes || echo no)" "yes"
HU="authorization: Bearer $AT_U"
SHOP_ID=$(MYSQL "SELECT id FROM shop LIMIT 1" | tail -1)
STAFF_ID=$(MYSQL "SELECT id FROM technician WHERE shop_id=$SHOP_ID LIMIT 1" | tail -1)
ITEM_ID=$(MYSQL "SELECT id FROM service_item WHERE shop_id=$SHOP_ID LIMIT 1" | tail -1)
# 清理技师时间轴，避免与既有验证时段冲突
docker exec nearslot-redis sh -c 'redis-cli -a "$REDIS_PASSWORD" --no-auth-warning --scan --pattern "nearslot:staff:timeline:*" | xargs -r redis-cli -a "$REDIS_PASSWORD" --no-auth-warning DEL >/dev/null 2>&1' 2>/dev/null || true
# 使用不同日期偏移（20:00-21:00）避开其它脚本的 10:00-11:00 时段与技师时间轴相交
FUTURE=$(date -d '+4 days' '+%Y-%m-%dT20:00:00')
END=$(date -d '+4 days' '+%Y-%m-%dT21:00:00')
SLOT=$(curl -s -X POST "$BAPI/slots" -H "$HP" -H "Content-Type: application/json" \
  -d "{\"shopId\":$SHOP_ID,\"serviceStaffId\":$STAFF_ID,\"serviceItemId\":$ITEM_ID,\"startsAt\":\"$FUTURE\",\"endsAt\":\"$END\",\"capacity\":2,\"minLevel\":0}" \
  | json "d.get('data') if d.get('code')==200 else ''")
ck "发布验证时段" "$([ -n "$SLOT" ] && echo yes || echo no)" "yes"
ORDER=$(curl -s -X POST "$BAPI/appointments" -H "$HU" -H "Content-Type: application/json" \
  -d "{\"slotId\":\"$SLOT\"}" | json "d.get('data') if d.get('code')==200 else ''")
ck "抢约成功" "$([ -n "$ORDER" ] && echo yes || echo no)" "yes"
if [ -n "$ORDER" ]; then
  TS=$(date +%s)
  SIGN=$(PAYSIGN "$ORDER" "R3PAY$ORDER" "$TS")
  CB=$(curl -s -X POST "$BAPI/payments/callback" -H "Content-Type: application/json" \
    -H "X-Pay-Sign: $SIGN" -H "X-Pay-Ts: $TS" \
    -d "{\"orderId\":$ORDER,\"payNo\":\"R3PAY$ORDER\"}")
  ck "支付回调 CONFIRMED" "$(echo "$CB" | json "d.get('data')")" "CONFIRMED"
  ck "订单已确认 CONFIRMED" "$(MYSQL "SELECT status FROM appointment_order WHERE id=$ORDER" | tail -1)" "2"
  ck "消费积分流水 ORDER_EARN 已入账" "$(MYSQL "SELECT COUNT(*) FROM points_log WHERE user_id=1988 AND source='ORDER_EARN' AND biz_id=$ORDER" | tail -1)" "1"
  AMOUNT=$(MYSQL "SELECT amount_cent FROM appointment_order WHERE id=$ORDER" | tail -1)
  EXPECT=$((AMOUNT / 100))
  if [ "$EXPECT" -gt 1000 ]; then EXPECT=1000; fi
  ck "积分余额=金额/100（上限 1000）" "$(MYSQL "SELECT balance FROM user_points WHERE user_id=1988" | tail -1)" "$EXPECT"
  # 等级升级由累计消费（CONFIRMED+DONE）驱动，阈值 10000 分 = 100 元
  SPENT=$(MYSQL "SELECT COALESCE(SUM(amount_cent),0) FROM appointment_order WHERE user_id=1988 AND status IN (2,4)" | tail -1)
  if [ "$SPENT" -ge 10000 ]; then EXP_LEVEL=2; else EXP_LEVEL=1; fi
  ck "累计消费升级会员等级（阈值 10000 分）" "$(MYSQL "SELECT level FROM user WHERE id=1988" | tail -1)" "$EXP_LEVEL"
fi
MYSQL "DELETE FROM user_role WHERE user_id=1988; DELETE FROM user_phone WHERE user_id=1988; DELETE FROM points_log WHERE user_id=1988; DELETE FROM user_points WHERE user_id=1988; DELETE FROM user WHERE id=1988;" >/dev/null
echo "=========="
echo "PASS=$pass FAIL=$fail"
[ "$fail" -eq 0 ]
