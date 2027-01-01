# 【模块职责】提供只读确定性多编码解码、XML/TSV/CSV/Lua 规范化与双哈希语义差异审计管道。
# 【上游入口与下游输出】读取仓库权威资产字节流或 CLI 参数，输出双哈希清单记录与语义差异告警。
# 【线程模型与不变量】纯函数式只读字节处理，绝不写回源文件，不依赖系统默认 locale 编码。
# 【安全修改指南】修改解码阶梯或主键注册表后，运行 test_l111_canonicalizer.py 与全仓 47 资产校验。

#!/usr/bin/env python3
"""Deterministic multi-encoding decoding and composite-key canonicalizer (L111)."""

from __future__ import annotations

import argparse
from collections import Counter
import csv
from dataclasses import dataclass, field
import hashlib
import io
import json
from pathlib import Path
import re
import sys
import xml.etree.ElementTree as ET

UTF16_LE_BOM = b"\xff\xfe"
UTF16_BE_BOM = b"\xfe\xff"
UTF8_BOM = b"\xef\xbb\xbf"

XML_DECL_RE = re.compile(r"^\s*<\?xml[^?]*\?>\s*", re.IGNORECASE)
LUA_LONG_OPEN_RE = re.compile(r"\[(=*)\[")
LUA_WORD_RE = re.compile(r"[A-Za-z_][A-Za-z0-9_]*")
LUA_NUM_RE = re.compile(r"0[xX][0-9a-fA-F]+(?:\.[0-9a-fA-F]+)?(?:[pP][+-]?\d+)?|\d+(?:\.\d+)?(?:[eE][+-]?\d+)?")
LUA_MULTI_OPS = ("...", "..", "==", "~=", "<=", ">=", "//", "<<", ">>", "::")
CP949_SUFFIXES = {".lua", ".xml", ".tsv", ".csv", ".txt", ".sql", ".properties", ""}

PRIMARY_KEY_REGISTRY: dict[str, tuple[str, ...]] = {
    "native_scalar_schema.tsv": ("opcode", "class_name", "ordinal"),
    "opcodes.csv": ("opcode", "name"),
    "p12_s2c_catalog.tsv": ("s2c_op", "s2c_msg", "onpacket_va"),
}
COMMENT_HEADER_PREFIXES = ("# 字段:", "# fields:", "# columns:")


@dataclass(frozen=True)
class DecodedContent:
    text: str | None
    detected_encoding: str
    newline_style: str
    raw_sha256: str


@dataclass(frozen=True)
class AuditAlert:
    severity: str
    code: str
    locator: str
    message: str
    old_value: str | None = None
    new_value: str | None = None


@dataclass(frozen=True)
class CanonicalResult:
    asset_path: str
    asset_kind: str
    raw_sha256: str
    canonical_sha256: str
    detected_encoding: str
    newline_style: str
    canonical_text: str | None
    entries: dict[str, dict[str, object]] = field(default_factory=dict)
    alerts: tuple[AuditAlert, ...] = ()
    key_columns: tuple[str, ...] = ()


def sha256_bytes(data: bytes) -> str:
    return hashlib.sha256(data).hexdigest()


def detect_newline_style(text: str) -> str:
    has_crlf = "\r\n" in text
    stripped = text.replace("\r\n", "")
    has_lf = "\n" in stripped or "\r" in stripped
    if has_crlf and has_lf:
        return "MIXED"
    if has_crlf:
        return "CRLF"
    if has_lf:
        return "LF"
    return "NONE"


def normalize_newlines(text: str) -> str:
    return text.replace("\r\n", "\n").replace("\r", "\n")


def _try_strict_decode(raw: bytes, encoding: str) -> str | None:
    try:
        return raw.decode(encoding, errors="strict")
    except UnicodeDecodeError:
        return None


