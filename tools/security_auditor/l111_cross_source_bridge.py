#!/usr/bin/env python3
# 【模块职责】只读复用 p18_stock_catalog 契约并桥接 DBList.xml、外部 Resource 目录与 SQLite 导入态表。
# 【上游入口与下游输出】由 l111_asset_integrity_manifest.py 调用，输出分类条目、覆盖统计与漂移告警列表。
# 【线程模型与不变量】单线程纯只读；绝不修改存量文件，SQLite 仅用 file:...?mode=ro 打开且不触发任何写入或 WAL 锁。
# 【安全修改指南】所有回归变更后运行 python3 -m unittest discover -s tools/security_auditor -p "test_l111_*.py" -v 验证。
"""Read-only cross-source verifier bridge for p18_stock_catalog and sdb_source_import_state."""

from __future__ import annotations

from collections import defaultdict
import importlib.util
from pathlib import Path, PurePosixPath
import sqlite3
import sys
import types
from urllib.parse import quote

CLASS_IN_REPO = "IN_REPO"
CLASS_IN_EXTERNAL = "IN_EXTERNAL_RESOURCE"
CLASS_EXPECTED_EXTERNAL = "EXPECTED_EXTERNAL_SNAPSHOT"
CLASS_MISSING_REQUIRED = "MISSING_REQUIRED_ASSET"

DRIFT_IMPORT = "UNEXPECTED_IMPORT_DRIFT"
DRIFT_MISSING_ASSET = "MISSING_REQUIRED_ASSET"
DRIFT_COVERAGE_GAP = "STOCK_CATALOG_COVERAGE_GAP"


class _MissingZstandard:
    """Deferred error proxy used only when p18_stock_catalog is imported without zstandard."""

    def ZstdDecompressor(self):
        raise RuntimeError("zstandard package is required to inspect .tar.zst stock archives")


def load_stock_catalog_module(repo_root: Path):
    """Dynamically load tools/p18_stock_catalog.py in read-only mode without modifying it."""
    module_path = repo_root / "tools" / "p18_stock_catalog.py"
    if not module_path.is_file():
        raise FileNotFoundError(f"missing authoritative catalog module: {module_path}")
    spec = importlib.util.spec_from_file_location("l111_readonly_p18_stock_catalog", module_path)
    if spec is None or spec.loader is None:
        raise ImportError(f"unable to load module spec from {module_path}")
    module = importlib.util.module_from_spec(spec)
    injected_proxy = False
    if "zstandard" not in sys.modules and importlib.util.find_spec("zstandard") is None:
        proxy = types.ModuleType("zstandard")
        proxy.ZstdDecompressor = _MissingZstandard().ZstdDecompressor
        sys.modules["zstandard"] = proxy
        injected_proxy = True
    try:
        spec.loader.exec_module(module)
    finally:
        if injected_proxy:
            sys.modules.pop("zstandard", None)
    return module


def canonical_source_file(registered_path: str) -> str:
    """Convert a DBList path like /Database/Item/Foo.xml to SdbImporter source_file Item/Foo.xml."""
    normalized = registered_path.replace("\\", "/").lstrip("/")
    for prefix in ("Resource/Common/Database/", "Common/Database/", "Database/"):
        if normalized.startswith(prefix):
            return normalized[len(prefix):]
    return normalized


def make_alert(
    source_file: str,
    expected_sha256: str | None,
    actual_sha256: str | None,
    drift_type: str,
    severity: str,
    reason: str,
    message: str,
) -> dict:
    """Build a schema-compliant cross-source alert record."""
    return {
        "source_file": source_file,
        "expected_sha256": expected_sha256,
        "actual_sha256": actual_sha256,
        "imported_sha256": actual_sha256,
        "drift_type": drift_type,
        "severity": severity,
        "reason": reason,
        "message": message,
    }


def read_safe_regular_bytes(root_dir: Path, candidate: Path) -> bytes:
    """Read regular file bytes while rejecting symlinks and paths escaping root_dir."""
    if candidate.is_symlink():
        raise ValueError(f"symlink asset is forbidden: {candidate}")
    real_root = root_dir.resolve()
    real_file = candidate.resolve()
    if real_root not in real_file.parents and real_file != real_root:
        raise ValueError(f"asset path escapes root directory: {candidate}")
    if not real_file.is_file():
        raise FileNotFoundError(f"not a regular file: {candidate}")
    return real_file.read_bytes()


def index_directory_files(base_dir: Path) -> tuple[dict[str, Path], dict[str, list[str]]]:
    """Index regular files under base_dir by relative POSIX path and casefolded path."""
    exact_map: dict[str, Path] = {}
    folded_map: dict[str, list[str]] = defaultdict(list)
    real_base = base_dir.resolve()
    for path in sorted(real_base.rglob("*")):
        if path.is_symlink() or not path.is_file():
            continue
        rel = path.relative_to(real_base).as_posix()
        exact_map[rel] = path
        folded_map[rel.casefold()].append(rel)
    return exact_map, folded_map


