# 【模块职责】提供 L109 经济数值反外挂 AST 规则集（AC-001/AC-005/AC-006）统一入口与 CLI 扫描器。
# 【上游入口与下游输出】对外暴露 scan_java_file / scan_paths 只读接口与 JSON/SARIF/文本终端输出，供 CI 与上层审计器调用。
# 【线程模型与不变量】纯静态只读解析，不修改业务源码、不执行被审计 Java 代码；缺失 tree-sitter 依赖时显式报错退出。
# 【安全修改指南】保持与 l109_rules_pr1480.json 规则 ID 一致，禁止新增 __init__.py 或写入仓库外共享状态。

from __future__ import annotations

import argparse
import importlib.util
import json
import sys
import time
from pathlib import Path
from typing import Any, Iterable

AUDITOR_DIR = Path(__file__).resolve().parent


def _load_local(name: str):
    if name in sys.modules:
        return sys.modules[name]
    path = AUDITOR_DIR / f"{name}.py"
    spec = importlib.util.spec_from_file_location(name, path)
    if spec is None or spec.loader is None:
        raise ImportError(f"Unable to load L109 module: {path}")
    mod = importlib.util.module_from_spec(spec)
    sys.modules[name] = mod
    spec.loader.exec_module(mod)
    return mod


_utils = _load_local("l109_ast_utils")
_ac001 = _load_local("l109_ac001")
_ac005 = _load_local("l109_ac005")
_ac006 = _load_local("l109_ac006")
_fallback = _load_local("l109_economy_fallback")

load_rules_metadata = _utils.load_rules_metadata
ALL_RULE_IDS = ("AC-001", "AC-005", "AC-006")


def _enabled_rules(config: dict[str, Any] | None) -> set[str]:
    if not config or not config.get("rules"):
        return set(ALL_RULE_IDS)
    return {str(r).upper() for r in config["rules"]}


_PARSER_STATE: dict[str, Any] = {"checked": False, "parser": None}


def _try_load_parser():
    if _PARSER_STATE["checked"]:
        return _PARSER_STATE["parser"]
    try:
        parser = _utils.load_java_parser()
    except RuntimeError:
        parser = None
    _PARSER_STATE["checked"] = True
    _PARSER_STATE["parser"] = parser
    return parser


def scan_java_file(
    path: str | Path,
    source_bytes: bytes | None = None,
    config: dict[str, Any] | None = None,
) -> list[dict[str, Any]]:
    file_path = Path(path)
    raw = source_bytes if source_bytes is not None else file_path.read_bytes()
    enabled = _enabled_rules(config)
    display_path = str(file_path).replace("\\", "/")
    parser = _try_load_parser()
    if parser is None:
        source_text = raw.decode("utf-8", errors="replace")
        return _fallback.scan_java_source_fallback(display_path, source_text, enabled)
    tree = parser.parse(raw)
    source_lines = raw.decode("utf-8", errors="replace").splitlines()
    contexts = _utils.build_method_contexts(tree.root_node, raw)
    findings: list[dict[str, Any]] = []
    if "AC-001" in enabled:
        findings.extend(_ac001.scan_ac001(contexts, raw, source_lines, display_path))
    if "AC-005" in enabled:
        findings.extend(_ac005.scan_ac005(contexts, raw, source_lines, display_path))
    if "AC-006" in enabled:
        findings.extend(_ac006.scan_ac006(contexts, raw, source_lines, display_path))
    findings.sort(key=lambda item: (item["file_path"], item["start_line"], item["rule_id"]))
    return findings


def _collect_java_files(paths: Iterable[str | Path]) -> list[Path]:
    collected: list[Path] = []
    for raw_path in paths:
        target = Path(raw_path)
        if target.is_file() and target.suffix == ".java":
            collected.append(target)
        elif target.is_dir():
            collected.extend(sorted(target.rglob("*.java")))
    return collected


