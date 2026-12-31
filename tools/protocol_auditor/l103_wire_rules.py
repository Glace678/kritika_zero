# 【模块职责】提供 l103 C2S 协议静态审计核心规则：P0 无界容器 OOM、P0 原始数组越界、P2 未消费尾字节检测。
# 【上游入口与下游输出】由 l103_c2s_wire_diff_pr1408.py 调用，接收 Java 源码文本并输出结构化 Finding 列表与最小复现十六进制载荷。
# 【线程模型与不变量】纯无状态静态分析函数，只读文本不执行目标代码；复现字节流仅用于本地/CI fail-closed 单元测试。
# 【安全修改指南】增改规则后必须运行 tools/protocol_auditor/l103_test_wire_diff_pr1408.py 验证 100% 召回率与 <=2% 误报率。

from __future__ import annotations

from dataclasses import asdict, dataclass
import re
from typing import Dict, List, Optional, Tuple

RULE_P0_OOM = "P0_UNBOUNDED_CONTAINER_OOM"
RULE_P0_BOUNDS = "P0_UNCHECKED_BOUNDS"
RULE_P2_TRAILING = "P2_UNCONSUMED_TRAILING_BYTES"

INFRA_PACKAGES = frozenset({"protocol", "net", "handler"})

_COMMENT_OR_STRING_RE = re.compile(
    r"//[^\n]*|/\*[\s\S]*?\*/|\"(?:\\.|[^\"\\])*\"|'(?:\\.|[^'\\])*'"
)
_METHOD_SIG_RE = re.compile(
    r"^\s*(?:(?:public|private|protected|static|final|synchronized)\s+)+"
    r"(?:<[^>]+>\s+)?[\w<>\[\], ?.]+\s+(\w+)\s*\(([^)]*)\)\s*(?:throws\s+[\w.,\s]+)?\{"
)
_READER_ASSIGN_RE = re.compile(
    r"(?:(?:final\s+)?(?:int|long|short)\s+)?(\w+)\s*=\s*"
    r"(?:\(\s*(?:int|long)\s*\)\s*)?(\w+)\.(u32|u16|i32)\s*\(\s*\)"
)
_ALLOC_VAR_RE = re.compile(
    r"new\s+(?:java\.util\.)?(ArrayList|LinkedHashMap|HashMap)\s*<[^>]*>\s*\(\s*"
    r"(?:\(\s*int\s*\)\s*)?(?:Math\.max\s*\(\s*0\s*,\s*)?([A-Za-z_]\w*)\s*\)?\s*\)"
    r"|new\s+byte\s*\[\s*(?:\(\s*int\s*\)\s*)?([A-Za-z_]\w*)\s*\]"
)
_ALLOC_INLINE_RE = re.compile(
    r"new\s+(?:java\.util\.)?(ArrayList|LinkedHashMap|HashMap)\s*<[^>]*>\s*\(\s*"
    r"(?:\(\s*int\s*\)\s*)?(\w+)\.(u32|u16|i32)\s*\(\s*\)\s*\)"
    r"|new\s+byte\s*\[\s*(?:\(\s*int\s*\)\s*)?(\w+)\.(u32|u16|i32)\s*\(\s*\)\s*\]"
)
_RAW_IDX_RE = re.compile(
    r"(?<!\w)(\w+)\s*\[\s*(\w+)\s*\+\s*([1-7])\s*\](?!\s*=[^=])"
)
_READ_INT_PAIR_RE = re.compile(
    r"read(?:Int|U32)\w*\s*\(\s*(\w+)\s*,\s*(\w+)\s*\+\s*4\s*\)"
)
_PACKET_READER_RE = re.compile(r"\bnew\s+PacketReader\s*\(")
_TRAILING_CHECK_RE = re.compile(
    r"\bremaining\s*\(\s*\)\s*[!=]=\s*0\b"
    r"|\b0\s*[!=]=\s*\w+\.remaining\s*\(\s*\)"
    r"|\bexpectZeroRemaining\s*\("
)


