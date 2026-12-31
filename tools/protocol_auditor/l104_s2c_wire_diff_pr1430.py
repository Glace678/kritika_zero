# 模块职责：执行 S2C 目录、原生 XML 与 Java NativeCodec 三源结构头及字段名交叉校验并输出审计报告。
# 上游入口：由研发或 CI 通过 CLI 或测试套件调用，仅只读分析协议源并写入 s2c_wire_diff_report.json。
# 线程模型：单次运行无共享可变状态，不修改任何 src/main/ 编解码器与资源表文件。
# 修改指南：修改门禁规则后运行 pytest tools/protocol_auditor/test_l104_s2c_wire_diff_pr1430.py 与可读性检查。

"""Three-source S2C container struct_hdr and field-name cross-check auditor (L104)."""

import argparse
import json
from pathlib import Path
import sys

SCRIPT_DIR = Path(__file__).resolve().parent
if str(SCRIPT_DIR) not in sys.path:
    sys.path.insert(0, str(SCRIPT_DIR))

from l104_java_codec_parser import JavaFieldSpec, JavaOpcodeCodec, parse_java_codecs
from l104_s2c_report import (
    format_line_ref,
    make_java_type_conflict_record,
    make_missing_field_conflict,
    make_name_drift_record,
    make_xml_type_conflict_record,
)
from l104_s2c_sources import (
    ARRAY_TYPE_TAG,
    DATETIME_TYPE_TAG,
    MAP_TYPE_TAG,
    TsvCatalog,
    TsvOpcodeEntry,
    XmlProtocolEntry,
    XmlSchema,
    compute_field_offsets,
    hash16,
    parse_tsv_catalog,
    parse_xml_schema,
)

EXPECTED_CONTAINER_TAGS = {
    "array": ARRAY_TYPE_TAG,
    "map": MAP_TYPE_TAG,
    "date_time": DATETIME_TYPE_TAG,
}


def _default_repo_root() -> Path:
    return SCRIPT_DIR.parent.parent


def _check_tsv_header_integrity(entry: TsvOpcodeEntry) -> list[dict[str, object]]:
    conflicts: list[dict[str, object]] = []
    offsets = compute_field_offsets([f.field_type for f in entry.fields])
    for idx, fld in enumerate(entry.fields):
        if fld.field_type not in ("struct_hdr", "array", "map", "date_time"):
            continue
        expected_hash = hash16(fld.name)
        expected_tag = EXPECTED_CONTAINER_TAGS.get(fld.field_type, fld.type_tag)
        hash_bad = fld.name_hash != expected_hash
        tag_bad = fld.type_tag == 0 or (
            fld.field_type in EXPECTED_CONTAINER_TAGS and fld.type_tag != expected_tag
        )
        if not hash_bad and not tag_bad:
            continue
        reason = "tsv_name_hash_tamper" if hash_bad else "tsv_type_tag_invalid"
        conflicts.append(
            {
                "code": "STRUCT_HDR_CONFLICT",
                "severity": "P1",
                "reason": reason,
                "opcode": entry.opcode,
                "opcode_hex": f"0x{entry.opcode:04X}",
                "message": entry.message,
                "field_index": idx,
                "field_name": fld.name,
                "expected": {"name_hash": expected_hash, "type_tag": expected_tag, "kind": fld.field_type},
                "actual": {"name_hash": fld.name_hash, "type_tag": fld.type_tag, "kind": fld.field_type},
                "estimated_byte_offset": offsets[idx],
                "sources": {
                    "tsv": {
                        "file": entry.source_path,
                        "line": entry.lineno,
                        "ref": format_line_ref(entry.source_path, entry.lineno),
                    }
                },
                "remediation_hint": (
                    f"Read-only audit: verify {entry.message}.{fld.name} dual 16-bit header "
                    f"({expected_hash}, {expected_tag}) against client serialize_va {entry.serialize_va}."
                ),
            }
        )
    return conflicts


