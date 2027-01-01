#!/usr/bin/env python3
# 【模块职责】零冲突三层自适应自测入口，串行校验 S-box 互逆、1614 条 Opcode 与 18 组碰撞、5 文件 Java 黄金密文、PCAP 回放与吞吐基准。
# 【上游入口与下游输出】开发者或 CI 一键运行，仅依赖 Python 标准库及同目录只读模块，输出结构化 JSON 与 verification_tier 报告。
# 【线程模型与不变量】严格区分 tshark / lua_stub / python_fallback 验证层级，提供 --require-lua 与 --require-tshark 门禁杜绝静默假绿。
# 【安全修改指南】增改协议场景或门禁策略后，分别运行默认模式、--temp-pcap、--require-lua 与 --require-tshark 验证退出码。

from __future__ import annotations

import argparse
from dataclasses import dataclass
import json
from pathlib import Path
import re
import shutil
import struct
import subprocess
import sys
import tempfile

SCRIPT_DIR = Path(__file__).resolve().parent
REPO_ROOT = SCRIPT_DIR.parent.parent
sys.path.insert(0, str(SCRIPT_DIR))

from l101_java_golden import (  # noqa: E402
    DEFAULT_KEY_INIT,
    GOLDEN_CRYPTO_SOURCES,
    HASH_ADDITIONAL,
    HASH_COMPRESSED,
    HASH_NETSTREAM,
    OP_HEARTBEAT,
    OP_WHOAREYOU,
    WRAP_KEY_INIT,
    PythonSboxStream,
    benchmark_python_sbox,
    build_frame,
    build_who_are_you,
    encrypt_streams_with_java,
    inspect_container_py,
    load_opcodes_csv,
    verify_opcodes_catalog,
    verify_sbox_tables,
)
from pcap_builder import PcapWriter, TcpFlow, parse_and_verify_pcap  # noqa: E402

SERVER_PORTS = {23331, 23332, 23333}
DEFAULT_BENCH_FRAMES = 50_000
LUA_BENCH_THRESHOLD_FPS = 50_000.0
LUA_BIN_CANDIDATES = ("luajit", "lua5.3", "lua", "lua5.4")


@dataclass
class ExpectedFrame:
    scenario: str
    direction: str
    encrypted: bool
    plain_frame: bytes
    wire_frame: bytes
    container: str
    opcode: int
    opcode_name: str
    inner_opcode: int | None = None
    lzma_props: str | None = None


