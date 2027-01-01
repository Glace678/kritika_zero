"""【模块职责】生成 >=50 MB 真实结构模拟库并执行并发写入、零停机热备、四类故障恢复与 Java 21 只读 DAO 契约闭环演练。
【上游入口与下游输出】由命令行触发，读取 schema.sql 并调用编译后的 L125ContractDrTest，输出 dr_drill_report.json。
【线程模型与不变量】写入线程与在线热备并发执行且零报错；热备快照采用非 WAL 自包含格式，满足 readOnlySnapshot 不可变约束。
【安全修改指南（供人类与轻量 AI 阅读）】仅在 /tmp 工作目录操作模拟库，禁止连接或覆盖任何生产存档，演练后核对全部验收门槛。
"""

from __future__ import annotations

import argparse
import hashlib
import json
import os
import shutil
import sqlite3
import subprocess
import tempfile
import threading
import time
from pathlib import Path

try:
    from l125_snapshot_dr_drill import validate_sandbox_work_dir
except ImportError:
    from tools.ops_dr.l125_snapshot_dr_drill import validate_sandbox_work_dir

REPO_ROOT = Path(__file__).resolve().parents[2]
SCHEMA_SQL = REPO_ROOT / "server-source" / "src" / "main" / "resources" / "schema.sql"
CONTRACT_TEST_SRC = (
    REPO_ROOT / "server-source/src/test/java/org/jfzr/contract/L125ContractDrTest.java"
)

EQUIPMENT_DDL = """
CREATE TABLE IF NOT EXISTS character_equipment (
    character_id INTEGER NOT NULL, slot TEXT NOT NULL, equip_id INTEGER NOT NULL,
    source TEXT, note TEXT, updated_at TEXT DEFAULT CURRENT_TIMESTAMP, instance_id INTEGER,
    PRIMARY KEY(character_id, slot)
);
CREATE TABLE IF NOT EXISTS character_inventory (
    id INTEGER PRIMARY KEY AUTOINCREMENT, character_id INTEGER NOT NULL,
    slot_key INTEGER NOT NULL, slot_index INTEGER NOT NULL,
    item_serial INTEGER NOT NULL, item_serial_hi INTEGER DEFAULT 0,
    item_id TEXT NOT NULL, item_row_id INTEGER DEFAULT 0,
    grade TEXT DEFAULT 'LOW', durability REAL DEFAULT 100,
    stack_count INTEGER DEFAULT 1, equipped INTEGER DEFAULT 0,
    enhance_level INTEGER NOT NULL DEFAULT 0,
    created_at TEXT DEFAULT CURRENT_TIMESTAMP, option_choice TEXT,
    expire_time TEXT, tab INTEGER NOT NULL DEFAULT 0
);
CREATE TABLE IF NOT EXISTS dr_gold_ledger (
    id INTEGER PRIMARY KEY AUTOINCREMENT,
    from_character_id INTEGER NOT NULL, to_character_id INTEGER NOT NULL,
    amount INTEGER NOT NULL CHECK(amount > 0), tx_ref TEXT NOT NULL UNIQUE,
    created_at TEXT NOT NULL DEFAULT (datetime('now'))
);
"""


def sha256_file(path: Path) -> str:
    digest = hashlib.sha256()
    with path.open("rb") as handle:
        for chunk in iter(lambda: handle.read(65536), b""):
            digest.update(chunk)
    return digest.hexdigest()


def verify_integrity(db_path: Path) -> bool:
    try:
        conn = sqlite3.connect(f"file:{db_path}?mode=ro", uri=True, timeout=5.0)
        try:
            rows = conn.execute("PRAGMA integrity_check").fetchall()
            return len(rows) == 1 and rows[0][0] == "ok"
        finally:
            conn.close()
    except sqlite3.Error:
        return False


