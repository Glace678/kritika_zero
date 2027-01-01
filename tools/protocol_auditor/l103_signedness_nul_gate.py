#!/usr/bin/env python3
# 【模块职责】扫描全仓 Java 协议解码器的有符号位宽扩展丢失与 UTF-16LE 末尾 NUL 校验缺口，生成最小复现字节流并执行基线门禁。
# 【上下游入口与输出】读取 server-source/src/main Java 源码与 l103_signedness_nul_baseline.json，输出结构化违规报告与非零阻断退出码。
# 【线程模型与不变量】纯只读静态扫描无共享可变状态；基线按 (relative_path, method_name, defect_class, target_type) 匹配，不依赖行号。
# 【修改后验证入口】python3 -m unittest -v tools/protocol_auditor/test_l103_signedness_nul_gate.py
"""L103 method-level contract gate for signed integer extension & UTF-16LE NUL checks."""

from __future__ import annotations

import argparse
from dataclasses import asdict, dataclass
import json
from pathlib import Path
import re
import sys

DEFECT_SIGNED_EXTENSION_LOSS = "SIGNED_EXTENSION_LOSS"
DEFECT_WIDE_STRING_MISSING_NUL = "WIDE_STRING_MISSING_NUL_CHECK"

SIGNED_SPECS: dict[str, dict[str, object]] = {
    "i8": {
        "unsigned_type": "u8",
        "unsigned_read": re.compile(r"\.\s*u8\s*\(\s*\)"),
        "cast_pattern": re.compile(r"\(\s*byte\s*\)"),
        "repro_hex": "FF",
        "unsigned_value": 255,
        "expected_signed": -1,
        "fix_contract": 'Split case "i8" from "u8" and sign-extend via (byte) reader.u8().',
    },
    "i16": {
        "unsigned_type": "u16",
        "unsigned_read": re.compile(r"\.\s*u16\s*\(\s*\)"),
        "cast_pattern": re.compile(r"\(\s*short\s*\)"),
        "repro_hex": "FF FF",
        "unsigned_value": 65535,
        "expected_signed": -1,
        "fix_contract": 'Split case "i16" from "u16" and sign-extend via (short) reader.u16().',
    },
    "i32": {
        "unsigned_type": "u32",
        "unsigned_read": re.compile(r"\.\s*u32\s*\(\s*\)"),
        "cast_pattern": re.compile(r"\(\s*int\s*\)"),
        "repro_hex": "FF FF FF FF",
        "unsigned_value": 4294967295,
        "expected_signed": -1,
        "fix_contract": 'Split case "i32" from "u32" and sign-extend via (int) reader.u32().',
    },
}

WSTRING_REPRO_HEX = "02 00 41 00 42 00"
WSTRING_FIX_CONTRACT = (
    "Validate trailing UTF-16LE NUL terminator (raw[raw.length - 2] != 0 "
    "|| raw[raw.length - 1] != 0) before decoding."
)

