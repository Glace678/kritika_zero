#!/usr/bin/env python3
# 【模块职责】提供 L111 两级确定性 Merkle 清单构建、快速路径校验与多资产审计编排引擎。
# 【上游入口与下游输出】由 l111_asset_integrity_manifest.py 调用；调用 l111_asset_analyzer 输出清单与告警。
# 【线程模型与不变量】单线程只读扫描，不含变动时间戳确保字节级复现；verify 快速路径命中即跳过语义解析。
# 【安全修改指南】调整资产域、叶子哈希或告警字段时同步更新 l111_manifest.schema.json 并运行 test_l111_*.py。
"""L111 two-level deterministic Merkle manifest and fast-path audit engine."""

from __future__ import annotations

import json
import os
from pathlib import Path
import sys
import time
from typing import Any

SCRIPT_DIR = Path(__file__).resolve().parent
if str(SCRIPT_DIR) not in sys.path:
    sys.path.insert(0, str(SCRIPT_DIR))

from l111_asset_analyzer import (  # noqa: E402
    DOMAIN_SEVERITY,
    build_fingerprint,
    canonicalize_asset_sha,
    convert_sdiff_alerts,
    diff_with_fingerprints,
    make_alert,
    sha256_bytes,
    sha256_text,
)
import l111_semantic_diff as sdiff  # noqa: E402

SCHEMA_VERSION = "1.0.0"
DOMAINS = (
    "crypto_sbox",
    "lua_formula",
    "protocol_tsv_csv",
    "sdb",
    "sql_defaults",
    "xml",
)
RESOURCE_EXT_DOMAINS = {".xml": "xml", ".lua": "lua_formula", ".db": "sdb", ".sdb": "sdb"}
SERVER_EXT_DOMAINS = {
    ".xml": "xml",
    ".lua": "lua_formula",
    ".db": "sdb",
    ".sdb": "sdb",
    ".csv": "protocol_tsv_csv",
    ".tsv": "protocol_tsv_csv",
    ".properties": "protocol_tsv_csv",
    ".sql": "sql_defaults",
    ".bin": "crypto_sbox",
}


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
    base_dir: Path,
    prefix: str,
    ext_map: dict[str, str],
    skip_dirs: set[str],
    results: dict[str, tuple[Path, str]],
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


def analyze_asset(rel_path: str, path: Path, domain: str) -> dict[str, Any]:
    raw = path.read_bytes()
    raw_sha = sha256_bytes(raw)
    canonical_sha = canonicalize_asset_sha(rel_path, path, domain, raw)
    semantic_index, semantic_fp = build_fingerprint(rel_path, path, domain, raw)
    semantic_json = json.dumps(semantic_index, sort_keys=True, ensure_ascii=False, separators=(",", ":"))
    semantic_sha = sha256_text(semantic_json)
    leaf = compute_leaf_hash(rel_path, len(raw), raw_sha, canonical_sha, semantic_sha)
    return {
        "rel_path": rel_path,
        "domain": domain,
        "size_bytes": len(raw),
        "raw_sha256": raw_sha,
        "canonical_sha256": canonical_sha,
        "semantic_sha256": semantic_sha,
        "leaf_hash": leaf,
        "semantic_index": semantic_index,
        "semantic_fingerprint": semantic_fp,
    }


def build_manifest(repo_root: Path, resource_root: Path | None = None) -> dict[str, Any]:
    discovered = discover_assets(repo_root, resource_root)
    assets = [analyze_asset(rel, path, domain) for rel, path, domain in discovered]
    domain_roots, merkle_root = compute_tree_roots(assets)
    domain_counts = {domain: 0 for domain in DOMAINS}
    for entry in assets:
        domain_counts[entry["domain"]] += 1
    return {
        "schema_version": SCHEMA_VERSION,
        "hash_algorithm": "sha256",
        "merkle_root": merkle_root,
        "domain_roots": domain_roots,
        "summary": {
            "asset_count": len(assets),
            "total_bytes": sum(entry["size_bytes"] for entry in assets),
            "domain_counts": domain_counts,
        },
        "assets": assets,
    }


