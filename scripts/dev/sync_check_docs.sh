#!/usr/bin/env bash
# 同步 check_docs.py 到文档仓（BL-PROC-06）。
#
# 用法：bash scripts/dev/sync_check_docs.sh
# 前置：当前目录为代码仓根（NearSlot/），文档仓位于 ./docs（独立 git 仓）。
# 产出：docs/scripts/check_docs.py（首行带 SYNC-SHA 注释 = 除首行外全文的 SHA-256）。
#
# 文档仓 CI（docs/.github/workflows/docs-gate.yml）用同一算法校验 SYNC-SHA：
# 两侧版本漂移时文档仓 CI 红，提示重跑本脚本并同批提交（git.md §3）。
set -euo pipefail
cd "$(dirname "$0")/../.." || exit 1

SRC=scripts/docs/check_docs.py
DST=docs/scripts/check_docs.py
[ -f "$SRC" ] || { echo "源文件不存在：$SRC"; exit 1; }
[ -d docs/.git ] || { echo "docs/ 不是独立 git 仓库"; exit 1; }

SHA=$(python - <<'PY'
import hashlib, io
body = io.open('scripts/docs/check_docs.py', encoding='utf-8').read()
lines = body.splitlines()
if lines and lines[0].startswith('# SYNC-SHA:'):
    body = chr(10).join(lines[1:])
print(hashlib.sha256(body.encode('utf-8')).hexdigest())
PY
)

mkdir -p docs/scripts
{
  echo "# SYNC-SHA: $SHA"
  cat "$SRC"
} > "$DST"
echo "已同步 $SRC -> $DST"
echo "SYNC-SHA: $SHA"