RE_CASE_LINE = re.compile(r"^\s*case\s+(.+?)\s*(->|:)(.*)$")
RE_QUOTED_TYPE = re.compile(r'"(i8|i16|i32|u8|u16|u32)"')
RE_WRITE_OP = re.compile(
    r"\b(?:writer|packetWriter|out|buf|buffer)\s*\.\s*(?:u8|u16|u32|u64|put\w*|write\w*)\s*\("
)
RE_METHOD_SIG = re.compile(
    r"^\s*(?:(?:public|protected|private|static|final|synchronized|abstract)\s+)*"
    r"(?:<[^>]+>\s+)?([\w.<>\[\]?]+)\s+(\w+)\s*\(([^)]*)\)\s*(?:throws\s+[^{]+)?\{"
)
RE_CONTROL_KEYWORDS = {"if", "for", "while", "switch", "catch", "try", "else", "do"}
RE_UTF16LE_DECODE = re.compile(r"new\s+String\s*\([^;]*StandardCharsets\.UTF_16LE")
RE_PACKET_READER_PARAM = re.compile(r"\bPacketReader\b")
RE_WIRE_READER_OP = re.compile(r"\.\s*(?:u16|bytes)\s*\(")
RE_NUL_CHECK = re.compile(
    r"\[[^\]]*-\s*1\]\s*[!=]=\s*0[^;]*\[[^\]]*-\s*2\]\s*[!=]=\s*0|"
    r"\[[^\]]*-\s*2\]\s*[!=]=\s*0[^;]*\[[^\]]*-\s*1\]\s*[!=]=\s*0|"
    r"\[[^\]]*\b(\w+)\b\]\s*[!=]=\s*0[^;]*\[[^\]]*\1\s*\+\s*1\]\s*[!=]=\s*0|"
    r"\[[^\]]*\b(\w+)\s*\+\s*1\]\s*[!=]=\s*0[^;]*\[[^\]]*\1\]\s*[!=]=\s*0|"
    r"\.charAt\s*\([^)]*-\s*1\s*\)\s*[!=]=\s*(?:'\\u0000'|'\\0'|0\b)|"
    r"\b(?:getShort|u16|readU16\w*)\s*\([^;\n]*\)\s*[!=]=\s*0\b"
)
RE_METHOD_CALL = re.compile(r"\b([a-zA-Z_]\w*)\s*\(")


@dataclass(frozen=True)
class JavaMethod:
    return_type: str
    name: str
    params: str
    start_line: int
    end_line: int
    lines: tuple[str, ...]

    @property
    def body(self) -> str:
        return "\n".join(self.lines)


@dataclass(frozen=True)
class GateFinding:
    relative_path: str
    method_name: str
    defect_class: str
    target_type: str
    line: int
    repro_hex: str
    repro_bytes_len: int
    fix_contract: str
    snippet: str

    def baseline_key(self) -> tuple[str, str, str, str]:
        return (self.relative_path, self.method_name, self.defect_class, self.target_type)


def build_repro_probe(defect_class: str, target_type: str) -> dict[str, object]:
    """Build deterministic minimal wire bytes and contract metadata for a defect."""
    if defect_class == DEFECT_SIGNED_EXTENSION_LOSS:
        spec = SIGNED_SPECS[target_type]
        raw = bytes.fromhex(str(spec["repro_hex"]))
        return {
            "defect_class": defect_class,
            "target_type": target_type,
            "repro_hex": spec["repro_hex"],
            "repro_bytes": raw,
            "unsigned_value": spec["unsigned_value"],
            "expected_signed": spec["expected_signed"],
            "fix_contract": spec["fix_contract"],
        }
    if defect_class == DEFECT_WIDE_STRING_MISSING_NUL:
        raw = bytes.fromhex(WSTRING_REPRO_HEX)
        return {
            "defect_class": defect_class,
            "target_type": target_type,
            "repro_hex": WSTRING_REPRO_HEX,
            "repro_bytes": raw,
            "description": "codeUnits=2, payload='AB' in UTF-16LE without trailing 0x00 0x00 NUL",
            "fix_contract": WSTRING_FIX_CONTRACT,
        }
    raise ValueError(f"Unknown defect class: {defect_class}")


def _strip_line_comments(line: str, in_block: bool) -> tuple[str, bool]:
    out: list[str] = []
    i, n, in_str, in_chr = 0, len(line), False, False
    while i < n:
        ch, nxt = line[i], (line[i + 1] if i + 1 < n else "")
        if in_block:
            if ch == "*" and nxt == "/":
                in_block, i = False, i + 2
                continue
            i += 1
            continue
        if in_str or in_chr:
            out.append(ch)
            if ch == "\\" and i + 1 < n:
                out.append(nxt)
                i += 2
                continue
            in_str = in_str and ch != '"'
            in_chr = in_chr and ch != "'"
            i += 1
            continue
        if ch == "/" and nxt == "/":
            break
        if ch == "/" and nxt == "*":
            in_block, i = True, i + 2
            continue
        in_str, in_chr = (ch == '"'), (ch == "'")
        out.append(ch)
        i += 1
    return "".join(out), in_block


