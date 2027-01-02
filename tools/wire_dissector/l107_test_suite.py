# 【模块职责】验证 L107 沙箱启动参数、声明式动态掩码、格式守卫、1 bit 篡改告警与 0x706C->0xB685 会话回填回环。
# 【上游入口与下游输出】通过 pytest 执行；覆盖核心 S2C 帧、p12_s2c_catalog.tsv 100% 覆盖率及 3 次连续回放零抖动。
# 【线程模型与不变量】回环测试仅绑 127.0.0.1 临时端口，所有临时库置于 pytest tmp_path，绝不触碰生产库或源码。
# 【安全修改指南（供人类与轻量 AI 阅读）】禁止放宽断言掩盖回归；新增规则须同步补充正例、1 bit 篡改反例与守卫反例。
"""Comprehensive verification suite for L107 sandbox launcher, dynamic mask engine, and session backfill."""

from __future__ import annotations

from datetime import datetime
import json
from pathlib import Path
import socket
import sqlite3
import struct
import sys
import threading
import uuid

import pytest

HERE = Path(__file__).resolve().parent
REPO_ROOT = HERE.parent.parent
if str(HERE) not in sys.path:
    sys.path.insert(0, str(HERE))

from l107_format_guards import MaskGuardViolation  # noqa: E402
from l107_generate_mask_rules import (  # noqa: E402
    DEFAULT_CATALOG,
    DEFAULT_RULES,
    compute_coverage_report,
)
from l107_mask_engine import DynamicMaskEngine, ItemSerialNormalizer  # noqa: E402
from l107_sandbox_launcher import (  # noqa: E402
    SandboxConfig,
    SandboxServer,
    allocate_free_ports,
    clone_sqlite_db,
)
from l107_session_backfill import (  # noqa: E402
    OP_ALLOW_SWITCH_CHANNEL,
    OP_SWITCH_CHANNEL_C2S,
    SessionBackfillPipeline,
    SessionContext,
    backfill_switch_channel_c2s,
    extract_allow_switch_channel,
)
from l107_wire_primitives import (  # noqa: E402
    DATETIME_TYPE_TAG,
    FRAME_HEADER_LEN,
    append_c2s_trailer,
    apple_microseconds,
    build_frame,
    encode_narrow_string,
    encode_wstring,
    hash16,
    parse_frame,
    verify_c2s_trailer,
)


def _make_config_end_frame(opcode: int, dt: datetime) -> bytes:
    body = struct.pack("<HHQ", hash16("ServerTime"), DATETIME_TYPE_TAG, apple_microseconds(dt))
    return build_frame(opcode, body)


def _make_allow_switch_frame(
    session_key: str,
    *,
    channel_id: str = "CH_01",
    account_id: str = "tester01",
    game_host: str = "127.0.0.1",
    game_port: int = 23331,
    prev_channel: str = "GW_01",
) -> bytes:
    parts = [
        struct.pack("<I", 0),
        encode_wstring(channel_id),
        encode_wstring(account_id),
        encode_wstring(session_key),
        struct.pack("<HHI", hash16("StageServerAddresses"), hash16("array"), 1),
        struct.pack("<HH", hash16("item_0"), hash16("AllM::Net::Address")),
        encode_narrow_string(game_host),
        struct.pack("<H", game_port),
        encode_wstring(prev_channel),
    ]
    return build_frame(OP_ALLOW_SWITCH_CHANNEL, b"".join(parts))


def _make_switch_channel_c2s_frame(
    channel_id: str,
    account_id: str,
    session_key: str,
    *,
    seq_byte: int = 7,
    with_trailer: bool = True,
) -> bytes:
    payload = encode_wstring(channel_id) + encode_wstring(account_id) + encode_wstring(session_key)
    body = append_c2s_trailer(OP_SWITCH_CHANNEL_C2S, payload, seq_byte=seq_byte) if with_trailer else payload
    return build_frame(OP_SWITCH_CHANNEL_C2S, body)


def _make_logon_frame(vip_iso_time: str, created_dt: datetime) -> bytes:
    parts = [
        struct.pack("<I", 0),
        encode_wstring("tester01"),
        struct.pack("<HHQ", hash16("Created"), DATETIME_TYPE_TAG, apple_microseconds(created_dt)),
        struct.pack("<HH", hash16("VipInfo"), hash16("Apple::VipInfo")),
        struct.pack("<II", 1200, 1000),
        encode_wstring("2027-01-01T00:00:00"),
        encode_wstring(vip_iso_time),
        encode_wstring("VIP_3"),
        b"\x01",
    ]
    return build_frame(0x57B6, b"".join(parts))


