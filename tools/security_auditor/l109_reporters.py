# 【模块职责】生成 SARIF 2.1.0 报告、结构化 JSON 报告与带 ANSI 红色高亮的终端摘要。
# 【上游入口与下游输出】由 l109_java_anticheat_lint 调用；将 ScanReport 序列化至文件或标准输出。
# 【线程模型与不变量】纯函数式序列化，不修改 ScanReport；--no-color 严格禁止输出任何 ANSI 转义码。
# 【安全修改指南】保持 SARIF 2.1.0 字段规范，确保工具规则元数据与结果键名确定稳定。
"""SARIF 2.1.0, structured JSON, and ANSI-colored terminal reporters."""

from __future__ import annotations

from collections import Counter
import json
from pathlib import Path
from typing import Any

from l109_ir import BaselineError, Finding, ScanReport
from l109_rules_engine import RuleMeta

SARIF_SCHEMA_URI = "https://json.schemastore.org/sarif-2.1.0.json"
TOOL_NAME = "L109JavaAntiCheatScanner"
TOOL_VERSION = "1.0.0"

ANSI_BOLD_RED = "\033[1;31m"
ANSI_RED = "\033[31m"
ANSI_YELLOW = "\033[33m"
ANSI_GREEN = "\033[32m"
ANSI_CYAN = "\033[36m"
ANSI_RESET = "\033[0m"


def build_json_report(report: ScanReport) -> dict[str, Any]:
    active = [f for f in report.findings if not f.suppressed]
    suppressed = [f for f in report.findings if f.suppressed]
    counts = Counter(f.rule_id for f in active)
    invalid_cnt = sum(1 for e in report.baseline_errors if e.code == "BASELINE_INVALID")
    expired_cnt = sum(1 for e in report.baseline_errors if e.code == "BASELINE_EXPIRED")
    return {
        "schema_version": "1.0.0",
        "tool": TOOL_NAME,
        "tool_version": TOOL_VERSION,
        "engine_used": report.engine_used,
        "root": report.root,
        "as_of": report.as_of,
        "files_scanned": report.files_scanned,
        "duration_ms": round(report.duration_ms, 2),
        "summary": {
            "total_findings": len(report.findings),
            "active_findings": len(active),
            "suppressed_findings": len(suppressed),
            "baseline_invalid_count": invalid_cnt,
            "baseline_expired_count": expired_cnt,
            "counts_by_rule": dict(sorted(counts.items())),
        },
        "baseline_errors": [
            {
                "code": e.code,
                "message": e.message,
                "index": e.index,
                "rule_id": e.rule_id,
                "path": e.path,
                "expires_at": e.expires_at,
            }
            for e in report.baseline_errors
        ],
        "findings": [_finding_to_dict(f) for f in report.findings],
    }


def _finding_to_dict(f: Finding) -> dict[str, Any]:
    return {
        "rule_id": f.rule_id,
        "rule_name": f.rule_name,
        "severity": f.severity,
        "level": f.level,
        "cwe": f.cwe,
        "path": f.path,
        "line": f.line,
        "column": f.column,
        "method_name": f.method_name,
        "message": f.message,
        "snippet": f.snippet,
        "remediation": f.remediation,
        "fingerprint": f.fingerprint,
        "suppressed": f.suppressed,
        "suppression_reason": f.suppression_reason,
        "suppression_owner": f.suppression_owner,
        "suppression_expires_at": f.suppression_expires_at,
    }


def build_sarif_report(
    report: ScanReport,
    rules: dict[str, RuleMeta],
) -> dict[str, Any]:
    sarif_rules = [_rule_to_sarif(rules[rid]) for rid in sorted(rules)]
    sarif_results = [_finding_to_sarif(f) for f in report.findings]
    for err in report.baseline_errors:
        sarif_results.append(_baseline_error_to_sarif(err))
    return {
        "$schema": SARIF_SCHEMA_URI,
        "version": "2.1.0",
        "runs": [
            {
                "tool": {
                    "driver": {
                        "name": TOOL_NAME,
                        "version": TOOL_VERSION,
                        "informationUri": "https://github.com/Glace678/kritika_zero",
                        "rules": sarif_rules,
                    }
                },
                "invocations": [
                    {
                        "executionSuccessful": True,
                        "properties": {
                            "engine_used": report.engine_used,
                            "files_scanned": report.files_scanned,
                            "duration_ms": round(report.duration_ms, 2),
                            "as_of": report.as_of,
                        },
                    }
                ],
                "results": sarif_results,
            }
        ],
    }


