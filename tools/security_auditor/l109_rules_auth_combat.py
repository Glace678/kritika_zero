# 【模块职责】提供 L109 AC-002/AC-003 规则公共扫描入口、基线豁免校验、SARIF 2.1.0 导出与 CLI。
# 【上游入口与下游输出】由命令行或上游扫描器调用 scan_file/scan_directory；调用 l109_rule_detectors 输出标准化告警。
# 【线程模型与不变量】纯函数扫描无全局可变状态，O(N) 轻量索引与预过滤，严禁执行 javac 或被审计代码。
# 【安全修改指南】保持 scan_file/scan_directory/to_sarif 契约稳定；变更后运行 l109_test_auth_combat_rules.py。
from __future__ import annotations

import argparse
import datetime
import json
import sys
import time
from pathlib import Path
from typing import Any, Dict, List, Optional, Set, Tuple

if str(Path(__file__).resolve().parent) not in sys.path:
    sys.path.insert(0, str(Path(__file__).resolve().parent))

from l109_java_parser import parse_java_source
from l109_rule_detectors import (
    UPLINKS_REF_RE,
    called_by_uplinks_in_file,
    check_ac002a_method,
    check_ac002b_method,
    check_ac002c_and_d,
    check_ac003a_soft_gate,
    check_ac003b_ignored_uplink,
    check_ac003c_taint,
    is_handler_or_admin_file,
    is_s2c_or_safe_exempt,
)

DEFAULT_RULES_PATH = Path(__file__).resolve().parent / "l109_rules.json"

_AC003_FAST_TRIGGERS = (
    "enforceReportsEnabled",
    "onMovementUplink",
    "damageTarget",
    "scenePosition",
    "lastPosition",
    "combatPlayerHp",
    "combatPlayerMp",
    "recordVerifiedPositionSync",
    "setCooldown",
    "cooldownMs",
    "critRate",
    "critDamage",
    "critChance",
    "setCrit",
)


def load_config(rules_path: Optional[str | Path] = None) -> Dict[str, Any]:
    path = Path(rules_path) if rules_path is not None else DEFAULT_RULES_PATH
    with path.open("r", encoding="utf-8") as fh:
        config = json.load(fh)
    validate_baseline_exemptions(config)
    return config


def validate_baseline_exemptions(
    config: Dict[str, Any], today: Optional[datetime.date] = None
) -> None:
    exemptions = config.get("baseline_exemptions", [])
    if not isinstance(exemptions, list):
        raise ValueError("baseline_exemptions must be a JSON list")
    ref_date = today or datetime.date.today()
    for idx, entry in enumerate(exemptions):
        if not isinstance(entry, dict):
            raise ValueError(f"baseline_exemptions[{idx}] must be an object")
        reason = entry.get("reason")
        if not isinstance(reason, str) or not reason.strip():
            raise ValueError(f"baseline_exemptions[{idx}] missing required non-empty 'reason'")
        expires_raw = entry.get("expires_at")
        if not isinstance(expires_raw, str) or not expires_raw.strip():
            raise ValueError(f"baseline_exemptions[{idx}] missing required 'expires_at' (YYYY-MM-DD)")
        try:
            exp_date = datetime.date.fromisoformat(expires_raw.strip())
        except ValueError as exc:
            raise ValueError(
                f"baseline_exemptions[{idx}] has invalid ISO date expires_at='{expires_raw}'"
            ) from exc
        if exp_date < ref_date:
            raise ValueError(
                f"baseline_exemptions[{idx}] expired on {exp_date.isoformat()} (today={ref_date.isoformat()})"
            )


def _needs_scan(path: str, source_text: str, config: Dict[str, Any]) -> bool:
    ac002_cfg = config.get("ac002", {})
    norm = path.replace("\\", "/")
    if (
        any(seg in norm for seg in ac002_cfg.get("target_path_segments", []))
        or "ac002" in norm.lower()
        or "grantGmRole" in source_text
        or "isPreCharacterAllowed" in source_text
    ):
        return True
    return any(tok in source_text for tok in _AC003_FAST_TRIGGERS)