def _make_dynamic_info_frame(reset_dt: datetime, item_serial: int, gold: int = 99999) -> bytes:
    parts = [
        encode_wstring("tester01"),
        encode_wstring("HeroOne"),
        struct.pack("<HH", 27664, 21014),
        struct.pack("<III", 70, 123456, gold),
        struct.pack("<HHQ", 18282, DATETIME_TYPE_TAG, apple_microseconds(reset_dt)),
        struct.pack("<HH", 36083, 21775),
        struct.pack("<qII", item_serial, 0x11223344, 5),
        struct.pack("<HHQ", 6152, DATETIME_TYPE_TAG, apple_microseconds(reset_dt)),
        b"\x00",
    ]
    return build_frame(0x3D6C, b"".join(parts))


def _make_who_are_you_frame(dt: datetime, *, gst: int = 2) -> bytes:
    body = struct.pack("<IIIHHQ", gst, 0xF8F2F2F8, 0xF8F2F2F8, 63730, DATETIME_TYPE_TAG, apple_microseconds(dt))
    return build_frame(0x945D, body)


@pytest.fixture(scope="module")
def mask_engine() -> DynamicMaskEngine:
    return DynamicMaskEngine.from_file(DEFAULT_RULES)


def test_catalog_coverage_is_100_percent() -> None:
    doc = json.loads(DEFAULT_RULES.read_text(encoding="utf-8"))
    report = compute_coverage_report(doc, DEFAULT_CATALOG)
    assert report["l107_s2c_dynamic_mask_coverage_pct"] == 100.0
    assert report["missing_opcodes"] == []
    assert report["datetime_opcodes"] == 146
    assert report["item_serial_opcodes"] == 3
    assert report["random_opcodes"] == 7
    who_rules = [r for r in doc["rules"] if r["opcode_id"] == 0x945D]
    assert len(who_rules) == 1
    assert who_rules[0]["rule_id"] == "core_0x945D_WhoAreYou_ServerTime"
    assert who_rules[0]["kind"] == "datetime_tag"


@pytest.mark.parametrize("opcode", [0xFF7A, 0x5BC5, 0xF6BC])
def test_configuration_end_deterministic_hash(mask_engine: DynamicMaskEngine, opcode: int) -> None:
    f1 = _make_config_end_frame(opcode, datetime(2026, 12, 30, 12, 0, 1, 111111))
    f2 = _make_config_end_frame(opcode, datetime(2026, 12, 30, 12, 5, 9, 987654))
    assert f1 != f2
    r1 = mask_engine.mask_frame(f1, "S2C")
    r2 = mask_engine.mask_frame(f2, "S2C")
    assert r1.sha256_hex == r2.sha256_hex
    assert len(r1.applied_spans) == 1
    assert r1.applied_spans[0].offset == 4
    assert r1.applied_spans[0].length == 8


def test_core_frames_logon_allow_switch_dynamic_whoareyou(mask_engine: DynamicMaskEngine) -> None:
    # 0x57B6 LogOn with variable-length ISO_LOCAL_DATE_TIME fractional seconds
    logon1 = _make_logon_frame("2026-12-30T12:00:01.123456", datetime(2025, 1, 1, 8, 0, 0))
    logon2 = _make_logon_frame("2026-12-30T12:09:59", datetime(2026, 6, 15, 20, 30, 0))
    assert mask_engine.mask_frame(logon1, "S2C").sha256_hex == mask_engine.mask_frame(logon2, "S2C").sha256_hex

    # 0x706C AllowSwitchChannel with different UUID sessionKeys
    sw1 = _make_allow_switch_frame(str(uuid.uuid4()))
    sw2 = _make_allow_switch_frame(str(uuid.uuid4()))
    assert sw1 != sw2
    assert mask_engine.mask_frame(sw1, "S2C").sha256_hex == mask_engine.mask_frame(sw2, "S2C").sha256_hex

    # 0x3D6C PartialListPlayersDynamicInfo with different date_time + ItemSerial normalization
    d1 = _make_dynamic_info_frame(datetime(2026, 12, 30, 10, 0, 0), item_serial=100001)
    d2 = _make_dynamic_info_frame(datetime(2026, 12, 30, 11, 11, 11), item_serial=900055)
    r1 = mask_engine.mask_frame(d1, "S2C", normalizer=ItemSerialNormalizer())
    r2 = mask_engine.mask_frame(d2, "S2C", normalizer=ItemSerialNormalizer())
    assert r1.sha256_hex == r2.sha256_hex

    # 0x945D WhoAreYou with different ServerTime
    w1 = _make_who_are_you_frame(datetime(2026, 12, 30, 12, 0, 0))
    w2 = _make_who_are_you_frame(datetime(2026, 12, 30, 12, 1, 0))
    assert mask_engine.mask_frame(w1, "S2C").sha256_hex == mask_engine.mask_frame(w2, "S2C").sha256_hex


