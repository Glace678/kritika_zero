#!/usr/bin/env python3
# 【模块职责】提供 L111 只读跨源资产完整性核验 CLI 入口，汇总 DBList 分类与 SQLite 零漂移报告。
# 【上游入口与下游输出】接收 verify 子命令与可选外部目录/只读 SQLite 路径，输出符合 l111_manifest.schema.json 的 JSON。
# 【线程模型与不变量】单线程只读执行；无关键漂移返回 0，出现任意 CRITICAL 告警返回 1；不写被核验仓库与数据库。
# 【安全修改指南】修改参数或报告结构后同步核对 l111_manifest.schema.json 并运行 test_l111_asset_integrity_manifest.py。
"""L111 read-only cross-source asset integrity verifier CLI."""

from __future__ import annotations

import argparse
from collections import Counter
import json
from pathlib import Path
import sys

SCRIPT_DIR = Path(__file__).resolve().parent
if str(SCRIPT_DIR) not in sys.path:
    sys.path.insert(0, str(SCRIPT_DIR))

from l111_cross_source_bridge import (  # noqa: E402
    CLASS_EXPECTED_EXTERNAL,
    CLASS_IN_EXTERNAL,
    CLASS_IN_REPO,
    CLASS_MISSING_REQUIRED,
    audit_sdb_sqlite_state,
    classify_dblist_entries,
    evaluate_stock_catalog_coverage,
    load_stock_catalog_module,
)


def default_repo_root() -> Path:
    """Resolve repository root from tools/security_auditor/l111_asset_integrity_manifest.py."""
    return Path(__file__).resolve().parents[2]


def run_verify(
    repo_root: Path,
    dblist_path: Path | None = None,
    with_stock_catalog: bool = False,
    external_resource: Path | None = None,
    sdb_sqlite: Path | None = None,
    stock_archive: Path | None = None,
    stock_archive_sha256: str | None = None,
) -> dict:
    """Execute read-only cross-source integrity verification and return a schema-compliant report."""
    catalog_mod = load_stock_catalog_module(repo_root)
    default_dblist = repo_root / "resource-minimal" / "Common" / "Database" / "DBList.xml"
    resolved_dblist = (dblist_path or default_dblist).resolve()
    dblist_bytes = resolved_dblist.read_bytes()
    dblist_sha256 = catalog_mod.checksum(dblist_bytes)
    registrations = catalog_mod.registry(dblist_bytes)

    entries, alerts = classify_dblist_entries(
        registrations, repo_root, catalog_mod, external_resource, stock_archive, stock_archive_sha256
    )
    coverage = evaluate_stock_catalog_coverage(entries, catalog_mod, alerts) if with_stock_catalog else None
    sqlite_audit = audit_sdb_sqlite_state(sdb_sqlite, entries, dblist_sha256, alerts) if sdb_sqlite else None
    return {
        "schema_version": "l111.v1",
        "mode": _detect_mode(external_resource, stock_archive),
        "dblist_path": str(resolved_dblist),
        "dblist_sha256": dblist_sha256,
        "summary": _build_summary(entries, alerts),
        "stock_catalog_coverage": coverage,
        "sqlite_import_audit": sqlite_audit,
        "entries": entries,
        "alerts": alerts,
    }


def _detect_mode(external_resource: Path | None, stock_archive: Path | None) -> str:
    if external_resource is not None:
        return "external_resource"
    if stock_archive is not None:
        return "stock_archive"
    return "minimal_repo"


def _build_summary(entries: list[dict], alerts: list[dict]) -> dict:
    counts = Counter(entry["classification"] for entry in entries)
    critical_alerts = sum(1 for alert in alerts if alert["severity"] == "CRITICAL")
    unique_paths = len({entry["source_file"] for entry in entries})
    expected_external = counts[CLASS_EXPECTED_EXTERNAL]
    return {
        "total_registrations": len(entries),
        "unique_paths": unique_paths,
        "in_repo": counts[CLASS_IN_REPO],
        "in_external_resource": counts[CLASS_IN_EXTERNAL],
        "expected_external_snapshot": expected_external,
        "missing_required_asset": counts[CLASS_MISSING_REQUIRED],
        "unexpected_drift": critical_alerts,
        "critical_alerts": critical_alerts,
        "info_notices": expected_external,
        "status": "FAIL" if critical_alerts > 0 else "PASS",
    }


def build_parser() -> argparse.ArgumentParser:
    """Create the CLI argument parser for l111_asset_integrity_manifest."""
    parser = argparse.ArgumentParser(
        description="L111 read-only cross-source asset integrity verifier"
    )
    subparsers = parser.add_subparsers(dest="command", required=True)
    verify_cmd = subparsers.add_parser(
        "verify", help="Verify DBList.xml, p18_stock_catalog targets, and SQLite import state"
    )
    verify_cmd.add_argument("--repo-root", type=Path, default=default_repo_root())
    verify_cmd.add_argument("--dblist", type=Path, default=None)
    verify_cmd.add_argument("--with-stock-catalog", action="store_true")
    verify_cmd.add_argument("--external-resource", type=Path, default=None)
    verify_cmd.add_argument("--sdb-sqlite", type=Path, default=None)
    verify_cmd.add_argument("--stock-archive", type=Path, default=None)
    verify_cmd.add_argument("--stock-archive-sha256", type=str, default=None)
    verify_cmd.add_argument("--output", type=Path, default=None)
    return parser


def main(argv: list[str] | None = None) -> int:
    """Run the CLI and return 0 on PASS or 1 when CRITICAL drift alerts are present."""
    args = build_parser().parse_args(argv)
    report = run_verify(
        repo_root=args.repo_root.resolve(),
        dblist_path=args.dblist,
        with_stock_catalog=args.with_stock_catalog,
        external_resource=args.external_resource,
        sdb_sqlite=args.sdb_sqlite,
        stock_archive=args.stock_archive,
        stock_archive_sha256=args.stock_archive_sha256,
    )
    serialized = json.dumps(report, ensure_ascii=False, indent=2) + "\n"
    if args.output is not None:
        args.output.write_text(serialized, encoding="utf-8")
    sys.stdout.write(serialized)
    return 1 if report["summary"]["critical_alerts"] > 0 else 0


if __name__ == "__main__":
    raise SystemExit(main())