def verify_manifest_integrity(manifest: dict[str, Any], manifest_label: str) -> list[dict[str, Any]]:
    alerts: list[dict[str, Any]] = []
    assets = manifest.get("assets", [])
    for entry in assets:
        expected_leaf = compute_leaf_hash(
            entry["rel_path"],
            entry["size_bytes"],
            entry["raw_sha256"],
            entry["canonical_sha256"],
            entry["semantic_sha256"],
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


def diff_asset_entry(
    old_entry: dict[str, Any], new_entry: dict[str, Any], path: Path | None = None,
) -> list[dict[str, Any]]:
    rel_path = old_entry["rel_path"]
    domain = old_entry["domain"]
    same_canon = old_entry["canonical_sha256"] == new_entry["canonical_sha256"]
    same_sem = old_entry["semantic_sha256"] == new_entry["semantic_sha256"]
    if same_canon and same_sem:
        return [make_alert(
            "INFO", "cosmetic_drift", rel_path, f"{rel_path}:formatting",
            old_entry["raw_sha256"], new_entry["raw_sha256"],
            "Raw bytes changed without canonical or semantic drift (whitespace/comment/encoding change)",
        )]
    old_fp = old_entry.get("semantic_fingerprint")
    new_fp = new_entry.get("semantic_fingerprint")
    if old_fp and new_fp and path is not None:
        fp_alerts = diff_with_fingerprints(rel_path, domain, path, old_fp, new_fp)
        if fp_alerts:
            return fp_alerts
    severity, attack_class = DOMAIN_SEVERITY[domain]
    old_idx = old_entry.get("semantic_index", {})
    new_idx = new_entry.get("semantic_index", {})
    alerts = [
        make_alert(
            severity, attack_class, rel_path, key, old_idx.get(key), new_idx.get(key),
            f"Semantic change detected in {domain} asset at {key}",
        )
        for key in sorted(set(old_idx) | set(new_idx))
        if old_idx.get(key) != new_idx.get(key)
    ]
    if alerts:
        return alerts
    return [make_alert(
        severity, attack_class, rel_path, "file",
        old_entry["canonical_sha256"], new_entry["canonical_sha256"],
        f"Canonical content changed in {domain} asset",
    )]


def _verify_single_asset(
    rel_path: str, entry: dict[str, Any], path: Path, domain: str, detailed: bool,
) -> tuple[dict[str, Any], list[dict[str, Any]]]:
    raw = path.read_bytes()
    if len(raw) == entry["size_bytes"] and sha256_bytes(raw) == entry["raw_sha256"]:
        return entry, []
    current = analyze_asset(rel_path, path, domain)
    if detailed:
        return current, diff_asset_entry(entry, current, path=path)
    severity, attack_class = DOMAIN_SEVERITY[domain]
    alert = make_alert(
        severity, attack_class, rel_path, "file", entry["raw_sha256"], current["raw_sha256"],
        "Asset size or raw SHA-256 mismatch detected in verify fast-path",
    )
    return current, [alert]


def _check_drifted_sbox_pairs(
    repo_root: Path, drifted_paths: set[str], discovered: dict[str, tuple[Path, str]],
) -> list[dict[str, Any]]:
    if not any(Path(p).name in ("sbox_encode.bin", "sbox_decode.bin") for p in drifted_paths):
        return []
    present = [rel for rel in discovered if Path(rel).name in ("sbox_encode.bin", "sbox_decode.bin")]
    raw_alerts = sdiff.audit_sbox_pair(repo_root, present)
    return convert_sdiff_alerts(raw_alerts, "crypto_sbox", raw_alerts[0]["file"]) if raw_alerts else []


def audit_against_manifest(
    repo_root: Path,
    manifest: dict[str, Any],
    manifest_label: str,
    mode: str,
    resource_root: Path | None = None,
    with_diff: bool = False,
) -> dict[str, Any]:
    start = time.perf_counter()
    alerts = verify_manifest_integrity(manifest, manifest_label)
    expected = {entry["rel_path"]: entry for entry in manifest.get("assets", [])}
    discovered = {rel: (path, domain) for rel, path, domain in discover_assets(repo_root, resource_root)}
    effective_assets: list[dict[str, Any]] = []
    drifted_paths: set[str] = set()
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
        if asset_alerts:
            drifted_paths.add(rel_path)
            alerts.extend(asset_alerts)
    for rel_path in sorted(set(discovered) - set(expected)):
        path, domain = discovered[rel_path]
        current = analyze_asset(rel_path, path, domain)
        effective_assets.append(current)
        alerts.append(make_alert(
            "HIGH", "asset_added", rel_path, "file",
            None, current["raw_sha256"], "Unexpected authoritative asset found on disk",
        ))
    if detailed and drifted_paths:
        alerts.extend(_check_drifted_sbox_pairs(repo_root, drifted_paths, discovered))
    _, current_root = compute_tree_roots(effective_assets)
    return {
        "mode": mode,
        "ok": len(alerts) == 0,
        "checked_files": len(discovered),
        "elapsed_ms": round((time.perf_counter() - start) * 1000.0, 2),
        "merkle_root": current_root,
        "manifest_merkle_root": manifest.get("merkle_root", ""),
        "alerts": alerts,
    }
