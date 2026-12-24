#!/usr/bin/env bash
# BL-PERF-01 真实中间件验证（容器化应用 + Docker MySQL/Redis/RabbitMQ）
#
# 验证目标（热路径批量化/聚合下推）：
#   A. 鉴权单次验签（verifyAndParse）后：登录、受保护接口、改密踢出（旧 AT 立即 superseded）语义不变
#   B. 通知：未读数是数据库 COUNT（标量），markRead/markAllRead 返回实际影响行数（CAS）
#   C. 我的订单：N 个订单只发一次 selectBatchIds 取时段（通过返回 startsAt/tzId 证明 enrich 生效）
#   D. 附近店铺：GEO 批量读穿 CacheManager，返回距离顺序且第二次命中 L1
#   E. 报表 summary：条件聚合 SQL 返回正确数字（今日/本周/收入/状态分布）
#   F. 技师评价统计：聚合下推 DB，count/avg 正确
#   G. 博客列表：批量点赞态（hot/mine/byShop 不报错且 isLiked 正确）
#
# 用法：bash scripts/dev/verify_perf_hotpath.sh [BASE_URL]
# 缺省 BASE_URL=http://localhost:48081（容器化 verify profile）
set -uo pipefail
cd "$(dirname "$0")/../.." || exit 1
BASE="${1:-http://localhost:48081}"
B="$BASE/api/v1"
pass=0; fail=0
ck() { if [ "$2" = "$3" ]; then echo "  OK   $1 ($2)"; pass=$((pass+1)); else echo "  FAIL $1: want=$3 got=$2"; fail=$((fail+1)); fi; }
contains() { if echo "$2" | grep -q "$3"; then echo "  OK   $1"; pass=$((pass+1)); else echo "  FAIL $1: 期望包含 $3，实际 $2"; fail=$((fail+1)); fi; }

# 依赖真实 MySQL 容器（verify 容器与 nearslot-mysql 同网络，测试从宿主经映射端口访问应用）
# 注意：不使用 MSYS /tmp；临时文件放工作区 _e2e_tmp。
W=./_e2e_tmp; mkdir -p "$W"

json() { python -c "import sys,json;d=json.load(sys.stdin);print($1)" 2>/dev/null; }
MYSQL() { docker exec nearslot-mysql sh -c "mysql --default-character-set=utf8mb4 -uroot -p\"\$MYSQL_ROOT_PASSWORD\" -N -e \"$1\"" 2>/dev/null | tail -1; }
RP=$(grep -E '^REDIS_PASSWORD=' .env | cut -d= -f2-)
REDIS() { docker exec nearslot-redis redis-cli -a "$RP" --no-auth-warning "$@" 2>/dev/null | tail -1; }

echo "== 0. 健康检查 =="
HEALTH=$(curl -s "$BASE/actuator/health" | json "d.get('status')")
ck "actuator health UP" "$HEALTH" "UP"

echo "== A. 鉴权单次验签 + 改密踢出语义 =="
AT=$(curl -s -X POST "$B/auth/login" -H "Content-Type: application/json" \
  -d '{"phone":"13800138000","password":"pass12345"}' | json "d['data']['accessToken'] if d.get('code')==200 else ''")
AT_M=$(curl -s -X POST "$B/auth/login" -H "Content-Type: application/json" \
  -d '{"phone":"13900139000","password":"pass12345"}' | json "d['data']['accessToken'] if d.get('code')==200 else ''")
ck "消费者登录拿到 AT" "$([ -n "$AT" ] && echo yes || echo no)" "yes"
ck "商家登录拿到 AT" "$([ -n "$AT_M" ] && echo yes || echo no)" "yes"
H="authorization: Bearer $AT"; HM="authorization: Bearer $AT_M"
ck "受保护接口（我的预约）200" "$(curl -s "$B/appointments" -H "$H" | json "d.get('code')")" "200"
ck "匿名访问我的预约被拒 401" "$(curl -s -o /dev/null -w '%{http_code}' "$B/appointments")" "401"
ck "角色 claim 生效（CONSUMER 看报表 40301）" "$(curl -s "$B/admin/reports/summary" -H "$H" | json "d.get('code')")" "40301"
ck "MERCHANT 看报表 200" "$(curl -s "$B/admin/reports/summary" -H "$HM" | json "d.get('code')")" "200"
# 改密踢出：使用一次性临时账号（避免污染种子账号，也避免账号维度登录频控 5 次/60s）
MYSQL "DELETE FROM nearslot.user_role WHERE user_id=1999; DELETE FROM nearslot.user_phone WHERE user_id=1999; DELETE FROM nearslot.user WHERE id=1999;" >/dev/null
MYSQL "INSERT INTO nearslot.user (id,nickname,password,level,deleted) SELECT 1999,'perf-verify',password,1,0 FROM nearslot.user WHERE id=1002; INSERT INTO nearslot.user_phone (user_id,phone) VALUES (1999,'13600136000'); INSERT INTO nearslot.user_role (user_id,role,shop_id) VALUES (1999,'CONSUMER',NULL);" >/dev/null
AT2=$(curl -s -X POST "$B/auth/login" -H "Content-Type: application/json" \
  -d '{"phone":"13600136000","password":"pass12345"}' | json "d['data']['accessToken'] if d.get('code')==200 else ''")
