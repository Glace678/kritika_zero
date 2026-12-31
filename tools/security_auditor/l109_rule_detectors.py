# 【模块职责】实现 AC-002（鉴权与状态守卫绕过）和 AC-003（客户端信任边界与污点追踪）单文件检测逻辑。
# 【上游入口与下游输出】由 l109_rules_auth_combat 调用；输入 ParsedFile 与规则配置，输出标准化告警字典列表。
# 【线程模型与不变量】纯函数无副作用与全局可变状态，遵循 S2C 观察器与权威战斗结算豁免边界。
# 【安全修改指南】保持单函数不超过 50 行与三层嵌套以内，变更后运行 l109_test_auth_combat_rules.py。
from __future__ import annotations

import re
from typing import Any, Dict, List, Optional, Set, Tuple

from l109_java_parser import MethodInfo, ParsedFile, strip_java_comments_and_strings

UPLINKS_REF_RE = re.compile(r"\b([A-Za-z_][A-Za-z0-9_]*)::([A-Za-z_][A-Za-z0-9_]*)\b")
_HEX_LITERAL_RE = re.compile(r"\b0[xX][0-9A-Fa-f]{2,}\b")
_GRANT_GM_CALL_RE = re.compile(r"\b(?:LiveGmOperator\.)?grantGmRole\s*\(")
_UNREG_BRANCH_RE = re.compile(r"(?:==\s*Preparation\.UNREGISTERED|case\s+UNREGISTERED)\b")
_TARGET_ACTION_RUN_RE = re.compile(r"\btarget\.action\(\)\.run\s*\(")
_ON_MOVEMENT_STMT_RE = re.compile(r"^\s*[A-Za-z0-9_.]+\.onMovementUplink\s*\([^;]*\)\s*;")
_FAIRPLAY_CHECK_RE = re.compile(r"\bFairPlayReportBridge\.check[A-Za-z0-9_]*\s*\(")
_ENFORCE_CALL_RE = re.compile(r"\bFairPlayReportBridge\.enforceReportsEnabled\s*\(\s*\)")
_ENFORCE_VAR_RE = re.compile(r"\bboolean\s+([A-Za-z_][A-Za-z0-9_]*)\s*=\s*[^;]*enforceReportsEnabled\s*\(\s*\)")
_SWITCH_CASE_CALL_RE = re.compile(r'case\s+"([a-zA-Z0-9_-]+)"\s*->\s*([A-Za-z_][A-Za-z0-9_]*)\s*\(')
_TAINT_DECL_RE = re.compile(
    r"\b(?:final\s+)?(?:int|long|float|double|boolean|var|float\[\]|double\[\])\s+"
    r"([A-Za-z_][A-Za-z0-9_]*)\s*=\s*([^;]+);"
)
_TAINT_ASSIGN_RE = re.compile(r"^\s*([A-Za-z_][A-Za-z0-9_]*)\s*=\s*([^;]+);")
_SINK_CALL_PATTERNS: Tuple[Tuple[str, re.Pattern[str]], ...] = (
    ("scenePosition", re.compile(r"\.scenePosition\s*\(([^)]+)")),
    ("lastPosition", re.compile(r"\.lastPosition\s*=\s*([^;]+)")),
    ("combatPlayerHp", re.compile(r"\.combatPlayerHp\s*\(([^)]+)")),
    ("combatPlayerMp", re.compile(r"\.combatPlayerMp\s*\(([^)]+)")),
    ("damageTarget", re.compile(r"\bdamageTarget\s*\(([^;]+)")),
    ("recordVerifiedPositionSync", re.compile(r"\brecordVerifiedPositionSync\s*\(([^;]+)")),
    ("cooldown", re.compile(r"(?:\.setCooldown\s*\(([^)]+)|\.cooldown(?:Ms)?\s*=\s*([^;]+))")),
    ("crit", re.compile(r"(?:\.setCrit[A-Za-z]*\s*\(([^)]+)|\.crit(?:Rate|Damage|Chance)\s*=\s*([^;]+))")),
)


