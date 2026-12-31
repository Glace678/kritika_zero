#!/usr/bin/env python3
"""【模块职责】提供权威静态资产的两级确定性 Merkle 清单签发（seal）、快速校验（verify）与语义差异审计（diff）。
【上游入口与下游输出】只读扫描 resource-minimal/（或外部 Resource/）与 server-source/src/main/resources/，输出确定性 JSON 清单或告警报告。
【线程模型与不变量】单线程只读访问资产与 SQLite（mode=ro&immutable=1），不写入任何资产目录，无变动时间戳保证字节级复现。
【安全修改指南】修改资产分类、叶子哈希或告警字段前，必须同步更新 l111_manifest.schema.json 并运行 unittest 回归套件。
"""
from __future__ import annotations

import argparse
import hashlib
import json
import os
from pathlib import Path
import re
import sqlite3
import sys
import time
from typing import Any
from urllib.parse import quote
import xml.etree.ElementTree as ET

SCHEMA_VERSION = "1.0.0"
DOMAINS = (
    "crypto_sbox", "lua_formula", "protocol_tsv_csv",
    "sdb", "sql_defaults", "xml",
)
RESOURCE_EXT_DOMAINS = {".xml": "xml", ".lua": "lua_formula", ".db": "sdb", ".sdb": "sdb"}
SERVER_EXT_DOMAINS = {
    ".xml": "xml", ".lua": "lua_formula", ".db": "sdb", ".sdb": "sdb",
    ".csv": "protocol_tsv_csv", ".tsv": "protocol_tsv_csv",
    ".properties": "protocol_tsv_csv", ".sql": "sql_defaults", ".bin": "crypto_sbox",
}
DOMAIN_SEVERITY = {
    "crypto_sbox": ("CRITICAL", "crypto_sbox_tamper"),
    "lua_formula": ("CRITICAL", "lua_formula_tamper"),
    "protocol_tsv_csv": ("CRITICAL", "protocol_schema_tamper"),
    "sdb": ("CRITICAL", "sdb_tamper"),
    "xml": ("CRITICAL", "xml_config_tamper"),
    "sql_defaults": ("HIGH", "sql_defaults_tamper"),
}
TABLE_SEPARATORS = {".tsv": "\t", ".csv": ",", ".properties": "="}
MAX_SEMANTIC_ENTRIES = 2048
MAX_VALUE_LEN = 80
BINARY_BLOCK_SIZE = 1024
LUA_BLOCK_COMMENT_RE = re.compile(r"--\[\[.*?\]\]", re.DOTALL)
LUA_FUNC_RE = re.compile(r"^\s*(?:local\s+)?function\s+([A-Za-z0-9_.:]+)")
SQL_TABLE_RE = re.compile(
    r"(?:INSERT\s+(?:OR\s+\w+\s+)?INTO|CREATE\s+TABLE\s+(?:IF\s+NOT\s+EXISTS\s+)?|UPDATE|DELETE\s+FROM)"
    r"\s+[`\"'\[]?([A-Za-z0-9_]+)",
    re.IGNORECASE,
)


def sha256_bytes(data: bytes) -> str:
    return hashlib.sha256(data).hexdigest()


def sha256_text(text: str) -> str:
    return sha256_bytes(text.encode("utf-8"))


def compact_value(value: str) -> str:
    cleaned = " ".join(value.split())
    if len(cleaned) <= MAX_VALUE_LEN:
        return cleaned
    return f"sha256:{sha256_text(cleaned)[:16]}:{cleaned[:48]}"


def decode_text(raw: bytes) -> str:
    if raw.startswith((b"\xff\xfe", b"\xfe\xff")):
        return raw.decode("utf-16")
    for encoding in ("utf-8-sig", "cp949", "latin-1"):
        try:
            return raw.decode(encoding)
        except UnicodeDecodeError:
            continue
    return raw.decode("latin-1")