@dataclass(frozen=True)
class Finding:
    rule_id: str
    severity: str
    category: str
    file: str
    line: int
    end_line: int
    symbol: str
    message: str
    evidence: str
    repro_hex: str = ""
    repro_note: str = ""
    extra: Optional[Dict[str, object]] = None

    def to_dict(self) -> Dict[str, object]:
        data = asdict(self)
        if data["extra"] is None:
            del data["extra"]
        return data


@dataclass(frozen=True)
class JavaMethod:
    name: str
    params: str
    start_line: int
    end_line: int
    body_lines: Tuple[str, ...]


def strip_comments_preserve_lines(text: str) -> str:
    """Replace comments with spaces while preserving line count and string quotes."""
    def _replace(match: re.Match[str]) -> str:
        token = match.group(0)
        if token.startswith(("//", "/*")):
            return re.sub(r"[^\n]", " ", token)
        return token

    return _COMMENT_OR_STRING_RE.sub(_replace, text)


def _strip_strings(line: str) -> str:
    return re.sub(r"\"(?:\\.|[^\"\\])*\"|'(?:\\.|[^'\\])*'", '""', line)


def extract_methods(clean_text: str) -> List[JavaMethod]:
    """Extract top-level and class-level Java methods using brace balancing."""
    lines = clean_text.splitlines()
    methods: List[JavaMethod] = []
    idx = 0
    total = len(lines)
    while idx < total:
        sig_match, sig_end = _match_method_header(lines, idx)
        if sig_match is None:
            idx += 1
            continue
        end_idx = _find_block_end(lines, idx)
        if end_idx < sig_end:
            idx += 1
            continue
        methods.append(
            JavaMethod(
                name=sig_match.group(1),
                params=sig_match.group(2).strip(),
                start_line=idx + 1,
                end_line=end_idx + 1,
                body_lines=tuple(lines[idx : end_idx + 1]),
            )
        )
        idx = end_idx + 1
    return methods


def _match_method_header(lines: List[str], start: int) -> Tuple[Optional[re.Match[str]], int]:
    joined = ""
    limit = min(len(lines), start + 6)
    for pos in range(start, limit):
        piece = lines[pos].strip()
        if not piece:
            return None, start
        joined = f"{joined} {piece}".strip()
        if ";" in piece and "{" not in joined:
            return None, start
        if "{" in piece:
            return _METHOD_SIG_RE.match(joined), pos
    return None, start


def _find_block_end(lines: List[str], start: int) -> int:
    depth = 0
    started = False
    for pos in range(start, len(lines)):
        scrubbed = _strip_strings(lines[pos])
        opens = scrubbed.count("{")
        closes = scrubbed.count("}")
        if opens > 0:
            started = True
        depth += opens - closes
        if started and depth <= 0:
            return pos
    return start


def _has_container_guard(var: str, segment: str) -> bool:
    if re.search(r"\b(?:validateElementCount|readContainerSize)\s*\(", segment):
        return True
    escaped = re.escape(var)
    if re.search(rf"\bMAX_[A-Z0-9_]+\b", segment) and re.search(rf"\b{escaped}\b", segment):
        return True
    if re.search(r"\.remaining\s*\(\s*\)", segment) and re.search(rf"\b{escaped}\b", segment):
        return True
    upper_cmp = (
        rf"\b{escaped}\b\s*(?:>|>=|<=|<)\s*(?:0x[0-9A-Fa-f]+|\d{{2,}}|MAX_\w+)"
        rf"|Math\.min\s*\([^)]*\b{escaped}\b"
    )
    return bool(re.search(upper_cmp, segment))


def _oom_repro(reader_method: str, container_kind: str) -> Tuple[str, str]:
    if reader_method == "u16":
        return (
            "00 00 00 00 FF FF",
            f"6-byte header with u16 count=0xFFFF targeting {container_kind} pre-allocation (fail-closed unit test fixture)",
        )
    return (
        "00 00 00 00 FF FF FF 7F",
        f"8-byte header with {reader_method} count=0x7FFFFFFF targeting {container_kind} pre-allocation (fail-closed unit test fixture)",
    )