def scan_paths(
    paths: Iterable[str | Path],
    config: dict[str, Any] | None = None,
) -> list[dict[str, Any]]:
    _try_load_parser()
    files = _collect_java_files(paths)
    findings: list[dict[str, Any]] = []
    for java_file in files:
        findings.extend(scan_java_file(java_file, config=config))
    return findings


def _to_sarif(findings: list[dict[str, Any]]) -> dict[str, Any]:
    meta = load_rules_metadata()
    level_map = {"CRITICAL": "error", "HIGH": "error", "MEDIUM": "warning", "LOW": "note"}
    sarif_rules = [
        {
            "id": rule["id"],
            "name": rule["name"],
            "shortDescription": {"text": rule["short_description"]},
            "fullDescription": {"text": rule["full_description"]},
            "help": {"text": rule["remediation"]},
            "helpUri": rule["help_uri"],
            "properties": {"tags": rule["tags"], "cwe": rule["cwe"]},
        }
        for rule in meta["rules"]
    ]
    sarif_results = [
        {
            "ruleId": item["rule_id"],
            "level": level_map.get(item["severity"], "warning"),
            "message": {"text": f"{item['rationale']} 修复建议：{item['remediation']}"},
            "locations": [
                {
                    "physicalLocation": {
                        "artifactLocation": {"uri": item["file_path"]},
                        "region": {
                            "startLine": item["start_line"],
                            "endLine": item["end_line"],
                            "snippet": {"text": item["snippet"]},
                        },
                    }
                }
            ],
            "properties": {
                "severity": item["severity"],
                "method": item["method_name"],
                "visibility": item["visibility"],
                "cwe": item["cwe"],
            },
        }
        for item in findings
    ]
    return {
        "version": "2.1.0",
        "$schema": "https://json.schemastore.org/sarif-2.1.0.json",
        "runs": [
            {
                "tool": {
                    "driver": {
                        "name": meta["rule_set"],
                        "version": meta["schema_version"],
                        "rules": sarif_rules,
                    }
                },
                "results": sarif_results,
            }
        ],
    }


def _format_text(findings: list[dict[str, Any]], elapsed_sec: float, file_count: int) -> str:
    lines = [
        f"[L109 Economy Audit] scanned={file_count} files, findings={len(findings)}, elapsed={elapsed_sec:.3f}s"
    ]
    for item in findings:
        lines.append(
            f"[{item['severity']}] {item['rule_id']} {item['file_path']}:{item['start_line']}-{item['end_line']} "
            f"({item['visibility']} {item['method_name']}): {item['rationale']}"
        )
    return "\n".join(lines)


def main(argv: list[str] | None = None) -> int:
    parser = argparse.ArgumentParser(description="L109 AST & Guard-Flow Economy Audit Scanner")
    parser.add_argument("--paths", nargs="+", required=True, help="Java files or directories to scan")
    parser.add_argument("--format", choices=("json", "text", "sarif"), default="json")
    parser.add_argument("--rules", default="", help="Comma-separated rule IDs (default: AC-001,AC-005,AC-006)")
    args = parser.parse_args(argv)
    config = {"rules": [r.strip() for r in args.rules.split(",") if r.strip()]} if args.rules else None
    t0 = time.perf_counter()
    files = _collect_java_files(args.paths)
    findings = scan_paths(files, config=config)
    elapsed = time.perf_counter() - t0
    if args.format == "json":
        payload = {
            "rule_set": load_rules_metadata()["rule_set"],
            "scanned_files": len(files),
            "elapsed_seconds": round(elapsed, 4),
            "total_findings": len(findings),
            "findings": findings,
        }
        print(json.dumps(payload, ensure_ascii=False, indent=2))
    elif args.format == "sarif":
        print(json.dumps(_to_sarif(findings), ensure_ascii=False, indent=2))
    else:
        print(_format_text(findings, elapsed, len(files)))
    return 0


if __name__ == "__main__":
    sys.exit(main())