def make_finding(
    rule_id: str,
    sub_rule: str,
    severity: str,
    file_path: str,
    start_line: int,
    end_line: int,
    symbol: str,
    message: str,
    remediation: str,
    evidence: str = "",
) -> Dict[str, Any]:
    return {
        "rule_id": rule_id,
        "sub_rule": sub_rule,
        "severity": severity,
        "file": file_path.replace("\\", "/"),
        "start_line": int(start_line),
        "end_line": int(end_line),
        "symbol": symbol,
        "message": message,
        "remediation": remediation,
        "evidence": evidence.strip(),
    }


def _line_in_body(body_text: str, body_start_line: int, needle_idx: int) -> int:
    return body_start_line + body_text.count("\n", 0, needle_idx)


def _line_text(parsed: ParsedFile, line_no: int) -> str:
    return parsed.lines[line_no - 1] if 1 <= line_no <= len(parsed.lines) else ""


def _is_cli_or_test_path(path: str, ac002_cfg: Dict[str, Any]) -> bool:
    norm = path.replace("\\", "/")
    if "l109_fixtures/" in norm or "L109_" in norm:
        return False
    return any(marker in norm for marker in ac002_cfg.get("cli_or_test_path_markers", []))


def is_handler_or_admin_file(parsed: ParsedFile, ac002_cfg: Dict[str, Any]) -> bool:
    norm = parsed.path.replace("\\", "/")
    if any(seg in norm for seg in ac002_cfg.get("target_path_segments", [])):
        return True
    if parsed.package.endswith((".handler", ".admin")):
        return True
    return "ac002" in norm.lower()


def called_by_uplinks_in_file(parsed: ParsedFile, uplinks_targets: Set[str]) -> Set[str]:
    delegated: Set[str] = set()
    local_uplinks: Set[str] = set(uplinks_targets)
    full_text = "\n".join(parsed.lines)
    if "UnifiedOpcodeDispatcher" in full_text or "UPLINKS" in full_text:
        for cls_name, meth_name in UPLINKS_REF_RE.findall(full_text):
            local_uplinks.add(f"{cls_name}.{meth_name}")
    for method in parsed.methods:
        if f"{method.class_name}.{method.name}" not in local_uplinks:
            continue
        masked = strip_java_comments_and_strings(method.body_text)
        for other in parsed.methods:
            if other.class_name == method.class_name and other.name != method.name:
                if re.search(rf"\b{re.escape(other.name)}\s*\(", masked):
                    delegated.add(f"{other.class_name}.{other.name}")
    return delegated


def check_ac002a_method(
    parsed: ParsedFile,
    method: MethodInfo,
    ac002_cfg: Dict[str, Any],
    delegated_helpers: Set[str],
) -> Optional[Dict[str, Any]]:
    qual = f"{method.class_name}.{method.name}"
    if not method.is_public or method.class_name in ac002_cfg.get("allowlisted_classes", []):
        return None
    if method.name in ac002_cfg.get("allowlisted_methods", []):
        return None
    if qual in ac002_cfg.get("central_guard_methods", []) or qual in delegated_helpers:
        return None

    masked = strip_java_comments_and_strings(method.body_text)
    if "Session" in method.param_types:
        if any(tok in masked for tok in ac002_cfg.get("session_guard_tokens", [])):
            return None
        if method.is_static and len(method.body_text.splitlines()) <= 10 and "executeInGameCommand(" in masked:
            return None
        return make_finding(
            "AC-002",
            "AC-002a",
            "HIGH",
            parsed.path,
            method.start_line,
            method.end_line,
            qual,
            f"Public Session entrypoint {qual} bypasses dispatchTarget and lacks isActiveAccountOwner()/session ownership guard.",
            "Route through GameHandler.dispatchTarget or enforce isRevoked() + isActiveAccountOwner() before execution.",
            method.signature_text,
        )
    if "HttpExchange" in method.param_types:
        if any(tok in masked for tok in ac002_cfg.get("http_guard_tokens", [])):
            return None
        return make_finding(
            "AC-002",
            "AC-002a",
            "HIGH",
            parsed.path,
            method.start_line,
            method.end_line,
            qual,
            f"Public HttpExchange entrypoint {qual} lacks auth.validate() or AdminAuth.Role check.",
            "Route through AdminControlPlane.dispatch with auth.validate() and explicit AdminAuth.Role verification.",
            method.signature_text,
        )
    return None


