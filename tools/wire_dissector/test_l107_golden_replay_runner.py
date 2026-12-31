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
    rotated_key = "99999999-8888-4777-8666-555555555555"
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
        shash = expected_s2c[seq_idx - 1].stream_hash
        if seq_idx != target_idx:
            return [(shash, opcode, body)]
        tampered = bytearray(body)
        tampered[flip_offset] ^= 0x01
        return [(shash, opcode, bytes(tampered))]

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
    if target_frame.stream_hash == runner.HASH_COMPRESSED:
        assert "-> inner#" in err.path
        assert err.reason == "payload_bit_mismatch"
    else:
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
        flip_offset = unmasked[-4] if target_frame.opcode == runner.OP_ALLOW_SWITCH_CHANNEL else unmasked[-1]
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


def test_mask_body_forbids_negative_end_truncation() -> None:
    payload = b"\x01\x02\x03\x04\xde\xad\xbe\xef"
    with pytest.raises(ValueError, match="Negative mask range end is forbidden"):
        runner.mask_body(payload, [[4, -1]])
    assert runner.mask_body(payload, [[2, 4]]) == b"\x01\x02\x00\x00\xde\xad\xbe\xef"


def test_cli_1bit_tamper_on_0x706c_tail_0x73de_subframe_and_0x0867_lzma_plain(
    monkeypatch: pytest.MonkeyPatch,
    capsys: pytest.CaptureFixture[str],
) -> None:
    enc_table, dec_table = runner.load_sboxes()
    registry = runner.load_opcode_registry()
    frames = runner.load_fixture(FIXTURE_PATH, registry, dec_table)
    expected_s2c = [f for f in frames if f.direction == "S2C"]

    idx_706c = next(i for i, f in enumerate(expected_s2c, start=1) if f.opcode == runner.OP_ALLOW_SWITCH_CHANNEL)
    idx_0867 = next(i for i, f in enumerate(expected_s2c, start=1) if f.opcode == 0x0867)
    idx_73de = next(i for i, f in enumerate(expected_s2c, start=1) if f.stream_hash == runner.HASH_COMPRESSED)

    orig_mock_cls = runner.MockLoopbackServer

    def _run_cli_with_mutator(mutator, diff_format: str = "json") -> tuple[int, str]:
        def _factory(f_list, enc, dec, **kwargs):
            return orig_mock_cls(f_list, enc, dec, s2c_mutator=mutator, **kwargs)

        monkeypatch.setattr(runner, "MockLoopbackServer", _factory)
        rc = runner.run_cli(["--fixture", str(FIXTURE_PATH), "--mock-server", "--diff-format", diff_format])
        return rc, capsys.readouterr().out

    # 1) 0x706C tail 1-bit flip (past old mask_ranges [[68, -1]] boundary, in prevChannelId)
    tail_off = len(expected_s2c[idx_706c - 1].body) - 4
    assert tail_off > 68

    def mutate_706c_tail(seq_idx: int, role: str, opcode: int, body: bytes):
        shash = expected_s2c[seq_idx - 1].stream_hash
        if seq_idx == idx_706c:
            buf = bytearray(body)
            buf[tail_off] ^= 0x01
            return [(shash, opcode, bytes(buf))]
        return [(shash, opcode, body)]

    rc_706c, out_706c = _run_cli_with_mutator(mutate_706c_tail, "json")
    assert rc_706c == 1
    rep_706c = json.loads(out_706c)
    assert rep_706c["status"] == "FAIL"
    m_706c = rep_706c["mismatches"][0]
    assert m_706c["s2c_index"] == idx_706c
    assert m_706c["opcode"] == 0x706C
    assert "AllowSwitchChannel" in m_706c["opcode_name"]
    assert m_706c["byte_offset"] == tail_off

    # 2) 0x73DE container embedded subframe 1-bit flip + ANSI & text rendering
    def mutate_73de_sub(seq_idx: int, role: str, opcode: int, body: bytes):
        shash = expected_s2c[seq_idx - 1].stream_hash
        if seq_idx == idx_73de:
            buf = bytearray(body)
            buf[-1] ^= 0x01
            return [(shash, opcode, bytes(buf))]
        return [(shash, opcode, body)]

    rc_73de, out_73de = _run_cli_with_mutator(mutate_73de_sub, "json")
    assert rc_73de == 1
    rep_73de = json.loads(out_73de)
    m_73de = rep_73de["mismatches"][0]
    assert m_73de["s2c_index"] == idx_73de
    assert "-> inner#1" in m_73de["path"]
    assert "CreatePopInfoNpc" in m_73de["opcode_name"]

    rc_ansi, out_ansi = _run_cli_with_mutator(mutate_73de_sub, "ansi")
    assert rc_ansi == 1
    assert "\x1b[31m" in out_ansi and "\x1b[34m" in out_ansi and "-> inner#1" in out_ansi

    rc_text, out_text = _run_cli_with_mutator(mutate_73de_sub, "text")
    assert rc_text == 1
    assert "\x1b" not in out_text and "EXP(RED)" in out_text and "ACT(BLUE)" in out_text

    # 3) 0x0867 RawLzma plaintext 1-bit flip
    orig_0867_body = expected_s2c[idx_0867 - 1].body
    dec_0867 = runner.l107_raw_lzma.decode_account_option_0867(orig_0867_body)
    orig_json = dec_0867.plaintext.decode("utf-16-le")
    tampered_json = orig_json.replace('"uiScale":100', '"uiScale":101')
    tampered_0867_body = runner.l107_raw_lzma.encode_account_option_0867(
        int(dec_0867.metadata["account_id"]),
        tampered_json,
        reset_flag=bool(dec_0867.metadata["reset"]),
        option_index=int(dec_0867.metadata["option_index"]),
    )
    expected_plain_offset = orig_json.index("100") * 2 + 4

    def mutate_0867_plain(seq_idx: int, role: str, opcode: int, body: bytes):
        shash = expected_s2c[seq_idx - 1].stream_hash
        if seq_idx == idx_0867:
            return [(shash, opcode, tampered_0867_body)]
        return [(shash, opcode, body)]

    rc_0867, out_0867 = _run_cli_with_mutator(mutate_0867_plain, "json")
    assert rc_0867 == 1
    rep_0867 = json.loads(out_0867)
    m_0867 = rep_0867["mismatches"][0]
    assert m_0867["s2c_index"] == idx_0867
    assert m_0867["view"] == "lzma_plain"
    assert "AccountOption" in m_0867["opcode_name"]
    assert m_0867["byte_offset"] == expected_plain_offset