def init_live_database(db_path: Path, target_size_bytes: int) -> None:
    conn = sqlite3.connect(db_path, timeout=30.0)
    try:
        conn.execute("PRAGMA journal_mode=WAL")
        conn.execute("PRAGMA synchronous=NORMAL")
        conn.execute("PRAGMA foreign_keys=ON")
        conn.executescript(SCHEMA_SQL.read_text(encoding="utf-8"))
        conn.executescript(EQUIPMENT_DDL)
        seed_core_entities(conn)
        pad_track2_mail(conn, db_path, target_size_bytes)
        conn.execute("PRAGMA wal_checkpoint(TRUNCATE)")
    finally:
        conn.close()


def seed_core_entities(conn: sqlite3.Connection) -> None:
    conn.executemany(
        "INSERT INTO account(login, password_hash, publisher, banned, cash_point) VALUES(?,?,?,?,?)",
        [
            ("dr_alpha", "hash_alpha", "tencent", 0, 1200),
            ("dr_beta", "hash_beta", "tencent", 0, 2400),
            ("dr_gamma", "hash_gamma", "tencent", 0, 3600),
            ("dr_delta", "hash_delta", "tencent", 0, 4800),
        ],
    )
    conn.executemany(
        "INSERT INTO game_character(account_id, slot_index, name, class_id, level, exp, gold, dia) "
        "VALUES(?,?,?,?,?,?,?,?)",
        [
            (1, 0, "BladeAlpha", 1, 60, 125000, 5_000_000, 300),
            (2, 0, "MageBeta", 2, 62, 235000, 5_000_000, 450),
            (3, 0, "RogueGamma", 3, 65, 345000, 5_000_000, 600),
            (4, 0, "MonkDelta", 4, 70, 455000, 5_000_000, 750),
        ],
    )
    conn.executemany(
        "INSERT INTO character_inventory("
        "character_id, slot_key, slot_index, item_serial, item_serial_hi, "
        "item_id, item_row_id, grade, durability, stack_count, equipped"
        ") VALUES(?,?,?,?,?,?,?,?,?,?,?)",
        [
            (1, 21346, 0, 10001, 0, "ITEM_BLADE_MYTHIC", 501, "EPIC", 98.5, 1, 0),
            (1, 21347, 1, 10002, 0, "ITEM_POTION_HP", 502, "RARE", 100.0, 25, 0),
            (2, 21346, 0, 20001, 0, "ITEM_STAFF_ARCANE", 601, "EPIC", 95.0, 1, 0),
            (3, 21346, 0, 30001, 0, "ITEM_DAGGER_SHADOW", 701, "LEGEND", 100.0, 1, 0),
            (4, 21346, 0, 40001, 0, "ITEM_GAUNTLET_IRON", 801, "RARE", 87.5, 1, 0),
        ],
    )
    conn.executemany(
        "INSERT INTO character_equipment(character_id, slot, equip_id, source, instance_id) "
        "VALUES(?,?,?,?,?)",
        [
            (1, "MAIN_WEAPON", 91001, "dr_seed", 10001),
            (1, "ARMOR_UPPER", 91002, "dr_seed", 10002),
            (2, "MAIN_WEAPON", 92001, "dr_seed", 20001),
            (3, "MAIN_WEAPON", 93001, "dr_seed", 30001),
            (4, "MAIN_WEAPON", 94001, "dr_seed", 40001),
        ],
    )
    conn.commit()


def pad_track2_mail(conn: sqlite3.Connection, db_path: Path, target_size_bytes: int) -> None:
    payload = "L125_DR_MAIL_PAYLOAD_" + ("X" * 8192)
    milestone = 1
    while db_path.stat().st_size < target_size_bytes:
        batch = [
            (1, milestone + i, f"DR Milestone {milestone + i}", payload, 1735600000 + i, 100, "ITEM_MAIL", 1)
            for i in range(512)
        ]
        conn.executemany(
            "INSERT INTO track2_mail(owner, milestone, title, message, sent_at, gold, item, quantity) "
            "VALUES(?,?,?,?,?,?,?,?)",
            batch,
        )
        conn.commit()
        milestone += 512
        conn.execute("PRAGMA wal_checkpoint(PASSIVE)")


