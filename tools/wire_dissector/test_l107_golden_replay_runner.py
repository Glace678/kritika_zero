# 【模块职责】验证 L107 黄金协议回放引擎的加解密、PCAP/JSONL 解析、1-bit 篡改拦截、黄金签核与隔离清理。
# 【上游入口与下游输出】由 pytest 调用 l107_golden_replay_runner；输出全量单元与离线回环断言结果。
# 【线程模型与不变量】所有临时夹具与合成 PCAP 仅落在 pytest tmp_path，严禁修改仓库存量文件或锁死夹具。
# 【安全修改指南（供人类与轻量 AI 阅读）】运行 pytest -v tools/wire_dissector/test_l107_golden_replay_runner.py 验证所有门禁。
"""Automated verification suite for the L107 dual-mode golden protocol replay engine."""

from __future__ import annotations

import json
from pathlib import Path
import shutil
import sqlite3
import struct
import subprocess
import sys
import time

import pytest

sys.path.insert(0, str(Path(__file__).resolve().parent))
import l107_golden_replay_runner as runner  # noqa: E402

FIXTURE_PATH = runner.DEFAULT_FIXTURE
MANIFEST_PATH = runner.golden_manifest_path(FIXTURE_PATH)


def _ipv4_tcp_eth_packet(
    src_port: int, dst_port: int, seq: int, payload: bytes, src_ip: bytes = b"\x7f\x00\x00\x01", dst_ip: bytes = b"\x7f\x00\x00\x01"
) -> bytes:
    eth = b"\x00" * 12 + struct.pack("!H", 0x0800)
    tcp = struct.pack("!HHIIBBHHH", src_port, dst_port, seq & 0xFFFFFFFF, 0, 5 << 4, 0x18, 65535, 0, 0) + payload
    ip_total = 20 + len(tcp)
    ip = struct.pack("!BBHHHBBH4s4s", 0x45, 0, ip_total, 1, 0, 64, 6, 0, src_ip, dst_ip)
    return eth + ip + tcp


def _build_pcap_bytes(packets: list[bytes]) -> bytes:
    out = bytearray(struct.pack("<IHHiIII", 0xA1B2C3D4, 2, 4, 0, 0, 65535, 1))
    for idx, pkt in enumerate(packets):
        out.extend(struct.pack("<IIII", 1700000000 + idx, 0, len(pkt), len(pkt)))
        out.extend(pkt)
    return bytes(out)


def _build_pcapng_bytes(packets: list[bytes]) -> bytes:
    out = bytearray()
    shb_body = struct.pack("<IHHq", 0x1A2B3C4D, 1, 0, -1)
    shb_len = 12 + len(shb_body)
    out.extend(struct.pack("<II", 0x0A0D0D0A, shb_len) + shb_body + struct.pack("<I", shb_len))
    idb_body = struct.pack("<HHI", 1, 0, 65535)
    idb_len = 12 + len(idb_body)
    out.extend(struct.pack("<II", 0x00000001, idb_len) + idb_body + struct.pack("<I", idb_len))
    for idx, pkt in enumerate(packets):
        pad = (4 - (len(pkt) % 4)) % 4
        epb_body = struct.pack("<IIIII", 0, 0, idx * 1000, len(pkt), len(pkt)) + pkt + (b"\x00" * pad)
        epb_len = 12 + len(epb_body)
        out.extend(struct.pack("<II", 0x00000006, epb_len) + epb_body + struct.pack("<I", epb_len))
    return bytes(out)


