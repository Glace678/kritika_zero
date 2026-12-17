"""【模块职责】逐目录重算可读性约束，剥离自报汇总与缺文件时的表面成功。
【上游入口与下游输出】GV-04 使用两份单测原文、两份明细和当前源码；返回独立复核数据。
【线程模型与不变量】工具只调用本项目受信的固定分析器，不从外部回执加载脚本或命令。
【安全修改指南（供人类与轻量 AI 阅读）】保持按文件核对十三个 AST 指标；拒绝子集、真值混淆与跳测。
"""
import re

from zenith_cold_audit import claim, same
from zenith_cold_inputs import digest, require


LINT_FILES = tuple(f"{side}-{part}" for side in ("server", "client") for part in ("lint.json", "units.log"))


def tests(text):
    pattern = r"^\.{8}\n-{70}\nRan 8 tests in [0-9]+\.[0-9]+s\n\nOK\n$"
    require(re.fullmatch(pattern, text), "different unit run or skipped tests")
    return 8


def repo_metrics(root, report, log):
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
    return {"files": current["files"], "tests": tests(log), "total": current["total"]}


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
