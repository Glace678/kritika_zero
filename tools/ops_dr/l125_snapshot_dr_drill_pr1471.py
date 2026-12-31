# 【模块职责】提供 L125 四大灾难故障注入矩阵与多维度 SQLite 恢复健康闸门（含脏快照自动降级）。
# 【上游入口与下游输出】CLI 或单测调用 run_fault_matrix / 场景函数，在隔离临时目录演练并输出 JSON 报告。
# 【线程模型与不变量】全流程仅操作隔离演练目录，绝不触碰现网存档；原子替换前清理残留 WAL/SHM。
# 【安全修改指南（供人类与轻量 AI 阅读）】变更后运行 python3 -m unittest discover -s tools/ops_dr -p "test_l125_*.py" -v 验证。

import argparse
import hashlib
import json
import os
import shutil
import sqlite3
import tempfile
from datetime import datetime, timezone
from pathlib import Path
from typing import Any

CORE_TABLES = (
    "account",
    "game_character",
    "character_inventory",
    "character_equipment",
    "dr_gold_ledger",
)

SCHEMA_SQL = """
CREATE TABLE account (
    id INTEGER PRIMARY KEY AUTOINCREMENT, login TEXT NOT NULL UNIQUE, cash_point INTEGER NOT NULL DEFAULT 0
);
CREATE TABLE game_character (
    id INTEGER PRIMARY KEY AUTOINCREMENT, account_id INTEGER NOT NULL REFERENCES account(id) ON DELETE CASCADE,
    slot_index INTEGER NOT NULL, name TEXT NOT NULL, level INTEGER NOT NULL DEFAULT 1,
    gold INTEGER NOT NULL DEFAULT 0, raw_blob BLOB, UNIQUE(account_id, slot_index)
);
CREATE TABLE character_inventory (
    id INTEGER PRIMARY KEY AUTOINCREMENT, character_id INTEGER NOT NULL REFERENCES game_character(id) ON DELETE CASCADE,
    item_id TEXT NOT NULL, amount INTEGER NOT NULL CHECK(amount > 0)
);
CREATE TABLE character_equipment (
    id INTEGER PRIMARY KEY AUTOINCREMENT, character_id INTEGER NOT NULL REFERENCES game_character(id) ON DELETE CASCADE,
    slot_name TEXT NOT NULL, item_id TEXT NOT NULL, enhance_level INTEGER NOT NULL DEFAULT 0
);
CREATE TABLE dr_gold_ledger (
    id INTEGER PRIMARY KEY AUTOINCREMENT, character_id INTEGER NOT NULL REFERENCES game_character(id) ON DELETE CASCADE,
    delta INTEGER NOT NULL, tag TEXT NOT NULL
);
"""


def sha256_file(path: Path) -> str:
    digest = hashlib.sha256()
    with path.open("rb") as handle:
        for chunk in iter(lambda: handle.read(65536), b""):
            digest.update(chunk)
    return digest.hexdigest()


def _connect_ro(db_path: Path, immutable: bool) -> sqlite3.Connection:
    suffix = "?mode=ro&immutable=1" if immutable else "?mode=ro"
    conn = sqlite3.connect(db_path.resolve().as_uri() + suffix, uri=True)
    conn.execute("PRAGMA query_only=ON")
    return conn


def _remove_sidecars(db_path: Path) -> None:
    for suffix in ("-wal", "-shm", "-journal"):
        sidecar = Path(f"{db_path}{suffix}")
        if sidecar.exists():
            sidecar.unlink()


def collect_db_metrics(conn: sqlite3.Connection) -> dict[str, Any]:
    counts = {t: int(conn.execute(f"SELECT COUNT(*) FROM {t}").fetchone()[0]) for t in CORE_TABLES}
    char_gold = conn.execute("SELECT COALESCE(SUM(gold), 0) FROM game_character").fetchone()[0]
    ledger_sum = conn.execute("SELECT COALESCE(SUM(delta), 0) FROM dr_gold_ledger").fetchone()[0]
    max_ledger = conn.execute("SELECT COALESCE(MAX(id), 0) FROM dr_gold_ledger").fetchone()[0]
    return {
        "row_counts": counts,
        "total_char_gold": int(char_gold),
        "total_ledger_gold": int(ledger_sum),
        "max_ledger_id": int(max_ledger),
    }