def strip_comments_preserve_lines(source: str) -> list[str]:
    cleaned_lines: list[str] = []
    in_block = False
    for line in source.splitlines():
        cleaned, in_block = _strip_line_comments(line, in_block)
        cleaned_lines.append(cleaned)
    return cleaned_lines


def _count_braces_outside_literals(line: str) -> int:
    delta, i, n, quote = 0, 0, len(line), ""
    while i < n:
        ch = line[i]
        if quote:
            if ch == "\\" and i + 1 < n:
                i += 2
                continue
            if ch == quote:
                quote = ""
        elif ch in ('"', "'"):
            quote = ch
        elif ch == "{":
            delta += 1
        elif ch == "}":
            delta -= 1
        i += 1
    return delta


def _match_method_header(lines: list[str], start_idx: int) -> tuple[re.Match[str] | None, int]:
    """Match single-line or multi-line Java method headers up to 4 continuation lines."""
    combined = lines[start_idx]
    match = RE_METHOD_SIG.match(combined)
    if match:
        return match, start_idx
    if "(" not in combined or ";" in combined or "{" in combined:
        return None, start_idx
    for offset in range(1, min(5, len(lines) - start_idx)):
        combined = f"{combined} {lines[start_idx + offset].strip()}"
        if ";" in lines[start_idx + offset]:
            return None, start_idx
        match = RE_METHOD_SIG.match(combined)
        if match:
            return match, start_idx + offset
    return None, start_idx


def extract_methods(clean_lines: list[str]) -> list[JavaMethod]:
    methods: list[JavaMethod] = []
    idx, total = 0, len(clean_lines)
    while idx < total:
        match, brace_idx = _match_method_header(clean_lines, idx)
        if not match or match.group(2) in RE_CONTROL_KEYWORDS:
            idx += 1
            continue
        depth, end_idx = 0, brace_idx
        for cur in range(brace_idx, total):
            depth += _count_braces_outside_literals(clean_lines[cur])
            end_idx = cur
            if depth <= 0:
                break
        methods.append(
            JavaMethod(
                return_type=match.group(1),
                name=match.group(2),
                params=match.group(3),
                start_line=idx + 1,
                end_line=end_idx + 1,
                lines=tuple(clean_lines[idx : end_idx + 1]),
            )
        )
        idx = end_idx + 1
    return methods


def _collect_case_body(lines: tuple[str, ...], start_idx: int, op: str, tail: str) -> str:
    if op == "->":
        if ";" not in tail and "{" not in tail and start_idx + 1 < len(lines):
            return f"{tail} {lines[start_idx + 1]}"
        return tail
    chunks = [tail]
    for cur in range(start_idx + 1, min(start_idx + 8, len(lines))):
        line = lines[cur]
        if (RE_CASE_LINE.match(line) or "default" in line) and re.search(
            r"\b(?:return|break|throw|yield)\b", " ".join(chunks)
        ):
            break
        chunks.append(line)
        if re.search(r"\b(?:return|break|throw|yield)\b", line):
            break
    return " ".join(chunks)


def scan_signedness_defects(
    rel_path: str, raw_lines: list[str], methods: list[JavaMethod]
) -> list[GateFinding]:
    """Detect i8/i16/i32 switch arms reading via unsigned u8/u16/u32 without sign extension."""
    findings: list[GateFinding] = []
    for method in methods:
        for offset, line in enumerate(method.lines):
            match = RE_CASE_LINE.match(line)
            if not match:
                continue
            labels = RE_QUOTED_TYPE.findall(match.group(1))
            signed_labels = [lbl for lbl in labels if lbl in SIGNED_SPECS]
            if not signed_labels:
                continue
            arm_body = _collect_case_body(method.lines, offset, match.group(2), match.group(3))
            if RE_WRITE_OP.search(arm_body):
                continue
            findings.extend(
                _evaluate_signed_arm(
                    rel_path, method, method.start_line + offset, raw_lines, labels, signed_labels, arm_body
                )
            )
    return findings


