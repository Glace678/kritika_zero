#!/usr/bin/env python3
# 【模块职责】提供 L103 P0 无界容器预分配 OOM 与无边界字节数组读的增量阻断门禁及最小复现载荷生成器。
# 【上游入口与下游输出】扫描 server-source/src/main/java 并对比 l103_oom_bounds_baseline.json，输出 JSON/Markdown 报告与 CI 退出码。
# 【线程模型与不变量】单进程纯只读静态分析，严禁修改目标源码；仅新增基线外 P0 缺陷触发非零退出码，已收敛基线项只提示不阻断。
# 【安全修改指南】调整规则或基线格式后运行 python3 -m unittest discover -s tools/protocol_auditor -p "test_l103_oom_bounds_gate.py" -v。

from __future__ import annotations

import argparse
from dataclasses import asdict, dataclass
import json
from pathlib import Path
import re
import sys
import time
from typing import Dict, List, Optional, Sequence, Set, Tuple

SCRIPT_DIR = Path(__file__).resolve().parent
if str(SCRIPT_DIR) not in sys.path:
    sys.path.insert(0, str(SCRIPT_DIR))

from l103_wire_rules import JavaMethod, extract_methods, strip_comments_preserve_lines

DEFECT_P0_OOM = "P0_UNBOUNDED_PREALLOC"
DEFECT_P0_BOUNDS = "P0_UNCHECKED_BOUNDS_READ"

ARRAY_TYPE_TAG = 14652
MAP_TYPE_TAG = 52878
WRITE_METHOD_PREFIXES = ("write", "put", "patch", "encode", "set")

DEFAULT_REPO_ROOT = SCRIPT_DIR.parent.parent
DEFAULT_SOURCE_ROOT = DEFAULT_REPO_ROOT / "server-source" / "src" / "main" / "java"
DEFAULT_BASELINE_PATH = SCRIPT_DIR / "l103_oom_bounds_baseline.json"

_READER_ASSIGN_RE = re.compile(
    r"(?:(?:final\s+)?(?:int|long|short)\s+)?(\w+)\s*=\s*"
    r"(?:\(\s*(?:int|long)\s*\)\s*)?(\w+)\.(u32|u16|i32)\s*\(\s*\)"
)
_ALLOC_VAR_RE = re.compile(
    r"new\s+(?:java\.util\.)?(ArrayList|LinkedHashMap|HashMap)\s*<[^>]*>\s*\(\s*"
    r"(?:\(\s*int\s*\)\s*)?(?:Math\.max\s*\(\s*0\s*,\s*)?([A-Za-z_]\w*)\s*\)?\s*\)"
)
_ALLOC_INLINE_RE = re.compile(
    r"new\s+(?:java\.util\.)?(ArrayList|LinkedHashMap|HashMap)\s*<[^>]*>\s*\(\s*"
    r"(?:\(\s*int\s*\)\s*)?(\w+)\.(u32|u16|i32)\s*\(\s*\)\s*\)"
)
_RAW_IDX_RE = re.compile(
    r"(?<!\w)(\w+)\s*\[\s*(\w+)\s*\+\s*([1-3])\s*\](?!\s*=[^=])"
)
_BYTE_PARAM_RE = re.compile(r"\bbyte\s*\[\s*\]\s+(\w+)")
_INT_PARAM_RE = re.compile(r"\bint\s+(\w+)")
_INT_CONST_RE = re.compile(
    r"\bstatic\s+final\s+int\s+(\w+)\s*=\s*(0x[0-9A-Fa-f]+|\d+)\s*;"
)
_EXPECT_HDR_RE = re.compile(
    r"expectHeader\s*\(\s*\w+\s*,\s*(\w+|\d+)\s*,\s*[\w.]*(ARRAY_TYPE_TAG|MAP_TYPE_TAG)"
)
_TAG_CMP_RE = re.compile(r"!=\s*([A-Z][A-Z0-9_]+)")