def _check_baseline(metrics: dict[str, Any], expected: dict[str, Any]) -> list[str]:
    mismatches: list[str] = []
    for table, exp_val in expected.get("row_counts", {}).items():
        actual_val = metrics["row_counts"].get(table)
        if actual_val != exp_val:
            mismatches.append(f"{table}:actual={actual_val},expected={exp_val}")
    for key in ("total_char_gold", "total_ledger_gold", "max_ledger_id"):
        if key in expected and metrics.get(key) != expected[key]:
            mismatches.append(f"{key}:actual={metrics.get(key)},expected={expected[key]}")
    return mismatches


def _health_result(healthy: bool, reason: str, **extra: Any) -> dict[str, Any]:
    result: dict[str, Any] = {
        "healthy": healthy,
        "reason": reason,
        "integrity_check": extra.get("integrity_check", "error"),
        "foreign_key_violations": extra.get("foreign_key_violations", []),
        "missing_tables": extra.get("missing_tables", []),
        "metrics": extra.get("metrics"),
    }
    if "detail" in extra:
        result["detail"] = extra["detail"]
    return result


def _inspect_open_db(
    conn: sqlite3.Connection, expected_baseline: dict[str, Any] | None
) -> dict[str, Any]:
    ic_rows = conn.execute("PRAGMA integrity_check").fetchall()
    ic_text = ic_rows[0][0] if len(ic_rows) == 1 else "; ".join(str(r[0]) for r in ic_rows)
    if ic_rows != [("ok",)]:
        return _health_result(False, "INTEGRITY_CHECK_FAILED", integrity_check=ic_text)
    present = {r[0] for r in conn.execute("SELECT name FROM sqlite_master WHERE type='table'")}
    missing = [t for t in CORE_TABLES if t not in present]
    if missing:
        return _health_result(False, "MISSING_CORE_TABLES", integrity_check=ic_text, missing_tables=missing)
    fk_rows = conn.execute("PRAGMA foreign_key_check").fetchall()
    if fk_rows:
        return _health_result(
            False, "FOREIGN_KEY_VIOLATION", integrity_check=ic_text, foreign_key_violations=[list(r) for r in fk_rows]
        )
    metrics = collect_db_metrics(conn)
    mismatches = _check_baseline(metrics, expected_baseline) if expected_baseline else []
    if mismatches:
        return _health_result(
            False, "BASELINE_INVARIANT_MISMATCH", integrity_check=ic_text, metrics=metrics, detail=mismatches
        )
    return _health_result(True, "OK", integrity_check=ic_text, metrics=metrics)


def validate_db_health(
    db_path: Path, expected_baseline: dict[str, Any] | None = None, immutable: bool = False
) -> dict[str, Any]:
    if not db_path.is_file() or db_path.stat().st_size < 512:
        return _health_result(False, "FILE_MISSING_OR_TRUNCATED")
    conn: sqlite3.Connection | None = None
    try:
        conn = _connect_ro(db_path, immutable=immutable)
        return _inspect_open_db(conn, expected_baseline)
    except sqlite3.DatabaseError as exc:
        return _health_result(False, "SQLITE_DATABASE_ERROR", detail=str(exc))
    finally:
        if conn is not None:
            conn.close()


