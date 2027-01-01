# 【模块职责】统一编排 L109 经济、鉴权战斗与 SQL 三套领域检测引擎，并将结果归一化为统一 Finding。
# 【上游入口与下游输出】由 l109_java_anticheat_lint 调用；调度三套专用引擎并输出确定性排序的 l109_ir.Finding 列表。
# 【线程模型与不变量】严格只读单趟读盘扫描，无树解析依赖时自动回退纯 Python 路径，不修改任何业务源码。
# 【安全修改指南】保持与各领域规则配置及 l109_ir.Finding 指纹契约一致；变更后运行全部 l109_test_*.py 套件。
"""Unified dispatcher orchestrating economy, auth/combat, and SQL L109 engines."""

from __future__ import annotations

from pathlib import Path
import re
from typing import Any, Sequence

from l109_ir import Finding, parse_java_python
import l109_rules_auth_combat as auth_combat_engine
import l109_rules_economy as economy_engine
from l109_rules_engine import (
    RuleMeta,
    _check_ac002,
    _check_ac003,
    make_fingerprint,
)
import l109_rules_sql as sql_engine

_ECONOMY_RULES = ("AC-001", "AC-005", "AC-006")
_AUTH_COMBAT_RULES = ("AC-002", "AC-003")
_GENERIC_AC002_RE = re.compile(
    r"@(?:PacketHandler|RequestMapping|PostMapping|GetMapping|PutMapping|"
    r"DeleteMapping|PatchMapping|RpcMethod|CommandHandler|MessageHandler)\b"
    r"|\bvoid\s+onPacket[A-Z]\w*\s*\("
)
_GENERIC_AC003_RE = re.compile(
    r"\b(?:req|request|packet|dto|payload|client|msg|cmd)\s*\.\s*"
    r"(?:get(?:Damage|Dmg|Crit|Critical|CritRate|CritMultiplier|Cooldown|Cd|"
    r"SkillCooldown|Timestamp|ClientTime|AttackPower|HitDamage|BurstDamage)\s*\(|"
    r"isCrit(?:ical)?\s*\()",
    re.IGNORECASE,
)
_LEVEL_TO_SEVERITY = {"error": "HIGH", "warning": "MEDIUM", "note": "LOW"}
_SEVERITY_TO_LEVEL = {
    "CRITICAL": "error",
    "HIGH": "error",
    "MEDIUM": "warning",
    "LOW": "note",
    "INFO": "note",
}


def _relative_posix(file_path: Path, base_dir: Path) -> str:
    try:
        return file_path.resolve().relative_to(base_dir.resolve()).as_posix()
    except ValueError:
        return file_path.name


def _line_column(source_lines: list[str], line_no: int) -> int:
    if 1 <= line_no <= len(source_lines):
        raw_line = source_lines[line_no - 1]
        stripped = raw_line.lstrip()
        if stripped:
            return len(raw_line) - len(stripped) + 1
    return 1


def _normalize_severity_level(
    raw_severity: str,
    fallback_rule: RuleMeta,
) -> tuple[str, str]:
    upper = raw_severity.strip().upper()
    if upper in _SEVERITY_TO_LEVEL:
        return upper, _SEVERITY_TO_LEVEL[upper]
    lower = raw_severity.strip().lower()
    if lower in _LEVEL_TO_SEVERITY:
        return _LEVEL_TO_SEVERITY[lower], lower
    return fallback_rule.severity, fallback_rule.level


