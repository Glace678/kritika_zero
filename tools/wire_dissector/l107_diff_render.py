# 【模块职责】将 DiffReport 渲染为终端 ANSI 红蓝高亮、纯文本与机器可读 JSON 报告，展示偏移与前后 16 字节上下文。
# 【上游入口与下游输出】被 l107_diff_reporter 调用并再导出，纯格式化渲染不修改任何原始报告对象。
# 【线程模型与不变量】无共享可变状态；红（预期）蓝（实测）高亮严格标记首个差异字节偏移与长度变化。
# 【安全修改指南（供人类与轻量 AI 阅读）】调整展示格式后运行 python3 -m unittest discover -s tools/wire_dissector -p "l107_test_*.py" -v。

from __future__ import annotations

import json
from typing import TYPE_CHECKING

if TYPE_CHECKING:
    from .l107_diff_reporter import DiffReport, FrameDiff

ANSI_RESET = "\x1b[0m"
ANSI_RED = "\x1b[31m"
ANSI_BOLD_RED = "\x1b[1;31m"
ANSI_BLUE = "\x1b[34m"
ANSI_BOLD_BLUE = "\x1b[1;34m"
ANSI_CYAN = "\x1b[36m"
ANSI_YELLOW = "\x1b[33m"
ANSI_GREEN = "\x1b[32m"


def _format_byte_val(byte_val: int | None) -> str:
    return f"0x{byte_val:02X}" if byte_val is not None else "<EOF>"


def _format_hex_ascii(
    data: bytes,
    context_start: int,
    highlight_offset: int,
    color: str,
    bold_color: str,
    use_ansi: bool,
) -> tuple[str, str]:
    hex_parts: list[str] = []
    ascii_parts: list[str] = []
    for rel, byte_val in enumerate(data):
        abs_off = context_start + rel
        h_tok = f"{byte_val:02X}"
        a_tok = chr(byte_val) if 32 <= byte_val < 127 else "."
        if abs_off == highlight_offset:
            h_tok = f"{bold_color}[{h_tok}]{ANSI_RESET}" if use_ansi else f"[{h_tok}]"
            a_tok = f"{bold_color}{a_tok}{ANSI_RESET}" if use_ansi else a_tok
        elif use_ansi:
            h_tok = f"{color}{h_tok}{ANSI_RESET}"
        hex_parts.append(h_tok)
        ascii_parts.append(a_tok)
    return " ".join(hex_parts), "".join(ascii_parts)


def _render_field_diffs(item: FrameDiff, use_ansi: bool) -> list[str]:
    lines: list[str] = []
    if item.expected_stream_hash is not None and item.actual_stream_hash is not None:
        sh_line = (
            f"  stream_hash expected=0x{item.expected_stream_hash:04X} "
            f"actual=0x{item.actual_stream_hash:04X}"
        )
        lines.append(f"{ANSI_YELLOW}{sh_line}{ANSI_RESET}" if use_ansi else sh_line)
    for key, exp_val, act_val in item.metadata_diff:
        meta_line = f"  metadata.{key}: expected={exp_val} actual={act_val}"
        lines.append(f"{ANSI_YELLOW}{meta_line}{ANSI_RESET}" if use_ansi else meta_line)
    return lines


def _render_single_diff(item: FrameDiff, use_ansi: bool) -> list[str]:
    lines: list[str] = []
    header = f"--- {item.path} | view={item.view} | {item.opcode_label} | status={item.status}"
    lines.append(f"{ANSI_CYAN}{header}{ANSI_RESET}" if use_ansi else header)
    if item.status == "error" or item.error_type:
        err = f"  ERROR [{item.error_type}]: {item.error_message}"
        lines.append(f"{ANSI_BOLD_RED}{err}{ANSI_RESET}" if use_ansi else err)
        if item.status == "error":
            return lines
    lines.append(
        f"  SHA-256 expected={item.expected_sha256[:16]}.. actual={item.actual_sha256[:16]}.."
    )
    lines.extend(_render_field_diffs(item, use_ansi))
    detail = item.byte_diff
    if detail is None:
        return lines
    off_line = (
        f"  first_diff=0x{detail.offset:04X} ({detail.offset}) "
        f"expected={_format_byte_val(detail.expected_byte)} "
        f"actual={_format_byte_val(detail.actual_byte)} "
        f"total_diff_bytes={detail.total_diff_bytes} "
        f"len={detail.expected_length}->{detail.actual_length}"
    )
    lines.append(f"{ANSI_YELLOW}{off_line}{ANSI_RESET}" if use_ansi else off_line)
    exp_hex, exp_asc = _format_hex_ascii(
        detail.expected_slice, detail.context_start, detail.offset, ANSI_RED, ANSI_BOLD_RED, use_ansi
    )
    act_hex, act_asc = _format_hex_ascii(
        detail.actual_slice, detail.context_start, detail.offset, ANSI_BLUE, ANSI_BOLD_BLUE, use_ansi
    )
    prefix = f"0x{detail.context_start:04X}"
    exp_tag = f"{ANSI_RED}EXP(RED) {ANSI_RESET}" if use_ansi else "EXP(RED) "
    act_tag = f"{ANSI_BLUE}ACT(BLUE){ANSI_RESET}" if use_ansi else "ACT(BLUE)"
    lines.append(f"  {exp_tag} @{prefix}: {exp_hex}  |{exp_asc}|")
    lines.append(f"  {act_tag} @{prefix}: {act_hex}  |{act_asc}|")
    return lines