def _synthesize_wire_packets(frames: list[runner.SessionFrame], enc_table: bytes, fragment_out_of_order: bool) -> list[bytes]:
    role_server_ports = {"worldstatus": 39038, "gateway": 39036, "game": 39035}
    role_client_ports = {"worldstatus": 51001, "gateway": 51002, "game": 51003}
    ciphers: dict[tuple[str, str], runner.SboxCryptor | None] = {}
    seqs: dict[tuple[str, str], int] = {}
    packets: list[bytes] = []
    for frame in frames:
        srv_p, cli_p = role_server_ports[frame.role], role_client_ports[frame.role]
        src_p, dst_p = (cli_p, srv_p) if frame.direction == "C2S" else (srv_p, cli_p)
        raw = struct.pack("<HHH", 6 + len(frame.body), frame.stream_hash, frame.opcode) + frame.body
        cipher = ciphers.get((frame.role, frame.direction))
        wire = cipher.transform_frame(raw) if cipher is not None else raw
        if frame.direction == "S2C" and frame.opcode == runner.OP_WHO_ARE_YOU:
            _, enc_key, dec_key, _ = runner.parse_who_are_you(frame.body)
            ciphers[(frame.role, "S2C")] = runner.SboxCryptor(enc_table, enc_key)
            ciphers[(frame.role, "C2S")] = runner.SboxCryptor(enc_table, dec_key)
        base_seq = seqs.get((frame.role, frame.direction), 1000)
        seqs[(frame.role, frame.direction)] = base_seq + len(wire)
        if fragment_out_of_order and len(wire) > 10 and frame.opcode == 0x57B6:
            mid = len(wire) // 2
            packets.append(_ipv4_tcp_eth_packet(src_p, dst_p, base_seq + mid, wire[mid:]))
            packets.append(_ipv4_tcp_eth_packet(src_p, dst_p, base_seq, wire[:mid]))
        else:
            packets.append(_ipv4_tcp_eth_packet(src_p, dst_p, base_seq, wire))
    return packets


def test_sbox_cryptor_roundtrip_and_counter_isolation() -> None:
    enc_table, dec_table = runner.load_sboxes()
    c2s_enc = runner.SboxCryptor(enc_table, runner.DEFAULT_CRYPT_KEY)
    c2s_dec = runner.SboxCryptor(dec_table, runner.DEFAULT_CRYPT_KEY)
    s2c_enc = runner.SboxCryptor(enc_table, 0xFFFFFFFC)
    s2c_dec = runner.SboxCryptor(dec_table, 0xFFFFFFFC)

    for idx in range(5):
        plain = struct.pack("<HHH", 14, runner.HASH_NETSTREAM, 0x712B + idx) + bytes(range(idx, idx + 8))
        cipher = c2s_enc.transform_frame(plain)
        assert cipher[:4] == plain[:4]
        assert cipher[4:] != plain[4:]
        assert c2s_dec.transform_frame(cipher) == plain
        assert c2s_enc.counter == c2s_dec.counter

    wrap_plain = struct.pack("<HHH", 16, runner.HASH_NETSTREAM, 0x57B6) + b"0123456789"
    wrap_cipher = s2c_enc.transform_frame(wrap_plain)
    assert s2c_dec.transform_frame(wrap_cipher) == wrap_plain
    assert s2c_enc.counter == (0xFFFFFFFC + 12) & 0xFFFFFFFF


def test_who_are_you_and_crc16_trailer_with_session_key_backfill() -> None:
    who_frame = runner.build_who_are_you(1)
    assert len(who_frame) == 30
    gst, enc_key, dec_key, srv_time = runner.parse_who_are_you(who_frame[6:])
    assert (gst, enc_key, dec_key, srv_time) == (1, runner.DEFAULT_CRYPT_KEY, runner.DEFAULT_CRYPT_KEY, runner.DEFAULT_SERVER_TIME)

    payload = runner.wstr("Ep01Stage01_001")
    signed_body = runner.attach_trailer(0x04B2, payload, seq=7)
    assert runner.has_valid_trailer(0x04B2, signed_body)
    corrupted = bytearray(signed_body)
    corrupted[3] ^= 0x01
    assert not runner.has_valid_trailer(0x04B2, bytes(corrupted))

    enc_table, dec_table = runner.load_sboxes()
    opcodes = runner.load_opcode_names()
    frames = runner.load_fixture(FIXTURE_PATH, opcodes, dec_table)
    rotated_key = "rotated-dynamic-session-key-9999"
    with runner.MockLoopbackServer(frames, enc_table, dec_table, dynamic_session_key=rotated_key) as srv:
        actual = runner.replay_session(frames, srv.ports, enc_table, dec_table, opcodes)
        assert srv.errors == []
    expected_s2c = [f for f in frames if f.direction == "S2C"]
    assert runner.compare_s2c_streams(expected_s2c, actual, opcodes) == []