def compute_leaf_hash(
    rel_path: str, size_bytes: int, raw_sha: str, canonical_sha: str, semantic_sha: str,
) -> str:
    return sha256_text(f"leaf:{rel_path}:{size_bytes}:{raw_sha}:{canonical_sha}:{semantic_sha}")


def merkle_fold(hashes: list[str]) -> str:
    level = list(hashes)
    while len(level) > 1:
        if len(level) % 2 == 1:
            level.append(level[-1])
        level = [sha256_text(f"node:{level[i]}:{level[i + 1]}") for i in range(0, len(level), 2)]
    return level[0]


def compute_tree_roots(assets: list[dict[str, Any]]) -> tuple[dict[str, str], str]:
    grouped: dict[str, list[str]] = {domain: [] for domain in DOMAINS}
    for item in sorted(assets, key=lambda entry: entry["rel_path"]):
        grouped[item["domain"]].append(item["leaf_hash"])
    domain_roots: dict[str, str] = {}
    for domain in DOMAINS:
        leaves = grouped[domain]
        if not leaves:
            domain_roots[domain] = sha256_text(f"empty_domain:{domain}")
        else:
            domain_roots[domain] = sha256_text(f"domain:{domain}:{merkle_fold(leaves)}")
    top_leaves = [sha256_text(f"domain_root:{d}:{domain_roots[d]}") for d in DOMAINS]
    return domain_roots, merkle_fold(top_leaves)


def _walk_dir(
    base_dir: Path, prefix: str, ext_map: dict[str, str],
    skip_dirs: set[str], results: dict[str, tuple[Path, str]],
) -> None:
    if not base_dir.is_dir():
        return
    for root, dirs, files in os.walk(base_dir):
        dirs[:] = sorted(d for d in dirs if d not in skip_dirs)
        rel_root = Path(root).relative_to(base_dir)
        for name in sorted(files):
            domain = ext_map.get(Path(name).suffix.lower())
            if domain is None:
                continue
            rel_posix = (Path(prefix) / rel_root / name).as_posix()
            results[rel_posix] = (Path(root) / name, domain)


def discover_assets(repo_root: Path, resource_root: Path | None = None) -> list[tuple[str, Path, str]]:
    found: dict[str, tuple[Path, str]] = {}
    if resource_root is not None:
        _walk_dir(resource_root, "Resource", RESOURCE_EXT_DOMAINS, set(), found)
    else:
        _walk_dir(repo_root / "resource-minimal", "resource-minimal", RESOURCE_EXT_DOMAINS, set(), found)
    server_res = repo_root / "server-source" / "src" / "main" / "resources"
    _walk_dir(server_res, "server-source/src/main/resources", SERVER_EXT_DOMAINS, {"admin-console"}, found)
    return [(rel, path, domain) for rel, (path, domain) in sorted(found.items())]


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


def _canonicalize_xml_node(
    node: ET.Element, xpath: str, lines: list[str], index: dict[str, str], overflow: list[str],
) -> None:
    attrs = sorted(node.attrib.items())
    attr_str = " ".join(f'{k}="{v}"' for k, v in attrs)
    text = (node.text or "").strip()
    lines.append(f"<{node.tag} {attr_str}>{text}")
    if attrs:
        payload = attr_str if not text else f"{attr_str}|{text}"
        _put_bounded(index, xpath, payload, overflow)
    elif text:
        _put_bounded(index, xpath, text, overflow)
    counts: dict[str, int] = {}
    for child in node:
        counts[child.tag] = counts.get(child.tag, 0) + 1
        _canonicalize_xml_node(child, f"{xpath}/{child.tag}[{counts[child.tag]}]", lines, index, overflow)
    lines.append(f"</{node.tag}>")


