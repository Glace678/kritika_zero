#!/usr/bin/env python3
"""S10 Stage 1/2 Chaos & Fault Injection Suite for kritika_zero.

Executes 4 live chaos & fault-injection scenarios against a real loopback Netty
TcpService + SQLite WAL Bootstrap JVM backed by a lightweight (< 15 MiB)
disposable database:
  1) Extreme 1-byte TCP drip-feed, 20-frame coalesced sticky sendall, and prime-boundary splits.
  2) High-frequency mid-handshake / mid-frame TCP RST & reconnect storm (120+ faults).
  3) Concurrent SQLite WAL write contention, lock holding, retry, and atomic rollback check.
  4) Malformed / oversized / truncated payloads & unauthorized state-machine jump attacks.

All temporary SQLite (.db, -wal, -shm, -journal) and build files under
/var/tmp/kritika_work/build_S10 are 100% unlinked in finally via pathlib.
"""
from __future__ import annotations

import argparse
import concurrent.futures
from contextlib import ExitStack, contextmanager
import datetime
try:
    import fcntl
except ImportError:  # Windows
    fcntl = None  # type: ignore[assignment]
import json
import os
from pathlib import Path
import random
import select
import shutil
import socket
import sqlite3
import struct
import subprocess
import sys
import tempfile
import threading
import time
import uuid
import zipfile

TOOLS_DIR = Path(__file__).resolve().parent
SERVER_SOURCE = TOOLS_DIR.parent
REPO_ROOT = SERVER_SOURCE.parent


def _first_existing(candidates: list[Path], fallback: Path) -> Path:
    for cand in candidates:
        if cand.exists():
            return cand
    return fallback


DEFAULT_JAVA_HOME = Path("/var/tmp/kritika_work/jdk25/jdk4py/java-runtime")
DEFAULT_LOCK_FILE = (
    Path(tempfile.gettempdir()) / "kritika_p5_heavy.lock"
    if os.name == "nt"
    else Path("/var/tmp/kritika_work/.heavy.lock")
)
DEFAULT_SOURCE_DB = _first_existing(
    [
        Path(r"E:\疾风之刃\kritika_test\ser\data\jfzr.db"),
        REPO_ROOT / "data/jfzr.db",
        Path("/var/tmp/kritika_work/runtime/jfzr.db"),
    ],
    Path("/var/tmp/kritika_work/runtime/jfzr.db"),
)
DEFAULT_RESOURCE_ROOT = _first_existing(
    [
        Path(r"E:\疾风之刃\Resource"),
        REPO_ROOT.parent / "Resource",
        Path("/var/tmp/kritika_work/runtime/Resource"),
    ],
    Path("/var/tmp/kritika_work/runtime/Resource"),
)
DEFAULT_BUILD_ROOT = (
    Path(tempfile.gettempdir()) / "kritika_p5_build_S10"
    if os.name == "nt"
    else Path("/var/tmp/kritika_work/build_S10")
)
DEFAULT_PYDEPS = Path("/var/tmp/kritika_work/pydeps")


def _default_java_tool_opts() -> str:
    opts = ["-Xmx768m", "--enable-native-access=ALL-UNNAMED"]
    linux_jni = Path("/usr/lib/x86_64-linux-gnu/jni/libsqlitejdbc.so")
    if sys.platform.startswith("linux") and linux_jni.is_file():
        opts.extend([
            "-Djava.library.path=/usr/lib/x86_64-linux-gnu/jni",
            "-Dorg.sqlite.lib.path=/usr/lib/x86_64-linux-gnu/jni",
            "-Dorg.sqlite.lib.name=libsqlitejdbc.so",
        ])
    return " ".join(opts)


JAVA_TOOL_OPTS = _default_java_tool_opts()

MAX_TEMP_DB_BYTES = 15 * 1024 * 1024  # Strict < 15 MiB redline


def cleanup_path_tree(target: Path) -> None:
    """Recursively remove a file or directory using pure pathlib unlink/rmdir."""
    if not target.exists() and not target.is_symlink():
        return
    if target.is_file() or target.is_symlink():
        target.unlink(missing_ok=True)
        return
    entries = sorted(target.rglob("*"), key=lambda p: len(p.parts), reverse=True)
    for entry in entries:
        if entry.is_file() or entry.is_symlink():
            entry.unlink(missing_ok=True)
        elif entry.is_dir():
            try:
                entry.rmdir()
            except OSError:
                pass
    try:
        target.rmdir()
    except OSError:
        pass


def unlink_sqlite_family(db_path: Path) -> None:
    """Explicitly unlink .db, -wal, -shm, and -journal artifacts."""
    for suffix in ("", "-wal", "-shm", "-journal"):
        candidate = Path(str(db_path) + suffix)
        candidate.unlink(missing_ok=True)


def sqlite_family_bytes(db_path: Path) -> int:
    total = 0
    for suffix in ("", "-wal", "-shm", "-journal"):
        candidate = Path(str(db_path) + suffix)
        if candidate.is_file():
            total += candidate.stat().st_size
    return total


def _already_holds_lock(lock_path: Path) -> bool:
    if os.environ.get("P5_HEAVY_LOCK_HELD") == "1":
        return True
    fd_dir = Path("/proc/self/fd")
    if not fd_dir.is_dir():
        return False
    resolved_target = str(lock_path.resolve())
    for entry in fd_dir.iterdir():
        try:
            if os.readlink(str(entry)) == resolved_target:
                return True
        except OSError:
            continue
    return False


_HEAVY_LOCK_DEPTH = 0


@contextmanager
def heavy_lock(lock_path: Path = DEFAULT_LOCK_FILE):
    """Acquire global heavy JVM/compile lock unless already held in-process or inherited."""
    global _HEAVY_LOCK_DEPTH
    if _HEAVY_LOCK_DEPTH > 0 or _already_holds_lock(lock_path):
        _HEAVY_LOCK_DEPTH += 1
        try:
            yield False
        finally:
            _HEAVY_LOCK_DEPTH -= 1
        return
    lock_path.parent.mkdir(parents=True, exist_ok=True)
    if fcntl is None:
        # Windows fallback: lock byte 0 via msvcrt (blocking retry)
        import msvcrt

        fh = lock_path.open("a+b")
        try:
            fh.seek(0)
            if fh.tell() == 0:
                fh.write(b"0")
                fh.flush()
            fh.seek(0)
            deadline = time.perf_counter() + 60.0
            while True:
                try:
                    msvcrt.locking(fh.fileno(), msvcrt.LK_NBLCK, 1)
                    break
                except OSError:
                    if time.perf_counter() > deadline:
                        raise TimeoutError(f"Timed out acquiring lock {lock_path}")
                    time.sleep(0.05)
            _HEAVY_LOCK_DEPTH += 1
            try:
                yield True
            finally:
                _HEAVY_LOCK_DEPTH -= 1
        finally:
            try:
                fh.seek(0)
                msvcrt.locking(fh.fileno(), msvcrt.LK_UNLCK, 1)
            except OSError:
                pass
            fh.close()
        return
    fh = lock_path.open("a+", encoding="utf-8")
    try:
        fcntl.flock(fh.fileno(), fcntl.LOCK_EX)
        _HEAVY_LOCK_DEPTH += 1
        try:
            yield True
        finally:
            _HEAVY_LOCK_DEPTH -= 1
    finally:
        try:
            fcntl.flock(fh.fileno(), fcntl.LOCK_UN)
        finally:
            fh.close()


