# 【模块职责】将全 32 职业 DPS/破霸体仿真矩阵导出为结构化 JSON 与 Markdown 对阵热力表。
# 【上游入口与下游输出】接收 l115_class_dps_matrix 汇总字典，写出 l115_class_dps_matrix.json 与 .md。
# 【线程模型与不变量】纯格式化与原子文件写入；不修改仿真输入，不依赖第三方渲染库。
# 【安全修改指南】调整 Markdown 列布局时同步检查 test_l115_class_dps_matrix.py 的产物结构断言。

"""JSON and Markdown heatmap matrix exporter for the L115 balance simulator."""

from __future__ import annotations

import json
from pathlib import Path
from typing import Any, Dict, List, Mapping, Optional, Sequence


def _heat_badge(z_score: float) -> str:
    if z_score >= 2.0:
        return "🔴 +2σ"
    if z_score >= 1.0:
        return "🟠 +1σ"
    if z_score <= -2.0:
        return "🔵 -2σ"
    if z_score <= -1.0:
        return "🟡 -1σ"
    return "🟢 均衡"


def _fmt_num(val: float) -> str:
    return f"{val:,.1f}"


def render_markdown_report(report: Mapping[str, Any]) -> str:
    """Render a concise Markdown heatmap matrix for all 32 classes."""
    meta = report["metadata"]
    summary = report["summary"]
    anomaly = report["anomaly_self_test"]
    lines: List[str] = [
        "# L115 全 32 职业 DPS / 破霸体平衡矩阵报告",
        "",
        f"- **运行模式**: `{meta['input_mode']}` (私有 XML 可用: `{meta['private_xml_available']}`)",
        f"- **职业覆盖**: `{meta['class_count']}/32` 分支（覆盖 `{meta['root_class_count']}` 个基础职业系）",
        f"- **公式轨道**: `{meta['formula_track']}` | **仿真窗口**: `60.0s` (5s 爆发滑窗 + 霸体 Boss 破韧循环)",
        f"- **畸变自检**: `{anomaly['total_detected']}/{anomaly['total_injected']}` "
        f"({anomaly['detection_rate'] * 100:.0f}% 检出率, 洁净误报 `{anomaly['clean_false_positives']}`)",
        f"- **端到端耗时**: `{meta['elapsed_sec']:.3f}s`",
        "",
        "## 跨职业极差比与离群汇总",
        "",
        "| 等级 | 持续 DPS Max/Min | 5s 爆发 Max/Min | 破霸体/s Max/Min | Z-score 离群职业数 |",
        "| --- | ---: | ---: | ---: | ---: |",
    ]
    for lv_key, lv_sum in summary["by_level"].items():
        lines.append(
            f"| Lv.{lv_key} | {lv_sum['sustained_dps_max_min_ratio']:.3f}x "
            f"| {lv_sum['burst_5s_dps_max_min_ratio']:.3f}x "
            f"| {lv_sum['toughness_break_max_min_ratio']:.3f}x "
            f"| {len(lv_sum['outlier_classes'])} |"
        )
    focus_lv = _resolve_focus_level(meta, report["classes"])
    if focus_lv is not None:
        lines.extend(_render_level_heatmap(report["classes"], focus_lv))
    lines.extend(_render_marginal_curves(report["marginal_curves"]))
    lines.extend(_render_anomaly_section(anomaly))
    return "\n".join(lines) + "\n"


def _resolve_focus_level(
    meta: Mapping[str, Any],
    classes: Sequence[Mapping[str, Any]],
) -> Optional[str]:
    if not classes:
        return None
    first_levels = classes[0].get("levels")
    if not first_levels:
        return None
    meta_levels = meta.get("levels") or ()
    candidates = [str(lv) for lv in meta_levels if str(lv) in first_levels]
    if not candidates:
        candidates = [str(k) for k in first_levels.keys()]
    if "70" in candidates:
        return "70"
    return max(candidates, key=lambda k: int(k) if k.isdigit() else -1)