def _assert_every_unmasked_byte_detects_1bit_flip(
    engine: DynamicMaskEngine,
    frame: bytes,
    *,
    direction: str = "S2C",
) -> None:
    baseline = engine.mask_frame(frame, direction, normalizer=ItemSerialNormalizer())
    masked_frame_indices: set[int] = set()
    for span in baseline.applied_spans:
        for pos in range(FRAME_HEADER_LEN + span.offset, FRAME_HEADER_LEN + span.offset + span.length):
            masked_frame_indices.add(pos)

    for idx in range(len(frame)):
        if idx in masked_frame_indices:
            continue
        tampered = bytearray(frame)
        tampered[idx] ^= 0x01
        try:
            mutated = engine.mask_frame(bytes(tampered), direction, normalizer=ItemSerialNormalizer())
        except (ValueError, MaskGuardViolation):
            # Structural header/length/guard failure is an immediate regression alert.
            continue
        assert mutated.sha256_hex != baseline.sha256_hex, (
            f"1-bit flip at frame byte {idx} was NOT detected!"
        )


def test_one_bit_tamper_zero_false_negatives(mask_engine: DynamicMaskEngine) -> None:
    _assert_every_unmasked_byte_detects_1bit_flip(
        mask_engine, _make_config_end_frame(0xFF7A, datetime(2026, 12, 30, 12, 0, 0))
    )
    _assert_every_unmasked_byte_detects_1bit_flip(
        mask_engine, _make_allow_switch_frame(str(uuid.uuid4()))
    )
    _assert_every_unmasked_byte_detects_1bit_flip(
        mask_engine, _make_dynamic_info_frame(datetime(2026, 12, 30, 12, 0, 0), item_serial=5001)
    )
    _assert_every_unmasked_byte_detects_1bit_flip(
        mask_engine, _make_logon_frame("2026-12-30T12:00:01", datetime(2026, 1, 1, 0, 0, 0))
    )


def test_format_guards_reject_corrupted_dynamic_fields(mask_engine: DynamicMaskEngine) -> None:
    # 1. Zero timestamp forbidden on live ServerTime (0xFF7A)
    zero_ts = build_frame(0xFF7A, struct.pack("<HHQ", hash16("ServerTime"), DATETIME_TYPE_TAG, 0))
    with pytest.raises(MaskGuardViolation):
        mask_engine.mask_frame(zero_ts, "S2C")

    # 2. Out-of-range timestamp (0xFFFFFFFFFFFFFFFF)
    huge_ts = build_frame(
        0xFF7A, struct.pack("<HHQ", hash16("ServerTime"), DATETIME_TYPE_TAG, 0xFFFFFFFFFFFFFFFF)
    )
    with pytest.raises(MaskGuardViolation):
        mask_engine.mask_frame(huge_ts, "S2C")

    # 3. Corrupted non-UUID / wrong-length / nil UUID in 0x706C
    for bad_key in ("not-a-valid-uuid", "00000000-0000-0000-0000-000000000000", "x" * 36):
        with pytest.raises(MaskGuardViolation):
            mask_engine.mask_frame(_make_allow_switch_frame(bad_key), "S2C")

    # 4. Corrupted ISO datetime in 0x57B6 VipInfo.vipPointUpdateTime
    for bad_iso in ("2026-99-99T00:00:00", "corrupted-timestamp-value"):
        with pytest.raises(MaskGuardViolation):
            mask_engine.mask_frame(_make_logon_frame(bad_iso, datetime(2026, 1, 1, 0, 0, 0)), "S2C")

    # 5. Negative ItemSerial in 0x3D6C and port 0 in 0x706C
    neg_serial = _make_dynamic_info_frame(datetime(2026, 12, 30, 12, 0, 0), item_serial=-42)
    with pytest.raises(MaskGuardViolation):
        mask_engine.mask_frame(neg_serial, "S2C")
    with pytest.raises(MaskGuardViolation):
        mask_engine.mask_frame(_make_allow_switch_frame(str(uuid.uuid4()), game_port=0), "S2C")