def _build_index_from_files(
    file_texts: List[Tuple[str, str]], config: Dict[str, Any]
) -> Dict[str, Set[str]]:
    uplinks_targets: Set[str] = set()
    s2c_classes: Set[str] = set(config.get("ac003", {}).get("s2c_exempt_classes", []))
    s2c_suffixes = tuple(config.get("ac003", {}).get("s2c_exempt_class_suffixes", ["S2cCodec"]))
    for rel_path, text in file_texts:
        stem = Path(rel_path).stem
        if stem.endswith(s2c_suffixes):
            s2c_classes.add(stem)
        if "UnifiedOpcodeDispatcher" in text or "UPLINKS" in text:
            for cls_name, method_name in UPLINKS_REF_RE.findall(text):
                uplinks_targets.add(f"{cls_name}.{method_name}")
    return {"uplinks_targets": uplinks_targets, "s2c_classes": s2c_classes}


def build_lightweight_index(root_dir: str | Path, config: Dict[str, Any]) -> Dict[str, Set[str]]:
    """O(N) lightweight pre-scan collecting UPLINKS-delegated symbols and S2C class names."""
    root = Path(root_dir)
    pairs = [(str(jf), jf.read_text(encoding="utf-8", errors="ignore")) for jf in root.rglob("*.java")]
    return _build_index_from_files(pairs, config)


def _is_exempted(finding: Dict[str, Any], config: Dict[str, Any]) -> bool:
    for entry in config.get("baseline_exemptions", []):
        rule_ok = entry.get("rule_id") in (None, finding["rule_id"], finding["sub_rule"])
        file_pat = entry.get("file", "")
        file_ok = not file_pat or file_pat.replace("\\", "/") in finding["file"]
        sym_pat = entry.get("symbol", "")
        sym_ok = not sym_pat or sym_pat == finding["symbol"]
        if rule_ok and file_ok and sym_ok:
            return True
    return False


def scan_file(
    path: str,
    source_text: str,
    config: Dict[str, Any],
    index: Optional[Dict[str, Set[str]]] = None,
    parser_backend: str = "auto",
) -> List[Dict[str, Any]]:
    validate_baseline_exemptions(config)
    if not _needs_scan(path, source_text, config):
        return []
    parsed = parse_java_source(path, source_text, parser_backend=parser_backend)
    ac002_cfg = config.get("ac002", {})
    ac003_cfg = config.get("ac003", {})
    uplinks_targets = index.get("uplinks_targets", set()) if index else set()
    s2c_classes = set(ac003_cfg.get("s2c_exempt_classes", []))
    if index:
        s2c_classes |= index.get("s2c_classes", set())

    findings: List[Dict[str, Any]] = []
    if is_handler_or_admin_file(parsed, ac002_cfg):
        delegated_helpers = called_by_uplinks_in_file(parsed, uplinks_targets)
        for method in parsed.methods:
            hit_a = check_ac002a_method(parsed, method, ac002_cfg, delegated_helpers)
            if hit_a is not None:
                findings.append(hit_a)
            findings.extend(check_ac002b_method(parsed, method))
    findings.extend(check_ac002c_and_d(parsed, ac002_cfg))

    for method in parsed.methods:
        if is_s2c_or_safe_exempt(method, ac003_cfg, s2c_classes):
            continue
        hit_3a = check_ac003a_soft_gate(parsed, method)
        if hit_3a is not None:
            findings.append(hit_3a)
        hit_3b = check_ac003b_ignored_uplink(parsed, method)
        if hit_3b is not None:
            findings.append(hit_3b)
        if hit_3a is None and hit_3b is None:
            hit_3c = check_ac003c_taint(parsed, method, ac003_cfg)
            if hit_3c is not None:
                findings.append(hit_3c)

    return [f for f in findings if not _is_exempted(f, config)]


