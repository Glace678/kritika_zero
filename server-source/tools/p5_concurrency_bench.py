"""Phase 5 S02 High-Concurrency Virtual Session Benchmark (50-100 sessions).

Builds an isolated < 15 MiB lightweight SQLite database from schema + read-only seed rows
(never copying the 866 MiB runtime jfzr.db), launches the server JVM under -Xmx768m with
HotSpot unified GC logging, drives 50 and 100 concurrent virtual sessions across real TCP/Sbox
login handshakes, heartbeats, attribute recalculations (role select + equip/unequip), status
queries, and mixed SQLite WAL read/write transactions, verifies 0 SQLITE_BUSY / 0 uncaught
exceptions / 0 residual sessions on disconnect, and deterministically unlinks all temp files.
"""
from __future__ import annotations

import argparse
import concurrent.futures
from contextlib import ExitStack, closing
import hashlib
import json
import math
import os
from pathlib import Path
import random
import re
import shutil
import socket
import sqlite3
import struct
import subprocess
import sys
import tempfile
import threading
import time
import zipfile

TOOLS_DIR = Path(__file__).resolve().parent
SERVER_SOURCE = TOOLS_DIR.parent
REPO_ROOT = SERVER_SOURCE.parent

T73 = tuple(((73 * b) ^ 21) for b in range(256))


def unlink_tree(root: Path) -> None:
    """Deterministically remove files and directories using pathlib unlink/rmdir only."""
    if root is None or not root.exists():
        return
    entries = sorted(root.rglob("*"), key=lambda p: len(p.parts), reverse=True)
    for p in entries:
        try:
            if p.is_file() or p.is_symlink():
                p.unlink()
            elif p.is_dir():
                p.rmdir()
        except FileNotFoundError:
            pass
    try:
        if root.exists():
            root.rmdir()
    except OSError:
        pass


def unlink_sqlite_family(db_file: Path) -> None:
    if db_file is None:
        return
    for suffix in ("", "-wal", "-shm", "-journal"):
        candidate = Path(str(db_file) + suffix)
        try:
            if candidate.exists() or candidate.is_symlink():
                candidate.unlink()
        except FileNotFoundError:
            pass


def find_java() -> str:
    jdk = os.environ.get("JAVA_HOME")
    if jdk:
        exe = Path(jdk) / "bin" / ("java.exe" if os.name == "nt" else "java")
        if exe.is_file():
            return str(exe)
    found = shutil.which("java")
    if found:
        return found
    for candidate in ("/var/tmp/kritika_work/jdk25/jdk4py/java-runtime/bin/java", "/usr/bin/java"):
        if Path(candidate).is_file():
            return candidate
    raise SystemExit("Java 21+ runtime required (set JAVA_HOME)")


def item_hash(text: str) -> int:
    h = 0
    for ch in text:
        if ord(ch) == 0:
            break
        h = (h * 65599 + ord(ch)) & 0xFFFFFFFF
    return h


def build_start_stage(stage_id: str, difficulty: int = 1, first_entry: bool = True) -> bytes:
    return (
        struct.pack("<IIB", item_hash(stage_id), difficulty, 1 if first_entry else 0)
        + wstr("")
        + struct.pack("<BBBBII", 0, 0, 0, 0, 0, 0)
    )


def op_hash16(text: str) -> int:
    h = 0
    for ch in text:
        h = ((ord(ch) % 31) + h * 31) % 64000000
    return h & 0xFFFF


