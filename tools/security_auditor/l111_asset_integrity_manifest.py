#!/usr/bin/env python3
# 【模块职责】提供 L111 统一资产完整性 CLI 主入口，编排 seal/verify/diff 两级 Merkle 清单、语义差异与跨源对账。
# 【上游入口与下游输出】接收 seal、verify、diff 子命令，输出符合 l111_manifest.schema.json 的确定性 JSON 清单或告警报告。
# 【线程模型与不变量】单线程纯只读扫描，SQLite 严格 mode=ro&immutable=1；无漂移返回 0，出现篡改或 CRITICAL 告警返回 1。
# 【安全修改指南】修改 CLI 参数或输出结构后，同步核对 l111_manifest.schema.json 并运行 test_l111_*.py 全量回归。
"""Unified L111 asset integrity CLI: deterministic Merkle seal/verify/diff + cross-source bridge."""

from __future__ import annotations

import argparse
from collections import Counter
import json
from pathlib import Path
import sys
from typing import Any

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
from l111_merkle_engine import (  # noqa: E402
    DOMAINS,
    SCHEMA_VERSION,
    analyze_asset,
    audit_against_manifest,
    build_manifest,
    compute_leaf_hash,
    compute_tree_roots,
    diff_asset_entry,
    discover_assets,
    merkle_fold,
    verify_manifest_integrity,
)


def default_repo_root() -> Path:
    """Resolve repository root from tools/security_auditor/l111_asset_integrity_manifest.py."""
    return Path(__file__).resolve().parents[2]


def serialize_json(payload: dict[str, Any]) -> str:
    return json.dumps(payload, indent=2, sort_keys=True, ensure_ascii=False) + "\n"


def _detect_mode(external_resource: Path | None, stock_archive: Path | None) -> str:
    if external_resource is not None:
        return "external_resource"
    if stock_archive is not None:
        return "stock_archive"
    return "minimal_repo"


def _build_cross_source_summary(entries: list[dict[str, Any]], alerts: list[dict[str, Any]]) -> dict[str, Any]:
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


def run_verify(
    repo_root: Path,
    dblist_path: Path | None = None,
    with_stock_catalog: bool = False,
    external_resource: Path | None = None,
    sdb_sqlite: Path | None = None,
    stock_archive: Path | None = None,
    stock_archive_sha256: str | None = None,
) -> dict[str, Any]:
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
        "summary": _build_cross_source_summary(entries, alerts),
        "stock_catalog_coverage": coverage,
        "sqlite_import_audit": sqlite_audit,
        "entries": entries,
        "alerts": alerts,
    }


def _has_cross_source_args(args: argparse.Namespace) -> bool:
    return any((
        args.with_stock_catalog,
        args.external_resource is not None,
        args.sdb_sqlite is not None,
        args.dblist is not None,
        args.stock_archive is not None,
    ))


def _add_common_manifest_args(cmd: argparse.ArgumentParser) -> None:
    cmd.add_argument("--repo-root", type=Path, default=default_repo_root(), help="Repository root directory")
    cmd.add_argument("--resource-root", type=Path, default=None, help="Optional external Resource/ directory")
    cmd.add_argument("--output", type=Path, default=None, help="Optional output JSON file path")


def build_parser() -> argparse.ArgumentParser:
    """Create the unified CLI parser with seal, verify, and diff subcommands."""
    parser = argparse.ArgumentParser(
        description="L111 unified asset integrity manifest (seal/verify/diff + cross-source bridge)"
    )
    sub = parser.add_subparsers(dest="command", required=True)

    seal_cmd = sub.add_parser("seal", help="Generate deterministic two-level Merkle asset manifest")
    _add_common_manifest_args(seal_cmd)

    verify_cmd = sub.add_parser(
        "verify",
        help="Verify repository against Merkle manifest and/or cross-source DBList/SQLite state",
    )
    _add_common_manifest_args(verify_cmd)
    verify_cmd.add_argument("--manifest", type=Path, default=None, help="Baseline manifest JSON path")
    verify_cmd.add_argument("--with-diff", action="store_true", help="Include domain semantic diff on mismatch")
    verify_cmd.add_argument("--dblist", type=Path, default=None, help="Optional DBList.xml path")
    verify_cmd.add_argument("--with-stock-catalog", action="store_true", help="Check p18_stock_catalog targets")
    verify_cmd.add_argument("--external-resource", type=Path, default=None, help="External Resource/ directory")
    verify_cmd.add_argument("--sdb-sqlite", type=Path, default=None, help="Read-only SQLite DB path")
    verify_cmd.add_argument("--stock-archive", type=Path, default=None, help="Stock .tar.zst snapshot path")
    verify_cmd.add_argument("--stock-archive-sha256", type=str, default=None, help="Expected archive SHA-256")

    diff_cmd = sub.add_parser("diff", help="Run domain semantic diff against baseline manifest")
    _add_common_manifest_args(diff_cmd)
    diff_cmd.add_argument("--manifest", type=Path, required=True, help="Baseline manifest JSON path")
    return parser


