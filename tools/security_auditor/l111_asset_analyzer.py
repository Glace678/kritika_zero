#!/usr/bin/env python3
# 【模块职责】提供 L111 权威资产的多编码规范化、SDB 只读行级摘要、领域语义指纹构建与单文件差异定位。
# 【上游入口与下游输出】由 l111_merkle_engine.py 调用；编排 l111_canonicalizer 与 l111_semantic_diff 输出索引与告警。
# 【线程模型与不变量】单线程纯只读，SQLite 仅用 mode=ro&immutable=1 打开，绝不修改源文件或产生 WAL/SHM 边车。
# 【安全修改指南】调整单域提取或差异逻辑后运行 python3 -m unittest discover -s tools/security_auditor -p "test_l111_*.py" -v。
"""L111 asset canonicalization, semantic fingerprinting, and per-asset diff helpers."""

from __future__ import annotations

import base64
import hashlib
import json
from pathlib import Path
import sqlite3
import struct
import sys
from typing import Any
from urllib.parse import quote
import xml.etree.ElementTree as ET
import zlib

SCRIPT_DIR = Path(__file__).resolve().parent
if str(SCRIPT_DIR) not in sys.path:
    sys.path.insert(0, str(SCRIPT_DIR))

import l111_canonicalizer as canon  # noqa: E402
import l111_semantic_diff as sdiff  # noqa: E402

DOMAIN_SEVERITY = {
    "crypto_sbox": ("CRITICAL", "crypto_sbox_tamper"),
    "lua_formula": ("CRITICAL", "lua_formula_tamper"),
    "protocol_tsv_csv": ("CRITICAL", "protocol_schema_tamper"),
    "sdb": ("CRITICAL", "sdb_tamper"),
    "xml": ("CRITICAL", "xml_config_tamper"),
    "sql_defaults": ("HIGH", "sql_defaults_tamper"),
}
MAX_SEMANTIC_ENTRIES = 2048
MAX_VALUE_LEN = 80
BINARY_BLOCK_SIZE = 1024


def sha256_bytes(data: bytes) -> str:
    return hashlib.sha256(data).hexdigest()


def sha256_text(text: str) -> str:
    return sha256_bytes(text.encode("utf-8"))


def compact_value(value: str) -> str:
    cleaned = " ".join(value.split())
    if len(cleaned) <= MAX_VALUE_LEN:
        return cleaned
    return f"sha256:{sha256_text(cleaned)[:16]}:{cleaned[:48]}"


def make_alert(
    severity: str,
    attack_class: str,
    file_path: str,
    locator: str,
    old_value: str | None,
    new_value: str | None,
    message: str,
) -> dict[str, Any]:
    return {
        "severity": severity,
        "attack_class": attack_class,
        "file_path": file_path,
        "locator": locator,
        "old_value": old_value,
        "new_value": new_value,
        "message": message,
    }


def _put_bounded(index: dict[str, str], key: str, value: str, overflow: list[str]) -> None:
    if len(index) < MAX_SEMANTIC_ENTRIES:
        index[key] = compact_value(value)
    else:
        overflow.append(f"{key}={value}")


def _finalize_index(index: dict[str, str], overflow: list[str]) -> dict[str, str]:
    if overflow:
        digest = sha256_text("\n".join(overflow))[:16]
        index["__overflow__"] = f"count={len(overflow)};sha256={digest}"
    return index


def _read_sdb_tables(
    conn: sqlite3.Connection, rows: list[tuple[str, str, str]],
) -> tuple[list[str], dict[str, str], dict[str, str]]:
    canon_parts, index, overflow, row_digests = [], {}, [], {}
    for obj_type, name, ddl in rows:
        canon_parts.append(f"{obj_type}:{name}:{ddl}")
        if obj_type != "table":
            _put_bounded(index, f"sdb:{obj_type}:{name}", ddl, overflow)
            continue
        quoted = name.replace('"', '""')
        data_rows = conn.execute(f'SELECT * FROM "{quoted}"').fetchall()
        rendered = "\n".join(json.dumps(r, ensure_ascii=False, separators=(",", ":")) for r in data_rows)
        digest = sha256_text(rendered)[:16]
        summary = f"rows={len(data_rows)};sha256={digest}"
        row_digests[name] = summary
        canon_parts.append(f"rows:{name}:{len(data_rows)}:{digest}")
        _put_bounded(index, f"sdb:table:{name}", summary, overflow)
    return canon_parts, _finalize_index(index, overflow), row_digests


