#!/usr/bin/env python3
# 【模块职责】以 SQLite 严格只读 URI 模式导出市场审计、成交与 FairPlay 证据表为 l121-forensics-bundle/v1。
# 【上游入口与下游输出】读取离线 SQLite 快照文件，输出供 warroom 前端消费的版本化 JSON 取证包。
# 【线程模型与不变量】单进程只读执行，严禁任何写语句或 PRAGMA 写模式，缺失表降级为空数组并记录。
# 【安全修改指南】仅使用 Python 标准库；修改后运行 node admin-console/warroom/test_warroom.mjs 回归。

import argparse
import json
import sqlite3
import time
from pathlib import Path
from urllib.parse import quote

CONTRACT_VERSION = "l121-forensics-bundle/v1"
REQUIRED_TABLES = (
    "p12_market_audit_log",
    "p12_market_deal_history",
    "p9_fairplay_evidence",
    "p9_fairplay_bans",
)


def open_readonly_sqlite(db_path: Path, immutable: bool = False) -> sqlite3.Connection:
    resolved = db_path.resolve()
    if not resolved.is_file():
        raise FileNotFoundError(f"SQLite file not found: {resolved}")
    encoded = quote(resolved.as_posix(), safe="/:")
    uri = f"file:{encoded}?mode=ro&immutable=1" if immutable else f"file:{encoded}?mode=ro"
    conn = sqlite3.connect(uri, uri=True)
    conn.execute("PRAGMA query_only = ON;")
    conn.row_factory = sqlite3.Row
    return conn


def fetch_existing_tables(conn: sqlite3.Connection) -> set[str]:
    cursor = conn.execute("SELECT name FROM sqlite_master WHERE type='table'")
    return {str(row["name"]) for row in cursor.fetchall()}


def fetch_market_audit_events(conn: sqlite3.Connection, tables: set[str]) -> list[dict]:
    if "p12_market_audit_log" not in tables:
        return []
    sql = (
        "SELECT audit_id, event_type, channel, ref_id, seller_id, buyer_id, "
        "item_id, unit_price, reference_price, deviation_ratio, blocked, detail, created_at "
        "FROM p12_market_audit_log ORDER BY audit_id ASC"
    )
    rows = conn.execute(sql).fetchall()
    return [
        {
            "auditId": int(row["audit_id"]),
            "eventType": str(row["event_type"]),
            "channel": str(row["channel"]),
            "refId": int(row["ref_id"]),
            "sellerId": str(row["seller_id"]),
            "buyerId": str(row["buyer_id"]),
            "itemId": str(row["item_id"]),
            "unitPrice": int(row["unit_price"]),
            "referencePrice": int(row["reference_price"]),
            "deviationRatio": float(row["deviation_ratio"]),
            "blocked": bool(row["blocked"]),
            "detail": str(row["detail"]),
            "createdAt": int(row["created_at"]),
        }
        for row in rows
    ]


def index_abnormal_audits(events: list[dict]) -> dict[tuple[str, int], dict]:
    indexed: dict[tuple[str, int], dict] = {}
    for event in events:
        if event["eventType"] == "ABNORMAL_PRICE" or event["deviationRatio"] >= 5.0:
            key = (event["channel"].upper(), int(event["refId"]))
            indexed[key] = event
    return indexed


def fetch_fund_topology_edges(
    conn: sqlite3.Connection, tables: set[str], abnormal_index: dict[tuple[str, int], dict]
) -> list[dict]:
    if "p12_market_deal_history" not in tables:
        return []
    sql = (
        "SELECT deal_id, channel, ref_id, item_id, unit_price, quantity, "
        "seller_id, buyer_id, settled_at "
        "FROM p12_market_deal_history ORDER BY deal_id ASC"
    )
    rows = conn.execute(sql).fetchall()
    edges: list[dict] = []
    for row in rows:
        channel = str(row["channel"]).upper()
        ref_id = int(row["ref_id"])
        audit = abnormal_index.get((channel, ref_id))
        deviation = float(audit["deviationRatio"]) if audit else 1.0
        abnormal = bool(audit)
        unit_price = int(row["unit_price"])
        quantity = max(1, int(row["quantity"]))
        taint = min(1.0, 0.85 if abnormal else 0.15)
        edges.append(
            {
                "edgeId": f"deal_{int(row['deal_id'])}",
                "dealId": int(row["deal_id"]),
                "src": str(row["buyer_id"]),
                "dst": str(row["seller_id"]),
                "sellerId": str(row["seller_id"]),
                "buyerId": str(row["buyer_id"]),
                "amount": unit_price * quantity,
                "unitPrice": unit_price,
                "quantity": quantity,
                "channel": channel,
                "itemId": str(row["item_id"]),
                "refId": ref_id,
                "settledAt": int(row["settled_at"]),
                "deviationRatio": deviation,
                "abnormalPrice": abnormal,
                "taintScore": taint,
            }
        )
    return edges


