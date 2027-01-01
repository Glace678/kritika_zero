#!/usr/bin/env python3
# 【模块职责】L101 0x73DE 容器解包与编解码边界上限回归测试，联调 Java 权威实现、Python 分类器与 Lua 解析器。
# 【上游入口与下游输出】开发者或 CI 一键运行，验证合成 PCAP 回放、负例分类、Java 等价性与 Lua 吞吐门禁。
# 【线程模型与不变量】默认写入临时目录且零修改 server-source 或既有文件；严格区分实测与降级状态，禁止静默假绿。
# 【安全修改指南】新增 0x73DE 或 LZMA 边界用例后，运行 python3 tools/wire_dissector/l101_test_codec_limits.py --temp-pcap --require-lua。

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

from java_golden import (  # noqa: E402
    DEFAULT_KEY_INIT,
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
    load_opcodes_csv,
    verify_sbox_tables,
)
from l101_codec_contract import (  # noqa: E402
    LZMA_MAX_DICT_SIZE,
    MAX_FRAME_U16,
    build_embedded_netstream_frame,
    encrypt_streams_with_java_l101,
    inspect_container_l101,
    run_java_oracle,
    validate_frame_length_py,
)
from pcap_builder import PcapWriter, TcpFlow, parse_and_verify_pcap  # noqa: E402

SERVER_PORTS = {23331, 23332, 23333}
LUA_BENCH_THRESHOLD_FPS = 50_000.0
LUA_DISSECTOR_PATH = SCRIPT_DIR / "l101_kritika_sbox.lua"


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
    lzma_dict_size: int | None = None
    codec_anomaly: str | None = None


def _lzma_body(props_byte: int, dict_size: int, compressed_tail: bytes) -> bytes:
    return struct.pack("<BI", props_byte, dict_size) + compressed_tail


def build_calibrated_scenarios(opcodes_by_dir: dict) -> tuple[list[tuple[str, str, bytes]], list[tuple[str, str, bytes]]]:
    """Build Flow 1 (positive + negative + boundary cases) and Flow 2 (32-bit wrap)."""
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
        ("d_embedded_55e0", "S2C", build_embedded_netstream_frame(0x0001, 0x04CE, b"INNER-BODY")),
        ("d_embedded_55e0_empty", "S2C", build_embedded_netstream_frame(0x0001, 0x04CE, b"")),
        ("d_lzma_props", "S2C", build_frame(HASH_COMPRESSED, 0x0002, _lzma_body(0x5D, 65536, b"\x00\x11\x22\x33\x44\x55\x66"))),
        ("d_lzma_dict_exact_4m", "S2C", build_frame(HASH_COMPRESSED, 0x0002, _lzma_body(0x5D, LZMA_MAX_DICT_SIZE, b"\x00\xAA\xBB"))),
        ("d_lzma_with_e055_bytes", "S2C", build_frame(HASH_COMPRESSED, 0x0002, _lzma_body(0x5D, 65536, b"\x00\x12\xE0\x55\xCE\x04\x99"))),
        ("d_lzma_dict_over_4m", "S2C", build_frame(HASH_COMPRESSED, 0x0002, _lzma_body(0x5D, 8 * 1024 * 1024, b"\x00\x11\x22\x33"))),
        ("d_lzma_dict_4m_plus_1", "S2C", build_frame(HASH_COMPRESSED, 0x0002, _lzma_body(0x5D, LZMA_MAX_DICT_SIZE + 1, b"\x00\x11"))),
        ("d_forged_embedded_len0", "S2C", build_frame(HASH_COMPRESSED, 0x0001, b"\x00\x00\xE0\x55" + struct.pack("<H", 0x04CE) + b"INNER-BODY")),
        ("d_additional_fcaa", "C2S", build_frame(HASH_ADDITIONAL, 0x0001, b"ADDF")),
    ]

    flow2: list[tuple[str, str, bytes]] = [
        ("e_whoareyou_wrap", "S2C", build_who_are_you(2, WRAP_KEY_INIT, WRAP_KEY_INIT)),
    ]
    c2s_ids = sorted(opcodes_by_dir["C2S"].keys())
    s2c_ids = sorted(opcodes_by_dir["S2C"].keys())
    for i in range(500):
        c_op = c2s_ids[i % len(c2s_ids)]
        s_op = s2c_ids[i % len(s2c_ids)]
        body = struct.pack("<HH", i, (i * 37) & 0xFFFF) + bytes([(i + j) & 0xFF for j in range(12)])
        flow2.append((f"e_wrap_c2s_{i}", "C2S", build_frame(HASH_NETSTREAM, c_op, body)))
        flow2.append((f"e_wrap_s2c_{i}", "S2C", build_frame(HASH_NETSTREAM, s_op, body)))
    return flow1, flow2