def extract_sdb_state(path: Path, raw: bytes) -> tuple[bytes, dict[str, str], dict[str, Any]]:
    magic_ok = raw[:16] == sdiff.SQLITE_MAGIC
    raw_ps = struct.unpack(">H", raw[16:18])[0] if len(raw) >= 18 else 0
    page_size = 65536 if raw_ps == 1 else raw_ps
    if not magic_ok:
        data = {
            "magic_hex": raw[:16].hex(),
            "magic_ok": False,
            "page_size": page_size,
            "tables": [],
            "tables_hash": "",
            "row_digests": {},
        }
        return raw, {"sdb:header:magic": raw[:16].hex()}, data
    uri = f"file:{quote(str(path.resolve()), safe='/:')}?mode=ro&immutable=1"
    conn = sqlite3.connect(uri, uri=True)
    try:
        rows = conn.execute(
            "SELECT type, name, COALESCE(sql, '') FROM sqlite_master "
            "WHERE name NOT LIKE 'sqlite_%' ORDER BY type, name"
        ).fetchall()
        table_ddl = [(name, ddl) for obj_type, name, ddl in rows if obj_type == "table"]
        tables_hash = sha256_text(json.dumps(table_ddl, ensure_ascii=False))[:16]
        canon_parts, index, row_digests = _read_sdb_tables(conn, rows)
        data = {
            "magic_hex": raw[:16].hex(),
            "magic_ok": True,
            "page_size": page_size,
            "tables": [name for name, _ in table_ddl],
            "tables_hash": tables_hash,
            "row_digests": row_digests,
        }
        return "\n".join(canon_parts).encode("utf-8"), index, data
    finally:
        conn.close()


def _extract_properties(raw: bytes) -> dict[str, str]:
    decoded = canon.decode_bytes(raw, ".properties")
    text = canon.normalize_newlines(decoded.text or "")
    props: dict[str, str] = {}
    for lineno, line in enumerate(text.splitlines(), 1):
        stripped = line.strip()
        if not stripped or stripped.startswith("#"):
            continue
        if "=" in stripped:
            key, val = stripped.split("=", 1)
            props[key.strip()] = val.strip()
        else:
            props[f"line:{lineno}"] = stripped
    return props


def canonicalize_asset_sha(rel_path: str, path: Path, domain: str, raw: bytes) -> str:
    if domain == "sdb":
        canon_bytes, _, _ = extract_sdb_state(path, raw)
        return sha256_bytes(canon_bytes)
    if domain == "crypto_sbox":
        return sha256_bytes(raw)
    if domain == "xml":
        decoded = canon.decode_bytes(raw, ".xml")
        if decoded.text and "<!DOCTYPE" in decoded.text.upper():
            raise ValueError(f"XML DOCTYPE declarations are forbidden: {path.name}")
    try:
        return canon.canonicalize_bytes(raw, rel_path).canonical_sha256
    except ET.ParseError:
        text = sdiff.decode_text(raw).replace("\r\n", "\n")
        return sha256_text("\n".join(line.rstrip() for line in text.splitlines()))


def _pack_raw_z(raw: bytes) -> str | None:
    if len(raw) > sdiff.MAX_RAW_CACHE:
        return None
    return base64.b64encode(zlib.compress(raw, 6)).decode("ascii")


def _index_from_fingerprint(kind: str, data: dict[str, Any], raw: bytes) -> dict[str, str]:
    index: dict[str, str] = {}
    overflow: list[str] = []
    if kind == "xml":
        if data.get("parse_error"):
            return {"__parse_error__": compact_value(str(data["parse_error"]))}
        for xpath, val in sorted(data.get("nodes", {}).items()):
            _put_bounded(index, xpath, str(val), overflow)
        return _finalize_index(index, overflow)
    if kind == "lua":
        for fname, info in sorted(data.get("functions", {}).items()):
            _put_bounded(index, f"function:{fname}@L{info['start_line']}", f"L{info['start_line']};tok={info['token_hash']}", overflow)
        return _finalize_index(index, overflow)
    if kind in ("opcodes_csv", "tsv"):
        for pk, row in sorted(data.get("rows", {}).items()):
            _put_bounded(index, f"key:{pk}", json.dumps(row, sort_keys=True, ensure_ascii=False), overflow)
        return _finalize_index(index, overflow)
    if kind == "sql":
        for table, rows in sorted(data.get("tables", {}).items()):
            for pk, row in sorted(rows.items()):
                _put_bounded(index, f"table:{table}:pk={pk}", json.dumps(row, sort_keys=True, ensure_ascii=False), overflow)
        return _finalize_index(index, overflow)
    for offset in range(0, len(raw), BINARY_BLOCK_SIZE):
        end = min(offset + BINARY_BLOCK_SIZE, len(raw)) - 1
        _put_bounded(index, f"offset:0x{offset:04x}..0x{end:04x}", f"sha256:{sha256_bytes(raw[offset:end + 1])[:16]}", overflow)
    return _finalize_index(index, overflow)


