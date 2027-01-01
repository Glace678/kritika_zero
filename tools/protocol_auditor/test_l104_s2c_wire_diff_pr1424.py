# 【模块职责】回归验证 S2C 时区漂移扫描、三表覆盖率对账与 date_time 二进制变异检出。
# 【上游入口与下游输出】通过 pytest 调用 l104_s2c_wire_diff_pr1424.py 校验真实仓库数据与合成变异。
# 【线程模型与不变量】所有测试只读仓库源码并仅在 tmp_path 写临时产物，零副作用。
# 【安全修改指南】新增检测规则或变异场景时同步补充正反例，禁止放宽断言阈值。

"""Regression suite for tools/protocol_auditor/l104_s2c_wire_diff_pr1424.py."""

from __future__ import annotations

from datetime import datetime, timezone
import json
from pathlib import Path
import struct
import sys

SCRIPT_DIR = Path(__file__).resolve().parent
if str(SCRIPT_DIR) not in sys.path:
    sys.path.insert(0, str(SCRIPT_DIR))

import l104_s2c_wire_diff_pr1424 as auditor

REPO_ROOT = SCRIPT_DIR.parents[1]
EXPECTED_DRIFT_FILES = {
    "server-source/src/main/java/org/jfzr/protocol/LobbyAccountViews.java",
    "server-source/src/main/java/org/jfzr/protocol/RoleBusinessFrames.java",
    "server-source/src/main/java/org/jfzr/protocol/RoleCreatedProjection.java",
    "server-source/src/main/java/org/jfzr/feature/FeatureStorageRequests.java",
}
EXPECTED_SCHEDULE_GAPS = {
    "0x1DD9": ("Apple::Protocol::FromServer::StageSystem::CreatePlayer", 1, 634, 634),
    "0x5EEB": ("Apple::Protocol::FromServer::StageSystem::CreateOtherPlayer", 17, 636, 652),
    "0x8D99": ("Apple::Protocol::FromServer::StageSystem::StartStage", 2, 158, 344),
    "0xE7B4": ("UNBOUND", 1, 745, 745),
    "0xED8C": ("Apple::Protocol::FromServer::InventorySystem::SetItem", 7, 332, 620),
    "0xF704": ("Apple::Protocol::FromServer::ActorSystem::CreatePopInfoNpc", 84, 171, 557),
}


def _single_dt_schema(tag16: int = 17281) -> auditor.S2cSchema:
    field = auditor.FieldSpec("ServerDateTime", "date_time", tag16, auditor.DATETIME_TYPE_TAG)
    return auditor.S2cSchema(14931, 174, 2, "CashShopSystem", "TestMsg", "c2s_direct_reply", (field,))


def test_real_repo_detects_four_local_datetime_drifts_and_excludes_utc() -> None:
    result = auditor.scan_datetime_timezone_drifts(REPO_ROOT)
    drift_files = {item["file"] for item in result["drifts"]}
    assert drift_files == EXPECTED_DRIFT_FILES
    assert len(result["drifts"]) == 4
    for item in result["drifts"]:
        assert item["kind"] == "local_datetime_now_no_arg"
        assert "LocalDateTime.now(ZoneOffset.UTC)" in item["suggestion"]
        lines = (REPO_ROOT / item["file"]).read_text(encoding="utf-8").splitlines()
        assert 1 <= item["line"] <= len(lines)
        assert "LocalDateTime.now()" in lines[item["line"] - 1]

    sfc = "server-source/src/main/java/org/jfzr/protocol/ServerFrameCatalog.java"
    sfc_compliant = [item for item in result["compliant"] if item["file"] == sfc]
    assert len(sfc_compliant) >= 2
    sfc_lines = (REPO_ROOT / sfc).read_text(encoding="utf-8").splitlines()
    for item in sfc_compliant:
        assert "LocalDateTime.now(ZoneOffset.UTC)" in sfc_lines[item["line"] - 1]
    assert sfc not in drift_files