def fetch_evidence_chain(conn: sqlite3.Connection, tables: set[str]) -> list[dict]:
    if "p9_fairplay_evidence" not in tables:
        return []
    sql = (
        "SELECT id, at, owner, category, score, verdict, detail, previous, digest "
        "FROM p9_fairplay_evidence ORDER BY id ASC"
    )
    rows = conn.execute(sql).fetchall()
    return [
        {
            "id": int(row["id"]),
            "at": int(row["at"]),
            "owner": int(row["owner"]),
            "category": str(row["category"]),
            "score": float(row["score"]),
            "verdict": str(row["verdict"]),
            "detail": str(row["detail"]),
            "previous": str(row["previous"]),
            "digest": str(row["digest"]),
        }
        for row in rows
    ]


def fetch_bans(conn: sqlite3.Connection, tables: set[str]) -> list[dict]:
    if "p9_fairplay_bans" not in tables:
        return []
    sql = (
        "SELECT id, created_at, expires_at, target_type, target_value, reason, "
        "actor, active, unbanned_at, unbanned_by "
        "FROM p9_fairplay_bans ORDER BY id DESC"
    )
    rows = conn.execute(sql).fetchall()
    return [
        {
            "id": int(row["id"]),
            "createdAt": int(row["created_at"]),
            "expiresAt": int(row["expires_at"]),
            "targetType": str(row["target_type"]),
            "targetValue": str(row["target_value"]),
            "reason": str(row["reason"]),
            "actor": str(row["actor"]),
            "active": bool(row["active"]),
            "unbannedAt": row["unbanned_at"],
            "unbannedBy": row["unbanned_by"],
        }
        for row in rows
    ]


def export_readonly_bundle(db_path: Path, immutable: bool = False) -> dict:
    conn = open_readonly_sqlite(db_path, immutable=immutable)
    try:
        tables = fetch_existing_tables(conn)
        missing_tables = [name for name in REQUIRED_TABLES if name not in tables]
        events = fetch_market_audit_events(conn, tables)
        abnormal_index = index_abnormal_audits(events)
        edges = fetch_fund_topology_edges(conn, tables, abnormal_index)
        evidence = fetch_evidence_chain(conn, tables)
        bans = fetch_bans(conn, tables)
    finally:
        conn.close()

    active_bans = sum(1 for item in bans if item["active"])
    return {
        "schemaVersion": CONTRACT_VERSION,
        "source": {
            "kind": "sqlite_readonly_snapshot",
            "dbPath": db_path.name,
            "readOnly": True,
            "immutableMode": bool(immutable),
            "exportedBy": "l121_sqlite_readonly_exporter.py",
            "missingTables": missing_tables,
        },
        "exportedAtMs": int(time.time() * 1000),
        "policySnapshot": {
            "abnormalPriceRatio": 5.0,
            "hardBlockPriceRatio": 0.0,
        },
        "evidenceChain": evidence,
        "telemetryReport": {
            "totalEvents": len(events),
            "totalDeals": len(edges),
            "totalEvidence": len(evidence),
            "totalBans": len(bans),
            "activeBans": active_bans,
        },
        "marketAuditEvents": events,
        "fundTopologyEdges": edges,
        "bans": bans,
    }


def parse_args() -> argparse.Namespace:
    parser = argparse.ArgumentParser(
        description="Read-only SQLite exporter for l121-forensics-bundle/v1"
    )
    parser.add_argument("--db", required=True, type=Path, help="Path to SQLite snapshot file")
    parser.add_argument("--out", required=True, type=Path, help="Output JSON bundle path")
    parser.add_argument(
        "--immutable",
        action="store_true",
        default=False,
        help="Open static offline snapshot with immutable=1 (skips WAL/SHM; do not use on live WAL DBs)",
    )
    return parser.parse_args()


def main() -> int:
    args = parse_args()
    bundle = export_readonly_bundle(args.db, immutable=args.immutable)
    args.out.parent.mkdir(parents=True, exist_ok=True)
    args.out.write_text(json.dumps(bundle, ensure_ascii=False, indent=2) + "\n", encoding="utf-8")
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