def decode_bytes(raw: bytes, suffix: str = "") -> DecodedContent:
    """Deterministic BOM -> UTF-8 -> CP949 decoding ladder (read-only)."""
    raw_hash = sha256_bytes(raw)
    bom_checks = ((UTF16_LE_BOM, "utf-16", "utf-16-le-bom"), (UTF16_BE_BOM, "utf-16", "utf-16-be-bom"), (UTF8_BOM, "utf-8-sig", "utf-8-sig"))
    for bom, codec, label in bom_checks:
        if raw.startswith(bom):
            text = raw.decode(codec, errors="strict")
            return DecodedContent(text, label, detect_newline_style(text), raw_hash)
    utf8_text = _try_strict_decode(raw, "utf-8")
    if utf8_text is not None:
        return DecodedContent(utf8_text, "utf-8", detect_newline_style(utf8_text), raw_hash)
    if suffix.lower() in CP949_SUFFIXES:
        cp949_text = _try_strict_decode(raw, "cp949")
        if cp949_text is not None:
            return DecodedContent(cp949_text, "cp949", detect_newline_style(cp949_text), raw_hash)
    return DecodedContent(None, "binary", "NONE", raw_hash)


def _xml_escape(value: str, is_attr: bool = False) -> str:
    escaped = value.replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;")
    return escaped.replace('"', "&quot;") if is_attr else escaped


def _serialize_xml_node(
    elem: ET.Element, xpath: str, entries: dict[str, dict[str, object]], lines: list[str]
) -> None:
    sorted_attrs = dict(sorted(elem.attrib.items()))
    text = (elem.text or "").strip()
    entries[xpath] = {"tag": elem.tag, "attrs": sorted_attrs, "text": text}
    attr_str = "".join(f' {k}="{_xml_escape(v, True)}"' for k, v in sorted_attrs.items())
    children = list(elem)
    if not children and not text:
        lines.append(f"<{elem.tag}{attr_str}/>")
        return
    if not children:
        lines.append(f"<{elem.tag}{attr_str}>{_xml_escape(text)}</{elem.tag}>")
        return
    lines.append(f"<{elem.tag}{attr_str}>{_xml_escape(text)}")
    sibling_counts: Counter[str] = Counter()
    for child in children:
        sibling_counts[child.tag] += 1
        _serialize_xml_node(child, f"{xpath}/{child.tag}[{sibling_counts[child.tag]}]", entries, lines)
    lines.append(f"</{elem.tag}>")


def canonicalize_xml(text: str) -> tuple[str, dict[str, dict[str, object]]]:
    body = XML_DECL_RE.sub("", normalize_newlines(text), count=1)
    root = ET.fromstring(body)
    entries: dict[str, dict[str, object]] = {}
    lines: list[str] = []
    _serialize_xml_node(root, f"/{root.tag}", entries, lines)
    return "\n".join(lines) + "\n", entries


def _parse_comment_header(line: str, delimiter: str) -> list[str] | None:
    stripped = line.lstrip()
    if not stripped.startswith("#"):
        return None
    for prefix in COMMENT_HEADER_PREFIXES:
        if stripped.lower().startswith(prefix):
            cols = [c.strip() for c in stripped[len(prefix) :].strip().split(delimiter) if c.strip()]
            return cols if len(cols) >= 2 else None
    body = stripped[1:].strip()
    if delimiter not in body:
        return None
    cols = [c.strip() for c in body.split(delimiter)]
    return cols if all(cols) else None


def _looks_like_plain_header(rows: list[list[str]]) -> bool:
    if len(rows) < 2:
        return False
    first = [c.strip() for c in rows[0]]
    second = [c.strip() for c in rows[1]]
    if not all(re.fullmatch(r"[A-Za-z_][A-Za-z0-9_]*", c) for c in first):
        return False
    return any(c.islower() for c in first) and any(c.isdigit() for c in second)


