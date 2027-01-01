# 【模块职责】验证 L104 S2C 目录解析器的重复 opcode 检测、非空地址保留、去重统计与严格 CLI 门禁。
# 【上游入口与下游输出】通过 PYTHONPATH=tools/protocol_auditor pytest tools/protocol_auditor/test_l104_catalog_duplicates.py -v 执行。
# 【线程模型与不变量】所有合成目录与输出报告均写入 tempfile.TemporaryDirectory，严禁修改仓库存量文件。
# 【安全修改指南】调整重复键合并策略或告警级别后同步更新本测试集正反例断言。

"""Regression tests for L104 S2C catalog duplicate opcode detection and deduplicated stats."""

from __future__ import annotations

import contextlib
import io
import json
from pathlib import Path
import sys
import tempfile
import time
import unittest

SCRIPT_DIR = Path(__file__).resolve().parent
REPO_ROOT = SCRIPT_DIR.parent.parent
if str(SCRIPT_DIR) not in sys.path:
    sys.path.insert(0, str(SCRIPT_DIR))

from l104_s2c_catalog import parse_s2c_catalog, resolve_source_roots
from l104_s2c_static_audit import audit_catalog_duplicates
from l104_s2c_wire_diff_pr1427 import audit_repository, main as cli_main

CATALOG_HEADER = "# s2c_op\twave\tsystem\ts2c_msg\ttrigger_kind\tserialize_va\tonpacket_va\tfield_spec\n"
SAMPLE_SPEC_A = (
    "Result|i32|0|0;Friends|array|7383|14652;MyRankInfo|struct_hdr|61449|30264;"
    "LastUpdateDate|date_time|25232|30425"
)
SAMPLE_SPEC_B = "Result|i32|0|0;ExtraFlag|bool|0|0"


def _write_synthetic_repo(root: Path, rows: list[str]) -> Path:
    res_dir = root / "server-source" / "src" / "main" / "resources"
    res_dir.mkdir(parents=True, exist_ok=True)
    catalog_path = res_dir / "p12_s2c_catalog.tsv"
    catalog_path.write_text(CATALOG_HEADER + "\n".join(rows) + "\n", encoding="utf-8")
    return catalog_path