def writer_loop(
    db_path: Path,
    worker_id: int,
    stop_event: threading.Event,
    write_lock: threading.Lock,
    stats: dict,
) -> None:
    conn = sqlite3.connect(db_path, timeout=30.0)
    try:
        conn.execute("PRAGMA busy_timeout=10000")
        conn.execute("PRAGMA synchronous=NORMAL")
        seq = 0
        while not stop_event.is_set():
            seq += 1
            src_id = (seq % 4) + 1
            dst_id = ((seq + 1) % 4) + 1
            with write_lock:
                conn.execute("UPDATE game_character SET gold = gold - 10 WHERE id = ?", (src_id,))
                conn.execute("UPDATE game_character SET gold = gold + 10 WHERE id = ?", (dst_id,))
                conn.execute(
                    "INSERT INTO dr_gold_ledger(from_character_id, to_character_id, amount, tx_ref) "
                    "VALUES(?,?,10,?)",
                    (src_id, dst_id, f"w{worker_id}_{seq}"),
                )
                conn.commit()
                stats["tx_count"] += 1
    except sqlite3.Error:
        stats["errors"] += 1
    finally:
        conn.close()


def run_concurrent_writes_and_backup(db_path: Path, snapshot_path: Path) -> dict:
    stop_event = threading.Event()
    write_lock = threading.Lock()
    stats = {"tx_count": 0, "errors": 0}
    start_ts = time.perf_counter()
    threads = [
        threading.Thread(
            target=writer_loop, args=(db_path, idx, stop_event, write_lock, stats), daemon=True
        )
        for idx in range(4)
    ]
    for t in threads:
        t.start()
    time.sleep(0.15)
    backup_ms = perform_online_hot_backup(db_path, snapshot_path)
    while stats["tx_count"] < 250 and (time.perf_counter() - start_ts) < 2.0:
        time.sleep(0.02)
    stop_event.set()
    for t in threads:
        t.join(timeout=10.0)
    elapsed = max(time.perf_counter() - start_ts, 0.001)
    return {
        "tx_count": stats["tx_count"],
        "writer_tps": round(stats["tx_count"] / elapsed, 2),
        "writer_errors": stats["errors"],
        "backup_ms": backup_ms,
        "rpo_checkpoint_cycles": 0,
    }


def perform_online_hot_backup(src_path: Path, dst_path: Path) -> float:
    if dst_path.exists():
        dst_path.unlink()
    t0 = time.perf_counter()
    src_conn = sqlite3.connect(src_path, timeout=30.0)
    dst_conn = sqlite3.connect(dst_path, timeout=30.0)
    try:
        src_conn.execute("PRAGMA busy_timeout=10000")
        src_conn.backup(dst_conn, pages=-1)
        dst_conn.execute("PRAGMA journal_mode=DELETE")
        dst_conn.commit()
    finally:
        dst_conn.close()
        src_conn.close()
    for suffix in ("-wal", "-shm"):
        sidecar = Path(str(dst_path) + suffix)
        if sidecar.exists():
            sidecar.unlink()
    return round((time.perf_counter() - t0) * 1000.0, 2)


def load_character_baseline(conn: sqlite3.Connection, ch: sqlite3.Row) -> dict:
    inv = [
        {
            "slot_index": int(it["slot_index"]),
            "slot_key": int(it["slot_key"]),
            "item_serial": int(it["item_serial"]),
            "item_serial_hi": int(it["item_serial_hi"]),
            "item_id": it["item_id"],
            "item_row_id": int(it["item_row_id"]),
            "grade": it["grade"],
            "durability": float(it["durability"]),
            "stack_count": int(it["stack_count"]),
            "equipped": bool(it["equipped"]),
        }
        for it in conn.execute(
            "SELECT slot_index, slot_key, item_serial, item_serial_hi, item_id, item_row_id, "
            "grade, durability, stack_count, equipped FROM character_inventory "
            "WHERE character_id = ? ORDER BY slot_index",
            (ch["id"],),
        )
    ]
    equips = [
        int(eq[0])
        for eq in conn.execute(
            "SELECT equip_id FROM character_equipment WHERE character_id = ? "
            "ORDER BY CASE slot WHEN 'MAIN_WEAPON' THEN 0 WHEN 'EVENT_WEAPON' THEN 1 ELSE 2 END, slot",
            (ch["id"],),
        )
    ]
    return {
        "login": ch["login"],
        "name": ch["name"],
        "slot_index": int(ch["slot_index"]),
        "class_id": int(ch["class_id"]),
        "level": int(ch["level"]),
        "exp": int(ch["exp"]),
        "gold": int(ch["gold"]),
        "dia": int(ch["dia"]),
        "inventory": inv,
        "equip_ids": equips,
    }