def index_xml(path: Path, raw: bytes) -> tuple[bytes, dict[str, str]]:
    text = decode_text(raw)
    if "<!DOCTYPE" in text.upper():
        raise ValueError(f"XML DOCTYPE declarations are forbidden: {path.name}")
    try:
        root = ET.fromstring(text)
    except ET.ParseError as exc:
        normalized = "\n".join(line.rstrip() for line in text.replace("\r\n", "\n").splitlines())
        return normalized.encode("utf-8"), {"__parse_error__": compact_value(str(exc))}
    lines: list[str] = []
    index: dict[str, str] = {}
    overflow: list[str] = []
    _canonicalize_xml_node(root, f"/{root.tag}[1]", lines, index, overflow)
    return "\n".join(lines).encode("utf-8"), _finalize_index(index, overflow)


def index_lua(_path: Path, raw: bytes) -> tuple[bytes, dict[str, str]]:
    text = decode_text(raw).replace("\r\n", "\n").replace("\r", "\n")
    stripped = LUA_BLOCK_COMMENT_RE.sub("", text)
    canon_lines: list[str] = []
    index: dict[str, str] = {}
    overflow: list[str] = []
    cur_key, cur_body = "chunk@L1", []
    for lineno, line in enumerate(stripped.splitlines(), start=1):
        code = line.split("--", 1)[0].rstrip()
        if not code.strip():
            continue
        canon_lines.append(code)
        match = LUA_FUNC_RE.match(code)
        if match:
            if cur_body:
                _put_bounded(index, cur_key, "\n".join(cur_body), overflow)
            cur_key, cur_body = f"function:{match.group(1)}@L{lineno}", [code]
        else:
            cur_body.append(code)
    if cur_body:
        _put_bounded(index, cur_key, "\n".join(cur_body), overflow)
    return "\n".join(canon_lines).encode("utf-8"), _finalize_index(index, overflow)


def index_table_or_props(path: Path, raw: bytes) -> tuple[bytes, dict[str, str]]:
    suffix = path.suffix.lower()
    sep = TABLE_SEPARATORS.get(suffix, "\t")
    text = decode_text(raw).replace("\r\n", "\n").replace("\r", "\n")
    canon_lines: list[str] = []
    index: dict[str, str] = {}
    overflow: list[str] = []
    seen: dict[str, int] = {}
    for lineno, line in enumerate(text.splitlines(), start=1):
        stripped = line.strip()
        if not stripped or stripped.startswith("#"):
            continue
        canon_lines.append(stripped)
        parts = stripped.split(sep, 2)
        base_key = parts[0].strip() if suffix == ".properties" else "|".join(p.strip() for p in parts[:2])
        base_key = base_key or f"line:{lineno}"
        count = seen.get(base_key, 0) + 1
        seen[base_key] = count
        key = base_key if count == 1 else f"{base_key}#{count}"
        val = stripped.split("=", 1)[1].strip() if suffix == ".properties" and "=" in stripped else stripped
        _put_bounded(index, f"key:{key}", val, overflow)
    return "\n".join(canon_lines).encode("utf-8"), _finalize_index(index, overflow)


def index_sql(_path: Path, raw: bytes) -> tuple[bytes, dict[str, str]]:
    text = decode_text(raw).replace("\r\n", "\n").replace("\r", "\n")
    canon_lines: list[str] = []
    index: dict[str, str] = {}
    overflow: list[str] = []
    table_seq: dict[str, int] = {}
    for lineno, line in enumerate(text.splitlines(), start=1):
        code = line.split("--", 1)[0].strip()
        if not code:
            continue
        canon_lines.append(code)
        match = SQL_TABLE_RE.search(code)
        table = match.group(1) if match else f"line_{lineno}"
        seq = table_seq.get(table, 0) + 1
        table_seq[table] = seq
        _put_bounded(index, f"table:{table}#stmt:{seq}", code, overflow)
    return "\n".join(canon_lines).encode("utf-8"), _finalize_index(index, overflow)