def _split_tabular_lines(text: str, delimiter: str) -> tuple[list[str], list[list[str]]]:
    header: list[str] | None = None
    data_lines: list[str] = []
    for raw_line in normalize_newlines(text).split("\n"):
        if not raw_line.strip():
            continue
        if raw_line.lstrip().startswith("#"):
            candidate = _parse_comment_header(raw_line, delimiter)
            if candidate is not None:
                header = candidate
            continue
        data_lines.append(raw_line)
    rows = [row for row in csv.reader(io.StringIO("\n".join(data_lines)), delimiter=delimiter) if row]
    if header is None and rows and _looks_like_plain_header(rows):
        header = [c.strip() for c in rows[0]]
        rows = rows[1:]
    col_count = len(header) if header else max((len(r) for r in rows), default=0)
    return header or [f"col{i}" for i in range(col_count)], rows


def _resolve_key_indices(
    header: list[str], asset_name: str, key_registry: dict[str, tuple[str, ...]]
) -> tuple[tuple[str, ...], list[int]]:
    configured = key_registry.get(asset_name)
    if configured:
        return configured, [header.index(col) for col in configured]
    return (header[0] if header else "col0",), [0]


def _format_row_key(key_cols: tuple[str, ...], row: list[str], key_indices: list[int]) -> str:
    return "|".join(f"{col}={row[idx] if idx < len(row) else ''}" for col, idx in zip(key_cols, key_indices))


def canonicalize_tabular(
    text: str, delimiter: str, asset_name: str, key_registry: dict[str, tuple[str, ...]] | None = None
) -> tuple[str, dict[str, dict[str, object]], tuple[AuditAlert, ...], tuple[str, ...]]:
    registry = PRIMARY_KEY_REGISTRY if key_registry is None else key_registry
    header, rows = _split_tabular_lines(text, delimiter)
    key_cols, key_indices = _resolve_key_indices(header, asset_name, registry)
    base_keys = [_format_row_key(key_cols, row, key_indices) for row in rows]
    key_counts = Counter(base_keys)
    alerts = [
        AuditAlert(
            severity="HIGH",
            code="DUPLICATE_PRIMARY_KEY_FALLBACK",
            locator=dup_key,
            message=f"表 {asset_name} 主键 {key_cols} 出现 {count} 次重复，已回退为 (key, row_occurrence_index)",
        )
        for dup_key, count in sorted(key_counts.items())
        if count > 1
    ]
    entries: dict[str, dict[str, object]] = {}
    seen_occ: Counter[str] = Counter()
    for base_key, row in zip(base_keys, rows):
        seen_occ[base_key] += 1
        final_key = f"{base_key}|row_occurrence_index={seen_occ[base_key]}" if key_counts[base_key] > 1 else base_key
        entries[final_key] = {header[i] if i < len(header) else f"col{i}": val for i, val in enumerate(row)}
    canonical_lines = [
        f"{k}\t{json.dumps(entries[k], ensure_ascii=False, sort_keys=True, separators=(',', ':'))}"
        for k in sorted(entries)
    ]
    return "\n".join(canonical_lines) + "\n", entries, tuple(alerts), key_cols


def _scan_lua_long_bracket(text: str, pos: int) -> int | None:
    match = LUA_LONG_OPEN_RE.match(text, pos)
    if not match:
        return None
    closing = "]" + match.group(1) + "]"
    end = text.find(closing, match.end())
    return len(text) if end == -1 else end + len(closing)


def _scan_lua_quoted(text: str, pos: int) -> int:
    quote, idx, length = text[pos], pos + 1, len(text)
    while idx < length:
        if text[idx] == "\\":
            idx += 2
            continue
        if text[idx] == quote:
            return idx + 1
        idx += 1
    return length


