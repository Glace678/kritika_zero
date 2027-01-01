# 【模块职责】扫描协议编解码器的窄串字符集、wstring 长度上限与 bool8 值域，构建跨编解码器契约矩阵。
# 【上游入口与下游输出】由 l105_struct_alignment_checker_pr1456 调用；只读扫描 Java 源码并输出可序列化矩阵与分歧列表。
# 【线程模型与不变量】纯函数式只读扫描，不修改任何协议 Java 文件；所有行号均为 1-indexed 真实源码行。
# 【安全修改指南】新增原语维度时先补齐对应单测正反例，保持单函数不超过 50 行且嵌套不超过 3 层。
"""Cross-codec primitive contract matrix scanner for L105 protocol audits."""

from __future__ import annotations

from dataclasses import dataclass
from pathlib import Path
import re

SCHEMA_VERSION = "l105.primitive_contract_matrix.v1"

JAVA_TOKEN_RE = re.compile(
    r'"(?:\\.|[^"\\])*"|\'(?:\\.|[^\'\\])*\'|//[^\n]*|/\*[\s\S]*?\*/'
)
METHOD_DECL_RE = re.compile(
    r"^\s*(?:(?:public|protected|private|static|final|synchronized|native|default)\s+)*"
    r"(?:<[^>]+>\s+)?"
    r"(?P<ret>[A-Za-z_][\w.<>\[\], ?]*?)\s+"
    r"(?P<name>[A-Za-z_]\w*)\s*\([^;{}]*\)\s*(?:throws\s+[^{;]+)?\{"
)
CONTROL_KEYWORDS = frozenset({"if", "for", "while", "switch", "catch", "try", "synchronized", "else"})
CHARSET_RE = re.compile(r"\bStandardCharsets\.([A-Z0-9_]+)\b")
NARROW_DELEGATE_RE = re.compile(r"\b([A-Z][A-Za-z0-9_]*)\.(narrow|readNarrowString|writeNarrowString)\s*\(")
BOOL_DELEGATE_RE = re.compile(r"\b([A-Z][A-Za-z0-9_]*)\.(readBool|bool8)\s*\(")
LENGTH_LIMIT_RE = re.compile(r"\.length\(\)\s*(<=|<|>|>=)\s*(\d+)\b")
WIRE_U16_LIMIT_RE = re.compile(r"\b([A-Za-z_]\w*)\s*(<=|<)\s*(32767|65535)\b")
LEN_PLUS_ONE_RE = re.compile(r"\b(?:int|long)\s+([A-Za-z_]\w*)\s*=\s*[A-Za-z_]\w*\.length\(\)\s*\+\s*1\b")
STRICT_BOOL_RE = re.compile(
    r"\b[A-Za-z_]\w*\s*(?:>\s*1\b|>=\s*2\b|<=\s*1\b|!=\s*0\s*&&\s*[A-Za-z_]\w*\s*!=\s*1\b)"
)
WIRE_BOOL_INTEGER_RE = re.compile(r"\binteger\s*\([^,]+,\s*1\s*,\s*false\s*\)")
READ_U8_RE = re.compile(r"\.u8\s*\(\s*\)")

WSTRING_METHOD_HINTS = frozenset(
    {"string", "validstring", "wide", "wstr", "readwstr", "readwidestring", "writewidestring", "writefield"}
)
BOOL_METHOD_NAMES = frozenset({"bool8", "readbool", "readbool8", "writebool", "flag"})
DIMENSION_LABELS = {
    "narrow_string_charset": "窄串字符集",
    "wstring_length_limit": "wstring 长度上限",
    "bool8_value_range": "bool8 值域",
}


@dataclass(frozen=True)
class JavaMethod:
    """Extracted Java method with exact 1-based source line boundaries."""

    name: str
    return_type: str
    start_line: int
    end_line: int
    body_lines: tuple[tuple[int, str], ...]
    raw_lines: tuple[tuple[int, str], ...]


def mask_java_comments_and_literals(source: str, keep_strings: bool = False) -> str:
    """Strip Java comments (and optionally string contents) while preserving line numbers."""

    def _replace(match: re.Match[str]) -> str:
        text = match.group(0)
        if text.startswith("//") or text.startswith("/*"):
            return re.sub(r"[^\n]", " ", text)
        if keep_strings:
            return text
        return text[0] + re.sub(r"[^\n]", " ", text[1:-1]) + text[-1]

    return JAVA_TOKEN_RE.sub(_replace, source)


def _find_method_end(masked_lines: list[str], start_idx: int) -> int:
    depth = 0
    for idx in range(start_idx, len(masked_lines)):
        depth += masked_lines[idx].count("{") - masked_lines[idx].count("}")
        if depth <= 0:
            return idx
    return len(masked_lines) - 1