def scan_unbounded_containers(rel_path: str, text: str) -> List[Finding]:
    """Detect reader.u32/u16/i32 flowing into container initial capacity without upper bound."""
    clean = strip_comments_preserve_lines(text)
    findings: List[Finding] = []
    for method in extract_methods(clean):
        findings.extend(_scan_method_containers(rel_path, method))
    return findings


def _scan_method_containers(rel_path: str, method: JavaMethod) -> List[Finding]:
    findings: List[Finding] = []
    tainted: Dict[str, Tuple[int, str]] = {}
    for offset, line in enumerate(method.body_lines):
        line_no = method.start_line + offset
        inline = _ALLOC_INLINE_RE.search(line)
        if inline:
            kind = inline.group(1) or "byte[]"
            rmethod = inline.group(3) or inline.group(5) or "u32"
            findings.append(_make_oom_finding(rel_path, method, line_no, line, kind, rmethod))
            continue
        assign = _READER_ASSIGN_RE.search(line)
        if assign and not _has_container_guard(assign.group(1), line):
            tainted[assign.group(1)] = (offset, assign.group(3))
        alloc = _ALLOC_VAR_RE.search(line)
        if not alloc:
            continue
        var = alloc.group(2) or alloc.group(3)
        if not var or var not in tainted:
            continue
        assign_off, rmethod = tainted[var]
        segment = "\n".join(method.body_lines[assign_off : offset + 1])
        if _has_container_guard(var, segment):
            continue
        kind = alloc.group(1) or "byte[]"
        findings.append(_make_oom_finding(rel_path, method, line_no, line, kind, rmethod))
    return findings


def _make_oom_finding(
    rel_path: str,
    method: JavaMethod,
    line_no: int,
    line: str,
    container_kind: str,
    reader_method: str,
) -> Finding:
    repro_hex, repro_note = _oom_repro(reader_method, container_kind)
    return Finding(
        rule_id=RULE_P0_OOM,
        severity="P0",
        category="P0 截断崩溃/OOM",
        file=rel_path,
        line=line_no,
        end_line=line_no,
        symbol=method.name,
        message=(
            f"Unbounded {container_kind} pre-allocation from reader.{reader_method}() "
            f"without MAX_*/remaining()/validateElementCount/readContainerSize guard."
        ),
        evidence=line.strip(),
        repro_hex=repro_hex,
        repro_note=repro_note,
    )


def _byte_array_params(params: str) -> Dict[str, str]:
    result: Dict[str, str] = {}
    for match in re.finditer(r"\bbyte\s*\[\s*\]\s+(\w+)", params):
        result[match.group(1)] = "byte[]"
    return result


def _is_nonneg_local_index(body: str, params: str, idx_var: str) -> bool:
    esc_idx = re.escape(idx_var)
    if re.search(rf"\bint\s+{esc_idx}\b", params):
        return False
    return bool(re.search(rf"\bint\s+{esc_idx}\s*=\s*(?:0|[1-9]\d*)\s*[;,)]", body))


def _missing_bounds_guards(
    body: str, params: str, arr_var: str, idx_var: str
) -> List[str]:
    if "Objects.checkFromIndexSize" in body:
        return []
    missing: List[str] = []
    esc_arr = re.escape(arr_var)
    esc_idx = re.escape(idx_var)
    has_null = bool(
        re.search(rf"\b{esc_arr}\b\s*[!=]=\s*null|\bnull\s*[!=]=\s*{esc_arr}\b|requireNonNull\s*\(\s*{esc_arr}\b", body)
    )
    has_neg = _is_nonneg_local_index(body, params, idx_var) or bool(
        re.search(rf"\b{esc_idx}\b\s*(?:<\s*0|>=\s*0)|\b0\s*(?:>|<=)\s*{esc_idx}\b", body)
    )
    has_len = bool(re.search(rf"\b{esc_arr}\.length\b", body))
    if not has_null:
        missing.append("null")
    if not has_neg:
        missing.append("negative_offset")
    if not has_len:
        missing.append("length")
    return missing


