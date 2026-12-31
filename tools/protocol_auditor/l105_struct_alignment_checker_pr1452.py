# 【模块职责】执行 L105 结构对齐校验，输出 hash16(nativeType) 漂移清单与 41 处盲区字节布局 X 光卡。
# 【上游入口与下游输出】读取 native_structured_schema.xml 与 RolePlayerInfoNativeCodec.java，输出 JSON 差异报告与 Markdown X 光卡。
# 【线程模型与不变量】严格只读外部协议资源与 Java 源码，不改现网 30598 标签值，仅做留证告警。
# 【安全修改指南】变更报告字段后同步更新 test_l105_struct_alignment_checker_pr1452.py 并执行 unittest 全量通过。

from __future__ import annotations

import argparse
from collections import Counter
import json
from pathlib import Path
import sys
import xml.etree.ElementTree as ET

_AUDITOR_DIR = Path(__file__).resolve().parent
if str(_AUDITOR_DIR) not in sys.path:
    sys.path.insert(0, str(_AUDITOR_DIR))

from l105_xray_layout import (  # noqa: E402
    OPAQUE_UNPROVEN,
    apple_hash16,
    build_protocol_xray,
    classify_unsupported_reason,
    inspect_custom_hud_offsets_passthrough,
)

REPO_ROOT = Path(__file__).resolve().parents[2]
DEFAULT_SCHEMA_PATH = REPO_ROOT / "server-source/src/main/resources/native_structured_schema.xml"
DEFAULT_ROLE_CODEC_PATH = (
    REPO_ROOT / "server-source/src/main/java/org/jfzr/protocol/RolePlayerInfoNativeCodec.java"
)


def audit_schema(
    schema_path: Path = DEFAULT_SCHEMA_PATH,
    role_codec_path: Path | None = DEFAULT_ROLE_CODEC_PATH,
) -> dict[str, object]:
    """扫描结构化协议 XML 与 RolePlayerInfoNativeCodec，生成只读差异报告与 X 光卡。"""
    protocols = ET.parse(schema_path).getroot().findall("protocol")
    xray_cards: list[dict[str, object]] = []
    typetag_drift: list[dict[str, object]] = []
    opaque_slots: list[dict[str, object]] = []
    total_objects = 0
    for proto in protocols:
        card = build_protocol_xray(proto)
        xray_cards.append(card)
        total_objects += int(card["object_count"])
        typetag_drift.extend(card["typetag_drift"])
        opaque_slots.extend(card["opaque_slots"])
    hud_writer = _find_custom_hud_writer(opaque_slots)
    hud_passthrough = (
        inspect_custom_hud_offsets_passthrough(role_codec_path, schema_writer=hud_writer)
        if role_codec_path is not None
        else None
    )
    return _build_audit_report(
        schema_path=schema_path,
        total_protocols=len(protocols),
        total_objects=total_objects,
        typetag_drift=typetag_drift,
        opaque_slots=opaque_slots,
        hud_passthrough=hud_passthrough,
        xray_cards=xray_cards,
    )


def _build_audit_report(
    schema_path: Path,
    total_protocols: int,
    total_objects: int,
    typetag_drift: list[dict[str, object]],
    opaque_slots: list[dict[str, object]],
    hud_passthrough: dict[str, object] | None,
    xray_cards: list[dict[str, object]],
) -> dict[str, object]:
    reason_counts = dict(sorted(Counter(slot["reason_category"] for slot in opaque_slots).items()))
    unsupported_opcodes = sorted({int(slot["opcode"]) for slot in opaque_slots})
    summary = {
        "schema_path": schema_path.as_posix(),
        "total_protocols": total_protocols,
        "total_object_nodes": total_objects,
        "matched_object_nodes": total_objects - len(typetag_drift),
        "typetag_drift_count": len(typetag_drift),
        "unsupported_slot_count": len(opaque_slots),
        "unsupported_protocol_count": len(unsupported_opcodes),
        "reason_categories": reason_counts,
        "custom_hud_offsets_passthrough_detected": hud_passthrough is not None,
    }
    return {
        "summary": summary,
        "typetag_drift": typetag_drift,
        "opaque_unproven_slots": {
            "status": OPAQUE_UNPROVEN,
            "unsupported_count": len(opaque_slots),
            "unsupported_protocol_count": len(unsupported_opcodes),
            "unsupported_opcodes": unsupported_opcodes,
            "reason_categories": reason_counts,
            "slots": opaque_slots,
            "custom_hud_offsets_passthrough": hud_passthrough,
        },
        "xray_cards": xray_cards,
    }


def _find_custom_hud_writer(opaque_slots: list[dict[str, object]]) -> str | None:
    for slot in opaque_slots:
        if slot.get("native_type") == "Apple::CustomHudOffset":
            writer = slot.get("writer")
            return str(writer) if writer is not None else None
    return None