def _next_lua_token(text: str, pos: int) -> tuple[str | None, int]:
    ch = text[pos]
    if ch.isspace():
        idx = pos + 1
        while idx < len(text) and text[idx].isspace():
            idx += 1
        return None, idx
    if text.startswith("--", pos):
        long_end = _scan_lua_long_bracket(text, pos + 2)
        if long_end is not None:
            return None, long_end
        nl = text.find("\n", pos + 2)
        return None, len(text) if nl == -1 else nl + 1
    if ch in {"'", '"'}:
        end = _scan_lua_quoted(text, pos)
        return text[pos:end], end
    long_end = _scan_lua_long_bracket(text, pos)
    if long_end is not None:
        return text[pos:long_end], long_end
    for op in LUA_MULTI_OPS:
        if text.startswith(op, pos):
            return op, pos + len(op)
    num_match = LUA_NUM_RE.match(text, pos)
    if num_match:
        return num_match.group(0), num_match.end()
    word_match = LUA_WORD_RE.match(text, pos)
    if word_match:
        return word_match.group(0), word_match.end()
    return ch, pos + 1


def tokenize_lua(text: str) -> list[str]:
    normalized = normalize_newlines(text)
    tokens: list[str] = []
    pos, length = 0, len(normalized)
    while pos < length:
        token, pos = _next_lua_token(normalized, pos)
        if token is not None:
            tokens.append(token)
    return tokens


def canonicalize_lua(text: str) -> tuple[str, dict[str, dict[str, object]]]:
    tokens = tokenize_lua(text)
    canonical = "\n".join(tokens) + ("\n" if tokens else "")
    entries = {"lua_token_stream": {"token_count": len(tokens), "sha256": sha256_bytes(canonical.encode("utf-8"))}}
    return canonical, entries


def _build_result(
    asset_path: str,
    asset_kind: str,
    decoded: DecodedContent,
    canonical_text: str,
    entries: dict[str, dict[str, object]],
    alerts: tuple[AuditAlert, ...] = (),
    key_columns: tuple[str, ...] = (),
) -> CanonicalResult:
    return CanonicalResult(
        asset_path=asset_path,
        asset_kind=asset_kind,
        raw_sha256=decoded.raw_sha256,
        canonical_sha256=sha256_bytes(canonical_text.encode("utf-8")),
        detected_encoding=decoded.detected_encoding,
        newline_style=decoded.newline_style,
        canonical_text=canonical_text,
        entries=entries,
        alerts=alerts,
        key_columns=key_columns,
    )


def canonicalize_bytes(
    raw: bytes, asset_path: str, key_registry: dict[str, tuple[str, ...]] | None = None
) -> CanonicalResult:
    path_obj = Path(asset_path)
    suffix = path_obj.suffix.lower()
    decoded = decode_bytes(raw, suffix)
    if decoded.text is None:
        return CanonicalResult(
            asset_path, "binary", decoded.raw_sha256, decoded.raw_sha256, decoded.detected_encoding, "NONE", None
        )
    if suffix == ".xml":
        canonical_text, entries = canonicalize_xml(decoded.text)
        return _build_result(asset_path, "xml", decoded, canonical_text, entries)
    if suffix in {".tsv", ".csv"}:
        delimiter = "\t" if suffix == ".tsv" else ","
        canonical_text, entries, alerts, key_cols = canonicalize_tabular(
            decoded.text, delimiter, path_obj.name, key_registry
        )
        return _build_result(asset_path, suffix[1:], decoded, canonical_text, entries, alerts, key_cols)
    if suffix == ".lua":
        canonical_text, entries = canonicalize_lua(decoded.text)
        return _build_result(asset_path, "lua", decoded, canonical_text, entries)
    if suffix == ".json":
        canonical_text = json.dumps(json.loads(decoded.text), ensure_ascii=False, sort_keys=True, separators=(",", ":")) + "\n"
        return _build_result(asset_path, "json", decoded, canonical_text, {})
    canonical_text = "\n".join(line.rstrip() for line in normalize_newlines(decoded.text).split("\n")) + "\n"
    return _build_result(asset_path, "text", decoded, canonical_text, {})