def init_drill_db(db_path: Path) -> dict[str, Any]:
    db_path.parent.mkdir(parents=True, exist_ok=True)
    conn = sqlite3.connect(db_path)
    try:
        conn.execute("PRAGMA journal_mode=WAL")
        conn.execute("PRAGMA foreign_keys=ON")
        conn.executescript(SCHEMA_SQL)
        conn.execute("INSERT INTO account(login, cash_point) VALUES ('hero_a', 500), ('hero_b', 800)")
        blob = b"K" * 4096
        conn.executemany(
            "INSERT INTO game_character(account_id, slot_index, name, level, gold, raw_blob) "
            "VALUES (?, ?, ?, ?, ?, ?)",
            [(1, 0, "WarriorAlpha", 60, 1000, blob), (2, 0, "RogueBeta", 55, 500, blob)],
        )
        conn.executemany(
            "INSERT INTO character_inventory(character_id, item_id, amount) VALUES (?, ?, ?)",
            [(1, "potion_hp", 20), (1, "stone_enh", 15), (2, "potion_mp", 10)],
        )
        conn.executemany(
            "INSERT INTO character_equipment(character_id, slot_name, item_id, enhance_level) "
            "VALUES (?, ?, ?, ?)",
            [(1, "weapon", "blade_01", 9), (2, "weapon", "dagger_01", 7)],
        )
        conn.executemany(
            "INSERT INTO dr_gold_ledger(character_id, delta, tag) VALUES (?, ?, ?)",
            [(1, 1000, "init_grant"), (2, 500, "init_grant")],
        )
        conn.commit()
        conn.execute("PRAGMA wal_checkpoint(TRUNCATE)")
        return collect_db_metrics(conn)
    finally:
        conn.close()


def _load_manifest(snapshot_dir: Path) -> list[dict[str, Any]]:
    manifest_path = snapshot_dir / "manifest.json"
    return json.loads(manifest_path.read_text(encoding="utf-8")) if manifest_path.is_file() else []


def _save_manifest(snapshot_dir: Path, entries: list[dict[str, Any]]) -> None:
    manifest_path = snapshot_dir / "manifest.json"
    tmp_path = snapshot_dir / "manifest.json.tmp"
    tmp_path.write_text(json.dumps(entries, indent=2, ensure_ascii=False), encoding="utf-8")
    os.replace(tmp_path, manifest_path)


def create_pitr_snapshot(db_path: Path, snapshot_dir: Path, pitr_id: str) -> dict[str, Any]:
    snapshot_dir.mkdir(parents=True, exist_ok=True)
    snap_name = f"{pitr_id}.sqlite"
    snap_path = snapshot_dir / snap_name
    src, dst = sqlite3.connect(db_path), sqlite3.connect(snap_path)
    try:
        src.backup(dst)
    finally:
        dst.close()
        src.close()
    health = validate_db_health(snap_path, immutable=True)
    if not health["healthy"]:
        raise RuntimeError(f"Snapshot {pitr_id} failed pre-seal health check: {health['reason']}")
    entry = {
        "pitr_id": pitr_id,
        "filename": snap_name,
        "sha256": sha256_file(snap_path),
        "size_bytes": snap_path.stat().st_size,
        "created_at": datetime.now(timezone.utc).isoformat(),
        "baseline": health["metrics"],
    }
    entries = _load_manifest(snapshot_dir)
    entries.append(entry)
    _save_manifest(snapshot_dir, entries)
    return entry


def verify_snapshot_gate(entry: dict[str, Any], snapshot_dir: Path) -> dict[str, Any]:
    snap_path = snapshot_dir / entry["filename"]
    if not snap_path.is_file():
        return {"passed": False, "reason": "SNAPSHOT_FILE_MISSING", "pitr_id": entry["pitr_id"]}
    actual_sha = sha256_file(snap_path)
    if actual_sha != entry["sha256"]:
        return {
            "passed": False,
            "reason": "REJECTED_SHA256_MISMATCH",
            "pitr_id": entry["pitr_id"],
            "expected_sha256": entry["sha256"],
            "actual_sha256": actual_sha,
        }
    health = validate_db_health(snap_path, expected_baseline=entry["baseline"], immutable=True)
    if not health["healthy"]:
        return {"passed": False, "reason": f"REJECTED_{health['reason']}", "pitr_id": entry["pitr_id"], "health": health}
    return {"passed": True, "reason": "GATE_PASSED", "pitr_id": entry["pitr_id"], "sha256": actual_sha, "health": health}


