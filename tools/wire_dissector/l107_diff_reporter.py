# 【模块职责】串联方向消歧、0x73DE 解包与 RawLzma 解压，执行逐字节 SHA-256 锁死并渲染终端红蓝/纯文本/JSON Diff 报告。
# 【上游入口与下游输出】接收双端原始帧序列，输出含容器路径、精确偏移与前后 16 字节上下文的回归定位报告。
# 【线程模型与不变量】无状态纯比对管线；任何解压失败或防炸弹超限均显式标记帧失败，严禁静默跳过比对。
# 【安全修改指南（供人类与轻量 AI 阅读）】调整上下文窗口或输出格式后运行 python3 -m unittest discover -s tools/wire_dissector -p "l107_test_*.py" -v。

from __future__ import annotations

from dataclasses import dataclass, field
import hashlib

from .l107_container_codec import ContainerFrameError, NormalizedFrame, unwrap_frame
from .l107_diff_render import (
    ANSI_BLUE,
    ANSI_BOLD_BLUE,
    ANSI_BOLD_RED,
    ANSI_CYAN,
    ANSI_GREEN,
    ANSI_RED,
    ANSI_RESET,
    ANSI_YELLOW,
    render_ansi,
    render_json,
    render_text,
)
from .l107_opcode_registry import OpcodeRegistry, OpcodeResolution, normalize_direction
from .l107_raw_lzma import (
    DEFAULT_MAX_DECOMPRESS_BYTES,
    DEFAULT_MAX_EXPANSION_RATIO,
    RawLzmaError,
    extract_lzma_plaintext,
    is_lzma_opcode,
)

DEFAULT_CONTEXT_BYTES = 16

__all__ = [
    "ANSI_BLUE",
    "ANSI_BOLD_BLUE",
    "ANSI_BOLD_RED",
    "ANSI_CYAN",
    "ANSI_GREEN",
    "ANSI_RED",
    "ANSI_RESET",
    "ANSI_YELLOW",
    "ByteDiffDetail",
    "DiffReport",
    "FrameDiff",
    "FrameInput",
    "LockedFrame",
    "compare_sessions",
    "diff_bytes",
    "normalize_session",
    "render_ansi",
    "render_json",
    "render_text",
    "sha256_hex",
]


@dataclass(frozen=True)
class FrameInput:
    direction: str
    frame_bytes: bytes
    port: int | None = None
    context_hint: str | None = None


@dataclass(frozen=True)
class LockedFrame:
    path: str
    frame_index: int
    inner_indices: tuple[int, ...]
    direction: str
    port: int | None
    opcode_id: int
    resolution: OpcodeResolution
    view: str
    payload_bytes: bytes
    sha256: str
    raw_body_sha256: str
    metadata: dict[str, object] = field(default_factory=dict)
    warning: str = ""
    error_type: str = ""
    error_message: str = ""
    stream_hash: int = 0

    @property
    def failed(self) -> bool:
        return bool(self.error_type)


@dataclass(frozen=True)
class ByteDiffDetail:
    offset: int
    expected_byte: int | None
    actual_byte: int | None
    expected_length: int
    actual_length: int
    total_diff_bytes: int
    context_start: int
    expected_slice: bytes
    actual_slice: bytes


@dataclass(frozen=True)
class FrameDiff:
    path: str
    view: str
    direction: str
    opcode_id: int
    opcode_label: str
    status: str
    expected_sha256: str
    actual_sha256: str
    byte_diff: ByteDiffDetail | None = None
    error_type: str = ""
    error_message: str = ""
    warning: str = ""
    expected_stream_hash: int | None = None
    actual_stream_hash: int | None = None
    metadata_diff: tuple[tuple[str, object, object], ...] = ()


@dataclass(frozen=True)
class DiffReport:
    passed: bool
    total_expected_frames: int
    total_actual_frames: int
    stripped_expected_heartbeats: int
    stripped_actual_heartbeats: int
    matched_count: int
    mismatch_count: int
    error_count: int
    diffs: tuple[FrameDiff, ...]


