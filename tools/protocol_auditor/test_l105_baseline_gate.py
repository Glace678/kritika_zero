# 【模块职责】验证 L105 单文件 ABI 基线清单与棘轮差分门禁的正确性、行号无关性与失败契约。
# 【上游入口与下游输出】通过 unittest 驱动 l105_baseline_gate 与 l105_struct_alignment_checker CLI。
# 【线程模型与不变量】所有变异用例均在临时副本目录执行，绝不修改仓库存量源码或基线文件。
# 【安全修改指南】运行 python3 -m unittest tools/protocol_auditor/test_l105_baseline_gate.py -v。

from __future__ import annotations

import contextlib
import io
import json
from pathlib import Path
import shutil
import sys
import tempfile
import unittest

_AUDITOR_DIR = Path(__file__).resolve().parent
if str(_AUDITOR_DIR) not in sys.path:
    sys.path.insert(0, str(_AUDITOR_DIR))

import l105_struct_alignment_checker as checker  # noqa: E402

REPO_ROOT = _AUDITOR_DIR.parents[1]
BASELINE_PATH = _AUDITOR_DIR / "l105_abi_baseline.json"
PROTOCOL_REL = Path("server-source/src/main/java/org/jfzr/protocol")
RESOURCES_REL = Path("server-source/src/main/resources")
PAD_DOC_REL = Path("tools/P14_PAD_CATALOG.md")


def _clone_audit_workspace(tmp_root: Path) -> Path:
    """仅拷贝 L105 扫描所需的协议源码与 Schema 资源到临时目录，保证隔离且高速。"""
    shutil.copytree(REPO_ROOT / PROTOCOL_REL, tmp_root / PROTOCOL_REL)
    shutil.copytree(REPO_ROOT / RESOURCES_REL, tmp_root / RESOURCES_REL)
    pad_src = REPO_ROOT / PAD_DOC_REL
    if pad_src.is_file():
        pad_dst = tmp_root / PAD_DOC_REL
        pad_dst.parent.mkdir(parents=True, exist_ok=True)
        shutil.copy2(pad_src, pad_dst)
    return tmp_root


def _invoke_cli(argv: list[str]) -> tuple[int, str, str]:
    stdout_buf = io.StringIO()
    stderr_buf = io.StringIO()
    with contextlib.redirect_stdout(stdout_buf), contextlib.redirect_stderr(stderr_buf):
        code = checker.main(argv)
    return code, stdout_buf.getvalue(), stderr_buf.getvalue()


