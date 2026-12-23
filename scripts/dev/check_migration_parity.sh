#!/usr/bin/env bash
# 迁移双轨一致性校验（BL-DB-01 收尾）。
# 语义：V 迁移（Flyway 事实源）与 sql/archived 存档须同源——
#   允许差异仅「USE nearslot 行」；其余行差异即双轨漂移。另校验 V 编号连续。
set -euo pipefail
cd "$(dirname "$0")/../.." || exit 1

MIG=nearslot-app/src/main/resources/db/migration
fail=0

# 1. V 编号连续性
max=$(ls "$MIG" | grep -oE "^V[0-9]+" | grep -oE "[0-9]+" | sed -E "s/^0*//" | sort -n | tail -1)
i=1
while [ $i -le "$max" ]; do
  vv=$(printf "V%02d" "$i")
  if [ ! -f "$MIG/${vv}__"*.sql ] && [ ! -f "$MIG/${vv}__"*.sql ]; then
    :
  fi
  if ! ls "$MIG" | grep -qE "^${vv}__"; then
    echo "::error::迁移编号空洞：${vv} 缺失"
    fail=1
  fi
  i=$((i+1))
done
if [ "$fail" -eq 0 ]; then echo "V 编号连续 OK（V01..V$(printf '%02d' "$max")）"; fi

# 2. 双轨同源一致性（忽略 USE 行差异）
strip_use() {
  grep -v "^USE nearslot;" "$1" || true
}
for v in "$MIG"/V*.sql; do
  base=$(basename "$v" .sql)
  num=$(echo "$base" | grep -oE "[0-9]+" | head -1 | sed -E "s/^0*//")
  desc=$(echo "$base" | sed -E "s/^V[0-9]{2}__//")
  arch="sql/archived/$(printf "%02d" "$num")_${desc}.sql"
  if [ ! -f "$arch" ]; then
    echo "::error::双轨漂移：$v 无对应存档 $arch"
    fail=1
    continue
  fi
  if ! diff -q <(strip_use "$v") <(strip_use "$arch") >/dev/null; then
    echo "::error::双轨漂移（除 USE 行外）：$v 与 $arch"
    fail=1
  fi
done

# 3. 存档孤儿检查
for a in sql/archived/*.sql; do
  a2=$(basename "$a" .sql)
  num=$(echo "$a2" | grep -oE "^[0-9]+" | sed -E "s/^0*//")
  desc=$(echo "$a2" | sed -E "s/^[0-9]{2}_//")
  if [ ! -f "$MIG/V$(printf "%02d" "$num")__${desc}.sql" ]; then
    echo "::error::双轨漂移：存档 $a 无对应 V 迁移"
    fail=1
  fi
done

if [ "$fail" -ne 0 ]; then
  echo "MIGRATION_PARITY_FAIL"
  exit 1
fi
echo "MIGRATION_PARITY_OK"