def scan_directory(
    root_dir: str | Path,
    config: Dict[str, Any],
    parser_backend: str = "auto",
) -> List[Dict[str, Any]]:
    validate_baseline_exemptions(config)
    root = Path(root_dir)
    file_texts = [
        (str(jf), jf.read_text(encoding="utf-8", errors="ignore"))
        for jf in sorted(root.rglob("*.java"))
    ]
    index = _build_index_from_files(file_texts, config)
    all_findings: List[Dict[str, Any]] = []
    for rel_path, text in file_texts:
        all_findings.extend(scan_file(rel_path, text, config, index=index, parser_backend=parser_backend))
    return all_findings


def to_sarif(findings: List[Dict[str, Any]], config: Dict[str, Any]) -> Dict[str, Any]:
    level_map = {"HIGH": "error", "MEDIUM": "warning", "LOW": "note", "INFO": "note"}
    rules_meta = [
        {
            "id": rule_def.get("sarif", {}).get("ruleId", rule_def.get("rule_id")),
            "name": rule_def.get("name", rule_def.get("rule_id")),
            "shortDescription": {"text": rule_def.get("sarif", {}).get("shortDescription", "")},
            "fullDescription": {"text": rule_def.get("sarif", {}).get("fullDescription", "")},
            "helpUri": rule_def.get("sarif", {}).get("helpUri", ""),
        }
        for rule_def in config.get("rules", {}).values()
    ]
    results = []
    for item in findings:
        rule_cfg = config.get("rules", {}).get(item["rule_id"], {})
        sarif_rule_id = rule_cfg.get("sarif", {}).get("ruleId", item["rule_id"])
        results.append(
            {
                "ruleId": sarif_rule_id,
                "level": level_map.get(item["severity"], "warning"),
                "message": {"text": item["message"]},
                "locations": [
                    {
                        "physicalLocation": {
                            "artifactLocation": {"uri": item["file"]},
                            "region": {"startLine": item["start_line"], "endLine": item["end_line"]},
                        }
                    }
                ],
                "properties": {
                    "sub_rule": item["sub_rule"],
                    "symbol": item["symbol"],
                    "remediation": item["remediation"],
                },
            }
        )
    return {
        "version": "2.1.0",
        "$schema": "https://json.schemastore.org/sarif-2.1.0.json",
        "runs": [
            {
                "tool": {
                    "driver": {
                        "name": "L109-AuthCombatAuditor",
                        "version": config.get("schema_version", "1.0.0"),
                        "rules": rules_meta,
                    }
                },
                "results": results,
            }
        ],
    }


def _main(argv: Optional[List[str]] = None) -> int:
    parser = argparse.ArgumentParser(description="L109 AC-002 & AC-003 static security auditor")
    parser.add_argument("--root", required=True, help="Root directory or Java file to scan")
    parser.add_argument("--rules", default=str(DEFAULT_RULES_PATH), help="Path to l109_rules.json")
    parser.add_argument("--format", choices=("json", "sarif", "text"), default="json")
    parser.add_argument("--backend", choices=("auto", "tree_sitter", "fallback"), default="auto")
    args = parser.parse_args(argv)

    config = load_config(args.rules)
    target = Path(args.root)
    started = time.perf_counter()
    if target.is_file():
        findings = scan_file(str(target), target.read_text(encoding="utf-8"), config, parser_backend=args.backend)
    else:
        findings = scan_directory(target, config, parser_backend=args.backend)
    elapsed_ms = round((time.perf_counter() - started) * 1000.0, 2)

    if args.format == "sarif":
        print(json.dumps(to_sarif(findings, config), ensure_ascii=False, indent=2))
    elif args.format == "text":
        for f in findings:
            print(f"[{f['severity']}] {f['sub_rule']} {f['file']}:{f['start_line']}-{f['end_line']} {f['symbol']} - {f['message']}")
        print(f"Total findings: {len(findings)} ({elapsed_ms} ms)")
    else:
        print(json.dumps({"elapsed_ms": elapsed_ms, "count": len(findings), "findings": findings}, ensure_ascii=False, indent=2))
    return 0


if __name__ == "__main__":
    raise SystemExit(_main())
