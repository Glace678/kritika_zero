# 【模块职责】将 l103 静态审计结果渲染为分级 Markdown 报告与结构化 JSON 产物。
# 【上游入口与下游输出】由 l103_c2s_wire_diff_pr1408.py 调用，读取 l103_report_template_pr1408.md 并输出报告字符串。
# 【线程模型与不变量】纯函数式渲染，只读模板文件，不修改任何源码或全局状态。
# 【安全修改指南】调整字段或模板占位符时同步更新 l103_report_template_pr1408.md 与 l103_test_wire_diff_pr1408.py。

from __future__ import annotations

import json
from pathlib import Path
from typing import Dict, List, Sequence

from l103_wire_rules import (
    Finding,
    RULE_P0_BOUNDS,
    RULE_P0_OOM,
    RULE_P2_TRAILING,
)

DEFAULT_TEMPLATE = Path(__file__).resolve().with_name("l103_report_template_pr1408.md")


def build_json_payload(
    source_root: str, files_scanned: int, findings: Sequence[Finding]
) -> Dict[str, object]:
    """Build deterministic JSON-serializable audit payload."""
    oom = [f for f in findings if f.rule_id == RULE_P0_OOM]
    bounds = [f for f in findings if f.rule_id == RULE_P0_BOUNDS]
    trailing = [f for f in findings if f.rule_id == RULE_P2_TRAILING]
    p0_total = len(oom) + len(bounds)
    return {
        "schema_version": "l103-wire-diff-v1",
        "source_root": source_root,
        "files_scanned": files_scanned,
        "gate_status": "FAIL" if p0_total > 0 else "PASS",
        "summary": {
            "p0_total": p0_total,
            "p0_unbounded_container_oom": len(oom),
            "p0_unchecked_bounds": len(bounds),
            "p2_unconsumed_trailing_bytes": len(trailing),
        },
        "findings": [item.to_dict() for item in findings],
    }


def _format_p0_table(items: Sequence[Finding]) -> str:
    if not items:
        return "_未检出此类别缺陷。_"
    rows = [
        "| 文件与行号 | 方法 | 缺陷说明 | 最小复现载荷（Hex） |",
        "| --- | --- | --- | --- |",
    ]
    for item in items:
        loc = f"`{item.file}:L{item.line}`"
        if item.end_line > item.line:
            loc = f"`{item.file}:L{item.line}-{item.end_line}`"
        repro = f"`{item.repro_hex}`" if item.repro_hex else "-"
        rows.append(f"| {loc} | `{item.symbol}` | {item.message} | {repro} |")
    return "\n".join(rows)


def _format_p2_table(items: Sequence[Finding]) -> str:
    if not items:
        return "_未检出此类别缺陷。_"
    rows = [
        "| 文件与首个行号 | `PacketReader` 次数 | 建议修复 |",
        "| --- | --- | --- |",
    ]
    for item in items:
        count = 1
        if item.extra and "packet_reader_count" in item.extra:
            count = int(item.extra["packet_reader_count"])
        rows.append(
            f"| `{item.file}:L{item.line}` | {count} | 解码结束前补充 `reader.remaining() == 0` 或 `expectZeroRemaining` 断言 |"
        )
    return "\n".join(rows)


def render_markdown(
    source_root: str,
    files_scanned: int,
    findings: Sequence[Finding],
    template_path: Path = DEFAULT_TEMPLATE,
) -> str:
    """Render graded P0/P2 Markdown audit report from template."""
    oom = [f for f in findings if f.rule_id == RULE_P0_OOM]
    bounds = [f for f in findings if f.rule_id == RULE_P0_BOUNDS]
    trailing = [f for f in findings if f.rule_id == RULE_P2_TRAILING]
    p0_total = len(oom) + len(bounds)
    template = template_path.read_text(encoding="utf-8")
    return template.format(
        source_root=source_root,
        files_scanned=files_scanned,
        p0_total=p0_total,
        p0_oom_count=len(oom),
        p0_bounds_count=len(bounds),
        p2_trailing_count=len(trailing),
        gate_status="BLOCKED (存在 P0 缺陷)" if p0_total > 0 else "PASS",
        p0_oom_section=_format_p0_table(oom),
        p0_bounds_section=_format_p0_table(bounds),
        p2_trailing_section=_format_p2_table(trailing),
    )


def serialize_json(payload: Dict[str, object]) -> str:
    return json.dumps(payload, ensure_ascii=False, indent=2) + "\n"
