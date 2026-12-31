# 【模块职责】将 L103 C2S 幽灵指令审计结果渲染为分级 Markdown 报告。
# 【上游入口与下游输出】由 l103_c2s_ghost_auditor.py 调用；读取 l103_report_template.md 并输出完整 Markdown 文本。
# 【线程模型与不变量】纯函数式模板替换，不修改输入字典或外部状态。
# 【安全修改指南（供人类与轻量 AI 阅读）】调整表格列或占位符后同步更新 l103_report_template.md 并运行 pytest。

from __future__ import annotations

from pathlib import Path
from typing import Dict, Optional, Sequence


def format_tier_table(entries: Sequence[Dict[str, object]], include_reg: bool = False) -> str:
    """Format a single ghost tier as a Markdown table."""
    if not entries:
        return "_（无命中条目）_"
    if include_reg:
        lines = [
            "| 官方 Opcode | 十进制 | 所属系统 | 短名 | 异号登记位置与编号 | 最小复现帧头 (6B LE) |",
            "| :--- | ---: | :--- | :--- | :--- | :--- |",
        ]
        for item in entries:
            regs = ", ".join(
                f"`{r['registered_opcode_hex']}` ({r['source']}:L{r['line']})"
                for r in item["mismatched_registrations"]
            )
            lines.append(
                f"| `{item['opcode_hex']}` | {item['opcode']} | `{item['system']}` | "
                f"`{item['short_name']}` | {regs} | `{item['minimal_frame_hex']}` |"
            )
        return "\n".join(lines)

    lines = [
        "| 官方 Opcode | 十进制 | 所属系统 | 短名 | 全限定名 | 最小复现帧头 (6B LE) |",
        "| :--- | ---: | :--- | :--- | :--- | :--- |",
    ]
    for item in entries:
        lines.append(
            f"| `{item['opcode_hex']}` | {item['opcode']} | `{item['system']}` | "
            f"`{item['short_name']}` | `{item['full_name']}` | `{item['minimal_frame_hex']}` |"
        )
    return "\n".join(lines)


def format_reg_mismatch_table(entries: Sequence[Dict[str, object]]) -> str:
    """Format registration-side opcode mismatches as a Markdown table."""
    if not entries:
        return "_（无异号登记冲突）_"
    lines = [
        "| 官方 Opcode | 所属系统 | 短名 | 异号登记详情 | 最小复现帧头 (6B LE) |",
        "| :--- | :--- | :--- | :--- | :--- |",
    ]
    for item in entries:
        regs = ", ".join(
            f"`{r['registered_opcode_hex']}` ({r['source']}:L{r['line']})"
            for r in item["registrations"]
        )
        lines.append(
            f"| `{item['official_opcode_hex']}` | `{item['system']}` | "
            f"`{item['short_name']}` | {regs} | `{item['minimal_frame_hex']}` |"
        )
    return "\n".join(lines)


def render_markdown_report(
    audit_result: Dict[str, object], template_path: Optional[Path] = None
) -> str:
    """Render tiered Markdown audit report from template."""
    tpl_file = template_path or (Path(__file__).resolve().parent / "l103_report_template.md")
    output = tpl_file.read_text(encoding="utf-8")

    baseline = audit_result["baseline"]
    scope = audit_result["scan_scope"]
    summary = audit_result["summary"]
    tiers = audit_result["tiers"]
    tier_counts = summary["tier_counts"]

    replacements = {
        "{{TOTAL_ENTRIES}}": str(baseline["total_entries"]),
        "{{UNIQUE_OPCODES}}": str(baseline["unique_opcodes"]),
        "{{C2S_TOTAL}}": str(summary["c2s_total"]),
        "{{C2S_UNIQUE_OPCODES}}": str(baseline["c2s_unique_opcodes"]),
        "{{ROUTED_C2S}}": str(summary["routed_c2s"]),
        "{{GHOST_TOTAL}}": str(summary["ghost_total"]),
        "{{COVERAGE_PCT}}": f"{summary['coverage_pct']:.2f}%",
        "{{TIER_ZERO_REF_COUNT}}": str(tier_counts["zero_ref_business"]),
        "{{TIER_MISMATCHED_COUNT}}": str(tier_counts["mismatched_opcode"]),
        "{{TIER_DEVENV_COUNT}}": str(tier_counts["devenv_debug"]),
        "{{REG_MISMATCH_TOTAL}}": str(summary["registration_mismatch_total"]),
        "{{SCANNED_JAVA_FILES}}": str(scope["scanned_java_files"]),
        "{{EXCLUDED_METADATA_FILES}}": ", ".join(
            f"`{f}`" for f in scope["excluded_metadata_files"]
        ),
        "{{DISCREPANCY_NOTE}}": str(baseline["header_discrepancy_note"]),
        "{{TIER_ZERO_REF_TABLE}}": format_tier_table(tiers["zero_ref_business"], include_reg=False),
        "{{TIER_MISMATCHED_TABLE}}": format_tier_table(tiers["mismatched_opcode"], include_reg=True),
        "{{TIER_DEVENV_TABLE}}": format_tier_table(tiers["devenv_debug"], include_reg=False),
        "{{REG_MISMATCH_TABLE}}": format_reg_mismatch_table(audit_result["registration_mismatches"]),
    }
    for key, val in replacements.items():
        output = output.replace(key, val)
    return output