def _build_normalized_finding(
    *,
    rule: RuleMeta,
    rel_path: str,
    line_no: int,
    source_lines: list[str],
    method_name: str,
    message: str,
    snippet: str,
    remediation: str,
    raw_severity: str,
) -> Finding:
    severity, level = _normalize_severity_level(raw_severity, rule)
    safe_line = max(1, int(line_no))
    col = _line_column(source_lines, safe_line)
    clean_snippet = " ".join(snippet.splitlines()).strip() if snippet else ""
    if not clean_snippet and 1 <= safe_line <= len(source_lines):
        clean_snippet = source_lines[safe_line - 1].strip()
    fp = make_fingerprint(rule.rule_id, rel_path, method_name, clean_snippet)
    return Finding(
        rule_id=rule.rule_id,
        rule_name=rule.name,
        severity=severity,
        level=level,
        cwe=rule.cwe,
        path=rel_path,
        line=safe_line,
        column=col,
        method_name=method_name,
        message=message,
        snippet=clean_snippet,
        remediation=remediation or rule.remediation,
        fingerprint=fp,
    )


def _adapt_economy_findings(
    raw_hits: list[dict[str, Any]],
    rel_path: str,
    source_lines: list[str],
    rules: dict[str, RuleMeta],
) -> list[Finding]:
    out: list[Finding] = []
    for item in raw_hits:
        rid = str(item.get("rule_id", ""))
        rule = rules.get(rid)
        if rule is None or not rule.enabled:
            continue
        rationale = str(item.get("rationale", "")).strip()
        out.append(
            _build_normalized_finding(
                rule=rule,
                rel_path=rel_path,
                line_no=int(item.get("start_line", 1)),
                source_lines=source_lines,
                method_name=str(item.get("method_name", "<unknown>")),
                message=f"[{rid}] {rationale}" if rationale else f"[{rid}] {rule.title}",
                snippet=str(item.get("snippet", "")),
                remediation=str(item.get("remediation", "")),
                raw_severity=str(item.get("severity", rule.severity)),
            )
        )
    return out


def _adapt_auth_combat_findings(
    raw_hits: list[dict[str, Any]],
    rel_path: str,
    source_lines: list[str],
    rules: dict[str, RuleMeta],
) -> list[Finding]:
    out: list[Finding] = []
    for item in raw_hits:
        rid = str(item.get("rule_id", ""))
        rule = rules.get(rid)
        if rule is None or not rule.enabled:
            continue
        sub_rule = str(item.get("sub_rule", rid))
        msg_body = str(item.get("message", "")).strip()
        out.append(
            _build_normalized_finding(
                rule=rule,
                rel_path=rel_path,
                line_no=int(item.get("start_line", 1)),
                source_lines=source_lines,
                method_name=str(item.get("symbol", "<unknown>")),
                message=f"[{sub_rule}] {msg_body}" if msg_body else f"[{rid}] {rule.title}",
                snippet=str(item.get("evidence", "")),
                remediation=str(item.get("remediation", "")),
                raw_severity=str(item.get("severity", rule.severity)),
            )
        )
    return out


def _adapt_sql_findings(
    raw_hits: list[dict[str, Any]],
    rel_path: str,
    source_lines: list[str],
    rules: dict[str, RuleMeta],
) -> list[Finding]:
    rule = rules.get("AC-004")
    if rule is None or not rule.enabled:
        return []
    out: list[Finding] = []
    for item in raw_hits:
        sub_rule = str(item.get("sub_rule_id", "AC-004"))
        msg_body = str(item.get("message", "")).strip()
        out.append(
            _build_normalized_finding(
                rule=rule,
                rel_path=rel_path,
                line_no=int(item.get("start_line", 1)),
                source_lines=source_lines,
                method_name=str(item.get("sink", "<sql>")),
                message=f"[{sub_rule}] {msg_body}" if msg_body else f"[AC-004] {rule.title}",
                snippet=str(item.get("snippet", "")),
                remediation=str(item.get("remediation", "")),
                raw_severity=str(item.get("severity", rule.level)),
            )
        )
    return out