def _make_expected(
    sc: str, direction: str, encrypted: bool, plain: bytes, wire: bytes, opcodes_by_dir: dict,
) -> ExpectedFrame:
    stream_hash = struct.unpack_from("<H", plain, 2)[0]
    cinfo = inspect_container_l101(stream_hash, plain, direction, opcodes_by_dir)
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
        lzma_dict_size=cinfo["lzma_dict_size"],
        codec_anomaly=cinfo["codec_anomaly"],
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
    for b in f1_frames[9].wire_frame:
        writer.send(f1, "C2S", bytes([b]))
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
    flow1_specs, flow2_specs = build_calibrated_scenarios(opcodes_by_dir)
    enc_f1_c2s, enc_f1_s2c, enc_f2_c2s, enc_f2_s2c = encrypt_streams_with_java_l101(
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
    meta = {
        "pcap_path": str(pcap_path),
        "pcap_packets": pkt_count,
        "total_frames": len(expected),
        "wrap_final_c2s_counter": f"0x{enc_f2_c2s[-1][1]:08X}",
        "wrap_final_s2c_counter": f"0x{enc_f2_s2c[-1][1]:08X}",
    }
    return expected, meta


def verify_java_oracle_parity(expected: list[ExpectedFrame]) -> dict:
    """Cross-check Python expectations against real Java FrameCodec & RawLzmaCodec."""
    by_sc = {ef.scenario: ef for ef in expected}
    assert by_sc["d_embedded_55e0"].container == "COMPRESSED_EMBEDDED_NETSTREAM"
    assert by_sc["d_embedded_55e0"].inner_opcode == 0x04CE
    assert by_sc["d_embedded_55e0_empty"].container == "COMPRESSED_EMBEDDED_NETSTREAM"
    assert by_sc["d_lzma_with_e055_bytes"].container == "COMPRESSED_LZMA"
    assert by_sc["d_lzma_dict_exact_4m"].container == "COMPRESSED_LZMA"
    assert by_sc["d_lzma_dict_over_4m"].container == "COMPRESSED_LZMA_ANOMALY"
    assert by_sc["d_lzma_dict_over_4m"].codec_anomaly == "LZMA_DICT_EXCEEDS_LIMIT"
    assert by_sc["d_lzma_dict_4m_plus_1"].codec_anomaly == "LZMA_DICT_EXCEEDS_LIMIT"
    assert by_sc["d_forged_embedded_len0"].container != "COMPRESSED_EMBEDDED_NETSTREAM"
    assert by_sc["d_forged_embedded_len0"].container != "COMPRESSED_LZMA"

    cmds = [
        "CONSTANTS",
        f"UNWRAP {by_sc['d_embedded_55e0'].plain_frame.hex()}",
        f"UNWRAP {by_sc['d_embedded_55e0_empty'].plain_frame.hex()}",
        f"UNWRAP {by_sc['d_lzma_with_e055_bytes'].plain_frame.hex()}",
        f"UNWRAP {by_sc['d_forged_embedded_len0'].plain_frame.hex()}",
        f"LZMA_PROPS {by_sc['d_lzma_props'].plain_frame[6:11].hex()}",
        f"LZMA_PROPS {by_sc['d_lzma_dict_exact_4m'].plain_frame[6:11].hex()}",
        f"LZMA_PROPS {by_sc['d_lzma_dict_over_4m'].plain_frame[6:11].hex()}",
        f"LZMA_PROPS {by_sc['d_lzma_dict_4m_plus_1'].plain_frame[6:11].hex()}",
        f"VALIDATE {struct.pack('<HHH', 5, HASH_NETSTREAM, 1).hex()}",
        f"VALIDATE {struct.pack('<HHH', 6, HASH_NETSTREAM, 1).hex()}",
    ]
    out = run_java_oracle(REPO_ROOT, cmds)
    assert out[0] == f"MAX_FRAME_U16={MAX_FRAME_U16}", f"Java MAX_FRAME_U16 drift: {out[0]}"
    assert out[1] == f"PACKET {0x04CE} {b'INNER-BODY'.hex()}", f"d_embedded_55e0 rejected by Java: {out[1]}"
    assert out[2] == f"PACKET {0x04CE}", f"d_embedded_55e0_empty rejected by Java: {out[2]}"
    assert out[3] == "NULL", f"d_lzma_with_e055_bytes unexpectedly unwrapped by Java: {out[3]}"
    assert out[4] == "NULL", f"d_forged_embedded_len0 unexpectedly unwrapped by Java: {out[4]}"
    assert out[5].startswith("OK 3 0 2 65536"), f"d_lzma_props rejected by Java: {out[5]}"
    assert out[6].startswith(f"OK 3 0 2 {LZMA_MAX_DICT_SIZE}"), f"4 MiB dict rejected by Java: {out[6]}"
    assert out[7].startswith("ERR "), f"8 MiB dict not rejected by Java: {out[7]}"
    assert out[8].startswith("ERR "), f"4 MiB + 1 dict not rejected by Java: {out[8]}"
    assert out[9] == "LEN_TOO_SMALL", f"len=5 validate mismatch: {out[9]}"
    assert out[10] == "OK", f"len=6 validate mismatch: {out[10]}"

    assert validate_frame_length_py(5) == (False, "LEN_TOO_SMALL")
    assert validate_frame_length_py(6) == (True, None)
    assert validate_frame_length_py(65535) == (True, None)
    assert validate_frame_length_py(65536) == (False, "LEN_TOO_LARGE")
    return {"java_oracle_parity": "PASS", "checked_vectors": len(cmds)}


def check_lua_static_contracts() -> dict:
    lua_src = LUA_DISSECTOR_PATH.read_text(encoding="utf-8")
    required_tokens = [
        "MAX_FRAME_U16 = 65535",
        "LZMA_MAX_DICT_SIZE = 4194304",
        "LZMA_MIN_DICT_SIZE = 4096",
        "unwrap_embedded_netstream",
        "inspect_lzma_header",
        "validate_frame_length",
        "LZMA_DICT_EXCEEDS_LIMIT",
        "LEN_TOO_LARGE",
    ]
    missing = [tok for tok in required_tokens if tok not in lua_src]
    if missing:
        raise AssertionError(f"l101_kritika_sbox.lua missing required contract tokens: {missing}")
    code_lines = [re.sub(r"--.*$", "", ln) for ln in lua_src.splitlines()]
    cleaned = re.sub(r'"(?:\\.|[^"\\])*"|\'(?:\\.|[^\'\\])*\'', '""', "\n".join(code_lines))
    opens = len(re.findall(r"\b(?:function|if|for|while)\b", cleaned))
    ends = len(re.findall(r"\bend\b", cleaned))
    if opens != ends:
        raise AssertionError(f"l101_kritika_sbox.lua unbalanced Lua blocks (opens={opens}, ends={ends})")
    return {"l101_kritika_sbox_lua": "PASS"}


def _decode_stream_frame(
    raw_frame: bytes, stream_hash: int, direction: str, st: dict, dec_tbl: bytes, opcodes_by_dir: dict,
) -> dict:
    if (not st["encrypted"]) and direction == "S2C" and len(raw_frame) == 30 and stream_hash == HASH_NETSTREAM:
        if struct.unpack_from("<H", raw_frame, 4)[0] == OP_WHOAREYOU:
            enc_key, dec_key = struct.unpack_from("<II", raw_frame, 10)
            st["C2S"] = PythonSboxStream(dec_tbl, enc_key)
            st["S2C"] = PythonSboxStream(dec_tbl, dec_key)
            st["encrypted"] = True
        plain, was_enc = raw_frame, False
    elif st["encrypted"]:
        plain, was_enc = raw_frame[:4] + st[direction].transform(raw_frame[4:]), True
    else:
        plain, was_enc = raw_frame, False
    cinfo = inspect_container_l101(stream_hash, plain, direction, opcodes_by_dir)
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
            raise AssertionError(f"[{source}] Metadata mismatch at frame {idx} ({exp.scenario}): exp={exp.container} act={act}")
        if int(act["opcode"]) != exp.opcode or act["opcode_name"] != exp.opcode_name:
            raise AssertionError(f"[{source}] Opcode mismatch at frame {idx} ({exp.scenario}): {act}")
        if exp.inner_opcode is not None and int(act.get("inner_opcode") or -1) != exp.inner_opcode:
            raise AssertionError(f"[{source}] Inner opcode mismatch at frame {idx} ({exp.scenario})")
        if exp.lzma_props is not None and (act.get("lzma_props") or "").lower() != exp.lzma_props:
            raise AssertionError(f"[{source}] LZMA props mismatch at frame {idx} ({exp.scenario})")


def run_lua_unit_boundaries(lua_bin: str) -> None:
    """Directly exercise Lua exported boundary validators for >65535 and >4 MiB anomalies."""
    lua_code = f"""
DESEGMENT_ONE_MORE_SEGMENT = 0x0FFFFFFF
base = {{ DEC = 1, HEX = 2 }}
ProtoField = {{
  uint16 = function() return {{}} end, uint32 = function() return {{}} end,
  string = function() return {{}} end, bool = function() return {{}} end,
  bytes = function() return {{}} end,
}}
Pref = {{ string = function(_, v) return v end, uint = function(_, v) return v end }}
DissectorTable = {{ get = function() return {{ add = function() end }} end }}
function Proto(n, d) return {{ name = n, desc = d, fields = {{}}, prefs = {{}} }} end
local mod = dofile("{LUA_DISSECTOR_PATH.as_posix()}")
assert(mod.MAX_FRAME_U16 == 65535, "MAX_FRAME_U16 mismatch")
assert(mod.LZMA_MAX_DICT_SIZE == 4194304, "LZMA_MAX_DICT_SIZE mismatch")
local ok5, err5 = mod.validate_frame_length(5)
assert((not ok5) and err5 == "LEN_TOO_SMALL", "len=5 failed")
local ok6, err6 = mod.validate_frame_length(6)
assert(ok6 and err6 == nil, "len=6 failed")
local okMax, errMax = mod.validate_frame_length(65535)
assert(okMax and errMax == nil, "len=65535 failed")
local okOver, errOver = mod.validate_frame_length(65536)
assert((not okOver) and errOver == "LEN_TOO_LARGE", "len=65536 failed")
local big = string.rep("\\x00", 65536)
local big_info = mod.inspect_container(0x55E0, big, "S2C")
assert(big_info.container == "INVALID_FRAME_LENGTH" and big_info.codec_anomaly == "LEN_TOO_LARGE", "65536 inspect failed")
local over_lzma = "\\x0f\\x00\\xde\\x73\\x02\\x00\\x5d\\x00\\x00\\x80\\x00\\x00\\x11\\x22\\x33"
local over_info = mod.inspect_container(0x73DE, over_lzma, "S2C")
assert(over_info.container == "COMPRESSED_LZMA_ANOMALY" and over_info.codec_anomaly == "LZMA_DICT_EXCEEDS_LIMIT", "8MiB anomaly failed")
print("LUA_BOUNDARY_UNIT_PASS")
"""
    proc = subprocess.run([lua_bin, "-e", lua_code], check=True, capture_output=True, text=True)
    if "LUA_BOUNDARY_UNIT_PASS" not in proc.stdout:
        raise AssertionError(f"Unexpected Lua unit output: {proc.stdout}")


def run_lua_tier(lua_bin: str, pcap_path: Path, expected: list[ExpectedFrame], bench_frames: int) -> dict:
    run_lua_unit_boundaries(lua_bin)
    cmd = [
        lua_bin,
        str(SCRIPT_DIR / "lua_wireshark_stub.lua"),
        str(pcap_path),
        str(LUA_DISSECTOR_PATH),
        str(bench_frames),
    ]
    proc = subprocess.run(cmd, check=True, capture_output=True, text=True)
    payload = json.loads(proc.stdout)
    compare_decoded_frames(expected, payload["frames"], f"lua_stub:{lua_bin}")
    fps = float(payload["frames_per_sec"])
    if fps < LUA_BENCH_THRESHOLD_FPS:
        raise AssertionError(f"Lua throughput below gate: {fps:.1f} < {LUA_BENCH_THRESHOLD_FPS:.1f} frames/s")
    return {
        "runtime_mode": f"lua_stub ({Path(lua_bin).name})",
        "verified_frames": len(payload["frames"]),
        "bench_frames": payload["bench_frames"],
        "frames_per_sec": fps,
        "throughput_gate_passed": True,
        "lua_boundary_units": "PASS",
    }


def parse_args() -> argparse.Namespace:
    parser = argparse.ArgumentParser(description="L101 calibrated 0x73DE & codec limits regression verifier")
    parser.add_argument("--pcap", type=Path, default=None, help="Optional explicit PCAP output path")
    parser.add_argument("--temp-pcap", action="store_true", help="Write PCAP to a temporary directory")
    parser.add_argument("--require-lua", action="store_true", help="Fail if neither luajit nor lua is installed")
    parser.add_argument("--bench-frames", type=int, default=100_000, help="Frame count for throughput benchmark")
    parser.add_argument("--json-report", type=Path, default=None, help="Optional path to write JSON report")
    return parser.parse_args()


def _emit_report(report: dict, expected_count: int, json_report: Path | None) -> None:
    if json_report:
        json_report.write_text(json.dumps(report, indent=2, ensure_ascii=False) + "\n", encoding="utf-8")
    pcap_meta = report["pcap"]
    tier = report["tier_verification"]
    print(f"runtime_mode={report['runtime_mode']}")
    print(f"java_oracle_parity=PASS frames={expected_count} vectors={report['java_oracle']['checked_vectors']}")
    print(f"wraparound_counters=PASS c2s={pcap_meta['wrap_final_c2s_counter']} s2c={pcap_meta['wrap_final_s2c_counter']}")
    if "frames_per_sec" in tier:
        print(f"lua_throughput={tier['frames_per_sec']} frames/s (gate>=50000 PASS)")
    if report["deferred_in_this_env"]:
        print("deferred_checks=" + "; ".join(report["deferred_in_this_env"]))


def main() -> int:
    args = parse_args()
    res_dir = REPO_ROOT / "server-source/src/main/resources"
    _enc_tbl, dec_tbl, sbox_stats = verify_sbox_tables(res_dir)
    opcode_info = load_opcodes_csv(res_dir / "opcodes.csv")
    if opcode_info["total_rows"] != 1614:
        raise AssertionError(f"Expected 1614 opcodes.csv rows, got {opcode_info['total_rows']}")
    with tempfile.TemporaryDirectory(prefix="l101_codec_limits_") as tmp_dir:
        pcap_path = Path(tmp_dir) / "l101_calibrated_golden.pcap" if (args.temp_pcap or args.pcap is None) else args.pcap
        expected, pcap_meta = encrypt_and_build_pcap(pcap_path, opcode_info["by_dir"])
        java_oracle_res = verify_java_oracle_parity(expected)
        static_res = check_lua_static_contracts()
        py_decoded = replay_python_reference(pcap_path, dec_tbl, opcode_info["by_dir"])
        compare_decoded_frames(expected, py_decoded, "python_reference")
        lua_bin = shutil.which("luajit") or shutil.which("lua")
        if args.require_lua and not lua_bin:
            print("ERROR: --require-lua specified, but neither luajit nor lua is installed.", file=sys.stderr)
            return 2
        if lua_bin:
            tier = run_lua_tier(lua_bin, pcap_path, expected, args.bench_frames)
            deferred = ["tshark_live_replay (tshark absent)"] if not shutil.which("tshark") else []
        else:
            tier = {
                "runtime_mode": "python_fallback (lua absent)",
                "verified_frames": len(py_decoded),
                "python_benchmark": benchmark_python_sbox(dec_tbl, args.bench_frames),
            }
            deferred = ["lua_vm_replay_and_50k_gate (lua/luajit absent)"]
    report = {
        "runtime_mode": tier["runtime_mode"], "sbox_tables": sbox_stats,
        "opcodes_csv": {k: opcode_info[k] for k in ("total_rows", "unique_ids", "unique_names")},
        "pcap": pcap_meta, "java_oracle": java_oracle_res,
        "lua_static_contracts": static_res, "tier_verification": tier,
        "deferred_in_this_env": deferred,
    }
    _emit_report(report, len(expected), args.json_report)
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