def resolve_external_database_root(external_resource: Path) -> Path:
    """Resolve the Common/Database directory from a Resource, Common, or Database root path."""
    resolved = external_resource.resolve()
    if not resolved.is_dir():
        raise FileNotFoundError(f"external resource directory does not exist: {external_resource}")
    for candidate in (
        resolved / "Common" / "Database",
        resolved / "Database",
        resolved,
    ):
        if candidate.is_dir():
            return candidate
    return resolved


def lookup_in_index(
    source_file: str,
    exact_map: dict[str, Path],
    folded_map: dict[str, list[str]],
    catalog_mod,
) -> tuple[str, Path | None]:
    """Reuse p18_stock_catalog.lookup to match exact or unique case-only paths."""
    match_kind, matched_key = catalog_mod.lookup(source_file, exact_map, folded_map)
    if match_kind in ("exact", "case_only") and matched_key is not None:
        return match_kind, exact_map[matched_key]
    return match_kind, None


def load_archive_database_bytes(
    catalog_mod, archive_path: Path, expected_sha256: str | None
) -> dict[str, bytes]:
    """Read target XML bytes from a .tar.zst runtime snapshot via p18_stock_catalog."""
    raw = archive_path.read_bytes()
    if expected_sha256 and catalog_mod.checksum(raw) != expected_sha256.lower():
        raise ValueError("stock archive SHA-256 does not match --stock-archive-sha256")
    _, selected = catalog_mod.read_snapshot(raw, include_action_index=True)
    db_prefix = catalog_mod.PREFIX + "Database/"
    result: dict[str, bytes] = {}
    for member_name, payload in selected.items():
        if member_name.startswith(db_prefix):
            result[member_name[len(db_prefix):]] = payload
    return result


def _classify_single_entry(
    tag: str,
    registered_path: str,
    repo_root_db: Path,
    repo_index: tuple[dict[str, Path], dict[str, list[str]]],
    ext_db_root: Path | None,
    ext_index: tuple[dict[str, Path], dict[str, list[str]]] | None,
    archive_bytes: dict[str, bytes] | None,
    catalog_mod,
    alerts: list[dict],
) -> dict:
    source_file = canonical_source_file(registered_path)
    repo_match, repo_file = lookup_in_index(source_file, repo_index[0], repo_index[1], catalog_mod)
    repo_sha = catalog_mod.checksum(read_safe_regular_bytes(repo_root_db, repo_file)) if repo_file else None
    ext_match, ext_sha = _resolve_external_sha(source_file, ext_db_root, ext_index, archive_bytes, catalog_mod)
    if repo_sha is not None:
        if ext_sha is not None and repo_sha != ext_sha:
            alerts.append(
                make_alert(
                    source_file, ext_sha, repo_sha, DRIFT_IMPORT, "CRITICAL",
                    "REPO_EXTERNAL_MISMATCH", f"repo asset differs from external stock asset: {source_file}",
                )
            )
        return _entry_row(tag, registered_path, source_file, CLASS_IN_REPO, "OK", repo_sha, repo_match)
    if ext_sha is not None:
        return _entry_row(tag, registered_path, source_file, CLASS_IN_EXTERNAL, "OK", ext_sha, ext_match)
    if ext_index is None and archive_bytes is None:
        return _entry_row(tag, registered_path, source_file, CLASS_EXPECTED_EXTERNAL, "INFO", None, None)
    alerts.append(
        make_alert(
            source_file, None, None, DRIFT_MISSING_ASSET, "CRITICAL",
            "MISSING_REQUIRED_ASSET", f"registered asset missing from repo and external resource: {source_file}",
        )
    )
    return _entry_row(tag, registered_path, source_file, CLASS_MISSING_REQUIRED, "CRITICAL", None, None)


def _resolve_external_sha(
    source_file: str,
    ext_db_root: Path | None,
    ext_index: tuple[dict[str, Path], dict[str, list[str]]] | None,
    archive_bytes: dict[str, bytes] | None,
    catalog_mod,
) -> tuple[str | None, str | None]:
    if ext_db_root is not None and ext_index is not None:
        ext_match, ext_file = lookup_in_index(source_file, ext_index[0], ext_index[1], catalog_mod)
        if ext_file is not None:
            return ext_match, catalog_mod.checksum(read_safe_regular_bytes(ext_db_root, ext_file))
    if archive_bytes is not None:
        if source_file in archive_bytes:
            return "exact", catalog_mod.checksum(archive_bytes[source_file])
        folded = {k.casefold(): v for k, v in archive_bytes.items()}
        if source_file.casefold() in folded:
            return "case_only", catalog_mod.checksum(folded[source_file.casefold()])
    return None, None