def test_pcap_and_pcapng_dual_input_reassembly_and_replay(tmp_path: Path) -> None:
    enc_table, dec_table = runner.load_sboxes()
    opcodes = runner.load_opcode_names()
    source_frames = runner.load_fixture(FIXTURE_PATH, opcodes, dec_table)
    packets = _synthesize_wire_packets(source_frames, enc_table, fragment_out_of_order=True)

    pcap_file = tmp_path / "l107_sample.pcap"
    pcap_file.write_bytes(_build_pcap_bytes(packets))
    pcapng_file = tmp_path / "l107_sample.pcapng"
    pcapng_file.write_bytes(_build_pcapng_bytes(packets))

    for capture in (pcap_file, pcapng_file):
        parsed = runner.load_fixture(capture, opcodes, dec_table)
        assert len(parsed) == len(source_frames)
        assert [f.role for f in parsed] == [f.role for f in source_frames]
        assert [f.opcode for f in parsed] == [f.opcode for f in source_frames]
        with runner.MockLoopbackServer(parsed, enc_table, dec_table) as srv:
            actual = runner.replay_session(parsed, srv.ports, enc_table, dec_table, opcodes)
            assert srv.errors == []
        expected_s2c = [f for f in parsed if f.direction == "S2C"]
        for exp, src in zip(expected_s2c, [f for f in source_frames if f.direction == "S2C"]):
            exp.mask_ranges = src.mask_ranges
        assert runner.compare_s2c_streams(expected_s2c, actual, opcodes) == []


def test_three_consecutive_deterministic_runs_and_latency(capsys: pytest.CaptureFixture[str]) -> None:
    enc_table, dec_table = runner.load_sboxes()
    opcodes = runner.load_opcode_names()
    frames = runner.load_fixture(FIXTURE_PATH, opcodes, dec_table)
    assert len(frames) >= 25
    digests = []
    for _ in range(3):
        started = time.perf_counter()
        rc = runner.run_cli(["--fixture", str(FIXTURE_PATH), "--mock-server"])
        elapsed = time.perf_counter() - started
        report = json.loads(capsys.readouterr().out)
        assert rc == 0
        assert report["status"] == "PASS"
        assert elapsed <= 5.0
        digests.append(report["session_sha256"])
    assert len(set(digests)) == 1


def _verify_single_bit_flip(
    frames: list[runner.SessionFrame],
    expected_s2c: list[runner.SessionFrame],
    target_idx: int,
    target_frame: runner.SessionFrame,
    flip_offset: int,
    enc_table: bytes,
    dec_table: bytes,
    opcodes: dict[int, str],
) -> None:
    def mutator(seq_idx: int, role: str, opcode: int, body: bytes) -> list[tuple[int, int, bytes]]:
        if seq_idx != target_idx:
            return [(runner.HASH_NETSTREAM, opcode, body)]
        tampered = bytearray(body)
        tampered[flip_offset] ^= 0x01
        return [(runner.HASH_NETSTREAM, opcode, bytes(tampered))]

    with runner.MockLoopbackServer(frames, enc_table, dec_table, s2c_mutator=mutator) as srv:
        if target_frame.opcode == runner.OP_WHO_ARE_YOU and flip_offset >= 22:
            with pytest.raises(ValueError, match="Invalid WhoAreYou markers"):
                runner.replay_session(frames, srv.ports, enc_table, dec_table, opcodes)
            return
        actual = runner.replay_session(frames, srv.ports, enc_table, dec_table, opcodes)
    mismatches = runner.compare_s2c_streams(expected_s2c, actual, opcodes)
    assert len(mismatches) == 1
    err = mismatches[0]
    assert err.s2c_index == target_idx
    assert err.opcode == target_frame.opcode
    assert err.opcode_name == target_frame.opcode_name
    assert err.byte_offset == flip_offset
    assert err.reason == "payload_bit_mismatch"