def sha256_hex(data: bytes) -> str:
    return hashlib.sha256(data).hexdigest()


def diff_bytes(
    expected: bytes,
    actual: bytes,
    context_bytes: int = DEFAULT_CONTEXT_BYTES,
) -> ByteDiffDetail | None:
    if expected == actual:
        return None
    min_len = min(len(expected), len(actual))
    first_offset = min_len
    diff_count = abs(len(expected) - len(actual))
    found = False
    for idx in range(min_len):
        if expected[idx] != actual[idx]:
            diff_count += 1
            if not found:
                first_offset = idx
                found = True
    exp_byte = expected[first_offset] if first_offset < len(expected) else None
    act_byte = actual[first_offset] if first_offset < len(actual) else None
    ctx_start = max(0, first_offset - context_bytes)
    ctx_end = first_offset + context_bytes + 1
    return ByteDiffDetail(
        offset=first_offset,
        expected_byte=exp_byte,
        actual_byte=act_byte,
        expected_length=len(expected),
        actual_length=len(actual),
        total_diff_bytes=diff_count,
        context_start=ctx_start,
        expected_slice=expected[ctx_start:ctx_end],
        actual_slice=actual[ctx_start:ctx_end],
    )


def _lock_lzma_frame(
    norm: NormalizedFrame,
    frame_in: FrameInput,
    direction: str,
    resolution: OpcodeResolution,
    raw_sha: str,
    max_output_bytes: int,
    max_expansion_ratio: int,
) -> LockedFrame:
    try:
        decoded = extract_lzma_plaintext(
            norm.opcode_id, norm.body, max_output_bytes, max_expansion_ratio
        )
    except RawLzmaError as exc:
        return LockedFrame(
            path=norm.path,
            frame_index=norm.frame_index,
            inner_indices=norm.inner_indices,
            direction=direction,
            port=frame_in.port,
            opcode_id=norm.opcode_id,
            resolution=resolution,
            view="lzma_plain",
            payload_bytes=b"",
            sha256="",
            raw_body_sha256=raw_sha,
            warning=norm.warning,
            error_type=type(exc).__name__,
            error_message=str(exc),
            stream_hash=norm.stream_hash,
        )
    assert decoded is not None
    return LockedFrame(
        path=norm.path,
        frame_index=norm.frame_index,
        inner_indices=norm.inner_indices,
        direction=direction,
        port=frame_in.port,
        opcode_id=norm.opcode_id,
        resolution=resolution,
        view=decoded.view,
        payload_bytes=decoded.plaintext,
        sha256=sha256_hex(decoded.plaintext),
        raw_body_sha256=raw_sha,
        metadata=dict(decoded.metadata),
        warning=norm.warning,
        stream_hash=norm.stream_hash,
    )


def _lock_normalized_frame(
    norm: NormalizedFrame,
    frame_in: FrameInput,
    registry: OpcodeRegistry,
    max_output_bytes: int,
    max_expansion_ratio: int,
) -> LockedFrame:
    direction = normalize_direction(frame_in.direction)
    resolution = registry.resolve(
        direction, norm.opcode_id, port=frame_in.port, context_hint=frame_in.context_hint
    )
    raw_sha = sha256_hex(norm.body)
    if is_lzma_opcode(norm.opcode_id):
        return _lock_lzma_frame(
            norm, frame_in, direction, resolution, raw_sha, max_output_bytes, max_expansion_ratio
        )
    return LockedFrame(
        path=norm.path,
        frame_index=norm.frame_index,
        inner_indices=norm.inner_indices,
        direction=direction,
        port=frame_in.port,
        opcode_id=norm.opcode_id,
        resolution=resolution,
        view="raw_body",
        payload_bytes=norm.body,
        sha256=raw_sha,
        raw_body_sha256=raw_sha,
        warning=norm.warning,
        stream_hash=norm.stream_hash,
    )