def test_synthetic_zone_id_system_default_and_comment_exclusion(tmp_path: Path) -> None:
    java_dir = tmp_path / "server-source/src/main/java/org/jfzr/protocol"
    java_dir.mkdir(parents=True)
    sample = java_dir / "SyntheticSample.java"
    sample.write_text(
        "\n".join(
            [
                "class SyntheticSample {",
                "  // LoginProtocolCodec.appleMicroseconds(LocalDateTime.now());",
                "  long a = LoginProtocolCodec.appleMicroseconds(LocalDateTime.now(ZoneOffset.UTC));",
                "  long b = LoginProtocolCodec.appleMicroseconds(LocalDateTime.now(ZoneId.systemDefault()));",
                "  long c = RoleProtocolDefaults.micros(LocalDateTime.now());",
                "}",
            ]
        ),
        encoding="utf-8",
    )
    result = auditor.scan_datetime_timezone_drifts(tmp_path)
    assert [(d["line"], d["kind"]) for d in result["drifts"]] == [
        (4, "zone_id_system_default"),
        (5, "local_datetime_now_no_arg"),
    ]
    assert [c["line"] for c in result["compliant"]] == [3]


def test_three_table_coverage_reconciliation_exact_counts_and_gaps() -> None:
    catalog = auditor.load_s2c_catalog(REPO_ROOT / "server-source/src/main/resources/p12_s2c_catalog.tsv")
    cov = auditor.audit_three_table_coverage(REPO_ROOT)
    counts = cov["counts"]
    intersections = cov["intersections"]

    assert counts["catalog_opcodes"] == len(catalog)
    assert counts["catalog_opcodes"] >= 905
    assert counts["catalog_missing_in_opcodes"] == len(cov["catalog_missing_in_opcodes"])
    assert intersections["catalog_and_opcodes"] + counts["catalog_missing_in_opcodes"] == counts["catalog_opcodes"]
    assert intersections["catalog_and_schedule"] + counts["schedule_missing_in_p12_catalog"] == counts["schedule_unique_opcodes"]
    assert intersections["all_three"] <= min(
        intersections["catalog_and_opcodes"],
        intersections["catalog_and_schedule"],
        intersections["opcodes_and_schedule"],
    )
    assert counts["schedule_unique_opcodes"] >= 140
    assert counts["schedule_uncovered_active"] == len(EXPECTED_SCHEDULE_GAPS)

    gaps = {item["opcode_hex"]: item for item in cov["schedule_uncovered_active"]}
    assert set(gaps) == set(EXPECTED_SCHEDULE_GAPS)
    for op_hex, (cls_name, occ, first_line, last_line) in EXPECTED_SCHEDULE_GAPS.items():
        assert gaps[op_hex]["native_class"] == cls_name
        assert gaps[op_hex]["occurrence_count"] == occ
        assert len(gaps[op_hex]["schedule_lines"]) == occ
        assert gaps[op_hex]["schedule_lines"][0] == first_line
        assert gaps[op_hex]["schedule_lines"][-1] == last_line


def test_catalog_205_datetime_fields_baseline_and_type_tag_mutations() -> None:
    catalog = auditor.load_s2c_catalog(REPO_ROOT / "server-source/src/main/resources/p12_s2c_catalog.tsv")
    dt_schemas = [s for s in catalog.values() if any(f.field_type == "date_time" for f in s.fields)]
    expected_dt_fields = sum(1 for s in dt_schemas for f in s.fields if f.field_type == "date_time")

    wire = auditor.audit_catalog_datetime_wire(REPO_ROOT)
    assert wire["total_datetime_fields"] == expected_dt_fields
    assert wire["total_datetime_fields"] >= 205
    assert wire["total_datetime_opcodes"] == len(dt_schemas)
    assert wire["total_datetime_opcodes"] >= 145
    assert wire["baseline_passed"] is True
    assert wire["failures"] == []

    detected = 0
    for schema in dt_schemas:
        raw = bytearray(auditor.encode_s2c_payload(schema))
        needle = struct.pack("<H", auditor.DATETIME_TYPE_TAG)
        pos = raw.find(needle)
        assert pos >= 2
        struct.pack_into("<H", raw, pos, 8)
        res = auditor.audit_s2c_payload(schema, bytes(raw))
        if not res["ok"]:
            detected += 1
    assert detected == len(dt_schemas)