def _entry_row(
    tag: str,
    registered_path: str,
    source_file: str,
    classification: str,
    severity: str,
    sha256: str | None,
    match_mode: str | None,
) -> dict:
    return {
        "tag": tag,
        "registered_path": registered_path,
        "source_file": source_file,
        "classification": classification,
        "severity": severity,
        "sha256": sha256,
        "match_mode": match_mode,
    }


def classify_dblist_entries(
    registrations: list[tuple[str, str]],
    repo_root: Path,
    catalog_mod,
    external_resource: Path | None = None,
    stock_archive: Path | None = None,
    stock_archive_sha256: str | None = None,
) -> tuple[list[dict], list[dict]]:
    """Classify all DBList.xml registrations across repo-minimal and optional external sources."""
    repo_db_root = repo_root / "resource-minimal" / "Common" / "Database"
    repo_index = index_directory_files(repo_db_root) if repo_db_root.is_dir() else ({}, defaultdict(list))
    ext_db_root = resolve_external_database_root(external_resource) if external_resource else None
    ext_index = index_directory_files(ext_db_root) if ext_db_root is not None else None
    archive_bytes = (
        load_archive_database_bytes(catalog_mod, stock_archive, stock_archive_sha256)
        if stock_archive is not None
        else None
    )
    entries: list[dict] = []
    alerts: list[dict] = []
    for tag, registered_path in registrations:
        row = _classify_single_entry(
            tag=tag,
            registered_path=registered_path,
            repo_root_db=repo_db_root,
            repo_index=repo_index,
            ext_db_root=ext_db_root,
            ext_index=ext_index,
            archive_bytes=archive_bytes,
            catalog_mod=catalog_mod,
            alerts=alerts,
        )
        entries.append(row)
    return entries, alerts


def evaluate_stock_catalog_coverage(
    entries: list[dict], catalog_mod, alerts: list[dict]
) -> dict:
    """Verify DBList.xml coverage against p18_stock_catalog.TARGETS."""
    by_basename: dict[str, dict] = {}
    for entry in entries:
        basename = PurePosixPath(entry["source_file"]).name.casefold()
        if basename not in by_basename:
            by_basename[basename] = entry
    covered: dict[str, dict] = {}
    missing_targets: list[str] = []
    for target_name in sorted(catalog_mod.TARGETS):
        hit = by_basename.get(target_name)
        if hit is None:
            missing_targets.append(target_name)
            alerts.append(
                make_alert(
                    source_file=target_name,
                    expected_sha256=None,
                    actual_sha256=None,
                    drift_type=DRIFT_COVERAGE_GAP,
                    severity="CRITICAL",
                    reason="MISSING_STOCK_TARGET",
                    message=f"p18_stock_catalog target missing from DBList.xml: {target_name}",
                )
            )
            continue
        covered[target_name] = {
            "tag": hit["tag"],
            "registered_path": hit["registered_path"],
            "source_file": hit["source_file"],
            "classification": hit["classification"],
            "sha256": hit["sha256"],
        }
    return {
        "source_module": "tools/p18_stock_catalog.py",
        "target_count": len(catalog_mod.TARGETS),
        "registered_count": len(covered),
        "missing_from_dblist": missing_targets,
        "targets": covered,
    }


def read_sqlite_import_state(sqlite_path: Path) -> tuple[str, dict[str, str], bool]:
    """Open SQLite strictly in read-only URI mode and read sdb_source_import_state."""
    resolved = sqlite_path.resolve()
    if not resolved.is_file():
        raise FileNotFoundError(f"sqlite database file does not exist: {sqlite_path}")
    encoded = quote(str(resolved), safe="/:")
    uri = f"file:{encoded}?mode=ro&immutable=1"
    conn = sqlite3.connect(uri, uri=True)
    try:
        conn.execute("PRAGMA query_only = ON")
        conn.execute("PRAGMA trusted_schema = OFF")
        exists = conn.execute(
            "SELECT 1 FROM sqlite_master WHERE type='table' AND name='sdb_source_import_state'"
        ).fetchone()
        if exists is None:
            return uri, {}, False
        rows = conn.execute(
            "SELECT source_file, sha256 FROM sdb_source_import_state ORDER BY source_file"
        ).fetchall()
        return uri, {str(src): str(digest) for src, digest in rows}, True
    finally:
        conn.close()