def build_scenario_frames(opcodes_by_dir: dict) -> tuple[list[tuple[str, str, bytes]], list[tuple[str, str, bytes]]]:
    """Return plaintext frame specs for Flow 1 (scenarios a-d) and Flow 2 (scenario e)."""
    flow1: list[tuple[str, str, bytes]] = [
        ("a_whoareyou", "S2C", build_who_are_you(1, DEFAULT_KEY_INIT, DEFAULT_KEY_INIT)),
        ("a_c2s_basic", "C2S", build_frame(HASH_NETSTREAM, 0x008D, b"C2S-HELLO-01")),
        ("a_s2c_basic", "S2C", build_frame(HASH_NETSTREAM, 0x0002, b"S2C-HELLO-01")),
        ("b_coalesced_c2s_1", "C2S", build_frame(HASH_NETSTREAM, 0x0138, b"COALESCE-C1")),
        ("b_coalesced_c2s_2", "C2S", build_frame(HASH_NETSTREAM, 0x04B2, b"COALESCE-C2-LONGER")),
        ("b_coalesced_c2s_3", "C2S", build_frame(HASH_NETSTREAM, 0x0641, b"COALESCE-C3")),
        ("b_coalesced_s2c_1", "S2C", build_frame(HASH_NETSTREAM, 0x0004, b"COALESCE-S1")),
        ("b_coalesced_s2c_2", "S2C", build_frame(HASH_NETSTREAM, 0x004F, b"COALESCE-S2")),
        ("b_coalesced_s2c_3", "S2C", build_frame(HASH_NETSTREAM, 0x0069, b"COALESCE-S3")),
        ("c_frag_1byte", "C2S", build_frame(HASH_NETSTREAM, 0x034B, b"ONE-BYTE-SLICE")),
        ("c_frag_hdr_split", "S2C", build_frame(HASH_NETSTREAM, 0x02E8, b"HEADER-SPLIT-PAYLOAD")),
        ("c_frag_body_split", "C2S", build_frame(HASH_NETSTREAM, 0x0561, b"BODY-SPLIT-" + bytes(range(32)))),
        ("d_netstream", "S2C", build_frame(HASH_NETSTREAM, 0x0462, b"NETSTREAM-CONTAINER")),
        ("d_heartbeat", "C2S", build_frame(HASH_COMPRESSED, OP_HEARTBEAT, b"")),
        (
            "d_embedded_55e0",
            "S2C",
            build_frame(HASH_COMPRESSED, 0x0001, b"\x00\x00\xE0\x55" + struct.pack("<H", 0x04CE) + b"INNER-BODY"),
        ),
        (
            "d_lzma_props",
            "S2C",
            build_frame(HASH_COMPRESSED, 0x0002, b"\x5D\x00\x00\x01\x00" + b"\x00\x11\x22\x33\x44\x55\x66"),
        ),
        ("d_additional_fcaa", "C2S", build_frame(HASH_ADDITIONAL, 0x0001, b"ADDF")),
    ]

    flow2: list[tuple[str, str, bytes]] = [
        ("e_whoareyou_wrap", "S2C", build_who_are_you(2, WRAP_KEY_INIT, WRAP_KEY_INIT)),
    ]
    c2s_ids = sorted(opcodes_by_dir["C2S"].keys())
    s2c_ids = sorted(opcodes_by_dir["S2C"].keys())
    for i in range(500):
        body = struct.pack("<HH", i, (i * 37) & 0xFFFF) + bytes([(i + j) & 0xFF for j in range(12)])
        flow2.append((f"e_wrap_c2s_{i}", "C2S", build_frame(HASH_NETSTREAM, c2s_ids[i % len(c2s_ids)], body)))
        flow2.append((f"e_wrap_s2c_{i}", "S2C", build_frame(HASH_NETSTREAM, s2c_ids[i % len(s2c_ids)], body)))
    return flow1, flow2


def _make_expected(
    sc: str, direction: str, encrypted: bool, plain: bytes, wire: bytes, opcodes_by_dir: dict,
) -> ExpectedFrame:
    stream_hash = struct.unpack_from("<H", plain, 2)[0]
    cinfo = inspect_container_py(stream_hash, plain, direction, opcodes_by_dir)
    return ExpectedFrame(
        scenario=sc,
        direction=direction,
        encrypted=encrypted,
        plain_frame=plain,
        wire_frame=wire,
        container=cinfo["container"],
        opcode=cinfo["opcode"],
        opcode_name=cinfo["opcode_name"],
        inner_opcode=cinfo["inner_opcode"],
        lzma_props=cinfo["lzma_props"],
    )


def _pair_flow_frames(
    specs: list[tuple[str, str, bytes]],
    enc_c2s: list[tuple[bytes, int]],
    enc_s2c: list[tuple[bytes, int]],
    opcodes_by_dir: dict,
) -> list[ExpectedFrame]:
    c_idx = s_idx = 0
    out: list[ExpectedFrame] = []
    for idx, (sc, direction, plain) in enumerate(specs):
        if idx == 0:
            wire, encrypted = plain, False
        elif direction == "C2S":
            wire, encrypted = enc_c2s[c_idx][0], True
            c_idx += 1
        else:
            wire, encrypted = enc_s2c[s_idx][0], True
            s_idx += 1
        out.append(_make_expected(sc, direction, encrypted, plain, wire, opcodes_by_dir))
    return out