def check_ac002b_method(parsed: ParsedFile, method: MethodInfo) -> List[Dict[str, Any]]:
    findings: List[Dict[str, Any]] = []
    qual = f"{method.class_name}.{method.name}"
    masked = strip_java_comments_and_strings(method.body_text)
    unreg_match = _UNREG_BRANCH_RE.search(masked)
    if unreg_match is not None:
        dispatch_idx = masked.find("dispatchTarget(")
        if dispatch_idx == -1 or unreg_match.start() < dispatch_idx:
            branch_line = _line_in_body(method.body_text, method.body_start_line, unreg_match.start())
            findings.append(
                make_finding(
                    "AC-002",
                    "AC-002b",
                    "HIGH",
                    parsed.path,
                    branch_line,
                    min(method.end_line, branch_line + 3),
                    qual,
                    f"{qual} handles Preparation.UNREGISTERED before dispatchTarget(), bypassing ownership and loading-gate checks.",
                    "Enforce isActiveAccountOwner() and loading-gate guards before executing unregistered target actions.",
                    _line_text(parsed, branch_line),
                )
            )
    if method.name != "dispatchTarget" and _TARGET_ACTION_RUN_RE.search(masked) is not None:
        if "isActiveAccountOwner(" not in masked or "gate().isOpen()" not in masked:
            findings.append(
                make_finding(
                    "AC-002",
                    "AC-002b",
                    "HIGH",
                    parsed.path,
                    method.start_line,
                    method.end_line,
                    qual,
                    f"{qual} invokes target.action().run(...) outside dispatchTarget without ownership and loading-gate checks.",
                    "Delegate target execution to dispatchTarget or enforce all centralized session/character/loading guards.",
                    method.signature_text,
                )
            )
    return findings


def check_ac002c_and_d(parsed: ParsedFile, ac002_cfg: Dict[str, Any]) -> List[Dict[str, Any]]:
    findings: List[Dict[str, Any]] = []
    methods_by_name = {m.name: m for m in parsed.methods}
    is_cli_or_test = _is_cli_or_test_path(parsed.path, ac002_cfg)
    audit_markers = tuple(ac002_cfg.get("admin_audit_markers", []))
    audit_classes = set(ac002_cfg.get("admin_audit_classes", []))

    for method in parsed.methods:
        qual = f"{method.class_name}.{method.name}"
        masked = strip_java_comments_and_strings(method.body_text)
        if not is_cli_or_test and method.name != "grantGmRole":
            call_match = _GRANT_GM_CALL_RE.search(masked)
            if call_match is not None:
                call_line = _line_in_body(method.body_text, method.body_start_line, call_match.start())
                findings.append(
                    make_finding(
                        "AC-002",
                        "AC-002c",
                        "HIGH",
                        parsed.path,
                        call_line,
                        call_line,
                        qual,
                        f"Non-CLI method {qual} directly invokes LiveGmOperator.grantGmRole(...).",
                        "Restrict grantGmRole to verified SUPER_ADMIN/CLI operators with explicit RBAC and audit checks.",
                        _line_text(parsed, call_line),
                    )
                )
        if method.class_name in audit_classes and (
            '"/gm"' in method.body_text or "isGmCommandPrefix(" in method.body_text or '"/api/gm"' in method.body_text
        ):
            findings.extend(_check_unaudited_gm_cases(parsed, method, methods_by_name, audit_markers))
        if method.name == "isPreCharacterAllowed":
            for hex_match in _HEX_LITERAL_RE.finditer(masked):
                hex_line = _line_in_body(method.body_text, method.body_start_line, hex_match.start())
                findings.append(
                    make_finding(
                        "AC-002",
                        "AC-002d",
                        "MEDIUM",
                        parsed.path,
                        hex_line,
                        hex_line,
                        qual,
                        f"Unnamed hexadecimal literal {hex_match.group(0)} in {qual} pre-character allowlist.",
                        "Replace raw hex opcode literal with a named OP_* constant and document pre-character justification.",
                        _line_text(parsed, hex_line),
                    )
                )
    return findings


