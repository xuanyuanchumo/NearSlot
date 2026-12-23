#!/usr/bin/env python3
# -*- coding: utf-8 -*-
"""NearSlot 文档确定性检查器（G0 治理门禁七检）。

规则（源：docs/standards/doc.md §3 + research/10 §5 + 继承 PickNear check_docs.py）：
  C1 frontmatter 必填：title/status(draft|current|legacy)/source_of_truth/updated；legacy 需 superseded_by。
  C2 链接可达：正文相对链接目标存在（http/mailto/tel/锚点除外）。
  C3 current 可达：每份 current 文档可从最近的目录 README.md 到达；legacy 不得被 README 链接。
  C4 source_of_truth 存在：路径以仓库根为基准解析（REPO_ROOT / source）。
  C5 source_of_truth 被 Git 跟踪（docs 独立仓库时用 docs_root 作 repo root；无 Git 时降级为警告）。
  C6 superseded_by 路径存在。
  C7 ADR 引用防漂移（BL-PROC-08.1，2026-11-19）：全仓 ADR-\\d+ 引用必须能在 decisions.md
     找到同名标题（「## ADR-xxx」）。扫描范围覆盖文档仓全部 *.md 与主仓库的
     AGENTS.md / .github/ / PR 模板 / scripts/ / *.java 注释 —— 这是第 4 次假门禁
     （ADR-030/031/032 被引用却不存在）的直接反哺，防止「以为补录了其实被覆盖」。
  C8 配置消费方防死接线（BL-PROC-08.2，2026-11-19）：主仓库 application*.yaml 中
     nearslot.* 配置键必须有生产代码消费方 —— @ConfigurationProperties 前缀、
     @Value、@Scheduled(fixedDelayString/initialDelayString)、@ConditionalOnProperty
     任一命中即通过，否则失败（预审发现过「配置写了但没人读」的死接线）。

判据：C1-C4/C6/C7/C8 任一失败 -> 非零退出码；C5 在无 Git 仓库时跳过；docs 有独立 .git 时以 docs_root 为 C5 仓库根。
用法：python check_docs.py <docs根目录> [--repo-root <仓库根>] [--skip-c3] [--skip-c7] [--skip-c8]
  （--skip-c7/--skip-c8 供负向用例单元测试隔离场景；正式门禁恒开。）
"""
from __future__ import annotations

import argparse
import re
import subprocess
import sys
from pathlib import Path
from urllib.parse import unquote

ALLOWED = {"draft", "current", "legacy"}
LINK_RE = re.compile(r"(?<!!)\[[^\]]+\]\(([^)]+)\)")
IGNORED = ("http://", "https://", "mailto:", "tel:")


def read_fm(path: Path):
    lines = path.read_text(encoding="utf-8").splitlines()
    if not lines or lines[0].strip() != "---":
        return None
    data: dict = {}
    active = None
    for line in lines[1:]:
        if line.strip() == "---":
            break
        if line.startswith("  - "):
            if active is not None:
                vals = data.setdefault(active, [])
                if isinstance(vals, list):
                    vals.append(line[4:].strip().strip("\"'"))
            continue
        if ":" not in line:
            continue
        key, raw = line.split(":", 1)
        key = key.strip()
        value = raw.strip().strip("\"'")
        active = None
        if value:
            if value.startswith("[") and value.endswith("]"):
                inner = value[1:-1].strip()
                data[key] = [v.strip().strip("\"'") for v in inner.split(",") if v.strip()] if inner else []
            else:
                data[key] = value
        else:
            data[key] = []
            active = key
    return data


def as_paths(v) -> list:
    if isinstance(v, list):
        return [str(i) for i in v if str(i).strip()]
    if isinstance(v, str) and v.strip():
        return [v.strip()]
    return []


def rel_of(path: Path, root: Path):
    try:
        return path.relative_to(root)
    except ValueError:
        return path


def link_targets(path: Path) -> set:
    out = set()
    for raw in LINK_RE.findall(path.read_text(encoding="utf-8")):
        link = raw.strip()
        if link.startswith("<") and link.endswith(">"):
            link = link[1:-1]
        link = unquote(link).split("#", 1)[0].strip()
        if not link or link.startswith(IGNORED):
            continue
        out.add((path.parent / link).resolve())
    return out