def index_binary(_path: Path, raw: bytes) -> tuple[bytes, dict[str, str]]:
    index: dict[str, str] = {}
    overflow: list[str] = []
    for offset in range(0, len(raw), BINARY_BLOCK_SIZE):
        end = min(offset + BINARY_BLOCK_SIZE, len(raw)) - 1
        chunk = raw[offset : end + 1]
        _put_bounded(index, f"offset:0x{offset:04x}..0x{end:04x}", f"sha256:{sha256_bytes(chunk)[:16]}", overflow)
    return raw, _finalize_index(index, overflow)


def index_sdb(path: Path, raw: bytes) -> tuple[bytes, dict[str, str]]:
    if not raw.startswith(b"SQLite format 3\x00"):
        return index_binary(path, raw)
    uri = f"file:{quote(str(path.resolve()))}?mode=ro&immutable=1"
    conn = sqlite3.connect(uri, uri=True)
    try:
        rows = conn.execute(
            "SELECT type, name, COALESCE(sql, '') FROM sqlite_master WHERE name NOT LIKE 'sqlite_%' ORDER BY type, name"
        ).fetchall()
        canon_parts: list[str] = []
        index: dict[str, str] = {}
        overflow: list[str] = []
        for obj_type, name, ddl in rows:
            canon_parts.append(f"{obj_type}:{name}:{ddl}")
            if obj_type != "table":
                _put_bounded(index, f"sdb:{obj_type}:{name}", ddl, overflow)
                continue
            quoted = name.replace('"', '""')
            data_rows = conn.execute(f'SELECT * FROM "{quoted}"').fetchall()
            rendered = "\n".join(json.dumps(r, ensure_ascii=False, separators=(",", ":")) for r in data_rows)
            digest = sha256_text(rendered)[:16]
            canon_parts.append(f"rows:{name}:{len(data_rows)}:{digest}")
            _put_bounded(index, f"sdb:table:{name}", f"rows={len(data_rows)};sha256={digest}", overflow)
        return "\n".join(canon_parts).encode("utf-8"), _finalize_index(index, overflow)
    finally:
        conn.close()


DOMAIN_INDEXERS = {
    "xml": index_xml,
    "lua_formula": index_lua,
    "protocol_tsv_csv": index_table_or_props,
    "sql_defaults": index_sql,
    "sdb": index_sdb,
    "crypto_sbox": index_binary,
}


def analyze_asset(rel_path: str, path: Path, domain: str) -> dict[str, Any]:
    raw = path.read_bytes()
    canonical_bytes, semantic_index = DOMAIN_INDEXERS[domain](path, raw)
    raw_sha = sha256_bytes(raw)
    canonical_sha = sha256_bytes(canonical_bytes)
    semantic_json = json.dumps(semantic_index, sort_keys=True, ensure_ascii=False, separators=(",", ":"))
    semantic_sha = sha256_text(semantic_json)
    leaf = compute_leaf_hash(rel_path, len(raw), raw_sha, canonical_sha, semantic_sha)
    return {
        "rel_path": rel_path, "domain": domain, "size_bytes": len(raw),
        "raw_sha256": raw_sha, "canonical_sha256": canonical_sha,
        "semantic_sha256": semantic_sha, "leaf_hash": leaf, "semantic_index": semantic_index,
    }


def build_manifest(repo_root: Path, resource_root: Path | None = None) -> dict[str, Any]:
    discovered = discover_assets(repo_root, resource_root)
    assets = [analyze_asset(rel, path, domain) for rel, path, domain in discovered]
    domain_roots, merkle_root = compute_tree_roots(assets)
    domain_counts = {domain: 0 for domain in DOMAINS}
    for entry in assets:
        domain_counts[entry["domain"]] += 1
    return {
        "schema_version": SCHEMA_VERSION, "hash_algorithm": "sha256",
        "merkle_root": merkle_root, "domain_roots": domain_roots,
        "summary": {
            "asset_count": len(assets),
            "total_bytes": sum(entry["size_bytes"] for entry in assets),
            "domain_counts": domain_counts,
        },
        "assets": assets,
    }


