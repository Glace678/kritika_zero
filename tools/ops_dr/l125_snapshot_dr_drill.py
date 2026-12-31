# 【模块职责】隔离沙箱内执行 SQLite WAL 高并发写入压测与零停机在线热备（VACUUM INTO + 单步 backup），校验 SHA-256、PITR 水印与跨表账实一致。
# 【上游入口与下游输出】CLI 或单元测试传入并发参数与沙箱路径，只读复用 schema.sql，输出快照、manifest.json 与 JSON 演练报告。
# 【线程模型与不变量】4 写线程使用独立连接与 BEGIN IMMEDIATE 原子事务，热备期间写线程 0 报错且快照满足金币守恒、0 撕裂转账与 0 外键违例。
# 【安全修改指南（供人类与轻量 AI 阅读）】禁止指向生产目录或使用分页步进 backup(pages=256)；改动后执行 test_l125_snapshot_dr_drill.py 与 CLI 压测验证。
"""L125 并发 WAL 热备演练器（VACUUM INTO + 单步 backup 双引擎与 PITR 水印校验）。"""

from __future__ import annotations

import argparse
from contextlib import closing
from dataclasses import dataclass
from datetime import datetime, timezone
import hashlib
import json
from pathlib import Path
import sqlite3
import sys
import tempfile
import threading
import time
from typing import Any

REPO_ROOT = Path(__file__).resolve().parents[2]
SCHEMA_SQL_PATH = REPO_ROOT / "server-source" / "src" / "main" / "resources" / "schema.sql"
BLOCKED_REPO_DIRS = ("app", "server-source", "resource-minimal", "physics_kernel", "cross_platform_runtimes", "docs")
BUSY_TIMEOUT_MS = 15000
DEFAULT_ALICE_GOLD = 100_000_000
DEFAULT_BOB_GOLD = 100_000_000

EQUIPMENT_AND_LEDGER_DDL = """
CREATE TABLE IF NOT EXISTS character_equipment (
    character_id INTEGER NOT NULL REFERENCES game_character(id) ON DELETE CASCADE,
    slot TEXT NOT NULL, equip_id INTEGER NOT NULL, source TEXT, note TEXT,
    updated_at TEXT DEFAULT CURRENT_TIMESTAMP, instance_id INTEGER, PRIMARY KEY(character_id, slot)
);
CREATE TABLE IF NOT EXISTS character_inventory (
    id INTEGER PRIMARY KEY AUTOINCREMENT,
    character_id INTEGER NOT NULL REFERENCES game_character(id) ON DELETE CASCADE,
    slot_key INTEGER NOT NULL, slot_index INTEGER NOT NULL, item_serial INTEGER NOT NULL,
    item_serial_hi INTEGER DEFAULT 0, item_id TEXT NOT NULL, item_row_id INTEGER DEFAULT 0,
    grade TEXT DEFAULT 'LOW', durability REAL DEFAULT 100, stack_count INTEGER DEFAULT 1,
    equipped INTEGER DEFAULT 0, enhance_level INTEGER NOT NULL DEFAULT 0,
    created_at TEXT DEFAULT CURRENT_TIMESTAMP, option_choice TEXT, expire_time TEXT, tab INTEGER NOT NULL DEFAULT 0
);
CREATE TABLE IF NOT EXISTS dr_gold_ledger (
    id INTEGER PRIMARY KEY AUTOINCREMENT,
    from_character_id INTEGER NOT NULL REFERENCES game_character(id) ON DELETE CASCADE,
    to_character_id INTEGER NOT NULL REFERENCES game_character(id) ON DELETE CASCADE,
    amount INTEGER NOT NULL CHECK(amount > 0), worker_id INTEGER NOT NULL,
    created_at TEXT NOT NULL DEFAULT CURRENT_TIMESTAMP
);
CREATE INDEX IF NOT EXISTS idx_dr_gold_ledger_from ON dr_gold_ledger(from_character_id);
CREATE INDEX IF NOT EXISTS idx_dr_gold_ledger_to ON dr_gold_ledger(to_character_id);
"""


