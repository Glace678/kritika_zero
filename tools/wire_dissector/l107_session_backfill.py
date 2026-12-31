# 【模块职责】实现动态会话变量提取（0x706C sessionKey 等）与 C2S 帧回填及 CRC-16/IBM 尾标重算管线。
# 【上游入口与下游输出】接收 S2C AllowSwitchChannel(0x706C) 提取令牌存入 SessionContext，回填 C2S SwitchChannel(0xB685) 供切线发送。
# 【线程模型与不变量】SessionContext 按单次回放独占持有；提取与回填前均通过 uuid_utf16le 守卫，CRC-16 严格对齐 NativeRequestEnvelope。
# 【安全修改指南（供人类与轻量 AI 阅读）】变更切线字段顺序或 CRC 逻辑后，运行 l107_test_suite.py 验单元测试与 TCP 回环测试。
"""Session context extraction and C2S backfill pipeline with CRC-16/IBM recalculation."""

from __future__ import annotations

from dataclasses import dataclass
import struct

try:
    from .l107_format_guards import validate_uuid_utf16le
    from .l107_wire_primitives import (
        TRAILER_BYTES,
        append_c2s_trailer,
        build_frame,
        encode_wstring,
        hash16,
        parse_frame,
        read_narrow_string,
        read_wstring,
        verify_c2s_trailer,
    )
except ImportError:
    from l107_format_guards import validate_uuid_utf16le
    from l107_wire_primitives import (
        TRAILER_BYTES,
        append_c2s_trailer,
        build_frame,
        encode_wstring,
        hash16,
        parse_frame,
        read_narrow_string,
        read_wstring,
        verify_c2s_trailer,
    )

OP_ALLOW_SWITCH_CHANNEL = 0x706C  # 28780 (S2C)
OP_SWITCH_CHANNEL_C2S = 0xB685  # 46725 (C2S)

_STAGE_ADDR_TAG = hash16("StageServerAddresses")
_ARRAY_TYPE_TAG = hash16("array")
_NET_ADDRESS_TYPE = hash16("AllM::Net::Address")


@dataclass(frozen=True)
class StageServerAddress:
    """Single stage/game server endpoint advertised inside 0x706C."""

    ip: str
    port: int


@dataclass(frozen=True)
class AllowSwitchChannelInfo:
    """Decoded S2C 0x706C AllowSwitchChannel payload."""

    result: int
    channel_id: str
    account_id: str
    session_key: str
    addresses: tuple[StageServerAddress, ...]
    prev_channel_id: str


class SessionContext:
    """Mutable per-replay session variable store for cross-port token handoff."""

    def __init__(self) -> None:
        self._vars: dict[str, str] = {}

    def set(self, key: str, value: str) -> None:
        self._vars[key] = value

    def get(self, key: str, default: str | None = None) -> str | None:
        return self._vars.get(key, default)

    def require(self, key: str) -> str:
        value = self._vars.get(key)
        if value is None or not value:
            raise KeyError(f"SessionContext missing required variable: {key!r}")
        return value

    def snapshot(self) -> dict[str, str]:
        return dict(self._vars)


def _read_stage_addresses(body: bytes, offset: int) -> tuple[tuple[StageServerAddress, ...], int]:
    if offset + 8 > len(body):
        raise ValueError("Truncated StageServerAddresses header in 0x706C")
    tag16, type16, count = struct.unpack_from("<HHI", body, offset)
    if tag16 != _STAGE_ADDR_TAG or type16 != _ARRAY_TYPE_TAG:
        raise ValueError(
            f"Unexpected StageServerAddresses header: tag16={tag16}, type16={type16}"
        )
    pos = offset + 8
    addrs: list[StageServerAddress] = []
    for idx in range(count):
        if pos + 4 > len(body):
            raise ValueError("Truncated AllM::Net::Address object header in 0x706C")
        item_tag, item_type = struct.unpack_from("<HH", body, pos)
        expected_tag = hash16(f"item_{idx}")
        if item_tag != expected_tag or item_type != _NET_ADDRESS_TYPE:
            raise ValueError(
                f"Unexpected address item_{idx} header: tag={item_tag}, type={item_type}"
            )
        pos += 4
        ip, _, pos = read_narrow_string(body, pos)
        if pos + 2 > len(body):
            raise ValueError("Truncated port u16 in 0x706C StageServerAddresses")
        port = struct.unpack_from("<H", body, pos)[0]
        pos += 2
        addrs.append(StageServerAddress(ip=ip, port=port))
    return tuple(addrs), pos