def test_one_bit_flip_injection_caught_100_percent() -> None:
    enc_table, dec_table = runner.load_sboxes()
    opcodes = runner.load_opcode_names()
    frames = runner.load_fixture(FIXTURE_PATH, opcodes, dec_table)
    expected_s2c = [f for f in frames if f.direction == "S2C"]

    tested_targets = 0
    for target_idx, target_frame in enumerate(expected_s2c, start=1):
        masked_positions = {
            pos
            for lo, hi in target_frame.mask_ranges
            for pos in range(lo, len(target_frame.body) if hi < 0 else hi)
        }
        unmasked = [pos for pos in range(len(target_frame.body)) if pos not in masked_positions]
        if not unmasked:
            continue
        flip_offset = unmasked[0] if target_frame.opcode == runner.OP_ALLOW_SWITCH_CHANNEL else unmasked[-1]
        tested_targets += 1
        _verify_single_bit_flip(frames, expected_s2c, target_idx, target_frame, flip_offset, enc_table, dec_table, opcodes)
    assert tested_targets == len(expected_s2c)


def test_missing_extra_and_reordered_frame_detection() -> None:
    enc_table, dec_table = runner.load_sboxes()
    opcodes = runner.load_opcode_names()
    frames = runner.load_fixture(FIXTURE_PATH, opcodes, dec_table)
    expected_s2c = [f for f in frames if f.direction == "S2C"]

    # Missing frame
    missing_diff = runner.compare_s2c_streams(expected_s2c, expected_s2c[:-1], opcodes)
    assert len(missing_diff) == 1 and missing_diff[0].reason == "missing_frame"

    # Extra frame
    extra_actual = list(expected_s2c) + [expected_s2c[-1]]
    extra_diff = runner.compare_s2c_streams(expected_s2c, extra_actual, opcodes)
    assert len(extra_diff) == 1 and extra_diff[0].reason == "extra_frame"

    # Order drift
    swapped = list(expected_s2c)
    swapped[-2], swapped[-1] = swapped[-1], swapped[-2]
    order_diff = runner.compare_s2c_streams(expected_s2c, swapped, opcodes)
    assert len(order_diff) == 2 and order_diff[0].reason.startswith("frame_order_or_opcode_drift")


def test_update_golden_readonly_guard_and_atomic_signoff(tmp_path: Path, capsys: pytest.CaptureFixture[str]) -> None:
    local_fixture = tmp_path / "l107_copy.jsonl"
    local_manifest = tmp_path / "l107_copy.golden.json"
    shutil.copy2(FIXTURE_PATH, local_fixture)
    shutil.copy2(MANIFEST_PATH, local_manifest)

    # Tamper locked SHA-256 without --update-golden: must FAIL and NOT modify manifest
    bad_manifest = json.loads(local_manifest.read_text(encoding="utf-8"))
    bad_manifest["session_sha256"] = "0" * 64
    local_manifest.write_text(json.dumps(bad_manifest, indent=2) + "\n", encoding="utf-8")
    before_bytes = local_manifest.read_bytes()

    rc_readonly = runner.run_cli(["--fixture", str(local_fixture), "--mock-server"])
    report_readonly = json.loads(capsys.readouterr().out)
    assert rc_readonly == 1
    assert report_readonly["reason"] == "golden_sha256_mismatch"
    assert local_manifest.read_bytes() == before_bytes

    # Explicit --update-golden atomically updates manifest and subsequent read-only run passes
    rc_update = runner.run_cli(["--fixture", str(local_fixture), "--mock-server", "--update-golden"])
    report_update = json.loads(capsys.readouterr().out)
    assert rc_update == 0
    assert report_update["status"] == "UPDATED"
    assert not local_manifest.with_suffix(".golden.json.tmp").exists()

    rc_pass = runner.run_cli(["--fixture", str(local_fixture), "--mock-server"])
    assert rc_pass == 0


