"""【模块职责】逐目录重算可读性约束，剥离自报汇总与缺文件时的表面成功。
【上游入口与下游输出】GV-04 使用两份单测原文、两份明细和当前源码；返回独立复核数据。
【线程模型与不变量】工具只调用本项目受信的固定分析器，不从外部回执加载脚本或命令。
【安全修改指南（供人类与轻量 AI 阅读）】保持按文件核对十三个 AST 指标；拒绝子集、真值混淆与跳测。
"""
from importlib.metadata import distribution, version
from importlib.util import find_spec
from pathlib import Path
import os
import re
import subprocess
import sys

from zenith_cold_audit import claim, same
from zenith_cold_inputs import checked_file, digest, require


TRUSTED = Path(__file__).resolve().parent
BOOT = (
    "import os,runpy,sys; s,*deps=sys.argv[1:]; sys.path.extend(deps); "
    "sys.path.insert(0,os.path.dirname(s)); sys.argv=[s]; runpy.run_path(s,run_name='__main__')"
)
LINT_PATH = "tools/readability_lint.py"
UNIT_PATH = "tools/test_readability_lint.py"
PARSERS = ("tree-sitter", "tree-sitter-java", "tree-sitter-c-sharp", "tree-sitter-javascript", "tree-sitter-cpp")
LINT_FILES = tuple(f"{side}-{part}" for side in ("server", "client") for part in ("lint.json", "units.log"))


def tests(text):
    pattern = r"^\.{8}\n-{70}\nRan 8 tests in [0-9]+\.[0-9]+s\n\nOK\n$"
    require(re.fullmatch(pattern, text), "different unit run or skipped tests")
    return 8


def versions():
    parsers = {name: version(name) for name in PARSERS}
    return {"python": ".".join(map(str, sys.version_info[:3])), "parsers": parsers}


def lint_body(path):
    text = path.read_text(encoding="utf-8")
    body, count = re.subn(r'^BASE = "[0-9a-f]{40}"$', 'BASE = "pinned-repository-base"', text, flags=re.MULTILINE)
    require(count == 1, "lint baseline pin missing")
    return body


def checked_tools(root):
    tool = checked_file(root, LINT_PATH)
    unit = checked_file(root, UNIT_PATH)
    trusted_tool = checked_file(TRUSTED, Path(LINT_PATH).name)
    trusted_unit = checked_file(TRUSTED, Path(UNIT_PATH).name)
    require(lint_body(tool) == lint_body(trusted_tool), "different analyzer implementation")
    require(digest(unit) == digest(trusted_unit), "different readability unit source")
    return tool, unit, trusted_tool, trusted_unit


def rerun_units(root):
    _, _, _, script = checked_tools(root)
    packages = sorted({Path(distribution(name).locate_file("")).resolve(strict=True) for name in PARSERS})
    require(not any(folder.is_relative_to(root) for folder in packages), "untrusted parser path")
    env = os.environ.copy()
    for name in ("PYTHONPATH", "PYTHONHOME", "LD_PRELOAD", "LD_LIBRARY_PATH"):
        env.pop(name, None)
    command = [sys.executable, "-I", "-B", "-c", BOOT, str(script), *map(str, packages)]
    try:
        completed = subprocess.run(command, cwd=TRUSTED, env=env, capture_output=True, text=True, timeout=90)
    except subprocess.TimeoutExpired as exc:
        raise ValueError("trusted readability unit run timed out") from exc
    require(completed.returncode == 0 and not completed.stdout, "trusted readability unit run failed")
    return tests(completed.stderr)


def repo_metrics(root, report, log):
    tool, unit, trusted_tool, _ = checked_tools(root)
    dependency = find_spec("readability_lint")
    require(dependency and dependency.origin == str(trusted_tool), "analyzer import outside verifier")
    import readability_lint as lint

    flags = list(lint.HARD + lint.REVIEW)
    require(len(set(flags)) == 13 and report["gate"] == flags, "metric set")
    require(same(report["exit"], 0) and same(report["violations"], 0), "nonzero or untyped return")
    require(report["missing_files"] == [], "removed file")
    before = report["before"]["by_path"]
    current = lint.scan(lint.working_sources(root))
    require(before and before.keys() <= current["by_path"].keys(), "incomplete source coverage")
    require(same(current, report["after"]), "lint evidence differs from source")
    require(same(current["total"], dict.fromkeys(flags, 0)), "nonzero metric")
    require(tests(log) == rerun_units(root), "unit claim differs from real run")
    return {"files": current["files"], "tests": 8, "total": current["total"], "versions": versions(),
            "analyzer_sha256": digest(tool), "unit_sha256": digest(unit)}


def unit_text(path):
    # 原始单测输出是纯文本；跨锁证据层使用 JSON 保存该字符串，不把二次编码认作原文。
    text = path.read_text(encoding="utf-8")
    if text.startswith('"'):
        text = claim(path)
    require(isinstance(text, str), "unit output must be text")
    return text


def checked_lint(roots, directory):
    readings = {name: digest(directory / name) for name in LINT_FILES}
    values = {}
    for side, root in roots.items():
        report = claim(directory / (side + "-lint.json"))
        raw = directory / (side + "-units.log")
        require(raw.resolve(strict=True) == raw, "indirect log")
        values[side] = repo_metrics(root, report, unit_text(raw))
    require(set(values) == {"server", "client"}, "paired projects required")
    require(readings == {name: digest(directory / name) for name in LINT_FILES}, "raw lens changed")
    return values