def test_who_are_you_real_wire_layout_and_guards(mask_engine: DynamicMaskEngine) -> None:
    real_body = bytes.fromhex("01000000f8f2f2f8f8f2f2f8f2f8d97698983fbf36444600")
    real_frame = build_frame(0x945D, real_body)
    res_real = mask_engine.mask_frame(real_frame, "S2C")
    assert len(res_real.applied_spans) == 1
    span = res_real.applied_spans[0]
    assert span.rule_id == "core_0x945D_WhoAreYou_ServerTime"
    assert (span.offset, span.length) == (16, 8)
    assert parse_frame(res_real.masked_frame)[3][16:24] == b"\x00" * 8

    alt_frame = _make_who_are_you_frame(datetime(2026, 12, 30, 12, 34, 56), gst=1)
    assert alt_frame != real_frame
    assert mask_engine.mask_frame(alt_frame, "S2C").sha256_hex == res_real.sha256_hex

    for bad_ts in (0, 0xFFFFFFFFFFFFFFFF):
        bad_body = struct.pack("<IIIHHQ", 1, 0xF8F2F2F8, 0xF8F2F2F8, 63730, DATETIME_TYPE_TAG, bad_ts)
        with pytest.raises(MaskGuardViolation):
            mask_engine.mask_frame(build_frame(0x945D, bad_body), "S2C")

    missing_hdr = struct.pack("<IIIHHQ", 1, 0xF8F2F2F8, 0xF8F2F2F8, 0, DATETIME_TYPE_TAG, apple_microseconds(datetime(2026, 1, 1)))
    with pytest.raises(MaskGuardViolation):
        mask_engine.mask_frame(build_frame(0x945D, missing_hdr), "S2C")
    _assert_every_unmasked_byte_detects_1bit_flip(mask_engine, real_frame, direction="S2C")


def test_c2s_switch_channel_crc16_recompute_and_tamper_guards(mask_engine: DynamicMaskEngine) -> None:
    f1 = _make_switch_channel_c2s_frame("CH_01", "tester01", str(uuid.uuid4()), seq_byte=7, with_trailer=True)
    f2 = _make_switch_channel_c2s_frame("CH_01", "tester01", str(uuid.uuid4()), seq_byte=7, with_trailer=True)
    assert f1 != f2
    r1 = mask_engine.mask_frame(f1, "C2S")
    r2 = mask_engine.mask_frame(f2, "C2S")
    assert r1.sha256_hex == r2.sha256_hex
    assert len(r1.applied_spans) == 2
    _, stream_hash, op, masked_body = parse_frame(r1.masked_frame)
    assert verify_c2s_trailer(op, masked_body, stream_hash)
    assert masked_body[-3] == 7
    assert r1.applied_spans[1].rule_id == "c2s_0xB685_crc16_trailer"
    assert r1.applied_spans[1].action == "recompute_c2s_crc16"
    assert (r1.applied_spans[1].offset, r1.applied_spans[1].length) == (len(masked_body) - 2, 2)

    for crc_idx in (-1, -2):
        tampered = bytearray(f1)
        tampered[crc_idx] ^= 0x01
        with pytest.raises(MaskGuardViolation) as exc_info:
            mask_engine.mask_frame(bytes(tampered), "C2S")
        assert exc_info.value.guard_kind == "c2s_crc16_trailer"

    bare1 = _make_switch_channel_c2s_frame("CH_01", "tester01", str(uuid.uuid4()), with_trailer=False)
    bare2 = _make_switch_channel_c2s_frame("CH_01", "tester01", str(uuid.uuid4()), with_trailer=False)
    rb1 = mask_engine.mask_frame(bare1, "C2S")
    rb2 = mask_engine.mask_frame(bare2, "C2S")
    assert rb1.sha256_hex == rb2.sha256_hex and len(rb1.applied_spans) == 1
    _assert_every_unmasked_byte_detects_1bit_flip(mask_engine, f1, direction="C2S")