def _run_generic_auth_combat_supplement(
    source_text: str,
    rel_path: str,
    rules: dict[str, RuleMeta],
) -> list[Finding]:
    want_ac002 = bool(rules.get("AC-002") and rules["AC-002"].enabled and _GENERIC_AC002_RE.search(source_text))
    want_ac003 = bool(rules.get("AC-003") and rules["AC-003"].enabled and _GENERIC_AC003_RE.search(source_text))
    if not want_ac002 and not want_ac003:
        return []
    file_ir = parse_java_python(source_text, rel_path)
    out: list[Finding] = []
    for method in file_ir.methods:
        if want_ac002:
            _check_ac002(method, rel_path, rules["AC-002"], out)
        if want_ac003:
            _check_ac003(method, rel_path, rules["AC-003"], out)
    return out


def _dedupe_and_sort(findings: list[Finding]) -> list[Finding]:
    deduped: list[Finding] = []
    seen: set[tuple[str, int, str]] = set()
    for item in findings:
        key = (item.path, item.line, item.rule_id)
        if key not in seen:
            seen.add(key)
            deduped.append(item)
    deduped.sort(key=lambda f: (f.path, f.line, f.column, f.rule_id))
    return deduped


def _scan_single_file_unified(
    java_file: Path,
    raw_bytes: bytes,
    source_text: str,
    base_dir: Path,
    rules: dict[str, RuleMeta],
    enabled_econ: list[str],
    auth_cfg: dict[str, Any],
    auth_index: dict[str, set[str]],
    sql_cfg: dict[str, Any],
    parser_backend: str,
) -> list[Finding]:
    rel_path = _relative_posix(java_file, base_dir)
    source_lines = source_text.splitlines()
    file_findings: list[Finding] = []
    if enabled_econ:
        econ_raw = economy_engine.scan_java_file(
            java_file, source_bytes=raw_bytes, config={"rules": enabled_econ}
        )
        file_findings.extend(_adapt_economy_findings(econ_raw, rel_path, source_lines, rules))
    if any(rules.get(r) and rules[r].enabled for r in _AUTH_COMBAT_RULES):
        ac_raw = auth_combat_engine.scan_file(
            str(java_file),
            source_text,
            auth_cfg,
            index=auth_index,
            parser_backend=parser_backend,
        )
        file_findings.extend(_adapt_auth_combat_findings(ac_raw, rel_path, source_lines, rules))
        file_findings.extend(_run_generic_auth_combat_supplement(source_text, rel_path, rules))
    if rules.get("AC-004") and rules["AC-004"].enabled:
        sql_raw = sql_engine.scan_java_file(java_file, raw_bytes, sql_cfg)
        file_findings.extend(_adapt_sql_findings(sql_raw, rel_path, source_lines, rules))
    return file_findings


def scan_files_unified(
    java_files: Sequence[Path],
    base_dir: Path,
    rules: dict[str, RuleMeta],
    engine_name: str = "python_fallback",
) -> list[Finding]:
    auth_cfg = auth_combat_engine.load_config()
    sql_cfg = sql_engine.load_config()
    if engine_name == "python_fallback":
        sql_cfg = dict(sql_cfg)
        sql_cfg["_force_backend"] = "stdlib_fallback"
    parser_backend = "tree_sitter" if engine_name == "tree_sitter" else "fallback"
    enabled_econ = [rid for rid in _ECONOMY_RULES if rules.get(rid) and rules[rid].enabled]

    loaded: list[tuple[Path, bytes, str]] = []
    index_pairs: list[tuple[str, str]] = []
    for jf in java_files:
        raw = jf.read_bytes()
        text = raw.decode("utf-8", errors="replace")
        loaded.append((jf, raw, text))
        index_pairs.append((str(jf), text))
    auth_index = auth_combat_engine._build_index_from_files(index_pairs, auth_cfg)

    all_findings: list[Finding] = []
    for jf, raw, text in loaded:
        all_findings.extend(
            _scan_single_file_unified(
                jf, raw, text, base_dir, rules, enabled_econ,
                auth_cfg, auth_index, sql_cfg, parser_backend,
            )
        )
    return _dedupe_and_sort(all_findings)
