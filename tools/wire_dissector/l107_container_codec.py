# 【模块职责】解析 6 字节协议帧头并递归解包 0x73DE 容器流，自动剥离心跳子帧 0x73DE/0x0237。
# 【上游入口与下游输出】对齐 FrameCodec.java 与 ConnectionHandler.java，向 RawLzma 解压与红蓝 Diff 管线输出规范化业务子帧。
# 【线程模型与不变量】纯函数无共享可变状态；强制校验帧长、流哈希与递归深度，严禁静默丢弃损坏帧。
# 【安全修改指南（供人类与轻量 AI 阅读）】修改容器拆包或心跳规则后运行 python3 -m unittest discover -s tools/wire_dissector -p "l107_test_dissector.py" -v。

from __future__ import annotations

from dataclasses import dataclass
import struct

try:
    from .l107_opcode_registry import OpcodeRegistry
except ImportError:
    from l107_opcode_registry import OpcodeRegistry

HEADER_LEN = 6
MAX_FRAME_U16 = 65535
HASH_NETSTREAM = 0x55E0
HASH_COMPRESSED = 0x73DE
HASH_ADDITIONAL = 0xFCAA
KNOWN_STREAM_HASHES = frozenset({HASH_NETSTREAM, HASH_COMPRESSED, HASH_ADDITIONAL})
OP_HEARTBEAT = 0x0237
DEFAULT_MAX_CONTAINER_DEPTH = 8


class ContainerFrameError(ValueError):
    """Raised when a wire frame header or 0x73DE container structure is invalid."""


@dataclass(frozen=True)
class WireHeader:
    total_length: int
    stream_hash: int
    opcode_id: int


@dataclass(frozen=True)
class StrippedHeartbeat:
    path: str
    stream_hash: int
    opcode_id: int
    total_length: int


@dataclass(frozen=True)
class NormalizedFrame:
    path: str
    frame_index: int
    inner_indices: tuple[int, ...]
    stream_hash: int
    opcode_id: int
    body: bytes
    from_container: bool
    warning: str = ""


@dataclass(frozen=True)
class UnpackResult:
    business_frames: tuple[NormalizedFrame, ...]
    stripped_heartbeats: tuple[StrippedHeartbeat, ...]


def build_wire_frame(stream_hash: int, opcode_id: int, body: bytes) -> bytes:
    if stream_hash not in KNOWN_STREAM_HASHES:
        raise ContainerFrameError(f"Unknown stream hash 0x{stream_hash:04X}")
    if not 0 <= opcode_id <= 0xFFFF:
        raise ContainerFrameError(f"Opcode out of u16 range: {opcode_id}")
    total_length = HEADER_LEN + len(body)
    if total_length > MAX_FRAME_U16:
        raise ContainerFrameError(f"Frame total length exceeds u16 limit: {total_length}")
    return struct.pack("<HHH", total_length, stream_hash, opcode_id) + body


def parse_wire_header(frame_bytes: bytes) -> WireHeader:
    if len(frame_bytes) < HEADER_LEN:
        raise ContainerFrameError(f"Frame shorter than 6-byte header: {len(frame_bytes)}B")
    total_length, stream_hash, opcode_id = struct.unpack_from("<HHH", frame_bytes, 0)
    if total_length < HEADER_LEN:
        raise ContainerFrameError(f"Invalid frame total_length={total_length} (< 6)")
    if total_length > len(frame_bytes):
        raise ContainerFrameError(
            f"Truncated frame: header declares {total_length}B, got {len(frame_bytes)}B"
        )
    if total_length < len(frame_bytes):
        raise ContainerFrameError(
            f"Trailing bytes after frame: header declares {total_length}B, got {len(frame_bytes)}B"
        )
    if stream_hash not in KNOWN_STREAM_HASHES:
        raise ContainerFrameError(f"Unknown stream hash 0x{stream_hash:04X}")
    return WireHeader(total_length, stream_hash, opcode_id)


def is_heartbeat_header(header: WireHeader) -> bool:
    if header.opcode_id == OP_HEARTBEAT:
        return True
    return header.stream_hash == HASH_COMPRESSED and header.opcode_id == OP_HEARTBEAT


def _try_split_structured_subframes(body: bytes) -> list[bytes] | None:
    if len(body) < HEADER_LEN:
        return None
    subframes: list[bytes] = []
    cursor = 0
    while cursor < len(body):
        if len(body) - cursor < HEADER_LEN:
            return None
        sub_len, sub_hash, _ = struct.unpack_from("<HHH", body, cursor)
        if sub_len < HEADER_LEN or sub_hash not in KNOWN_STREAM_HASHES:
            return None
        if cursor + sub_len > len(body):
            return None
        subframes.append(body[cursor : cursor + sub_len])
        cursor += sub_len
    return subframes if subframes else None


def _scan_embedded_netstream(frame_bytes: bytes) -> tuple[int, bytes] | None:
    if len(frame_bytes) < 12:
        return None
    limit = len(frame_bytes) - 4
    for offset in range(HEADER_LEN, limit + 1):
        if frame_bytes[offset] == 0xE0 and frame_bytes[offset + 1] == 0x55:
            inner_opcode = struct.unpack_from("<H", frame_bytes, offset + 2)[0]
            return inner_opcode, frame_bytes[offset + 4 :]
    return None