def test_session_backfill_unit_and_crc16_recalculation() -> None:
    live_uuid = str(uuid.uuid4())
    s2c_allow = _make_allow_switch_frame(live_uuid, game_port=29999)
    ctx = SessionContext()
    info = extract_allow_switch_channel(s2c_allow, ctx)
    assert info.session_key == live_uuid
    assert ctx.require("sessionKey") == live_uuid
    assert ctx.require("gamePort") == "29999"

    stale_c2s = _make_switch_channel_c2s_frame("CH_01", "tester01", str(uuid.uuid4()), seq_byte=42)
    _, _, op_in, body_in = parse_frame(stale_c2s)
    assert verify_c2s_trailer(op_in, body_in)

    backfilled = backfill_switch_channel_c2s(stale_c2s, ctx, verify_input_crc=True)
    _, _, op_out, body_out = parse_frame(backfilled)
    assert op_out == OP_SWITCH_CHANNEL_C2S
    assert body_out[-3] == 42
    assert verify_c2s_trailer(op_out, body_out)
    assert live_uuid.encode("utf-16-le") in body_out

    # Flipping 1 bit in CRC must fail verification
    corrupted = bytearray(body_out)
    corrupted[-1] ^= 0x01
    assert not verify_c2s_trailer(op_out, bytes(corrupted))


def _recv_exact(sock: socket.socket, count: int) -> bytes:
    buf = bytearray()
    while len(buf) < count:
        chunk = sock.recv(count - len(buf))
        if not chunk:
            raise EOFError("Socket closed prematurely")
        buf.extend(chunk)
    return bytes(buf)


def _recv_frame(sock: socket.socket) -> bytes:
    header = _recv_exact(sock, FRAME_HEADER_LEN)
    total_len = struct.unpack_from("<H", header, 0)[0]
    return header + _recv_exact(sock, total_len - FRAME_HEADER_LEN)


def _start_loopback_listener() -> tuple[socket.socket, int]:
    sock = socket.socket(socket.AF_INET, socket.SOCK_STREAM)
    sock.bind(("127.0.0.1", 0))
    sock.listen(1)
    return sock, sock.getsockname()[1]


def _run_single_loopback_replay(
    mask_engine: DynamicMaskEngine,
    template_c2s: bytes,
    run_idx: int,
) -> list[str]:
    issued_token = str(uuid.uuid4())
    run_dt = datetime(2026, 12, 30, 12, run_idx, 10 + run_idx, 100000 * (run_idx + 1))
    run_iso = f"2026-12-30T12:0{run_idx}:10.{123 + run_idx}" if run_idx != 1 else "2026-12-30T12:01:11"
    run_serial = 500_000 + run_idx * 777
    gw_sock, gw_port = _start_loopback_listener()
    game_sock, game_port = _start_loopback_listener()
    gw_frames = (
        _make_who_are_you_frame(run_dt),
        _make_config_end_frame(0xFF7A, run_dt),
        _make_config_end_frame(0x5BC5, run_dt),
        _make_config_end_frame(0xF6BC, run_dt),
        _make_logon_frame(run_iso, run_dt),
        _make_allow_switch_frame(issued_token, game_port=game_port),
    )
    game_accepted = {"ok": False}

    def _serve_gateway() -> None:
        conn, _ = gw_sock.accept()
        with conn:
            for frame in gw_frames:
                conn.sendall(frame)

    def _serve_game() -> None:
        conn, _ = game_sock.accept()
        with conn:
            c2s = _recv_frame(conn)
            _, _, op, body = parse_frame(c2s)
            valid = op == OP_SWITCH_CHANNEL_C2S and verify_c2s_trailer(op, body)
            if valid and issued_token.encode("utf-16-le") in body:
                game_accepted["ok"] = True
                conn.sendall(_make_dynamic_info_frame(run_dt, item_serial=run_serial))

    t_gw = threading.Thread(target=_serve_gateway, daemon=True)
    t_game = threading.Thread(target=_serve_game, daemon=True)
    t_gw.start()
    t_game.start()
    digests = _execute_loopback_client(mask_engine, template_c2s, gw_port)
    t_gw.join(timeout=5.0)
    t_game.join(timeout=5.0)
    gw_sock.close()
    game_sock.close()
    assert game_accepted["ok"] is True
    return digests