def make_alert(
    severity: str, attack_class: str, file_path: str, locator: str,
    old_value: str | None, new_value: str | None, message: str,
) -> dict[str, Any]:
    return {
        "severity": severity, "attack_class": attack_class, "file_path": file_path,
        "locator": locator, "old_value": old_value, "new_value": new_value, "message": message,
    }


def verify_manifest_integrity(manifest: dict[str, Any], manifest_label: str) -> list[dict[str, Any]]:
    alerts: list[dict[str, Any]] = []
    assets = manifest.get("assets", [])
    for entry in assets:
        expected_leaf = compute_leaf_hash(
            entry["rel_path"], entry["size_bytes"], entry["raw_sha256"],
            entry["canonical_sha256"], entry["semantic_sha256"],
        )
        if expected_leaf != entry["leaf_hash"]:
            alerts.append(make_alert(
                "CRITICAL", "manifest_tamper", manifest_label, f"asset:{entry['rel_path']}",
                entry["leaf_hash"], expected_leaf, "Manifest leaf_hash does not match asset hashes",
            ))
    domain_roots, merkle_root = compute_tree_roots(assets)
    if domain_roots != manifest.get("domain_roots"):
        alerts.append(make_alert(
            "CRITICAL", "manifest_tamper", manifest_label, "domain_roots",
            json.dumps(manifest.get("domain_roots"), sort_keys=True),
            json.dumps(domain_roots, sort_keys=True),
            "Manifest domain_roots mismatch recomputed values",
        ))
    if merkle_root != manifest.get("merkle_root"):
        alerts.append(make_alert(
            "CRITICAL", "manifest_tamper", manifest_label, "merkle_root",
            str(manifest.get("merkle_root")), merkle_root,
            "Manifest merkle_root mismatch recomputed root",
        ))
    return alerts


def diff_asset_entry(old_entry: dict[str, Any], new_entry: dict[str, Any]) -> list[dict[str, Any]]:
    rel_path = old_entry["rel_path"]
    same_canon = old_entry["canonical_sha256"] == new_entry["canonical_sha256"]
    same_sem = old_entry["semantic_sha256"] == new_entry["semantic_sha256"]
    if same_canon and same_sem:
        return [make_alert(
            "INFO", "cosmetic_drift", rel_path, "file",
            old_entry["raw_sha256"], new_entry["raw_sha256"],
            "Raw bytes changed without canonical or semantic drift (whitespace/comment change)",
        )]
    severity, attack_class = DOMAIN_SEVERITY[old_entry["domain"]]
    old_idx = old_entry.get("semantic_index", {})
    new_idx = new_entry.get("semantic_index", {})
    alerts = [
        make_alert(
            severity, attack_class, rel_path, key, old_idx.get(key), new_idx.get(key),
            f"Semantic change detected in {old_entry['domain']} asset at {key}",
        )
        for key in sorted(set(old_idx) | set(new_idx))
        if old_idx.get(key) != new_idx.get(key)
    ]
    if not alerts:
        alerts.append(make_alert(
            severity, attack_class, rel_path, "file",
            old_entry["canonical_sha256"], new_entry["canonical_sha256"],
            f"Canonical content changed in {old_entry['domain']} asset",
        ))
    return alerts


def _verify_single_asset(
    rel_path: str, entry: dict[str, Any], path: Path, domain: str, detailed: bool,
) -> tuple[dict[str, Any], list[dict[str, Any]]]:
    raw = path.read_bytes()
    if len(raw) == entry["size_bytes"] and sha256_bytes(raw) == entry["raw_sha256"]:
        return entry, []
    current = analyze_asset(rel_path, path, domain)
    if detailed:
        return current, diff_asset_entry(entry, current)
    severity, attack_class = DOMAIN_SEVERITY[domain]
    alert = make_alert(
        severity, attack_class, rel_path, "file", entry["raw_sha256"], current["raw_sha256"],
        "Asset size or raw SHA-256 mismatch detected in verify fast-path",
    )
    return current, [alert]


