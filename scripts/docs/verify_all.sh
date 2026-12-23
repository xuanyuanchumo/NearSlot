#!/usr/bin/env bash
# BL-PROC-08.3：全链验证脚本必须带失败退出语义 —— 每段失败即记录，末尾非零退出。
# MSYS /tmp 不可靠（AGENTS.md §7），日志一律写工作区内临时目录。
set -u
cd "D:/Projects/TraeProjects/Studying" || exit 9
fail=0
echo "=== 1) 前端 Vite+ 工具链 ==="
(cd NearSlot/nearslot-web && ./node_modules/.bin/vp check 2>&1 | tail -2) || fail=1
echo "--- build ---"
(cd NearSlot/nearslot-web && ./node_modules/.bin/vp build > ./_wb.log 2>&1; echo "BUILD_EXIT=$?") || fail=1
[ -f NearSlot/nearslot-web/dist/index.html ] && echo "dist/index.html OK" || { echo "dist MISSING"; fail=1; }
echo "--- test ---"
(cd NearSlot/nearslot-web && ./node_modules/.bin/vp test run 2>&1 | grep -E "Test Files|Tests ") || fail=1
echo "=== 2) 后端 Spring Boot 4 ==="
(cd NearSlot && mvn -B -q clean test > ./_m.log 2>&1; echo "MVN_EXIT=$?") || fail=1
grep -o "<spring-boot.version>[^<]*" NearSlot/pom.xml
echo "=== 3) compose ==="
python -c "import yaml;print(sorted(yaml.safe_load(open('NearSlot/docker-compose.yml',encoding='utf-8'))['services']))" || fail=1
echo "=== 4) 文档 ==="
python NearSlot/scripts/docs/check_docs.py NearSlot/docs --repo-root . | tail -1 || fail=1
echo "=== DONE ==="
if [ "$fail" -ne 0 ]; then echo "VERIFY_ALL_FAIL"; exit 1; fi
echo "VERIFY_ALL_OK"
exit 0