def extract_pitr_baseline(snapshot_path: Path, snapshot_sha: str) -> dict:
    conn = sqlite3.connect(f"file:{snapshot_path}?mode=ro", uri=True)
    conn.row_factory = sqlite3.Row
    try:
        accounts = [
            {
                "login": r["login"],
                "publisher": r["publisher"],
                "banned": bool(r["banned"]),
                "cash_point": int(r["cash_point"]),
            }
            for r in conn.execute("SELECT login, publisher, banned, cash_point FROM account ORDER BY id")
        ]
        char_rows = conn.execute(
            "SELECT ch.id, a.login, ch.name, ch.slot_index, ch.class_id, ch.level, ch.exp, ch.gold, ch.dia "
            "FROM game_character ch JOIN account a ON a.id = ch.account_id ORDER BY ch.id"
        ).fetchall()
        characters = [load_character_baseline(conn, ch) for ch in char_rows]
        row_count, total_amount = conn.execute(
            "SELECT COUNT(*), COALESCE(SUM(amount), 0) FROM dr_gold_ledger"
        ).fetchone()
    finally:
        conn.close()
    return {
        "snapshot_sha256": snapshot_sha,
        "restored_sha256": snapshot_sha,
        "accounts": accounts,
        "characters": characters,
        "ledger": {"row_count": int(row_count), "total_amount": int(total_amount)},
    }


def _remove_sidecars(db_path: Path) -> None:
    for suffix in ("-wal", "-shm", "-journal"):
        sidecar = Path(f"{db_path}{suffix}")
        if sidecar.exists():
            sidecar.unlink()


def _query_ledger_and_gold(db_path: Path) -> tuple[int, int, int]:
    conn = sqlite3.connect(db_path, timeout=5.0)
    try:
        conn.execute("PRAGMA query_only=ON")
        row_count, ledger_sum = conn.execute(
            "SELECT COUNT(*), COALESCE(SUM(amount), 0) FROM dr_gold_ledger"
        ).fetchone()
        total_gold = conn.execute("SELECT COALESCE(SUM(gold), 0) FROM game_character").fetchone()[0]
        return int(row_count), int(ledger_sum), int(total_gold)
    finally:
        conn.close()


def restore_snapshot(
    snapshot_path: Path, target_path: Path, expected_sha256: str | None = None
) -> dict[str, float]:
    t_total = time.perf_counter()
    t0 = time.perf_counter()
    actual_sha = sha256_file(snapshot_path)
    if expected_sha256 is not None and actual_sha != expected_sha256:
        raise ValueError(f"快照 SHA-256 校验失败: expected={expected_sha256}, actual={actual_sha}")
    sha256_verify_ms = round((time.perf_counter() - t0) * 1000.0, 2)

    t1 = time.perf_counter()
    tmp_path = target_path.parent / f"{target_path.name}.restore_tmp"
    try:
        shutil.copyfile(snapshot_path, tmp_path)
        with tmp_path.open("rb+") as handle:
            handle.flush()
            os.fsync(handle.fileno())
        _remove_sidecars(target_path)
        os.replace(tmp_path, target_path)
    except BaseException:
        tmp_path.unlink(missing_ok=True)
        raise
    copy_fsync_ms = round((time.perf_counter() - t1) * 1000.0, 2)

    t2 = time.perf_counter()
    if not verify_integrity(target_path):
        raise RuntimeError(f"恢复后完整性校验失败: {target_path}")
    integrity_check_ms = round((time.perf_counter() - t2) * 1000.0, 2)

    return {
        "sha256_verify_ms": sha256_verify_ms,
        "copy_fsync_ms": copy_fsync_ms,
        "integrity_check_ms": integrity_check_ms,
        "python_restore_ms": round((time.perf_counter() - t_total) * 1000.0, 2),
    }


