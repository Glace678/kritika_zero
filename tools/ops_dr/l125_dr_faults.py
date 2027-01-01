# 【模块职责】基于真实 schema.sql 执行 L125 四大灾难故障注入矩阵，产出可直接交由 Java DAO 验真的恢复库与报告。
# 【上游入口与下游输出】由 l125_snapshot_dr_drill.py、薄委托脚本或单测调用，复用 l125_dr_schema 健康闸门与 PITR 恢复。
# 【线程模型与不变量】所有演练目录经 validate_sandbox_work_dir 校验；四类故障均基于真实表列建库且绝不触碰生产目录。
# 【安全修改指南（供人类与轻量 AI 阅读）】禁止引入合成建表 DDL；改动后运行 test_l125_snapshot_dr_drill.py 验证四类故障与 Java 契约。
"""L125 真实 schema.sql 四类灾难故障注入矩阵模块。"""

from __future__ import annotations

from contextlib import closing
from datetime import datetime, timezone
import json
from pathlib import Path
import sqlite3
import sys
import tempfile
from typing import Any

OPS_DR_DIR = Path(__file__).resolve().parent
if str(OPS_DR_DIR) not in sys.path:
    sys.path.insert(0, str(OPS_DR_DIR))

from l125_dr_schema import (
    BUSY_TIMEOUT_MS,
    apply_real_schema,
    collect_db_metrics,
    compute_sha256,
    create_pitr_snapshot,
    open_wal_connection,
    register_pitr_snapshot,
    remove_sidecars,
    restore_with_fallback,
    sha256_file,
    validate_db_health,
    validate_sandbox_work_dir,
    verify_snapshot_gate,
)

__all__ = [
    "collect_db_metrics",
    "create_pitr_snapshot",
    "fault_drop_core_table_pitr_rollback",
    "fault_main_db_truncate_and_page_corrupt",
    "fault_snapshot_1byte_bitflip_fallback",
    "fault_wal_corrupt_silent_loss",
    "init_fault_drill_db",
    "register_pitr_snapshot",
    "restore_with_fallback",
    "run_fault_matrix",
    "sha256_file",
    "validate_db_health",
    "verify_snapshot_gate",
]


def _seed_fault_entities(conn: sqlite3.Connection) -> None:
    blob = b"K" * 4096
    conn.execute("BEGIN IMMEDIATE")
    conn.executemany(
        "INSERT INTO account(login, password_hash, publisher, banned, cash_point) VALUES (?, ?, ?, ?, ?)",
        [("hero_a", "hash_a", "tencent", 0, 500), ("hero_b", "hash_b", "tencent", 0, 800)],
    )
    conn.executemany(
        "INSERT INTO game_character(account_id, slot_index, name, class_id, level, exp, gold, dia, raw_blob) "
        "VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?)",
        [
            (1, 0, "WarriorAlpha", 1, 60, 120000, 10000, 200, blob),
            (2, 0, "RogueBeta", 3, 55, 95000, 5000, 150, blob),
        ],
    )
    conn.executemany("INSERT INTO character_progress(character_id, enter_count) VALUES (?, ?)", [(1, 1), (2, 1)])
    conn.executemany(
        "INSERT INTO character_inventory("
        "character_id, slot_key, slot_index, item_serial, item_serial_hi, "
        "item_id, item_row_id, grade, durability, stack_count, equipped, enhance_level"
        ") VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)",
        [
            (1, 21346, 0, 10001, 0, "ITEM_POTION_HP", 501, "RARE", 100.0, 20, 0, 0),
            (1, 21347, 1, 10002, 0, "ITEM_STONE_ENH", 502, "EPIC", 100.0, 15, 0, 0),
            (2, 21346, 0, 20001, 0, "ITEM_POTION_MP", 601, "RARE", 100.0, 10, 0, 0),
        ],
    )
    conn.executemany(
        "INSERT INTO character_equipment(character_id, slot, equip_id, source, instance_id) VALUES (?, ?, ?, ?, ?)",
        [(1, "MAIN_WEAPON", 91001, "dr_seed", 10001), (2, "MAIN_WEAPON", 92001, "dr_seed", 20001)],
    )
    conn.executemany(
        "INSERT INTO dr_gold_ledger(from_character_id, to_character_id, amount, worker_id, tx_ref) VALUES (?, ?, ?, ?, ?)",
        [(1, 2, 1000, 0, "init_grant_1"), (2, 1, 500, 0, "init_grant_2")],
    )
    conn.execute("COMMIT")


def init_fault_drill_db(db_path: Path) -> dict[str, Any]:
    db_path.parent.mkdir(parents=True, exist_ok=True)
    with closing(open_wal_connection(db_path)) as conn:
        apply_real_schema(conn)
        _seed_fault_entities(conn)
        conn.execute("PRAGMA wal_checkpoint(TRUNCATE)")
        return collect_db_metrics(conn)


def _scenario_report(
    name: str, passed: bool, pre_fault: dict[str, Any], post_fault: dict[str, Any],
    intercept_reason: str, restore: dict[str, Any], **extra: Any
) -> dict[str, Any]:
    report = {
        "scenario": name, "passed": passed, "pre_fault": pre_fault, "post_fault": post_fault,
        "intercept_reason": intercept_reason, "restore_evidence": restore,
        "restored_db_path": restore["restored_db_path"], "post_restore_sha256": restore["restored_sha256"],
    }
    report.update(extra)
    return report