class TestL104CatalogDuplicates(unittest.TestCase):
    def test_real_repo_detects_2038_preserves_va_and_deduplicates_stats(self) -> None:
        resources_dir, _ = resolve_source_roots(REPO_ROOT)
        catalog = parse_s2c_catalog(resources_dir / "p12_s2c_catalog.tsv")

        self.assertEqual(catalog.raw_row_count, 909)
        self.assertEqual(len(catalog.schemas), 908)
        self.assertEqual(len(catalog.duplicate_opcodes), 1)
        self.assertEqual(catalog.date_time_count, 206)

        schema_2038 = catalog.schemas[2038]
        self.assertEqual(schema_2038.line_number, 333)
        self.assertEqual(schema_2038.onpacket_va, "0x01b9b7d0")

        dup = catalog.duplicate_opcodes[0]
        self.assertEqual(dup.opcode, 2038)
        self.assertEqual(dup.first_line, 333)
        self.assertEqual(dup.duplicate_line, 336)
        self.assertEqual(dup.first_onpacket_va, "0x01b9b7d0")
        self.assertEqual(dup.duplicate_onpacket_va, "none")
        self.assertEqual(dup.retained_line, 333)
        self.assertEqual(dup.retained_onpacket_va, "0x01b9b7d0")
        self.assertTrue(dup.field_spec_match)
        self.assertEqual(dup.severity, "HIGH")
        self.assertEqual(dup.category, "CATALOG_DUPLICATE_OPCODE")

    def test_real_repo_audit_report_and_performance_gate(self) -> None:
        t0 = time.perf_counter()
        report = audit_repository(REPO_ROOT)
        elapsed = time.perf_counter() - t0
        self.assertLessEqual(elapsed, 12.0)

        summary = report["summary"]
        self.assertEqual(summary["raw_row_count"], 909)
        self.assertEqual(summary["catalog_count"], 908)
        self.assertEqual(summary["unique_opcode_count"], 908)
        self.assertEqual(summary["duplicate_opcode_count"], 1)
        self.assertEqual(summary["date_time_count"], 206)

        dup_entries = report["duplicate_opcodes"]
        self.assertEqual(len(dup_entries), 1)
        self.assertEqual(dup_entries[0]["opcode"], 2038)
        self.assertEqual(dup_entries[0]["lines"], [333, 336])
        self.assertEqual(dup_entries[0]["retained_onpacket_va"], "0x01b9b7d0")

        dup_findings = [f for f in report["findings"] if f["category"] == "CATALOG_DUPLICATE_OPCODE"]
        self.assertEqual(len(dup_findings), 1)
        self.assertEqual(dup_findings[0]["severity"], "HIGH")
        self.assertEqual(dup_findings[0]["opcode"], 2038)
        self.assertEqual(dup_findings[0]["line"], 336)
        self.assertIn("L333", dup_findings[0]["description"])
        self.assertIn("L336", dup_findings[0]["description"])

    def test_synthetic_duplicate_preserves_non_none_va_both_orders_without_double_count(self) -> None:
        with tempfile.TemporaryDirectory() as tmp:
            tmp_dir = Path(tmp)
            cat_a = _write_synthetic_repo(
                tmp_dir / "repo_a",
                [
                    f"2038\t3\tFriendSystem\tRequestFriendInfos\tc2s_direct_reply\t0x02097140\t0x01b9b7d0\t{SAMPLE_SPEC_A}",
                    f"2038\t3\tFriendSystem\tRequestFriendInfos\tc2s_direct_reply\t0x02097140\tnone\t{SAMPLE_SPEC_A}",
                ],
            )
            res_a = parse_s2c_catalog(cat_a)
            self.assertEqual(res_a.raw_row_count, 2)
            self.assertEqual(len(res_a.schemas), 1)
            self.assertEqual(res_a.schemas[2038].onpacket_va, "0x01b9b7d0")
            self.assertEqual(res_a.schemas[2038].line_number, 2)
            self.assertEqual(res_a.field_count, 4)
            self.assertEqual(res_a.array_count, 1)
            self.assertEqual(res_a.struct_hdr_count, 1)
            self.assertEqual(res_a.date_time_count, 1)
            self.assertEqual(res_a.duplicate_opcodes[0].severity, "HIGH")
            self.assertEqual(res_a.duplicate_opcodes[0].category, "CATALOG_DUPLICATE_OPCODE")

            cat_b = _write_synthetic_repo(
                tmp_dir / "repo_b",
                [
                    f"2038\t3\tFriendSystem\tRequestFriendInfos\tc2s_direct_reply\t0x02097140\tnone\t{SAMPLE_SPEC_A}",
                    f"2038\t3\tFriendSystem\tRequestFriendInfos\tc2s_direct_reply\t0x02097140\t0x01b9b7d0\t{SAMPLE_SPEC_A}",
                ],
            )
            res_b = parse_s2c_catalog(cat_b)
            self.assertEqual(res_b.schemas[2038].onpacket_va, "0x01b9b7d0")
            self.assertEqual(res_b.schemas[2038].line_number, 3)
            self.assertEqual(res_b.date_time_count, 1)
            self.assertEqual(res_b.duplicate_opcodes[0].retained_onpacket_va, "0x01b9b7d0")

    def test_synthetic_field_spec_conflict_escalates_to_critical(self) -> None:
        with tempfile.TemporaryDirectory() as tmp:
            cat_path = _write_synthetic_repo(
                Path(tmp),
                [
                    f"2038\t3\tFriendSystem\tRequestFriendInfos\tc2s_direct_reply\t0x02097140\t0x01b9b7d0\t{SAMPLE_SPEC_A}",
                    f"2038\t3\tFriendSystem\tRequestFriendInfos\tc2s_direct_reply\t0x02097140\tnone\t{SAMPLE_SPEC_B}",
                ],
            )
            res = parse_s2c_catalog(cat_path)
            self.assertEqual(len(res.duplicate_opcodes), 1)
            dup = res.duplicate_opcodes[0]
            self.assertFalse(dup.field_spec_match)
            self.assertEqual(dup.severity, "CRITICAL")
            self.assertEqual(dup.category, "CATALOG_DUPLICATE_SCHEMA_CONFLICT")
            self.assertEqual(res.schemas[2038].onpacket_va, "0x01b9b7d0")
            self.assertEqual(res.field_count, 4)

            findings = audit_catalog_duplicates(res, "server-source/src/main/resources/p12_s2c_catalog.tsv")
            self.assertEqual(len(findings), 1)
            self.assertEqual(findings[0].severity, "CRITICAL")
            self.assertEqual(findings[0].category, "CATALOG_DUPLICATE_SCHEMA_CONFLICT")

    def test_cli_default_and_fail_on_duplicate_opcode_gate(self) -> None:
        with tempfile.TemporaryDirectory() as tmp:
            tmp_dir = Path(tmp)
            out_default = tmp_dir / "default.json"
            rc_default = cli_main(
                ["--repo-root", str(REPO_ROOT), "--output", str(out_default), "--quiet"]
            )
            self.assertEqual(rc_default, 0)
            payload = json.loads(out_default.read_text(encoding="utf-8"))
            self.assertEqual(payload["summary"]["raw_row_count"], 909)
            self.assertEqual(payload["summary"]["catalog_count"], 908)
            self.assertEqual(payload["summary"]["duplicate_opcode_count"], 1)
            self.assertEqual(payload["summary"]["date_time_count"], 206)
            self.assertEqual(payload["duplicate_opcodes"][0]["retained_onpacket_va"], "0x01b9b7d0")

            out_strict = tmp_dir / "strict.json"
            stderr_buf = io.StringIO()
            with contextlib.redirect_stderr(stderr_buf):
                rc_strict = cli_main(
                    [
                        "--repo-root", str(REPO_ROOT),
                        "--output", str(out_strict),
                        "--fail-on-duplicate-opcode",
                        "--quiet",
                    ]
                )
            self.assertNotEqual(rc_strict, 0)
            err_text = stderr_buf.getvalue()
            self.assertIn("2038", err_text)
            self.assertIn("L333", err_text)
            self.assertIn("L336", err_text)

            clean_repo = tmp_dir / "clean_repo"
            _write_synthetic_repo(
                clean_repo,
                [f"2038\t3\tFriendSystem\tRequestFriendInfos\tc2s_direct_reply\t0x02097140\t0x01b9b7d0\t{SAMPLE_SPEC_A}"],
            )
            rc_clean = cli_main(
                [
                    "--repo-root", str(clean_repo),
                    "--output", str(tmp_dir / "clean.json"),
                    "--fail-on-duplicate-opcode",
                    "--quiet",
                ]
            )
            self.assertEqual(rc_clean, 0)


if __name__ == "__main__":
    unittest.main()