def module_readme(path: Path, docs_root: Path):
    for parent in (path.parent, *path.parent.parents):
        if parent == docs_root.parent:
            break
        cand = parent / "README.md"
        if cand.exists() and cand.resolve() != path.resolve():
            return cand
    return None


def git_tracked(path: Path, repo_root: Path):
    try:
        rel = path.relative_to(repo_root).as_posix()
    except ValueError:
        # 事实源不在该仓库工作树内（例如 docs 独立仓库里指向主仓库源码）：
        # 用绝对路径询问 git；git 会将其判为未跟踪，避免 relative_to 抛异常。
        rel = str(path)
    r = subprocess.run(["git", "ls-files", "--error-unmatch", "--", rel],
                       cwd=repo_root, stdout=subprocess.DEVNULL, stderr=subprocess.DEVNULL)
    return r.returncode == 0


def defined_adrs(decisions: Path) -> set:
    """decisions.md 中实际存在的 ADR 编号（「## ADR-xxx」标题）。"""
    if not decisions.exists():
        return set()
    text = decisions.read_text(encoding="utf-8")
    return set(re.findall(r"^#{1,4}\s+ADR-(\d{3})\b", text, re.MULTILINE))


def iter_code_refs(repo_root: Path):
    """主仓库侧可能引用 ADR 的文本流（AGENTS/PR 模板/CI/脚本/Java 注释）。"""
    candidates = [repo_root / "AGENTS.md"]
    gh = repo_root / ".github"
    if gh.exists():
        candidates.extend(p for p in gh.rglob("*") if p.is_file())
    scripts = repo_root / "scripts"
    if scripts.exists():
        candidates.extend(p for p in scripts.rglob("*.sh"))
    candidates.extend(repo_root.glob("*.java"))
    for p in candidates:
        if p.is_file():
            try:
                yield p, p.read_text(encoding="utf-8")
            except (OSError, UnicodeDecodeError):
                continue
    # Java 注释里的 ADR 引用（src/main 与 src/test 全量扫描，排除 target/）
    for base in ("nearslot-app", "nearslot-common", "nearslot-framework",
                 "nearslot-module-agent", "nearslot-module-appointment",
                 "nearslot-module-auth", "nearslot-module-content",
                 "nearslot-module-order", "nearslot-module-shop", "nearslot-web"):
        root = repo_root / base
        if not root.exists():
            continue
        for p in root.rglob("*.java"):
            if "target" in p.parts:
                continue
            try:
                yield p, p.read_text(encoding="utf-8")
            except (OSError, UnicodeDecodeError):
                continue


def check_adr_refs(docs_root: Path, repo_root: Path, defined: set) -> list:
    """C7：全仓 ADR 引用必须在 decisions.md 有同名章节。

    扫描：文档仓全部 *.md + 主仓库 AGENTS.md/.github/scripts/*.sh/*.java。
    decisions.md 自身的正文引用（非标题）同样纳入，保证「引用但不定义」也报错。
    """
    errors: list = []
    decisions = docs_root / "architecture" / "decisions.md"
    targets: list = []
    for p in docs_root.rglob("*.md"):
        targets.append((rel_of(p, repo_root), p.read_text(encoding="utf-8")))
    targets.extend(iter_code_refs(repo_root))
    adr_re = re.compile(r"ADR-(\d{3})\b")
    for rel, text in targets:
        for num in set(adr_re.findall(text)):
            if num not in defined:
                errors.append(f"{rel_of_path(rel)}: C7 引用了未定义的 ADR-{num}（decisions.md 无同名标题）")
    return errors


def rel_of_path(rel):
    """rel 可能是 Path 或纯字符串（iter_code_refs 的绝对路径），统一成显示形式。"""
    return rel


# ---------------------------------------------------------------------------
# C8：配置消费方防死接线（BL-PROC-08.2）
# ---------------------------------------------------------------------------

YAMLConsumer_FILES = ("application.yaml", "application-dev.yaml", "application-verify.yaml",
                      "application-prod.yaml", "application-test.yaml")


def iter_main_yamls(repo_root: Path):
    """主仓库各模块 src/main/resources 下的 application*.yaml。"""
    for base in repo_root.iterdir():
        res = base / "src" / "main" / "resources"
        if base.is_dir() and res.exists():
            for name in YAMLConsumer_FILES:
                p = res / name
                if p.exists():
                    yield p


