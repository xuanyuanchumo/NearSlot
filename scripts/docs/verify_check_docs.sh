#!/usr/bin/env bash
# BL-PROC-08.3：本脚本自身必须带失败退出语义（E-002 整改范式）——
# 任何一段被 gate 失败即非零退出；MSYS /tmp 不可靠，一律用工作区内临时目录。
cd "D:/Projects/TraeProjects/Studying" || exit 9
echo "=== PY COMPILE ==="
python -m py_compile NearSlot/scripts/docs/check_docs.py || exit 8
echo "=== POSITIVE (real docs) ==="
# repo-root 必须指向 NearSlot（代码仓根）：C7 扫 AGENTS.md/.github/scripts/*.java，
# C8 扫 nearslot-*/src/main/resources —— 指 Studying 会让两侧扫描静默空跑（假门禁）。
python NearSlot/scripts/docs/check_docs.py NearSlot/docs --repo-root NearSlot
POS=$?
echo "POS_EXIT=$POS"
echo "=== NEGATIVE (fixtures, skip C3/C7/C8) ==="
python NearSlot/scripts/docs/check_docs.py NearSlot/tests/fixtures/docs_negative --repo-root NearSlot --skip-c3 --skip-c7 --skip-c8
NEG=$?
echo "NEG_EXIT=$NEG"
if [ "$POS" -eq 0 ] && [ "$NEG" -ne 0 ]; then
  echo "VERIFY_OK"
  exit 0
fi
echo "VERIFY_FAIL"
exit 1
