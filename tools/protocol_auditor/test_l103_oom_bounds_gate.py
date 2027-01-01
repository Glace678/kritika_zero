# 【模块职责】验证 l103_oom_bounds_gate.py 的新增阻断、安全加固零误报、基线收敛提示与现仓全量扫描性能契约。
# 【上游入口与下游输出】通过 python3 -m unittest discover -s tools/protocol_auditor -p "test_l103_oom_bounds_gate.py" -v 执行。
# 【线程模型与不变量】只读现仓 server-source/src/main/java 与 l103_oom_bounds_baseline.json，合成样本仅写入临时目录并自动清理。
# 【安全修改指南】扩展检测规则或基线字段时同步补充合成正反用例，禁止放宽现仓 5 处 OOM 与 <=3s 耗时断言。

from __future__ import annotations

import json
from pathlib import Path
import sys
import tempfile
import unittest

AUDITOR_DIR = Path(__file__).resolve().parent
REPO_ROOT = AUDITOR_DIR.parent.parent
JAVA_ROOT = REPO_ROOT / "server-source" / "src" / "main" / "java"
BASELINE_PATH = AUDITOR_DIR / "l103_oom_bounds_baseline.json"

if str(AUDITOR_DIR) not in sys.path:
    sys.path.insert(0, str(AUDITOR_DIR))

import l103_oom_bounds_gate as gate


def _run_synthetic_gate(
    java_rel: str,
    java_code: str,
    baseline_entries: list[dict[str, object]],
) -> tuple[int, dict[str, object], str]:
    with tempfile.TemporaryDirectory() as tmp:
        tmp_dir = Path(tmp)
        src_root = tmp_dir / "src"
        target = src_root / java_rel
        target.parent.mkdir(parents=True, exist_ok=True)
        target.write_text(java_code, encoding="utf-8")
        baseline_file = tmp_dir / "baseline.json"
        baseline_file.write_text(
            json.dumps({"schema_version": 1, "entries": baseline_entries}, indent=2),
            encoding="utf-8",
        )
        json_out = tmp_dir / "report.json"
        md_out = tmp_dir / "report.md"
        rc = gate.main(
            [
                "--source-root",
                str(src_root),
                "--repo-root",
                str(src_root),
                "--baseline",
                str(baseline_file),
                "--json-out",
                str(json_out),
                "--md-out",
                str(md_out),
            ]
        )
        report = json.loads(json_out.read_text(encoding="utf-8"))
        md_text = md_out.read_text(encoding="utf-8")
        return rc, report, md_text


class SyntheticGateBehaviorTest(unittest.TestCase):
    def test_new_oom_bomb_triggers_nonzero_block_and_repro(self) -> None:
        code = (
            "class NewBombDecoder {\n"
            "  private static final int SAMPLE_TAG = 0x1234;\n"
            "  public static void decode(PacketReader reader) {\n"
            "    if (reader.u16() != SAMPLE_TAG || reader.u16() != P12BinaryWireCodec.ARRAY_TYPE_TAG) {\n"
            "      throw new IllegalArgumentException();\n"
            "    }\n"
            "    int count = (int) reader.u32();\n"
            "    var items = new ArrayList<>(count);\n"
            "  }\n"
            "}\n"
        )
        rc, report, _ = _run_synthetic_gate("org/jfzr/expansion/NewBombDecoder.java", code, [])
        self.assertEqual(rc, 1)
        self.assertEqual(report["gate_status"], "FAIL")
        self.assertEqual(report["summary"]["new_p0_defects"], 1)
        new_item = report["new_defects"][0]
        self.assertEqual(new_item["defect_class"], gate.DEFECT_P0_OOM)
        self.assertEqual(new_item["method_name"], "decode")
        self.assertEqual(new_item["repro_hex"], "34 12 3C 39 FF FF FF 7F")

    def test_new_unbounded_read_blocks_while_write_method_ignored(self) -> None:
        code = (
            "class RawReadWrite {\n"
            "  private static int readIntAt(byte[] body, int offset) {\n"
            "    return (body[offset] & 0xFF)\n"
            "        | ((body[offset + 1] & 0xFF) << 8)\n"
            "        | ((body[offset + 2] & 0xFF) << 16)\n"
            "        | ((body[offset + 3] & 0xFF) << 24);\n"
            "  }\n"
            "  private static void writeIntAt(byte[] body, int offset, int v) {\n"
            "    body[offset] = (byte) (v & 0xFF);\n"
            "    body[offset + 1] = (byte) ((v >>> 8) & 0xFF);\n"
            "  }\n"
            "}\n"
        )
        rc, report, _ = _run_synthetic_gate("org/jfzr/feature/RawReadWrite.java", code, [])
        self.assertEqual(rc, 1)
        self.assertEqual(report["summary"]["new_p0_defects"], 1)
        self.assertEqual(report["new_defects"][0]["method_name"], "readIntAt")
        self.assertEqual(report["new_defects"][0]["repro_hex"], "01 02")

    def test_guarded_oom_and_bounds_samples_have_zero_false_positives(self) -> None:
        code = (
            "class HardenedDecoders {\n"
            "  static void safeRemainingCheck(PacketReader reader) {\n"
            "    int count = (int) reader.u32();\n"
            "    if (count < 0 || count * 4L > reader.remaining()) {\n"
            "      throw new IllegalArgumentException();\n"
            "    }\n"
            "    var hashes = new ArrayList<>(count);\n"
            "  }\n"
            "  static void safeMathMinCap(PacketReader reader) {\n"
            "    int count = (int) reader.u32();\n"
            "    var items = new LinkedHashMap<>(Math.min(count, reader.remaining() / 4));\n"
            "  }\n"
            "  static int readIntAt(byte[] body, int offset) {\n"
            "    if (body == null || offset < 0 || (long) offset + 4L > body.length) {\n"
            "      throw new IllegalArgumentException();\n"
            "    }\n"
            "    return (body[offset] & 0xFF)\n"
            "        | ((body[offset + 1] & 0xFF) << 8)\n"
            "        | ((body[offset + 2] & 0xFF) << 16)\n"
            "        | ((body[offset + 3] & 0xFF) << 24);\n"
            "  }\n"
            "}\n"
        )
        rc, report, _ = _run_synthetic_gate("org/jfzr/feature/HardenedDecoders.java", code, [])
        self.assertEqual(rc, 0)
        self.assertEqual(report["summary"]["live_total"], 0)

    def test_converged_baseline_entry_reported_without_failing(self) -> None:
        code = (
            "class P12WireDecoders {\n"
            "  static int readIntAt(byte[] body, int offset) {\n"
            "    if (body == null || offset < 0 || (long) offset + 4L > body.length) {\n"
            "      throw new IllegalArgumentException();\n"
            "    }\n"
            "    return (body[offset] & 0xFF)\n"
            "        | ((body[offset + 1] & 0xFF) << 8)\n"
            "        | ((body[offset + 2] & 0xFF) << 16)\n"
            "        | ((body[offset + 3] & 0xFF) << 24);\n"
            "  }\n"
            "}\n"
        )
        baseline_entries = [
            {
                "relative_path": "org/jfzr/feature/P12WireDecoders.java",
                "method_name": "readIntAt",
                "defect_class": gate.DEFECT_P0_BOUNDS,
                "repro_hex": "01 02",
                "repro_note": "2-byte truncated payload",
            }
        ]
        rc, report, md_text = _run_synthetic_gate(
            "org/jfzr/feature/P12WireDecoders.java", code, baseline_entries
        )
        self.assertEqual(rc, 0)
        self.assertEqual(report["gate_status"], "PASS")
        self.assertEqual(report["summary"]["converged_for_baseline_shrink"], 1)
        self.assertEqual(
            report["converged_entries"][0]["convergence_status"],
            "已收敛待收缩基线",
        )
        self.assertIn("已收敛待收缩基线", md_text)