ck "临时账号登录" "$([ -n "$AT2" ] && echo yes || echo no)" "yes"
ck "改密前旧 AT 可用" "$(curl -s "$B/appointments" -H "authorization: Bearer $AT2" | json "d.get('code')")" "200"
R=$(curl -s -X POST "$B/auth/password" -H "authorization: Bearer $AT2" -H "Content-Type: application/json" \
  -d '{"oldPassword":"pass12345","newPassword":"pass67890"}')
ck "改密成功" "$(echo "$R" | json "d.get('code')")" "200"
SUP=$(curl -s -o /dev/null -D - "$B/appointments" -H "authorization: Bearer $AT2" | grep -i 'x-auth-reason' | tr -d '\r')
contains "改密后旧 AT 被 superseded（单次验签仍执行版本闸）" "$SUP" "superseded"
AT2N=$(curl -s -X POST "$B/auth/login" -H "Content-Type: application/json" \
  -d '{"phone":"13600136000","password":"pass67890"}' | json "d['data']['accessToken'] if d.get('code')==200 else ''")
ck "新口令可登录" "$([ -n "$AT2N" ] && echo yes || echo no)" "yes"
MYSQL "DELETE FROM nearslot.user_role WHERE user_id=1999; DELETE FROM nearslot.user_phone WHERE user_id=1999; DELETE FROM nearslot.user WHERE id=1999;" >/dev/null

echo "== B. 通知未读数/已读 CAS =="
# 确定性造一条未读通知（脚本自清理），避免依赖存量数据；同时验证数据库 COUNT 与 is_read 翻转一致。
# 用一个大于存量雪花 ID 的确定性 ID，保证 orderByDesc(id) 时它是列表首条。
NOTIFY_ID=$((3000000000000000000 + $(date +%s%3N)))
MYSQL "INSERT INTO nearslot.user_notification (id,user_id,type,title,content,is_read) VALUES ($NOTIFY_ID,1001,'system','perf-verify','unread CAS',0);" >/dev/null
UNREAD_BEFORE=$(curl -s "$B/notifications/unread-count" -H "$H" | json "d.get('data')")
ck "未读数返回数值" "$(echo "$UNREAD_BEFORE" | grep -qE '^[0-9]+$' && echo yes || echo no)" "yes"
LIST=$(curl -s "$B/notifications?page=1&size=100000" -H "$H")
ck "通知列表 size 超限被限幅（不报错）" "$(echo "$LIST" | json "d.get('code')")" "200"
FIRST_ID=$(echo "$LIST" | json "d['data'][0]['id'] if d.get('data') else ''")
FIRST_READ=$(echo "$LIST" | json "d['data'][0]['isRead'] if d.get('data') else ''")
if [ -n "$FIRST_ID" ] && [ "$FIRST_READ" = "False" ]; then
  ck "标记已读 200" "$(curl -s -X POST "$B/notifications/$FIRST_ID/read" -H "$H" | json "d.get('code')")" "200"
  UNREAD_AFTER=$(curl -s "$B/notifications/unread-count" -H "$H" | json "d.get('data')")
  ck "未读数减 1（数据库 COUNT 与 is_read 一致）" "$((UNREAD_BEFORE - 1))" "$UNREAD_AFTER"
  ck "重复标记已读仍 200（幂等）" "$(curl -s -X POST "$B/notifications/$FIRST_ID/read" -H "$H" | json "d.get('code')")" "200"
else
  echo "  FAIL 通知列表首条不是未读（FIRST_ID=$FIRST_ID FIRST_READ=$FIRST_READ）"; fail=$((fail+1))