def _check_unaudited_gm_cases(
    parsed: ParsedFile,
    method: MethodInfo,
    methods_by_name: Dict[str, MethodInfo],
    audit_markers: Tuple[str, ...],
) -> List[Dict[str, Any]]:
    hits: List[Dict[str, Any]] = []
    for case_match in _SWITCH_CASE_CALL_RE.finditer(method.body_text):
        subcmd, helper_name = case_match.group(1), case_match.group(2)
        helper = methods_by_name.get(helper_name)
        if helper is None or any(marker in helper.body_text for marker in audit_markers):
            continue
        case_line = _line_in_body(method.body_text, method.body_start_line, case_match.start())
        hits.append(
            make_finding(
                "AC-002",
                "AC-002c",
                "MEDIUM",
                parsed.path,
                min(case_line, helper.start_line),
                max(case_line, helper.end_line),
                f"{method.class_name}.{helper.name}",
                f"Privileged GM subcommand '{subcmd}' ({helper.name}) executes without audit logging.",
                "Record an audit entry via appendAudit/recordConsoleEvent for every GM subcommand execution.",
                case_match.group(0),
            )
        )
    return hits


def is_s2c_or_safe_exempt(method: MethodInfo, ac003_cfg: Dict[str, Any], s2c_classes: Set[str]) -> bool:
    if method.class_name in s2c_classes:
        return True
    if any(method.class_name.endswith(sfx) for sfx in ac003_cfg.get("s2c_exempt_class_suffixes", [])):
        return True
    if method.name in ac003_cfg.get("s2c_exempt_method_names", []):
        return True
    prefixes = tuple(ac003_cfg.get("s2c_exempt_method_prefixes", []))
    suffixes = tuple(ac003_cfg.get("s2c_exempt_method_suffixes", []))
    if prefixes and suffixes and method.name.startswith(prefixes) and method.name.endswith(suffixes):
        return True
    safe_methods = ac003_cfg.get("safe_combat_methods", [])
    return method.name in safe_methods or f"{method.class_name}.{method.name}" in safe_methods


def check_ac003a_soft_gate(parsed: ParsedFile, method: MethodInfo) -> Optional[Dict[str, Any]]:
    masked = strip_java_comments_and_strings(method.body_text)
    if _FAIRPLAY_CHECK_RE.search(masked) is None or _ENFORCE_CALL_RE.search(masked) is None:
        return None
    has_soft_if = bool(re.search(r"if\s*\([^)]*allowedEvent\s*\(\s*\)[^)]*enforceReportsEnabled\s*\(\s*\)", masked))
    if not has_soft_if:
        for var in _ENFORCE_VAR_RE.findall(masked):
            if re.search(rf"if\s*\([^)]*allowedEvent\s*\(\s*\)[^)]*\b{re.escape(var)}\b", masked):
                has_soft_if = True
                break
    sink_names = ("scenePosition(", "lastPosition", "combatPlayerHp(", "combatPlayerMp(", "recordVerifiedPositionSync(")
    if not has_soft_if or not any(sink in masked for sink in sink_names):
        return None
    return make_finding(
        "AC-003",
        "AC-003a",
        "HIGH",
        parsed.path,
        method.start_line,
        method.end_line,
        f"{method.class_name}.{method.name}",
        f"{method.class_name}.{method.name} gates FairPlayReportBridge rejection on enforceReportsEnabled() soft switch before writing authoritative state.",
        "Reject invalid FairPlay Signal unconditionally before mutating scenePosition/lastPosition/HP/MP.",
        method.signature_text,
    )