def _emit_flow1_packets(writer: PcapWriter, f1_frames: list[ExpectedFrame]) -> None:
    f1 = TcpFlow(client_port=51001, server_port=23332)
    writer.add_handshake(f1)
    writer.send(f1, "S2C", f1_frames[0].wire_frame)
    writer.send(f1, "C2S", f1_frames[1].wire_frame)
    writer.send(f1, "S2C", f1_frames[2].wire_frame)
    writer.send(f1, "C2S", b"".join(x.wire_frame for x in f1_frames[3:6]))
    writer.send(f1, "S2C", b"".join(x.wire_frame for x in f1_frames[6:9]))
    for byte_val in f1_frames[9].wire_frame:
        writer.send(f1, "C2S", bytes([byte_val]))
    hdr_split = f1_frames[10].wire_frame
    writer.send(f1, "S2C", hdr_split[:3])
    writer.send(f1, "S2C", hdr_split[3:])
    body_split = f1_frames[11].wire_frame
    writer.send(f1, "C2S", body_split[:10])
    writer.send(f1, "C2S", body_split[10:24])
    writer.send(f1, "C2S", body_split[24:])
    for ef in f1_frames[12:]:
        writer.send(f1, ef.direction, ef.wire_frame)


def encrypt_and_build_pcap(pcap_path: Path, opcodes_by_dir: dict) -> tuple[list[ExpectedFrame], dict]:
    flow1_specs, flow2_specs = build_scenario_frames(opcodes_by_dir)
    enc_f1_c2s, enc_f1_s2c, enc_f2_c2s, enc_f2_s2c = encrypt_streams_with_java(
        REPO_ROOT,
        [
            (DEFAULT_KEY_INIT, [p for _sc, d, p in flow1_specs[1:] if d == "C2S"]),
            (DEFAULT_KEY_INIT, [p for _sc, d, p in flow1_specs[1:] if d == "S2C"]),
            (WRAP_KEY_INIT, [p for _sc, d, p in flow2_specs[1:] if d == "C2S"]),
            (WRAP_KEY_INIT, [p for _sc, d, p in flow2_specs[1:] if d == "S2C"]),
        ],
    )
    if enc_f2_c2s[-1][1] >= WRAP_KEY_INIT or enc_f2_s2c[-1][1] >= WRAP_KEY_INIT:
        raise AssertionError("Flow 2 counters did not wrap past 32-bit boundary")

    f1_frames = _pair_flow_frames(flow1_specs, enc_f1_c2s, enc_f1_s2c, opcodes_by_dir)
    f2_frames = _pair_flow_frames(flow2_specs, enc_f2_c2s, enc_f2_s2c, opcodes_by_dir)
    writer = PcapWriter()
    _emit_flow1_packets(writer, f1_frames)
    f2 = TcpFlow(client_port=51002, server_port=23331)
    writer.add_handshake(f2)
    for ef in f2_frames:
        writer.send(f2, ef.direction, ef.wire_frame)

    expected = f1_frames + f2_frames
    pkt_count = writer.write(pcap_path)
    return expected, {
        "pcap_path": str(pcap_path),
        "pcap_packets": pkt_count,
        "total_frames": len(expected),
        "java_compiled_sources": list(GOLDEN_CRYPTO_SOURCES),
        "wrap_final_c2s_counter": f"0x{enc_f2_c2s[-1][1]:08X}",
        "wrap_final_s2c_counter": f"0x{enc_f2_s2c[-1][1]:08X}",
    }