def _match_method_header(masked_lines: list[str], idx: int) -> tuple[re.Match[str], int] | None:
    snippet = masked_lines[idx]
    end_header = idx
    if "{" not in snippet and "(" in snippet and ";" not in snippet:
        limit = min(idx + 5, len(masked_lines))
        for lookahead in range(idx + 1, limit):
            snippet = f"{snippet} {masked_lines[lookahead]}"
            end_header = lookahead
            if "{" in masked_lines[lookahead] or ";" in masked_lines[lookahead]:
                break
    match = METHOD_DECL_RE.match(snippet)
    if match is None or match.group("name") in CONTROL_KEYWORDS:
        return None
    if match.group("ret").strip() in {"class", "interface", "enum", "record", "new", "return"}:
        return None
    return match, end_header


def extract_java_methods(source: str) -> list[JavaMethod]:
    """Extract Java methods with brace-matched 1-based line ranges."""
    raw_lines = source.splitlines()
    masked_lines = mask_java_comments_and_literals(source, keep_strings=False).splitlines()
    clean_lines = mask_java_comments_and_literals(source, keep_strings=True).splitlines()
    methods: list[JavaMethod] = []
    idx = 0
    while idx < len(masked_lines):
        matched = _match_method_header(masked_lines, idx)
        if matched is None:
            idx += 1
            continue
        match, end_header = matched
        end_idx = _find_method_end(masked_lines, end_header)
        body_slice = tuple((i + 1, clean_lines[i]) for i in range(idx, end_idx + 1))
        raw_slice = tuple((i + 1, raw_lines[i]) for i in range(idx, end_idx + 1))
        methods.append(
            JavaMethod(
                name=match.group("name"),
                return_type=match.group("ret").strip(),
                start_line=idx + 1,
                end_line=end_idx + 1,
                body_lines=body_slice,
                raw_lines=raw_slice,
            )
        )
        idx = max(end_header + 1, end_idx + 1)
    return methods


def _is_narrow_method(method: JavaMethod) -> bool:
    return "narrow" in method.name.lower()


def _charset_direction(line: str) -> str:
    if ".getBytes(" in line:
        return "encode"
    if "new String(" in line:
        return "decode"
    return "unknown"


def _scan_narrow_method_lines(
    codec_name: str, rel_path: str, method: JavaMethod
) -> list[dict]:
    entries: list[dict] = []
    for (line_no, clean_line), (_, raw_line) in zip(method.body_lines, method.raw_lines):
        for match in CHARSET_RE.finditer(clean_line):
            entries.append(
                {
                    "codec": codec_name,
                    "file": rel_path,
                    "line": line_no,
                    "method": method.name,
                    "direction": _charset_direction(clean_line),
                    "value": match.group(1),
                    "evidence": raw_line.strip(),
                }
            )
    return entries


def _scan_narrow_delegations(
    codec_name: str, rel_path: str, method: JavaMethod
) -> list[dict]:
    delegations: list[dict] = []
    for (line_no, clean_line), (_, raw_line) in zip(method.body_lines, method.raw_lines):
        for match in NARROW_DELEGATE_RE.finditer(clean_line):
            delegations.append(
                {
                    "codec": codec_name,
                    "file": rel_path,
                    "line": line_no,
                    "method": method.name,
                    "target_codec": match.group(1),
                    "target_method": match.group(2),
                    "evidence": raw_line.strip(),
                }
            )
    return delegations


def scan_narrow_string_charsets(
    codec_name: str, rel_path: str, methods: list[JavaMethod]
) -> tuple[list[dict], list[dict]]:
    """Scan narrow-string charset usage and cross-codec narrow() delegations."""
    direct: list[dict] = []
    delegations: list[dict] = []
    for method in methods:
        if _is_narrow_method(method):
            direct.extend(_scan_narrow_method_lines(codec_name, rel_path, method))
        else:
            delegations.extend(_scan_narrow_delegations(codec_name, rel_path, method))
    return direct, delegations


def _is_wstring_method(method: JavaMethod) -> bool:
    lower_name = method.name.lower()
    if "narrow" in lower_name:
        return False
    if lower_name in WSTRING_METHOD_HINTS:
        return True
    joined = "\n".join(line for _, line in method.body_lines)
    return "UTF_16LE" in joined or ".wstr(" in joined or '"wstring"' in joined


def _normalize_char_limit(operator: str, raw_val: int) -> int:
    if operator == "<":
        return raw_val - 1
    if operator == ">=":
        return raw_val - 1
    return raw_val


def _wstring_direction(method_name: str, line: str) -> str:
    lower = method_name.lower()
    if lower.startswith("read") or "u16" in line.lower():
        return "decode"
    if lower.startswith("write") or lower.startswith("build"):
        return "encode"
    return "encode/validate"