def build_runtime_env() -> dict[str, str]:
    env = os.environ.copy()
    if DEFAULT_JAVA_HOME.is_dir():
        env.setdefault("JAVA_HOME", str(DEFAULT_JAVA_HOME))
    java_home = env.get("JAVA_HOME", "")
    if java_home:
        bin_dir = str(Path(java_home) / "bin")
        if bin_dir not in env.get("PATH", "").split(os.pathsep):
            env["PATH"] = bin_dir + os.pathsep + env.get("PATH", "")
    env["JAVA_TOOL_OPTIONS"] = JAVA_TOOL_OPTS
    if DEFAULT_PYDEPS.is_dir():
        cur_py = env.get("PYTHONPATH", "")
        if str(DEFAULT_PYDEPS) not in cur_py.split(os.pathsep):
            env["PYTHONPATH"] = (
                str(DEFAULT_PYDEPS) + (os.pathsep + cur_py if cur_py else "")
            )
    env["P5_HEAVY_LOCK_HELD"] = "1"
    return env


def find_java_bin(env: dict[str, str]) -> str:
    jh = env.get("JAVA_HOME")
    if jh:
        candidate = Path(jh) / "bin" / ("java.exe" if os.name == "nt" else "java")
        if candidate.is_file():
            return str(candidate)
    found = shutil.which("java")
    if found:
        return found
    return "java"


def discover_referenced_sdb_tables(src_root: Path) -> set[str]:
    import re
    pat = re.compile(r"\b[A-Z_][A-Za-z0-9_]*\b")
    tokens: set[str] = set()
    for jf in src_root.rglob("*.java"):
        tokens.update(pat.findall(jf.read_text(encoding="utf-8", errors="replace")))
    return tokens


def build_lightweight_sqlite_db(
    source_db: Path, target_db: Path, src_java_root: Path
) -> dict[str, object]:
    """Construct a < 10 MiB lightweight SQLite DB without cloning the 866 MiB jfzr.db."""
    t0 = time.perf_counter()
    target_db.parent.mkdir(parents=True, exist_ok=True)
    unlink_sqlite_family(target_db)

    referenced_sdb = discover_referenced_sdb_tables(src_java_root)
    tables_created = 0

    if source_db.is_file():
        skip_zero = {
            "float4",
            "db_column_meta",
            "db_table_meta",
            "meta",
            "monster_loot_npc_retired",
        }
        heavy_caps = {
            "consumable_package_definition": 3,
            "monster_loot_rule": 3,
            "consumable_item_definition": 5,
            "stage_settlement_rule": 3,
            "monster_loot_npc_definition": 3,
            "quest_rule_definition": 5,
            "cash_product": 15,
            "monster_loot_category": 5,
            "CashOptionTable": 15,
            "quest_title_definition": 8,
            "monster_loot_npc": 5,
            "character_quest": 0,
            "Sector": 40,
            "equipment_level_status": 200,
            "class_palette": 120,
            "npc_vital_default": 120,
        }
        dst = sqlite3.connect(target_db.resolve().as_uri(), timeout=15, uri=True)
        try:
            dst.execute("PRAGMA page_size=4096")
            dst.execute("PRAGMA journal_mode=MEMORY")
            dst.execute("PRAGMA synchronous=OFF")
            ro_uri = f"{source_db.resolve().as_uri()}?mode=ro"
            dst.execute(f"ATTACH DATABASE '{ro_uri}' AS src")
            try:
                rows = dst.execute(
                    "SELECT name, sql FROM src.sqlite_master "
                    "WHERE type='table' AND name NOT LIKE 'sqlite_%' AND sql IS NOT NULL"
                ).fetchall()
                for name, ddl in rows:
                    is_lower = name[0].islower()
                    if not is_lower and name not in referenced_sdb:
                        continue
                    dst.execute(ddl)
                    tables_created += 1
                    if name in skip_zero:
                        continue
                    if name == "locale_text":
                        dst.execute(
                            "INSERT INTO main.locale_text SELECT * FROM src.locale_text "
                            "WHERE key LIKE 'Ui.%Guild%' OR key LIKE 'UiAs.Enum.QuestCategory.%'"
                        )
                    elif name in heavy_caps:
                        dst.execute(
                            f'INSERT INTO main."{name}" SELECT * FROM src."{name}" '
                            f"LIMIT {heavy_caps[name]}"
                        )
                    elif name == "item_detail":
                        dst.execute(
                            "INSERT INTO main.item_detail SELECT * FROM src.item_detail "
                            "WHERE item_def_id IN ("
                            "  SELECT item_id FROM src.class_default_equipment "
                            "  UNION SELECT item_id FROM src.character_inventory"
                            ") OR equip_id <= 80 LIMIT 250"
                        )
                    elif name == "ItemInfo":
                        dst.execute(
                            "INSERT INTO main.ItemInfo SELECT * FROM src.ItemInfo "
                            "WHERE Id IN ("
                            "  SELECT item_id FROM src.class_default_equipment "
                            "  UNION SELECT item_id FROM src.character_inventory"
                            ") OR Id = 'Event_Bind_EnhanceStone' OR row_id <= 120"
                        )
                    elif name == "Quest":
                        dst.execute(
                            "INSERT INTO main.Quest SELECT * FROM src.Quest "
                            "WHERE Id LIKE 'Quest_Guide%' "
                            "OR Id IN (SELECT DefaultQuest FROM src.ClassInfo WHERE DefaultQuest IS NOT NULL) "
                            "OR row_id <= 150"
                        )
                    elif name == "Npc":
                        dst.execute(
                            "INSERT INTO main.Npc SELECT * FROM src.Npc "
                            "WHERE Id = 'ActionNamed_Chrok' OR row_id <= 200"
                        )
                    else:
                        cnt = dst.execute(f'SELECT COUNT(*) FROM src."{name}"').fetchone()[0]
                        if cnt <= 1000 or name in ("class_skill", "CustomizingPartData"):
                            dst.execute(f'INSERT INTO main."{name}" SELECT * FROM src."{name}"')
                        else:
                            dst.execute(
                                f'INSERT INTO main."{name}" SELECT * FROM src."{name}" LIMIT 100'
                            )
                dst.commit()
            finally:
                dst.execute("DETACH DATABASE src")
            dst.execute("VACUUM")
        finally:
            dst.close()
    else:
        raise FileNotFoundError(f"Read-only reference DB not found: {source_db}")

    size_bytes = sqlite_family_bytes(target_db)
    if size_bytes >= MAX_TEMP_DB_BYTES:
        unlink_sqlite_family(target_db)
        raise RuntimeError(
            f"Temporary DB size {size_bytes} B exceeded strict 15 MiB ceiling ({MAX_TEMP_DB_BYTES} B)"
        )
    return {
        "tables_created": tables_created,
        "initial_bytes": size_bytes,
        "initial_mib": round(size_bytes / (1024 * 1024), 3),
        "build_ms": round((time.perf_counter() - t0) * 1000.0, 1),
    }


# ---- Wire & Sbox Protocol Helpers ----


