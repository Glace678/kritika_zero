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


def test_l102_reconstructor_jsonl_direct_load_e2e(tmp_path: Path) -> None:
    """验证 L102 从合成 PCAP 重建的真实 1,018 帧 JSONL 可直接被 L107 无损加载。"""
    pcap_path = Path(__file__).resolve().parent / "fixtures" / "l101_synthetic_golden.pcap"
    reconstructor = Path(__file__).resolve().parent / "l102_pcap_reconstructor.py"
    out_jsonl = tmp_path / "l102_golden.jsonl"
    subprocess.run(
        [sys.executable, str(reconstructor), str(pcap_path), "--out", str(out_jsonl)],
        check=True,
        capture_output=True,
        text=True,
    )

    opcodes = runner.load_opcode_names()
    stats: dict[str, int] = {}
    frames = runner.load_jsonl_fixture(out_jsonl, opcodes, stats=stats)

    assert len(frames) == 1018
    assert stats["skipped_anomalies"] == 0
    assert {f.role for f in frames} == {"gateway", "game"}
    assert {f.direction for f in frames} == {"C2S", "S2C"}
    assert frames[0].role == "gateway"
    assert frames[0].direction == "S2C"
    assert frames[0].opcode == runner.OP_WHO_ARE_YOU
    assert frames[0].index == 1
    assert len(frames[0].body) == 24


def test_l102_session_id_role_inference_and_port_order_invariance(tmp_path: Path) -> None:
    """验证 session_id 客户端与服务端端口对调时仍可正确推断角色，并兼容 seq/opcode_hex/dir。"""
    rows = [
        {"session_id": "10.10.1.1:23333-10.10.1.10:51000#1", "seq": 10, "dir": "S2C", "opcode_hex": "0xFF6D", "payload_hex": "0102"},
        {"session_id": "10.10.1.10:51001-10.10.1.1:23332#2", "seq": 20, "dir": "C2S", "opcode_hex": "0x712B", "payload_hex": "aabb"},
        {"session_id": "10.10.1.10:51002-10.10.1.1:23331#3", "seq": 30, "dir": "S2C", "opcode_hex": "0xBF8A", "payload_hex": ""},
    ]
    fixture = tmp_path / "l102_roles.jsonl"
    fixture.write_text("\n".join(json.dumps(r) for r in rows) + "\n", encoding="utf-8")

    frames = runner.load_jsonl_fixture(fixture, runner.load_opcode_names())
    assert [(f.role, f.direction, f.opcode, f.index, f.body) for f in frames] == [
        ("worldstatus", "S2C", 0xFF6D, 10, b"\x01\x02"),
        ("gateway", "C2S", 0x712B, 20, b"\xaa\xbb"),
        ("game", "S2C", 0xBF8A, 30, b""),
    ]


def test_l102_anomaly_skip_strict_and_empty_guard(tmp_path: Path) -> None:
    """验证 ANOMALY 行默认过滤并计数、严格模式报错，以及全 ANOMALY 文件触发空夹具异常。"""
    mixed = tmp_path / "l102_mixed_anomaly.jsonl"
    mixed.write_text(
        "\n".join(
            [
                json.dumps({"session_id": "10.10.1.1:23332-10.10.1.10:51001#1", "seq": 1, "dir": "ANOMALY", "opcode_hex": "0x0000", "payload_hex": "dead"}),
                json.dumps({"session_id": "10.10.1.1:23332-10.10.1.10:51001#1", "seq": 2, "dir": "S2C", "opcode_hex": "0x945D", "payload_hex": "0102"}),
                json.dumps({"session_id": "10.10.1.1:23332-10.10.1.10:51001#1", "seq": 3, "dir": "C2S", "opcode_hex": "0x0000", "error_code": "INVALID_FRAME_LEN", "payload_hex": "00"}),
            ]
        )
        + "\n",
        encoding="utf-8",
    )
    opcodes = runner.load_opcode_names()
    stats: dict[str, int] = {}
    frames = runner.load_jsonl_fixture(mixed, opcodes, stats=stats)
    assert len(frames) == 1
    assert frames[0].opcode == 0x945D
    assert stats["skipped_anomalies"] == 2

    with pytest.raises(ValueError, match=r"Line 1:.*ANOMALY"):
        runner.load_jsonl_fixture(mixed, opcodes, strict_anomalies=True)

    only_anomaly = tmp_path / "l102_only_anomaly.jsonl"
    only_anomaly.write_text(
        "# comment line\n\n"
        + json.dumps({"session_id": "10.10.1.1:23332-10.10.1.10:51001#1", "seq": 1, "dir": "ANOMALY", "opcode_hex": "0x0000", "payload_hex": ""})
        + "\n",
        encoding="utf-8",
    )
    with pytest.raises(ValueError, match="Empty JSONL fixture"):
        runner.load_jsonl_fixture(only_anomaly, opcodes)


def test_jsonl_missing_fields_and_unknown_session_ports_raise_clear_errors(tmp_path: Path) -> None:
    """验证缺失核心字段或未知 session_id 端口时抛出携带行号与上下文的明确 ValueError。"""
    opcodes = runner.load_opcode_names()

    unknown_port = tmp_path / "unknown_port.jsonl"
    unknown_port.write_text(
        json.dumps({"session_id": "10.10.1.1:49999-10.10.1.10:51001#1", "seq": 1, "dir": "S2C", "opcode_hex": "0x945D", "payload_hex": ""}) + "\n",
        encoding="utf-8",
    )
    with pytest.raises(ValueError, match=r"Line 1:.*10\.10\.1\.1:49999-10\.10\.1\.10:51001#1"):
        runner.load_jsonl_fixture(unknown_port, opcodes)

    missing_opcode = tmp_path / "missing_opcode.jsonl"
    missing_opcode.write_text(
        "# header\n" + json.dumps({"session_id": "10.10.1.1:23332-10.10.1.10:51001#1", "dir": "S2C", "payload_hex": ""}) + "\n",
        encoding="utf-8",
    )
    with pytest.raises(ValueError, match=r"Line 2:.*opcode"):
        runner.load_jsonl_fixture(missing_opcode, opcodes)

    missing_dir = tmp_path / "missing_dir.jsonl"
    missing_dir.write_text(
        json.dumps({"session_id": "10.10.1.1:23332-10.10.1.10:51001#1", "opcode_hex": "0x945D", "payload_hex": ""}) + "\n",
        encoding="utf-8",
    )
    with pytest.raises(ValueError, match=r"Line 1:.*direction"):
        runner.load_jsonl_fixture(missing_dir, opcodes)