def build_fingerprint(rel_path: str, path: Path, domain: str, raw: bytes) -> tuple[dict[str, str], dict[str, Any]]:
    kind = sdiff.classify_file(rel_path)
    if domain == "sdb":
        _, sdb_index, sdb_data = extract_sdb_state(path, raw)
        fp = {"kind": "sdb", "size": len(raw), "sha256": sha256_bytes(raw), "raw_z": None, "data": sdb_data}
        return sdb_index, fp
    if path.suffix.lower() == ".properties":
        props = _extract_properties(raw)
        index = {f"key:{k}": compact_value(v) for k, v in sorted(props.items())}
        fp = {"kind": "properties", "size": len(raw), "sha256": sha256_bytes(raw), "raw_z": None, "data": {"props": props}}
        return index, fp
    extractors = {
        "xml": lambda: sdiff.extract_xml(raw),
        "lua": lambda: sdiff.extract_lua(raw),
        "opcodes_csv": lambda: sdiff.extract_opcodes_csv(raw),
        "tsv": lambda: sdiff.extract_tsv(rel_path, raw),
        "sql": lambda: sdiff.extract_sql(raw),
    }
    data = extractors[kind]() if kind in extractors else {"length": len(raw)}
    raw_z = _pack_raw_z(raw) if kind == "binary" else None
    fp = {"kind": kind, "size": len(raw), "sha256": sha256_bytes(raw), "raw_z": raw_z, "data": data}
    return _index_from_fingerprint(kind, data, raw), fp


def convert_sdiff_alerts(
    raw_alerts: list[dict[str, Any]], domain: str, rel_path: str,
) -> list[dict[str, Any]]:
    _, default_attack = DOMAIN_SEVERITY[domain]
    converted: list[dict[str, Any]] = []
    for item in raw_alerts:
        sev = item["severity"]
        attack = "cosmetic_drift" if sev == "INFO" else default_attack
        converted.append(make_alert(
            sev, attack, rel_path, item["locator"],
            item.get("old_value"), item.get("new_value"), item.get("reason", ""),
        ))
    return converted


def _diff_sdb_detailed(rel_path: str, old_fp: dict[str, Any], new_fp: dict[str, Any]) -> list[dict[str, Any]]:
    alerts = convert_sdiff_alerts(sdiff.diff_sdb(rel_path, old_fp, new_fp), "sdb", rel_path)
    old_rows = old_fp.get("data", {}).get("row_digests", {})
    new_rows = new_fp.get("data", {}).get("row_digests", {})
    for table in sorted(set(old_rows) | set(new_rows)):
        if old_rows.get(table) != new_rows.get(table):
            alerts.append(make_alert(
                "CRITICAL", "sdb_tamper", rel_path, f"sdb:table:{table}",
                old_rows.get(table), new_rows.get(table),
                f"SDB table row digest changed for {table}",
            ))
    return alerts


def _diff_properties_detailed(rel_path: str, old_fp: dict[str, Any], new_fp: dict[str, Any]) -> list[dict[str, Any]]:
    old_p = old_fp.get("data", {}).get("props", {})
    new_p = new_fp.get("data", {}).get("props", {})
    return [
        make_alert(
            "CRITICAL", "protocol_schema_tamper", rel_path, f"key:{k}",
            old_p.get(k), new_p.get(k), f"Properties key {k} changed",
        )
        for k in sorted(set(old_p) | set(new_p))
        if old_p.get(k) != new_p.get(k)
    ]


def diff_with_fingerprints(
    rel_path: str, domain: str, path: Path, old_fp: dict[str, Any], new_fp: dict[str, Any],
) -> list[dict[str, Any]]:
    kind = new_fp.get("kind", "binary")
    if kind == "sdb":
        return _diff_sdb_detailed(rel_path, old_fp, new_fp)
    if kind == "properties":
        return _diff_properties_detailed(rel_path, old_fp, new_fp)
    if kind == "sbox":
        return convert_sdiff_alerts(sdiff.audit_sbox_bytes(rel_path, path.read_bytes()), domain, rel_path)
    differs = {
        "xml": lambda: sdiff.diff_xml(rel_path, old_fp, new_fp),
        "lua": lambda: sdiff.diff_lua(rel_path, old_fp, new_fp),
        "opcodes_csv": lambda: sdiff.diff_opcodes_csv(rel_path, old_fp, new_fp),
        "tsv": lambda: sdiff.diff_tsv(rel_path, old_fp, new_fp),
        "sql": lambda: sdiff.diff_sql(rel_path, old_fp, new_fp),
    }
    if kind in differs:
        return convert_sdiff_alerts(differs[kind](), domain, rel_path)
    old_raw = sdiff._unpack_raw(old_fp.get("raw_z"))
    if old_raw is not None:
        off, ov, nv = sdiff.find_first_byte_diff(old_raw, path.read_bytes())
        return [make_alert(
            "CRITICAL", DOMAIN_SEVERITY[domain][1], rel_path,
            f"{rel_path}:offset=0x{off:04x}", ov, nv, "Binary byte drift detected",
        )]
    return []