def check_lua_static_contracts() -> dict:
    lua_src = (SCRIPT_DIR / "kritika_sbox_pr1380.lua").read_text(encoding="utf-8")
    stub_src = (SCRIPT_DIR / "lua_wireshark_stub.lua").read_text(encoding="utf-8")
    required_tokens = (
        "Proto(PROTO_NAME", "sbox_decode.bin", "opcodes.csv", "0x55E0",
        "0x73DE", "0xFCAA", "0x945D", "0x0237", "desegment_len",
        "desegment_offset", "row_of", "4294967296", "proto.prefs.ports",
    )
    missing = [tok for tok in required_tokens if tok not in lua_src]
    if missing:
        raise AssertionError(f"kritika_sbox_pr1380.lua missing required contract tokens: {missing}")

    for name, src in (("kritika_sbox_pr1380.lua", lua_src), ("lua_wireshark_stub.lua", stub_src)):
        code_lines = [re.sub(r"--.*$", "", ln) for ln in src.splitlines()]
        cleaned = re.sub(r'"(?:\\.|[^"\\])*"|\'(?:\\.|[^\'\\])*\'', '""', "\n".join(code_lines))
        opens = len(re.findall(r"\b(?:function|if|for|while)\b", cleaned))
        ends = len(re.findall(r"\bend\b", cleaned))
        if opens != ends:
            raise AssertionError(f"{name}: unbalanced Lua blocks (opens={opens}, ends={ends})")
    return {"kritika_sbox_pr1380_lua": "PASS", "lua_wireshark_stub_lua": "PASS"}


def _decode_stream_frame(
    raw_frame: bytes, stream_hash: int, direction: str, st: dict, dec_tbl: bytes, opcodes_by_dir: dict,
) -> dict:
    is_way = (
        (not st["encrypted"])
        and direction == "S2C"
        and len(raw_frame) == 30
        and stream_hash == HASH_NETSTREAM
        and struct.unpack_from("<H", raw_frame, 4)[0] == OP_WHOAREYOU
    )
    if is_way:
        enc_key, dec_key = struct.unpack_from("<II", raw_frame, 10)
        st["C2S"] = PythonSboxStream(dec_tbl, enc_key)
        st["S2C"] = PythonSboxStream(dec_tbl, dec_key)
        st["encrypted"] = True
        plain, was_enc = raw_frame, False
    elif st["encrypted"]:
        plain, was_enc = raw_frame[:4] + st[direction].transform(raw_frame[4:]), True
    else:
        plain, was_enc = raw_frame, False

    cinfo = inspect_container_py(stream_hash, plain, direction, opcodes_by_dir)
    return {
        "direction": direction,
        "encrypted": was_enc,
        "plain_frame": plain.hex(),
        "container": cinfo["container"],
        "opcode": cinfo["opcode"],
        "opcode_name": cinfo["opcode_name"],
        "inner_opcode": cinfo["inner_opcode"],
        "lzma_props": cinfo["lzma_props"],
    }


def replay_python_reference(pcap_path: Path, dec_tbl: bytes, opcodes_by_dir: dict) -> list[dict]:
    segments = parse_and_verify_pcap(pcap_path)
    pending: dict[tuple, bytearray] = {}
    streams: dict[tuple, dict] = {}
    decoded: list[dict] = []

    for seg in segments:
        direction = "C2S" if seg["dst_port"] in SERVER_PORTS else "S2C"
        ep_a = (seg["src"], seg["src_port"])
        ep_b = (seg["dst"], seg["dst_port"])
        stream_key = (ep_a, ep_b) if ep_a <= ep_b else (ep_b, ep_a)
        st = streams.setdefault(stream_key, {"encrypted": False, "C2S": None, "S2C": None})
        buf = pending.setdefault((ep_a, ep_b), bytearray())
        buf.extend(seg["payload"])
        while len(buf) >= 6:
            frame_len, stream_hash = struct.unpack_from("<HH", buf, 0)
            if len(buf) < frame_len:
                break
            raw_frame = bytes(buf[:frame_len])
            del buf[:frame_len]
            decoded.append(_decode_stream_frame(raw_frame, stream_hash, direction, st, dec_tbl, opcodes_by_dir))

    if any(len(b) != 0 for b in pending.values()):
        raise AssertionError("Unconsumed trailing TCP bytes after PCAP reassembly")
    return decoded