def _check_expected_imports(
    expected_map: dict[str, str],
    imported_by_key: dict[str, tuple[str, str]],
    alerts: list[dict],
) -> tuple[int, int, int]:
    verified = 0
    mismatches = 0
    missing_imported = 0
    for source_file, expected_sha in sorted(expected_map.items()):
        imported = imported_by_key.get(source_file)
        if imported is None:
            missing_imported += 1
            alerts.append(
                make_alert(
                    source_file=source_file,
                    expected_sha256=expected_sha,
                    actual_sha256=None,
                    drift_type=DRIFT_IMPORT,
                    severity="CRITICAL",
                    reason="MISSING_IMPORTED_TABLE",
                    message=f"expected asset is missing from sdb_source_import_state: {source_file}",
                )
            )
            continue
        _, actual_sha = imported
        if actual_sha.lower() != expected_sha.lower():
            mismatches += 1
            alerts.append(
                make_alert(
                    source_file=source_file,
                    expected_sha256=expected_sha,
                    actual_sha256=actual_sha,
                    drift_type=DRIFT_IMPORT,
                    severity="CRITICAL",
                    reason="HASH_MISMATCH",
                    message=f"imported SHA-256 differs from stock asset: {source_file}",
                )
            )
        else:
            verified += 1
    return verified, mismatches, missing_imported


def _check_extra_imports(
    imported_by_key: dict[str, tuple[str, str]],
    registered_set: set[str],
    dblist_sha256: str,
    alerts: list[dict],
) -> tuple[int, int, int]:
    verified = 0
    mismatches = 0
    unregistered = 0
    for canonical_key, (raw_name, actual_sha) in sorted(imported_by_key.items()):
        if canonical_key == "DBList.xml":
            if actual_sha.lower() == dblist_sha256.lower():
                verified += 1
                continue
            mismatches += 1
            alerts.append(
                make_alert(
                    source_file=raw_name,
                    expected_sha256=dblist_sha256,
                    actual_sha256=actual_sha,
                    drift_type=DRIFT_IMPORT,
                    severity="CRITICAL",
                    reason="HASH_MISMATCH",
                    message="imported DBList.xml SHA-256 differs from authoritative DBList.xml",
                )
            )
            continue
        if canonical_key not in registered_set:
            unregistered += 1
            alerts.append(
                make_alert(
                    source_file=raw_name,
                    expected_sha256=None,
                    actual_sha256=actual_sha,
                    drift_type=DRIFT_IMPORT,
                    severity="CRITICAL",
                    reason="UNREGISTERED_IMPORT_TABLE",
                    message=f"unregistered table present in sdb_source_import_state: {raw_name}",
                )
            )
    return verified, mismatches, unregistered


def audit_sdb_sqlite_state(
    sqlite_path: Path,
    entries: list[dict],
    dblist_sha256: str,
    alerts: list[dict],
) -> dict:
    """Cross-check read-only sdb_source_import_state rows against expected asset SHA-256 digests."""
    uri, raw_rows, table_exists = read_sqlite_import_state(sqlite_path)
    if not table_exists:
        alerts.append(
            make_alert(
                source_file="sdb_source_import_state",
                expected_sha256=None,
                actual_sha256=None,
                drift_type=DRIFT_IMPORT,
                severity="CRITICAL",
                reason="MISSING_IMPORT_STATE_TABLE",
                message="sqlite database is missing sdb_source_import_state table",
            )
        )
        return _sqlite_summary(uri, 0, 0, 0, 0, 0)

    expected_map, registered_set = _build_expected_digest_map(entries)
    imported_by_key = {canonical_source_file(k): (k, v) for k, v in raw_rows.items()}
    v1, m1, missing_imported = _check_expected_imports(expected_map, imported_by_key, alerts)
    v2, m2, unregistered = _check_extra_imports(
        imported_by_key, registered_set, dblist_sha256, alerts
    )
    return _sqlite_summary(uri, len(raw_rows), v1 + v2, m1 + m2, unregistered, missing_imported)


def _build_expected_digest_map(entries: list[dict]) -> tuple[dict[str, str], set[str]]:
    expected_map: dict[str, str] = {}
    registered_set: set[str] = set()
    for entry in entries:
        source_file = entry["source_file"]
        registered_set.add(source_file)
        if entry["sha256"] is not None and source_file not in expected_map:
            expected_map[source_file] = entry["sha256"]
    return expected_map, registered_set


def _sqlite_summary(
    uri: str,
    imported_rows: int,
    verified: int,
    mismatches: int,
    unregistered: int,
    missing_imported: int,
) -> dict:
    return {
        "sqlite_path": uri.removeprefix("file:").split("?", 1)[0],
        "read_only_uri": uri,
        "imported_rows": imported_rows,
        "verified_matches": verified,
        "hash_mismatches": mismatches,
        "unregistered_tables": unregistered,
        "missing_imported_tables": missing_imported,
    }
