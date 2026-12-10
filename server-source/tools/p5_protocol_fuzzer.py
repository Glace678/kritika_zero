#!/usr/bin/env python3
"""
Phase 5 (S03) Defensive Parser Robustness Suite for kritika_zero.

Strictly local defensive QA tool targeting kritika_zero's own decoders and router
(in-process + 127.0.0.1 ephemeral loopback socket ONLY; contains zero external
network or offensive functionality).

Generates >= 50,000 adversarial & valid frames across 8 categories (56,000 in-process
+ 2,048 127.0.0.1 loopback TCP frames = 58,048 frames by default) and verifies:
  - 0 uncaught exceptions
  - 0 OutOfMemoryError
  - 0 connection hangs
"""

from __future__ import annotations

import argparse
import json
import os
import random
import shutil
import struct
import subprocess
import sys
import tempfile
from pathlib import Path
from typing import Dict, List, Tuple

STREAM_NET = 0x55E0  # FrameCodec.HASH_NETSTREAM (21984)
P5_UPLINK_OPCODES = [
    0xC452,
    0x3213,
    0x0F06,
    0x2483,
    0x12A6,
    0xF391,
    0x2A79,
    0xE95A,
    0xA1F5,
    0xBD4D,
    0xC356,
    0x29DD,
]
LEGACY_SCALAR_STRUCTURED_OPCODES = [0xC356, 0xD479, 0x2465, 0x9566, 0x64E7]


def hash16(text: str) -> int:
    acc = 0
    for ch in text:
        acc = (acc * 31 + (ord(ch) % 31)) % 64_000_000
    return acc & 0xFFFF


def compute_uplink_crc16(opcode: int, raw_body: bytes, seq: int) -> int:
    total_len = 6 + len(raw_body) + 3
    header_and_body = struct.pack("<HHH", total_len, STREAM_NET, opcode & 0xFFFF) + raw_body + bytes([seq & 0xFF])
    crc = 0
    for byte_val in header_and_body:
        crc = (crc ^ (byte_val << 8)) & 0xFFFF
        for _ in range(8):
            if crc & 0x8000:
                crc = ((crc << 1) ^ 0x8005) & 0xFFFF
            else:
                crc = (crc << 1) & 0xFFFF
    return crc


