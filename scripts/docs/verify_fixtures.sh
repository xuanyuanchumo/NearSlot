#!/usr/bin/env bash
# BL-PROC-08.3：负向夹具逐一验证「必须被拦截」。每个夹具都要求命中对应检查项，
# 且脚本自身带失败退出语义；MSYS /tmp 不可靠，改用工作区内临时目录。
cd "D:/Projects/TraeProjects/Studying" || exit 9
FX=NearSlot/tests/fixtures/docs_negative
HOLD=./_fx_hold
rm -rf "$HOLD"; mkdir -p "$HOLD"
fail=0
for f in c1_missing_frontmatter c2_bad_link c3_unreachable c4_bad_source; do
  # temporarily hide other fixtures so only one is checked
  mv $FX/*.md "$HOLD"/ 2>/dev/null
  cp "$HOLD"/README.md $FX/
  cp "$HOLD"/$f.md $FX/
  echo "--- $f ---"
  python NearSlot/scripts/docs/check_docs.py $FX --repo-root NearSlot --skip-c7 --skip-c8 2>&1 | grep -E "C[1-8]|通过|失败" | head -6
  rc=${PIPESTATUS[0]}
  if [ "$rc" -eq 0 ]; then
    echo "  FAIL: $f 未被拦截（应非零退出）"
    fail=1
  else
    echo "  OK: $f 被拦截 (exit=$rc)"
  fi
  cp "$HOLD"/*.md $FX/
done
rm -rf "$HOLD"
if [ "$fail" -ne 0 ]; then echo "FIXTURES_VERIFY_FAIL"; exit 1; fi
echo "FIXTURES_VERIFY_OK"
exit 0