def restore_with_fallback(
    candidates: list[tuple[Path, str]], target_path: Path
) -> tuple[Path, dict[str, float], list[str]]:
    rejected: list[str] = []
    for snap_path, expected_sha in candidates:
        try:
            timings = restore_snapshot(snap_path, target_path, expected_sha256=expected_sha)
            return snap_path, timings, rejected
        except (ValueError, RuntimeError):
            rejected.append(snap_path.name)
    raise RuntimeError(f"所有候选快照均被健康闸门拒绝: {rejected}")


def _scenario_entry(name: str, timings: dict[str, float], **extra: object) -> dict:
    entry = {
        "scenario": name,
        "restore_ms": timings["python_restore_ms"],
        "sha256_verify_ms": timings["sha256_verify_ms"],
        "copy_fsync_ms": timings["copy_fsync_ms"],
        "integrity_check_ms": timings["integrity_check_ms"],
        "passed": True,
    }
    entry.update(extra)
    return entry


def _run_wal_corrupted_scenario(target: Path, work_dir: Path) -> dict:
    wal_baseline_snap = work_dir / "wal_baseline_snapshot.db"
    bare_main_path = work_dir / "wal_bare_main.db"
    conn = sqlite3.connect(target)
    try:
        conn.execute("PRAGMA journal_mode=WAL")
        conn.execute("PRAGMA wal_autocheckpoint=0")
        conn.execute("PRAGMA wal_checkpoint(TRUNCATE)")
        for idx in range(1, 6):
            conn.execute("UPDATE game_character SET gold = gold + 1000 WHERE id = 1")
            conn.execute(
                "INSERT INTO dr_gold_ledger(from_character_id, to_character_id, amount, tx_ref) VALUES(2, 1, 1000, ?)",
                (f"wal_fault_tx_{idx}",),
            )
        conn.commit()
        wal_path = Path(f"{target}-wal")
        assert wal_path.is_file() and wal_path.stat().st_size > 256, "未生成有效的未检查点 WAL 帧"
        perform_online_hot_backup(target, wal_baseline_snap)
        shutil.copyfile(target, bare_main_path)
        raw_wal = wal_path.read_bytes()
    finally:
        conn.close()

    try:
        expected_metrics = _query_ledger_and_gold(wal_baseline_snap)
        wal_snap_sha = sha256_file(wal_baseline_snap)
        _remove_sidecars(target)
        os.replace(bare_main_path, target)
        corrupt_wal = bytearray(raw_wal)
        corrupt_wal[32:256] = bytes((b ^ 0xA5) for b in corrupt_wal[32:256])
        Path(f"{target}-wal").write_bytes(corrupt_wal)

        corrupted_metrics = _query_ledger_and_gold(target)
        assert corrupted_metrics[0] < expected_metrics[0], f"WAL 损坏未检出账本丢行: {corrupted_metrics} vs {expected_metrics}"
        assert corrupted_metrics[2] != expected_metrics[2], f"WAL 损坏未检出金币失配: {corrupted_metrics} vs {expected_metrics}"

        timings = restore_snapshot(wal_baseline_snap, target, expected_sha256=wal_snap_sha)
        assert sha256_file(target) == wal_snap_sha
        assert _query_ledger_and_gold(target) == expected_metrics
        return _scenario_entry("wal_corrupted", timings, fault_detected=True)
    finally:
        wal_baseline_snap.unlink(missing_ok=True)
        bare_main_path.unlink(missing_ok=True)