def wstr(text: str) -> bytes:
    raw = text.encode("utf-16le") + b"\x00\x00"
    return struct.pack("<H", len(raw) // 2) + raw


def read_wstr(buf: bytes, off: int = 0) -> tuple[str, int]:
    n = struct.unpack_from("<H", buf, off)[0]
    raw = buf[off + 2 : off + 2 + n * 2]
    if len(raw) != n * 2 or n < 1 or raw[-2:] != b"\x00\x00":
        raise AssertionError(f"Invalid wstr at off={off} n={n} len={len(buf)}")
    return raw[:-2].decode("utf-16le"), off + 2 + n * 2


def narrow(text: str) -> bytes:
    raw = text.encode("latin1") + b"\x00"
    return struct.pack("<H", len(raw)) + raw


class FastSboxCipher:
    """Block-accelerated Sbox stream cipher bit-identical to native Kritika NetStream cipher."""

    def __init__(self, rows: tuple[bytes, ...], key: int):
        self.rows = rows
        self.counter = key & 0xFFFFFFFF

    def apply(self, frame: bytes) -> bytes:
        n = len(frame)
        if n <= 4:
            return frame
        out = bytearray(frame)
        rows = self.rows
        t73 = T73
        c = self.counter
        pos = 4
        while pos < n:
            lo = c & 0xFF
            hi_sum = (4 + t73[(c >> 8) & 0xFF] + t73[(c >> 16) & 0xFF] + t73[(c >> 24) & 0xFF]) & 0xFF
            chunk_end = min(n, pos + (256 - lo))
            step = lo
            for idx in range(pos, chunk_end):
                out[idx] = rows[(hi_sum + step) & 0xFF][out[idx]]
                step += 1
            consumed = chunk_end - pos
            c = (c + consumed) & 0xFFFFFFFF
            pos = chunk_end
        self.counter = c
        return bytes(out)


def prepare_cipher_rows(table: bytes) -> tuple[bytes, ...]:
    if len(table) != 65536:
        raise ValueError(f"Expected 65536-byte sbox table, got {len(table)}")
    return tuple(table[r * 256 : (r + 1) * 256] for r in range(256))


def verify_fast_cipher(table: bytes) -> None:
    rows = prepare_cipher_rows(table)
    key = 0xF8F2F2F8
    fast = FastSboxCipher(rows, key)
    rng = random.Random(20261209)
    sample = bytes(rng.getrandbits(8) for _ in range(1024))
    got = fast.apply(sample)
    ref = bytearray(sample)
    c = key
    for i in range(4, len(ref)):
        row = (
            c
            + 4
            + ((73 * ((c >> 8) & 255)) ^ 21)
            + ((73 * ((c >> 16) & 255)) ^ 21)
            + ((73 * ((c >> 24) & 255)) ^ 21)
        ) & 255
        ref[i] = table[(row << 8) + ref[i]]
        c = (c + 1) & 0xFFFFFFFF
    if got != bytes(ref):
        raise AssertionError("FastSboxCipher diverged from reference Sbox cipher")


class BenchPeer:
    def __init__(self, port: int, enc_rows: tuple[bytes, ...], dec_rows: tuple[bytes, ...], stage: int | None = None):
        self.sock = socket.create_connection(("127.0.0.1", port), timeout=20)
        self.sock.setsockopt(socket.IPPROTO_TCP, socket.TCP_NODELAY, 1)
        self.sock.settimeout(20)
        self.enc: FastSboxCipher | None = None
        self.dec: FastSboxCipher | None = None
        self.seq = 1
        self.rx_packets = 0
        self.tx_packets = 0
        if stage is not None:
            op, body = self.read_frame(timeout=20)
            if op != 0x945D or len(body) != 24:
                raise AssertionError(f"Unexpected handshake frame op=0x{op:04X} len={len(body)}")
            gst, enc_key, dec_key = struct.unpack_from("<III", body, 0)
            if gst != stage:
                raise AssertionError(f"Expected GST={stage}, got {gst}")
            self.enc = FastSboxCipher(enc_rows, dec_key)
            self.dec = FastSboxCipher(dec_rows, enc_key)

    def _recv_exact(self, n: int) -> bytes:
        buf = bytearray()
        while len(buf) < n:
            chunk = self.sock.recv(n - len(buf))
            if not chunk:
                raise EOFError("Server closed connection unexpectedly")
            buf.extend(chunk)
        return bytes(buf)

    def read_frame(self, timeout: float = 25.0) -> tuple[int, bytes]:
        self.sock.settimeout(timeout)
        hdr = self._recv_exact(4)
        size, stream = struct.unpack("<HH", hdr)
        if not (6 <= size <= 65535 and stream in (21984, 29662, 64682)):
            raise AssertionError(f"Invalid wire header size={size} stream={stream}")
        raw = hdr + self._recv_exact(size - 4)
        if self.dec is not None:
            raw = self.dec.apply(raw)
        self.rx_packets += 1
        return struct.unpack_from("<H", raw, 4)[0], raw[6:]

    def send_frame(self, opcode: int, body: bytes = b"", *, with_trailer: bool = True, stream: int = 21984) -> None:
        if with_trailer:
            body = body + bytes([self.seq & 0xFF, 0xAA, 0x55])
            self.seq += 1
        raw = struct.pack("<HHH", len(body) + 6, stream, opcode) + body
        if self.enc is not None:
            raw = self.enc.apply(raw)
        self.sock.sendall(raw)
        self.tx_packets += 1

    def send_heartbeat(self) -> None:
        self.send_frame(0x0237, b"", with_trailer=False, stream=29662)

    def wait_until(self, expected_opcode: int, timeout: float = 35.0) -> tuple[bytes, list[tuple[int, bytes]]]:
        frames: list[tuple[int, bytes]] = []
        deadline = time.monotonic() + timeout
        while True:
            remaining = deadline - time.monotonic()
            if remaining <= 0:
                recent = [hex(o) for o, _ in frames[-15:]]
                raise TimeoutError(f"Timeout waiting for 0x{expected_opcode:04X}; recent={recent}")
            op, body = self.read_frame(timeout=max(0.2, remaining))
            frames.append((op, body))
            if op == expected_opcode:
                return body, frames

    def close(self) -> None:
        try:
            self.sock.close()
        except Exception:
            pass


def build_create_player_payload(name: str, gender_wire: int = 1, class_type: int = 27) -> bytes:
    slots = ["HEAD", "UPPER", "LOWER", "HAND", "FOOT", "FACE", "EYE"]
    out = bytearray()
    out.extend(wstr(name))
    out.extend(struct.pack("<II", gender_wire, class_type))
    out.extend(
        struct.pack(
            "<HHHHI",
            op_hash16("CustomizingData"),
            op_hash16("Apple::CustomizingData"),
            op_hash16("CustomizingPartDatas"),
            14652,
            len(slots),
        )
    )
    for i, slot in enumerate(slots):
        out.extend(struct.pack("<HH", op_hash16(f"item_{i}"), op_hash16("Apple::CustomizingData::CustomizingPartData")))
        out.extend(wstr(slot))
        out.extend(b"\x00\x00\x00")
    out.extend(struct.pack("<I", 0))
    return bytes(out)


def collect_referenced_tables() -> set[str]:
    src = SERVER_SOURCE / "src/main/java"
    res = SERVER_SOURCE / "src/main/resources"
    excluded = {"SdbImporter.java", "RelationBuilder.java", "LocalizeImporter.java"}
    chunks = [
        p.read_text(encoding="utf-8", errors="replace")
        for p in [*src.rglob("*.java"), *res.rglob("*.sql")]
        if p.name not in excluded
    ]
    return set(re.findall(r"[A-Za-z_][A-Za-z0-9_]*", "\n".join(chunks)))


def build_lightweight_bench_db(source_ro_db: Path, target_db: Path) -> float:
    """Create a < 15 MiB SQLite database from schema + minimal static rows via ?mode=ro."""
    if not source_ro_db.is_file():
        raise FileNotFoundError(f"Source read-only DB not found: {source_ro_db}")
    referenced = collect_referenced_tables()
    ro_uri = source_ro_db.resolve().as_uri() + "?mode=ro"

    empty_prefixes = (
        "account", "game_character", "character_", "observed_frame",
        "stage_settlement_run", "stage_settlement_reward", "stage_settlement_receipt",
        "solo_run_", "solo_clear_", "solo_revive_", "solo_enhance_",
        "track2_", "monster_ground_", "monster_loot_death", "monster_exp_death",
        "dye_point_purchase", "p3_worn", "p3_dye", "p3_status_revision",
        "p3_guild_xp", "p3_guild_attendance", "p4_", "game_guild", "guild_member",
        "guild_application", "guild_invitation", "cash_purchase", "cash_point_reset",
    )
    skip_bulk = {
        "consumable_package_definition", "monster_loot_rule", "ItemInfo",
        "consumable_item_definition", "State", "stage_settlement_rule",
        "ActionInfo", "locale_text", "monster_loot_npc_definition",
        "item_detail", "quest_rule_definition", "ItemGrade", "cash_product",
        "Quest", "monster_loot_category", "Projectile", "PopInfo",
        "CashOptionTable", "Status", "quest_title_definition", "ItemDropRule",
        "Npc", "EventOptionInfo", "Sector", "monster_loot_npc", "SellItem",
        "Buff", "ItemPackageInfo", "WarpGate", "monster_loot_npc_retired",
        "DailyTodoInfo", "CategoryDropInfo",
    }

    with closing(sqlite3.connect(target_db.resolve().as_uri(), uri=True)) as dst:
        dst.execute("PRAGMA page_size=1024")
        dst.execute("PRAGMA journal_mode=OFF")
        dst.execute("PRAGMA synchronous=OFF")
        dst.execute(f"ATTACH DATABASE '{ro_uri}' AS src")

        tables = dst.execute(
            "SELECT name, sql FROM src.sqlite_master WHERE type='table' AND name NOT LIKE 'sqlite_%' AND sql IS NOT NULL"
        ).fetchall()

        dst.execute("BEGIN")
        created: set[str] = set()
        for name, ddl in tables:
            if name not in referenced:
                continue
            dst.execute(ddl)
            created.add(name)
            static_keep = {"character_exp_curve", "character_status_def", "character_template"}
            if (name.startswith(empty_prefixes) and name not in static_keep) or name in skip_bulk:
                continue
            dst.execute(f'INSERT INTO main."{name}" SELECT * FROM src."{name}"')

        dst.execute("""
            INSERT INTO main."locale_text"
            SELECT * FROM src."locale_text"
            WHERE key LIKE 'Ui.NoticeGuild.%'
               OR key LIKE 'UiAs.Enum.QuestCategory.%'
               OR key LIKE 'UiAs.Enum.StatusType.%'
        """)
        dst.execute("""
            INSERT INTO main."ItemInfo"
            SELECT * FROM src."ItemInfo"
            WHERE Id IN (SELECT item_id FROM src.class_default_equipment)
               OR Id IN ('Event_Bind_EnhanceStone')
               OR row_id IN (
                   SELECT row_id FROM src."ItemInfo"
                   WHERE EquipInfo_EquipPart IS NOT NULL AND CAST(COALESCE(ItemLevel,'1') AS INTEGER) <= 10
                   LIMIT 40
               )
        """)
        dst.execute("""
            INSERT INTO main."item_detail"
            SELECT * FROM src."item_detail"
            WHERE item_def_id IN (SELECT Id FROM main."ItemInfo")
        """)
        dst.execute("""
            INSERT INTO main."Sector"
            SELECT * FROM src."Sector"
            WHERE _parent_row_id IN (
                SELECT CAST(row_id AS TEXT) FROM src."StageInfo"
                WHERE Id IN ('Ep01Stage01', 'Ep01Stage02', 'Ep01Village01')
            )
        """)
        dst.execute("""
            INSERT INTO main."WarpGate"
            SELECT * FROM src."WarpGate"
            WHERE _parent_row_id IN (SELECT CAST(row_id AS TEXT) FROM main."Sector")
        """)
        dst.execute("""
            INSERT INTO main."PopInfo"
            SELECT * FROM src."PopInfo"
            WHERE _parent_type='Apple::Sdb::Sector'
              AND _parent_row_id IN (SELECT CAST(row_id AS TEXT) FROM main."Sector")
        """)
        dst.execute("""
            INSERT INTO main."Npc"
            SELECT * FROM src."Npc"
            WHERE Id IN (SELECT NpcId FROM main."PopInfo" WHERE NpcId IS NOT NULL)
               OR row_id <= 40
        """)
        dst.execute("""
            INSERT INTO main."Quest"
            SELECT * FROM src."Quest"
            WHERE Id IN (SELECT DefaultQuest FROM src."ClassInfo" WHERE DefaultQuest IS NOT NULL)
               OR row_id <= 60
        """)
        dst.execute("""
            INSERT INTO main."quest_rule_definition"
            SELECT * FROM src."quest_rule_definition"
            WHERE quest_id IN (SELECT Id FROM main."Quest")
        """)
        dst.execute("""
            INSERT INTO main."quest_title_definition"
            SELECT * FROM src."quest_title_definition"
            LIMIT 20
        """)

        idxs = dst.execute(
            "SELECT name, tbl_name, sql FROM src.sqlite_master WHERE type='index' AND sql IS NOT NULL"
        ).fetchall()
        indexed_large = {"ItemInfo", "item_detail", "Sector", "PopInfo", "Npc", "Quest", "locale_text"}
        for _, tbl_name, idx_sql in idxs:
            if tbl_name in created and (tbl_name not in skip_bulk or tbl_name in indexed_large):
                try:
                    dst.execute(idx_sql)
                except Exception:
                    pass

        dst.execute("UPDATE main.guild_rule SET value='3' WHERE key='novice_join_level'")
        dst.commit()
        dst.execute("DETACH DATABASE src")

    size_mib = target_db.stat().st_size / (1024 * 1024)
    if size_mib >= 15.0:
        raise AssertionError(f"Lightweight temp DB exceeded 15 MiB redline: {size_mib:.2f} MiB")
    return size_mib


def send_control(ctrl_path: Path, verb: str) -> bool:
    if not ctrl_path.is_file():
        return False
    try:
        st = json.loads(ctrl_path.read_text(encoding="utf-8"))
        with socket.create_connection(("127.0.0.1", int(st["port"])), timeout=2.0) as s:
            s.settimeout(3.0)
            s.sendall(f"{verb} {st['token']}\n".encode("ascii"))
            reply = s.recv(128).decode("ascii", errors="replace").strip()
            return reply == f"OK {st['pid']}"
    except Exception:
        return False


def read_proc_rss_kib(pid: int) -> tuple[int, int]:
    status_file = Path("/proc") / str(pid) / "status"
    rss = 0
    hwm = 0
    if status_file.is_file():
        try:
            for line in status_file.read_text(encoding="utf-8", errors="replace").splitlines():
                if line.startswith("VmRSS:"):
                    rss = int(line.split()[1])
                elif line.startswith("VmHWM:"):
                    hwm = int(line.split()[1])
        except OSError:
            pass
        return rss, hwm
    if os.name == "nt":
        try:
            import ctypes
            from ctypes import wintypes

            class PROCESS_MEMORY_COUNTERS(ctypes.Structure):
                _fields_ = [
                    ("cb", wintypes.DWORD),
                    ("PageFaultCount", wintypes.DWORD),
                    ("PeakWorkingSetSize", ctypes.c_size_t),
                    ("WorkingSetSize", ctypes.c_size_t),
                    ("QuotaPeakPagedPoolUsage", ctypes.c_size_t),
                    ("QuotaPagedPoolUsage", ctypes.c_size_t),
                    ("QuotaPeakNonPagedPoolUsage", ctypes.c_size_t),
                    ("QuotaNonPagedPoolUsage", ctypes.c_size_t),
                    ("PagefileUsage", ctypes.c_size_t),
                    ("PeakPagefileUsage", ctypes.c_size_t),
                ]

            PROCESS_QUERY_LIMITED_INFORMATION = 0x1000
            handle = ctypes.windll.kernel32.OpenProcess(PROCESS_QUERY_LIMITED_INFORMATION, False, int(pid))
            if handle:
                try:
                    counters = PROCESS_MEMORY_COUNTERS()
                    counters.cb = ctypes.sizeof(PROCESS_MEMORY_COUNTERS)
                    if ctypes.windll.psapi.GetProcessMemoryInfo(handle, ctypes.byref(counters), counters.cb):
                        rss = int(counters.WorkingSetSize // 1024)
                        hwm = int(counters.PeakWorkingSetSize // 1024)
                finally:
                    ctypes.windll.kernel32.CloseHandle(handle)
        except Exception:
            pass
    return rss, hwm


def parse_gc_log(gc_log_path: Path) -> dict[str, float | int]:
    if not gc_log_path.is_file():
        return {"gc_pause_count": 0, "gc_full_count": 0, "gc_pause_total_ms": 0.0, "gc_pause_max_ms": 0.0}
    pause_re = re.compile(
        r"\[gc\s*\]\s+GC\(\d+\)\s+Pause\s+(.+?)\s+(?:\d+[BKMG]->\d+[BKMG]\(\d+[BKMG]\)\s+)?([0-9]+(?:\.[0-9]+)?)ms\s*$"
    )
    pauses: list[float] = []
    full_count = 0
    for line in gc_log_path.read_text(encoding="utf-8", errors="replace").splitlines():
        m = pause_re.search(line)
        if m:
            kind = m.group(1).strip()
            ms = float(m.group(2))
            pauses.append(ms)
            if "Full" in kind:
                full_count += 1
    return {
        "gc_pause_count": len(pauses),
        "gc_full_count": full_count,
        "gc_pause_total_ms": round(sum(pauses), 3),
        "gc_pause_max_ms": round(max(pauses), 3) if pauses else 0.0,
    }


def percentiles(samples: list[float]) -> dict[str, float | int]:
    if not samples:
        return {"n": 0, "p50_ms": 0.0, "p95_ms": 0.0, "p99_ms": 0.0, "mean_ms": 0.0}
    ordered = sorted(samples)
    n = len(ordered)
    return {
        "n": n,
        "p50_ms": round(ordered[max(0, math.ceil(0.50 * n) - 1)], 3),
        "p95_ms": round(ordered[max(0, math.ceil(0.95 * n) - 1)], 3),
        "p99_ms": round(ordered[max(0, math.ceil(0.99 * n) - 1)], 3),
        "mean_ms": round(sum(ordered) / n, 3),
    }


def role_cn_name(idx: int) -> str:
    digits = "甲乙丙丁戊己庚辛壬癸"
    return "压测" + "".join(digits[int(ch)] for ch in f"{idx:03d}")


def select_end_opcode() -> int:
    sched = SERVER_SOURCE / "src/main/resources/server_frame_schedule.tsv"
    for line in sched.read_text(encoding="utf-8").splitlines():
        if line.startswith("147\t"):
            return int(line.split("\t")[1])
    raise AssertionError("Schedule #147 missing from server_frame_schedule.tsv")


def run_single_benchmark(
    label: str,
    jar_path: Path,
    source_db: Path,
    resource_root: Path,
    concurrency: int,
    rounds: int,
) -> dict:
    work_dir = Path(tempfile.mkdtemp(prefix=f"s02_p5_{label}_t{concurrency}_"))
    db_file = work_dir / "bench_temp.db"
    ctrl_file = work_dir / "run" / "control.json"
    log_dir = work_dir / "logs"
    gc_log = log_dir / "gc.log"
    console_log = log_dir / "console.log"
    proc: subprocess.Popen | None = None
    console_fh = None

    try:
        log_dir.mkdir(parents=True, exist_ok=True)
        ctrl_file.parent.mkdir(parents=True, exist_ok=True)
        initial_db_mib = build_lightweight_bench_db(source_db, db_file)

        with ExitStack() as stack:
            socks = [stack.enter_context(socket.socket()) for _ in range(3)]
            for s in socks:
                s.bind(("127.0.0.1", 0))
            ws_port, gw_port, game_port = (s.getsockname()[1] for s in socks)

        base_cfg = (REPO_ROOT / "config.properties").read_text(encoding="utf-8")
        overrides = {
            "port.worldstatus": str(ws_port),
            "port.gateway": str(gw_port),
            "port.game": str(game_port),
            "bind.address": "127.0.0.1",
            "gateway.advertise.host": "127.0.0.1",
            "db.path": db_file.as_posix(),
            "resource.root": resource_root.as_posix(),
        }
        cfg_path = work_dir / "bench.properties"
        cfg_path.write_text(
            base_cfg + "\n" + "\n".join(f"{k}={v}" for k, v in overrides.items()) + "\n",
            encoding="utf-8",
        )

        with zipfile.ZipFile(jar_path) as zf:
            enc_raw = zf.read("sbox_encode.bin")
            dec_raw = zf.read("sbox_decode.bin")
        verify_fast_cipher(enc_raw)
        enc_rows = prepare_cipher_rows(enc_raw)
        dec_rows = prepare_cipher_rows(dec_raw)
        end_select_op = select_end_opcode()

        cp = os.pathsep.join([str(jar_path), *[str(p) for p in sorted((REPO_ROOT / "app/lib").glob("*.jar"))]])
        env = dict(os.environ)
        tool_opts = ["--enable-native-access=ALL-UNNAMED"]
        if sys.platform.startswith("linux") and Path("/usr/lib/x86_64-linux-gnu/jni/libsqlitejdbc.so").is_file():
            tool_opts = [
                "-Djava.library.path=/usr/lib/x86_64-linux-gnu/jni",
                "-Dorg.sqlite.lib.path=/usr/lib/x86_64-linux-gnu/jni",
                "-Dorg.sqlite.lib.name=libsqlitejdbc.so",
                *tool_opts,
            ]
        env["JAVA_TOOL_OPTIONS"] = " ".join(tool_opts)

        console_fh = console_log.open("wb")
        t_boot0 = time.perf_counter()
        proc = subprocess.Popen(
            [
                find_java(),
                "-Xms256m",
                "-Xmx768m",
                f"-Xlog:gc*:file={gc_log.as_posix()}:time,uptime,level,tags",
                "-Dfile.encoding=UTF-8",
                f"-Djfzr.config={cfg_path}",
                f"-Djfzr.log.dir={log_dir}",
                f"-Djfzr.control.file={ctrl_file}",
                "-cp",
                cp,
                "org.jfzr.Bootstrap",
            ],
            cwd=str(work_dir),
            env=env,
            stdout=console_fh,
            stderr=subprocess.STDOUT,
        )

        while not send_control(ctrl_file, "PING"):
            if proc.poll() is not None:
                raise RuntimeError(f"Server JVM exited prematurely with code {proc.returncode}")
            if time.perf_counter() - t_boot0 > 90:
                raise TimeoutError("Server JVM startup timed out")
            time.sleep(0.05)
        startup_ms = (time.perf_counter() - t_boot0) * 1000.0

        stop_sampler = threading.Event()
        peak_rss_kib = 0
        peak_db_bytes = 0

        def sample_loop() -> None:
            nonlocal peak_rss_kib, peak_db_bytes
            while not stop_sampler.is_set():
                if proc.poll() is not None:
                    break
                rss, hwm = read_proc_rss_kib(proc.pid)
                peak_rss_kib = max(peak_rss_kib, rss, hwm)
                cur_db = sum(
                    p.stat().st_size
                    for suffix in ("", "-wal", "-shm")
                    if (p := Path(str(db_file) + suffix)).is_file()
                )
                peak_db_bytes = max(peak_db_bytes, cur_db)
                time.sleep(0.025)

        sampler_thread = threading.Thread(target=sample_loop, daemon=True)
        sampler_thread.start()

        equip_wire = wstr("BASIC") + struct.pack("<H", 0) + wstr("EQUIPMENT_TAB") + struct.pack("<H", 0)
        start_barrier = threading.Barrier(concurrency, timeout=90)

        def virtual_session(sid: int) -> dict:
            acct = f"p5_s02_{concurrency}_{sid:03d}"
            rname = role_cn_name(sid)
            lat = {
                "login_handshake": [],
                "create_role": [],
                "select_role_status": [],
                "status_query": [],
                "equip_recalc": [],
                "heartbeat": [],
            }
            pkt_total = 0
            req_total = 0
            game: BenchPeer | None = None

            start_barrier.wait()
            try:
                t0 = time.perf_counter_ns()
                ws = BenchPeer(ws_port, enc_rows, dec_rows, stage=None)
                try:
                    op, _ = ws.read_frame(timeout=20)
                    if op != 0xFF6D:
                        raise AssertionError(f"Expected WorldStatus 0xFF6D, got 0x{op:04X}")
                    pkt_total += ws.rx_packets + ws.tx_packets
                finally:
                    ws.close()

                gw = BenchPeer(gw_port, enc_rows, dec_rows, stage=1)
                try:
                    gw.send_frame(
                        0x712B,
                        wstr(acct) + wstr("") + narrow("") + b"\x00\x00" + narrow(""),
                        with_trailer=False,
                    )
                    gw.wait_until(0x57B6, timeout=30)
                    gw.send_frame(0xF707, b"")
                    gw.wait_until(0x7E0B, timeout=30)
                    gw.send_frame(0x1299, wstr("local-game") + wstr("NORMAL"))
                    handoff, _ = gw.wait_until(0x706C, timeout=30)
                    ch_id, off = read_wstr(handoff, 4)
                    grant_acct, off = read_wstr(handoff, off)
                    transfer_key, _ = read_wstr(handoff, off)
                    if grant_acct != acct:
                        raise AssertionError("Handoff account mismatch")
                    pkt_total += gw.rx_packets + gw.tx_packets
                finally:
                    gw.close()

                game = BenchPeer(game_port, enc_rows, dec_rows, stage=2)
                game.send_frame(0xB685, wstr(ch_id) + wstr(grant_acct) + wstr(transfer_key))
                game.wait_until(0xBF8A, timeout=30)
                game.send_frame(0xBEDB, b"")
                game.wait_until(0xEF98, timeout=30)
                game.send_frame(0x7593, b"")
                game.wait_until(0xB775, timeout=30)
                game.send_frame(0xE3BC, b"")
                game.wait_until(0xF512, timeout=35)
                lat["login_handshake"].append((time.perf_counter_ns() - t0) * 1e-6)
                req_total += 1

                t0 = time.perf_counter_ns()
                game.send_frame(0xCC17, build_create_player_payload(rname, gender_wire=0, class_type=27))
                create_body, _ = game.wait_until(0x04CE, timeout=35)
                if len(create_body) >= 4 and struct.unpack_from("<I", create_body, 0)[0] != 0:
                    raise AssertionError(f"CreatePlayer returned error for {acct}")
                lat["create_role"].append((time.perf_counter_ns() - t0) * 1e-6)
                req_total += 1

                t0 = time.perf_counter_ns()
                game.send_frame(0x8CAF, wstr(rname))
                _, burst = game.wait_until(end_select_op, timeout=60)
                if len(burst) < 25:
                    raise AssertionError(f"SelectRole burst too short: {len(burst)}")
                game.send_frame(0x67EE, bytes.fromhex("0000000000000001000000"))
                vbody, _ = game.wait_until(0xA425, timeout=30)
                stage_name, _ = read_wstr(vbody, 2)
                if not stage_name:
                    raise AssertionError("Empty stage name in 0xA425")
                game.send_frame(0xD20F, build_start_stage("Ep01Stage01", difficulty=1, first_entry=True))
                game.wait_until(0x8D99, timeout=20)
                game.send_frame(0xFE97, struct.pack("<I", 92))
                game.wait_until(0x4637, timeout=20)
                game.send_frame(0x8D5C, bytes(16))
                game.wait_until(0x15F7, timeout=20)
                lat["select_role_status"].append((time.perf_counter_ns() - t0) * 1e-6)
                req_total += 1

                for _ in range(rounds):
                    t0 = time.perf_counter_ns()
                    game.send_heartbeat()
                    lat["heartbeat"].append((time.perf_counter_ns() - t0) * 1e-6)
                    req_total += 1

                    t0 = time.perf_counter_ns()
                    game.send_frame(43611, b"")
                    game.wait_until(60229, timeout=30)
                    lat["status_query"].append((time.perf_counter_ns() - t0) * 1e-6)
                    req_total += 1

                    t0 = time.perf_counter_ns()
                    game.send_frame(13090, b"")
                    game.wait_until(5389, timeout=30)
                    lat["status_query"].append((time.perf_counter_ns() - t0) * 1e-6)
                    req_total += 1

                    t0 = time.perf_counter_ns()
                    game.send_frame(43566, equip_wire)
                    ubody, _ = game.wait_until(17932, timeout=35)
                    if struct.unpack_from("<I", ubody, 0)[0] != 0:
                        raise AssertionError("Unequip returned non-zero code")
                    lat["equip_recalc"].append((time.perf_counter_ns() - t0) * 1e-6)
                    req_total += 1

                    t0 = time.perf_counter_ns()
                    game.send_frame(50234, equip_wire)
                    ebody, _ = game.wait_until(52575, timeout=35)
                    if struct.unpack_from("<I", ebody, 0)[0] != 0:
                        raise AssertionError("Equip returned non-zero code")
                    lat["equip_recalc"].append((time.perf_counter_ns() - t0) * 1e-6)
                    req_total += 1

                pkt_total += game.rx_packets + game.tx_packets
                return {"lat": lat, "packets": pkt_total, "requests": req_total}
            except Exception as session_err:
                if game is not None:
                    pkt_total += game.rx_packets + game.tx_packets
                return {"lat": lat, "packets": pkt_total, "requests": req_total, "error": f"{type(session_err).__name__}: {session_err}"}
            finally:
                if game is not None:
                    game.close()

        agg_lat: dict[str, list[float]] = {
            "login_handshake": [],
            "create_role": [],
            "select_role_status": [],
            "status_query": [],
            "equip_recalc": [],
            "heartbeat": [],
        }
        client_failures: list[str] = []
        total_packets = 0
        total_requests = 0

        t_wall0 = time.perf_counter()
        with concurrent.futures.ThreadPoolExecutor(max_workers=concurrency) as pool:
            futures = [pool.submit(virtual_session, sid) for sid in range(concurrency)]
            for fut in concurrent.futures.as_completed(futures):
                try:
                    res = fut.result()
                    for k, vals in res["lat"].items():
                        agg_lat[k].extend(vals)
                    total_packets += res["packets"]
                    total_requests += res["requests"]
                    if res.get("error"):
                        client_failures.append(res["error"])
                except Exception as exc:
                    client_failures.append(f"{type(exc).__name__}: {exc}")
        wall_seconds = time.perf_counter() - t_wall0

        deadline_drain = time.monotonic() + 10.0
        residual_sessions = -1
        close_re = re.compile(r"连接关闭\s+\S+.*?\(剩余\s+(\d+)\s+条\)")
        while time.monotonic() < deadline_drain:
            if console_fh is not None:
                console_fh.flush()
            text_now = console_log.read_text(encoding="utf-8", errors="replace")
            matches = close_re.findall(text_now)
            if matches and int(matches[-1]) == 0 and len(matches) >= concurrency * 3:
                residual_sessions = 0
                break
            if matches:
                residual_sessions = int(matches[-1])
            time.sleep(0.08)

        rss_end, hwm_end = read_proc_rss_kib(proc.pid)
        peak_rss_kib = max(peak_rss_kib, rss_end, hwm_end)
        stop_sampler.set()
        sampler_thread.join(timeout=2.0)

        peak_db_mib = max(
            peak_db_bytes,
            sum(
                p.stat().st_size
                for suffix in ("", "-wal", "-shm")
                if (p := Path(str(db_file) + suffix)).is_file()
            ),
        ) / (1024 * 1024)
        if peak_db_mib >= 15.0:
            raise AssertionError(f"Peak temp SQLite DB + WAL exceeded 15 MiB redline: {peak_db_mib:.2f} MiB")

        send_control(ctrl_file, "STOP")
        try:
            proc.wait(timeout=15)
        except subprocess.TimeoutExpired:
            proc.terminate()
            proc.wait(timeout=10)
        console_fh.close()
        console_fh = None

        full_log = console_log.read_text(encoding="utf-8", errors="replace")
        if (log_dir / "server.log").is_file():
            full_log += "\n" + (log_dir / "server.log").read_text(encoding="utf-8", errors="replace")

        matches = close_re.findall(full_log)
        if matches:
            residual_sessions = int(matches[-1])

        sqlite_busy_count = sum(
            1
            for line in full_log.splitlines()
            if "SQLITE_BUSY" in line or "database is locked" in line
        )
        error_lines = [line for line in full_log.splitlines() if " ERROR " in line]
        uncaught_count = sum(
            1
            for line in full_log.splitlines()
            if "Exception in thread" in line or "处理数据失败" in line
        )

        gc_stats = parse_gc_log(gc_log)
        all_rpc_lat = (
            agg_lat["login_handshake"]
            + agg_lat["create_role"]
            + agg_lat["select_role_status"]
            + agg_lat["status_query"]
            + agg_lat["equip_recalc"]
        )

        with jar_path.open("rb") as jfh:
            jar_sha256 = hashlib.file_digest(jfh, "sha256").hexdigest()

        return {
            "label": label,
            "concurrency": concurrency,
            "rounds_per_session": rounds,
            "jar_sha256": jar_sha256,
            "temp_db_initial_mib": round(initial_db_mib, 3),
            "temp_db_peak_mib": round(peak_db_mib, 3),
            "server_startup_ms": round(startup_ms, 2),
            "wall_seconds": round(wall_seconds, 3),
            "total_requests": total_requests,
            "total_packets": total_packets,
            "throughput_req_per_s": round(total_requests / max(wall_seconds, 1e-6), 2),
            "throughput_pkt_per_s": round(total_packets / max(wall_seconds, 1e-6), 2),
            "latency": {
                "overall_rpc": percentiles(all_rpc_lat),
                "login_handshake": percentiles(agg_lat["login_handshake"]),
                "create_role": percentiles(agg_lat["create_role"]),
                "select_role_status": percentiles(agg_lat["select_role_status"]),
                "status_query": percentiles(agg_lat["status_query"]),
                "equip_recalc": percentiles(agg_lat["equip_recalc"]),
                "heartbeat_send": percentiles(agg_lat["heartbeat"]),
            },
            "peak_rss_kib": peak_rss_kib,
            "peak_rss_mib": round(peak_rss_kib / 1024.0, 2),
            "gc": gc_stats,
            "errors": {
                "sqlite_busy_count": sqlite_busy_count,
                "server_error_count": len(error_lines),
                "uncaught_exception_count": uncaught_count,
                "client_failure_count": len(client_failures),
                "client_failure_samples": client_failures[:5],
                "server_error_samples": error_lines[:5],
                "residual_active_sessions": residual_sessions,
            },
        }
    finally:
        if console_fh is not None:
            try:
                console_fh.close()
            except Exception:
                pass
        if proc is not None and proc.poll() is None:
            try:
                send_control(ctrl_file, "STOP")
                proc.wait(timeout=5)
            except Exception:
                proc.kill()
                proc.wait(timeout=5)
        unlink_sqlite_family(db_file)
        unlink_tree(work_dir)


def main() -> int:
    ap = argparse.ArgumentParser(description=__doc__)
    ap.add_argument("--before", help="Optional baseline server.jar path for paired A/B comparison")
    ap.add_argument("--after", help="Optimized server.jar path (used with --before)")
    ap.add_argument("--jar", help="Single server.jar path for standalone reproduction")
    ap.add_argument("--source-db", default="/var/tmp/kritika_work/runtime/jfzr.db", help="Read-only runtime jfzr.db path")
    ap.add_argument("--resource-root", default="/var/tmp/kritika_work/runtime/Resource", help="Client Resource root")
    ap.add_argument("--concurrency", default="50,100", help="Comma-separated virtual session counts (default: 50,100)")
    ap.add_argument("--rounds", type=int, default=3, help="High-frequency mixed workload rounds per session")
    ap.add_argument("--output-json", default="", help="Optional path to save JSON report")
    args = ap.parse_args()

    targets: list[tuple[str, Path]] = []
    if args.before and args.after:
        targets = [("baseline", Path(args.before).resolve()), ("optimized", Path(args.after).resolve())]
    elif args.jar:
        targets = [("optimized", Path(args.jar).resolve())]
    elif args.after:
        targets = [("optimized", Path(args.after).resolve())]
    else:
        ap.error("Provide either (--before <jar> --after <jar>) or (--jar <jar>)")

    source_db = Path(args.source_db).resolve()
    resource_root = Path(args.resource_root).resolve()
    tiers = [int(x.strip()) for x in args.concurrency.split(",") if x.strip()]

    report: dict[str, dict] = {"date": "2026-12-09", "jvm_heap": "-Xms256m -Xmx768m", "runs": {}}
    for tier in tiers:
        report["runs"][str(tier)] = {}
        for label, jar in targets:
            print(f"[p5-bench] Running {label} @ concurrency={tier}, rounds={args.rounds} ...", file=sys.stderr, flush=True)
            metrics = run_single_benchmark(label, jar, source_db, resource_root, tier, args.rounds)
            report["runs"][str(tier)][label] = metrics
            print(
                f"[p5-bench] Done {label}@{tier}: req/s={metrics['throughput_req_per_s']} "
                f"pkt/s={metrics['throughput_pkt_per_s']} overall_p95={metrics['latency']['overall_rpc']['p95_ms']}ms "
                f"rss={metrics['peak_rss_mib']}MiB gc={metrics['gc']['gc_pause_count']}/{metrics['gc']['gc_pause_total_ms']}ms "
                f"errors={metrics['errors']}",
                file=sys.stderr,
                flush=True,
            )

    encoded = json.dumps(report, indent=2, ensure_ascii=False)
    if args.output_json:
        out_path = Path(args.output_json).resolve()
        out_path.parent.mkdir(parents=True, exist_ok=True)
        out_path.write_text(encoded + "\n", encoding="utf-8")
    print(encoded)

    for tier_key, tier_runs in report["runs"].items():
        if "optimized" in tier_runs:
            err = tier_runs["optimized"]["errors"]
            if (
                err["sqlite_busy_count"] != 0
                or err["uncaught_exception_count"] != 0
                or err["client_failure_count"] != 0
                or err["residual_active_sessions"] != 0
            ):
                print(f"[p5-bench] FAILED quality gate at concurrency={tier_key}: {err}", file=sys.stderr)
                return 1
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