@dataclass(frozen=True)
class GateFinding:
    relative_path: str
    method_name: str
    defect_class: str
    line: int
    end_line: int
    evidence: str
    repro_hex: str
    repro_note: str
    detail: str

    def fingerprint(self) -> Tuple[str, str, str]:
        return (self.relative_path, self.method_name, self.defect_class)

    def to_dict(self) -> Dict[str, object]:
        return asdict(self)


@dataclass(frozen=True)
class BaselineEntry:
    relative_path: str
    method_name: str
    defect_class: str
    repro_hex: str
    repro_note: str

    def fingerprint(self) -> Tuple[str, str, str]:
        return (self.relative_path, self.method_name, self.defect_class)

    def to_dict(self) -> Dict[str, object]:
        return asdict(self)


def _u16_le_hex(value: int) -> str:
    return f"{value & 0xFF:02X} {(value >> 8) & 0xFF:02X}"


def _parse_int_constants(clean_text: str) -> Dict[str, int]:
    return {
        match.group(1): int(match.group(2), 0)
        for match in _INT_CONST_RE.finditer(clean_text)
    }


def _has_container_guard(var: str, segment: str) -> bool:
    if re.search(r"\b(?:validateElementCount|readContainerSize)\s*\(", segment):
        return True
    escaped = re.escape(var)
    if re.search(r"\bMAX_[A-Z0-9_]+\b", segment) and re.search(rf"\b{escaped}\b", segment):
        return True
    if re.search(r"\.remaining\s*\(\s*\)", segment) and re.search(rf"\b{escaped}\b", segment):
        return True
    upper_cmp = (
        rf"\b{escaped}\b\s*(?:>|>=|<=|<)\s*(?:0x[0-9A-Fa-f]+|\d{{2,}}|MAX_\w+)"
        rf"|Math\.min\s*\([^)]*\b{escaped}\b"
    )
    return bool(re.search(upper_cmp, segment))


def _infer_field_tag(method_body: str, constants: Dict[str, int]) -> int:
    hdr = _EXPECT_HDR_RE.search(method_body)
    if hdr:
        token = hdr.group(1)
        if token.isdigit():
            return int(token)
        if token in constants:
            return constants[token]
    for match in _TAG_CMP_RE.finditer(method_body):
        if match.group(1) in constants:
            return constants[match.group(1)]
    return 0


def _resolve_oom_repro(
    method_body: str,
    reader_method: str,
    container_kind: str,
    constants: Dict[str, int],
) -> Tuple[str, str]:
    count_hex = "FF FF" if reader_method == "u16" else "FF FF FF 7F"
    type_tag = 0
    if "ARRAY_TYPE_TAG" in method_body:
        type_tag = ARRAY_TYPE_TAG
    elif "MAP_TYPE_TAG" in method_body:
        type_tag = MAP_TYPE_TAG
    field_tag = _infer_field_tag(method_body, constants)
    if type_tag:
        prefix = f"{_u16_le_hex(field_tag)} {_u16_le_hex(type_tag)}"
        return (
            f"{prefix} {count_hex}",
            f"8-byte wire payload: tag(0x{field_tag:04X}) + typeTag(0x{type_tag:04X}) + {reader_method} max -> {container_kind} OOM",
        )
    return (
        f"00 00 00 00 {count_hex}",
        f"Minimal header with {reader_method} max count targeting {container_kind} pre-allocation",
    )


def _build_oom_finding(
    rel_path: str,
    method: JavaMethod,
    line_no: int,
    line: str,
    container_kind: str,
    reader_method: str,
    detail: str,
    repro: Tuple[str, str],
) -> GateFinding:
    return GateFinding(
        relative_path=rel_path,
        method_name=method.name,
        defect_class=DEFECT_P0_OOM,
        line=line_no,
        end_line=line_no,
        evidence=line.strip(),
        repro_hex=repro[0],
        repro_note=repro[1],
        detail=detail,
    )


