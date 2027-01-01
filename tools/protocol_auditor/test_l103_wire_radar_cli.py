#!/usr/bin/env python3
"""Standard-library unittest suite for the unified L103 wire radar CLI.

【模块职责】通过合成 12 类正/负夹具验证 100% 召回率与 <= 2% 误报率，并以符号/结构不变量对现仓执行非脆性烟雾测试。
【上游入口与下游输出】通过 python3 -m unittest tools/protocol_auditor/test_l103_wire_radar_cli.py 执行，零第三方依赖。
【线程模型与不变量】每个合成用例使用独立临时目录，现仓烟雾测试只读扫描且禁止硬编码行号或总行数快照。
【修改后的验证入口】python3 -m unittest -v tools/protocol_auditor/test_l103_wire_radar_cli.py
"""

from __future__ import annotations

import json
from pathlib import Path
import sys
import tempfile
import unittest

AUDITOR_DIR = Path(__file__).resolve().parent
REPO_ROOT = AUDITOR_DIR.parents[1]
if str(AUDITOR_DIR) not in sys.path:
    sys.path.insert(0, str(AUDITOR_DIR))

import l103_wire_radar_cli as radar  # noqa: E402
import l103_wire_radar_fixtures as fixtures  # noqa: E402


def _count_c2s_entries_in_csv(csv_path: Path) -> int:
    """Count active C2S/BOTH opcode rows dynamically without hardcoding snapshots."""
    count = 0
    with csv_path.open("r", encoding="utf-8", errors="replace") as fh:
        for raw in fh:
            line = raw.strip()
            if not line or line.startswith("#"):
                continue
            parts = [p.strip() for p in line.split(",", 4)]
            if len(parts) < 3 or not parts[0] or parts[0].upper() == "TBD":
                continue
            if parts[2].upper() in ("C2S", "BOTH"):
                count += 1
    return count