def _compare_tsv_and_xml(
    entry: TsvOpcodeEntry,
    xml_entry: XmlProtocolEntry,
    java_by_name: dict[str, JavaFieldSpec],
) -> tuple[list[dict[str, object]], list[dict[str, object]], set[str]]:
    conflicts: list[dict[str, object]] = []
    drifts: list[dict[str, object]] = []
    reported_fields: set[str] = set()
    offsets = compute_field_offsets([f.field_type for f in entry.fields])

    if len(entry.fields) != len(xml_entry.fields):
        xml_names = {f.name.lower() for f in xml_entry.fields}
        missing = [f.name for f in entry.fields if f.name.lower() not in xml_names]
        if not missing:
            missing = [f"field_count_{len(entry.fields)}_vs_{len(xml_entry.fields)}"]
        conflicts.append(make_missing_field_conflict(entry, xml_entry, None, missing, "xml"))
        return conflicts, drifts, reported_fields

    for idx, (tf, xf) in enumerate(zip(entry.fields, xml_entry.fields)):
        if tf.name != xf.name:
            drifts.append(make_name_drift_record(entry, xml_entry, idx, tf, xf, offsets[idx]))
        if tf.type_tag != xf.type_tag:
            jfield = java_by_name.get(tf.name)
            conflicts.append(
                make_xml_type_conflict_record(entry, xml_entry, jfield, idx, tf, xf, offsets[idx])
            )
            reported_fields.add(tf.name)
    return conflicts, drifts, reported_fields


def _compare_with_java_codec(
    entry: TsvOpcodeEntry,
    xml_entry: XmlProtocolEntry | None,
    java_codec: JavaOpcodeCodec,
    already_reported: set[str],
) -> list[dict[str, object]]:
    conflicts: list[dict[str, object]] = []
    offsets = compute_field_offsets([f.field_type for f in entry.fields])
    java_by_name = {jf.name: jf for jf in java_codec.fields}

    for idx, tf in enumerate(entry.fields):
        if tf.field_type not in ("array", "map", "struct_hdr") or tf.name in already_reported:
            continue
        jf = java_by_name.get(tf.name)
        if jf is not None and jf.type_tag != tf.type_tag:
            conflicts.append(
                make_java_type_conflict_record(entry, xml_entry, jf, idx, tf, offsets[idx])
            )
    return conflicts


def _check_java_omissions(
    entry: TsvOpcodeEntry,
    xml_entry: XmlProtocolEntry | None,
    java_codec: JavaOpcodeCodec,
) -> list[dict[str, object]]:
    """Detect missing top-level container fields in Java codecs with direct container calls."""
    if not java_codec.fields or any(f.field_type == "struct_hdr" for f in entry.fields):
        return []
    tsv_containers = [f.name for f in entry.fields if f.field_type in ("array", "map")]
    if not tsv_containers:
        return []
    java_names = {jf.name for jf in java_codec.fields}
    missing = [name for name in tsv_containers if name not in java_names]
    if not missing:
        return []
    return [make_missing_field_conflict(entry, xml_entry, java_codec, missing, "java")]


def _audit_single_opcode(
    entry: TsvOpcodeEntry,
    xml_entry: XmlProtocolEntry | None,
    java_codec: JavaOpcodeCodec | None,
) -> tuple[list[dict[str, object]], list[dict[str, object]]]:
    conflicts = _check_tsv_header_integrity(entry)
    drifts: list[dict[str, object]] = []
    java_by_name = {jf.name: jf for jf in java_codec.fields} if java_codec else {}
    reported_fields: set[str] = set()

    if xml_entry is not None:
        c_list, d_list, reported_fields = _compare_tsv_and_xml(entry, xml_entry, java_by_name)
        conflicts.extend(c_list)
        drifts.extend(d_list)

    if java_codec is not None:
        conflicts.extend(_compare_with_java_codec(entry, xml_entry, java_codec, reported_fields))
        conflicts.extend(_check_java_omissions(entry, xml_entry, java_codec))
    return conflicts, drifts