def _scan_method_oom(
    rel_path: str, method: JavaMethod, constants: Dict[str, int]
) -> List[GateFinding]:
    findings: List[GateFinding] = []
    tainted: Dict[str, Tuple[int, str]] = {}
    body_text = "\n".join(method.body_lines)
    for offset, line in enumerate(method.body_lines):
        line_no = method.start_line + offset
        inline = _ALLOC_INLINE_RE.search(line)
        if inline:
            repro = _resolve_oom_repro(body_text, inline.group(3), inline.group(1), constants)
            detail = f"new {inline.group(1)}<>({inline.group(2)}.{inline.group(3)}())"
            findings.append(_build_oom_finding(rel_path, method, line_no, line, inline.group(1), inline.group(3), detail, repro))
            continue
        assign = _READER_ASSIGN_RE.search(line)
        if assign and not _has_container_guard(assign.group(1), line):
            tainted[assign.group(1)] = (offset, assign.group(3))
        alloc = _ALLOC_VAR_RE.search(line)
        if not alloc or alloc.group(2) not in tainted:
            continue
        assign_off, rmethod = tainted[alloc.group(2)]
        segment = "\n".join(method.body_lines[assign_off : offset + 1])
        if _has_container_guard(alloc.group(2), segment):
            continue
        repro = _resolve_oom_repro(body_text, rmethod, alloc.group(1), constants)
        detail = f"new {alloc.group(1)}<>({alloc.group(2)}) from reader.{rmethod}()"
        findings.append(_build_oom_finding(rel_path, method, line_no, line, alloc.group(1), rmethod, detail, repro))
    return findings


def _is_write_method(method_name: str, body: str, byte_params: Set[str]) -> bool:
    if method_name.lower().startswith(WRITE_METHOD_PREFIXES):
        return True
    return any(
        re.search(rf"\b{re.escape(arr)}\s*\[[^\]]+\]\s*=(?!=)", body)
        for arr in byte_params
    )


def _missing_bounds_guards(body: str, arr_var: str, idx_var: str) -> List[str]:
    if "Objects.checkFromIndexSize" in body:
        return []
    esc_arr, esc_idx = re.escape(arr_var), re.escape(idx_var)
    missing: List[str] = []
    if not re.search(
        rf"\b{esc_arr}\b\s*[!=]=\s*null|\bnull\s*[!=]=\s*{esc_arr}\b|requireNonNull\s*\(\s*{esc_arr}\b",
        body,
    ):
        missing.append("null")
    if not re.search(
        rf"\b{esc_idx}\b\s*(?:<\s*0|>=\s*0)|\b0\s*(?:>|<=)\s*{esc_idx}\b", body
    ):
        missing.append("negative_offset")
    if not re.search(rf"\b{esc_arr}\.length\b", body):
        missing.append("length")
    return missing


def _scan_method_bounds(rel_path: str, method: JavaMethod) -> Optional[GateFinding]:
    byte_params = set(_BYTE_PARAM_RE.findall(method.params))
    int_params = set(_INT_PARAM_RE.findall(method.params))
    if not byte_params or not int_params:
        return None
    body = "\n".join(method.body_lines)
    if "0xFF" not in body and "255" not in body and "<<" not in body:
        return None
    if _is_write_method(method.name, body, byte_params):
        return None
    matched = [
        (m.group(1), m.group(2), int(m.group(3)))
        for m in _RAW_IDX_RE.finditer(body)
        if m.group(1) in byte_params and m.group(2) in int_params
    ]
    if not matched:
        return None
    arr_var, idx_var, _ = matched[0]
    width = max(d for a, i, d in matched if a == arr_var and i == idx_var) + 1
    missing = _missing_bounds_guards(body, arr_var, idx_var)
    if not missing:
        return None
    repro_hex = "01 02" if width >= 4 else "01"
    repro_note = f"{len(repro_hex.split())}-byte truncated payload for {width}-byte {arr_var}[{idx_var}..+{width - 1}] read"
    return GateFinding(
        relative_path=rel_path,
        method_name=method.name,
        defect_class=DEFECT_P0_BOUNDS,
        line=method.start_line,
        end_line=method.end_line,
        evidence=method.body_lines[0].strip(),
        repro_hex=repro_hex,
        repro_note=repro_note,
        detail=f"missing bounds guards ({', '.join(missing)}) on {arr_var}[{idx_var}..+{width - 1}]",
    )


