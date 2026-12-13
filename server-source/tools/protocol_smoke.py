"""Real TCP protocol checks against a running local server (creates a test account)."""

import argparse
import json
import socket
import struct
import time
import zipfile
from pathlib import Path

ROOT = Path(__file__).resolve().parents[1]
with zipfile.ZipFile(ROOT / "build/server.jar") as archive:
    ENCODE = archive.read("sbox_encode.bin")
    DECODE = archive.read("sbox_decode.bin")


class Cipher:
    def __init__(self, table, key):
        self.table, self.counter = table, key & 0xFFFFFFFF

    def apply(self, data):
        result = bytearray(data)
        for i in range(4, len(result)):
            c = self.counter
            row = (
                c
                + 4
                + ((73 * ((c >> 8) & 255)) ^ 21)
                + ((73 * ((c >> 16) & 255)) ^ 21)
                + ((73 * ((c >> 24) & 255)) ^ 21)
            ) & 255
            result[i] = self.table[(row << 8) + result[i]]
            self.counter = (c + 1) & 0xFFFFFFFF
        return bytes(result)


def wstr(text):
    raw = text.encode("utf-16le") + b"\0\0"
    return struct.pack("<H", len(raw) // 2) + raw


def narrow(text):
    raw = text.encode("latin1") + b"\0"
    return struct.pack("<H", len(raw)) + raw


class Peer:
    def __init__(self, port, stage=None):
        self.socket = socket.create_connection(("127.0.0.1", port), timeout=10)
        self.socket.settimeout(10)
        self.enc = self.dec = None
        if stage is not None:
            op, body = self.read()
            assert op == 0x945D and len(body) == 24, ("handshake", op, len(body))
            gst, enc, dec = struct.unpack_from("<III", body)
            assert gst == stage, (gst, stage)
            self.enc, self.dec = Cipher(ENCODE, dec), Cipher(DECODE, enc)

    def exact(self, size):
        result = b""
        while len(result) < size:
            chunk = self.socket.recv(size - len(result))
            if not chunk:
                raise EOFError("connection closed")
            result += chunk
        return result

    def read(self):
        header = self.exact(4)
        size, stream = struct.unpack("<HH", header)
        assert 6 <= size <= 65535 and stream in (21984, 29662, 64682), (size, stream)
        raw = header + self.exact(size - 4)
        if self.dec:
            raw = self.dec.apply(raw)
        return struct.unpack_from("<H", raw, 4)[0], raw[6:]

    def frame(self, op, body=b""):
        raw = struct.pack("<HHH", len(body) + 6, 21984, op) + body
        return self.enc.apply(raw) if self.enc else raw

    def send(self, op, body=b"", fragmented=False):
        raw = self.frame(op, body)
        if fragmented:
            for start, end in [(0, 1), (1, 3), (3, 5), (5, len(raw))]:
                self.socket.sendall(raw[start:end])
                time.sleep(0.025)
        else:
            self.socket.sendall(raw)

    def until(self, expected, seconds=20):
        seen = []
        deadline = time.monotonic() + seconds
        while time.monotonic() < deadline:
            op, body = self.read()
            seen.append(f"0x{op:04X}")
            if op == expected:
                return body, seen
        raise AssertionError((hex(expected), seen))

    def close(self):
        self.socket.close()


def check_optional_role_selection(args, game, checks):
    selected = []
    if args.select_from_db:
        import sqlite3

        with sqlite3.connect(
            "file:" + str(Path(args.select_from_db).resolve()) + "?mode=ro", uri=True
        ) as db:
            name = db.execute(
                "SELECT g.name FROM game_character g JOIN account a ON a.id=g.account_id WHERE a.login=? ORDER BY g.slot_index LIMIT 1",
                (args.account,),
            ).fetchone()[0]
        game.send(0x8CAF, wstr(name))
        # All frames 59..147 are generated from the selected character and SDB rules.
        end = next(
            int(line.split("\t")[1])
            for line in (ROOT / "src/main/resources/server_frame_schedule.tsv").read_text().splitlines()
            if line.startswith("147\t")
        )
        _, selected = game.until(end, seconds=40)
        assert all(op in selected for op in ["0x3B88", "0xDD48", "0xF624"]), (
            "missing character state",
            selected,
        )
        checks.append("SelectPlayer -> complete character data and inventory capacity sequence")
    return selected


def summarize_playback(args, checks, sequence, game_sequence, roles, selected):
    result = {
        "passed": len(checks),
        "checks": checks,
        "account": args.account,
        "gateway_opcodes": sequence,
        "game_opcodes": game_sequence,
        "role_and_tail_opcodes": roles,
        "selection_opcodes": selected,
    }
    print(json.dumps(result, ensure_ascii=True, indent=2))
    if args.output:
        Path(args.output).write_text(json.dumps(result, ensure_ascii=False, indent=2), encoding="utf-8")


def run(args):
    checks = []
    world = Peer(args.world)
    op, body = world.read()
    assert op == 0xFF6D and "127.0.0.1".encode("utf-16le") in body
    world.close()
    checks.append("WorldInfo")
    gate = Peer(args.gateway, 1)
    checks.append("gateway handshake")
    login = wstr(args.account) + wstr("") + narrow("") + b"\0\0" + narrow("")
    gate.send(0x712B, login, fragmented=True)
    _, sequence = gate.until(0x57B6)
    checks.append("fragmented encrypted LogOn -> 57B6")
    gate.socket.sendall(
        gate.frame(0x7D77, b"\0\0\0") + gate.frame(0x80EA, b"\0\0\0") + gate.frame(0xF707, b"\0\0\0")
    )
    _, seen = gate.until(0x7E0B)
    sequence += seen
    checks.append("coalesced requests -> ChannelList")
    gate.send(0x1299, wstr("1"))
    _, seen = gate.until(0x706C)
    sequence += seen
    checks.append("RequestSwitchChannel -> AllowSwitchChannel")
    game = Peer(args.game, 2)
    checks.append("game handshake")
    game.send(0xB685, wstr("local-game") + wstr(args.account) + wstr("probe") + b"\0\0\0")
    _, game_sequence = game.until(0xBF8A)
    checks.append("game SwitchChannel -> BF8A")
    game.send(0xBEDB, b"\x01\x2a\x5b")
    game.until(0xEF98)
    game.send(0x7593, b"\x02\x95\xfd")
    game.until(0xB775)
    game.send(0xE3BC, b"\x03\xe3\xbd")
    # Final login tail is generated only after role list construction succeeds.
    _, roles = game.until(0xF512, seconds=40)
    checks.append("second password / products / ListPlayers -> complete login tail")
    selected = check_optional_role_selection(args, game, checks)
    game.close()
    gate.close()
    gate = Peer(args.gateway, 1)
    gate.send(0x712B, login)
    gate.until(0x57B6)
    gate.close()
    checks.append("reconnect resets cipher and accepts same account")
    bad = Peer(args.gateway, 1)
    bad.socket.sendall(struct.pack("<HHH", 6, 1234, 1))
    assert bad.socket.recv(1) == b"", "invalid stream must disconnect"
    bad.close()
    checks.append("invalid stream rejected")
    summarize_playback(args, checks, sequence, game_sequence, roles, selected)


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--world", type=int, default=4333)
    parser.add_argument("--gateway", type=int, default=4332)
    parser.add_argument("--game", type=int, default=4331)
    parser.add_argument("--account", default="2592666767")
    parser.add_argument("--output")
    parser.add_argument(
        "--select-from-db", help="Private test database used to select its first character"
    )
    run(parser.parse_args())