def audit_against_manifest(
    repo_root: Path, manifest: dict[str, Any], manifest_label: str,
    mode: str, resource_root: Path | None = None, with_diff: bool = False,
) -> dict[str, Any]:
    start = time.perf_counter()
    alerts = verify_manifest_integrity(manifest, manifest_label)
    expected = {entry["rel_path"]: entry for entry in manifest.get("assets", [])}
    discovered = {rel: (path, domain) for rel, path, domain in discover_assets(repo_root, resource_root)}
    effective_assets: list[dict[str, Any]] = []
    detailed = mode == "diff" or with_diff
    for rel_path in sorted(expected):
        entry = expected[rel_path]
        if rel_path not in discovered:
            alerts.append(make_alert(
                "CRITICAL", "asset_missing", rel_path, "file",
                entry["raw_sha256"], None, "Authoritative asset is missing from disk",
            ))
            continue
        path, domain = discovered[rel_path]
        eff, asset_alerts = _verify_single_asset(rel_path, entry, path, domain, detailed)
        effective_assets.append(eff)
        alerts.extend(asset_alerts)
    for rel_path in sorted(set(discovered) - set(expected)):
        path, domain = discovered[rel_path]
        current = analyze_asset(rel_path, path, domain)
        effective_assets.append(current)
        alerts.append(make_alert(
            "HIGH", "asset_added", rel_path, "file",
            None, current["raw_sha256"], "Unexpected authoritative asset found on disk",
        ))
    _, current_root = compute_tree_roots(effective_assets)
    return {
        "mode": mode, "ok": len(alerts) == 0, "checked_files": len(discovered),
        "elapsed_ms": round((time.perf_counter() - start) * 1000.0, 2),
        "merkle_root": current_root, "manifest_merkle_root": manifest.get("merkle_root", ""),
        "alerts": alerts,
    }


def serialize_json(payload: dict[str, Any]) -> str:
    return json.dumps(payload, indent=2, sort_keys=True, ensure_ascii=False) + "\n"


def build_parser() -> argparse.ArgumentParser:
    parser = argparse.ArgumentParser(description="L111 deterministic Merkle manifest and seal/verify/diff auditor")
    sub = parser.add_subparsers(dest="command", required=True)
    for name in ("seal", "verify", "diff"):
        cmd = sub.add_parser(name)
        cmd.add_argument("--repo-root", default=".", help="Repository root directory")
        cmd.add_argument("--resource-root", default=None, help="Optional external Resource/ directory")
        if name == "seal":
            cmd.add_argument("--output", default=None, help="Output manifest JSON path")
        else:
            cmd.add_argument("--manifest", required=True, help="Baseline manifest JSON path")
        if name == "verify":
            cmd.add_argument("--with-diff", action="store_true", help="Include semantic diff alerts on mismatch")
    return parser


def main(argv: list[str] | None = None) -> int:
    args = build_parser().parse_args(argv)
    repo_root = Path(args.repo_root).resolve()
    resource_root = Path(args.resource_root).resolve() if args.resource_root else None
    if args.command == "seal":
        manifest = build_manifest(repo_root, resource_root)
        rendered = serialize_json(manifest)
        if args.output:
            Path(args.output).write_text(rendered, encoding="utf-8")
            sys.stdout.write(serialize_json({
                "mode": "seal", "ok": True, "output": args.output,
                "merkle_root": manifest["merkle_root"],
                "domain_roots": manifest["domain_roots"],
                "summary": manifest["summary"],
            }))
        else:
            sys.stdout.write(rendered)
        return 0
    manifest_path = Path(args.manifest)
    manifest = json.loads(manifest_path.read_text(encoding="utf-8"))
    report = audit_against_manifest(
        repo_root, manifest, manifest_path.name, args.command,
        resource_root=resource_root, with_diff=getattr(args, "with_diff", False),
    )
    sys.stdout.write(serialize_json(report))
    return 0 if report["ok"] else 1


if __name__ == "__main__":
    raise SystemExit(main())