def _exec_sql(db_path: Path, statements: list[tuple[str, tuple[Any, ...]]]) -> None:
    conn = sqlite3.connect(str(db_path), timeout=BUSY_TIMEOUT_MS / 1000.0)
    try:
        for sql, params in statements:
            conn.execute(sql, params)
        conn.commit()
    finally:
        conn.close()


def fault_main_db_truncate_and_page_corrupt(work_dir: Path) -> dict[str, Any]:
    case_dir = work_dir / "s1_truncate_page_corrupt"
    db_path, snap_dir = case_dir / "live.sqlite", case_dir / "snapshots"
    init_fault_drill_db(db_path)
    snap = create_pitr_snapshot(db_path, snap_dir, "pitr_s1")
    pre_state = {"sha256": compute_sha256(db_path), "baseline": snap["baseline"]}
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
    conn = sqlite3.connect(str(db_path), timeout=BUSY_TIMEOUT_MS / 1000.0)
    try:
        conn.execute("PRAGMA journal_mode=WAL")
        conn.execute("PRAGMA foreign_keys=ON")
        conn.execute("PRAGMA wal_autocheckpoint=0")
        conn.execute("PRAGMA wal_checkpoint(TRUNCATE)")
        for idx in range(1, 6):
            conn.execute("UPDATE game_character SET gold = gold - 1000 WHERE id = 1")
            conn.execute("UPDATE game_character SET gold = gold + 1000 WHERE id = 2")
            conn.execute(
                "INSERT INTO dr_gold_ledger(from_character_id, to_character_id, amount, worker_id, tx_ref) VALUES (1, 2, 1000, 0, ?)",
                (f"wal_tx_{idx}",),
            )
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
    init_fault_drill_db(db_path)
    snap, bare_main, raw_wal = _stage_uncheckpointed_wal(db_path, snap_dir)
    pre_state = {"baseline": snap["baseline"], "wal_size": len(raw_wal)}
    remove_sidecars(db_path)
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
    init_fault_drill_db(db_path)
    snap_t1 = create_pitr_snapshot(db_path, snap_dir, "pitr_t1")
    _exec_sql(
        db_path,
        [
            (
                "INSERT INTO game_character(account_id, slot_index, name, class_id, level, exp, gold, dia, raw_blob) "
                "VALUES (1, 1, 'MageGamma', 2, 70, 210000, 2500, 100, ?)",
                (b"M" * 4096,),
            ),
            ("INSERT INTO dr_gold_ledger(from_character_id, to_character_id, amount, worker_id, tx_ref) VALUES (3, 1, 2500, 0, 't2')", ()),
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
        "fault_drop_core_table_pitr_rollback", passed,
        {"pitr_t1": snap_t1["baseline"], "pitr_t2": snap_t2["baseline"]},
        post_fault, post_fault["reason"], restore,
    )


def fault_snapshot_1byte_bitflip_fallback(work_dir: Path) -> dict[str, Any]:
    case_dir = work_dir / "s4_snapshot_bitflip_fallback"
    db_path, snap_dir = case_dir / "live.sqlite", case_dir / "snapshots"
    init_fault_drill_db(db_path)
    snap_prev = create_pitr_snapshot(db_path, snap_dir, "pitr_prev")
    _exec_sql(
        db_path,
        [
            ("UPDATE game_character SET gold = gold - 777 WHERE id = 1", ()),
            ("UPDATE game_character SET gold = gold + 777 WHERE id = 2", ()),
            ("INSERT INTO dr_gold_ledger(from_character_id, to_character_id, amount, worker_id, tx_ref) VALUES (1, 2, 777, 0, 'latest')", ()),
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
        "fault_snapshot_1byte_bitflip_fallback", passed,
        {"pitr_prev_sha256": snap_prev["sha256"], "pitr_latest_sha256": snap_latest["sha256"]},
        post_fault, rejected[0]["reason"] if rejected else "NONE", restore, bitflip_offset=flip_offset,
    )


def run_fault_matrix(work_dir: Path | None = None, report_path: Path | None = None) -> dict[str, Any]:
    temp_ctx = tempfile.TemporaryDirectory(prefix="l125_dr_") if work_dir is None else None
    base_dir = validate_sandbox_work_dir(Path(temp_ctx.name) if temp_ctx is not None else work_dir)
    try:
        scenarios = [
            fault_main_db_truncate_and_page_corrupt(base_dir),
            fault_wal_corrupt_silent_loss(base_dir),
            fault_drop_core_table_pitr_rollback(base_dir),
            fault_snapshot_1byte_bitflip_fallback(base_dir),
        ]
        passed_count = sum(1 for item in scenarios if item["passed"])
        report = {
            "mode": "faults", "generated_at": datetime.now(timezone.utc).isoformat(),
            "fault_scenarios_passed": passed_count, "fault_scenarios_total": len(scenarios),
            "all_passed": passed_count == len(scenarios), "passed": passed_count == len(scenarios),
            "scenarios": scenarios,
        }
        if report_path is not None:
            report_path.parent.mkdir(parents=True, exist_ok=True)
            report_path.write_text(json.dumps(report, indent=2, ensure_ascii=False), encoding="utf-8")
        return report
    finally:
        if temp_ctx is not None:
            temp_ctx.cleanup()