def _execute_loopback_client(
    mask_engine: DynamicMaskEngine,
    template_c2s: bytes,
    gw_port: int,
) -> list[str]:
    pipeline = SessionBackfillPipeline()
    normalizer = ItemSerialNormalizer()
    digests: list[str] = []
    with socket.create_connection(("127.0.0.1", gw_port), timeout=5.0) as client_gw:
        for _ in range(6):
            s2c = _recv_frame(client_gw)
            pipeline.on_s2c_frame(s2c)
            digests.append(mask_engine.mask_frame(s2c, "S2C", normalizer).sha256_hex)
    backfilled_c2s = pipeline.prepare_c2s_frame(template_c2s)
    target_port = int(pipeline.ctx.require("gamePort"))
    with socket.create_connection(("127.0.0.1", target_port), timeout=5.0) as client_game:
        client_game.sendall(backfilled_c2s)
        s2c_dyn = _recv_frame(client_game)
        digests.append(mask_engine.mask_frame(s2c_dyn, "S2C", normalizer).sha256_hex)
    return digests


def test_end_to_end_loopback_three_consecutive_replays(mask_engine: DynamicMaskEngine) -> None:
    """3 consecutive cross-port Gateway->Game replays with fresh clocks, UUIDs, ports, and ItemSerials."""
    template_c2s = _make_switch_channel_c2s_frame("CH_01", "tester01", str(uuid.uuid4()), seq_byte=9)
    run_digests = [
        _run_single_loopback_replay(mask_engine, template_c2s, run_idx)
        for run_idx in range(3)
    ]
    assert run_digests[0] == run_digests[1] == run_digests[2]


def _create_seed_db(seed_db: Path) -> None:
    conn = sqlite3.connect(seed_db)
    conn.execute("CREATE TABLE probe (id INTEGER PRIMARY KEY, note TEXT)")
    conn.execute("INSERT INTO probe (id, note) VALUES (1, 'golden')")
    conn.commit()
    conn.close()


def test_sandbox_launcher_flags_and_sqlite_isolation(tmp_path: Path) -> None:
    seed_db = tmp_path / "seed.db"
    _create_seed_db(seed_db)
    with pytest.raises(ValueError):
        clone_sqlite_db(seed_db, seed_db)

    ports = allocate_free_ports(3)
    assert len(set(ports)) == 3 and all(1024 <= p <= 65535 for p in ports)

    fake_jar = tmp_path / "server.jar"
    fake_jar.write_bytes(b"PK\x05\x06" + b"\x00" * 18)
    cfg = SandboxConfig(
        jar_path=fake_jar,
        seed_db_path=seed_db,
        work_dir=tmp_path / "sandbox_run",
        config_path=REPO_ROOT / "config.properties",
        java_bin="/usr/bin/java",
    )
    server = SandboxServer(cfg)
    joined = " ".join(server.prepare())

    assert server.db_path.is_file() and server.db_path != seed_db
    sconn = sqlite3.connect(server.db_path)
    sconn.execute("UPDATE probe SET note='mutated' WHERE id=1")
    sconn.commit()
    sconn.close()
    oconn = sqlite3.connect(seed_db)
    assert oconn.execute("SELECT note FROM probe WHERE id=1").fetchone() == ("golden",)
    oconn.close()

    expected_flags = (
        f"-Djfzr.db.path={server.db_path.as_posix()}",
        f"-Djfzr.port.worldstatus={server.ports[0]}",
        f"-Djfzr.port.gateway={server.ports[1]}",
        f"-Djfzr.port.game={server.ports[2]}",
        "-Djfzr.keepalive.enabled=false",
        "-Djfzr.gateway.auto.advance=false",
        "-Djfzr.net.maxPps.worldstatus=10000",
        "-Djfzr.net.maxPps.gateway=10000",
        "-Djfzr.net.maxPps.game=10000",
        "-Djfzr.net.maxFramesPerRead=4096",
    )
    for flag in expected_flags:
        assert flag in joined