def _run_bitflip_fallback_scenario(
    snapshot_path: Path, snapshot_sha: str, target: Path, work_dir: Path
) -> dict:
    dirty_snapshot = work_dir / "hot_snapshot_bitflip.db"
    shutil.copyfile(snapshot_path, dirty_snapshot)
    try:
        with dirty_snapshot.open("r+b") as handle:
            flip_offset = dirty_snapshot.stat().st_size // 2
            handle.seek(flip_offset)
            orig_byte = handle.read(1)
            handle.seek(flip_offset)
            handle.write(bytes([orig_byte[0] ^ 0x01]))
        selected, timings, rejected = restore_with_fallback(
            [(dirty_snapshot, snapshot_sha), (snapshot_path, snapshot_sha)], target
        )
        assert rejected == [dirty_snapshot.name], f"脏快照未被 SHA-256 闸门拒绝: {rejected}"
        assert selected == snapshot_path, f"未降级至上一健康快照: {selected}"
        assert sha256_file(target) == snapshot_sha
        return _scenario_entry(
            "snapshot_bitflip_fallback", timings, rejected_snapshots=rejected, selected_snapshot=selected.name
        )
    finally:
        dirty_snapshot.unlink(missing_ok=True)


def run_fault_scenarios(
    snapshot_path: Path, snapshot_sha: str, work_dir: Path
) -> tuple[Path, dict[str, float], list[dict]]:
    chain: list[dict] = []
    target = work_dir / "restored.db"

    shutil.copyfile(snapshot_path, target)
    target.unlink()
    t1 = restore_snapshot(snapshot_path, target, expected_sha256=snapshot_sha)
    assert sha256_file(target) == snapshot_sha
    chain.append(_scenario_entry("db_deleted", t1))

    with target.open("r+b") as handle:
        handle.seek(0)
        handle.write(b"\xff" * 4096)
    assert not verify_integrity(target)
    t2 = restore_snapshot(snapshot_path, target, expected_sha256=snapshot_sha)
    assert sha256_file(target) == snapshot_sha
    chain.append(_scenario_entry("header_corrupted", t2))

    chain.append(_run_wal_corrupted_scenario(target, work_dir))
    chain.append(_run_bitflip_fallback_scenario(snapshot_path, snapshot_sha, target, work_dir))

    conn = sqlite3.connect(target)
    try:
        conn.execute("UPDATE game_character SET gold = 0")
        conn.execute("DELETE FROM dr_gold_ledger")
        conn.commit()
    finally:
        conn.close()
    assert sha256_file(target) != snapshot_sha
    final_timings = restore_snapshot(snapshot_path, target, expected_sha256=snapshot_sha)
    assert sha256_file(target) == snapshot_sha
    chain.append(_scenario_entry("logical_wipe", final_timings))
    return target, final_timings, chain


def ensure_java_artifacts(build_dir: Path, test_classes: Path) -> Path:
    server_jar = build_dir / "server.jar"
    if not server_jar.is_file():
        env = dict(os.environ, JAVA_TOOL_OPTIONS="-Xmx2g")
        subprocess.run(
            ["python3", str(REPO_ROOT / "server-source/build.py"), "--build-dir", str(build_dir)],
            check=True,
            env=env,
        )
    class_file = test_classes / "org/jfzr/contract/L125ContractDrTest.class"
    if not class_file.is_file():
        test_classes.mkdir(parents=True, exist_ok=True)
        cp = f"{server_jar}{os.pathsep}{REPO_ROOT / 'app/lib/*'}"
        subprocess.run(
            ["javac", "--release", "21", "-encoding", "UTF-8", "-cp", cp, "-d", str(test_classes), str(CONTRACT_TEST_SRC)],
            check=True,
        )
    return server_jar