@dataclass(frozen=True)
class DrillBaseline:
    alice_id: int
    bob_id: int
    initial_alice_gold: int
    initial_bob_gold: int
    initial_total_gold: int
    inventory_ids: tuple[int, ...]


class SharedWriteState:
    def __init__(self) -> None:
        self._lock = threading.Lock()
        self.stop_event = threading.Event()
        self.first_commit_event = threading.Event()
        self.total_commits = 0
        self.inventory_updates = 0
        self.errors: list[str] = []

    def record_commit(self, updated_inventory: bool) -> None:
        with self._lock:
            self.total_commits += 1
            if updated_inventory:
                self.inventory_updates += 1
            self.first_commit_event.set()

    def record_error(self, message: str) -> None:
        with self._lock:
            self.errors.append(message)

    def snapshot_commits(self) -> int:
        with self._lock:
            return self.total_commits


def validate_sandbox_work_dir(work_dir: Path) -> Path:
    resolved = work_dir.resolve()
    repo_resolved = REPO_ROOT.resolve()
    if resolved == repo_resolved:
        raise ValueError(f"演练目录不可直接指向仓库根目录: {resolved}")
    for subdir in BLOCKED_REPO_DIRS:
        protected = (repo_resolved / subdir).resolve()
        if resolved == protected or protected in resolved.parents:
            raise ValueError(f"演练目录不可位于受保护的生产或源码目录内: {resolved}")
    resolved.mkdir(parents=True, exist_ok=True)
    return resolved


def open_wal_connection(db_path: Path) -> sqlite3.Connection:
    conn = sqlite3.connect(str(db_path), timeout=BUSY_TIMEOUT_MS / 1000.0, isolation_level=None)
    conn.execute("PRAGMA journal_mode=WAL")
    conn.execute("PRAGMA synchronous=NORMAL")
    conn.execute("PRAGMA foreign_keys=ON")
    conn.execute(f"PRAGMA busy_timeout={BUSY_TIMEOUT_MS}")
    return conn


def compute_sha256(file_path: Path) -> str:
    hasher = hashlib.sha256()
    with file_path.open("rb") as handle:
        for chunk in iter(lambda: handle.read(262144), b""):
            hasher.update(chunk)
    return hasher.hexdigest()


def init_drill_database(
    db_path: Path, writer_count: int = 4, initial_alice_gold: int = DEFAULT_ALICE_GOLD, initial_bob_gold: int = DEFAULT_BOB_GOLD
) -> DrillBaseline:
    if not SCHEMA_SQL_PATH.is_file():
        raise FileNotFoundError(f"未找到仓库 schema.sql: {SCHEMA_SQL_PATH}")
    schema_sql = SCHEMA_SQL_PATH.read_text(encoding="utf-8")
    with closing(open_wal_connection(db_path)) as conn:
        conn.executescript(schema_sql)
        conn.executescript(EQUIPMENT_AND_LEDGER_DDL)
        conn.execute("PRAGMA foreign_keys=ON")
        return _seed_initial_rows(conn, writer_count, initial_alice_gold, initial_bob_gold)


