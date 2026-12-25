#!/usr/bin/env bash
# C-SEC-01 密钥扫描（G3/G5；pre-commit + CI）
#
# 规则：
#  1. 优先用 gitleaks（专业熵/规则扫描）；
#  2. 无 gitleaks 时用受限正则兜底，仅扫配置文件 + 工作区源码，排除历史 worktree、
#     node_modules、target、dist、.env.example、测试夹具与 CI 临时测试口令；
#  3. 不匹配 Java/TS 代码中的局部变量赋值（如 String token = ...），避免假阳性淹没真告警。
cd "$(dirname "$0")/../.." || exit 9

EXCLUDES=(--exclude-dir=.git --exclude-dir=.agents --exclude-dir=target
  --exclude-dir=node_modules --exclude-dir=dist --exclude-dir=_e2e_tmp
  --exclude-dir=_perf_tmp --exclude-dir=__pycache__ --exclude='.env.example')

if command -v gitleaks >/dev/null 2>&1; then
  gitleaks detect --no-git --redact && exit 0 || exit 1
fi
echo "gitleaks 未安装，使用受限正则兜底扫描"

# 真实密钥形态：PEM 私钥块、云厂商 AK、平台 token（github/gh/oauth）、已知高熵赋值
PATTERN='(-----BEGIN [A-Z ]*PRIVATE KEY-----|gh[pousr]_[A-Za-z0-9]{20,}|AKIA[0-9A-Z]{16}|sk-[A-Za-z0-9_-]{24,}|(password|secret|api[_-]?key)[[:space:]]*[:=][[:space:]]*[^$#[:space:]]{16,})'
MATCH=$(grep -rniE "$PATTERN" \
  --include='*.yml' --include='*.yaml' --include='*.properties' --include='*.json' \
  --include='*.sh' --include='*.env' \
  "${EXCLUDES[@]}" . \
  | grep -vE '(\$\{|ci-(mysql|redis|rabbit|root)-pass|ci-jwt-secret|dev-(jwt|pay|redis|rabbit|pass)|nearslot-dev-123|{{|example|placeholder|127\.0\.0\.1)' || true)
if [ -n "$MATCH" ]; then
  echo "疑似明文密钥："
  echo "$MATCH"
  exit 1
fi
echo "密钥基础扫描通过"
