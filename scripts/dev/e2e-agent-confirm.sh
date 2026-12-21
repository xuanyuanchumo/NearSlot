#!/usr/bin/env bash
# BL-AI-03 真实中间件验证：AI 助手二次确认的「拒绝语义」与「令牌原子消费」
# 用法：bash scripts/dev/e2e-agent-confirm.sh [base_url]
# 依赖：真实运行的后端（容器化 verify 或本地 verify），真实 MySQL/Redis。
set -uo pipefail
B="${1:-http://localhost:48081}"
fail=0
ok() { echo "  [PASS] $1"; }
bad() { echo "  [FAIL] $1" >&2; fail=1; }

echo "=== 0) 登录消费者账号 ==="
AT=$(curl -s -X POST "$B/api/v1/auth/login" -H "Content-Type: application/json" \
  -d '{"phone":"13800138000","password":"pass12345"}' | python -c "import sys,json;print(json.load(sys.stdin)['data']['accessToken'])" 2>/dev/null)
if [ -z "$AT" ]; then echo "  [FAIL] 登录失败，后端不可用：$B" >&2; exit 1; fi
ok "登录成功"

echo "=== 1) /agent/chat 取消类指令 -> confirm 事件（含 confirmId）==="
CHAT=$(curl -s -N -X POST "$B/api/v1/agent/chat" -H "Content-Type: application/json" \
  -H "authorization: Bearer $AT" -d '{"message":"我要取消预约"}' --max-time 20)
CID=$(echo "$CHAT" | python -c "
import sys,re,json
for line in sys.stdin:
    if line.startswith('data: '):
        try: d=json.loads(line[6:])
        except Exception: continue
        if d.get('type')=='confirm': print(d.get('confirmId','')); break
" 2>/dev/null)
if [ -n "$CID" ]; then ok "拿到 confirmId=$CID"; else bad "未收到 confirm 事件: $(echo "$CHAT" | head -c 200)"; exit 1; fi

echo "=== 2) 拒绝：approved=false -> executed=false，令牌作废且不执行 ==="
R=$(curl -s -X POST "$B/api/v1/agent/confirm" -H "Content-Type: application/json" \
  -H "authorization: Bearer $AT" -d "{\"confirmId\":\"$CID\",\"approved\":false,\"reason\":\"用户拒绝执行\"}")
echo "  resp: $R"
EX=$(echo "$R" | python -c "import sys,json;d=json.load(sys.stdin);print(d.get('data',{}).get('executed'))" 2>/dev/null)
AP=$(echo "$R" | python -c "import sys,json;d=json.load(sys.stdin);print(d.get('data',{}).get('approved'))" 2>/dev/null)
if [ "$EX" = "False" ] && [ "$AP" = "False" ]; then ok "拒绝语义生效：executed=False approved=False"; else bad "拒绝语义错误: executed=$EX approved=$AP"; fi

echo "=== 3) 拒绝后同一令牌不可再用（一次性）==="
R2=$(curl -s -X POST "$B/api/v1/agent/confirm" -H "Content-Type: application/json" \
  -H "authorization: Bearer $AT" -d "{\"confirmId\":\"$CID\",\"approved\":true}")
C2=$(echo "$R2" | python -c "import sys,json;print(json.load(sys.stdin).get('code'))" 2>/dev/null)
if [ "$C2" != "200" ]; then ok "令牌已作废，复用被拒 code=$C2"; else bad "令牌复用仍成功: $R2"; fi

echo "=== 4) 批准：approved=true -> executed=true 且返回 steps ==="
CHAT2=$(curl -s -N -X POST "$B/api/v1/agent/chat" -H "Content-Type: application/json" \
  -H "authorization: Bearer $AT" -d '{"message":"我要取消预约"}' --max-time 20)
CID2=$(echo "$CHAT2" | python -c "
import sys,json
for line in sys.stdin:
    if line.startswith('data: '):
        try: d=json.loads(line[6:])
        except Exception: continue
        if d.get('type')=='confirm': print(d.get('confirmId','')); break
" 2>/dev/null)
R3=$(curl -s -X POST "$B/api/v1/agent/confirm" -H "Content-Type: application/json" \
  -H "authorization: Bearer $AT" -d "{\"confirmId\":\"$CID2\",\"approved\":true,\"reason\":\"用户确认执行\"}")
echo "  resp: $R3"
EX3=$(echo "$R3" | python -c "import sys,json;d=json.load(sys.stdin);print(d.get('data',{}).get('executed'))" 2>/dev/null)
if [ "$EX3" = "True" ]; then ok "批准语义生效：executed=True"; else bad "批准语义错误: $R3"; fi

echo "=== 5) 并发消费同一令牌：只有一个成功（Lua 原子）==="
CHAT3=$(curl -s -N -X POST "$B/api/v1/agent/chat" -H "Content-Type: application/json" \
  -H "authorization: Bearer $AT" -d '{"message":"我要取消预约"}' --max-time 20)
CID3=$(echo "$CHAT3" | python -c "
import sys,json
for line in sys.stdin:
    if line.startswith('data: '):
        try: d=json.loads(line[6:])
        except Exception: continue
        if d.get('type')=='confirm': print(d.get('confirmId','')); break
" 2>/dev/null)
# 注意：MSYS 的 /tmp 对 Windows 原生 curl.exe 不可识别（AGENTS.md §7），
# 必须用工作区内的目录存放并发响应文件；且 Windows 原生 python 不认 `/d/...`
# 形式的 MSYS 路径，用 cygpath -m 转成 `D:/...` 混合路径（两端都能识别）。
TMPDIR="$(cygpath -m "$(pwd)")/_e2e_agent_confirm_tmp"
rm -rf "$TMPDIR"; mkdir -p "$TMPDIR"
for i in 1 2 3 4 5; do
  curl -s -X POST "$B/api/v1/agent/confirm" -H "Content-Type: application/json" \
    -H "authorization: Bearer $AT" -d "{\"confirmId\":\"$CID3\",\"approved\":true}" > "$TMPDIR/r$i.json" &
done
wait
OKS=0
for i in 1 2 3 4 5; do
  EXI=$(python -c "import json;d=json.load(open('$TMPDIR/r$i.json'));print(d.get('data',{}).get('executed'))" 2>/dev/null)
  [ "$EXI" = "True" ] && OKS=$((OKS+1))
done
rm -rf "$TMPDIR"
if [ "$OKS" = "1" ]; then ok "5 并发只有 1 个 executed=true（其余被拒）"; else bad "并发消费异常：成功数=$OKS（应为 1）"; fi

echo "=== 6) 未登录 -> 401 ==="
C6=$(curl -s -o /dev/null -w '%{http_code}' -X POST "$B/api/v1/agent/confirm" -H "Content-Type: application/json" -d "{\"confirmId\":\"$CID3\",\"approved\":true}")
if [ "$C6" = "401" ]; then ok "未登录返回 401"; else bad "未登录返回 $C6"; fi

if [ "$fail" -ne 0 ]; then echo "AGENT_CONFIRM_E2E_FAIL" >&2; exit 1; fi
echo "AGENT_CONFIRM_E2E_OK"
exit 0