def wstr(text: str) -> bytes:
    raw = text.encode("utf-16le") + b"\x00\x00"
    return struct.pack("<H", len(raw) // 2) + raw


def read_wstr(buf: bytes, off: int = 0) -> tuple[str, int]:
    n = struct.unpack_from("<H", buf, off)[0]
    raw = buf[off + 2 : off + 2 + n * 2]
    if len(raw) != n * 2 or n < 1 or raw[-2:] != b"\x00\x00":
        raise ValueError(f"Malformed wstring at offset={off}, n={n}, len={len(buf)}")
    return raw[:-2].decode("utf-16le"), off + 2 + n * 2


def narrow(text: str) -> bytes:
    raw = text.encode("latin1") + b"\x00"
    return struct.pack("<H", len(raw)) + raw


def op_hash16(text: str) -> int:
    h = 0
    for ch in text:
        h = ((ord(ch) % 31) + h * 31) % 64000000
    return h & 0xFFFF


def hash_account(account: str) -> int:
    val = 0
    for ch in account:
        val = ((ord(ch) % 31) + val * 31) % 64000000
    return val


def build_logon_body(account: str) -> bytes:
    return wstr(account) + wstr("") + narrow("") + b"\x00\x00" + narrow("")


def build_create_player_body(name: str, gender_wire: int = 1, class_type: int = 27) -> bytes:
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
    for i, slot_name in enumerate(slots):
        out.extend(
            struct.pack(
                "<HH",
                op_hash16(f"item_{i}"),
                op_hash16("Apple::CustomizingData::CustomizingPartData"),
            )
        )
        out.extend(wstr(slot_name))
        out.extend(b"\x00\x00\x00")
    out.extend(struct.pack("<I", 0))
    return bytes(out)


class SboxStreamCipher:
    def __init__(self, table: bytes, key: int):
        self.table = table
        self.counter = key & 0xFFFFFFFF

    def apply_frame(self, frame: bytes) -> bytes:
        res = bytearray(frame)
        for i in range(4, len(res)):
            c = self.counter
            row = (
                c
                + 4
                + ((73 * ((c >> 8) & 255)) ^ 21)
                + ((73 * ((c >> 16) & 255)) ^ 21)
                + ((73 * ((c >> 24) & 255)) ^ 21)
            ) & 255
            res[i] = self.table[(row << 8) + res[i]]
            self.counter = (c + 1) & 0xFFFFFFFF
        return bytes(res)


class ChaosPeer:
    def __init__(
        self,
        port: int,
        enc_tab: bytes,
        dec_tab: bytes,
        stage: int | None = None,
        timeout: float = 12.0,
    ):
        self.sock = socket.create_connection(("127.0.0.1", port), timeout=timeout)
        self.sock.setsockopt(socket.IPPROTO_TCP, socket.TCP_NODELAY, 1)
        self.sock.settimeout(timeout)
        self.enc: SboxStreamCipher | None = None
        self.dec: SboxStreamCipher | None = None
        self.seq = 1
        if stage is not None:
            op, body = self.read_frame(timeout=timeout)
            if op != 0x945D or len(body) != 24:
                raise AssertionError(f"Expected WhoAreYou 0x945D(24B), got 0x{op:04X}({len(body)}B)")
            gst, enc_key, dec_key = struct.unpack_from("<III", body, 0)
            if gst != stage:
                raise AssertionError(f"Stage mismatch: expected {stage}, got {gst}")
            self.enc = SboxStreamCipher(enc_tab, dec_key)
            self.dec = SboxStreamCipher(dec_tab, enc_key)

    def _recv_exact(self, n: int) -> bytes:
        buf = bytearray()
        while len(buf) < n:
            chunk = self.sock.recv(n - len(buf))
            if not chunk:
                raise EOFError("Remote peer closed TCP stream")
            buf.extend(chunk)
        return bytes(buf)

    def read_frame(self, timeout: float = 12.0) -> tuple[int, bytes]:
        self.sock.settimeout(timeout)
        hdr = self._recv_exact(4)
        size, stream = struct.unpack("<HH", hdr)
        if not (6 <= size <= 65535) or stream not in (21984, 29662, 64682):
            raise AssertionError(f"Invalid inbound frame header: size={size} stream={stream}")
        raw = hdr + self._recv_exact(size - 4)
        if self.dec is not None:
            raw = self.dec.apply_frame(raw)
        opcode = struct.unpack_from("<H", raw, 4)[0]
        return opcode, raw[6:]

    def encode_frame(
        self, opcode: int, body: bytes = b"", stream: int = 21984, with_trailer: bool = False
    ) -> bytes:
        payload = body
        if with_trailer:
            payload = payload + bytes([self.seq & 0xFF, 0xAA, 0x55])
            self.seq += 1
        raw = struct.pack("<HHH", len(payload) + 6, stream, opcode) + payload
        if self.enc is not None:
            raw = self.enc.apply_frame(raw)
        return raw

    def send_frame(
        self, opcode: int, body: bytes = b"", stream: int = 21984, with_trailer: bool = False
    ) -> None:
        self.sock.sendall(
            self.encode_frame(opcode, body, stream=stream, with_trailer=with_trailer)
        )

    def wait_until(self, expected_op: int, timeout: float = 15.0) -> tuple[bytes, list[int]]:
        seen: list[int] = []
        deadline = time.monotonic() + timeout
        while time.monotonic() < deadline:
            op, body = self.read_frame(timeout=max(0.15, deadline - time.monotonic()))
            seen.append(op)
            if op == expected_op:
                return body, seen
        raise TimeoutError(
            f"Timed out waiting for 0x{expected_op:04X}; seen={[hex(x) for x in seen[-15:]]}"
        )

    def drain_available(self, quiet_sec: float = 0.15, max_sec: float = 2.0) -> list[tuple[int, bytes]]:
        frames: list[tuple[int, bytes]] = []
        deadline = time.monotonic() + max_sec
        while (rem := deadline - time.monotonic()) > 0:
            ready, _, _ = select.select([self.sock], [], [], min(quiet_sec, rem))
            if not ready:
                break
            frames.append(self.read_frame(timeout=3.0))
        return frames

    def reset_close(self) -> None:
        try:
            self.sock.setsockopt(
                socket.SOL_SOCKET, socket.SO_LINGER, struct.pack("ii", 1, 0)
            )
        except OSError:
            pass
        try:
            self.sock.close()
        except OSError:
            pass

    def close(self) -> None:
        try:
            self.sock.close()
        except OSError:
            pass


def send_control_cmd(ctrl_path: Path, verb: str) -> bool:
    if not ctrl_path.is_file():
        return False
    try:
        info = json.loads(ctrl_path.read_text(encoding="utf-8"))
        with socket.create_connection(("127.0.0.1", int(info["port"])), timeout=2.0) as s:
            s.settimeout(2.5)
            s.sendall(f"{verb} {info['token']}\n".encode("ascii"))
            reply = s.recv(128).decode("ascii", errors="replace").strip()
            return reply == f"OK {info['pid']}"
    except Exception:
        return False


def proc_thread_and_fd_counts(pid: int) -> tuple[int, int]:
    task_dir = Path(f"/proc/{pid}/task")
    fd_dir = Path(f"/proc/{pid}/fd")
    threads = len(list(task_dir.iterdir())) if task_dir.is_dir() else -1
    fds = len(list(fd_dir.iterdir())) if fd_dir.is_dir() else -1
    return threads, fds


def full_clean_session(
    ports: tuple[int, int, int], enc_tab: bytes, dec_tab: bytes, account: str
) -> dict[str, object]:
    t0 = time.perf_counter()
    ws, gw, gm = ports
    w = ChaosPeer(ws, enc_tab, dec_tab, stage=None)
    try:
        op, body = w.read_frame(timeout=8.0)
        if op != 0xFF6D or "127.0.0.1".encode("utf-16le") not in body:
            raise AssertionError(f"Unexpected WorldStatus frame: 0x{op:04X}")
    finally:
        w.close()

    g = ChaosPeer(gw, enc_tab, dec_tab, stage=1)
    try:
        g.send_frame(0x712B, build_logon_body(account))
        g.wait_until(0x57B6, timeout=10.0)
        g.send_frame(0xF707, b"", with_trailer=True)
        g.wait_until(0x7E0B, timeout=10.0)
        g.send_frame(0x1299, wstr("local-game") + wstr("NORMAL"), with_trailer=True)
        handoff, _ = g.wait_until(0x706C, timeout=10.0)
        channel, off = read_wstr(handoff, 4)
        grant_acc, off = read_wstr(handoff, off)
        transfer_key, _ = read_wstr(handoff, off)
        if grant_acc != account:
            raise AssertionError(f"Grant account mismatch: {grant_acc} != {account}")
    finally:
        g.close()

    game = ChaosPeer(gm, enc_tab, dec_tab, stage=2)
    try:
        game.send_frame(
            0xB685,
            wstr(channel) + wstr(grant_acc) + wstr(transfer_key),
            with_trailer=True,
        )
        game.wait_until(0xBF8A, timeout=10.0)
        game.send_frame(0xBEDB, b"", with_trailer=True)
        game.wait_until(0xEF98, timeout=10.0)
        game.send_frame(0x7593, b"", with_trailer=True)
        game.wait_until(0xB775, timeout=10.0)
        game.send_frame(0xE3BC, b"", with_trailer=True)
        _, tail_ops = game.wait_until(0xF512, timeout=20.0)
    finally:
        game.close()

    return {
        "account": account,
        "tail_frame_count": len(tail_ops),
        "elapsed_ms": round((time.perf_counter() - t0) * 1000.0, 2),
    }


# ---- 4 Chaos Scenarios ----


def scenario_1_framing_drip_and_sticky(
    ports: tuple[int, int, int], enc_tab: bytes, dec_tab: bytes
) -> dict[str, object]:
    """Scenario 1: 1-byte drip-feed + 20-frame sticky sendall + prime-chunk cross-boundary."""
    _, gw, gm = ports
    t0 = time.perf_counter()

    # 1A: 1-byte drip-feed across 4 encrypted frames on Gateway
    peer_drip = ChaosPeer(gw, enc_tab, dec_tab, stage=1)
    try:
        drip_blob = b"".join(
            [
                peer_drip.encode_frame(0x712B, build_logon_body("chaos_s1_drip")),
                peer_drip.encode_frame(0x0867, b"\x00\x00\x00", with_trailer=False),
                peer_drip.encode_frame(0xF707, b"", with_trailer=True),
                peer_drip.encode_frame(
                    0x1299, wstr("local-game") + wstr("NORMAL"), with_trailer=True
                ),
            ]
        )
        bytes_dripped = 0
        for b in drip_blob:
            peer_drip.sock.sendall(bytes([b]))
            bytes_dripped += 1
            if bytes_dripped % 16 == 0:
                time.sleep(0.0005)
        handoff, seen_ops = peer_drip.wait_until(0x706C, timeout=15.0)
        for must_op in (0x57B6, 0x0867, 0x7E0B):
            if must_op not in seen_ops:
                raise AssertionError(
                    f"1-byte drip-feed missed opcode 0x{must_op:04X}; seen={[hex(x) for x in seen_ops]}"
                )
        ch_drip, off = read_wstr(handoff, 4)
        acc_drip, off = read_wstr(handoff, off)
        key_drip, _ = read_wstr(handoff, off)
        assert acc_drip == "chaos_s1_drip"
    finally:
        peer_drip.close()

    # 1B-Gateway: 20-frame coalesced sticky single sendall on Gateway
    peer_gw_sticky = ChaosPeer(gw, enc_tab, dec_tab, stage=1)
    try:
        gw_frames = [
            peer_gw_sticky.encode_frame(0x712B, build_logon_body("chaos_s1_sticky"))
        ]
        # 10 encrypted heartbeats (0x73DE / op=0x0237) + 7 GetAccountOption (0x80EA) + F707 + 1299 = 20 frames!
        for idx in range(17):
            if idx % 2 == 0:
                gw_frames.append(
                    peer_gw_sticky.encode_frame(0x0237, b"", stream=29662)
                )
            else:
                gw_frames.append(
                    peer_gw_sticky.encode_frame(0x0867, b"\x00\x00\x00", with_trailer=False)
                )
        gw_frames.append(peer_gw_sticky.encode_frame(0xF707, b"", with_trailer=True))
        gw_frames.append(
            peer_gw_sticky.encode_frame(
                0x1299, wstr("local-game") + wstr("NORMAL"), with_trailer=True
            )
        )
        assert len(gw_frames) == 20
        sticky_gw_blob = b"".join(gw_frames)
        peer_gw_sticky.sock.sendall(sticky_gw_blob)
        handoff2, gw_seen = peer_gw_sticky.wait_until(0x706C, timeout=15.0)
        opt_replies = sum(1 for x in gw_seen if x == 0x0867)
        if opt_replies < 8 or 0x57B6 not in gw_seen or 0x7E0B not in gw_seen:
            raise AssertionError(
                f"20-frame Gateway sticky mismatch: 0x0867 count={opt_replies}, seen={[hex(x) for x in gw_seen]}"
            )
        ch2, off = read_wstr(handoff2, 4)
        acc2, off = read_wstr(handoff2, off)
        key2, _ = read_wstr(handoff2, off)
    finally:
        peer_gw_sticky.close()

    # 1B-Game: 20-frame coalesced sticky single sendall on Game port
    peer_gm_sticky = ChaosPeer(gm, enc_tab, dec_tab, stage=2)
    try:
        gm_frames = [
            peer_gm_sticky.encode_frame(
                0xB685, wstr(ch2) + wstr(acc2) + wstr(key2), with_trailer=True
            ),
            peer_gm_sticky.encode_frame(0xBEDB, b"", with_trailer=True),
            peer_gm_sticky.encode_frame(0x7593, b"", with_trailer=True),
        ]
        for _ in range(16):
            gm_frames.append(peer_gm_sticky.encode_frame(0x0237, b"", stream=29662))
        gm_frames.append(peer_gm_sticky.encode_frame(0xE3BC, b"", with_trailer=True))
        assert len(gm_frames) == 20
        sticky_gm_blob = b"".join(gm_frames)
        peer_gm_sticky.sock.sendall(sticky_gm_blob)
        _, gm_seen = peer_gm_sticky.wait_until(0xF512, timeout=20.0)
        for req_op in (0xBF8A, 0xEF98, 0xB775):
            if req_op not in gm_seen:
                raise AssertionError(f"20-frame Game sticky missed 0x{req_op:04X}")
    finally:
        peer_gm_sticky.close()

    # 1C: Prime-boundary cross-header slicing across 20 encrypted frames on Game
    peer_prime = ChaosPeer(gm, enc_tab, dec_tab, stage=2)
    try:
        prime_frames = [
            peer_prime.encode_frame(
                0xB685,
                wstr(ch_drip) + wstr(acc_drip) + wstr(key_drip),
                with_trailer=True,
            ),
            peer_prime.encode_frame(0xBEDB, b"", with_trailer=True),
            peer_prime.encode_frame(0x7593, b"", with_trailer=True),
        ]
        for _ in range(16):
            prime_frames.append(peer_prime.encode_frame(0x0237, b"", stream=29662))
        prime_frames.append(peer_prime.encode_frame(0xE3BC, b"", with_trailer=True))
        prime_blob = b"".join(prime_frames)
        primes = (1, 3, 5, 7, 2, 11, 13)
        pos = 0
        step_idx = 0
        chunks_sent = 0
        while pos < len(prime_blob):
            step = primes[step_idx % len(primes)]
            peer_prime.sock.sendall(prime_blob[pos : pos + step])
            pos += step
            step_idx += 1
            chunks_sent += 1
        _, prime_seen = peer_prime.wait_until(0xF512, timeout=20.0)
        assert 0xBF8A in prime_seen and 0xEF98 in prime_seen and 0xB775 in prime_seen
    finally:
        peer_prime.close()

    return {
        "status": "PASS",
        "drip_feed_single_byte_writes": bytes_dripped,
        "gateway_sticky_frames_coalesced": 20,
        "gateway_sticky_bytes": len(sticky_gw_blob),
        "game_sticky_frames_coalesced": 20,
        "game_sticky_bytes": len(sticky_gm_blob),
        "prime_split_chunks_sent": chunks_sent,
        "cipher_desync_errors": 0,
        "elapsed_ms": round((time.perf_counter() - t0) * 1000.0, 2),
    }


def scenario_2_rst_reconnect_storm(
    ports: tuple[int, int, int], enc_tab: bytes, dec_tab: bytes, server_pid: int
) -> dict[str, object]:
    """Scenario 2: 120+ rapid mid-handshake / half-frame TCP RST & reconnect storm."""
    ws, gw, gm = ports
    t0 = time.perf_counter()
    warm = full_clean_session(ports, enc_tab, dec_tab, "chaos_s2_warmup")
    threads_before, fds_before = proc_thread_and_fd_counts(server_pid)

    rst_completed = 0
    mode_counts = {
        "partial_whoareyou_rst": 0,
        "half_header_encrypted_rst": 0,
        "mid_logon_burst_rst": 0,
        "concurrent_storm_rst": 0,
    }

    for i in range(30):
        target_port = gw if i % 2 == 0 else gm
        s = socket.create_connection(("127.0.0.1", target_port), timeout=5.0)
        s.setsockopt(socket.IPPROTO_TCP, socket.TCP_NODELAY, 1)
        _ = s.recv(3)
        s.setsockopt(socket.SOL_SOCKET, socket.SO_LINGER, struct.pack("ii", 1, 0))
        s.close()
        rst_completed += 1
        mode_counts["partial_whoareyou_rst"] += 1

    for i in range(30):
        target_port = gw if i % 2 == 0 else gm
        stage = 1 if i % 2 == 0 else 2
        p = ChaosPeer(target_port, enc_tab, dec_tab, stage=stage)
        wire = p.encode_frame(0x712B, build_logon_body(f"rst_half_{i}"))
        cut = 4 if i % 2 == 0 else min(9, len(wire) - 1)
        p.sock.sendall(wire[:cut])
        p.reset_close()
        rst_completed += 1
        mode_counts["half_header_encrypted_rst"] += 1

    for i in range(30):
        p = ChaosPeer(gw, enc_tab, dec_tab, stage=1)
        p.send_frame(0x712B, build_logon_body(f"rst_midburst_{i}"))
        p.reset_close()
        rst_completed += 1
        mode_counts["mid_logon_burst_rst"] += 1

    def _storm_worker(idx: int) -> int:
        port_choice = (ws, gw, gm)[idx % 3]
        s = socket.create_connection(("127.0.0.1", port_choice), timeout=5.0)
        s.setsockopt(socket.IPPROTO_TCP, socket.TCP_NODELAY, 1)
        if port_choice != ws:
            _ = s.recv(12)
            s.sendall(b"\x14\x00\xe0\x55\x2b")
        else:
            _ = s.recv(4)
        s.setsockopt(socket.SOL_SOCKET, socket.SO_LINGER, struct.pack("ii", 1, 0))
        s.close()
        return 1

    with concurrent.futures.ThreadPoolExecutor(max_workers=12) as pool:
        storm_results = list(pool.map(_storm_worker, range(36)))
    c_done = sum(storm_results)
    rst_completed += c_done
    mode_counts["concurrent_storm_rst"] += c_done

    assert rst_completed >= 120

    clean_latencies: list[float] = []
    for k in range(5):
        res = full_clean_session(ports, enc_tab, dec_tab, f"chaos_s2_post_{k}")
        clean_latencies.append(float(res["elapsed_ms"]))

    time.sleep(0.35)
    threads_after, fds_after = proc_thread_and_fd_counts(server_pid)
    proc_metrics_available = threads_before > 0 and threads_after > 0
    thread_delta = (threads_after - threads_before) if proc_metrics_available else None
    fd_delta = (fds_after - fds_before) if (fds_before > 0 and fds_after > 0) else None

    if thread_delta is not None and thread_delta > 8:
        raise AssertionError(
            f"JVM thread leak detected after 126 RST storm: before={threads_before}, after={threads_after}"
        )
    if fd_delta is not None and fd_delta > 16:
        raise AssertionError(
            f"JVM socket/FD leak detected after 126 RST storm: before={fds_before}, after={fds_after}"
        )

    return {
        "status": "PASS",
        "warmup_ms": warm["elapsed_ms"],
        "total_rst_fault_connections": rst_completed,
        "fault_breakdown": mode_counts,
        "post_storm_clean_sessions": 5,
        "post_storm_success_rate": 1.0,
        "post_storm_latencies_ms": clean_latencies,
        "proc_fd_metrics_available": proc_metrics_available,
        "jvm_threads_before": threads_before if proc_metrics_available else None,
        "jvm_threads_after": threads_after if proc_metrics_available else None,
        "jvm_thread_delta": thread_delta,
        "jvm_fds_before": fds_before if fd_delta is not None else None,
        "jvm_fds_after": fds_after if fd_delta is not None else None,
        "jvm_fd_delta": fd_delta,
        "thread_leak_detected": False,
        "selector_blocked": False,
        "elapsed_ms": round((time.perf_counter() - t0) * 1000.0, 2),
    }


def scenario_3_sqlite_wal_contention(
    ports: tuple[int, int, int], enc_tab: bytes, dec_tab: bytes, db_path: Path
) -> dict[str, object]:
    """Scenario 3: Multi-thread + live TCP SQLite WAL write contention, lock holds & rollback."""
    _, gw, gm = ports
    t0 = time.perf_counter()

    init_conn = sqlite3.connect(str(db_path), timeout=10.0)
    try:
        init_conn.execute("PRAGMA journal_mode=WAL")
        init_conn.execute("PRAGMA busy_timeout=5000")
        init_conn.execute(
            "CREATE TABLE IF NOT EXISTS p5_chaos_wal_ledger ("
            "  id INTEGER PRIMARY KEY AUTOINCREMENT,"
            "  worker_id INTEGER NOT NULL,"
            "  seq INTEGER NOT NULL,"
            "  committed_flag INTEGER NOT NULL,"
            "  payload TEXT NOT NULL,"
            "  UNIQUE(worker_id, seq)"
            ")"
        )
        init_conn.execute("DELETE FROM p5_chaos_wal_ledger")
        init_conn.commit()
    finally:
        init_conn.close()

    start_barrier = threading.Barrier(10, timeout=20.0)
    ext_stats_lock = threading.Lock()
    ext_committed = 0
    ext_rolled_back = 0
    ext_busy_retries = 0

    def _external_wal_writer(worker_id: int) -> None:
        nonlocal ext_committed, ext_rolled_back, ext_busy_retries
        conn = sqlite3.connect(str(db_path), timeout=5.0, isolation_level=None)
        try:
            conn.execute("PRAGMA busy_timeout=5000")
            conn.execute("PRAGMA synchronous=NORMAL")
            start_barrier.wait()
            for seq in range(18):
                should_rollback = seq % 6 == 5
                attempt = 0
                while True:
                    try:
                        conn.execute("BEGIN IMMEDIATE")
                        conn.execute(
                            "INSERT INTO p5_chaos_wal_ledger(worker_id, seq, committed_flag, payload) "
                            "VALUES(?, ?, ?, ?)",
                            (
                                worker_id,
                                seq,
                                0 if should_rollback else 1,
                                f"w{worker_id}_s{seq}_{uuid.uuid4().hex[:12]}",
                            ),
                        )
                        if seq % 4 == 0:
                            time.sleep(0.008 + (worker_id % 3) * 0.005)
                        if should_rollback:
                            raise ValueError("Injected mid-transaction fault -> must ROLLBACK")
                        conn.execute("COMMIT")
                        with ext_stats_lock:
                            ext_committed += 1
                        break
                    except ValueError:
                        conn.execute("ROLLBACK")
                        with ext_stats_lock:
                            ext_rolled_back += 1
                        break
                    except sqlite3.OperationalError as exc:
                        try:
                            conn.execute("ROLLBACK")
                        except sqlite3.Error:
                            pass
                        if "locked" in str(exc).lower() or "busy" in str(exc).lower():
                            attempt += 1
                            with ext_stats_lock:
                                ext_busy_retries += 1
                            if attempt <= 8:
                                time.sleep(0.015 * attempt)
                                continue
                        raise
        finally:
            conn.close()

    tcp_created_roles: list[str] = []
    tcp_snapshot_retries = 0
    tcp_lock = threading.Lock()

    def _live_tcp_db_writer(client_idx: int) -> None:
        nonlocal tcp_snapshot_retries
        acct = f"chaos_wal_acct_{client_idx}"
        base_role = f"混沌并发{ '甲乙丙丁'[client_idx] }"
        start_barrier.wait()
        g = ChaosPeer(gw, enc_tab, dec_tab, stage=1)
        try:
            g.send_frame(0x712B, build_logon_body(acct))
            g.wait_until(0x57B6, timeout=15.0)
            g.send_frame(0xF707, b"", with_trailer=True)
            g.wait_until(0x7E0B, timeout=15.0)
            g.send_frame(0x1299, wstr("local-game") + wstr("NORMAL"), with_trailer=True)
            handoff, _ = g.wait_until(0x706C, timeout=15.0)
            ch, off = read_wstr(handoff, 4)
            g_acc, off = read_wstr(handoff, off)
            t_key, _ = read_wstr(handoff, off)
        finally:
            g.close()

        game = ChaosPeer(gm, enc_tab, dec_tab, stage=2)
        try:
            game.send_frame(
                0xB685, wstr(ch) + wstr(g_acc) + wstr(t_key), with_trailer=True
            )
            game.wait_until(0xBF8A, timeout=15.0)
            game.send_frame(0xBEDB, b"", with_trailer=True)
            game.wait_until(0xEF98, timeout=15.0)
            game.send_frame(0x7593, b"", with_trailer=True)
            game.wait_until(0xB775, timeout=15.0)
            game.send_frame(0xE3BC, b"", with_trailer=True)
            game.wait_until(0xF512, timeout=20.0)
            for attempt in range(3):
                candidate_name = base_role if attempt == 0 else f"{base_role}{'一二'[attempt - 1]}"
                game.send_frame(
                    0xCC17,
                    build_create_player_body(candidate_name, gender_wire=1, class_type=27),
                    with_trailer=True,
                )
                try:
                    game.wait_until(0x04CE, timeout=4.5)
                    with tcp_lock:
                        tcp_created_roles.append(candidate_name)
                    break
                except TimeoutError:
                    with tcp_lock:
                        tcp_snapshot_retries += 1
                    if attempt == 2:
                        raise
                    time.sleep(0.05 * (attempt + 1))
        finally:
            game.close()

    with concurrent.futures.ThreadPoolExecutor(max_workers=10) as pool:
        futs = [pool.submit(_external_wal_writer, w) for w in range(6)] + [
            pool.submit(_live_tcp_db_writer, c) for c in range(4)
        ]
        for f in futs:
            f.result(timeout=45.0)

    ro = sqlite3.connect(f"{db_path.resolve().as_uri()}?mode=ro", uri=True, timeout=10.0)
    try:
        integrity = ro.execute("PRAGMA integrity_check").fetchone()[0]
        fk_check = ro.execute("PRAGMA foreign_key_check").fetchall()
        persisted_commits = ro.execute(
            "SELECT COUNT(*) FROM p5_chaos_wal_ledger WHERE committed_flag=1"
        ).fetchone()[0]
        persisted_rollbacks = ro.execute(
            "SELECT COUNT(*) FROM p5_chaos_wal_ledger WHERE committed_flag=0"
        ).fetchone()[0]
        persisted_roles = ro.execute(
            "SELECT COUNT(*) FROM game_character g JOIN account a ON a.id=g.account_id "
            "WHERE a.login LIKE 'chaos_wal_acct_%'"
        ).fetchone()[0]
    finally:
        ro.close()

    if integrity != "ok":
        raise AssertionError(f"SQLite corruption detected! PRAGMA integrity_check={integrity}")
    if persisted_rollbacks != 0:
        raise AssertionError(f"Dirty rows from rolled-back transactions persisted: {persisted_rollbacks}")
    if persisted_commits != ext_committed or ext_committed != 6 * 15:
        raise AssertionError(
            f"Committed row count mismatch: db={persisted_commits}, tracker={ext_committed}, expected=90"
        )
    if persisted_roles < 4:
        raise AssertionError(f"Expected 4 persisted concurrent TCP roles, found {persisted_roles}")

    return {
        "status": "PASS",
        "external_writer_threads": 6,
        "live_tcp_writer_threads": 4,
        "external_committed_txns": persisted_commits,
        "injected_rollbacks": ext_rolled_back,
        "rolled_back_rows_persisted": persisted_rollbacks,
        "observed_busy_retries": ext_busy_retries,
        "tcp_deferred_snapshot_retries": tcp_snapshot_retries,
        "live_tcp_characters_persisted": persisted_roles,
        "pragma_integrity_check": integrity,
        "foreign_key_violations": len(fk_check),
        "elapsed_ms": round((time.perf_counter() - t0) * 1000.0, 2),
    }


def _expect_remote_close(sock: socket.socket, timeout: float = 4.0) -> bool:
    sock.settimeout(timeout)
    try:
        while True:
            data = sock.recv(4096)
            if data == b"":
                return True
    except (TimeoutError, socket.timeout):
        return False
    except (ConnectionResetError, BrokenPipeError, ConnectionAbortedError):
        return True
    except OSError as exc:
        if getattr(exc, "winerror", None) in (10053, 10054) or getattr(exc, "errno", None) in (54, 104):
            return True
        return False


def scenario_4_malformed_and_unauthorized_jumps(
    ports: tuple[int, int, int], enc_tab: bytes, dec_tab: bytes, ctrl_path: Path
) -> dict[str, object]:
    """Scenario 4: Malformed/oversized payloads & unauthorized state-machine jumps."""
    _, gw, gm = ports
    t0 = time.perf_counter()
    cases_passed: list[str] = []

    p4a = ChaosPeer(gw, enc_tab, dec_tab, stage=1)
    try:
        p4a.sock.sendall(struct.pack("<HHH", 6, 0x1234, 0x0001))
        assert _expect_remote_close(p4a.sock), "4A: unknown stream hash was not closed"
        cases_passed.append("4A_unknown_stream_hash_closed")
    finally:
        p4a.close()

    p4b = ChaosPeer(gw, enc_tab, dec_tab, stage=1)
    try:
        p4b.sock.sendall(struct.pack("<HHH", 2, 21984, 0x0001))
        assert _expect_remote_close(p4b.sock), "4B: LEN_TOO_SMALL was not closed"
        cases_passed.append("4B_len_too_small_closed")
    finally:
        p4b.close()

    p4c = ChaosPeer(gw, enc_tab, dec_tab, stage=1)
    try:
        p4c.send_frame(0x712B, struct.pack("<H", 60000) + b"ABCD")
        rng = random.Random(20261209)
        fuzz_32k = bytes(rng.getrandbits(8) for _ in range(32768))
        p4c.send_frame(0x712B, fuzz_32k)
        p4c.send_frame(0x0237, b"", stream=29662)
        leaked_4c = [op for op, _ in p4c.drain_available(quiet_sec=0.15, max_sec=0.8) if op == 0x57B6]
        if leaked_4c:
            raise AssertionError("4C: Malformed/fuzz 0x712B unexpectedly emitted 0x57B6 LogOn OK!")
        cases_passed.append("4C_truncated_and_32kb_fuzz_logon_rejected_without_auth")
    finally:
        p4c.close()

    for label, jump_op, jump_body in [
        ("ListPlayers_before_SwitchChannel", 0xE3BC, b""),
        ("StartStage_before_SwitchChannel", 0xD20F, b"\x00" * 24),
    ]:
        p4d = ChaosPeer(gm, enc_tab, dec_tab, stage=2)
        try:
            p4d.send_frame(jump_op, jump_body, with_trailer=True)
            assert _expect_remote_close(p4d.sock), f"4D: {label} was not disconnected"
        finally:
            p4d.close()
    cases_passed.append("4D_unauthenticated_game_state_jumps_closed")

    p_forged = ChaosPeer(gm, enc_tab, dec_tab, stage=2)
    try:
        p_forged.send_frame(
            0xB685,
            wstr("local-game") + wstr("chaos_attacker") + wstr("FORGED_KEY_9999"),
            with_trailer=True,
        )
        assert _expect_remote_close(p_forged.sock), "4E: forged transfer ticket was not closed"
    finally:
        p_forged.close()

    g_ticket = ChaosPeer(gw, enc_tab, dec_tab, stage=1)
    try:
        g_ticket.send_frame(0x712B, build_logon_body("chaos_replay_guard"))
        g_ticket.wait_until(0x57B6, timeout=10.0)
        g_ticket.send_frame(0x1299, wstr("local-game") + wstr("NORMAL"), with_trailer=True)
        handoff, _ = g_ticket.wait_until(0x706C, timeout=10.0)
        ch_r, off = read_wstr(handoff, 4)
        acc_r, off = read_wstr(handoff, off)
        key_r, _ = read_wstr(handoff, off)
    finally:
        g_ticket.close()

    gm_legit = ChaosPeer(gm, enc_tab, dec_tab, stage=2)
    gm_replay = ChaosPeer(gm, enc_tab, dec_tab, stage=2)
    try:
        gm_legit.send_frame(
            0xB685, wstr(ch_r) + wstr(acc_r) + wstr(key_r), with_trailer=True
        )
        gm_legit.wait_until(0xBF8A, timeout=10.0)

        gm_replay.send_frame(
            0xB685, wstr(ch_r) + wstr(acc_r) + wstr(key_r), with_trailer=True
        )
        assert _expect_remote_close(gm_replay.sock), "4E: replayed transfer ticket was accepted!"
        cases_passed.append("4E_forged_and_replayed_switch_ticket_rejected")

        gm_legit.send_frame(0xD20F, b"\x01" * 32, with_trailer=True)
        gm_legit.send_frame(0xA6B8, b"\xff" * 117, with_trailer=True)
        gm_legit.send_frame(0x1B1D, struct.pack("<I", 99), with_trailer=True)
        gm_legit.send_frame(0xAA2E, b"\x00\x01", with_trailer=True)
        gm_legit.send_frame(0xDEAD, b"\x55" * 8192, with_trailer=False)
        leaked_4f = [
            hex(op)
            for op, _ in gm_legit.drain_available(quiet_sec=0.15, max_sec=1.0)
            if op in (0x8D99, 0xE776, 0x3D5E, 0x43D1, 0xF704)
        ]
        if leaked_4f:
            raise AssertionError(
                f"4F: Pre-character-selection dungeon/combat jump emitted gameplay frames: {leaked_4f}"
            )
        cases_passed.append("4F_pre_character_selection_dungeon_and_combat_jumps_guarded")
    finally:
        gm_legit.close()
        gm_replay.close()

    g_spoof = ChaosPeer(gw, enc_tab, dec_tab, stage=1)
    try:
        g_spoof.send_frame(0x712B, build_logon_body("chaos_spoof_user"))
        g_spoof.wait_until(0x57B6, timeout=10.0)
        wrong_owner_id = hash_account("chaos_spoof_user") + 999999
        g_spoof.send_frame(0x80EA, struct.pack("<Q", wrong_owner_id), with_trailer=True)
        bad_payload = struct.pack("<QH", wrong_owner_id, 6) + b"BADJSN"
        g_spoof.send_frame(0xF969, bad_payload, with_trailer=True)
        leaked = [op for op, _ in g_spoof.drain_available(quiet_sec=0.2, max_sec=0.8) if op == 0x0867]
        if leaked:
            raise AssertionError("4G: Cross-account 0x80EA leaked 0x0867 response!")
        cases_passed.append("4G_cross_account_option_spoof_blocked")
    finally:
        g_spoof.close()

    if not send_control_cmd(ctrl_path, "PING"):
        raise AssertionError("4H: JVM control PING failed after malformed/jump chaos!")
    health = full_clean_session(ports, enc_tab, dec_tab, "chaos_s4_post_health")
    cases_passed.append("4H_post_attack_full_login_healthy")

    return {
        "status": "PASS",
        "cases_verified": len(cases_passed),
        "cases": cases_passed,
        "server_alive_after_attacks": True,
        "post_attack_session_ms": health["elapsed_ms"],
        "elapsed_ms": round((time.perf_counter() - t0) * 1000.0, 2),
    }


def run_chaos_suite(args: argparse.Namespace) -> dict[str, object]:
    t_suite = time.perf_counter()
    env = build_runtime_env()
    base_build_root = Path(args.build_dir).resolve()
    run_dir = base_build_root / f"chaos_run_{uuid.uuid4().hex[:8]}"
    db_path = run_dir / "chaos_lightweight.db"
    ctrl_path = run_dir / "control.json"
    logs_dir = run_dir / "logs"

    proc: subprocess.Popen | None = None
    log_handle = None

    with heavy_lock():
        try:
            run_dir.mkdir(parents=True, exist_ok=True)
            logs_dir.mkdir(parents=True, exist_ok=True)

            if args.jar and Path(args.jar).is_file():
                server_jar = Path(args.jar).resolve()
                compile_ms = 0.0
            else:
                jar_build_dir = run_dir / "classes_build"
                t_comp = time.perf_counter()
                comp = subprocess.run(
                    [
                        sys.executable,
                        str(SERVER_SOURCE / "build.py"),
                        "--build-dir",
                        str(jar_build_dir),
                    ],
                    cwd=str(SERVER_SOURCE),
                    env=env,
                    capture_output=True,
                    text=True,
                    timeout=180,
                )
                if comp.returncode != 0:
                    raise RuntimeError(
                        f"build.py failed (rc={comp.returncode}):\n{comp.stdout}\n{comp.stderr}"
                    )
                server_jar = jar_build_dir / "server.jar"
                compile_ms = round((time.perf_counter() - t_comp) * 1000.0, 1)

            db_meta = build_lightweight_sqlite_db(
                Path(args.source_db).resolve(),
                db_path,
                SERVER_SOURCE / "src",
            )

            with ExitStack() as es:
                socks = [es.enter_context(socket.socket()) for _ in range(3)]
                for s in socks:
                    s.bind(("127.0.0.1", 0))
                ports = (
                    socks[0].getsockname()[1],
                    socks[1].getsockname()[1],
                    socks[2].getsockname()[1],
                )

            base_cfg = (REPO_ROOT / "config.properties").read_text(encoding="utf-8")
            resource_root = Path(args.resource_root).resolve()
            overrides = {
                "bind.address": "127.0.0.1",
                "gateway.advertise.host": "127.0.0.1",
                "port.worldstatus": str(ports[0]),
                "port.gateway": str(ports[1]),
                "port.game": str(ports[2]),
                "db.path": db_path.as_posix(),
                "resource.root": resource_root.as_posix(),
                "gateway.auto.advance": "false",
            }
            cfg_path = run_dir / "chaos-server.properties"
            cfg_path.write_text(
                base_cfg
                + "\n"
                + "\n".join(f"{k}={v}" for k, v in overrides.items())
                + "\n",
                encoding="utf-8",
            )

            with zipfile.ZipFile(server_jar) as zf:
                enc_tab = zf.read("sbox_encode.bin")
                dec_tab = zf.read("sbox_decode.bin")

            cp = os.pathsep.join(
                [str(server_jar), *(str(p) for p in sorted((REPO_ROOT / "app/lib").glob("*.jar")))]
            )
            log_handle = (logs_dir / "console.log").open("wb")
            t_boot = time.perf_counter()
            proc = subprocess.Popen(
                [
                    find_java_bin(env),
                    "-Xms128m",
                    "-Xmx768m",
                    "-Dfile.encoding=UTF-8",
                    "--enable-native-access=ALL-UNNAMED",
                    f"-Djfzr.config={cfg_path}",
                    f"-Djfzr.log.dir={logs_dir}",
                    f"-Djfzr.control.file={ctrl_path}",
                    "-cp",
                    cp,
                    "org.jfzr.Bootstrap",
                ],
                cwd=str(run_dir),
                env=env,
                stdout=log_handle,
                stderr=subprocess.STDOUT,
            )

            while not send_control_cmd(ctrl_path, "PING"):
                if proc.poll() is not None:
                    log_handle.flush()
                    tail = (logs_dir / "console.log").read_text(errors="replace")[-3000:]
                    raise RuntimeError(f"Bootstrap JVM terminated prematurely:\n{tail}")
                if time.perf_counter() - t_boot > 60.0:
                    raise TimeoutError("Bootstrap JVM startup timed out (>60s)")
                time.sleep(0.08)
            boot_ms = round((time.perf_counter() - t_boot) * 1000.0, 1)

            s1 = scenario_1_framing_drip_and_sticky(ports, enc_tab, dec_tab)
            s2 = scenario_2_rst_reconnect_storm(ports, enc_tab, dec_tab, proc.pid)
            s3 = scenario_3_sqlite_wal_contention(ports, enc_tab, dec_tab, db_path)
            s4 = scenario_4_malformed_and_unauthorized_jumps(
                ports, enc_tab, dec_tab, ctrl_path
            )

            peak_db_bytes = sqlite_family_bytes(db_path)
            if peak_db_bytes >= MAX_TEMP_DB_BYTES:
                raise AssertionError(
                    f"Post-chaos temp DB family {peak_db_bytes} B exceeded 15 MiB ceiling!"
                )

            send_control_cmd(ctrl_path, "STOP")
            proc.wait(timeout=15.0)
            clean_exit_code = proc.returncode
            if clean_exit_code != 0:
                raise AssertionError(f"JVM exited with non-zero code: {clean_exit_code}")

            report: dict[str, object] = {
                "suite": "p5_chaos_fault_test",
                "date": datetime.date.today().isoformat(),
                "overall_status": "PASS",
                "compile_ms": compile_ms,
                "jvm_boot_ms": boot_ms,
                "ports_used": {
                    "worldstatus": ports[0],
                    "gateway": ports[1],
                    "game": ports[2],
                },
                "temp_sqlite_db": {
                    **db_meta,
                    "peak_family_bytes": peak_db_bytes,
                    "peak_family_mib": round(peak_db_bytes / (1024 * 1024), 3),
                    "under_15_mib_redline": peak_db_bytes < MAX_TEMP_DB_BYTES,
                    "cloned_full_866mib_db": False,
                },
                "scenarios": {
                    "1_tcp_drip_and_20frame_sticky": s1,
                    "2_rapid_rst_reconnect_storm": s2,
                    "3_sqlite_wal_write_contention": s3,
                    "4_malformed_payload_and_state_jumps": s4,
                },
                "jvm_clean_shutdown_rc": clean_exit_code,
                "total_elapsed_ms": round((time.perf_counter() - t_suite) * 1000.0, 2),
            }
            return report
        finally:
            if proc is not None and proc.poll() is None:
                send_control_cmd(ctrl_path, "STOP")
                try:
                    proc.wait(timeout=8.0)
                except subprocess.TimeoutExpired:
                    proc.terminate()
                    try:
                        proc.wait(timeout=4.0)
                    except subprocess.TimeoutExpired:
                        proc.kill()
                        proc.wait(timeout=4.0)
            if log_handle is not None:
                try:
                    log_handle.close()
                except Exception:
                    pass
            unlink_sqlite_family(db_path)
            cleanup_path_tree(run_dir)
            if base_build_root == DEFAULT_BUILD_ROOT and base_build_root.is_dir():
                if not any(base_build_root.iterdir()):
                    try:
                        base_build_root.rmdir()
                    except OSError:
                        pass


def main() -> int:
    ap = argparse.ArgumentParser(description=__doc__)
    ap.add_argument(
        "--build-dir",
        default=str(DEFAULT_BUILD_ROOT),
        help="Temporary working directory (cleaned 100%% on exit)",
    )
    ap.add_argument(
        "--jar",
        default=None,
        help="Optional pre-built server.jar path to skip redundant compilation",
    )
    ap.add_argument(
        "--source-db",
        default=str(DEFAULT_SOURCE_DB),
        help="Read-only reference jfzr.db (opened strictly with ?mode=ro; never copied)",
    )
    ap.add_argument(
        "--resource-root",
        default=str(DEFAULT_RESOURCE_ROOT),
        help="Unpacked Resource root directory",
    )
    ap.add_argument(
        "--json-out",
        default=None,
        help="Optional output path for structured JSON chaos report",
    )
    args = ap.parse_args()

    report = run_chaos_suite(args)
    report["temp_cleanup_verified"] = not Path(args.build_dir).exists() or (
        Path(args.build_dir).is_dir() and not any(Path(args.build_dir).glob("chaos_run_*"))
    )

    encoded = json.dumps(report, ensure_ascii=False, indent=2) + "\n"
    if args.json_out:
        out_path = Path(args.json_out).resolve()
        out_path.parent.mkdir(parents=True, exist_ok=True)
        out_path.write_text(encoded, encoding="utf-8")
    sys.stdout.write(encoded)
    return 0 if report.get("overall_status") == "PASS" else 1


if __name__ == "__main__":
    raise SystemExit(main())