def _format_path(frame_index: int, inner_indices: tuple[int, ...]) -> str:
    parts = [f"frame#{frame_index}"]
    for idx in inner_indices:
        parts.append(f"inner#{idx}")
    return " -> ".join(parts)


def _unwrap_recursive(
    frame_bytes: bytes,
    frame_index: int,
    inner_indices: tuple[int, ...],
    registry: OpcodeRegistry | None,
    depth: int,
    max_depth: int,
    business_out: list[NormalizedFrame],
    heartbeats_out: list[StrippedHeartbeat],
) -> None:
    if depth > max_depth:
        raise ContainerFrameError(f"0x73DE container recursion depth exceeded limit {max_depth}")
    header = parse_wire_header(frame_bytes)
    path = _format_path(frame_index, inner_indices)
    if is_heartbeat_header(header):
        heartbeats_out.append(
            StrippedHeartbeat(path, header.stream_hash, header.opcode_id, header.total_length)
        )
        return
    if header.stream_hash != HASH_COMPRESSED:
        business_out.append(
            NormalizedFrame(
                path=path,
                frame_index=frame_index,
                inner_indices=inner_indices,
                stream_hash=header.stream_hash,
                opcode_id=header.opcode_id,
                body=frame_bytes[HEADER_LEN:],
                from_container=bool(inner_indices),
            )
        )
        return
    _unwrap_73de_body(
        frame_bytes,
        header,
        frame_index,
        inner_indices,
        registry,
        depth,
        max_depth,
        business_out,
        heartbeats_out,
    )


def _unwrap_raw_scan_fallback(
    frame_bytes: bytes,
    header: WireHeader,
    frame_index: int,
    inner_indices: tuple[int, ...],
    registry: OpcodeRegistry | None,
    business_out: list[NormalizedFrame],
) -> None:
    embedded = _scan_embedded_netstream(frame_bytes)
    if embedded is not None:
        inner_opcode, inner_body = embedded
        if registry is None or registry.contains_opcode(inner_opcode):
            inner_idx = inner_indices + (0,)
            business_out.append(
                NormalizedFrame(
                    path=_format_path(frame_index, inner_idx),
                    frame_index=frame_index,
                    inner_indices=inner_idx,
                    stream_hash=HASH_NETSTREAM,
                    opcode_id=inner_opcode,
                    body=inner_body,
                    from_container=True,
                )
            )
            return
        warn = f"container_scan_unknown_inner_opcode=0x{inner_opcode:04X}; fallback_to_outer"
    else:
        warn = "container_without_0x55E0_subframe; kept_outer"
    business_out.append(
        NormalizedFrame(
            path=_format_path(frame_index, inner_indices),
            frame_index=frame_index,
            inner_indices=inner_indices,
            stream_hash=header.stream_hash,
            opcode_id=header.opcode_id,
            body=frame_bytes[HEADER_LEN:],
            from_container=bool(inner_indices),
            warning=warn,
        )
    )


def _unwrap_73de_body(
    frame_bytes: bytes,
    header: WireHeader,
    frame_index: int,
    inner_indices: tuple[int, ...],
    registry: OpcodeRegistry | None,
    depth: int,
    max_depth: int,
    business_out: list[NormalizedFrame],
    heartbeats_out: list[StrippedHeartbeat],
) -> None:
    subframes = _try_split_structured_subframes(frame_bytes[HEADER_LEN:])
    if subframes is None:
        _unwrap_raw_scan_fallback(
            frame_bytes, header, frame_index, inner_indices, registry, business_out
        )
        return
    for idx, sub in enumerate(subframes):
        _unwrap_recursive(
            sub,
            frame_index,
            inner_indices + (idx,),
            registry,
            depth + 1,
            max_depth,
            business_out,
            heartbeats_out,
        )


def unwrap_frame(
    frame_bytes: bytes,
    frame_index: int,
    registry: OpcodeRegistry | None = None,
    max_depth: int = DEFAULT_MAX_CONTAINER_DEPTH,
) -> UnpackResult:
    business: list[NormalizedFrame] = []
    heartbeats: list[StrippedHeartbeat] = []
    _unwrap_recursive(
        frame_bytes, frame_index, (), registry, 0, max_depth, business, heartbeats
    )
    return UnpackResult(tuple(business), tuple(heartbeats))


def unpack_stream(
    frames: list[bytes] | tuple[bytes, ...],
    registry: OpcodeRegistry | None = None,
    max_depth: int = DEFAULT_MAX_CONTAINER_DEPTH,
) -> UnpackResult:
    business: list[NormalizedFrame] = []
    heartbeats: list[StrippedHeartbeat] = []
    for frame_index, frame_bytes in enumerate(frames):
        _unwrap_recursive(
            frame_bytes, frame_index, (), registry, 0, max_depth, business, heartbeats
        )
    return UnpackResult(tuple(business), tuple(heartbeats))