def _select_candidates(entries: list[dict[str, Any]], target_pitr_id: str | None) -> list[dict[str, Any]]:
    if target_pitr_id is None:
        return list(reversed(entries))
    idx = next((i for i, e in enumerate(entries) if e["pitr_id"] == target_pitr_id), None)
    if idx is None:
        raise ValueError(f"Unknown target_pitr_id: {target_pitr_id}")
    return list(reversed(entries[: idx + 1]))


def _atomic_install(src_snapshot: Path, target_db: Path) -> None:
    _remove_sidecars(target_db)
    tmp_dest = target_db.with_suffix(target_db.suffix + ".restore_tmp")
    shutil.copyfile(src_snapshot, tmp_dest)
    with tmp_dest.open("rb+") as handle:
        handle.flush()
        os.fsync(handle.fileno())
    os.replace(tmp_dest, target_db)


def restore_with_fallback(
    db_path: Path, snapshot_dir: Path, target_pitr_id: str | None = None
) -> dict[str, Any]:
    entries = _load_manifest(snapshot_dir)
    if not entries:
        raise RuntimeError("No snapshots registered in manifest.json")
    rejected: list[dict[str, Any]] = []
    for entry in _select_candidates(entries, target_pitr_id):
        verdict = verify_snapshot_gate(entry, snapshot_dir)
        if not verdict["passed"]:
            rejected.append(verdict)
            continue
        _atomic_install(snapshot_dir / entry["filename"], db_path)
        post_health = validate_db_health(db_path, expected_baseline=entry["baseline"])
        if not post_health["healthy"]:
            raise RuntimeError(f"Post-restore verification failed: {post_health['reason']}")
        return {
            "restored": True,
            "selected_snapshot": entry["pitr_id"],
            "rejected_snapshots": rejected,
            "restored_sha256": sha256_file(db_path),
            "post_restore_health": post_health,
        }
    raise RuntimeError(f"All candidate snapshots rejected: {[r['pitr_id'] for r in rejected]}")


def _scenario_report(
    name: str, passed: bool, pre_fault: dict[str, Any], post_fault: dict[str, Any],
    intercept_reason: str, restore: dict[str, Any], **extra: Any
) -> dict[str, Any]:
    report = {
        "scenario": name,
        "passed": passed,
        "pre_fault": pre_fault,
        "post_fault": post_fault,
        "intercept_reason": intercept_reason,
        "restore_evidence": restore,
        "post_restore_sha256": restore["restored_sha256"],
    }
    report.update(extra)
    return report


def _exec_sql(db_path: Path, statements: list[tuple[str, tuple[Any, ...]]]) -> None:
    conn = sqlite3.connect(db_path)
    try:
        for sql, params in statements:
            conn.execute(sql, params)
        conn.commit()
    finally:
        conn.close()


def fault_main_db_truncate_and_page_corrupt(work_dir: Path) -> dict[str, Any]:
    case_dir = work_dir / "s1_truncate_page_corrupt"
    db_path, snap_dir = case_dir / "live.sqlite", case_dir / "snapshots"
    init_drill_db(db_path)
    snap = create_pitr_snapshot(db_path, snap_dir, "pitr_s1")
    pre_state = {"sha256": sha256_file(db_path), "baseline": snap["baseline"]}
    raw = bytearray(db_path.read_bytes())
    truncated = raw[: int(len(raw) * 0.75)]
    page2_off = min(4096, max(0, len(truncated) - 512))
    truncated[page2_off : page2_off + 512] = b"\xde\xad\xbe\xef" * 128
    db_path.write_bytes(truncated)
    post_fault = validate_db_health(db_path, expected_baseline=snap["baseline"])
    restore = restore_with_fallback(db_path, snap_dir)
    passed = (
        not post_fault["healthy"]
        and restore["selected_snapshot"] == "pitr_s1"
        and restore["post_restore_health"]["metrics"] == snap["baseline"]
    )
    return _scenario_report(
        "fault_main_db_truncate_and_page_corrupt", passed, pre_state, post_fault, post_fault["reason"], restore
    )