def pack_wstr(text: str) -> bytes:
    encoded = text.encode("utf-16le")
    units_with_null = (len(encoded) // 2) + 1
    return struct.pack("<H", units_with_null) + encoded + b"\x00\x00"


def pack_framed(opcode: int, body: bytes, stream: int = STREAM_NET, override_len: int | None = None) -> bytes:
    total_len = override_len if override_len is not None else (6 + len(body))
    return struct.pack("<HHH", total_len & 0xFFFF, stream & 0xFFFF, opcode & 0xFFFF) + body


def build_valid_payload(rng: random.Random, opcode: int, with_crc: bool = True) -> bytes:
    if opcode == 0xC452:
        raw = pack_wstr(f"PetFood_Auto_{rng.randint(1, 99):02d}")
    elif opcode == 0x3213:
        raw = struct.pack(
            "<HHBIIB",
            hash16("ItemLockInfo"),
            49322,
            rng.choice([0, 1]),
            0,
            rng.choice([0, 3]),
            rng.choice([0, 1]),
        )
    elif opcode == 0x0F06:
        raw = struct.pack("<ii", 0, 8)
    elif opcode == 0x2483:
        raw = (
            struct.pack("<iHHI", rng.randint(0, 3), hash16("RegistSlotInfos"), 14652, 1)
            + struct.pack("<HHii", hash16("item_0"), 45978, 1, rng.choice([2, 5]))
        )
    elif opcode == 0x12A6:
        raw = pack_wstr("Sub_Normal_Character") + bytes([rng.choice([0, 1])])
    elif opcode == 0xF391:
        raw = pack_wstr(rng.choice(["ShadowBlade", "RivalFighter"]))
    elif opcode == 0x2A79:
        raw = pack_wstr("RivalFighter")
    elif opcode == 0xE95A:
        raw = pack_wstr("ShadowBlade") + pack_wstr("Arena spar note")
    elif opcode in (0xA1F5, 0xBD4D):
        raw = struct.pack("<II", 0, rng.randint(1, 50))
    elif opcode == 0xC356:
        raw = b""
    elif opcode == 0x29DD:
        raw = struct.pack("<I", rng.randint(1000, 9000))
    else:
        raw = b""

    if not with_crc:
        return raw
    seq = rng.randint(0, 255)
    crc = compute_uplink_crc16(opcode, raw, seq)
    return raw + bytes([seq, (crc >> 8) & 0xFF, crc & 0xFF])


def generate_corpus(seed: int, per_category: int) -> Tuple[List[Tuple[int, int, bytes]], Dict[str, int]]:
    rng = random.Random(seed)
    records: List[Tuple[int, int, bytes]] = []
    counts = {
        "zero_and_truncated_frames": per_category,
        "oversized_length_prefix": per_category,
        "negative_and_oversized_array_counts": per_category,
        "malformed_utf16le_strings": per_category,
        "unauth_out_of_order_state_machine": per_category,
        "corrupted_crc16_and_tag_mismatch": per_category,
        "random_bitflip_and_havoc_mutations": per_category,
        "interleaved_valid_authenticated_frames": per_category,
    }

    # Category 1: 0-byte frames, <6B headers, truncated bodies, invalid stream magic
    for idx in range(per_category):
        mode = idx % 5
        op = rng.choice(P5_UPLINK_OPCODES)
        if mode == 0:
            frame = b"" if (idx % 2 == 0) else os.urandom(rng.randint(1, 5))
        elif mode == 1:
            frame = struct.pack("<HHH", rng.randint(0, 5), STREAM_NET, op)
        elif mode == 2:
            frame = struct.pack("<HHH", 32, STREAM_NET, op) + b"\x01\x02\x03"
        elif mode == 3:
            frame = pack_framed(op, b"\x05\x00\x41", stream=0x1234 if idx % 3 == 0 else STREAM_NET)
        else:
            valid_body = build_valid_payload(rng, op, with_crc=False)
            cut = max(0, len(valid_body) - rng.randint(1, max(1, len(valid_body))))
            frame = pack_framed(op, valid_body[:cut])
        records.append((1, 1, frame))

    # Category 2: Oversized length prefix & P5 >2048B payload cap attacks
    for idx in range(per_category):
        op = rng.choice(P5_UPLINK_OPCODES)
        if idx % 3 == 0:
            # Declared huge length header (> 4096 maxFrameBytes) with tiny actual bytes
            frame = pack_framed(op, b"\x00" * 16, override_len=rng.randint(4097, 65535))
        elif idx % 3 == 1:
            # Valid FrameCodec frame (<= 4096) but > 2048B P5DecodeGuard cap
            big_body = b"\x41" * rng.randint(2050, 3000)
            frame = pack_framed(op, big_body)
        else:
            # Huge UTF-16LE declared char count (e.g. 60000 chars) inside small frame
            str_op = rng.choice([0xC452, 0x12A6, 0xF391, 0x2A79, 0xE95A])
            body = struct.pack("<H", rng.randint(256, 65535)) + b"ABCD"
            frame = pack_framed(str_op, body)
        records.append((2, 1, frame))

    # Category 3: Negative (0xFFFFFFFF / 0x80000000) & oversized container element counts
    for idx in range(per_category):
        bad_count = rng.choice([0xFFFFFFFF, 0x80000000, 0x7FFFFFFF, 65536, 1024, 33])
        preset_idx = rng.randint(0, 7) if idx % 2 == 0 else -1
        body = struct.pack("<iHHI", preset_idx, hash16("RegistSlotInfos"), 14652, bad_count)
        records.append((3, 1, pack_framed(0x2483, body)))

    # Category 4: Odd-length UTF-16LE, missing NUL terminators, unpaired surrogates, embedded NUL/control chars
    for idx in range(per_category):
        str_op = rng.choice([0xC452, 0x12A6, 0xF391, 0x2A79, 0xE95A])
        sub = idx % 5
        if sub == 0:
            body = struct.pack("<H", 0)
        elif sub == 1:
            # Odd truncated UTF-16LE byte tail
            body = struct.pack("<H", 4) + b"A\x00B\x00C"
        elif sub == 2:
            # Missing 0x0000 terminator
            body = struct.pack("<H", 3) + b"A\x00B\x00C\x00"
        elif sub == 3:
            # Unpaired high/low UTF-16 surrogate
            surrogate = rng.choice([0xD800, 0xDBFF, 0xDC00, 0xDFFF])
            body = struct.pack("<HHH", 2, surrogate, 0)
        else:
            # Embedded NUL or ASCII control char
            ctrl = rng.choice([0x00, 0x01, 0x07, 0x1B, 0x7F])
            body = struct.pack("<HHHH", 3, ord("A"), ctrl, 0)
        if str_op == 0x12A6:
            body += b"\x01"
        records.append((4, 1, pack_framed(str_op, body)))

    # Category 5: Out-of-order state machine (unauthenticated pre-login session sending privileged C2S opcodes)
    for _ in range(per_category):
        op = rng.choice(P5_UPLINK_OPCODES)
        records.append((5, 0, pack_framed(op, build_valid_payload(rng, op, with_crc=True))))

    # Category 6: Corrupted CRC-16 trailers, mismatched struct field/type tags, out-of-range scalars
    for idx in range(per_category):
        sub = idx % 4
        if sub == 0:
            op = rng.choice(P5_UPLINK_OPCODES)
            valid = bytearray(build_valid_payload(rng, op, with_crc=True))
            valid[-1] ^= rng.randint(1, 255)
            frame = pack_framed(op, bytes(valid))
        elif sub == 1:
            # Wrong field tag or type tag on RequestItemLockState
            ft = 0xDEAD if idx % 2 == 0 else hash16("ItemLockInfo")
            tt = 49322 if ft == 0xDEAD else 0xBEEF
            frame = pack_framed(0x3213, struct.pack("<HHBIIB", ft, tt, 1, 0, 0, 1))
        elif sub == 2:
            # Out-of-range bank gold / category / bool8 / trailing bytes
            frame = pack_framed(0xA1F5, struct.pack("<II", 99, 0))
        else:
            # Trailing 2 garbage bytes
            op = rng.choice(P5_UPLINK_OPCODES)
            frame = pack_framed(op, build_valid_payload(rng, op, with_crc=False) + b"\xFE\xED")
        records.append((6, 1, frame))

    # Category 7: Random bit-flip & havoc mutations across P5 + NativeScalar + NativeStructured opcodes
    all_ops = P5_UPLINK_OPCODES + LEGACY_SCALAR_STRUCTURED_OPCODES + [0x0000, 0x7FFF, 0xFFFF]
    for _ in range(per_category):
        op = rng.choice(all_ops)
        if op in P5_UPLINK_OPCODES and rng.random() < 0.6:
            mut = bytearray(build_valid_payload(rng, op, with_crc=rng.choice([True, False])))
            if mut:
                flips = rng.randint(1, min(6, len(mut)))
                for _ in range(flips):
                    pos = rng.randrange(len(mut))
                    mut[pos] ^= 1 << rng.randint(0, 7)
            body = bytes(mut)
        else:
            body = bytes(rng.getrandbits(8) for _ in range(rng.randint(0, 96)))
        records.append((7, rng.choice([0, 1]), pack_framed(op, body)))

    # Category 8: Interleaved valid authenticated P5 frames verifying parser recovery & state continuity
    for _ in range(per_category):
        op = rng.choice(P5_UPLINK_OPCODES)
        records.append((8, 1, pack_framed(op, build_valid_payload(rng, op, with_crc=True))))

    rng.shuffle(records)
    return records, counts


def write_corpus_file(path: Path, records: List[Tuple[int, int, bytes]]) -> int:
    total_bytes = 0
    with path.open("wb") as fh:
        for cat, auth, frame in records:
            rec = struct.pack("<BBI", cat & 0xFF, auth & 0xFF, len(frame)) + frame
            fh.write(rec)
            total_bytes += len(rec)
    return total_bytes


def main() -> int:
    parser = argparse.ArgumentParser(description="Defensive Parser Robustness Suite for kritika_zero")
    parser.add_argument("--per-category", type=int, default=7000, help="In-process frames per category (8 categories)")
    parser.add_argument("--loopback-frames", type=int, default=2048, help="127.0.0.1 loopback TCP frames")
    parser.add_argument("--seed", type=int, default=20261209)
    parser.add_argument("--classes-dir", type=Path, default=None, help="Compiled main+test classes directory")
    parser.add_argument("--classpath-extra", type=str, default="", help="Additional dependency JAR classpath")
    parser.add_argument("--output-json", type=Path, default=None)
    parser.add_argument("--dry-run-corpus", action="store_true", help="Validate corpus generator without JVM launch")
    args = parser.parse_args()

    records, cat_counts = generate_corpus(args.seed, args.per_category)
    loopback_slice = records[: args.loopback_frames]

    if args.dry_run_corpus:
        print(
            json.dumps(
                {
                    "dry_run": True,
                    "in_process_frames": len(records),
                    "loopback_frames": len(loopback_slice),
                    "total_frames": len(records) + len(loopback_slice),
                    "categories": cat_counts,
                },
                indent=2,
            )
        )
        return 0

    if args.classes_dir is None:
        raise SystemExit("--classes-dir is required unless --dry-run-corpus is set")

    def resolve_java_bin() -> Path:
        exe_name = "java.exe" if os.name == "nt" else "java"
        jhome = os.environ.get("JAVA_HOME")
        if jhome:
            cand = Path(jhome) / "bin" / exe_name
            if cand.is_file():
                return cand
        found = shutil.which("java")
        if found:
            return Path(found)
        return Path("/var/tmp/kritika_work/jdk25/jdk4py/java-runtime/bin") / exe_name

    java_bin = resolve_java_bin()

    with tempfile.TemporaryDirectory(prefix="p5_defensive_corpus_") as tmp_dir:
        tmp_root = Path(tmp_dir)
        in_proc_bin = tmp_root / "in_process.corpus"
        loop_bin = tmp_root / "loopback.corpus"
        corpus_bytes = write_corpus_file(in_proc_bin, records)
        corpus_bytes += write_corpus_file(loop_bin, loopback_slice)

        cp_parts = [str(args.classes_dir)]
        if args.classpath_extra:
            cp_parts.append(args.classpath_extra)
        classpath = os.pathsep.join(cp_parts)

        cmd = [str(java_bin), "-Xmx768m"]
        linux_jni = Path("/usr/lib/x86_64-linux-gnu/jni/libsqlitejdbc.so")
        if sys.platform.startswith("linux") and linux_jni.is_file():
            cmd.extend([
                "-Djava.library.path=/usr/lib/x86_64-linux-gnu/jni",
                "-Dorg.sqlite.lib.path=/usr/lib/x86_64-linux-gnu/jni",
                "-Dorg.sqlite.lib.name=libsqlitejdbc.so",
            ])
        cmd.extend([
            "--enable-native-access=ALL-UNNAMED",
            "-cp",
            classpath,
            "org.jfzr.protocol.p5.P5RobustnessHarness",
            "--in-process-corpus",
            str(in_proc_bin),
            "--loopback-corpus",
            str(loop_bin),
        ])
        proc = subprocess.run(cmd, capture_output=True, text=True, check=False)
        if proc.returncode != 0:
            sys.stderr.write(proc.stderr)
            sys.stderr.write(proc.stdout)
            raise SystemExit(f"P5RobustnessHarness failed with exit code {proc.returncode}")

        stdout_text = proc.stdout.strip()
        json_start = stdout_text.find("{")
        json_end = stdout_text.rfind("}")
        if json_start < 0 or json_end <= json_start:
            raise SystemExit(f"P5RobustnessHarness produced no JSON payload:\n{proc.stdout}\n{proc.stderr}")
        metrics = json.loads(stdout_text[json_start : json_end + 1])
        metrics["seed"] = args.seed
        metrics["corpus_bytes"] = corpus_bytes
        metrics["injected_categories"] = cat_counts

        formatted = json.dumps(metrics, indent=2, ensure_ascii=False)
        if args.output_json is not None:
            args.output_json.parent.mkdir(parents=True, exist_ok=True)
            args.output_json.write_text(formatted + "\n", encoding="utf-8")
        print(formatted)
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