def _seed_initial_rows(
    conn: sqlite3.Connection, writer_count: int, initial_alice_gold: int, initial_bob_gold: int
) -> DrillBaseline:
    conn.execute("BEGIN IMMEDIATE")
    conn.execute("INSERT INTO account(login, password_hash) VALUES ('l125_alice', 'h1')")
    alice_acc = int(conn.execute("SELECT last_insert_rowid()").fetchone()[0])
    conn.execute("INSERT INTO account(login, password_hash) VALUES ('l125_bob', 'h2')")
    bob_acc = int(conn.execute("SELECT last_insert_rowid()").fetchone()[0])
    conn.execute("INSERT INTO game_character(account_id, slot_index, name, level, gold) VALUES (?, 0, 'Alice', 60, ?)", (alice_acc, initial_alice_gold))
    alice_id = int(conn.execute("SELECT last_insert_rowid()").fetchone()[0])
    conn.execute("INSERT INTO game_character(account_id, slot_index, name, level, gold) VALUES (?, 0, 'Bob', 60, ?)", (bob_acc, initial_bob_gold))
    bob_id = int(conn.execute("SELECT last_insert_rowid()").fetchone()[0])
    conn.execute("INSERT INTO character_progress(character_id, enter_count) VALUES (?, 1)", (alice_id,))
    conn.execute("INSERT INTO character_progress(character_id, enter_count) VALUES (?, 1)", (bob_id,))
    conn.execute("INSERT INTO character_equipment(character_id, slot, equip_id, source) VALUES (?, 'WEAPON', 10001, 'dr_seed')", (alice_id,))
    inventory_ids: list[int] = []
    for slot_idx in range(max(1, writer_count)):
        conn.execute(
            "INSERT INTO character_inventory(character_id, slot_key, slot_index, item_serial, item_id, stack_count, enhance_level) VALUES (?, ?, ?, ?, ?, 1, 0)",
            (alice_id, slot_idx, slot_idx, 50000 + slot_idx, f"DR_ITEM_{slot_idx}"),
        )
        inventory_ids.append(int(conn.execute("SELECT last_insert_rowid()").fetchone()[0]))
    conn.execute("COMMIT")
    return DrillBaseline(alice_id, bob_id, initial_alice_gold, initial_bob_gold, initial_alice_gold + initial_bob_gold, tuple(inventory_ids))


def _execute_single_write_tx(conn: sqlite3.Connection, baseline: DrillBaseline, worker_id: int, tx_seq: int) -> bool:
    amount = (tx_seq % 5) + 1
    update_inventory = (tx_seq % 4) == 0
    inv_id = baseline.inventory_ids[worker_id % len(baseline.inventory_ids)]
    conn.execute("BEGIN IMMEDIATE")
    conn.execute("UPDATE game_character SET gold = gold - ? WHERE id = ?", (amount, baseline.alice_id))
    conn.execute("UPDATE game_character SET gold = gold + ? WHERE id = ?", (amount, baseline.bob_id))
    conn.execute(
        "INSERT INTO dr_gold_ledger(from_character_id, to_character_id, amount, worker_id) VALUES (?, ?, ?, ?)",
        (baseline.alice_id, baseline.bob_id, amount, worker_id),
    )
    if update_inventory:
        conn.execute(
            "UPDATE character_inventory SET enhance_level = (enhance_level + 1) % 21, stack_count = stack_count + 1 WHERE id = ?",
            (inv_id,),
        )
    conn.execute("COMMIT")
    return update_inventory


def _rollback_quietly(conn: sqlite3.Connection) -> None:
    if conn.in_transaction:
        conn.execute("ROLLBACK")


def run_writer_worker(db_path: Path, baseline: DrillBaseline, worker_id: int, state: SharedWriteState) -> None:
    tx_seq = 0
    with closing(open_wal_connection(db_path)) as conn:
        while not state.stop_event.is_set():
            try:
                updated_inv = _execute_single_write_tx(conn, baseline, worker_id, tx_seq)
                state.record_commit(updated_inv)
                tx_seq += 1
            except sqlite3.Error as exc:
                _rollback_quietly(conn)
                state.record_error(f"worker-{worker_id}: {type(exc).__name__}: {exc}")
                break


def _run_backup_single_step(src: sqlite3.Connection, snapshot_path: Path) -> None:
    with closing(sqlite3.connect(str(snapshot_path), timeout=BUSY_TIMEOUT_MS / 1000.0)) as dst:
        src.backup(dst, pages=-1)