def render_xray_markdown(report: dict[str, object]) -> str:
    """将结构化校验报告渲染为字节布局 X 光卡 Markdown 文档。"""
    summary = report["summary"]
    drifts = report["typetag_drift"]
    opaque_section = report["opaque_unproven_slots"]
    lines = [
        "# L105 协议字节布局 X 光卡与 typeTag 复算报告",
        "",
        "## 1. 总览",
        f"- 协议总数：`{summary['total_protocols']}`",
        f"- `object` 节点总数：`{summary['total_object_nodes']}`"
        f"（吻合 `{summary['matched_object_nodes']}`，漂移 `{summary['typetag_drift_count']}`）",
        f"- `OPAQUE_UNPROVEN` 未证实槽位：`{summary['unsupported_slot_count']}` 处"
        f"（涉及 `{summary['unsupported_protocol_count']}` 条协议）",
        f"- `CustomHudOffsets` 原始字节透传边界："
        f"`{'已检出' if summary['custom_hud_offsets_passthrough_detected'] else '未检出'}`",
        "",
        "## 2. typeTag 漂移清单（`typetag_drift`，只读告警）",
    ]
    lines.extend(_render_drift_table(drifts))
    lines.extend(["", "## 3. 未证实盲区原因分类（`opaque_unproven_slots`）"])
    lines.extend(_render_reason_summary(opaque_section["reason_categories"]))
    lines.extend(["", "## 4. CustomHudOffsets 原始字节透传边界"])
    lines.extend(_render_hud_boundary(opaque_section["custom_hud_offsets_passthrough"]))
    lines.extend(
        ["", f"## 5. 全部 {opaque_section['unsupported_count']} 处 unsupported 盲区清单"]
    )
    lines.extend(_render_opaque_slots_table(opaque_section["slots"]))
    return "\n".join(lines) + "\n"


def _render_drift_table(drifts: list[dict[str, object]]) -> list[str]:
    if not drifts:
        return ["- 无 typeTag 漂移。"]
    rows = [
        "| Opcode | 协议类 | 字段路径 | nativeType | XML typeTag | hash16 复算 | Writer | 处置策略 |",
        "| --- | --- | --- | --- | --- | --- | --- | --- |",
    ]
    for item in drifts:
        rows.append(
            f"| `{item['opcode']}` | `{item['native_class']}` | `{item['field_path']}` "
            f"| `{item['native_type']}` | `{item['xml_type_tag']}` | `{item['expected_hash16']}` "
            f"| `{item['writer'] or '-'}` | `{item['action']}` |"
        )
    return rows


def _render_reason_summary(reason_categories: dict[str, int]) -> list[str]:
    rows = [
        "| 原因分类 | 数量 |",
        "| --- | --- |",
    ]
    for category, count in reason_categories.items():
        rows.append(f"| `{category}` | `{count}` |")
    return rows


def _render_hud_boundary(hud: dict[str, object] | None) -> list[str]:
    if hud is None:
        return ["- 未提供或未检出 `RolePlayerInfoNativeCodec.customHudOffsets` 透传边界。"]
    return [
        f"- 标注状态：`{hud['status']}`（已中止分支固定偏移累加）",
        f"- 源码位置：`{hud['source_file']}` L{hud['line_start']}-L{hud['line_end']}",
        f"- 涉及 Opcode：`{hud['opcodes']}`，元素类型 `{hud['value_native_type']}`"
        f"（`hash16={hud['value_type_tag']}`，Writer=`{hud['writer'] or '-'}`）",
        f"- 读取保护原文：`{hud['reason']}`",
        f"- 写入透传字段：`{hud['passthrough_input_field']}`（{hud['write_behavior']}）",
    ]


def _render_opaque_slots_table(slots: list[dict[str, object]]) -> list[str]:
    if not slots:
        return ["- 无 unsupported 盲区槽位。"]
    rows = [
        "| # | Opcode | 字段路径 | nativeType | Writer | 原因分类 | Reason 原文 | 状态 |",
        "| --- | --- | --- | --- | --- | --- | --- | --- |",
    ]
    for idx, slot in enumerate(slots, start=1):
        rows.append(
            f"| {idx} | `{slot['opcode']}` | `{slot['field_path']}` | `{slot['native_type']}` "
            f"| `{slot['writer'] or '-'}` | `{slot['reason_category']}` "
            f"| `{slot['reason']}` | `{slot['status']}` |"
        )
    return rows


def _build_arg_parser() -> argparse.ArgumentParser:
    parser = argparse.ArgumentParser(
        description="L105 协议结构对齐校验器：复算 hash16(nativeType) 并标注 OPAQUE_UNPROVEN 盲区。",
    )
    parser.add_argument("--schema", type=Path, default=DEFAULT_SCHEMA_PATH, help="结构化协议 XML 路径")
    parser.add_argument(
        "--role-codec",
        type=Path,
        default=DEFAULT_ROLE_CODEC_PATH,
        help="RolePlayerInfoNativeCodec.java 路径",
    )
    parser.add_argument("--json-out", type=Path, default=None, help="JSON 差异报告输出路径")
    parser.add_argument("--xray-out", type=Path, default=None, help="Markdown X 光卡输出路径")
    parser.add_argument("--strict", action="store_true", help="检出漂移或盲区时返回非零退出码")
    return parser


def main(argv: list[str] | None = None) -> int:
    args = _build_arg_parser().parse_args(argv)
    report = audit_schema(schema_path=args.schema, role_codec_path=args.role_codec)
    if args.json_out is not None:
        args.json_out.parent.mkdir(parents=True, exist_ok=True)
        args.json_out.write_text(json.dumps(report, ensure_ascii=False, indent=2), encoding="utf-8")
    if args.xray_out is not None:
        args.xray_out.parent.mkdir(parents=True, exist_ok=True)
        args.xray_out.write_text(render_xray_markdown(report), encoding="utf-8")
    if args.json_out is None and args.xray_out is None:
        print(json.dumps(report["summary"], ensure_ascii=False, indent=2))
    has_findings = (
        report["summary"]["typetag_drift_count"] > 0
        or report["summary"]["unsupported_slot_count"] > 0
    )
    return 1 if (args.strict and has_findings) else 0


__all__ = [
    "DEFAULT_ROLE_CODEC_PATH",
    "DEFAULT_SCHEMA_PATH",
    "OPAQUE_UNPROVEN",
    "apple_hash16",
    "audit_schema",
    "classify_unsupported_reason",
    "main",
    "render_xray_markdown",
]

if __name__ == "__main__":
    raise SystemExit(main())