def _scan_method_wstring_limits(
    codec_name: str, rel_path: str, method: JavaMethod
) -> list[dict]:
    entries: list[dict] = []
    plus_one_vars: set[str] = set()
    for (line_no, clean_line), (_, raw_line) in zip(method.body_lines, method.raw_lines):
        plus_one = LEN_PLUS_ONE_RE.search(clean_line)
        if plus_one is not None:
            plus_one_vars.add(plus_one.group(1))
        for match in LENGTH_LIMIT_RE.finditer(clean_line):
            raw_limit = int(match.group(2))
            if raw_limit < 256:
                continue
            entries.append(
                {
                    "codec": codec_name,
                    "file": rel_path,
                    "line": line_no,
                    "method": method.name,
                    "direction": _wstring_direction(method.name, clean_line),
                    "value": _normalize_char_limit(match.group(1), raw_limit),
                    "raw_limit": raw_limit,
                    "evidence": raw_line.strip(),
                }
            )
        for match in WIRE_U16_LIMIT_RE.finditer(clean_line):
            var_name = match.group(1)
            raw_limit = int(match.group(3))
            if "u16" not in var_name.lower() and var_name not in plus_one_vars:
                continue
            entries.append(
                {
                    "codec": codec_name,
                    "file": rel_path,
                    "line": line_no,
                    "method": method.name,
                    "direction": _wstring_direction(method.name, clean_line),
                    "value": raw_limit - 1,
                    "raw_limit": raw_limit,
                    "evidence": raw_line.strip(),
                }
            )
    return entries


def scan_wstring_length_limits(
    codec_name: str, rel_path: str, methods: list[JavaMethod]
) -> list[dict]:
    """Scan wstring length upper bounds across wide-string codec methods."""
    results: list[dict] = []
    for method in methods:
        if _is_wstring_method(method):
            results.extend(_scan_method_wstring_limits(codec_name, rel_path, method))
    return results


def _classify_bool_method(
    codec_name: str, rel_path: str, method: JavaMethod
) -> tuple[dict | None, dict | None]:
    strict_hit: tuple[int, str] | None = None
    permissive_hit: tuple[int, str] | None = None
    delegate_hit: tuple[int, str, str, str] | None = None
    for (line_no, clean_line), (_, raw_line) in zip(method.body_lines, method.raw_lines):
        if strict_hit is None and STRICT_BOOL_RE.search(clean_line):
            strict_hit = (line_no, raw_line.strip())
        if permissive_hit is None and (
            WIRE_BOOL_INTEGER_RE.search(clean_line) or READ_U8_RE.search(clean_line)
        ):
            permissive_hit = (line_no, raw_line.strip())
        if delegate_hit is None:
            deleg = BOOL_DELEGATE_RE.search(clean_line)
            if deleg is not None:
                delegate_hit = (line_no, deleg.group(1), deleg.group(2), raw_line.strip())
    if delegate_hit is not None and strict_hit is None and permissive_hit is None:
        return None, {
            "codec": codec_name,
            "file": rel_path,
            "line": delegate_hit[0],
            "method": method.name,
            "method_start_line": method.start_line,
            "target_codec": delegate_hit[1],
            "target_method": delegate_hit[2],
            "evidence": delegate_hit[3],
        }
    if strict_hit is not None:
        return {
            "codec": codec_name,
            "file": rel_path,
            "line": strict_hit[0],
            "method": method.name,
            "method_start_line": method.start_line,
            "value": "0..1",
            "evidence": strict_hit[1],
        }, None
    if permissive_hit is not None:
        return {
            "codec": codec_name,
            "file": rel_path,
            "line": permissive_hit[0],
            "method": method.name,
            "method_start_line": method.start_line,
            "value": "0..255",
            "evidence": permissive_hit[1],
        }, None
    return None, None


def scan_bool8_value_ranges(
    codec_name: str, rel_path: str, methods: list[JavaMethod]
) -> tuple[list[dict], list[dict]]:
    """Scan bool8/readBool methods and classify strict 0..1 vs permissive 0..255."""
    direct: list[dict] = []
    delegations: list[dict] = []
    for method in methods:
        if method.name.lower() not in BOOL_METHOD_NAMES:
            continue
        entry, delegation = _classify_bool_method(codec_name, rel_path, method)
        if entry is not None:
            direct.append(entry)
        if delegation is not None:
            delegations.append(delegation)
    return direct, delegations


def _resolve_delegations(direct_entries: list[dict], delegations: list[dict]) -> list[dict]:
    codec_values: dict[str, set] = {}
    for item in direct_entries:
        codec_values.setdefault(item["codec"], set()).add(item["value"])
    resolved: list[dict] = []
    for deleg in delegations:
        targets = sorted(codec_values.get(deleg["target_codec"], set()), key=str)
        for val in targets:
            entry = {
                "codec": deleg["codec"],
                "file": deleg["file"],
                "line": deleg["line"],
                "method": deleg["method"],
                "direction": "delegated",
                "delegates_to": f"{deleg['target_codec']}.{deleg['target_method']}",
                "value": val,
                "evidence": deleg["evidence"],
            }
            if "method_start_line" in deleg:
                entry["method_start_line"] = deleg["method_start_line"]
            resolved.append(entry)
    return resolved