def capture_snapshot(source_db: Path, snapshot_path: Path, engine: str) -> float:
    if snapshot_path.exists():
        snapshot_path.unlink()
    started = time.perf_counter()
    with closing(open_wal_connection(source_db)) as src:
        if engine == "vacuum_into":
            src.execute("VACUUM INTO ?", (str(snapshot_path),))
        elif engine == "backup_single_step":
            _run_backup_single_step(src, snapshot_path)
        else:
            raise ValueError(f"不支持的热备引擎: {engine}")
    return round((time.perf_counter() - started) * 1000.0, 3)


def verify_snapshot(
    snapshot_path: Path, expected_sha256: str, baseline: DrillBaseline, expected_ledger_min_rows: int
) -> dict[str, Any]:
    sha256_verified = compute_sha256(snapshot_path) == expected_sha256
    wal_sidecar_exists = Path(f"{snapshot_path}-wal").exists()
    uri = f"{snapshot_path.resolve().as_uri()}?mode=ro"
    with closing(sqlite3.connect(uri, uri=True)) as conn:
        conn.execute("PRAGMA query_only=ON")
        integrity_rows = conn.execute("PRAGMA integrity_check").fetchall()
        fk_rows = conn.execute("PRAGMA foreign_key_check").fetchall()
        gold_rows = dict(conn.execute("SELECT id, gold FROM game_character WHERE id IN (?, ?)", (baseline.alice_id, baseline.bob_id)).fetchall())
        total_gold = int(conn.execute("SELECT COALESCE(SUM(gold), 0) FROM game_character").fetchone()[0])
        ledger_count, ledger_sum = conn.execute("SELECT COUNT(*), COALESCE(SUM(amount), 0) FROM dr_gold_ledger").fetchone()
    return _evaluate_verification_metrics(
        integrity_rows, fk_rows, gold_rows, total_gold, int(ledger_count), int(ledger_sum),
        baseline, expected_ledger_min_rows, sha256_verified, wal_sidecar_exists,
    )


def _evaluate_verification_metrics(
    integrity_rows: list[tuple[Any, ...]], fk_rows: list[tuple[Any, ...]], gold_rows: dict[int, int],
    total_gold: int, ledger_count: int, ledger_sum: int, baseline: DrillBaseline,
    expected_ledger_min_rows: int, sha256_verified: bool, wal_sidecar_exists: bool,
) -> dict[str, Any]:
    alice_gold = int(gold_rows.get(baseline.alice_id, -1))
    bob_gold = int(gold_rows.get(baseline.bob_id, -1))
    gold_conserved = total_gold == baseline.initial_total_gold
    alice_delta_ok = (baseline.initial_alice_gold - alice_gold) == ledger_sum
    bob_delta_ok = (bob_gold - baseline.initial_bob_gold) == ledger_sum
    torn_transfers = 0 if (gold_conserved and alice_delta_ok and bob_delta_ok) else 1
    return {
        "sha256_verified": sha256_verified,
        "wal_sidecar_exists": wal_sidecar_exists,
        "integrity_check": "ok" if integrity_rows == [("ok",)] else "failed",
        "foreign_key_violations": len(fk_rows),
        "torn_transfers": torn_transfers,
        "gold_conserved": gold_conserved,
        "pitr_watermark_ok": ledger_count >= max(1, expected_ledger_min_rows),
        "total_gold": total_gold,
        "alice_gold": alice_gold,
        "bob_gold": bob_gold,
        "ledger_rows": ledger_count,
        "ledger_gold_sum": ledger_sum,
    }


def _select_checkpoint_engines(engine_mode: str, checkpoint_count: int) -> list[str]:
    count = max(2, checkpoint_count)
    if engine_mode == "dual":
        pair = ("vacuum_into", "backup_single_step")
        return [pair[idx % 2] for idx in range(count)]
    if engine_mode in {"vacuum_into", "backup_single_step"}:
        return [engine_mode for _ in range(count)]
    raise ValueError(f"无效引擎模式: {engine_mode}")