def run_audit(
    tsv_path: Path,
    xml_path: Path,
    java_dir: Path,
    repo_root: Path | None = None,
) -> dict[str, object]:
    """Run three-source S2C struct_hdr & field-name cross-check and return report dict."""
    root = repo_root or _default_repo_root()
    tsv_label = str(tsv_path.relative_to(root)) if tsv_path.is_relative_to(root) else str(tsv_path)
    xml_label = str(xml_path.relative_to(root)) if xml_path.is_relative_to(root) else str(xml_path)

    tsv_catalog: TsvCatalog = parse_tsv_catalog(tsv_path, display_path=tsv_label)
    xml_schema: XmlSchema = parse_xml_schema(xml_path, display_path=xml_label)
    java_codecs = parse_java_codecs(java_dir, repo_root=root if java_dir.is_relative_to(root) else None)

    struct_hdr_conflicts: list[dict[str, object]] = []
    schema_field_drifts: list[dict[str, object]] = []
    aligned_opcodes = 0

    for opcode in sorted(tsv_catalog.entries):
        xml_entry = xml_schema.entries.get(opcode)
        if xml_entry is not None:
            aligned_opcodes += 1
        c_list, d_list = _audit_single_opcode(
            tsv_catalog.entries[opcode], xml_entry, java_codecs.get(opcode)
        )
        struct_hdr_conflicts.extend(c_list)
        schema_field_drifts.extend(d_list)

    return {
        "auditor": "l104_s2c_wire_diff_pr1430",
        "summary": {
            "tsv_opcode_count": len(tsv_catalog.entries),
            "tsv_struct_hdr_count": tsv_catalog.struct_hdr_count,
            "tsv_map_52878_count": tsv_catalog.map_52878_count,
            "tsv_array_14652_count": tsv_catalog.array_14652_count,
            "xml_protocol_count": len(xml_schema.entries),
            "aligned_tsv_xml_opcodes": aligned_opcodes,
            "java_codec_opcodes": len(java_codecs),
            "struct_hdr_conflict_count": len(struct_hdr_conflicts),
            "schema_field_drift_count": len(schema_field_drifts),
            "gate_passed": len(struct_hdr_conflicts) == 0,
        },
        "struct_hdr_conflicts": struct_hdr_conflicts,
        "schema_field_drifts": schema_field_drifts,
    }


def main(argv: list[str] | None = None) -> int:
    root = _default_repo_root()
    parser = argparse.ArgumentParser(
        description="L104 three-source S2C container struct_hdr and field-name cross-check gate."
    )
    parser.add_argument(
        "--tsv",
        type=Path,
        default=root / "server-source/src/main/resources/p12_s2c_catalog.tsv",
    )
    parser.add_argument(
        "--xml",
        type=Path,
        default=root / "server-source/src/main/resources/native_structured_schema.xml",
    )
    parser.add_argument(
        "--java-dir",
        type=Path,
        default=root / "server-source/src/main/java/org/jfzr/protocol",
    )
    parser.add_argument(
        "--output",
        type=Path,
        default=Path("s2c_wire_diff_report.json"),
    )
    parser.add_argument(
        "--strict",
        action="store_true",
        help="Return exit code 1 if any P1 STRUCT_HDR_CONFLICT is detected.",
    )
    args = parser.parse_args(argv)
    report = run_audit(args.tsv, args.xml, args.java_dir, repo_root=root)
    args.output.parent.mkdir(parents=True, exist_ok=True)
    args.output.write_text(json.dumps(report, indent=2, ensure_ascii=False) + "\n", encoding="utf-8")
    if args.strict and report["summary"]["struct_hdr_conflict_count"] > 0:
        return 1
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