class TestL103WireRadarCli(unittest.TestCase):
    """Contract tests for the unified L103 C2S wire-protocol radar."""

    def test_hash16_formula_matches_canonical_opcodes(self) -> None:
        self.assertEqual(
            radar.compute_opcode("Apple::Protocol::ToServer::QuestSystem::GiveUp"),
            0x008D,
        )
        self.assertEqual(
            radar.compute_opcode("Apple::Protocol::ToServer::QuestSystem::Complete"),
            0x0138,
        )
        self.assertEqual(
            radar.compute_opcode("Apple::Protocol::ToServer::QuestSystem::Accept"),
            0x04B2,
        )

    def test_all_12_synthetic_defect_classes_achieve_100_percent_recall(self) -> None:
        defects = fixtures.build_12_defect_fixtures()
        self.assertEqual(len(defects), 12)
        self.assertEqual({d[0] for d in defects}, set(radar.DEFECT_CLASSES))

        detected = 0
        for defect_class, expected_sev, overrides in defects:
            with self.subTest(defect_class=defect_class):
                report = self._run_synthetic_case(overrides)
                matched = [f for f in report["findings"] if f["defect_class"] == defect_class]
                self.assertGreaterEqual(len(matched), 1, f"Missed {defect_class}: {report['findings']}")
                self.assertEqual(matched[0]["severity"], expected_sev)
                bytes.fromhex(matched[0]["minimal_repro_hex"])
                self.assertGreaterEqual(len(matched[0]["minimal_repro_hex"]), 2)
                self.assertGreaterEqual(matched[0]["line"], 1)
                self.assertTrue(matched[0]["file"])
                detected += 1

        self.assertEqual(detected / len(defects), 1.0)

    def test_negative_fixtures_false_positive_rate_within_2_percent(self) -> None:
        negatives = fixtures.build_negative_fixtures(54)
        self.assertGreaterEqual(len(negatives), 50)
        false_positives: list[tuple[str, list[dict]]] = []

        for name, overrides in negatives:
            report = self._run_synthetic_case(overrides)
            if report["findings"]:
                false_positives.append((name, report["findings"]))

        fpr = len(false_positives) / len(negatives)
        self.assertLessEqual(
            fpr,
            0.02,
            f"FPR {fpr:.2%} exceeded 2% budget: {false_positives[:3]}",
        )

    def test_cli_arguments_reports_and_fail_on_p0_gate(self) -> None:
        with tempfile.TemporaryDirectory() as tmp:
            root = Path(tmp)
            fixtures.create_clean_base_repo(root)
            self._write_p2_sample(root)
            json_out = root / "out" / "radar.json"
            md_out = root / "out" / "radar.md"

            rc_default = radar.main(
                ["--repo-root", str(root), "--json-out", str(json_out), "--md-out", str(md_out)]
            )
            self.assertEqual(rc_default, 0)
            self.assertEqual(radar.main(["--repo-root", str(root), "--fail-on-p0"]), 0)
            self.assertEqual(radar.main(["--repo-root", str(root), "--fail-on", "P1"]), 0)
            self.assertEqual(radar.main(["--repo-root", str(root), "--fail-on", "P2"]), 1)

            data = json.loads(json_out.read_text(encoding="utf-8"))
            self.assertEqual(data["tool"], radar.TOOL_NAME)
            self.assertEqual(data["schema_version"], radar.SCHEMA_VERSION)
            self.assertEqual(data["summary"]["by_severity"]["P2"], 1)
            self.assertEqual(data["findings"][0]["defect_class"], "UNREAD_TAIL_BYTES")

            md_text = md_out.read_text(encoding="utf-8")
            self.assertIn("# L103 Unified C2S Wire-Protocol Radar Report", md_text)
            self.assertIn("UNREAD_TAIL_BYTES", md_text)
            self.assertIn("01000000deadbeef", md_text)

    def test_cli_fail_on_p0_returns_nonzero_on_p0_defect(self) -> None:
        with tempfile.TemporaryDirectory() as tmp:
            root = Path(tmp)
            fixtures.create_clean_base_repo(root)
            fixtures.write_fixture_file(
                root,
                "server-source/src/main/java/org/jfzr/feature/UnboundedProbe.java",
                (
                    "package org.jfzr.feature;\n"
                    "public final class UnboundedProbe {\n"
                    "  static int readIntAt(byte[] body, int offset) {\n"
                    "    return (body[offset] & 0xFF) | ((body[offset + 1] & 0xFF) << 8);\n"
                    "  }\n"
                    "}\n"
                ),
            )
            self.assertEqual(radar.main(["--repo-root", str(root), "--fail-on-p0"]), 1)
            self.assertEqual(radar.main(["--repo-root", str(root)]), 0)

    def test_cli_returns_error_on_missing_repo_root(self) -> None:
        missing = Path(tempfile.gettempdir()) / "l103_nonexistent_repo_root_for_test"
        self.assertEqual(radar.main(["--repo-root", str(missing)]), 2)

    def test_live_repo_structural_invariants_and_performance_budget(self) -> None:
        """Symbol-level smoke test on the live repository without brittle line/count snapshots."""
        csv_path = REPO_ROOT / "server-source" / "src" / "main" / "resources" / "opcodes.csv"
        if not csv_path.is_file():
            self.skipTest("Live repository opcodes.csv not present")

        expected_c2s = _count_c2s_entries_in_csv(csv_path)
        report = radar.run_radar(REPO_ROOT, fail_on="NONE")

        self.assertLessEqual(
            report["elapsed_seconds"],
            10.0,
            f"Full-repo scan exceeded 10s budget: {report['elapsed_seconds']}s",
        )
        self.assertGreaterEqual(expected_c2s, 703)
        self.assertEqual(report["metrics"]["opcodes_c2s_total"], expected_c2s)
        self.assertGreater(report["metrics"]["p12_routes_total"], 0)
        self.assertGreater(report["metrics"]["java_files_scanned"], 0)
        self.assertEqual(report["summary"]["by_defect_class"]["FORMULA_DRIFT"], 0)
        self.assertEqual(set(report["summary"]["by_defect_class"].keys()), set(radar.DEFECT_CLASSES))

        for finding in report["findings"]:
            self.assertIn(finding["severity"], ("P0", "P1", "P2"))
            self.assertIn(finding["defect_class"], radar.DEFECT_CLASSES)
            self.assertGreaterEqual(finding["line"], 1)
            self.assertTrue(finding["file"])
            bytes.fromhex(finding["minimal_repro_hex"])

    def _run_synthetic_case(self, overrides: dict[str, str]) -> dict:
        with tempfile.TemporaryDirectory() as tmp:
            root = Path(tmp)
            fixtures.create_clean_base_repo(root)
            for rel, content in overrides.items():
                fixtures.write_fixture_file(root, rel, content)
            return radar.run_radar(root, fail_on="NONE")

    def _write_p2_sample(self, root: Path) -> None:
        fixtures.write_fixture_file(
            root,
            "server-source/src/main/java/org/jfzr/feature/BadReader.java",
            (
                "package org.jfzr.feature;\n"
                "import org.jfzr.protocol.PacketReader;\n"
                "public final class BadReader {\n"
                "  static long decode(byte[] body) {\n"
                "    PacketReader reader = new PacketReader(body);\n"
                "    return reader.u32();\n"
                "  }\n"
                "}\n"
            ),
        )


if __name__ == "__main__":
    unittest.main()