def _stage_uncheckpointed_wal(db_path: Path, snap_dir: Path) -> tuple[dict[str, Any], bytes, bytes]:
    conn = sqlite3.connect(db_path)
    try:
        conn.execute("PRAGMA journal_mode=WAL")
        conn.execute("PRAGMA wal_autocheckpoint=0")
        conn.execute("PRAGMA wal_checkpoint(TRUNCATE)")
        for idx in range(1, 6):
            conn.execute("UPDATE game_character SET gold = gold + 1000 WHERE id = 1")
            conn.execute("INSERT INTO dr_gold_ledger(character_id, delta, tag) VALUES (1, 1000, ?)", (f"wal_tx_{idx}",))
        conn.commit()
        wal_path = Path(f"{db_path}-wal")
        if not wal_path.is_file() or wal_path.stat().st_size <= 256:
            raise RuntimeError("Expected uncheckpointed WAL frames > 256 bytes")
        snap = create_pitr_snapshot(db_path, snap_dir, "pitr_s2")
        return snap, db_path.read_bytes(), wal_path.read_bytes()
    finally:
        conn.close()


def fault_wal_corrupt_silent_loss(work_dir: Path) -> dict[str, Any]:
    case_dir = work_dir / "s2_wal_corrupt_silent_loss"
    db_path, snap_dir = case_dir / "live.sqlite", case_dir / "snapshots"
    init_drill_db(db_path)
    snap, bare_main, raw_wal = _stage_uncheckpointed_wal(db_path, snap_dir)
    pre_state = {"baseline": snap["baseline"], "wal_size": len(raw_wal)}
    _remove_sidecars(db_path)
    corrupt_wal = bytearray(raw_wal)
    corrupt_wal[32:256] = bytes((b ^ 0xA5) for b in corrupt_wal[32:256])
    db_path.write_bytes(bare_main)
    Path(f"{db_path}-wal").write_bytes(corrupt_wal)
    post_fault = validate_db_health(db_path, expected_baseline=snap["baseline"])
    restore = restore_with_fallback(db_path, snap_dir)
    passed = (
        post_fault["integrity_check"] == "ok"
        and not post_fault["healthy"]
        and post_fault["reason"] == "BASELINE_INVARIANT_MISMATCH"
        and restore["selected_snapshot"] == "pitr_s2"
        and restore["post_restore_health"]["metrics"] == snap["baseline"]
    )
    return _scenario_report(
        "fault_wal_corrupt_silent_loss", passed, pre_state, post_fault, post_fault["reason"], restore
    )


def fault_drop_core_table_pitr_rollback(work_dir: Path) -> dict[str, Any]:
    case_dir = work_dir / "s3_drop_core_table_pitr"
    db_path, snap_dir = case_dir / "live.sqlite", case_dir / "snapshots"
    init_drill_db(db_path)
    snap_t1 = create_pitr_snapshot(db_path, snap_dir, "pitr_t1")
    _exec_sql(
        db_path,
        [
            ("INSERT INTO game_character(account_id, slot_index, name, level, gold, raw_blob) VALUES (1, 1, 'MageGamma', 70, 2500, ?)", (b"M" * 4096,)),
            ("INSERT INTO dr_gold_ledger(character_id, delta, tag) VALUES (3, 2500, 't2')", ()),
        ],
    )
    snap_t2 = create_pitr_snapshot(db_path, snap_dir, "pitr_t2")
    _exec_sql(db_path, [("PRAGMA foreign_keys=OFF", ()), ("DROP TABLE game_character", ())])
    post_fault = validate_db_health(db_path)
    restore = restore_with_fallback(db_path, snap_dir, target_pitr_id="pitr_t1")
    metrics = restore["post_restore_health"]["metrics"]
    passed = (
        post_fault["integrity_check"] == "ok"
        and not post_fault["healthy"]
        and post_fault["reason"] == "MISSING_CORE_TABLES"
        and restore["selected_snapshot"] == "pitr_t1"
        and metrics == snap_t1["baseline"]
        and metrics != snap_t2["baseline"]
    )
    return _scenario_report(
        "fault_drop_core_table_pitr_rollback",
        passed,
        {"pitr_t1": snap_t1["baseline"], "pitr_t2": snap_t2["baseline"]},
        post_fault,
        post_fault["reason"],
        restore,
    )


