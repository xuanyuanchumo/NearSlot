#!/usr/bin/env python3
# -*- coding: utf-8 -*-
"""check_docs.py 单元测试（G0 V-1 证据）：C1/C2/C3/C4 与端到端退出码 + C7/C8 负向用例。"""
import subprocess
import sys
import tempfile
from pathlib import Path

HERE = Path(__file__).resolve().parent
sys.path.insert(0, str(HERE))
import check_docs as cd

REPO = HERE.parents[2]

def run(tmp: Path, *extra):
    return subprocess.run(
        [sys.executable, str(HERE / "check_docs.py"), str(tmp), "--repo-root", str(REPO), *extra],
        capture_output=True, text=True, encoding="utf-8")

def write(tmp, name, body):
    p = tmp / name
    p.write_text(body, encoding="utf-8")
    return p

def main():
    with tempfile.TemporaryDirectory() as td:
        tmp = Path(td)
        # 基线：合法文档 -> 通过
        write(tmp, "README.md", "---\ntitle: R\nstatus: current\nsource_of_truth: [README.md]\nupdated: 2026-11-16\n---\n\n# R\n")
        assert run(tmp).returncode == 0, "合法文档应通过"
        # C1: 缺 frontmatter
        write(tmp, "c1.md", "# 无 frontmatter\n")
        r = run(tmp, "--skip-c3"); assert r.returncode != 0 and "C1" in r.stdout, "C1 应触发"
        (tmp / "c1.md").unlink()
        # C2: 坏链接
        write(tmp, "c2.md", "---\ntitle: C2\nstatus: current\nsource_of_truth: [c2.md]\nupdated: 2026-11-16\n---\n\n[坏](./nope.md)\n")
        r = run(tmp, "--skip-c3"); assert r.returncode != 0 and "C2" in r.stdout, "C2 应触发"
        (tmp / "c2.md").unlink()
        # C4: 假事实源
        write(tmp, "c4.md", "---\ntitle: C4\nstatus: current\nsource_of_truth: [nope-source.md]\nupdated: 2026-11-16\n---\n\n# C4\n")
        r = run(tmp, "--skip-c3"); assert r.returncode != 0 and "C4" in r.stdout, "C4 应触发"
        (tmp / "c4.md").unlink()
        # C3: current 未被索引链接
        write(tmp, "c3.md", "---\ntitle: C3\nstatus: current\nsource_of_truth: [c3.md]\nupdated: 2026-11-16\n---\n\n# C3\n")
        r = run(tmp); assert r.returncode != 0 and "C3" in r.stdout, "C3 应触发"

        # ---- C7 负向：ADR-999 被引用但 decisions.md 无同名标题 ----
        (tmp / "architecture").mkdir(exist_ok=True)
        write(tmp / "architecture", "decisions.md",
              "---\ntitle: ADR\nstatus: current\nsource_of_truth: [decisions.md]\nupdated: 2026-11-19\n---\n\n# ADR\n\n## ADR-001 采用模块化单体\n\n正文。\n")
        write(tmp, "c7.md", "---\ntitle: C7\nstatus: current\nsource_of_truth: [c7.md]\nupdated: 2026-11-19\n---\n\n依据 ADR-999。\n")
        r = run(tmp, "--skip-c3")
        assert r.returncode != 0 and "C7" in r.stdout and "ADR-999" in r.stdout, "C7 应拦截未定义 ADR 引用"
        (tmp / "c7.md").unlink()
        # C7 正向：引用已定义的 ADR-001 -> 不报 C7
        write(tmp, "c7ok.md", "---\ntitle: C7ok\nstatus: current\nsource_of_truth: [c7ok.md]\nupdated: 2026-11-19\n---\n\n依据 ADR-001。\n")
        r = run(tmp, "--skip-c3", "--skip-c8")
        assert r.returncode == 0, "C7 正向引用不应拦截：" + r.stdout
        (tmp / "c7ok.md").unlink()
        # C7 --skip 开关有效（负向不再拦截）
        write(tmp, "c7skip.md", "---\ntitle: C7skip\nstatus: current\nsource_of_truth: [c7skip.md]\nupdated: 2026-11-19\n---\n\n依据 ADR-777。\n")
        r = run(tmp, "--skip-c3", "--skip-c7", "--skip-c8")
        assert r.returncode == 0 and "C7" not in r.stdout, "--skip-c7 应生效"

    print("C7 ADR 引用负向用例通过：未定义引用被拦截 / 已定义引用放行 / skip 开关有效")

    # ---- C8：配置消费方（合成迷你仓库，PyYAML 必须可用）----
    import yaml  # noqa: F401  直接失败比静默跳过更诚实
    with tempfile.TemporaryDirectory() as td:
        mini = Path(td)
        app = mini / "nearslot-app" / "src" / "main" / "resources"
        app.mkdir(parents=True)
        cfg = app / "application.yaml"
        cfg.write_text(
            "nearslot:\n"
            "  agent:\n"
            "    max-tool-rounds: 5\n"
            "  dead-key: 1\n", encoding="utf-8")
        src = mini / "nearslot-module-agent" / "src" / "main" / "java" / "org" / "nearslot" / "agent"
        src.mkdir(parents=True)
        (src / "AgentProperties.java").write_text(
            "package org.nearslot.agent;\n"
            "@ConfigurationProperties(prefix = \"nearslot.agent\")\n"
            "public class AgentProperties {}\n", encoding="utf-8")
        errs = cd.check_config_consumers(mini)
        assert any("nearslot.agent" not in e for e in errs) or not errs, "正常键不应报错"
        assert any("nearslot.dead-key" in e for e in errs), "C8 应拦截死接线键：" + repr(errs)
        # 前缀覆盖（中间节点键）与父节点（叶子有消费方）不报错
        assert not any("nearslot.agent.max-tool-rounds" in e for e in errs), "有前缀消费方的键不应报错"
        # 正向：删掉死键后全绿
        cfg.write_text("nearslot:\n  agent:\n    max-tool-rounds: 5\n", encoding="utf-8")
        assert cd.check_config_consumers(mini) == [], "无死键时应全绿"

    print("C8 配置消费方负向用例通过：死接线被拦截 / 前缀与父节点放行 / 无死键全绿")

    print("check_docs 单元测试通过：C1/C2/C3/C4/C7/C8 负向用例均被正确拦截")

if __name__ == "__main__":
    main()