def _capture_checkpoints_during_writes(
    db_path: Path, snapshots_dir: Path, baseline: DrillBaseline,
    state: SharedWriteState, engines: list[str], interval_seconds: float,
) -> tuple[list[dict[str, Any]], int]:
    entries: list[dict[str, Any]] = []
    for idx, engine in enumerate(engines, start=1):
        time.sleep(interval_seconds)
        pitr_id = f"pitr-{idx:03d}"
        snap_file = snapshots_dir / f"{pitr_id}_{engine}.sqlite"
        commits_before = state.snapshot_commits()
        duration_ms = capture_snapshot(db_path, snap_file, engine)
        entries.append({
            "pitr_id": pitr_id,
            "captured_at_utc": datetime.now(timezone.utc).isoformat(),
            "engine": engine,
            "snapshot_file": snap_file.name,
            "sha256": compute_sha256(snap_file),
            "size_bytes": snap_file.stat().st_size,
            "duration_ms": duration_ms,
            "expected_ledger_min_rows": max(1, commits_before),
            "baseline_stats": {
                "initial_total_gold": baseline.initial_total_gold,
                "initial_alice_gold": baseline.initial_alice_gold,
                "initial_bob_gold": baseline.initial_bob_gold,
                "commits_at_trigger": commits_before,
            },
        })
    return entries, len(entries)


def _write_manifest_and_verify(
    safe_dir: Path, snapshots_dir: Path, baseline: DrillBaseline, manifest_entries: list[dict[str, Any]]
) -> tuple[Path, list[dict[str, Any]]]:
    manifest_path = safe_dir / "manifest.json"
    manifest_payload = {
        "schema_source": str(SCHEMA_SQL_PATH.relative_to(REPO_ROOT)),
        "sqlite_version": sqlite3.sqlite_version,
        "checkpoints": manifest_entries,
    }
    manifest_path.write_text(json.dumps(manifest_payload, indent=2, ensure_ascii=False), encoding="utf-8")
    verified_results = [
        {**entry, **verify_snapshot(snapshots_dir / entry["snapshot_file"], entry["sha256"], baseline, int(entry["expected_ledger_min_rows"]))}
        for entry in manifest_entries
    ]
    return manifest_path, verified_results


def _build_drill_report(
    meta: dict[str, Any], state: SharedWriteState, elapsed_seconds: float,
    success_count: int, checkpoint_results: list[dict[str, Any]],
) -> dict[str, Any]:
    observed_tps = round(state.total_commits / max(elapsed_seconds, 1e-6), 2)
    success_rate = round(success_count / max(1, len(checkpoint_results)), 4)
    all_integrity_ok = all(item["integrity_check"] == "ok" for item in checkpoint_results)
    total_fk = sum(int(item["foreign_key_violations"]) for item in checkpoint_results)
    total_torn = sum(int(item["torn_transfers"]) for item in checkpoint_results)
    all_sha_ok = all(bool(item["sha256_verified"]) for item in checkpoint_results)
    all_watermark_ok = all(bool(item["pitr_watermark_ok"]) for item in checkpoint_results)
    no_wal = all(not bool(item["wal_sidecar_exists"]) for item in checkpoint_results)
    passed = (
        observed_tps >= meta["min_tps"] and len(state.errors) == 0 and success_rate == 1.0
        and all_integrity_ok and total_fk == 0 and total_torn == 0
        and all_sha_ok and all_watermark_ok and no_wal
    )
    return {
        **meta,
        "sqlite_version": sqlite3.sqlite_version,
        "total_commits": state.total_commits,
        "inventory_updates": state.inventory_updates,
        "elapsed_seconds": round(elapsed_seconds, 4),
        "observed_tps": observed_tps,
        "writer_errors": len(state.errors),
        "writer_error_messages": list(state.errors),
        "hot_backup_success_rate": success_rate,
        "integrity_check": "ok" if all_integrity_ok else "failed",
        "foreign_key_violations": total_fk,
        "torn_transfers": total_torn,
        "sha256_all_verified": all_sha_ok,
        "pitr_watermarks_all_ok": all_watermark_ok,
        "checkpoints": checkpoint_results,
        "passed": passed,
    }