def test_java_sbox_and_crc16_cross_parity() -> None:
    jar_candidates = [Path("/tmp/l107_build_test/server.jar"), runner.REPO_ROOT / "app" / "server.jar"]
    jar = next((p for p in jar_candidates if p.is_file()), None)
    if jar is None or shutil.which("java") is None:
        pytest.skip("Java runtime or server.jar unavailable")
    probe = (
        "import org.jfzr.crypto.SboxCryptor; import org.jfzr.protocol.WhoAreYou;"
        "import org.jfzr.protocol.NativeRequestEnvelope; import org.jfzr.protocol.Packet;"
        "public class L107Probe { public static void main(String[] a) {"
        "  byte[] w = WhoAreYou.buildFrame(1);"
        "  SboxCryptor c = SboxCryptor.forServerDownlink(WhoAreYou.DEFAULT_ENC_KEY);"
        "  byte[] f = new byte[]{12,0,(byte)0xE0,0x55,0x2B,0x71,1,2,3,4,5,6};"
        "  c.encodeInPlace(f, 4, f.length - 4);"
        "  byte[] signed = new byte[a[0].length() / 2];"
        "  for (int i = 0; i < signed.length; i++) signed[i] = (byte) Integer.parseInt(a[0].substring(i*2, i*2+2), 16);"
        "  byte[] unwrapped = NativeRequestEnvelope.payload(new Packet(0x04B2, signed), 0, 256);"
        "  for (byte b : w) System.out.printf(\"%02x\", b);"
        "  System.out.println();"
        "  for (byte b : f) System.out.printf(\"%02x\", b);"
        "  System.out.println();"
        "  for (byte b : unwrapped) System.out.printf(\"%02x\", b);"
        "  System.out.println();"
        "} }"
    )
    py_payload = runner.wstr("Ep01Stage01_001")
    py_signed_hex = runner.attach_trailer(0x04B2, py_payload, seq=5).hex()
    tmp_dir = Path("/tmp/l107_java_parity_probe")
    if tmp_dir.exists():
        shutil.rmtree(tmp_dir)
    tmp_dir.mkdir(parents=True)
    cp = f"{tmp_dir}:{jar}:{runner.REPO_ROOT / 'app' / 'lib' / '*'}"
    try:
        src = tmp_dir / "L107Probe.java"
        src.write_text(probe, encoding="utf-8")
        subprocess.run(["javac", "--release", "21", "-cp", cp, "-d", str(tmp_dir), str(src)], check=True)
        out = subprocess.check_output(["java", "-cp", cp, "L107Probe", py_signed_hex], text=True).strip().splitlines()
    finally:
        shutil.rmtree(tmp_dir, ignore_errors=True)

    enc_table, _ = runner.load_sboxes()
    py_who = runner.build_who_are_you(1).hex()
    py_enc = runner.SboxCryptor(enc_table, runner.DEFAULT_CRYPT_KEY).transform_frame(
        bytes([12, 0, 0xE0, 0x55, 0x2B, 0x71, 1, 2, 3, 4, 5, 6])
    ).hex()
    assert out[0] == py_who
    assert out[1] == py_enc
    assert out[2] == py_payload.hex()


