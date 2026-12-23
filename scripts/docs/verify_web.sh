#!/usr/bin/env bash
# BL-PROC-08.3：失败必须以非零退出（此前失败仍返回 0，属假绿门禁）
cd "D:/Projects/TraeProjects/Studying/NearSlot/nearslot-web" || exit 9
echo "=== vp build ==="
./node_modules/.bin/vp build > ./_b.log 2>&1; BUILD=$?
echo "BUILD_EXIT=$BUILD"
if [ "$BUILD" -ne 0 ]; then echo "WEB_BUILD_FAIL"; exit 1; fi
[ -f dist/index.html ] && echo "dist OK" || { echo "dist MISSING"; exit 1; }
echo "=== toolchain ==="
./node_modules/.bin/vp toolchain 2>&1 | head -20