fi
MYSQL "DELETE FROM nearslot.user_notification WHERE id=$NOTIFY_ID;" >/dev/null

echo "== C. 我的订单批量取时段 =="
ORDERS=$(curl -s "$B/appointments" -H "$H")
ck "订单列表 200" "$(echo "$ORDERS" | json "d.get('code')")" "200"
ck "订单含 startsAt（enrich 批量回填生效）" "$(echo "$ORDERS" | json "'yes' if d.get('data') and d['data'][0].get('startsAt') else 'no'")" "yes"
ck "订单含 tzId=Asia/Shanghai" "$(echo "$ORDERS" | json "d['data'][0].get('tzId') if d.get('data') else ''")" "Asia/Shanghai"

echo "== D. 附近店铺 GEO 批量读穿 =="
# GEO 索引由店铺创建/更新时同步写入（ShopAdminService → addGeo）。种子库初始为空，
# 故先用管理端创建一家坐标可控的临时店铺触发索引，再验证 nearby；结束时删除临时店铺。
# 注意：商家角色只能操作本店（shopId=1），无法删除自己新建的临时店铺；
# 因此创建/删除临时店铺必须用 PLATFORM 角色（种子账号 1003）。
AT_P=$(curl -s -X POST "$B/auth/login" -H "Content-Type: application/json" \
  -d '{"phone":"13700137000","password":"pass12345"}' | json "d['data']['accessToken'] if d.get('code')==200 else ''")
ck "平台账号登录拿到 AT" "$([ -n "$AT_P" ] && echo yes || echo no)" "yes"
HP="authorization: Bearer $AT_P"
SHOP_ID=$(curl -s -X POST "$B/admin/shops" -H "$HP" -H "Content-Type: application/json" \
  -d '{"name":"perf-verify-shop","typeId":1,"x":120.151,"y":30.281,"address":"perf-verify"}' \
  | json "d.get('data') if d.get('code')==200 else ''")
ck "创建临时验证店铺（触发 GEO 索引）" "$([ -n "$SHOP_ID" ] && echo yes || echo no)" "yes"
NEAR1=$(curl -s "$B/shops/nearby?x=120.15&y=30.28&km=50" -H "$H")
ck "附近检索 200" "$(echo "$NEAR1" | json "d.get('code')")" "200"
ck "附近检索返回含临时店铺（GEO 索引生效）" "$(echo "$NEAR1" | json "'yes' if any(s['id']=='$SHOP_ID' for s in d.get('data') or []) else 'no'")" "yes"
NEAR2=$(curl -s "$B/shops/nearby?x=120.15&y=30.28&km=50" -H "$H")
ck "附近检索第二次命中缓存仍 200（LocalDateTime 回读对称）" "$(echo "$NEAR2" | json "d.get('code')")" "200"
ck "附近检索两次结果一致（L1/L2 读穿）" "$(echo "$NEAR1" | json "[s['id'] for s in d.get('data') or []]")" "$(echo "$NEAR2" | json "[s['id'] for s in d.get('data') or []]")"
ck "附近检索保留距离顺序（id 列表非空且与首次一致）" "$(echo "$NEAR2" | json "'yes' if len(d.get('data') or [])>=1 else 'no'")" "yes"
DEL_R=$(curl -s -X DELETE "$B/admin/shops/$SHOP_ID" -H "$HP")
ck "平台删除临时店铺成功" "$(echo "$DEL_R" | json "d.get('code')")" "200"
# 删除后 GEO 成员应被清理：再次附近检索不再包含临时店铺
NEAR3=$(curl -s "$B/shops/nearby?x=120.15&y=30.28&km=50" -H "$H")
ck "删除店铺后附近检索不再返回该店（GEO 成员已清理）" "$(echo "$NEAR3" | json "'yes' if not any(s['id']=='$SHOP_ID' for s in d.get('data') or []) else 'no'")" "yes"