def normalize_session(
    frames: list[FrameInput] | tuple[FrameInput, ...],
    registry: OpcodeRegistry,
    max_output_bytes: int = DEFAULT_MAX_DECOMPRESS_BYTES,
    max_expansion_ratio: int = DEFAULT_MAX_EXPANSION_RATIO,
) -> tuple[tuple[LockedFrame, ...], int]:
    locked: list[LockedFrame] = []
    stripped_hb = 0
    for idx, frame_in in enumerate(frames):
        direction = normalize_direction(frame_in.direction)
        try:
            unpacked = unwrap_frame(frame_in.frame_bytes, idx, registry=registry)
        except ContainerFrameError as exc:
            res = registry.resolve(direction, 0, port=frame_in.port)
            locked.append(
                LockedFrame(
                    path=f"frame#{idx}",
                    frame_index=idx,
                    inner_indices=(),
                    direction=direction,
                    port=frame_in.port,
                    opcode_id=0,
                    resolution=res,
                    view="wire_frame",
                    payload_bytes=b"",
                    sha256="",
                    raw_body_sha256=sha256_hex(frame_in.frame_bytes),
                    error_type=type(exc).__name__,
                    error_message=str(exc),
                )
            )
            continue
        stripped_hb += len(unpacked.stripped_heartbeats)
        for norm in unpacked.business_frames:
            locked.append(
                _lock_normalized_frame(
                    norm, frame_in, registry, max_output_bytes, max_expansion_ratio
                )
            )
    return tuple(locked), stripped_hb


def _diff_missing_side(
    exp: LockedFrame | None,
    act: LockedFrame | None,
) -> FrameDiff:
    if exp is None and act is not None:
        return FrameDiff(
            path=act.path,
            view=act.view,
            direction=act.direction,
            opcode_id=act.opcode_id,
            opcode_label=act.resolution.display_label(),
            status="extra_actual",
            expected_sha256="",
            actual_sha256=act.sha256,
            error_type=act.error_type,
            error_message=act.error_message,
        )
    assert exp is not None
    return FrameDiff(
        path=exp.path,
        view=exp.view,
        direction=exp.direction,
        opcode_id=exp.opcode_id,
        opcode_label=exp.resolution.display_label(),
        status="missing_actual",
        expected_sha256=exp.sha256,
        actual_sha256="",
        error_type=exp.error_type,
        error_message=exp.error_message,
    )


def _make_error_diff(exp: LockedFrame, act: LockedFrame) -> FrameDiff:
    err_src = act if act.failed else exp
    err_msg = err_src.error_message
    if exp.failed and act.failed:
        err_msg = f"{act.error_message} (expected also failed: [{exp.error_type}] {exp.error_message})"
    return FrameDiff(
        path=err_src.path,
        view=err_src.view,
        direction=err_src.direction,
        opcode_id=err_src.opcode_id,
        opcode_label=err_src.resolution.display_label(),
        status="error",
        expected_sha256=exp.sha256,
        actual_sha256=act.sha256,
        error_type=err_src.error_type,
        error_message=err_msg,
    )


def _diff_metadata(
    exp_meta: dict[str, object],
    act_meta: dict[str, object],
) -> tuple[tuple[str, object, object], ...]:
    if exp_meta == act_meta:
        return ()
    diffs: list[tuple[str, object, object]] = []
    for key in sorted(set(exp_meta) | set(act_meta)):
        exp_val = exp_meta[key] if key in exp_meta else "<missing>"
        act_val = act_meta[key] if key in act_meta else "<missing>"
        if exp_val != act_val:
            diffs.append((key, exp_val, act_val))
    return tuple(diffs)