def _needs_scan(raw_text: str) -> Tuple[bool, bool]:
    maybe_oom = (
        "ArrayList<" in raw_text or "LinkedHashMap<" in raw_text or "HashMap<" in raw_text
    ) and (".u32(" in raw_text or ".u16(" in raw_text or ".i32(" in raw_text)
    maybe_bounds = ("byte[]" in raw_text or "byte [" in raw_text) and (
        "0xFF" in raw_text or "255" in raw_text or "<<" in raw_text
    )
    return maybe_oom, maybe_bounds


def scan_java_text(rel_path: str, text: str) -> List[GateFinding]:
    """Scan a single Java source text for P0 OOM and unbounded byte[] reads."""
    maybe_oom, maybe_bounds = _needs_scan(text)
    if not maybe_oom and not maybe_bounds:
        return []
    clean = strip_comments_preserve_lines(text)
    constants = _parse_int_constants(clean) if maybe_oom else {}
    findings: List[GateFinding] = []
    for method in extract_methods(clean):
        if maybe_oom:
            findings.extend(_scan_method_oom(rel_path, method, constants))
        if maybe_bounds:
            hit = _scan_method_bounds(rel_path, method)
            if hit is not None:
                findings.append(hit)
    return findings


def _relative_label(file_path: Path, source_root: Path, repo_root: Optional[Path]) -> str:
    if repo_root is not None:
        try:
            return file_path.relative_to(repo_root).as_posix()
        except ValueError:
            pass
    return file_path.relative_to(source_root).as_posix()


def scan_directory(
    source_root: Path, repo_root: Optional[Path] = DEFAULT_REPO_ROOT
) -> Tuple[int, List[GateFinding], float]:
    """Scan all Java files under source_root and return (file_count, findings, elapsed_sec)."""
    t0 = time.perf_counter()
    resolved_root = source_root.resolve()
    resolved_repo = repo_root.resolve() if repo_root is not None else None
    java_files = sorted(resolved_root.rglob("*.java"))
    findings: List[GateFinding] = []
    for java_file in java_files:
        text = java_file.read_text(encoding="utf-8", errors="replace")
        rel_path = _relative_label(java_file, resolved_root, resolved_repo)
        findings.extend(scan_java_text(rel_path, text))
    findings.sort(key=lambda item: (item.defect_class, item.relative_path, item.method_name, item.line))
    return len(java_files), findings, time.perf_counter() - t0


def load_baseline(baseline_path: Path) -> List[BaselineEntry]:
    """Load method-fingerprint baseline entries from JSON."""
    payload = json.loads(baseline_path.read_text(encoding="utf-8"))
    return [
        BaselineEntry(
            relative_path=str(row["relative_path"]),
            method_name=str(row["method_name"]),
            defect_class=str(row["defect_class"]),
            repro_hex=str(row.get("repro_hex", "")),
            repro_note=str(row.get("repro_note", "")),
        )
        for row in payload.get("entries", [])
    ]


def evaluate_gate(
    findings: Sequence[GateFinding], baseline: Sequence[BaselineEntry]
) -> Dict[str, object]:
    """Compare live findings against baseline fingerprints."""
    baseline_map = {entry.fingerprint(): entry for entry in baseline}
    live_keys = {item.fingerprint() for item in findings}
    new_defects = [item for item in findings if item.fingerprint() not in baseline_map]
    known_defects = [item for item in findings if item.fingerprint() in baseline_map]
    converged = [entry for entry in baseline if entry.fingerprint() not in live_keys]
    return {
        "gate_status": "FAIL" if new_defects else "PASS",
        "summary": {
            "live_total": len(findings),
            "live_oom": sum(1 for f in findings if f.defect_class == DEFECT_P0_OOM),
            "live_bounds": sum(1 for f in findings if f.defect_class == DEFECT_P0_BOUNDS),
            "baseline_total": len(baseline),
            "new_p0_defects": len(new_defects),
            "known_baseline_hits": len(known_defects),
            "converged_for_baseline_shrink": len(converged),
        },
        "new_defects": [item.to_dict() for item in new_defects],
        "known_defects": [item.to_dict() for item in known_defects],
        "converged_entries": [
            {**entry.to_dict(), "convergence_status": "已收敛待收缩基线"}
            for entry in converged
        ],
    }