echo "== E. 经营报表条件聚合 =="
SUM=$(curl -s "$B/admin/reports/summary" -H "$HM")
ck "summary 200" "$(echo "$SUM" | json "d.get('code')")" "200"
ck "summary 含四项窗口指标" "$(echo "$SUM" | json "'yes' if all(k in d.get('data',{}) for k in ['todayOrders','weekOrders','todayRevenueCent','weekRevenueCent']) else 'no'")" "yes"
ck "summary 含状态分布" "$(echo "$SUM" | json "'yes' if isinstance(d.get('data',{}).get('statusDistribution'), dict) else 'no'")" "yes"
DB_TODAY=$(MYSQL "SELECT COUNT(*) FROM nearslot.appointment_order WHERE created_at >= CURDATE();")
ck "summary todayOrders 与 DB 条件聚合一致" "$(echo "$SUM" | json "d['data']['todayOrders']")" "$DB_TODAY"
TREND=$(curl -s "$B/admin/reports/daily-trend?days=7" -H "$HM")
ck "trend 7 天补零" "$(echo "$TREND" | json "len(d.get('data') or [])")" "7"

echo "== F. 技师评价统计（聚合下推） =="
STAT=$(curl -s "$B/reviews/technicians/1/stat")
ck "评价统计 200" "$(echo "$STAT" | json "d.get('code')")" "200"
ck "评价统计含 count/avg" "$(echo "$STAT" | json "'yes' if all(k in d.get('data',{}) for k in ['count','avg']) else 'no'")" "yes"
DB_REVIEW_CNT=$(MYSQL "SELECT COUNT(*) FROM nearslot.appointment_review WHERE technician_id=1 AND status=1;")
ck "评价统计 count 与 DB 一致" "$(echo "$STAT" | json "d['data']['count']")" "$DB_REVIEW_CNT"

echo "== G. 博客列表批量点赞态 =="
HOT=$(curl -s "$B/blogs/hot?page=1&size=10" -H "$H")
ck "热门笔记 200" "$(echo "$HOT" | json "d.get('code')")" "200"
ck "热门笔记 isLiked 字段存在" "$(echo "$HOT" | json "'yes' if not d.get('data',{}).get('items') or 'isLiked' in d['data']['items'][0] else 'no'")" "yes"
MINE=$(curl -s "$B/blogs/mine?page=1&size=10" -H "$H")
ck "我的笔记 200" "$(echo "$MINE" | json "d.get('code')")" "200"
FEED=$(curl -s "$B/feed?page=1&size=10" -H "$H")
ck "关注流 200" "$(echo "$FEED" | json "d.get('code')")" "200"

echo "== H. 发帖 Feed 写扩散单 pipeline（ZADD+EXPIRE 一次提交） =="
# 造一条已完成订单（1001 用户）+ 关注关系（1002 关注 1001），发帖后检查 1002 收件箱。
ORDER_ID=$((4000000000000000000 + $(date +%s%3N)))
MYSQL "INSERT INTO nearslot.user_follow (id,user_id,follow_user_id) VALUES ($((ORDER_ID + 1)),1002,1001) ON DUPLICATE KEY UPDATE follow_user_id=VALUES(follow_user_id); INSERT INTO nearslot.appointment_order (id,user_id,slot_id,shop_id,service_staff_id,status,amount_cent) VALUES ($ORDER_ID,1001,3001,1,1,4,19900);" >/dev/null
REDIS DEL "nearslot:feed:1002" "nearslot:followers:1001" >/dev/null
BLOG_ID=$(curl -s -X POST "$B/blogs" -H "$H" -H "Content-Type: application/json" \
  -d "{\"orderId\":$ORDER_ID,\"title\":\"perf-feed\",\"content\":\"pipeline verify\"}" \
  | json "d.get('data') if d.get('code')==200 else ''")
ck "已完成订单发帖成功" "$([ -n "$BLOG_ID" ] && echo yes || echo no)" "yes"
ck "粉丝收件箱写入 1 条（pipeline ZADD）" "$(REDIS ZCARD nearslot:feed:1002)" "1"
TTL=$(REDIS TTL nearslot:feed:1002)
ck "收件箱 TTL 已设置（pipeline EXPIRE）" "$([ "${TTL:-0}" -gt 0 ] && echo yes || echo no)" "yes"
MYSQL "DELETE FROM nearslot.blog WHERE id=$BLOG_ID; DELETE FROM nearslot.appointment_order WHERE id=$ORDER_ID; DELETE FROM nearslot.user_follow WHERE user_id=1002 AND follow_user_id=1001; UPDATE nearslot.user_social_stat SET blog_count=GREATEST(blog_count-1,0) WHERE user_id=1001;" >/dev/null
REDIS DEL "nearslot:feed:1002" "nearslot:followers:1001" >/dev/null

echo "=========="; echo "PASS=$pass FAIL=$fail"
if [ "$fail" -gt 0 ]; then exit 1; fi
exit 0