def canonicalize_file(
    file_path: Path, repo_root: Path | None = None, key_registry: dict[str, tuple[str, ...]] | None = None
) -> CanonicalResult:
    rel_path = file_path.relative_to(repo_root).as_posix() if repo_root else file_path.as_posix()
    return canonicalize_bytes(file_path.read_bytes(), rel_path, key_registry=key_registry)


def _dump_entry(entry: dict[str, object] | None) -> str | None:
    return None if entry is None else json.dumps(entry, ensure_ascii=False, sort_keys=True)


def _diff_entries(baseline: CanonicalResult, current: CanonicalResult) -> list[AuditAlert]:
    alerts: list[AuditAlert] = []
    for key in sorted(set(baseline.entries) | set(current.entries)):
        old_val, new_val = baseline.entries.get(key), current.entries.get(key)
        if old_val == new_val:
            continue
        if old_val is None:
            code, msg = "SEMANTIC_ENTRY_ADDED", f"新增条目 {key}"
        elif new_val is None:
            code, msg = "SEMANTIC_ENTRY_REMOVED", f"删除条目 {key}"
        else:
            code, msg = "SEMANTIC_ENTRY_CHANGED", f"条目 {key} 发生语义变更"
        alerts.append(AuditAlert("HIGH", code, key, msg, _dump_entry(old_val), _dump_entry(new_val)))
    return alerts


def diff_canonical_assets(baseline: CanonicalResult, current: CanonicalResult) -> list[AuditAlert]:
    if baseline.raw_sha256 == current.raw_sha256:
        return []
    if baseline.canonical_sha256 == current.canonical_sha256:
        return [
            AuditAlert(
                "INFO",
                "FORMAT_DRIFT",
                current.asset_path,
                "仅发生编码/换行/属性序或注释格式漂移，规范化内容哈希未变化",
                baseline.raw_sha256,
                current.raw_sha256,
            )
        ]
    entry_alerts = _diff_entries(baseline, current)
    if entry_alerts:
        return entry_alerts
    return [
        AuditAlert(
            "HIGH",
            "CANONICAL_HASH_CHANGED",
            current.asset_path,
            "规范化内容哈希发生变化",
            baseline.canonical_sha256,
            current.canonical_sha256,
        )
    ]


def discover_authoritative_assets(repo_root: Path) -> list[Path]:
    assets: list[Path] = []
    rm_dir = repo_root / "resource-minimal"
    if rm_dir.is_dir():
        assets.extend(p for p in sorted(rm_dir.rglob("*")) if p.is_file())
    res_dir = repo_root / "server-source" / "src" / "main" / "resources"
    if res_dir.is_dir():
        for p in sorted(res_dir.rglob("*")):
            if not p.is_file():
                continue
            rel = p.relative_to(res_dir).as_posix()
            if rel.startswith("admin-console/") or p.suffix.lower() == ".bin":
                continue
            assets.append(p)
    return assets


def main(argv: list[str] | None = None) -> int:
    parser = argparse.ArgumentParser(description="L111 确定性多编码解码与复合键规范化审计器")
    parser.add_argument("--repo-root", type=Path, default=Path("."), help="仓库根目录路径")
    parser.add_argument("--file", type=Path, default=None, help="仅规范化单个文件路径")
    args = parser.parse_args(argv)
    targets = [args.file] if args.file else discover_authoritative_assets(args.repo_root)
    summary = []
    for path in targets:
        res = canonicalize_file(path, repo_root=args.repo_root if args.file is None else None)
        summary.append(
            {
                "asset_path": res.asset_path,
                "asset_kind": res.asset_kind,
                "detected_encoding": res.detected_encoding,
                "newline_style": res.newline_style,
                "raw_sha256": res.raw_sha256,
                "canonical_sha256": res.canonical_sha256,
                "entry_count": len(res.entries),
                "alert_count": len(res.alerts),
            }
        )
    print(json.dumps({"asset_count": len(summary), "assets": summary}, ensure_ascii=False, indent=2))
    return 0


if __name__ == "__main__":
    sys.exit(main())