def compare_decoded_frames(expected: list[ExpectedFrame], actual: list[dict], source: str) -> None:
    if len(expected) != len(actual):
        raise AssertionError(f"[{source}] Frame count mismatch: expected={len(expected)} actual={len(actual)}")
    for idx, (exp, act) in enumerate(zip(expected, actual)):
        if act["plain_frame"].lower() != exp.plain_frame.hex():
            raise AssertionError(f"[{source}] Byte drift at frame {idx} ({exp.scenario})")
        if act["direction"] != exp.direction or act["container"] != exp.container:
            raise AssertionError(f"[{source}] Metadata mismatch at frame {idx} ({exp.scenario}): {act}")
        if int(act["opcode"]) != exp.opcode or act["opcode_name"] != exp.opcode_name:
            raise AssertionError(f"[{source}] Opcode mismatch at frame {idx} ({exp.scenario}): {act}")
        if exp.inner_opcode is not None and int(act.get("inner_opcode") or -1) != exp.inner_opcode:
            raise AssertionError(f"[{source}] Inner opcode mismatch at frame {idx}")
        if exp.lzma_props is not None and (act.get("lzma_props") or "").lower() != exp.lzma_props:
            raise AssertionError(f"[{source}] LZMA props mismatch at frame {idx}")


def _extract_tshark_frames(packets: list[dict]) -> list[dict]:
    actual: list[dict] = []
    for pkt in packets:
        layers = pkt.get("_source", {}).get("layers", {})
        plains = layers.get("kritika_sbox.plain_frame", [])
        if not plains:
            continue
        ops = layers.get("kritika_sbox.opcode", [])
        names = layers.get("kritika_sbox.opcode_name", [])
        dirs = layers.get("kritika_sbox.direction", [])
        conts = layers.get("kritika_sbox.container_type", [])
        inners = layers.get("kritika_sbox.inner_opcode", [])
        lzmas = layers.get("kritika_sbox.lzma_props", [])
        inner_i = lzma_i = 0
        for i, plain_hex in enumerate(plains):
            cont = conts[i]
            inner_val = int(inners[inner_i], 0) if (cont == "COMPRESSED_EMBEDDED_NETSTREAM" and inner_i < len(inners)) else None
            if inner_val is not None:
                inner_i += 1
            lzma_val = lzmas[lzma_i].replace(":", "").lower() if (cont == "COMPRESSED_LZMA" and lzma_i < len(lzmas)) else None
            if lzma_val is not None:
                lzma_i += 1
            actual.append({
                "direction": dirs[i],
                "container": cont,
                "opcode": int(ops[i], 0),
                "opcode_name": names[i],
                "plain_frame": plain_hex.replace(":", "").lower(),
                "inner_opcode": inner_val,
                "lzma_props": lzma_val,
            })
    return actual


def run_tshark_tier(pcap_path: Path, expected: list[ExpectedFrame], dec_tbl: bytes, bench_frames: int) -> dict:
    cmd = [
        "tshark", "-r", str(pcap_path),
        "-X", f"lua_script:{SCRIPT_DIR / 'kritika_sbox_pr1380.lua'}",
        "-T", "json",
        "-e", "kritika_sbox.plain_frame", "-e", "kritika_sbox.opcode",
        "-e", "kritika_sbox.opcode_name", "-e", "kritika_sbox.direction",
        "-e", "kritika_sbox.container_type", "-e", "kritika_sbox.inner_opcode",
        "-e", "kritika_sbox.lzma_props",
    ]
    proc = subprocess.run(cmd, check=False, capture_output=True, text=True)
    if proc.returncode != 0:
        if proc.stderr:
            print(proc.stderr, file=sys.stderr, end="" if proc.stderr.endswith("\n") else "\n")
        raise RuntimeError(f"tshark failed with exit code {proc.returncode}")
    actual = _extract_tshark_frames(json.loads(proc.stdout))
    compare_decoded_frames(expected, actual, "tshark")
    return {
        "verification_tier": "tshark",
        "runtime_mode": "tshark_native",
        "verified_frames": len(actual),
        "python_benchmark": benchmark_python_sbox(dec_tbl, bench_frames),
    }


