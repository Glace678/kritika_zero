# 【模块职责】提供 L125 灾备演练共享真实 schema.sql 建库、沙箱护栏、健康闸门、PITR 快照降级与 Java 21 契约桥接。
# 【上游入口与下游输出】由 l125_snapshot_dr_drill.py 与 l125_dr_faults.py 复用，读取真实 schema.sql 并调用 L125ContractDrTest.java。
# 【线程模型与不变量】所有目录操作必须通过 validate_sandbox_work_dir 护栏；PITR 快照为非 WAL 自包含格式，只读验真不改快照。
# 【安全修改指南（供人类与轻量 AI 阅读）】严禁修改仓库受保护目录或降级表列契约；改动后运行 test_l125_snapshot_dr_drill.py 验证。
"""L125 灾备演练共享真实表结构、健康闸门、PITR 恢复与 Java 21 只读契约桥接模块。"""

from __future__ import annotations

from contextlib import closing
from datetime import datetime, timezone
import hashlib
import json
import os
from pathlib import Path
import shutil
import sqlite3
import subprocess
import time
from typing import Any

REPO_ROOT = Path(__file__).resolve().parents[2]
SCHEMA_SQL_PATH = REPO_ROOT / "server-source" / "src" / "main" / "resources" / "schema.sql"
CONTRACT_TEST_SRC = (
    REPO_ROOT / "server-source" / "src" / "test" / "java" / "org" / "jfzr" / "contract" / "L125ContractDrTest.java"
)
BLOCKED_REPO_DIRS = ("app", "server-source", "resource-minimal", "physics_kernel", "cross_platform_runtimes", "docs")
BUSY_TIMEOUT_MS = 15000
CORE_TABLES = ("account", "game_character", "character_inventory", "character_equipment", "dr_gold_ledger")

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
    amount INTEGER NOT NULL CHECK(amount > 0), worker_id INTEGER NOT NULL DEFAULT 0,
    tx_ref TEXT, created_at TEXT NOT NULL DEFAULT CURRENT_TIMESTAMP
);
CREATE INDEX IF NOT EXISTS idx_dr_gold_ledger_from ON dr_gold_ledger(from_character_id);
CREATE INDEX IF NOT EXISTS idx_dr_gold_ledger_to ON dr_gold_ledger(to_character_id);
"""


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


sha256_file = compute_sha256


def remove_sidecars(db_path: Path) -> None:
    for suffix in ("-wal", "-shm", "-journal"):
        sidecar = Path(f"{db_path}{suffix}")
        if sidecar.exists():
            sidecar.unlink()


def apply_real_schema(conn: sqlite3.Connection) -> None:
    if not SCHEMA_SQL_PATH.is_file():
        raise FileNotFoundError(f"未找到仓库 schema.sql: {SCHEMA_SQL_PATH}")
    conn.executescript(SCHEMA_SQL_PATH.read_text(encoding="utf-8"))
    conn.executescript(EQUIPMENT_AND_LEDGER_DDL)
    conn.execute("PRAGMA foreign_keys=ON")


def pad_track2_mail(conn: sqlite3.Connection, db_path: Path, target_size_bytes: int) -> None:
    if target_size_bytes <= 0:
        return
    payload = "L125_DR_MAIL_PAYLOAD_" + ("X" * 8192)
    milestone = 1
    while db_path.stat().st_size < target_size_bytes:
        batch = [
            (1, milestone + i, f"DR Milestone {milestone + i}", payload, 1735600000 + i, 100, "ITEM_MAIL", 1)
            for i in range(512)
        ]
        conn.execute("BEGIN IMMEDIATE")
        conn.executemany(
            "INSERT INTO track2_mail(owner, milestone, title, message, sent_at, gold, item, quantity) VALUES(?,?,?,?,?,?,?,?)",
            batch,
        )
        conn.execute("COMMIT")
        milestone += 512
        conn.execute("PRAGMA wal_checkpoint(PASSIVE)")


def _connect_ro(db_path: Path, immutable: bool) -> sqlite3.Connection:
    suffix = "?mode=ro&immutable=1" if immutable else "?mode=ro"
    conn = sqlite3.connect(db_path.resolve().as_uri() + suffix, uri=True)
    conn.execute("PRAGMA query_only=ON")
    return conn


def collect_db_metrics(conn: sqlite3.Connection) -> dict[str, Any]:
    counts = {t: int(conn.execute(f"SELECT COUNT(*) FROM {t}").fetchone()[0]) for t in CORE_TABLES}
    char_gold = conn.execute("SELECT COALESCE(SUM(gold), 0) FROM game_character").fetchone()[0]
    ledger_sum = conn.execute("SELECT COALESCE(SUM(amount), 0) FROM dr_gold_ledger").fetchone()[0]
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
        "healthy": healthy, "reason": reason,
        "integrity_check": extra.get("integrity_check", "error"),
        "foreign_key_violations": extra.get("foreign_key_violations", []),
        "missing_tables": extra.get("missing_tables", []),
        "metrics": extra.get("metrics"),
    }
    if "detail" in extra:
        result["detail"] = extra["detail"]
    return result


def _inspect_open_db(conn: sqlite3.Connection, expected_baseline: dict[str, Any] | None) -> dict[str, Any]:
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
        return _health_result(False, "FOREIGN_KEY_VIOLATION", integrity_check=ic_text, foreign_key_violations=[list(r) for r in fk_rows])
    metrics = collect_db_metrics(conn)
    mismatches = _check_baseline(metrics, expected_baseline) if expected_baseline else []
    if mismatches:
        return _health_result(False, "BASELINE_INVARIANT_MISMATCH", integrity_check=ic_text, metrics=metrics, detail=mismatches)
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


def _load_manifest(snapshot_dir: Path) -> list[dict[str, Any]]:
    manifest_path = snapshot_dir / "manifest.json"
    return json.loads(manifest_path.read_text(encoding="utf-8")) if manifest_path.is_file() else []


def _save_manifest(snapshot_dir: Path, entries: list[dict[str, Any]]) -> None:
    tmp_path = snapshot_dir / "manifest.json.tmp"
    tmp_path.write_text(json.dumps(entries, indent=2, ensure_ascii=False), encoding="utf-8")
    os.replace(tmp_path, snapshot_dir / "manifest.json")


def register_pitr_snapshot(snap_path: Path, snapshot_dir: Path, pitr_id: str) -> dict[str, Any]:
    health = validate_db_health(snap_path, immutable=True)
    if not health["healthy"]:
        raise RuntimeError(f"Snapshot {pitr_id} failed pre-seal health check: {health['reason']}")
    entry = {
        "pitr_id": pitr_id, "filename": snap_path.name, "sha256": compute_sha256(snap_path),
        "size_bytes": snap_path.stat().st_size, "created_at": datetime.now(timezone.utc).isoformat(),
        "baseline": health["metrics"],
    }
    entries = _load_manifest(snapshot_dir)
    entries.append(entry)
    _save_manifest(snapshot_dir, entries)
    return entry


def create_pitr_snapshot(db_path: Path, snapshot_dir: Path, pitr_id: str) -> dict[str, Any]:
    snapshot_dir.mkdir(parents=True, exist_ok=True)
    snap_path = snapshot_dir / f"{pitr_id}.sqlite"
    if snap_path.exists():
        snap_path.unlink()
    remove_sidecars(snap_path)
    src = sqlite3.connect(str(db_path), timeout=BUSY_TIMEOUT_MS / 1000.0)
    dst = sqlite3.connect(str(snap_path), timeout=BUSY_TIMEOUT_MS / 1000.0)
    try:
        src.execute(f"PRAGMA busy_timeout={BUSY_TIMEOUT_MS}")
        src.backup(dst, pages=-1)
        dst.execute("PRAGMA journal_mode=DELETE")
        dst.commit()
    finally:
        dst.close()
        src.close()
    remove_sidecars(snap_path)
    return register_pitr_snapshot(snap_path, snapshot_dir, pitr_id)


def verify_snapshot_gate(entry: dict[str, Any], snapshot_dir: Path) -> dict[str, Any]:
    snap_path = snapshot_dir / entry["filename"]
    if not snap_path.is_file():
        return {"passed": False, "reason": "SNAPSHOT_FILE_MISSING", "pitr_id": entry["pitr_id"]}
    actual_sha = compute_sha256(snap_path)
    if actual_sha != entry["sha256"]:
        return {
            "passed": False, "reason": "REJECTED_SHA256_MISMATCH", "pitr_id": entry["pitr_id"],
            "expected_sha256": entry["sha256"], "actual_sha256": actual_sha,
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


def _atomic_install(src_snapshot: Path, target_db: Path) -> float:
    remove_sidecars(target_db)
    started = time.perf_counter()
    tmp_dest = target_db.with_suffix(target_db.suffix + ".restore_tmp")
    shutil.copyfile(src_snapshot, tmp_dest)
    with tmp_dest.open("rb+") as handle:
        handle.flush()
        os.fsync(handle.fileno())
    os.replace(tmp_dest, target_db)
    return round((time.perf_counter() - started) * 1000.0, 2)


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
        restore_ms = _atomic_install(snapshot_dir / entry["filename"], db_path)
        post_health = validate_db_health(db_path, expected_baseline=entry["baseline"])
        if not post_health["healthy"]:
            raise RuntimeError(f"Post-restore verification failed: {post_health['reason']}")
        return {
            "restored": True, "selected_snapshot": entry["pitr_id"], "rejected_snapshots": rejected,
            "restored_sha256": compute_sha256(db_path), "restored_db_path": str(db_path),
            "restore_ms": restore_ms, "post_restore_health": post_health,
        }
    raise RuntimeError(f"All candidate snapshots rejected: {[r['pitr_id'] for r in rejected]}")


def _load_character_baseline(conn: sqlite3.Connection, ch: sqlite3.Row) -> dict[str, Any]:
    inv = [
        {
            "slot_index": int(it["slot_index"]), "slot_key": int(it["slot_key"]),
            "item_serial": int(it["item_serial"]), "item_serial_hi": int(it["item_serial_hi"]),
            "item_id": it["item_id"], "item_row_id": int(it["item_row_id"]), "grade": it["grade"],
            "durability": float(it["durability"]), "stack_count": int(it["stack_count"]), "equipped": bool(it["equipped"]),
        }
        for it in conn.execute(
            "SELECT slot_index, slot_key, item_serial, item_serial_hi, item_id, item_row_id, "
            "grade, durability, stack_count, equipped FROM character_inventory WHERE character_id = ? ORDER BY slot_index",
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
        "login": ch["login"], "name": ch["name"], "slot_index": int(ch["slot_index"]),
        "class_id": int(ch["class_id"]), "level": int(ch["level"]), "exp": int(ch["exp"]),
        "gold": int(ch["gold"]), "dia": int(ch["dia"]), "inventory": inv, "equip_ids": equips,
    }


def extract_pitr_baseline(snapshot_path: Path, snapshot_sha: str | None = None) -> dict[str, Any]:
    actual_sha = snapshot_sha or compute_sha256(snapshot_path)
    with closing(sqlite3.connect(f"{snapshot_path.resolve().as_uri()}?mode=ro", uri=True)) as conn:
        conn.row_factory = sqlite3.Row
        accounts = [
            {"login": r["login"], "publisher": r["publisher"], "banned": bool(r["banned"]), "cash_point": int(r["cash_point"])}
            for r in conn.execute("SELECT login, publisher, banned, cash_point FROM account ORDER BY id")
        ]
        char_rows = conn.execute(
            "SELECT ch.id, a.login, ch.name, ch.slot_index, ch.class_id, ch.level, ch.exp, ch.gold, ch.dia "
            "FROM game_character ch JOIN account a ON a.id = ch.account_id ORDER BY ch.id"
        ).fetchall()
        characters = [_load_character_baseline(conn, ch) for ch in char_rows]
        row_count, total_amount = conn.execute("SELECT COUNT(*), COALESCE(SUM(amount), 0) FROM dr_gold_ledger").fetchone()
    return {
        "snapshot_sha256": actual_sha, "restored_sha256": actual_sha,
        "accounts": accounts, "characters": characters,
        "ledger": {"row_count": int(row_count), "total_amount": int(total_amount)},
    }


def ensure_java_artifacts(build_dir: Path, test_classes: Path) -> Path:
    server_jar = build_dir / "server.jar"
    if not server_jar.is_file():
        env = dict(os.environ, JAVA_TOOL_OPTIONS="-Xmx2g")
        subprocess.run(["python3", str(REPO_ROOT / "server-source" / "build.py"), "--build-dir", str(build_dir)], check=True, env=env)
    class_file = test_classes / "org" / "jfzr" / "contract" / "L125ContractDrTest.class"
    if not class_file.is_file() or CONTRACT_TEST_SRC.stat().st_mtime > class_file.stat().st_mtime:
        test_classes.mkdir(parents=True, exist_ok=True)
        cp = f"{server_jar}{os.pathsep}{REPO_ROOT / 'app' / 'lib' / '*'}"
        subprocess.run(["javac", "--release", "21", "-encoding", "UTF-8", "-cp", cp, "-d", str(test_classes), str(CONTRACT_TEST_SRC)], check=True)
    return server_jar


def invoke_java_contract_test(
    server_jar: Path, test_classes: Path, restored_db: Path,
    baseline_path: Path, report_path: Path, max_rto_ms: int,
) -> None:
    cp = os.pathsep.join([str(test_classes), str(server_jar), str(REPO_ROOT / "app" / "lib" / "*")])
    subprocess.run(
        [
            "java", "-Xmx512m", "-cp", cp, "org.jfzr.contract.L125ContractDrTest",
            "--db", str(restored_db), "--baseline", str(baseline_path),
            "--report", str(report_path), "--max-rto-ms", str(max_rto_ms),
        ],
        check=True,
    )