def check_ac003b_ignored_uplink(parsed: ParsedFile, method: MethodInfo) -> Optional[Dict[str, Any]]:
    uplink_line: Optional[int] = None
    overwrite_line: Optional[int] = None
    for idx, raw_line in enumerate(method.body_text.splitlines()):
        if uplink_line is None and _ON_MOVEMENT_STMT_RE.match(raw_line):
            uplink_line = method.body_start_line + idx
            continue
        if uplink_line is not None and ("recordVerifiedPositionSync(" in raw_line or ".scenePosition(" in raw_line):
            overwrite_line = method.body_start_line + idx
            break
    if uplink_line is None or overwrite_line is None:
        return None
    return make_finding(
        "AC-003",
        "AC-003b",
        "HIGH",
        parsed.path,
        uplink_line,
        overwrite_line,
        f"{method.class_name}.{method.name}",
        f"{method.class_name}.{method.name} ignores onMovementUplink(...) return value and subsequently overwrites authoritative position state.",
        "Inspect the boolean/result returned by onMovementUplink and skip position sync when rejected.",
        _line_text(parsed, uplink_line),
    )


def _update_tainted_vars(line: str, taint_sources: Tuple[str, ...], tainted: Set[str]) -> None:
    match = _TAINT_DECL_RE.search(line) or _TAINT_ASSIGN_RE.match(line)
    if match is None:
        return
    var_name, rhs = match.group(1), match.group(2)
    if any(src in rhs for src in taint_sources) or any(re.search(rf"\b{re.escape(tv)}\b", rhs) for tv in tainted):
        tainted.add(var_name)


def check_ac003c_taint(
    parsed: ParsedFile, method: MethodInfo, ac003_cfg: Dict[str, Any]
) -> Optional[Dict[str, Any]]:
    masked = strip_java_comments_and_strings(method.body_text)
    taint_sources = tuple(ac003_cfg.get("taint_sources", []))
    if not any(src in masked for src in taint_sources):
        return None
    if any(guard in masked for guard in ac003_cfg.get("authoritative_guards", [])):
        return None
    if (_FAIRPLAY_CHECK_RE.search(masked) is not None and _ENFORCE_CALL_RE.search(masked) is None) or (
        "FairPlayReportBridge.isWithinBounds(" in masked and "CombatReportValues.isFiniteVec3(" in masked
    ):
        return None

    tainted: Set[str] = set()
    has_restore = "try" in masked and "finally" in masked and "combatPlayerHp(" in masked and "combatPlayerMp(" in masked
    for idx, line in enumerate(method.body_text.splitlines()):
        _update_tainted_vars(line, taint_sources, tainted)
        for sink_name, sink_re in _SINK_CALL_PATTERNS:
            sink_match = sink_re.search(line)
            if sink_match is None:
                continue
            arg_text = next((g for g in sink_match.groups() if g is not None), "").strip()
            if not arg_text:
                continue
            if any(src in arg_text for src in taint_sources) or any(
                re.search(rf"\b{re.escape(tv)}\b", arg_text) for tv in tainted
            ):
                hit_line = method.body_start_line + idx
                if has_restore:
                    return make_finding(
                        "AC-003", "AC-003-mitigated", "INFO", parsed.path, hit_line, hit_line,
                        f"{method.class_name}.{method.name}",
                        f"Authoritative HP/MP restored in try/finally wrapper {method.class_name}.{method.name}.",
                        "No immediate action required; keep finally-block restoration intact.",
                        line,
                    )
                return make_finding(
                    "AC-003", "AC-003c", "HIGH", parsed.path, hit_line, hit_line,
                    f"{method.class_name}.{method.name}",
                    f"Client-decoded value flows to authoritative sink '{sink_name}' in {method.class_name}.{method.name} without DamageFormulaEngine/HitFeedbackValidator or hard FairPlay guard.",
                    "Compute combat/resource/position authoritatively on the server or enforce an unconditional FairPlay validation gate.",
                    line,
                )
    return None