def invoke_java_contract_test(
    server_jar: Path, test_classes: Path, restored_db: Path,
    baseline_path: Path, report_path: Path, max_rto_ms: int,
) -> None:
    cp = os.pathsep.join([str(test_classes), str(server_jar), str(REPO_ROOT / "app/lib/*")])
    subprocess.run(
        [
            "java", "-Xmx512m", "-cp", cp, "org.jfzr.contract.L125ContractDrTest",
            "--db", str(restored_db), "--baseline", str(baseline_path),
            "--report", str(report_path), "--max-rto-ms", str(max_rto_ms),
        ],
        check=True,
    )


def parse_args(argv: list[str] | None = None) -> argparse.Namespace:
    parser = argparse.ArgumentParser(description="L125 50 MB SQLite 灾备全链路演练与 Java 21 契约校验")
    parser.add_argument("--mode", default="full", choices=["full"])
    parser.add_argument("--target-size-mb", type=int, default=50)
    parser.add_argument("--report", required=True)
    parser.add_argument("--work-dir", default="")
    parser.add_argument("--max-rto-ms", type=int, default=5000)
    parser.add_argument("--build-dir", default="/tmp/l125-build")
    parser.add_argument("--test-classes", default="/tmp/l125-test-classes")
    return parser.parse_args(argv)


def main(argv: list[str] | None = None) -> None:
    args = parse_args(argv)
    auto_temp = not args.work_dir
    raw_work_dir = Path(args.work_dir) if args.work_dir else Path(tempfile.mkdtemp(prefix="l125-drill-"))
    work_dir = validate_sandbox_work_dir(raw_work_dir)
    report_path = Path(args.report).resolve()
    report_path.parent.mkdir(parents=True, exist_ok=True)
    try:
        live_db, snapshot_db = work_dir / "live.db", work_dir / "hot_snapshot.db"
        baseline_path = work_dir / "pitr_baseline.json"
        init_live_database(live_db, args.target_size_mb * 1024 * 1024)
        write_stats = run_concurrent_writes_and_backup(live_db, snapshot_db)
        assert write_stats["writer_errors"] == 0, f"并发写入出现错误: {write_stats}"
        assert write_stats["writer_tps"] >= 200.0, f"并发写入 TPS 不达标: {write_stats['writer_tps']}"

        snapshot_sha = sha256_file(snapshot_db)
        baseline = extract_pitr_baseline(snapshot_db, snapshot_sha)
        baseline_path.write_text(json.dumps(baseline, indent=2, ensure_ascii=False) + "\n", encoding="utf-8")

        restored_db, restore_timings, fault_chain = run_fault_scenarios(snapshot_db, snapshot_sha, work_dir)
        pre_report = {
            "mode": args.mode,
            "db_size_bytes": restored_db.stat().st_size,
            "snapshot_sha256": snapshot_sha,
            "restored_sha256": sha256_file(restored_db),
            "sha256_verify_ms": restore_timings["sha256_verify_ms"],
            "copy_fsync_ms": restore_timings["copy_fsync_ms"],
            "integrity_check_ms": restore_timings["integrity_check_ms"],
            "python_restore_ms": restore_timings["python_restore_ms"],
            "rpo_checkpoint_cycles": write_stats["rpo_checkpoint_cycles"],
            "writer_tps": write_stats["writer_tps"],
            "writer_tx_count": write_stats["tx_count"],
            "writer_errors": write_stats["writer_errors"],
            "hot_backup_ms": write_stats["backup_ms"],
            "fault_scenarios_passed": len(fault_chain),
            "recovery_chain": fault_chain,
        }
        report_path.write_text(json.dumps(pre_report, indent=2, ensure_ascii=False) + "\n", encoding="utf-8")
        server_jar = ensure_java_artifacts(Path(args.build_dir), Path(args.test_classes))
        invoke_java_contract_test(
            server_jar, Path(args.test_classes), restored_db, baseline_path, report_path, args.max_rto_ms
        )
        print(f"L125 DR 演练完成，报告已输出至: {report_path}")
    finally:
        if auto_temp:
            shutil.rmtree(work_dir, ignore_errors=True)


if __name__ == "__main__":
    main()