def _summarize_dimension(dimension_key: str, entries: list[dict]) -> tuple[dict, dict | None]:
    sorted_entries = sorted(entries, key=lambda e: (e["file"], e["line"], str(e["value"])))
    by_value: dict[str, list[dict]] = {}
    distinct_raw: list = []
    seen_str: set[str] = set()
    for entry in sorted_entries:
        val = entry["value"]
        val_key = str(val)
        by_value.setdefault(val_key, []).append(entry)
        if val_key not in seen_str:
            seen_str.add(val_key)
            distinct_raw.append(val)
    distinct_sorted = sorted(distinct_raw, key=lambda v: (isinstance(v, str), v))
    status = "divergent" if len(distinct_sorted) > 1 else "consistent"
    dim_report = {
        "status": status,
        "distinct_values": distinct_sorted,
        "by_value": {str(v): by_value[str(v)] for v in distinct_sorted},
        "entries": sorted_entries,
    }
    if status != "divergent":
        return dim_report, None
    label = DIMENSION_LABELS.get(dimension_key, dimension_key)
    joined_vals = " vs ".join(str(v) for v in distinct_sorted)
    divergence = {
        "dimension": dimension_key,
        "severity": "error",
        "distinct_values": distinct_sorted,
        "summary": f"{label}跨编解码器分歧: {joined_vals}",
        "locations": [
            {
                "codec": e["codec"],
                "file": e["file"],
                "line": e["line"],
                "method": e["method"],
                "value": e["value"],
            }
            for e in sorted_entries
        ],
    }
    return dim_report, divergence


def _scan_protocol_sources(
    file_sources: list[tuple[str, str, str]],
) -> dict[str, list[dict]]:
    narrow_direct: list[dict] = []
    narrow_deleg: list[dict] = []
    wstring_entries: list[dict] = []
    bool_direct: list[dict] = []
    bool_deleg: list[dict] = []
    for codec_name, rel_path, source in file_sources:
        methods = extract_java_methods(source)
        n_dir, n_del = scan_narrow_string_charsets(codec_name, rel_path, methods)
        narrow_direct.extend(n_dir)
        narrow_deleg.extend(n_del)
        wstring_entries.extend(scan_wstring_length_limits(codec_name, rel_path, methods))
        b_dir, b_del = scan_bool8_value_ranges(codec_name, rel_path, methods)
        bool_direct.extend(b_dir)
        bool_deleg.extend(b_del)
    return {
        "narrow_string_charset": narrow_direct + _resolve_delegations(narrow_direct, narrow_deleg),
        "wstring_length_limit": wstring_entries,
        "bool8_value_range": bool_direct + _resolve_delegations(bool_direct, bool_deleg),
    }


def build_primitive_contract_matrix_from_sources(
    file_sources: list[tuple[str, str, str]],
) -> dict:
    """Build the L105 primitive contract matrix from pre-read (codec_name, rel_path, source) tuples."""
    raw_dimensions = _scan_protocol_sources(file_sources)
    dimensions: dict[str, dict] = {}
    divergences: list[dict] = []
    for key, entries in raw_dimensions.items():
        dim_report, divergence = _summarize_dimension(key, entries)
        dimensions[key] = dim_report
        if divergence is not None:
            divergences.append(divergence)
    return {
        "schema_version": SCHEMA_VERSION,
        "scanned_files_count": len(file_sources),
        "dimensions": dimensions,
        "divergences": divergences,
        "summary": {
            "total_dimensions": len(dimensions),
            "divergent_dimensions": len(divergences),
            "consistent_dimensions": len(dimensions) - len(divergences),
            "total_entries": sum(len(d["entries"]) for d in dimensions.values()),
        },
    }


def build_primitive_contract_matrix(
    protocol_dir: Path, repo_root: Path | None = None
) -> dict:
    """Scan all Java files in protocol_dir and build the L105 primitive contract matrix."""
    java_files = sorted(protocol_dir.rglob("*.java"))
    file_sources: list[tuple[str, str, str]] = []
    for java_path in java_files:
        rel_path = (
            java_path.relative_to(repo_root).as_posix()
            if repo_root is not None and java_path.is_relative_to(repo_root)
            else java_path.as_posix()
        )
        file_sources.append((java_path.stem, rel_path, java_path.read_text(encoding="utf-8")))
    return build_primitive_contract_matrix_from_sources(file_sources)