def _bounds_repro(width: int) -> Tuple[str, str]:
    if width >= 8:
        return ("01 02 03 04", "4-byte truncated payload for 8-byte readLongAt bounds check (fail-closed unit test fixture)")
    if width >= 4:
        return ("01 02", "2-byte truncated payload for 4-byte readIntAt/u32 bounds check (fail-closed unit test fixture)")
    return ("01", "1-byte truncated payload for 2-byte readU16/readI16 bounds check (fail-closed unit test fixture)")


def scan_unchecked_bounds(rel_path: str, text: str) -> List[Finding]:
    """Detect raw byte[] assembly readers missing null/negative-offset/length guards."""
    clean = strip_comments_preserve_lines(text)
    findings: List[Finding] = []
    for method in extract_methods(clean):
        finding = _inspect_method_bounds(rel_path, method)
        if finding is not None:
            findings.append(finding)
    return findings


def _inspect_method_bounds(rel_path: str, method: JavaMethod) -> Optional[Finding]:
    byte_params = _byte_array_params(method.params)
    if not byte_params:
        return None
    body = "\n".join(method.body_lines)
    pair = _READ_INT_PAIR_RE.search(body)
    if pair and pair.group(1) in byte_params:
        arr_var, idx_var, width = pair.group(1), pair.group(2), 8
    else:
        arr_var, idx_var, width = _find_raw_byte_read(body, byte_params)
    if not arr_var:
        return None
    missing = _missing_bounds_guards(body, method.params, arr_var, idx_var)
    if not missing:
        return None
    repro_hex, repro_note = _bounds_repro(width)
    return Finding(
        rule_id=RULE_P0_BOUNDS,
        severity="P0",
        category="P0 截断崩溃/OOM",
        file=rel_path,
        line=method.start_line,
        end_line=method.end_line,
        symbol=method.name,
        message=(
            f"Raw {width}-byte array decode on {arr_var}[{idx_var}..+{width - 1}] "
            f"missing bounds guards: {', '.join(missing)}."
        ),
        evidence=method.body_lines[0].strip(),
        repro_hex=repro_hex,
        repro_note=repro_note,
        extra={"width_bytes": width, "missing_guards": missing},
    )


def _find_raw_byte_read(body: str, byte_params: Dict[str, str]) -> Tuple[str, str, int]:
    if "0xFF" not in body and "<<" not in body:
        return "", "", 0
    best_arr = ""
    best_idx = ""
    max_delta = 0
    for match in _RAW_IDX_RE.finditer(body):
        arr_var, idx_var, delta_str = match.group(1), match.group(2), match.group(3)
        if arr_var not in byte_params:
            continue
        delta = int(delta_str)
        if delta > max_delta:
            best_arr, best_idx, max_delta = arr_var, idx_var, delta
    if max_delta == 0:
        return "", "", 0
    return best_arr, best_idx, max_delta + 1


def _is_infra_path(rel_path: str) -> bool:
    norm = rel_path.replace("\\", "/")
    parts = [part for part in norm.split("/") if part]
    for idx, part in enumerate(parts):
        if part == "jfzr" and idx + 1 < len(parts):
            return parts[idx + 1] in INFRA_PACKAGES
    return False


def scan_trailing_bytes(
    rel_path: str, text: str, include_infra: bool = False
) -> List[Finding]:
    """Flag business-domain files using new PacketReader( without remaining()==0 assertion."""
    if not include_infra and _is_infra_path(rel_path):
        return []
    clean = strip_comments_preserve_lines(text)
    matches = list(_PACKET_READER_RE.finditer(clean))
    if not matches:
        return []
    if _TRAILING_CHECK_RE.search(clean):
        return []
    first_line = clean[: matches[0].start()].count("\n") + 1
    lines = text.splitlines()
    evidence = lines[first_line - 1].strip() if first_line <= len(lines) else ""
    return [
        Finding(
            rule_id=RULE_P2_TRAILING,
            severity="P2",
            category="P2 未消费尾字节",
            file=rel_path,
            line=first_line,
            end_line=first_line,
            symbol="PacketReader",
            message=(
                f"Found {len(matches)} new PacketReader(...) usage(s) without "
                f"remaining() == 0 / remaining() != 0 / expectZeroRemaining assertion."
            ),
            evidence=evidence,
            extra={"packet_reader_count": len(matches)},
        )
    ]