def test_datetime_mutation_type_tag_field_tag_bitwidth_and_range() -> None:
    schema = _single_dt_schema(17281)
    valid_micros = auditor.apple_micros_from_utc(datetime(2026, 6, 15, 12, 30, 45, tzinfo=timezone.utc))
    ok_payload = auditor.encode_s2c_payload(schema, {"ServerDateTime": valid_micros})
    assert auditor.audit_s2c_payload(schema, ok_payload)["ok"] is True

    bad_type = struct.pack("<HHQ", 17281, 8, valid_micros)
    res_type = auditor.audit_s2c_payload(schema, bad_type)
    assert res_type["errors"][0]["kind"] == "datetime_type_tag_mismatch"

    bad_field = struct.pack("<HHQ", 9999, auditor.DATETIME_TYPE_TAG, valid_micros)
    res_field = auditor.audit_s2c_payload(schema, bad_field)
    assert res_field["errors"][0]["kind"] == "datetime_field_tag_mismatch"

    truncated_u32 = struct.pack("<HHI", 17281, auditor.DATETIME_TYPE_TAG, 123456)
    res_trunc = auditor.audit_s2c_payload(schema, truncated_u32)
    assert res_trunc["errors"][0]["kind"] == "datetime_bitwidth_drift"

    oversized = ok_payload + b"\x00\x00\x00\x00"
    res_over = auditor.audit_s2c_payload(schema, oversized)
    assert res_over["errors"][0]["kind"] == "payload_trailing_bytes"

    overflow = struct.pack("<HHQ", 17281, auditor.DATETIME_TYPE_TAG, auditor.MAX_APPLE_MICROS + 1)
    res_range = auditor.audit_s2c_payload(schema, overflow)
    assert res_range["errors"][0]["kind"] == "datetime_out_of_range"


def test_validate_datetime_components_bounds() -> None:
    assert auditor.validate_datetime_components(2026, 2, 28, 23, 59, 59) == []
    assert "year_out_of_range:1399" in auditor.validate_datetime_components(1399, 1, 1, 0, 0, 0)
    assert "month_out_of_range:13" in auditor.validate_datetime_components(2026, 13, 1, 0, 0, 0)
    assert "day_out_of_range:30" in auditor.validate_datetime_components(2026, 2, 30, 0, 0, 0)
    assert "hour_out_of_range:24" in auditor.validate_datetime_components(2026, 1, 1, 24, 0, 0)
    assert "minute_out_of_range:60" in auditor.validate_datetime_components(2026, 1, 1, 0, 60, 0)
    assert "second_out_of_range:60" in auditor.validate_datetime_components(2026, 1, 1, 0, 0, 60)


def test_cli_generates_s2c_wire_diff_report_json(tmp_path: Path) -> None:
    out_file = tmp_path / "s2c_wire_diff_report.json"
    exit_code = auditor.main(["--repo-root", str(REPO_ROOT), "--output", str(out_file)])
    assert exit_code == 0
    report = json.loads(out_file.read_text(encoding="utf-8"))
    summary = report["heatmap_summary"]
    expected_cov = auditor.audit_three_table_coverage(REPO_ROOT)["counts"]
    expected_wire = auditor.audit_catalog_datetime_wire(REPO_ROOT)
    assert summary["datetime_timezone_drift_count"] == 4
    assert summary["catalog_missing_in_opcodes_count"] == expected_cov["catalog_missing_in_opcodes"]
    assert summary["schedule_uncovered_active_count"] == len(EXPECTED_SCHEDULE_GAPS)
    assert summary["datetime_wire_fields_verified"] == expected_wire["total_datetime_fields"]
    assert summary["datetime_wire_fields_verified"] >= 205
    assert summary["datetime_wire_baseline_passed"] is True