def run_lua_tier(lua_bin: str, pcap_path: Path, expected: list[ExpectedFrame], bench_frames: int) -> dict:
    cmd = [
        lua_bin,
        str(SCRIPT_DIR / "lua_wireshark_stub.lua"),
        str(pcap_path),
        str(SCRIPT_DIR / "kritika_sbox_pr1380.lua"),
        str(bench_frames),
    ]
    proc = subprocess.run(cmd, check=False, capture_output=True, text=True)
    if proc.returncode != 0:
        if proc.stderr:
            print(proc.stderr, file=sys.stderr, end="" if proc.stderr.endswith("\n") else "\n")
        raise RuntimeError(f"{lua_bin} stub replay failed with exit code {proc.returncode}")
    payload = json.loads(proc.stdout)
    compare_decoded_frames(expected, payload["frames"], f"lua_stub:{lua_bin}")
    fps = float(payload["frames_per_sec"])
    if fps < LUA_BENCH_THRESHOLD_FPS:
        raise AssertionError(f"Lua throughput below gate: {fps:.1f} < {LUA_BENCH_THRESHOLD_FPS:.1f} frames/s")
    return {
        "verification_tier": "lua_stub",
        "runtime_mode": f"lua_stub ({Path(lua_bin).name})",
        "verified_frames": len(payload["frames"]),
        "bench_frames": payload["bench_frames"],
        "frames_per_sec": fps,
        "throughput_gate_passed": True,
    }


def _find_lua_binary() -> str | None:
    for candidate in LUA_BIN_CANDIDATES:
        found = shutil.which(candidate)
        if found:
            return found
    return None


def _select_and_run_tier(
    pcap_path: Path, expected: list[ExpectedFrame], py_decoded: list[dict],
    dec_tbl: bytes, args: argparse.Namespace,
) -> tuple[dict, list[str]] | None:
    tshark_bin = shutil.which("tshark")
    lua_bin = _find_lua_binary()
    if args.require_tshark and not tshark_bin:
        print("ERROR: --require-tshark specified, but tshark is not installed.", file=sys.stderr)
        return None
    if args.require_lua and not (tshark_bin or lua_bin):
        print("ERROR: --require-lua specified, but neither tshark nor lua/lua5.3/luajit is installed.", file=sys.stderr)
        return None
    if tshark_bin:
        return run_tshark_tier(pcap_path, expected, dec_tbl, args.bench_frames), []
    if lua_bin:
        return run_lua_tier(lua_bin, pcap_path, expected, args.bench_frames), ["tshark_live_replay (tshark absent)"]
    return (
        {
            "verification_tier": "python_fallback",
            "runtime_mode": "python_fallback (tshark/lua absent)",
            "verified_frames": len(py_decoded),
            "python_benchmark": benchmark_python_sbox(dec_tbl, args.bench_frames),
        },
        ["tshark_live_replay (tshark absent)", "lua_vm_replay_and_50k_gate (lua/lua5.3/luajit absent)"],
    )


def parse_args() -> argparse.Namespace:
    parser = argparse.ArgumentParser(description="L101 Kritika Zero S-box 5-file golden & 3-tier self-test")
    parser.add_argument(
        "--pcap",
        type=Path,
        default=SCRIPT_DIR / "fixtures" / "l101_golden_v2.pcap",
        help="Output path for the synthetic golden PCAP",
    )
    parser.add_argument("--temp-pcap", action="store_true", help="Write PCAP to a temporary directory instead")
    parser.add_argument("--require-tshark", action="store_true", help="Fail if tshark is not installed")
    parser.add_argument("--require-lua", action="store_true", help="Fail if neither tshark nor lua/luajit is installed")
    parser.add_argument("--bench-frames", type=int, default=DEFAULT_BENCH_FRAMES, help="Frame count for throughput benchmark")
    parser.add_argument("--json-report", type=Path, default=None, help="Optional path to write JSON report")
    return parser.parse_args()