def _evaluate_signed_arm(
    rel_path: str,
    method: JavaMethod,
    line_no: int,
    raw_lines: list[str],
    labels: list[str],
    signed_labels: list[str],
    arm_body: str,
) -> list[GateFinding]:
    hits: list[GateFinding] = []
    for signed_type in signed_labels:
        spec = SIGNED_SPECS[signed_type]
        if not spec["unsigned_read"].search(arm_body):
            continue
        merged_unsigned = spec["unsigned_type"] in labels
        if spec["cast_pattern"].search(arm_body) and not merged_unsigned:
            continue
        probe = build_repro_probe(DEFECT_SIGNED_EXTENSION_LOSS, signed_type)
        hits.append(
            GateFinding(
                relative_path=rel_path,
                method_name=method.name,
                defect_class=DEFECT_SIGNED_EXTENSION_LOSS,
                target_type=signed_type,
                line=line_no,
                repro_hex=str(probe["repro_hex"]),
                repro_bytes_len=len(probe["repro_bytes"]),
                fix_contract=str(probe["fix_contract"]),
                snippet=raw_lines[line_no - 1].strip(),
            )
        )
    return hits


def has_nul_terminator_check(
    method: JavaMethod, methods_by_name: dict[str, list[JavaMethod]], visited: set[str] | None = None
) -> bool:
    """Return True if method or a same-file helper it invokes validates trailing 0x00 0x00 NUL."""
    seen = set() if visited is None else visited
    if method.name in seen:
        return False
    seen.add(method.name)
    body = method.body
    if RE_NUL_CHECK.search(body):
        return True
    for callee in RE_METHOD_CALL.findall(body):
        if callee == method.name or callee not in methods_by_name:
            continue
        for helper in methods_by_name[callee]:
            if has_nul_terminator_check(helper, methods_by_name, seen):
                return True
    return False


def scan_wide_string_nul_defects(
    rel_path: str, raw_lines: list[str], methods: list[JavaMethod]
) -> list[GateFinding]:
    """Detect PacketReader UTF-16LE decoders missing trailing 0x00 0x00 NUL validation."""
    methods_by_name: dict[str, list[JavaMethod]] = {}
    for method in methods:
        methods_by_name.setdefault(method.name, []).append(method)

    findings: list[GateFinding] = []
    for method in methods:
        if not RE_PACKET_READER_PARAM.search(method.params):
            continue
        body = method.body
        if not RE_UTF16LE_DECODE.search(body) or not RE_WIRE_READER_OP.search(body):
            continue
        if has_nul_terminator_check(method, methods_by_name):
            continue
        probe = build_repro_probe(DEFECT_WIDE_STRING_MISSING_NUL, "utf16le_wstring")
        findings.append(
            GateFinding(
                relative_path=rel_path,
                method_name=method.name,
                defect_class=DEFECT_WIDE_STRING_MISSING_NUL,
                target_type="utf16le_wstring",
                line=method.start_line,
                repro_hex=str(probe["repro_hex"]),
                repro_bytes_len=len(probe["repro_bytes"]),
                fix_contract=str(probe["fix_contract"]),
                snippet=raw_lines[method.start_line - 1].strip(),
            )
        )
    return findings


def scan_java_source(rel_path: str, source: str) -> list[GateFinding]:
    raw_lines = source.splitlines()
    clean_lines = strip_comments_preserve_lines(source)
    methods = extract_methods(clean_lines)
    return scan_signedness_defects(rel_path, raw_lines, methods) + scan_wide_string_nul_defects(
        rel_path, raw_lines, methods
    )