def iter_main_java(repo_root: Path):
    """生产代码（src/main/**/*.java），排除 target/。"""
    for base in repo_root.iterdir():
        src = base / "src" / "main" / "java"
        if not (base.is_dir() and src.exists()):
            continue
        for p in src.rglob("*.java"):
            yield p


def yaml_nearslot_keys(text: str):
    """用 PyYAML 解析出 nearslot.* 全部键路径（叶子与中间节点都返回）。"""
    import yaml  # PyYAML：G0 环境已验证可用
    try:
        data = yaml.safe_load(text)
    except Exception as exc:  # 解析失败属 C8 硬错误（配置本身坏了）
        raise SystemExit(f"C8 前置失败：application YAML 解析错误：{exc}")
    keys = set()
    def walk(node, prefix):
        if isinstance(node, dict):
            for k, v in node.items():
                path = f"{prefix}.{k}" if prefix else str(k)
                keys.add(path)
                walk(v, path)
    walk(data or {}, "")
    return {k[9:] for k in keys if k.startswith("nearslot.")}


def java_consumers(repo_root: Path):
    """生产代码中出现的 @ConfigurationProperties 前缀 / nearslot.* 字符串字面量。"""
    prefixes: set = set()
    literals: set = set()
    prop_re = re.compile(r"@ConfigurationProperties\s*\(([^)]*)\)")
    for p in iter_main_java(repo_root):
        try:
            text = p.read_text(encoding="utf-8")
        except (OSError, UnicodeDecodeError):
            continue
        for m in prop_re.finditer(text):
            pm = re.search(r'prefix\s*=\s*"([^"]+)"', m.group(1))
            if pm:
                prefixes.add(pm.group(1))
        for lm in re.findall(r'"(nearslot\.[A-Za-z0-9._\-]+)"', text):
            literals.add(lm)
        # 注解外直接写 nearslot.xxx 的 Java 标识符（如 @ConditionalOnProperty 值缺引号的变体）
        for lm in re.findall(r"(?<![\w.])nearslot\.[a-z][A-Za-z0-9._\-]*", text):
            literals.add(lm)
    return prefixes, literals


def key_matches(key: str, prefixes: set, literals: set) -> bool:
    """键被某前缀（含层级路径）覆盖，或作为完整字面量出现。

    key 已剥去 "nearslot." 前缀（yaml_nearslot_keys 返回形态），比较时逐层还原：
    key="appointment.hold-minutes" 依次尝试 nearslot.appointment / nearslot.appointment.hold-minutes。
    """
    parts = key.split(".")
    for i in range(1, len(parts) + 1):
        p = "nearslot." + ".".join(parts[:i])
        if p in prefixes or p in literals:
            return True
    # 字面量带属性名后缀（如 nearslot.appointment.hold-scan-interval-ms 对应前缀字面量 nearslot.appointment）
    full = "nearslot." + key
    for lit in literals:
        if lit.startswith("nearslot.") and (full.startswith(lit + ".") or full == lit):
            return True
    # 父节点：任一消费方落在它下面（如 nearslot.admin 被 nearslot.admin.token 消费）即视为已消费
    for c in prefixes | literals:
        if c.startswith(full + "."):
            return True
    return False


def check_config_consumers(repo_root: Path) -> list:
    """C8 主检查：yaml nearslot.* 键必须有生产代码消费方。"""
    errors: list = []
    prefixes, literals = java_consumers(repo_root)
    for p in iter_main_yamls(repo_root):
        keys = yaml_nearslot_keys(p.read_text(encoding="utf-8"))
        for key in sorted(keys):
            if not key_matches(key, prefixes, literals):
                errors.append(f"{rel_of(p, repo_root)}: C8 配置键 nearslot.{key} 无生产代码消费方（死接线）")
    return errors