def run_drill(
    *, work_dir: Path, mode: str = "concurrent", engine_mode: str = "dual",
    writers: int = 4, checkpoints: int = 2, min_tps: float = 200.0, checkpoint_interval: float = 0.25,
) -> dict[str, Any]:
    safe_dir = validate_sandbox_work_dir(work_dir)
    snapshots_dir = safe_dir / "snapshots"
    snapshots_dir.mkdir(parents=True, exist_ok=True)
    db_path = safe_dir / "l125_live.sqlite"
    baseline = init_drill_database(db_path, writer_count=writers)
    state = SharedWriteState()
    engines = _select_checkpoint_engines(engine_mode, checkpoints)
    threads = [threading.Thread(target=run_writer_worker, args=(db_path, baseline, idx, state), daemon=True) for idx in range(writers)]
    started = time.perf_counter()
    for thread in threads:
        thread.start()
    state.first_commit_event.wait(timeout=5.0)
    manifest_entries, success_count = _capture_checkpoints_during_writes(db_path, snapshots_dir, baseline, state, engines, checkpoint_interval)
    time.sleep(0.1)
    state.stop_event.set()
    for thread in threads:
        thread.join(timeout=15.0)
    elapsed = time.perf_counter() - started
    manifest_path, verified_results = _write_manifest_and_verify(safe_dir, snapshots_dir, baseline, manifest_entries)
    meta = {"mode": mode, "engine": engine_mode, "work_dir": str(safe_dir), "manifest_path": str(manifest_path), "writers": writers, "min_tps": min_tps}
    return _build_drill_report(meta, state, elapsed, success_count, verified_results)


def parse_args(argv: list[str] | None = None) -> argparse.Namespace:
    parser = argparse.ArgumentParser(description="L125 SQLite WAL 并发热备与 PITR 水印演练器")
    parser.add_argument("--mode", choices=("concurrent", "smoke"), default="concurrent")
    parser.add_argument("--engine", choices=("dual", "vacuum_into", "backup_single_step"), default="dual")
    parser.add_argument("--writers", type=int, default=4)
    parser.add_argument("--checkpoints", type=int, default=2)
    parser.add_argument("--min-tps", type=float, default=200.0)
    parser.add_argument("--checkpoint-interval", type=float, default=0.25)
    parser.add_argument("--work-dir", type=Path, default=None)
    parser.add_argument("--report", type=Path, default=None)
    return parser.parse_args(argv)


def _execute_cli_drill(args: argparse.Namespace, target_dir: Path) -> dict[str, Any]:
    return run_drill(
        work_dir=target_dir, mode=args.mode, engine_mode=args.engine, writers=args.writers,
        checkpoints=args.checkpoints, min_tps=args.min_tps, checkpoint_interval=args.checkpoint_interval,
    )


def main(argv: list[str] | None = None) -> int:
    args = parse_args(argv)
    if args.work_dir is not None:
        report = _execute_cli_drill(args, args.work_dir)
    else:
        with tempfile.TemporaryDirectory(prefix="l125_dr_") as tmp_dir:
            report = _execute_cli_drill(args, Path(tmp_dir))
    report_text = json.dumps(report, indent=2, ensure_ascii=False)
    if args.report is not None:
        args.report.parent.mkdir(parents=True, exist_ok=True)
        args.report.write_text(report_text, encoding="utf-8")
    print(report_text)
    return 0 if report["passed"] else 1


if __name__ == "__main__":
    sys.exit(main())