def extract_allow_switch_channel(
    frame: bytes,
    ctx: SessionContext | None = None,
) -> AllowSwitchChannelInfo:
    """Decode S2C 0x706C AllowSwitchChannel, validate UUID sessionKey, and update SessionContext."""
    _, _, opcode, body = parse_frame(frame)
    if opcode != OP_ALLOW_SWITCH_CHANNEL:
        raise ValueError(
            f"Expected S2C AllowSwitchChannel (0x706C), got 0x{opcode:04X}"
        )
    if len(body) < 4:
        raise ValueError("0x706C body too short for u32 result")
    result = struct.unpack_from("<I", body, 0)[0]
    channel_id, _, pos = read_wstring(body, 4)
    account_id, _, pos = read_wstring(body, pos)
    session_key, key_start, pos = read_wstring(body, pos)
    key_raw = body[key_start : pos - 2]
    validate_uuid_utf16le(
        key_raw,
        opcode=OP_ALLOW_SWITCH_CHANNEL,
        rule_id="session_extract_0x706C_sessionKey",
        offset=key_start,
        allow_nil=False,
    )
    addresses, pos = _read_stage_addresses(body, pos)
    prev_channel_id, _, pos = read_wstring(body, pos)
    if pos != len(body):
        raise ValueError(f"Trailing bytes in 0x706C: parsed={pos}, total={len(body)}")
    info = AllowSwitchChannelInfo(
        result=result,
        channel_id=channel_id,
        account_id=account_id,
        session_key=session_key,
        addresses=addresses,
        prev_channel_id=prev_channel_id,
    )
    if ctx is not None:
        ctx.set("sessionKey", info.session_key)
        ctx.set("channelId", info.channel_id)
        ctx.set("accountId", info.account_id)
        ctx.set("prevChannelId", info.prev_channel_id)
        if info.addresses:
            ctx.set("gameHost", info.addresses[0].ip)
            ctx.set("gamePort", str(info.addresses[0].port))
    return info


def backfill_switch_channel_c2s(
    frame: bytes,
    ctx: SessionContext,
    *,
    override_channel: bool = False,
    override_account: bool = False,
    verify_input_crc: bool = False,
) -> bytes:
    """Backfill sessionKey into C2S SwitchChannel (0xB685) and recalculate 3-byte CRC-16 trailer."""
    _, stream_hash, opcode, body = parse_frame(frame)
    if opcode != OP_SWITCH_CHANNEL_C2S:
        raise ValueError(f"Expected C2S SwitchChannel (0xB685), got 0x{opcode:04X}")
    channel, _, pos = read_wstring(body, 0)
    account, _, pos = read_wstring(body, pos)
    _, _, pos = read_wstring(body, pos)
    remaining = len(body) - pos
    if remaining not in (0, TRAILER_BYTES):
        raise ValueError(f"Unexpected C2S 0xB685 trailing byte count: {remaining}")
    if verify_input_crc and remaining == TRAILER_BYTES:
        if not verify_c2s_trailer(opcode, body, stream_hash):
            raise ValueError("Input C2S 0xB685 frame has invalid CRC-16 trailer")

    new_key = ctx.require("sessionKey")
    validate_uuid_utf16le(
        new_key.encode("utf-16-le"),
        opcode=OP_SWITCH_CHANNEL_C2S,
        rule_id="session_backfill_0xB685_sessionKey",
        offset=0,
        allow_nil=False,
    )
    new_channel = ctx.require("channelId") if override_channel else channel
    new_account = ctx.require("accountId") if override_account else account
    new_payload = encode_wstring(new_channel) + encode_wstring(new_account) + encode_wstring(new_key)
    if remaining == TRAILER_BYTES:
        seq_byte = body[-3]
        new_body = append_c2s_trailer(opcode, new_payload, seq_byte=seq_byte, stream_hash=stream_hash)
    else:
        new_body = new_payload
    return build_frame(opcode, new_body, stream_hash)


class SessionBackfillPipeline:
    """Stateful replay hook that extracts S2C session tokens and backfills C2S frames."""

    def __init__(self, ctx: SessionContext | None = None) -> None:
        self.ctx = ctx if ctx is not None else SessionContext()

    def on_s2c_frame(self, frame: bytes) -> AllowSwitchChannelInfo | None:
        _, _, opcode, _ = parse_frame(frame)
        if opcode == OP_ALLOW_SWITCH_CHANNEL:
            return extract_allow_switch_channel(frame, self.ctx)
        return None

    def prepare_c2s_frame(
        self,
        frame: bytes,
        *,
        override_channel: bool = False,
        override_account: bool = False,
    ) -> bytes:
        _, _, opcode, _ = parse_frame(frame)
        if opcode == OP_SWITCH_CHANNEL_C2S:
            return backfill_switch_channel_c2s(
                frame,
                self.ctx,
                override_channel=override_channel,
                override_account=override_account,
            )
        return frame