def main():
    ap = argparse.ArgumentParser(description="NearSlot 文档八检")
    ap.add_argument("docs_root", type=Path, nargs="?", default=None)
    ap.add_argument("--repo-root", type=Path, default=None)
    ap.add_argument("--skip-c3", action="store_true")
    ap.add_argument("--skip-c7", action="store_true")
    ap.add_argument("--skip-c8", action="store_true")
    ap.add_argument("--config-only", action="store_true",
                    help="只跑 C8 配置消费方检查（供代码仓 CI 使用：docs 独立仓库不在 CI 工作树内）")
    args = ap.parse_args()
    if args.config_only:
        repo_root = (args.repo_root or Path.cwd()).resolve()
        errs = check_config_consumers(repo_root)
        if errs:
            print(f"C8 配置消费方检查失败：{len(errs)} 项")
            for e in errs[:300]:
                print("  - " + e)
            return 1
        print(f"C8 配置消费方检查通过：nearslot.* 配置键均有生产代码消费方")
        return 0
    if args.docs_root is None:
        ap.error("需要 docs_root（除非使用 --config-only）")
        return 2
    docs_root = args.docs_root.resolve()
    repo_root = (args.repo_root or docs_root.parent).resolve()
    has_git = (repo_root / ".git").exists()

    # C5 专用仓库根：docs 独立 Git 仓库场景下，事实源属于 docs 仓库而非
    # --repo-root 指定的主仓库（主仓库通常忽略 docs/），必须以 docs_root 为准。
    # docs_root 无独立 .git 时沿用 repo_root，保持 --repo-root 旧用法兼容。
    docs_has_git = (docs_root / ".git").exists()
    c5_repo_root = docs_root if docs_has_git else repo_root
    c5_has_git = docs_has_git or has_git

    md_files = sorted(docs_root.rglob("*.md"))
    errors: list = []
    current_docs: list = []
    legacy_docs: list = []
    indexes = sorted(docs_root.rglob("README.md"))

    for path in md_files:
        fm = read_fm(path)
        try:
            rel = path.relative_to(repo_root)
        except ValueError:
            rel = path
        if fm is None:
            if path.name != "README.md":
                errors.append(f"{rel}: C1 缺 frontmatter")
            continue
        status = str(fm.get("status", "")).strip()
        if status not in ALLOWED:
            errors.append(f"{rel}: C1 status 非法 {status}")
        elif status == "current":
            current_docs.append(path)
        elif status == "legacy":
            legacy_docs.append(path)
            if not as_paths(fm.get("superseded_by")):
                errors.append(f"{rel}: C1 legacy 缺 superseded_by")
        for field in ("title", "source_of_truth", "updated"):
            if not fm.get(field):
                errors.append(f"{rel}: C1 缺字段 {field}")
        # NearSlot 约定：source_of_truth / superseded_by 以「本文件所在目录」为基准解析
        for src in as_paths(fm.get("source_of_truth")):
            sp = (path.parent / src).resolve()
            if not sp.exists():
                errors.append(f"{rel}: C4 事实源不存在 {src}")
            elif c5_has_git and not git_tracked(sp, c5_repo_root):
                errors.append(f"{rel}: C5 事实源未被 Git 跟踪 {src}")
        for rep in as_paths(fm.get("superseded_by")):
            if not (path.parent / rep).resolve().exists():
                errors.append(f"{rel}: C6 superseded_by 不存在 {rep}")

    for path in sorted(set(indexes + current_docs)):
        for raw in LINK_RE.findall(path.read_text(encoding="utf-8")):
            link = raw.strip().split("#", 1)[0].strip()
            if not link or link.startswith(IGNORED):
                continue
            if not (path.parent / link).resolve().exists():
                errors.append(f"{rel_of(path, repo_root)}: C2 坏链接 {raw}")

    if not args.skip_c3:
        for path in current_docs:
            if path.name == "README.md":
                continue  # 索引文件本身即入口，无需被链接
            readme = module_readme(path, docs_root)
            if readme is None or path.resolve() not in link_targets(readme):
                errors.append(f"{rel_of(path, repo_root)}: C3 current 不可达")
        for path in legacy_docs:
            readme = module_readme(path, docs_root)
            if readme is not None and path.resolve() in link_targets(readme):
                errors.append(f"{rel_of(path, repo_root)}: C3 legacy 被索引链接")

    if not args.skip_c7:
        defined = defined_adrs(docs_root / "architecture" / "decisions.md")
        errors.extend(check_adr_refs(docs_root, repo_root, defined))

    if not args.skip_c8:
        errors.extend(check_config_consumers(repo_root))

    if errors:
        print(f"文档检查失败：{len(errors)} 项")
        for e in errors[:300]:
            print("  - " + e)
        return 1
    print(f"文档检查通过：{len(md_files)} 文档 / {len(indexes)} 索引 / {len(current_docs)} current / "
          f"{len(legacy_docs)} legacy / ADR 定义 {len(defined) if not args.skip_c7 else '未检查'} / "
          f"C8 配置键已核对{'（跳过）' if args.skip_c8 else ''}")
    return 0


if __name__ == "__main__":
    sys.exit(main())
