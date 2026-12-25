#!/usr/bin/env bash
# 推送前自检（AGENTS.md §1/§4 + docs/standards/git.md §2 + git-dev-kb [kb:branch/naming]）
# 只做机器能判定的部分，不重复跑全量测试（CI 负责）。
#
# 检查项：
#  1. 分支名合规：新分支遵循 git-dev-kb 的 <feature|bugfix|hotfix>/<ISSUE>-<slug>
#     或 release/<x.y[.z]>；兼容历史 <type>/<scope>-<desc>（存量分支不破坏）
#  2. 本次推送涉及的所有提交粒度（不只看 HEAD 一条）
#  3. backlog 关联（复用 check-backlog-entry.sh）
#  4. 工作区无未提交改动（防止"我以为提交了"）
#
# 用法：bash scripts/dev/pre-push-check.sh
set -uo pipefail
cd "$(dirname "$0")/../.." || exit 1
fail=0

BRANCH=$(git rev-parse --abbrev-ref HEAD 2>/dev/null || echo "")
if echo "$BRANCH" | grep -qE '^(master|main|develop)$'; then
  echo "[1/4] 分支名 OK（受保护主线）：$BRANCH"
elif echo "$BRANCH" | grep -qE '^(feature|bugfix|hotfix)/[A-Z]+-[0-9]+-[a-z0-9-]{3,40}$'; then
  echo "[1/4] 分支名 OK（git-dev-kb 规范）：$BRANCH"
elif echo "$BRANCH" | grep -qE '^release/[0-9]+(\.[0-9]+){1,2}$'; then
  echo "[1/4] 分支名 OK（git-dev-kb release）：$BRANCH"
elif echo "$BRANCH" | grep -qE '^(feat|fix|docs|refactor|perf|test|chore|ci)/[a-z0-9]+(-[a-z0-9]+)*$'; then
  echo "[1/4] 分支名 OK（历史兼容）：$BRANCH"
else
  echo "[1/4] 分支名不合规：$BRANCH"
  echo "      新建分支应为 feature|bugfix|hotfix/<ISSUE>-<slug>（如 bugfix/NEARSLOT-7-audit-round3-closure）"
  echo "      或 release/<x.y[.z]>；历史 <type>/<scope>-<desc> 仅兼容存量分支"
  fail=1
fi

# 检查本次推送将带上的所有提交（相对 upstream，缺失时回退到最近 10 条）
BASE=$(git rev-parse --abbrev-ref --symbolic-full-name '@{u}' 2>/dev/null || true)
if [ -n "$BASE" ] && git rev-parse --verify "$BASE" >/dev/null 2>&1; then
  RANGE="${BASE}..HEAD"
else
  RANGE="HEAD~10..HEAD"
fi
MAX_MODULES=0
while IFS= read -r sha; do
  [ -z "$sha" ] && continue
  M=$(git show --name-only --pretty=format: "$sha" \
    | grep -oE '^nearslot-[a-z-]+' | sort -u | wc -l | tr -d ' ')
  [ "${M:-0}" -gt "$MAX_MODULES" ] && MAX_MODULES="$M"
done < <(git rev-list "$RANGE" 2>/dev/null || true)
if [ "${MAX_MODULES:-0}" -gt 2 ]; then
  echo "[2/4] 警告：本次推送有提交改动了 $MAX_MODULES 个模块，可能违反「一个提交只做一件事」"
  echo "      如确属同一能力，请在 PR 描述里说明；否则请拆分"
else
  echo "[2/4] 提交粒度 OK（单提交最多涉及 ${MAX_MODULES:-0} 个模块）"
fi

if bash scripts/dev/check-backlog-entry.sh >/dev/null 2>&1; then
  echo "[3/4] backlog 关联 OK"
else
  echo "[3/4] 未关联 backlog 编号（详见 scripts/dev/check-backlog-entry.sh）"
  fail=1
fi

if [ -z "$(git status --porcelain=v1 2>/dev/null)" ]; then
  echo "[4/4] 工作区干净"
else
  echo "[4/4] 存在未提交改动："
  git status --porcelain=v1 | head -5
  fail=1
fi

if [ "$fail" -ne 0 ]; then
  echo ""
  echo "自检未通过。修复后重跑：bash scripts/dev/pre-push-check.sh"
  exit 1
fi
echo ""
echo "自检通过。可直接推送并开 PR（模板见 .github/PULL_REQUEST_TEMPLATE.md）。"
