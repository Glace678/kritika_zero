"""Local, disposable end-to-end gameplay verification. Never connects to a game host off loopback.
Normal role creation, two dungeons, legitimate rewards and saved progress; not a Windows UI test.
"""

import argparse
import json
import os
import shutil
import socket
import select
import sqlite3
import struct
import subprocess
import sys
import time
import zipfile
from pathlib import Path

ROOT = Path(__file__).resolve().parents[1]
SER = ROOT.parent


def item_hash(text: str) -> int:
    h = 0
    for ch in text:
        if ord(ch) == 0:
            break
        h = (h * 65599 + ord(ch)) & 0xFFFFFFFF
    return h


def op_hash16(text: str) -> int:
    h = 0
    for ch in text:
        h = ((ord(ch) % 31) + h * 31) % 64000000
    return h & 0xFFFF


def wstr(text: str) -> bytes:
    raw = text.encode("utf-16le") + b"\x00\x00"
    return struct.pack("<H", len(raw) // 2) + raw


def read_wstr(buf: bytes, off: int = 0):
    n = struct.unpack_from("<H", buf, off)[0]
    raw = buf[off + 2 : off + 2 + n * 2]
    assert len(raw) == n * 2 and n >= 1 and raw[-2:] == b"\x00\x00", (off, n, len(buf))
    return raw[:-2].decode("utf-16le"), off + 2 + n * 2


def narrow(text: str) -> bytes:
    raw = text.encode("latin1") + b"\x00"
    return struct.pack("<H", len(raw)) + raw


class Cipher:
    def __init__(self, table: bytes, key: int):
        self.table = table
        self.counter = key & 0xFFFFFFFF

    def apply(self, data: bytes) -> bytes:
        res = bytearray(data)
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


class Peer:
    def __init__(self, port: int, enc_tab: bytes, dec_tab: bytes, stage=None):
        self.sock = socket.create_connection(("127.0.0.1", port), timeout=15)
        self.sock.settimeout(15)
        self.enc = self.dec = None
        self.seq = 1
        if stage is not None:
            op, body = self.read()
            assert op == 0x945D and len(body) == 24, (hex(op), len(body))
            gst, enc, dec = struct.unpack_from("<III", body)
            assert gst == stage, (gst, stage)
            self.enc = Cipher(enc_tab, dec)
            self.dec = Cipher(dec_tab, enc)

    def _exact(self, n: int) -> bytes:
        out = bytearray()
        while len(out) < n:
            chunk = self.sock.recv(n - len(out))
            if not chunk:
                raise EOFError("connection closed")
            out.extend(chunk)
        return bytes(out)

    def read(self, timeout=15):
        self.sock.settimeout(timeout)
        hdr = self._exact(4)
        size, stream = struct.unpack("<HH", hdr)
        assert 6 <= size <= 65535 and stream in (21984, 29662, 64682), (size, stream)
        raw = hdr + self._exact(size - 4)
        if self.dec:
            raw = self.dec.apply(raw)
        frame = (struct.unpack_from("<H", raw, 4)[0], raw[6:])
        listener = getattr(self, "on_frame", None)
        if listener:
            listener(*frame)
        return frame

    def send(self, op: int, body: bytes = b"", with_trailer: bool = True):
        if with_trailer:
            body = body + bytes([self.seq & 0xFF, 0xAA, 0x55])
            self.seq += 1
        raw = struct.pack("<HHH", len(body) + 6, 21984, op) + body
        if self.enc:
            raw = self.enc.apply(raw)
        self.sock.sendall(raw)

    def drain(self, quiet_sec: float = 0.25, max_sec: float = 4.0):
        frames = []
        deadline = time.monotonic() + max(3.0, max_sec)
        while (left := deadline - time.monotonic()) > 0:
            if not select.select([self.sock], [], [], min(max(0.75, quiet_sec), left))[0]:
                break
            frames.append(self.read(timeout=10))  # read started frames to completion
        return frames

    def until(self, expected: int, timeout: float = 20.0):
        frames = []
        deadline = time.monotonic() + timeout
        while time.monotonic() < deadline:
            op, body = self.read(timeout=max(0.1, deadline - time.monotonic()))
            frames.append((op, body))
            if op == expected:
                return body, frames
        raise AssertionError(
            f"Timeout waiting for 0x{expected:04X}; got {[hex(o) for o, _ in frames[-20:]]}"
        )

    def close(self):
        try:
            self.sock.close()
        except Exception:
            pass


def build_start_stage(
    stage_id: str,
    difficulty: int = 1,
    first_entry: bool = False,
    gate_name: str = "",
    restart: bool = False,
) -> bytes:
    return (
        struct.pack("<IIB", item_hash(stage_id), difficulty, 1 if first_entry else 0)
        + wstr(gate_name)
        + struct.pack("<BBBBII", 1 if restart else 0, 0, 0, 0, 0, 0)
    )


def build_hit(target_serial: int, attacker_serial: int, damage: int) -> bytes:
    rec = bytearray(109)
    struct.pack_into("<I", rec, 8, target_serial & 0xFFFFFFFF)
    struct.pack_into("<I", rec, 12, attacker_serial & 0xFFFFFFFF)
    struct.pack_into("<i", rec, 44, -abs(damage))
    return struct.pack("<II", 960267203, 1) + bytes(rec)


def parse_ground_loot_serials(body: bytes):
    # GroundLootCodec.drops format: u16 38690, u16 14652, u32 count, items...
    # Safer: inspect DB for exact ground serials OR check count here.
    t1, t2, count = struct.unpack_from("<HHI", body, 0)
    assert t1 == 38690 and t2 == 14652, (t1, t2)
    return count


def parse_spawn_npcs(frames):
    npcs = []
    for op, body in frames:
        if op == 0xF704 and len(body) >= 36:
            reg_idx, serial, master = struct.unpack_from("<III", body, 0)
            max_hp, hp = struct.unpack_from("<QQ", body, 20)
            npcs.append(("pop", serial, reg_idx, max_hp, hp, ""))
        elif op == 0x6D54:
            off = 0
            npc_id, off = read_wstr(body, off)
            for _ in range(3):
                _, off = read_wstr(body, off)
            serial = struct.unpack_from("<I", body, off)[0]
            hp = struct.unpack_from("<Q", body, off + 16)[0]
            max_hp = struct.unpack_from("<Q", body, off + 28)[0]
            npcs.append(("wave", serial, -1, max_hp, hp, npc_id))
    return npcs


def build_create_player(name: str, gender_wire: int, class_type: int) -> bytes:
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
    for i, s in enumerate(slots):
        out.extend(
            struct.pack(
                "<HH", op_hash16(f"item_{i}"), op_hash16("Apple::CustomizingData::CustomizingPartData")
            )
        )
        out.extend(wstr(s))
        out.extend(bytes([0, 0, 0]))
    out.extend(struct.pack("<I", 0))
    return bytes(out)


def send_control(ctrl_path: Path, verb: str) -> bool:
    if not ctrl_path.exists():
        return False
    st = json.loads(ctrl_path.read_text(encoding="utf-8"))
    try:
        with socket.create_connection(("127.0.0.1", int(st["port"])), timeout=2) as s:
            s.settimeout(3)
            s.sendall(f"{verb} {st['token']}\n".encode("ascii"))
            reply = s.recv(128).decode("ascii", errors="replace").strip()
            return reply == f"OK {st['pid']}"
    except Exception:
        return False


def backup_sqlite(src: Path, dst: Path):
    dst.parent.mkdir(parents=True, exist_ok=True)
    if dst.exists():
        raise FileExistsError("use a fresh test directory; no existing database will be replaced")
    scon = sqlite3.connect(f"file:{src.resolve()}?mode=ro", uri=True, timeout=10)
    dcon = sqlite3.connect(str(dst), timeout=10)
    try:
        scon.backup(dcon)
        dcon.commit()
    finally:
        dcon.close()
        scon.close()


def login_game(enc_tab, dec_tab, account, ws=4333, gw=4332, gm=4331, *, credential=""):
    w = Peer(ws, enc_tab, dec_tab)
    op, body = w.read()
    assert op == 0xFF6D
    w.close()

    g = Peer(gw, enc_tab, dec_tab, stage=1)
    g.send(0x712B, wstr(account) + wstr("") + narrow(credential) + b"\x00\x00" + narrow(""), with_trailer=False)
    g.until(0x57B6)
    g.send(0xF707, b"")
    g.until(0x7E0B)
    g.send(0x1299, wstr("local-game") + wstr("NORMAL"))
    handoff, _ = g.until(0x706C)
    channel, off = read_wstr(handoff, 4)
    grant_account, off = read_wstr(handoff, off)
    transfer_key, _ = read_wstr(handoff, off)
    assert grant_account == account
    g.close()

    game = Peer(gm, enc_tab, dec_tab, stage=2)
    game.send(0xB685, wstr(channel) + wstr(grant_account) + wstr(transfer_key))
    game.until(0xBF8A)
    game.send(0xBEDB, b"")
    game.until(0xEF98)
    # Select from the authenticated account roster first; shop requests belong to a selected role.
    game.send(0xE3BC, b"")
    # ResetTransformNpc ends the live login burst; SyncPlantInfos was replay-only.
    _, tail_frames = game.until(0x63E2, timeout=40)
    return game, tail_frames


def check_no_empty_f5f6(frames, phase: str):
    for op, body in frames:
        if op == 0xF5F6:
            p_id, off = read_wstr(body, 0)
            t_id, _ = read_wstr(body, off)
            assert t_id != "", f"[{phase}] Server emitted EMPTY 0xF5F6 SetTutorial for {p_id!r}!"


def get_f5f6(frames):
    out = []
    for op, body in frames:
        if op == 0xF5F6:
            p_id, off = read_wstr(body, 0)
            t_id, _ = read_wstr(body, off)
            out.append((p_id, t_id))
    return out


def find_java():
    if os.name == "nt":
        bundled = SER / "runtime/bin/java.exe"
        if bundled.is_file():
            return str(bundled)
    jdk = os.environ.get("JAVA_HOME")
    if jdk:
        exe = Path(jdk) / "bin" / ("java.exe" if os.name == "nt" else "java")
        if exe.is_file():
            return str(exe)
    java = shutil.which("java")
    if not java:
        raise SystemExit("Java 21+ runtime required")
    return java


def resolve_resource_root(cli_root):
    candidates = []
    if cli_root:
        candidates.append(Path(cli_root))
    env_root = os.environ.get("JFZR_RESOURCE_ROOT")
    if env_root:
        candidates.append(Path(env_root))
    if len(SER.parents) >= 2:
        candidates.append(SER.parents[1] / "Resource")
    candidates.append(SER / "resource-minimal")
    for c in candidates:
        if (c / "Common/Database/DBList.xml").is_file():
            return c.resolve()
    raise SystemExit(
        "Cannot locate Resource root containing Common/Database/DBList.xml; pass --resource-root"
    )


if __name__ == "__main__":
    from single_journey_e2e import main

    main()