class LiveRepoGateTest(unittest.TestCase):
    @classmethod
    def setUpClass(cls) -> None:
        cls.files_scanned, cls.findings, cls.elapsed = gate.scan_directory(
            JAVA_ROOT, REPO_ROOT
        )
        cls.baseline = gate.load_baseline(BASELINE_PATH)
        cls.report = gate.evaluate_gate(cls.findings, cls.baseline)

    def test_scan_completes_within_three_seconds(self) -> None:
        self.assertGreater(self.files_scanned, 1000)
        self.assertLessEqual(self.elapsed, 3.0)

    def test_live_repo_exact_five_oom_targets(self) -> None:
        oom = [f for f in self.findings if f.defect_class == gate.DEFECT_P0_OOM]
        self.assertEqual(len(oom), 5)
        actual_keys = {(f.relative_path, f.method_name) for f in oom}
        expected_keys = {
            (
                "server-source/src/main/java/org/jfzr/expansion/l021/RoomReconnectSnapshot.java",
                "decodePatternBuffHashes",
            ),
            (
                "server-source/src/main/java/org/jfzr/pvp/PvpMatchViews.java",
                "readTypedArray",
            ),
            (
                "server-source/src/main/java/org/jfzr/pvp/arena/PvpWirePayloads.java",
                "decodeScoreBoardReply",
            ),
            (
                "server-source/src/main/java/org/jfzr/pvp/arena/PvpWirePayloads.java",
                "readRankArray",
            ),
            (
                "server-source/src/main/java/org/jfzr/pvp/arena/PvpWirePayloads.java",
                "readRecordMap",
            ),
        }
        self.assertEqual(actual_keys, expected_keys)
        by_method = {(f.relative_path, f.method_name): f for f in oom}
        reconnect = by_method[
            (
                "server-source/src/main/java/org/jfzr/expansion/l021/RoomReconnectSnapshot.java",
                "decodePatternBuffHashes",
            )
        ]
        self.assertEqual(reconnect.repro_hex, "F3 AD 3C 39 FF FF FF 7F")

    def test_live_repo_hits_four_highlighted_bounds_files_and_skips_hardened_read_int_at(
        self,
    ) -> None:
        bounds = [f for f in self.findings if f.defect_class == gate.DEFECT_P0_BOUNDS]
        keys = {(f.relative_path, f.method_name) for f in bounds}
        expected_core = {
            ("server-source/src/main/java/org/jfzr/feature/P12WireDecoders.java", "readU16"),
            ("server-source/src/main/java/org/jfzr/pvp/RankingPersistenceService.java", "readIntAt"),
            ("server-source/src/main/java/org/jfzr/pvp/RankingPersistenceService.java", "readU16At"),
            ("server-source/src/main/java/org/jfzr/pvp/GuildExpeditionService.java", "readLeInt"),
            ("server-source/src/main/java/org/jfzr/expansion/l010/L010EventWireCodec.java", "readU16"),
            ("server-source/src/main/java/org/jfzr/expansion/l010/L010EventWireCodec.java", "readIntAt"),
        }
        self.assertTrue(expected_core.issubset(keys))
        self.assertNotIn(
            ("server-source/src/main/java/org/jfzr/feature/P12WireDecoders.java", "readIntAt"),
            keys,
        )

    def test_live_repo_passes_incremental_baseline_gate(self) -> None:
        self.assertEqual(self.report["gate_status"], "PASS")
        self.assertEqual(self.report["summary"]["new_p0_defects"], 0)
        self.assertEqual(self.report["summary"]["converged_for_baseline_shrink"], 0)


if __name__ == "__main__":
    unittest.main()