def scan_directory(scan_root: Path, repo_root: Path) -> list[GateFinding]:
    findings: list[GateFinding] = []
    for java_file in sorted(scan_root.rglob("*.java")):
        rel_path = java_file.relative_to(repo_root).as_posix()
        source = java_file.read_text(encoding="utf-8")
        findings.extend(scan_java_source(rel_path, source))
    return findings


def load_baseline_keys(baseline_path: Path) -> set[tuple[str, str, str, str]]:
    payload = json.loads(baseline_path.read_text(encoding="utf-8"))
    keys: set[tuple[str, str, str, str]] = set()
    for entry in payload.get("entries", []):
        keys.add(
            (
                str(entry["relative_path"]),
                str(entry["method_name"]),
                str(entry["defect_class"]),
                str(entry["target_type"]),
            )
        )
    return keys


def evaluate_gate(scan_root: Path, baseline_path: Path, repo_root: Path) -> dict[str, object]:
    findings = scan_directory(scan_root, repo_root)
    baseline_keys = load_baseline_keys(baseline_path)
    seen_keys = {item.baseline_key() for item in findings}
    new_violations = [item for item in findings if item.baseline_key() not in baseline_keys]
    baseline_hits = [item for item in findings if item.baseline_key() in baseline_keys]
    resolved_baseline = sorted(baseline_keys - seen_keys)

    return {
        "total_findings": len(findings),
        "signed_extension_loss_count": sum(
            1 for f in findings if f.defect_class == DEFECT_SIGNED_EXTENSION_LOSS
        ),
        "wide_string_missing_nul_count": sum(
            1 for f in findings if f.defect_class == DEFECT_WIDE_STRING_MISSING_NUL
        ),
        "baseline_hit_count": len(baseline_hits),
        "new_violation_count": len(new_violations),
        "resolved_baseline_count": len(resolved_baseline),
        "passed": len(new_violations) == 0,
        "new_violations": [asdict(item) for item in new_violations],
        "baseline_hits": [asdict(item) for item in baseline_hits],
        "resolved_baseline": [list(key) for key in resolved_baseline],
    }


def _default_paths() -> tuple[Path, Path, Path]:
    repo_root = Path(__file__).resolve().parents[2]
    scan_root = repo_root / "server-source" / "src" / "main"
    baseline_path = Path(__file__).resolve().with_name("l103_signedness_nul_baseline.json")
    return repo_root, scan_root, baseline_path


def main(argv: list[str] | None = None) -> int:
    default_repo, default_scan, default_baseline = _default_paths()
    parser = argparse.ArgumentParser(
        description="L103 signedness & UTF-16LE NUL contract gate."
    )
    parser.add_argument("--repo-root", type=Path, default=default_repo)
    parser.add_argument("--scan-root", type=Path, default=default_scan)
    parser.add_argument("--baseline", type=Path, default=default_baseline)
    parser.add_argument("--json", action="store_true", dest="as_json")
    args = parser.parse_args(argv)

    report = evaluate_gate(args.scan_root.resolve(), args.baseline.resolve(), args.repo_root.resolve())
    if args.as_json:
        print(json.dumps(report, indent=2, ensure_ascii=False))
    else:
        print(
            f"[L103-GATE] total={report['total_findings']} "
            f"(signedness={report['signed_extension_loss_count']}, "
            f"nul={report['wide_string_missing_nul_count']}) "
            f"baseline_hits={report['baseline_hit_count']} "
            f"new_violations={report['new_violation_count']} "
            f"resolved={report['resolved_baseline_count']}"
        )
        for violation in report["new_violations"]:
            print(
                f"  [NEW] {violation['defect_class']} {violation['relative_path']}::"
                f"{violation['method_name']} ({violation['target_type']}) "
                f"line={violation['line']} repro={violation['repro_hex']}"
            )
    return 0 if report["passed"] else 1


if __name__ == "__main__":
    sys.exit(main())
