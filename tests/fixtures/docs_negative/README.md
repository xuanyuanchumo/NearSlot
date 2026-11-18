---
title: 负向夹具索引
status: current
source_of_truth:
  - README.md
updated: 2026-11-19
---

# 文档检查负向夹具

每个夹具专门触发 check_docs.py 的一项检查，用于 verify_fixtures.sh 的负向验证：
- c1_missing_frontmatter.md → C1
- c2_bad_link.md → C2
- c3_unreachable.md → C3
- c4_bad_source.md → C4