def test_sandbox_tempdir_isolation_and_cleanup(tmp_path: Path) -> None:
    seed_db = tmp_path / "prod_seed.db"
    with sqlite3.connect(seed_db) as con:
        con.execute("CREATE TABLE sentinel(v INTEGER)")
        con.execute("INSERT INTO sentinel(v) VALUES (42)")
    before_bytes = seed_db.read_bytes()
    fake_jar = tmp_path / "fake.jar"
    fake_jar.write_bytes(b"not-a-jar")
    res_dir = tmp_path / "res"
    res_dir.mkdir()

    srv = runner.SandboxJvmServer(fake_jar, seed_db, res_dir)
    with pytest.raises(RuntimeError):
        with srv:
            pass
    assert seed_db.read_bytes() == before_bytes
    assert srv.tmp_ctx is not None and not Path(srv.tmp_ctx.name).exists()


def test_update_golden_syncs_jsonl_s2c_payload_and_passes_readonly_recheck(
    tmp_path: Path, capsys: pytest.CaptureFixture[str]
) -> None:
    """合法 S2C 载荷变更后执行 --update-golden 应原子同步 .jsonl 与 .golden.json，且紧接着只读校验 PASS 且无 *.tmp 残留。"""
    local_fixture = tmp_path / "l107_mutated.jsonl"
    local_manifest = tmp_path / "l107_mutated.golden.json"
    shutil.copy2(FIXTURE_PATH, local_fixture)
    shutil.copy2(MANIFEST_PATH, local_manifest)

    enc_table, dec_table = runner.load_sboxes()
    opcodes = runner.load_opcode_names()
    frames = runner.load_fixture(local_fixture, opcodes, dec_table)
    expected_s2c = [f for f in frames if f.direction == "S2C"]

    # 模拟服务端发生合法 S2C 载荷变更（修改第 1 帧 WorldInfo 载荷末字节）
    actual_s2c = [
        runner.SessionFrame(
            index=f.index,
            role=f.role,
            direction=f.direction,
            opcode=f.opcode,
            body=(bytes([*f.body[:-1], f.body[-1] ^ 0xFF]) if idx == 0 else f.body),
            stream_hash=f.stream_hash,
            opcode_name=f.opcode_name,
            mask_ranges=list(f.mask_ranges),
        )
        for idx, f in enumerate(expected_s2c)
    ]

    ok, report = runner.verify_or_update_golden(local_fixture, expected_s2c, actual_s2c, opcodes, update_golden=True)
    assert ok is True
    assert report["status"] == "UPDATED"
    assert not list(tmp_path.glob("*.tmp"))
    assert not (tmp_path / "l107_mutated.golden.golden.json.tmp").exists()

    # 紧接着以只读模式重跑 CLI 校验必须 rc=0, status="PASS"
    rc = runner.run_cli(["--fixture", str(local_fixture), "--mock-server"])
    readonly_report = json.loads(capsys.readouterr().out)
    assert rc == 0
    assert readonly_report["status"] == "PASS"
    assert readonly_report["session_sha256"] == report["session_sha256"]

    # 二进制 PCAP 发生 S2C 变更时 --update-golden 必须明确拒绝而非只写清单
    pcap_path = tmp_path / "readonly_capture.pcap"
    pcap_path.write_bytes(b"\x00" * 24)
    pcap_ok, pcap_report = runner.verify_or_update_golden(pcap_path, expected_s2c, actual_s2c, opcodes, update_golden=True)
    assert pcap_ok is False
    assert pcap_report["status"] == "FAIL"
    assert pcap_report["reason"] == "pcap_fixture_not_updatable_in_place"


def _send_via_wire_peer(frame: runner.SessionFrame, body: bytes) -> tuple[int, int, bytes]:
    import socket as _socket

    cli_sock, srv_sock = _socket.socketpair()
    try:
        peer = object.__new__(runner.WirePeer)
        peer.sock = cli_sock
        peer.enc = None
        peer.dec = None
        peer.seq = 1
        peer.send_frame(frame.opcode, body, frame.stream_hash, recompute_trailer=frame.has_trailer)
        raw = srv_sock.recv(4096)
    finally:
        cli_sock.close()
        srv_sock.close()
    size, shash, op = struct.unpack_from("<HHH", raw, 0)
    assert size == len(raw)
    return shash, op, raw[runner.HEADER_LEN :]