def render_markdown(report: Dict[str, object], files_scanned: int, elapsed_sec: float) -> str:
    """Render concise Markdown summary of incremental gate evaluation."""
    summary = report["summary"]
    lines = [
        "# L103 P0 OOM & Unbounded Read Incremental Gate Report",
        "",
        f"- Gate Status: **{report['gate_status']}**",
        f"- Files Scanned: `{files_scanned}` in `{elapsed_sec:.3f}s`",
        f"- Live P0 OOM: `{summary['live_oom']}` | Live P0 Bounds Read: `{summary['live_bounds']}`",
        f"- New P0 Regressions: `{summary['new_p0_defects']}` | Converged (已收敛待收缩基线): `{summary['converged_for_baseline_shrink']}`",
        "",
    ]
    if report["new_defects"]:
        lines.append("## New P0 Defects (Blocking)")
        for item in report["new_defects"]:
            lines.append(
                f"- `[{item['defect_class']}]` `{item['relative_path']}:{item['line']}` "
                f"`{item['method_name']}` | repro: `{item['repro_hex']}` ({item['repro_note']})"
            )
        lines.append("")
    if report["converged_entries"]:
        lines.append("## Converged Baseline Entries (已收敛待收缩基线)")
        for item in report["converged_entries"]:
            lines.append(
                f"- `[{item['defect_class']}]` `{item['relative_path']}` "
                f"`{item['method_name']}` — 已收敛待收缩基线"
            )
        lines.append("")
    return "\n".join(lines)


def build_parser() -> argparse.ArgumentParser:
    parser = argparse.ArgumentParser(
        description="L103 incremental P0 OOM & unbounded byte[] read gate."
    )
    parser.add_argument("--source-root", type=Path, default=DEFAULT_SOURCE_ROOT)
    parser.add_argument("--repo-root", type=Path, default=DEFAULT_REPO_ROOT)
    parser.add_argument("--baseline", type=Path, default=DEFAULT_BASELINE_PATH)
    parser.add_argument("--json-out", type=Path, default=None)
    parser.add_argument("--md-out", type=Path, default=None)
    return parser


def main(argv: Sequence[str] | None = None) -> int:
    args = build_parser().parse_args(argv)
    if not args.source_root.is_dir():
        print(f"Error: source root not found: {args.source_root}", file=sys.stderr)
        return 2
    if not args.baseline.is_file():
        print(f"Error: baseline file not found: {args.baseline}", file=sys.stderr)
        return 2
    files_scanned, findings, elapsed = scan_directory(args.source_root, args.repo_root)
    report = evaluate_gate(findings, load_baseline(args.baseline))
    report["files_scanned"] = files_scanned
    report["elapsed_seconds"] = round(elapsed, 4)
    markdown = render_markdown(report, files_scanned, elapsed)
    if args.json_out is not None:
        args.json_out.parent.mkdir(parents=True, exist_ok=True)
        args.json_out.write_text(json.dumps(report, ensure_ascii=False, indent=2) + "\n", encoding="utf-8")
    if args.md_out is not None:
        args.md_out.parent.mkdir(parents=True, exist_ok=True)
        args.md_out.write_text(markdown, encoding="utf-8")
    if args.json_out is None and args.md_out is None:
        print(markdown)
    return 1 if report["gate_status"] == "FAIL" else 0


if __name__ == "__main__":
    raise SystemExit(main())