def test_sandbox_jvm_server_builds_deterministic_anti_jitter_properties(tmp_path: Path) -> None:
    seed_db = tmp_path / "seed.db"
    seed_db.write_bytes(b"sqlite")
    fake_jar = tmp_path / "server.jar"
    fake_jar.write_bytes(b"jar")
    res_dir = tmp_path / "res"
    res_dir.mkdir()
    work = tmp_path / "work"
    work.mkdir()
    cfg = work / "sandbox.properties"
    cfg.write_text("", encoding="utf-8")

    srv = runner.SandboxJvmServer(fake_jar, seed_db, res_dir)
    props = srv.build_jvm_properties(
        work=work,
        sandbox_db=work / "sandbox.db",
        ports={"worldstatus": 39101, "gateway": 39102, "game": 39103},
        cfg_path=cfg,
        logs_dir=work / "logs",
        ctrl_path=work / "run" / "control.json",
    )
    assert "-Djfzr.keepalive.enabled=false" in props
    assert "-Djfzr.gateway.auto.advance=false" in props
    assert any(p.startswith("-Djfzr.net.maxPps.game=") for p in props)
    assert any(p.startswith("-Djfzr.net.maxPps.gateway=") for p in props)
    assert any(p.startswith("-Djfzr.net.maxPps.worldstatus=") for p in props)


def test_explicit_failure_and_update_golden_refusal_on_guard_and_lzma_errors(tmp_path: Path) -> None:
    registry = runner.load_opcode_registry()
    mask_engine = runner.load_mask_engine()
    frames = runner.load_fixture(FIXTURE_PATH, registry, runner.load_sboxes()[1])
    expected_s2c = [f for f in frames if f.direction == "S2C"]

    # 1) Corrupt 0x0867 LZMA payload -> must fail explicitly and refuse --update-golden
    bad_lzma_s2c = [runner.SessionFrame(**f.__dict__) for f in expected_s2c]
    for f in bad_lzma_s2c:
        if f.opcode == 0x0867:
            f.body = b"\x00" * 10
    fixture_copy = tmp_path / "bad_lzma.jsonl"
    fixture_copy.write_text("", encoding="utf-8")
    ok, report, diff_rep = runner.verify_or_update_golden(
        fixture_copy, expected_s2c, bad_lzma_s2c, registry, update_golden=True, mask_engine=mask_engine
    )
    assert not ok
    assert report["reason"] == "decode_or_guard_failed"
    assert diff_rep.error_count >= 1
    assert not runner.golden_manifest_path(fixture_copy).exists()

    # 2) Corrupt 0x945D WhoAreYou timestamp to 0 -> MaskGuardViolation must refuse --update-golden
    bad_guard_s2c = [runner.SessionFrame(**f.__dict__) for f in expected_s2c]
    for f in bad_guard_s2c:
        if f.opcode == runner.OP_WHO_ARE_YOU:
            buf = bytearray(f.body)
            buf[14:22] = b"\x00" * 8
            f.body = bytes(buf)
            break
    ok_g, report_g, diff_g = runner.verify_or_update_golden(
        fixture_copy, expected_s2c, bad_guard_s2c, registry, update_golden=True, mask_engine=mask_engine
    )
    assert not ok_g
    assert report_g["reason"] == "decode_or_guard_failed"
    assert diff_g.error_count >= 1
    assert not runner.golden_manifest_path(fixture_copy).exists()