def _render_report(report: DiffReport, use_ansi: bool) -> str:
    status_word = "PASS" if report.passed else "FAIL"
    if use_ansi:
        color = ANSI_GREEN if report.passed else ANSI_BOLD_RED
        status_word = f"{color}{status_word}{ANSI_RESET}"
    summary = (
        f"[{status_word}] frames={report.total_expected_frames}/{report.total_actual_frames} "
        f"matched={report.matched_count} mismatch={report.mismatch_count} "
        f"errors={report.error_count} "
        f"stripped_heartbeats={report.stripped_expected_heartbeats}/{report.stripped_actual_heartbeats}"
    )
    lines = [summary]
    for item in report.diffs:
        lines.extend(_render_single_diff(item, use_ansi))
    return "\n".join(lines)


def render_ansi(report: DiffReport) -> str:
    return _render_report(report, use_ansi=True)


def render_text(report: DiffReport) -> str:
    return _render_report(report, use_ansi=False)


def _diff_to_dict(item: FrameDiff) -> dict[str, object]:
    out: dict[str, object] = {
        "path": item.path,
        "view": item.view,
        "direction": item.direction,
        "opcode_id": f"0x{item.opcode_id:04X}",
        "opcode_label": item.opcode_label,
        "status": item.status,
        "expected_sha256": item.expected_sha256,
        "actual_sha256": item.actual_sha256,
    }
    if item.error_type:
        out["error_type"] = item.error_type
        out["error_message"] = item.error_message
    if item.warning:
        out["warning"] = item.warning
    if item.expected_stream_hash is not None:
        out["expected_stream_hash"] = f"0x{item.expected_stream_hash:04X}"
    if item.actual_stream_hash is not None:
        out["actual_stream_hash"] = f"0x{item.actual_stream_hash:04X}"
    if item.metadata_diff:
        out["metadata_diff"] = [
            {"key": key, "expected": exp_val, "actual": act_val}
            for key, exp_val, act_val in item.metadata_diff
        ]
    if item.byte_diff is not None:
        detail = item.byte_diff
        out["byte_diff"] = {
            "offset": detail.offset,
            "offset_hex": f"0x{detail.offset:04X}",
            "expected_byte": _format_byte_val(detail.expected_byte),
            "actual_byte": _format_byte_val(detail.actual_byte),
            "expected_length": detail.expected_length,
            "actual_length": detail.actual_length,
            "total_diff_bytes": detail.total_diff_bytes,
            "context_start_hex": f"0x{detail.context_start:04X}",
            "expected_context_hex": detail.expected_slice.hex(" ").upper(),
            "actual_context_hex": detail.actual_slice.hex(" ").upper(),
        }
    return out


def render_json(report: DiffReport) -> str:
    payload = {
        "passed": report.passed,
        "total_expected_frames": report.total_expected_frames,
        "total_actual_frames": report.total_actual_frames,
        "stripped_expected_heartbeats": report.stripped_expected_heartbeats,
        "stripped_actual_heartbeats": report.stripped_actual_heartbeats,
        "matched_count": report.matched_count,
        "mismatch_count": report.mismatch_count,
        "error_count": report.error_count,
        "diffs": [_diff_to_dict(item) for item in report.diffs],
    }
    return json.dumps(payload, ensure_ascii=False, indent=2)