def _print_summary(report: dict, expected_count: int) -> None:
    sbox_stats = report["sbox_tables"]
    op_info = report["opcodes_csv"]
    pcap_meta = report["pcap"]
    tier = report["tier_verification"]
    print(f"verification_tier={report['verification_tier']}")
    print(f"runtime_mode={report['runtime_mode']}")
    print(f"java_golden_cipher=PASS sources=5 frames={expected_count} drift_bytes=0")
    print(f"sbox_tables=PASS strict_inverse=True non_involutive={sbox_stats['non_involutive_entries']}")
    print(
        f"opcodes_csv=PASS rows={op_info['total_rows']} unique_ids={op_info['unique_ids']} "
        f"collisions={op_info['total_collision_groups']} "
        f"(cross_dir={op_info['cross_dir_collisions']},same_dir={op_info['same_dir_collisions']})"
    )
    print(f"pcap_fixture=PASS packets={pcap_meta['pcap_packets']} path={pcap_meta['pcap_path']}")
    print(f"wraparound_counters=PASS c2s={pcap_meta['wrap_final_c2s_counter']} s2c={pcap_meta['wrap_final_s2c_counter']}")
    print("lua_static_contracts=PASS")
    if "python_benchmark" in tier:
        pb = tier["python_benchmark"]
        print(f"python_reference_throughput={pb['frames_per_sec']} frames/s ({pb['bench_frames']} frames in {pb['elapsed_sec']}s)")
    elif "frames_per_sec" in tier:
        print(f"lua_throughput={tier['frames_per_sec']} frames/s (gate>=50000 PASS)")
    if report["deferred_in_this_env"]:
        print("deferred_checks=" + "; ".join(report["deferred_in_this_env"]))


def main() -> int:
    args = parse_args()
    res_dir = REPO_ROOT / "server-source/src/main/resources"
    _enc_tbl, dec_tbl, sbox_stats = verify_sbox_tables(res_dir)
    opcode_info = load_opcodes_csv(res_dir / "opcodes.csv")
    opcode_summary = verify_opcodes_catalog(opcode_info)

    tmp_ctx = tempfile.TemporaryDirectory(prefix="kritika_l101_pcap_") if args.temp_pcap else None
    try:
        pcap_path = Path(tmp_ctx.name) / "l101_golden_v2.pcap" if tmp_ctx else args.pcap
        expected, pcap_meta = encrypt_and_build_pcap(pcap_path, opcode_info["by_dir"])
        lua_contracts = check_lua_static_contracts()
        py_decoded = replay_python_reference(pcap_path, dec_tbl, opcode_info["by_dir"])
        compare_decoded_frames(expected, py_decoded, "python_reference")
        tier_res = _select_and_run_tier(pcap_path, expected, py_decoded, dec_tbl, args)
        if tier_res is None:
            return 2
        tier_report, deferred = tier_res
        report = {
            "status": "PASS",
            "verification_tier": tier_report["verification_tier"],
            "runtime_mode": tier_report["runtime_mode"],
            "sbox_tables": sbox_stats,
            "opcodes_csv": opcode_summary,
            "pcap": pcap_meta,
            "lua_static_contracts": lua_contracts,
            "tier_verification": tier_report,
            "deferred_in_this_env": deferred,
        }
        if args.json_report:
            args.json_report.write_text(json.dumps(report, indent=2) + "\n", encoding="utf-8")
        _print_summary(report, len(expected))
        return 0
    finally:
        if tmp_ctx:
            tmp_ctx.cleanup()


if __name__ == "__main__":
    raise SystemExit(main())