def _render_level_heatmap(
    classes: Sequence[Mapping[str, Any]],
    focus_level: str = "70",
) -> List[str]:
    if not classes:
        return []
    lines = [
        "",
        f"## Lv.{focus_level} 全 32 职业对阵热力矩阵（按 60s 持续 DPS 降序）",
        "",
        "| 排名 | 职业分支 | 中文名 | 根职业系 | 5s 峰值 DPS | 60s 持续 DPS | 破霸体/s | 破韧次数 | Z-score | 热力标注 |",
        "| ---: | --- | --- | --- | ---: | ---: | ---: | ---: | ---: | --- |",
    ]
    ranked = sorted(
        classes,
        key=lambda c: c["levels"][focus_level]["sustained_60s_dps"],
        reverse=True,
    )
    for idx, item in enumerate(ranked, start=1):
        lv_stats = item["levels"][focus_level]
        z_val = float(lv_stats["sustained_dps_z_score"])
        lines.append(
            f"| {idx} | `{item['class_id']}` | {item['display_name_zh']} | `{item['root_class']}` "
            f"| {_fmt_num(lv_stats['burst_5s_dps'])} | {_fmt_num(lv_stats['sustained_60s_dps'])} "
            f"| {_fmt_num(lv_stats['toughness_break_per_sec'])} | {lv_stats['boss_break_count']} "
            f"| {z_val:+.2f} | {_heat_badge(z_val)} |"
        )
    return lines


_render_lv70_heatmap = _render_level_heatmap


def _render_marginal_curves(curves: Mapping[str, Any]) -> List[str]:
    lines = [
        "",
        "## Lv.70 破防 / 暴击 / 属强叠加边际收益曲线",
        "",
        "| 维度 | 起始值 -> 终值 | 步长 | 首步边际增伤% | 末步边际增伤% |",
        "| --- | --- | ---: | ---: | ---: |",
    ]
    for dim_key, label in (
        ("penetration", "破防 PenetrationRating"),
        ("critical", "暴击 CriticalRating"),
        ("elemental", "属强 ElementalEnchant"),
    ):
        pts = curves[dim_key]
        first_gain = pts[1]["marginal_gain_pct"] if len(pts) > 1 else 0.0
        last_gain = pts[-1]["marginal_gain_pct"] if len(pts) > 1 else 0.0
        step = pts[1]["rating_value"] - pts[0]["rating_value"] if len(pts) > 1 else 0
        lines.append(
            f"| {label} | {pts[0]['rating_value']} -> {pts[-1]['rating_value']} "
            f"| +{step} | +{first_gain:.2f}% | +{last_gain:.2f}% |"
        )
    return lines


def _render_anomaly_section(anomaly: Mapping[str, Any]) -> List[str]:
    lines = [
        "",
        "## 5 类数值畸变注入检出结果",
        "",
        "| 畸变类别 | 注入检出 | 命中说明 |",
        "| --- | --- | --- |",
    ]
    for case in anomaly["cases"]:
        status = "✅ 已检出" if case["detected"] else "❌ 漏检"
        detail = case["findings"][0]["detail"] if case["findings"] else "无"
        lines.append(f"| `{case['injected_kind']}` | {status} | {detail} |")
    return lines


def write_reports(report: Dict[str, Any], output_dir: Path) -> Dict[str, Path]:
    """Write both JSON and Markdown artifacts into output_dir."""
    output_dir.mkdir(parents=True, exist_ok=True)
    json_path = output_dir / "l115_class_dps_matrix.json"
    md_path = output_dir / "l115_class_dps_matrix.md"
    json_path.write_text(json.dumps(report, ensure_ascii=False, indent=2) + "\n", encoding="utf-8")
    md_path.write_text(render_markdown_report(report), encoding="utf-8")
    return {"json": json_path, "markdown": md_path}