def fault_snapshot_1byte_bitflip_fallback(work_dir: Path) -> dict[str, Any]:
    case_dir = work_dir / "s4_snapshot_bitflip_fallback"
    db_path, snap_dir = case_dir / "live.sqlite", case_dir / "snapshots"
    init_drill_db(db_path)
    snap_prev = create_pitr_snapshot(db_path, snap_dir, "pitr_prev")
    _exec_sql(
        db_path,
        [
            ("UPDATE game_character SET gold = gold + 777 WHERE id = 1", ()),
            ("INSERT INTO dr_gold_ledger(character_id, delta, tag) VALUES (1, 777, 'latest')", ()),
        ],
    )
    snap_latest = create_pitr_snapshot(db_path, snap_dir, "pitr_latest")
    latest_path = snap_dir / snap_latest["filename"]
    payload = bytearray(latest_path.read_bytes())
    flip_offset = len(payload) // 2
    payload[flip_offset] ^= 0x01
    latest_path.write_bytes(payload)
    db_path.write_bytes(b"corrupted-primary")
    post_fault = validate_db_health(db_path)
    restore = restore_with_fallback(db_path, snap_dir)
    rejected = restore["rejected_snapshots"]
    passed = (
        not post_fault["healthy"]
        and len(rejected) == 1
        and rejected[0]["pitr_id"] == "pitr_latest"
        and rejected[0]["reason"] == "REJECTED_SHA256_MISMATCH"
        and restore["selected_snapshot"] == "pitr_prev"
        and restore["post_restore_health"]["metrics"] == snap_prev["baseline"]
    )
    return _scenario_report(
        "fault_snapshot_1byte_bitflip_fallback",
        passed,
        {"pitr_prev_sha256": snap_prev["sha256"], "pitr_latest_sha256": snap_latest["sha256"]},
        post_fault,
        rejected[0]["reason"] if rejected else "NONE",
        restore,
        bitflip_offset=flip_offset,
    )


def run_fault_matrix(work_dir: Path | None = None, report_path: Path | None = None) -> dict[str, Any]:
    temp_ctx = tempfile.TemporaryDirectory(prefix="l125_dr_") if work_dir is None else None
    base_dir = Path(temp_ctx.name) if temp_ctx is not None else work_dir
    try:
        scenarios = [
            fault_main_db_truncate_and_page_corrupt(base_dir),
            fault_wal_corrupt_silent_loss(base_dir),
            fault_drop_core_table_pitr_rollback(base_dir),
            fault_snapshot_1byte_bitflip_fallback(base_dir),
        ]
        passed_count = sum(1 for item in scenarios if item["passed"])
        report = {
            "mode": "faults",
            "generated_at": datetime.now(timezone.utc).isoformat(),
            "fault_scenarios_passed": passed_count,
            "fault_scenarios_total": len(scenarios),
            "all_passed": passed_count == len(scenarios),
            "scenarios": scenarios,
        }
        if report_path is not None:
            report_path.parent.mkdir(parents=True, exist_ok=True)
            report_path.write_text(json.dumps(report, indent=2, ensure_ascii=False), encoding="utf-8")
        return report
    finally:
        if temp_ctx is not None:
            temp_ctx.cleanup()


def main(argv: list[str] | None = None) -> int:
    parser = argparse.ArgumentParser(description="L125 SQLite DR fault injection and recovery gate")
    parser.add_argument("--mode", choices=("faults",), default="faults")
    parser.add_argument("--report", type=Path, default=None)
    parser.add_argument("--work-dir", type=Path, default=None)
    args = parser.parse_args(argv)
    report = run_fault_matrix(work_dir=args.work_dir, report_path=args.report)
    print(f"L125 DR faults: {report['fault_scenarios_passed']}/{report['fault_scenarios_total']} passed")
    return 0 if report["all_passed"] else 1


if __name__ == "__main__":
    raise SystemExit(main())