def _write_output(rendered: str, output_path: Path | None) -> None:
    if output_path is not None:
        output_path.write_text(rendered, encoding="utf-8")


def _handle_seal(args: argparse.Namespace, repo_root: Path, resource_root: Path | None) -> int:
    manifest = build_manifest(repo_root, resource_root)
    rendered = serialize_json(manifest)
    if args.output is not None:
        _write_output(rendered, args.output)
        summary_payload = {
            "mode": "seal",
            "ok": True,
            "output": str(args.output),
            "merkle_root": manifest["merkle_root"],
            "domain_roots": manifest["domain_roots"],
            "summary": manifest["summary"],
        }
        sys.stdout.write(serialize_json(summary_payload))
    else:
        sys.stdout.write(rendered)
    return 0


def _handle_verify(args: argparse.Namespace, repo_root: Path, resource_root: Path | None) -> int:
    if args.manifest is None:
        cross_report = run_verify(
            repo_root=repo_root,
            dblist_path=args.dblist,
            with_stock_catalog=args.with_stock_catalog,
            external_resource=args.external_resource,
            sdb_sqlite=args.sdb_sqlite,
            stock_archive=args.stock_archive,
            stock_archive_sha256=args.stock_archive_sha256,
        )
        rendered = serialize_json(cross_report)
        _write_output(rendered, args.output)
        sys.stdout.write(rendered)
        return 1 if cross_report["summary"]["critical_alerts"] > 0 else 0

    manifest = json.loads(args.manifest.read_text(encoding="utf-8"))
    report = audit_against_manifest(
        repo_root,
        manifest,
        args.manifest.name,
        "verify",
        resource_root=resource_root,
        with_diff=args.with_diff,
    )
    if _has_cross_source_args(args):
        cross_report = run_verify(
            repo_root=repo_root,
            dblist_path=args.dblist,
            with_stock_catalog=args.with_stock_catalog,
            external_resource=args.external_resource,
            sdb_sqlite=args.sdb_sqlite,
            stock_archive=args.stock_archive,
            stock_archive_sha256=args.stock_archive_sha256,
        )
        report["cross_source_report"] = cross_report
        report["ok"] = report["ok"] and cross_report["summary"]["critical_alerts"] == 0
    rendered = serialize_json(report)
    _write_output(rendered, args.output)
    sys.stdout.write(rendered)
    return 0 if report["ok"] else 1


def _handle_diff(args: argparse.Namespace, repo_root: Path, resource_root: Path | None) -> int:
    manifest = json.loads(args.manifest.read_text(encoding="utf-8"))
    report = audit_against_manifest(
        repo_root,
        manifest,
        args.manifest.name,
        "diff",
        resource_root=resource_root,
        with_diff=True,
    )
    rendered = serialize_json(report)
    _write_output(rendered, args.output)
    sys.stdout.write(rendered)
    return 0 if report["ok"] else 1


def main(argv: list[str] | None = None) -> int:
    """Run the unified L111 CLI and return 0 on clean pass or 1 when drift/alerts are detected."""
    args = build_parser().parse_args(argv)
    repo_root = args.repo_root.resolve()
    resource_root = args.resource_root.resolve() if args.resource_root else None
    if args.command == "seal":
        return _handle_seal(args, repo_root, resource_root)
    if args.command == "verify":
        return _handle_verify(args, repo_root, resource_root)
    return _handle_diff(args, repo_root, resource_root)


if __name__ == "__main__":
    raise SystemExit(main())