def _make_pair_mismatch(
    exp: LockedFrame,
    act: LockedFrame,
    status: str,
    context_bytes: int,
    expected_stream_hash: int | None = None,
    actual_stream_hash: int | None = None,
    metadata_diff: tuple[tuple[str, object, object], ...] = (),
) -> FrameDiff:
    return FrameDiff(
        path=act.path,
        view=act.view,
        direction=act.direction,
        opcode_id=act.opcode_id,
        opcode_label=act.resolution.display_label(),
        status=status,
        expected_sha256=exp.sha256,
        actual_sha256=act.sha256,
        byte_diff=diff_bytes(exp.payload_bytes, act.payload_bytes, context_bytes),
        warning=act.warning or exp.warning,
        expected_stream_hash=expected_stream_hash,
        actual_stream_hash=actual_stream_hash,
        metadata_diff=metadata_diff,
    )


def _compare_pair(
    exp: LockedFrame | None,
    act: LockedFrame | None,
    context_bytes: int,
) -> FrameDiff | None:
    if exp is None or act is None:
        return _diff_missing_side(exp, act)
    if exp.failed or act.failed:
        return _make_error_diff(exp, act)
    if exp.opcode_id != act.opcode_id or exp.direction != act.direction:
        label = (
            f"expected={exp.resolution.display_label()} "
            f"vs actual={act.resolution.display_label()}"
        )
        return FrameDiff(
            path=act.path,
            view=act.view,
            direction=act.direction,
            opcode_id=act.opcode_id,
            opcode_label=label,
            status="opcode_mismatch",
            expected_sha256=exp.sha256,
            actual_sha256=act.sha256,
            byte_diff=diff_bytes(exp.payload_bytes, act.payload_bytes, context_bytes),
        )
    meta_diff = _diff_metadata(exp.metadata, act.metadata)
    if exp.stream_hash != act.stream_hash:
        return _make_pair_mismatch(
            exp,
            act,
            "stream_hash_mismatch",
            context_bytes,
            expected_stream_hash=exp.stream_hash,
            actual_stream_hash=act.stream_hash,
            metadata_diff=meta_diff,
        )
    if meta_diff:
        return _make_pair_mismatch(
            exp, act, "metadata_mismatch", context_bytes, metadata_diff=meta_diff
        )
    if exp.sha256 == act.sha256 and exp.payload_bytes == act.payload_bytes:
        return None
    return _make_pair_mismatch(exp, act, "byte_mismatch", context_bytes)


def compare_sessions(
    expected_frames: list[FrameInput] | tuple[FrameInput, ...],
    actual_frames: list[FrameInput] | tuple[FrameInput, ...],
    registry: OpcodeRegistry,
    context_bytes: int = DEFAULT_CONTEXT_BYTES,
    max_output_bytes: int = DEFAULT_MAX_DECOMPRESS_BYTES,
    max_expansion_ratio: int = DEFAULT_MAX_EXPANSION_RATIO,
) -> DiffReport:
    exp_locked, exp_hb = normalize_session(
        expected_frames, registry, max_output_bytes, max_expansion_ratio
    )
    act_locked, act_hb = normalize_session(
        actual_frames, registry, max_output_bytes, max_expansion_ratio
    )
    total = max(len(exp_locked), len(act_locked))
    diffs: list[FrameDiff] = []
    matched = 0
    errors = 0
    mismatches = 0
    for idx in range(total):
        exp = exp_locked[idx] if idx < len(exp_locked) else None
        act = act_locked[idx] if idx < len(act_locked) else None
        result = _compare_pair(exp, act, context_bytes)
        if result is None:
            matched += 1
            continue
        diffs.append(result)
        if result.status == "error" or bool(result.error_type):
            errors += 1
        else:
            mismatches += 1
    return DiffReport(
        passed=(errors == 0 and mismatches == 0),
        total_expected_frames=len(exp_locked),
        total_actual_frames=len(act_locked),
        stripped_expected_heartbeats=exp_hb,
        stripped_actual_heartbeats=act_hb,
        matched_count=matched,
        mismatch_count=mismatches,
        error_count=errors,
        diffs=tuple(diffs),
    )