def test_patch_switch_channel_strips_stale_crc_and_emits_single_3byte_trailer() -> None:
    """含坏 CRC 尾标或无尾标的 0xB685 经回填与 send_frame 重签后，尾标字节数严格符合契约。"""
    base_payload = runner.wstr("local-game") + runner.wstr("tester01") + runner.wstr("old-session-key")
    handoff = ("local-game", "tester01", "fresh-session-key-001")
    expected_pure = runner.wstr("local-game") + runner.wstr("tester01") + runner.wstr("fresh-session-key-001")

    # 1. 含坏 CRC 旧 3 字节尾标 -> 剥离旧尾标并仅追加 1 组 3 字节合法尾标
    stale_frame = runner.SessionFrame(10, "game", "C2S", runner.OP_SWITCH_CHANNEL, base_payload + b"\x01\xde\xad", runner.HASH_NETSTREAM, has_trailer=True)
    assert not runner.has_valid_trailer(stale_frame.opcode, stale_frame.body, stale_frame.stream_hash)
    patched = runner._patch_switch_channel_body(stale_frame, handoff)
    assert patched == expected_pure
    shash, op, wire_body = _send_via_wire_peer(stale_frame, patched)
    assert shash == runner.HASH_NETSTREAM and op == runner.OP_SWITCH_CHANNEL
    assert len(wire_body) - len(expected_pure) == 3
    assert runner.has_valid_trailer(op, wire_body, shash)

    # 2. 无尾标输入：has_trailer=False 不附加尾标；has_trailer=True 附加 1 组 3 字节尾标
    plain_no_tr = runner.SessionFrame(11, "game", "C2S", runner.OP_SWITCH_CHANNEL, base_payload, runner.HASH_NETSTREAM, has_trailer=False)
    _, _, wire_no_tr = _send_via_wire_peer(plain_no_tr, runner._patch_switch_channel_body(plain_no_tr, handoff))
    assert wire_no_tr == expected_pure

    plain_with_tr = runner.SessionFrame(12, "game", "C2S", runner.OP_SWITCH_CHANNEL, base_payload, runner.HASH_NETSTREAM, has_trailer=True)
    shash2, op2, wire_with_tr = _send_via_wire_peer(plain_with_tr, runner._patch_switch_channel_body(plain_with_tr, handoff))
    assert len(wire_with_tr) - len(expected_pure) == 3 and runner.has_valid_trailer(op2, wire_with_tr, shash2)

    # 3. 畸形尾部长度（非 0/3 字节）必须直接抛 ValueError 拒绝发送
    malformed = runner.SessionFrame(13, "game", "C2S", runner.OP_SWITCH_CHANNEL, base_payload + b"\x01\x02", runner.HASH_NETSTREAM, has_trailer=True)
    with pytest.raises(ValueError, match="trailing bytes"):
        runner._patch_switch_channel_body(malformed, handoff)


def test_sandbox_jvm_server_rate_limit_props_complete() -> None:
    """SandboxJvmServer 必须包含全部 10 项 InboundRateLimiter 放宽属性。"""
    props = set(runner.SANDBOX_RATE_LIMIT_PROPS)
    expected = {
        "-Djfzr.net.maxPps.worldstatus=10000",
        "-Djfzr.net.maxPps.gateway=10000",
        "-Djfzr.net.maxPps.game=10000",
        "-Djfzr.net.maxBurst100ms.worldstatus=10000",
        "-Djfzr.net.maxBurst100ms.gateway=10000",
        "-Djfzr.net.maxBurst100ms.game=10000",
        f"-Djfzr.net.maxBps={64 * 1024 * 1024}",
        f"-Djfzr.net.maxBps.unauth={64 * 1024 * 1024}",
        "-Djfzr.net.maxFramesPerRead=4096",
        f"-Djfzr.net.maxAccBytes={2 * 1024 * 1024}",
    }
    assert expected.issubset(props)