def _rule_to_sarif(rule: RuleMeta) -> dict[str, Any]:
    props: dict[str, Any] = {"severity": rule.severity, "cwe": rule.cwe}
    if rule.category:
        props["category"] = rule.category
    if rule.tags:
        props["tags"] = list(rule.tags)
    if rule.engine_source:
        props["engine_source"] = rule.engine_source
    if rule.sub_rules:
        props["sub_rules"] = rule.sub_rules
    item: dict[str, Any] = {
        "id": rule.rule_id,
        "name": rule.name,
        "shortDescription": {"text": rule.title},
        "fullDescription": {"text": rule.description},
        "help": {"text": rule.remediation},
        "defaultConfiguration": {"level": rule.level},
        "properties": props,
    }
    if rule.help_uri:
        item["helpUri"] = rule.help_uri
    return item


def _finding_to_sarif(f: Finding) -> dict[str, Any]:
    item: dict[str, Any] = {
        "ruleId": f.rule_id,
        "level": f.level,
        "message": {"text": f.message},
        "locations": [
            {
                "physicalLocation": {
                    "artifactLocation": {"uri": f.path},
                    "region": {
                        "startLine": f.line,
                        "startColumn": f.column,
                        "snippet": {"text": f.snippet},
                    },
                }
            }
        ],
        "partialFingerprints": {"primaryLocationLineHash": f.fingerprint},
        "properties": {"cwe": f.cwe, "method": f.method_name},
    }
    if f.suppressed:
        item["suppressions"] = [
            {
                "kind": "external",
                "status": "accepted",
                "justification": f.suppression_reason,
                "properties": {
                    "owner": f.suppression_owner,
                    "expires_at": f.suppression_expires_at,
                },
            }
        ]
    return item


def _baseline_error_to_sarif(err: BaselineError) -> dict[str, Any]:
    uri = err.path or "tools/security_auditor/l109_baseline.json"
    return {
        "ruleId": err.code,
        "level": "error",
        "message": {"text": err.message},
        "locations": [
            {
                "physicalLocation": {
                    "artifactLocation": {"uri": uri},
                    "region": {"startLine": 1, "startColumn": 1},
                }
            }
        ],
    }


def write_json_file(path: Path, payload: dict[str, Any]) -> None:
    path.parent.mkdir(parents=True, exist_ok=True)
    path.write_text(json.dumps(payload, ensure_ascii=False, indent=2) + "\n", encoding="utf-8")


def format_terminal_report(report: ScanReport, no_color: bool = False) -> str:
    def paint(code: str, text: str) -> str:
        return text if no_color else f"{code}{text}{ANSI_RESET}"

    lines: list[str] = []
    active = [f for f in report.findings if not f.suppressed]
    suppressed = [f for f in report.findings if f.suppressed]
    header = (
        f"[L109] Java 反外挂静态扫描完成 | 引擎={report.engine_used} | "
        f"文件={report.files_scanned} | 耗时={report.duration_ms:.1f}ms"
    )
    lines.append(paint(ANSI_CYAN, header))
    for err in report.baseline_errors:
        lines.append(paint(ANSI_BOLD_RED, f"[{err.code}] {err.message}"))
    for f in active:
        loc = paint(ANSI_RED, f"{f.path}:{f.line}:{f.column}")
        tag = paint(ANSI_BOLD_RED, f"[{f.rule_id}][{f.severity}][{f.cwe}]")
        lines.append(f"{tag} {loc} - {f.message}")
        lines.append(f"  片段: {f.snippet}")
        lines.append(f"  修复: {f.remediation}")
        lines.append(f"  指纹: {f.fingerprint}")
    summary = (
        f"汇总: 未豁免告警={len(active)}, 有效豁免={len(suppressed)}, "
        f"基线异常={len(report.baseline_errors)}"
    )
    if active or report.baseline_errors:
        lines.append(paint(ANSI_BOLD_RED, f"门禁结果: FAILED ({summary})"))
    else:
        lines.append(paint(ANSI_GREEN, f"门禁结果: PASSED ({summary})"))
    return "\n".join(lines) + "\n"