class TestL105BaselineGate(unittest.TestCase):
    """L105 单文件基线清单与棘轮差分门禁回归测试集。"""

    def test_baseline_self_check_passes_with_exact_counts_and_latency(self) -> None:
        with tempfile.TemporaryDirectory() as tmp:
            out_json = Path(tmp) / "l105_gate_report.json"
            code, stdout, stderr = _invoke_cli(
                [
                    "--repo",
                    str(REPO_ROOT),
                    "--check-baseline",
                    str(BASELINE_PATH),
                    "--json-out",
                    str(out_json),
                ]
            )
            self.assertEqual(code, 0, msg=f"stderr={stderr}\nstdout={stdout}")
            self.assertEqual(stderr, "")
            self.assertIn("xml_protocols=117", stdout)
            self.assertIn("legacy_hazards=38", stdout)
            self.assertIn("opaque_unproven_slots=41", stdout)
            self.assertIn("primitive_divergences=2", stdout)
            self.assertIn("new_findings=0", stdout)
            self.assertIn("layout_hash_drifts=0", stdout)

            report = json.loads(out_json.read_text(encoding="utf-8"))
            summary = report["summary"]
            self.assertTrue(report["passed"])
            self.assertEqual(summary["xml_protocols"], 117)
            self.assertEqual(summary["nested_objects"], 52)
            self.assertEqual(summary["scalar_protocols"], 47)
            self.assertEqual(summary["legacy_hazards"], 38)
            self.assertEqual(summary["opaque_unproven_slots"], 41)
            self.assertEqual(summary["primitive_divergences"], 2)
            self.assertEqual(summary["known_scanner_false_positives"], 2)
            self.assertEqual(summary["new_findings"], 0)
            self.assertEqual(summary["new_opaque_slots"], 0)
            self.assertEqual(summary["new_primitive_divergences"], 0)
            self.assertEqual(summary["layout_hash_drifts"], 0)
            self.assertEqual(summary["missing_xray_entities"], 0)
            self.assertEqual(summary["resolved_legacy_items"], 0)
            self.assertLessEqual(report["elapsed_ms"], 8000.0)

    def test_line_number_shift_produces_zero_false_positives(self) -> None:
        with tempfile.TemporaryDirectory() as tmp:
            ws = _clone_audit_workspace(Path(tmp))
            header_comments = "".join(f"// line shift padding {idx}\n" for idx in range(15))
            for filename in ("InventoryItemFields.java", "EquipmentCodec.java", "P12ValueFields.java"):
                target = ws / PROTOCOL_REL / filename
                target.write_text(header_comments + target.read_text(encoding="utf-8"), encoding="utf-8")

            out_json = Path(tmp) / "shift_report.json"
            code, stdout, stderr = _invoke_cli(
                [
                    "--repo",
                    str(ws),
                    "--check-baseline",
                    str(BASELINE_PATH),
                    "--json-out",
                    str(out_json),
                ]
            )
            self.assertEqual(code, 0, msg=f"stderr={stderr}\nstdout={stdout}")
            report = json.loads(out_json.read_text(encoding="utf-8"))
            self.assertEqual(report["summary"]["new_findings"], 0)
            self.assertEqual(report["summary"]["new_primitive_divergences"], 0)
            self.assertEqual(report["summary"]["resolved_legacy_items"], 0)

    def test_new_unvalidated_float_is_blocked(self) -> None:
        with tempfile.TemporaryDirectory() as tmp:
            ws = _clone_audit_workspace(Path(tmp))
            new_java = ws / PROTOCOL_REL / "SyntheticFloatRegressionCodec.java"
            new_java.write_text(
                "package org.jfzr.protocol;\n"
                "final class SyntheticFloatRegressionCodec {\n"
                "  static float badRead(int raw) {\n"
                "    return Float.intBitsToFloat(raw);\n"
                "  }\n"
                "}\n",
                encoding="utf-8",
            )
            out_json = Path(tmp) / "float_reg.json"
            code, _, _ = _invoke_cli(
                [
                    "--repo",
                    str(ws),
                    "--check-baseline",
                    str(BASELINE_PATH),
                    "--json-out",
                    str(out_json),
                ]
            )
            self.assertEqual(code, 1)
            report = json.loads(out_json.read_text(encoding="utf-8"))
            self.assertEqual(report["summary"]["new_findings"], 1)
            finding = report["new_findings"][0]
            self.assertEqual(finding["rule_id"], "UNVALIDATED_FLOAT_BITS")
            self.assertEqual(finding["symbol"], "badRead")

    def test_duplicate_skip_in_same_method_is_blocked_by_multiset_count(self) -> None:
        with tempfile.TemporaryDirectory() as tmp:
            ws = _clone_audit_workspace(Path(tmp))
            equip_path = ws / PROTOCOL_REL / "EquipmentCodec.java"
            text = equip_path.read_text(encoding="utf-8")
            anchor = "    cursor.string();\n    cursor.skip(4);\n    return cursor.string();"
            replacement = (
                "    cursor.string();\n    cursor.skip(4);\n    cursor.skip(4);\n    return cursor.string();"
            )
            self.assertIn(anchor, text)
            equip_path.write_text(text.replace(anchor, replacement, 1), encoding="utf-8")

            out_json = Path(tmp) / "dup_skip.json"
            code, _, _ = _invoke_cli(
                [
                    "--repo",
                    str(ws),
                    "--check-baseline",
                    str(BASELINE_PATH),
                    "--json-out",
                    str(out_json),
                ]
            )
            self.assertEqual(code, 1)
            report = json.loads(out_json.read_text(encoding="utf-8"))
            self.assertEqual(report["summary"]["new_findings"], 1)
            finding = report["new_findings"][0]
            self.assertEqual(finding["rule_id"], "L105-MAGIC-SKIP")
            self.assertEqual(finding["symbol"], "equipmentChangeType")
            self.assertEqual(finding["baseline_count"], 1)
            self.assertEqual(finding["current_count"], 2)

    def test_new_signed_right_shift_is_blocked(self) -> None:
        with tempfile.TemporaryDirectory() as tmp:
            ws = _clone_audit_workspace(Path(tmp))
            new_java = ws / PROTOCOL_REL / "SyntheticShiftRegressionCodec.java"
            new_java.write_text(
                "package org.jfzr.protocol;\n"
                "final class SyntheticShiftRegressionCodec {\n"
                "  static byte highByte(int value) {\n"
                "    return (byte) (value >> 8 & 0xFF);\n"
                "  }\n"
                "}\n",
                encoding="utf-8",
            )
            out_json = Path(tmp) / "shift_reg.json"
            code, _, _ = _invoke_cli(
                [
                    "--repo",
                    str(ws),
                    "--check-baseline",
                    str(BASELINE_PATH),
                    "--json-out",
                    str(out_json),
                ]
            )
            self.assertEqual(code, 1)
            report = json.loads(out_json.read_text(encoding="utf-8"))
            self.assertEqual(report["summary"]["new_findings"], 1)
            self.assertEqual(report["new_findings"][0]["rule_id"], "L105-SIGNED-SHIFT")

    def test_new_opaque_unsupported_slot_is_blocked(self) -> None:
        with tempfile.TemporaryDirectory() as tmp:
            ws = _clone_audit_workspace(Path(tmp))
            xml_path = ws / RESOURCES_REL / "native_structured_schema.xml"
            text = xml_path.read_text(encoding="utf-8")
            marker = "</protocol>"
            injected = (
                '<field name="SyntheticOpaque" kind="unsupported" '
                'nativeType="Apple::SyntheticOpaque" '
                'reason="Native writer not exported: deadbeef"></field></protocol>'
            )
            self.assertIn(marker, text)
            xml_path.write_text(text.replace(marker, injected, 1), encoding="utf-8")

            out_json = Path(tmp) / "opaque_reg.json"
            code, _, _ = _invoke_cli(
                [
                    "--repo",
                    str(ws),
                    "--check-baseline",
                    str(BASELINE_PATH),
                    "--json-out",
                    str(out_json),
                ]
            )
            self.assertEqual(code, 1)
            report = json.loads(out_json.read_text(encoding="utf-8"))
            self.assertGreaterEqual(report["summary"]["new_opaque_slots"], 1)
            self.assertTrue(
                any(slot["native_type"] == "Apple::SyntheticOpaque" for slot in report["new_opaque_slots"])
            )

    def test_xml_field_type_mutation_triggers_layout_hash_drift(self) -> None:
        with tempfile.TemporaryDirectory() as tmp:
            ws = _clone_audit_workspace(Path(tmp))
            xml_path = ws / RESOURCES_REL / "native_structured_schema.xml"
            text = xml_path.read_text(encoding="utf-8")
            self.assertIn('kind="scalar" type="u16"', text)
            xml_path.write_text(
                text.replace('kind="scalar" type="u16"', 'kind="scalar" type="u32"', 1),
                encoding="utf-8",
            )

            out_json = Path(tmp) / "layout_drift.json"
            code, _, _ = _invoke_cli(
                [
                    "--repo",
                    str(ws),
                    "--check-baseline",
                    str(BASELINE_PATH),
                    "--json-out",
                    str(out_json),
                ]
            )
            self.assertEqual(code, 1)
            report = json.loads(out_json.read_text(encoding="utf-8"))
            self.assertGreaterEqual(report["summary"]["layout_hash_drifts"], 1)

    def test_ratchet_tightening_strict_mode_and_update_guard(self) -> None:
        with tempfile.TemporaryDirectory() as tmp:
            ws = _clone_audit_workspace(Path(tmp))
            tmp_baseline = Path(tmp) / "baseline.json"
            shutil.copy2(BASELINE_PATH, tmp_baseline)

            # Remove 1 legacy hazard: cursor.skip(4) in EquipmentCodec.equipmentChangeType
            equip_path = ws / PROTOCOL_REL / "EquipmentCodec.java"
            text = equip_path.read_text(encoding="utf-8")
            anchor = "    cursor.string();\n    cursor.skip(4);\n    return cursor.string();"
            fixed = "    cursor.string();\n    cursor.u32();\n    return cursor.string();"
            self.assertIn(anchor, text)
            equip_path.write_text(text.replace(anchor, fixed, 1), encoding="utf-8")

            # 1) Default --check-baseline passes and reports resolved_legacy_items
            out_json = Path(tmp) / "ratchet_check.json"
            code, _, _ = _invoke_cli(
                [
                    "--repo",
                    str(ws),
                    "--check-baseline",
                    str(tmp_baseline),
                    "--json-out",
                    str(out_json),
                ]
            )
            self.assertEqual(code, 0)
            report = json.loads(out_json.read_text(encoding="utf-8"))
            self.assertEqual(report["summary"]["resolved_legacy_items"], 1)
            resolved = report["resolved_legacy_items"][0]
            self.assertEqual(resolved["rule_id"], "L105-MAGIC-SKIP")
            self.assertEqual(resolved["symbol"], "equipmentChangeType")

            # 2) --strict-ratchet fails until baseline is tightened
            strict_code, _, _ = _invoke_cli(
                [
                    "--repo",
                    str(ws),
                    "--check-baseline",
                    str(tmp_baseline),
                    "--strict-ratchet",
                ]
            )
            self.assertEqual(strict_code, 1)

            # 3) --update-baseline without --allow-baseline-expansion succeeds on pure tightening
            upd_code, _, _ = _invoke_cli(
                ["--repo", str(ws), "--update-baseline", str(tmp_baseline)]
            )
            self.assertEqual(upd_code, 0)
            tightened = json.loads(tmp_baseline.read_text(encoding="utf-8"))
            self.assertEqual(sum(i["count"] for i in tightened["legacy_hazards"]), 37)

            # 4) --strict-ratchet now passes
            strict_after, _, _ = _invoke_cli(
                [
                    "--repo",
                    str(ws),
                    "--check-baseline",
                    str(tmp_baseline),
                    "--strict-ratchet",
                ]
            )
            self.assertEqual(strict_after, 0)

            # 5) Re-introducing a hazard blocks --update-baseline without --allow-baseline-expansion
            equip_path.write_text(text, encoding="utf-8")
            before_bytes = tmp_baseline.read_bytes()
            refuse_code, _, refuse_err = _invoke_cli(
                ["--repo", str(ws), "--update-baseline", str(tmp_baseline)]
            )
            self.assertEqual(refuse_code, 1)
            self.assertIn("--allow-baseline-expansion", refuse_err)
            self.assertEqual(tmp_baseline.read_bytes(), before_bytes)

    def test_corrupt_or_missing_baseline_exits_with_code_2(self) -> None:
        with tempfile.TemporaryDirectory() as tmp:
            tmp_dir = Path(tmp)
            missing_path = tmp_dir / "does_not_exist.json"
            bad_json_path = tmp_dir / "bad.json"
            bad_json_path.write_text("{not valid json", encoding="utf-8")
            missing_keys_path = tmp_dir / "missing_keys.json"
            missing_keys_path.write_text(json.dumps({"schema_version": "1.0"}), encoding="utf-8")
            bad_ver_path = tmp_dir / "bad_version.json"
            valid_data = json.loads(BASELINE_PATH.read_text(encoding="utf-8"))
            valid_data["schema_version"] = "99.0"
            bad_ver_path.write_text(json.dumps(valid_data), encoding="utf-8")

            for candidate in (missing_path, bad_json_path, missing_keys_path, bad_ver_path):
                with self.subTest(baseline=candidate.name):
                    code, _, stderr = _invoke_cli(
                        ["--repo", str(REPO_ROOT), "--check-baseline", str(candidate)]
                    )
                    self.assertEqual(code, 2)
                    self.assertTrue(stderr.strip(), msg="Expected diagnostic error on stderr")

    def test_backward_compatible_cli_without_baseline_flags(self) -> None:
        with tempfile.TemporaryDirectory() as tmp:
            out_json = Path(tmp) / "legacy_report.json"
            code, stdout, stderr = _invoke_cli(
                ["--repo", str(REPO_ROOT), "--json-out", str(out_json)]
            )
            self.assertEqual(code, 0, msg=stderr)
            self.assertIn("[L105] xml=117", stdout)
            report = json.loads(out_json.read_text(encoding="utf-8"))
            self.assertEqual(report["tool"], "l105_struct_alignment_checker")
            self.assertEqual(report["summary"]["xml_protocol_count"], 117)


if __name__ == "__main__":
    unittest.main()
