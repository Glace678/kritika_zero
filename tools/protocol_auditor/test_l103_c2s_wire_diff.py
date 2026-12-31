# 【模块职责】验证 l103_c2s_wire_diff.py 的 hash16 公式、合成漂移召回、Both 零误报与全仓扫描门禁。
# 【上游入口与下游输出】通过 unittest 驱动 l103_c2s_wire_diff 模块，校验合成夹具与真实仓库资源表。
# 【线程模型与不变量】所有合成测试在 TemporaryDirectory 内隔离执行，严禁写入或修改任何仓库存量文件。
# 【安全修改指南（供人类与轻量 AI 阅读）】执行 python3 -m unittest tools/protocol_auditor/test_l103_c2s_wire_diff.py 验证全部用例。

from __future__ import annotations

import json
import struct
import sys
import tempfile
import unittest
from pathlib import Path

AUDITOR_DIR = Path(__file__).resolve().parent
if str(AUDITOR_DIR) not in sys.path:
    sys.path.insert(0, str(AUDITOR_DIR))

import l103_c2s_wire_diff as auditor  # noqa: E402


def _write_synthetic_drift_fixture(root: Path) -> tuple[Path, Path, Path]:
    """Create isolated opcodes.csv, p12_wire_schemas.tsv, and Java service with synthetic drifts."""
    ok_name = "Apple::Protocol::ToServer::ShopSystem::SellItems"
    both_name = "Apple::Protocol::Both::BuffSystem::AddBuff"
    non_coll_name = "Apple::Protocol::ToServer::RankSystem::GetWorldBossResult"
    coll_a = "Apple::Protocol::ToServer::CashExchangeSystem::RequestBuyGoldInfo"
    coll_b = "Apple::Protocol::ToServer::ItemTransformSystem::ReforgeDice"

    ok_op = auditor.opcode_hash16(ok_name)
    both_op = auditor.opcode_hash16(both_name)
    non_coll_true = auditor.opcode_hash16(non_coll_name)
    coll_true = auditor.opcode_hash16(coll_b)

    csv_path = root / "opcodes.csv"
    csv_path.write_text(
        "\n".join([
            "# synthetic opcodes",
            f"0x{ok_op:04X},{ok_name},C2S,formula-verified,ok",
            f"0x{non_coll_true:04X},{non_coll_name},C2S,formula-verified,ok",
            f"0x{coll_true:04X},{coll_a},C2S,formula-verified,ok",
            f"0x{coll_true:04X},{coll_b},C2S,formula-verified,ok",
        ]) + "\n",
        encoding="utf-8",
    )
    tsv_path = root / "p12_wire_schemas.tsv"
    tsv_path.write_text(
        "\n".join([
            "# c2s_op\ts2c_op\twave\tsystem\tc2s_msg\ts2c_msg\troute_mode",
            f"{ok_op}\t0\t1\tShopSystem\tSellItems\tNONE\tstateful_ack",
            f"{both_op}\t{both_op}\t1\tBuffSystem\tAddBuff\tAddBuff\treply",
            f"{coll_true}\t0\t2\tCashExchangeSystem\tRequestBuyGoldInfo\tNONE\treply",
            f"{coll_true + 1}\t0\t2\tItemTransformSystem\tReforgeDice\tNONE\treply",
            f"{non_coll_true ^ 0x1234}\t0\t3\tRankSystem\tGetWorldBossResult\tNONE\treply",
        ]) + "\n",
        encoding="utf-8",
    )
    java_dir = root / "java" / "feature"
    java_dir.mkdir(parents=True)
    (java_dir / "FakeService.java").write_text(
        f"public class FakeService {{\n"
        f"  public static final int OP_REFORGE_DICE = 0x{coll_true + 1:04X};\n"
        f"  void route(int op) {{ switch (op) {{ case OP_REFORGE_DICE: break; }} }}\n"
        f"}}\n",
        encoding="utf-8",
    )
    return csv_path, tsv_path, root / "java"


class TestL103C2SWireDiff(unittest.TestCase):
    def test_hash16_formula_known_vectors(self) -> None:
        self.assertEqual(
            auditor.opcode_hash16("Apple::Protocol::ToServer::ItemTransformSystem::ReforgeDice"),
            0xC843,
        )
        self.assertEqual(
            auditor.opcode_hash16("Apple::Protocol::ToServer::ActionSystem::SetSkillInfiniteMode"),
            0x729D,
        )
        self.assertEqual(
            auditor.opcode_hash16("Apple::Protocol::Both::ActionSystem::TempResponse"),
            0x5847,
        )

    def test_minimal_replay_frame_layout(self) -> None:
        frame = auditor.build_minimal_replay_frame(0xC843)
        raw = bytes.fromhex(frame["frame_bytes_hex"])
        self.assertEqual(len(raw), 6)
        total_len, stream_hash, opcode = struct.unpack("<HHH", raw)
        self.assertEqual(total_len, 6)
        self.assertEqual(stream_hash, 0x55E0)
        self.assertEqual(opcode, 0xC843)
        self.assertEqual(frame["opcode_le_hex"], "43c8")
        self.assertEqual(frame["packet_tail_hex"], "43c8")

    def test_synthetic_drift_recall_and_both_zero_false_positive(self) -> None:
        with tempfile.TemporaryDirectory() as tmp:
            root = Path(tmp)
            csv_path, tsv_path, java_root = _write_synthetic_drift_fixture(root)
            out_dir = root / "out"
            rc = auditor.main([
                "--opcodes-csv", str(csv_path),
                "--wire-schemas-tsv", str(tsv_path),
                "--java-root", str(java_root),
                "--out-dir", str(out_dir),
            ])
            self.assertEqual(rc, auditor.EXIT_P0_DRIFT)
            report = json.loads((out_dir / "l103_c2s_wire_diff_report.json").read_text(encoding="utf-8"))
            tsv_s = report["p12_wire_schemas"]
            self.assertEqual(report["opcodes_csv"]["mismatch_count"], 0)
            self.assertEqual(tsv_s["exact_toserver_count"], 2)
            self.assertEqual(tsv_s["whitelisted_both_count"], 1)
            self.assertEqual(tsv_s["drift_count"], 2)
            self.assertEqual(tsv_s["collision_avoidance_count"], 1)
            self.assertEqual(tsv_s["non_collision_drift_count"], 1)
            by_msg = {d["c2s_msg"]: d for d in tsv_s["drifts"]}
            self.assertEqual(by_msg["ReforgeDice"]["drift_category"], "COLLISION_AVOIDANCE_RENUMBER")
            self.assertEqual(by_msg["GetWorldBossResult"]["drift_category"], "NON_COLLISION_DRIFT")
            kinds = {b["kind"] for b in by_msg["ReforgeDice"]["java_bindings"]}
            self.assertIn("constant_def", kinds)
            self.assertIn("route_ref", kinds)
            self.assertTrue((out_dir / "l103_c2s_wire_diff_report.md").exists())

    def test_synthetic_clean_passes_with_zero_exit_code(self) -> None:
        with tempfile.TemporaryDirectory() as tmp:
            root = Path(tmp)
            ok_name = "Apple::Protocol::ToServer::QuestSystem::Accept"
            both_name = "Apple::Protocol::Both::ActionSystem::TempResponse"
            ok_op = auditor.opcode_hash16(ok_name)
            both_op = auditor.opcode_hash16(both_name)
            csv_path = root / "opcodes.csv"
            csv_path.write_text(f"0x{ok_op:04X},{ok_name},C2S,formula-verified,ok\n", encoding="utf-8")
            tsv_path = root / "p12_wire_schemas.tsv"
            tsv_path.write_text(
                f"{ok_op}\t0\t1\tQuestSystem\tAccept\tNONE\treply\n"
                f"{both_op}\t{both_op}\t1\tActionSystem\tTempResponse\tTempResponse\treply\n",
                encoding="utf-8",
            )
            out_dir = root / "out"
            rc = auditor.main([
                "--opcodes-csv", str(csv_path),
                "--wire-schemas-tsv", str(tsv_path),
                "--java-root", str(root / "empty_java"),
                "--out-dir", str(out_dir),
            ])
            self.assertEqual(rc, auditor.EXIT_OK)

    def test_synthetic_opcodes_csv_drift_triggers_gate(self) -> None:
        with tempfile.TemporaryDirectory() as tmp:
            root = Path(tmp)
            name = "Apple::Protocol::ToServer::QuestSystem::GiveUp"
            true_op = auditor.opcode_hash16(name)
            csv_path = root / "opcodes.csv"
            csv_path.write_text(f"0x{true_op ^ 1:04X},{name},C2S,formula-verified,bad\n", encoding="utf-8")
            tsv_path = root / "p12_wire_schemas.tsv"
            tsv_path.write_text(f"{true_op}\t0\t1\tQuestSystem\tGiveUp\tNONE\treply\n", encoding="utf-8")
            report = auditor.run_audit(csv_path, tsv_path, root / "no_java")
            self.assertTrue(report["gate_failed"])
            self.assertEqual(report["opcodes_csv"]["mismatch_count"], 1)
            self.assertIn("P0 Formula Drifts (`opcodes.csv`)", auditor.render_markdown_report(report))

    def test_full_repo_scan_detects_exact_22_drifts_and_7_both(self) -> None:
        repo = auditor.default_repo_root()
        report = auditor.run_audit(
            repo / "server-source/src/main/resources/opcodes.csv",
            repo / "server-source/src/main/resources/p12_wire_schemas.tsv",
            repo / "server-source/src/main/java/org/jfzr",
        )
        self.assertLessEqual(report["elapsed_seconds"], 10.0)
        self.assertTrue(report["gate_failed"])
        csv_s = report["opcodes_csv"]
        self.assertEqual((csv_s["total_rows"], csv_s["c2s_count"], csv_s["s2c_count"], csv_s["mismatch_count"]), (1614, 703, 911, 0))
        tsv_s = report["p12_wire_schemas"]
        self.assertEqual(
            (tsv_s["total_routes"], tsv_s["whitelisted_both_count"], tsv_s["drift_count"], tsv_s["collision_avoidance_count"], tsv_s["non_collision_drift_count"]),
            (482, 7, 22, 4, 18),
        )
        reforge = {d["c2s_msg"]: d for d in tsv_s["drifts"]}["ReforgeDice"]
        self.assertEqual(reforge["formula_opcode_hex"], "0xC843")
        self.assertEqual(reforge["tsv_opcode_hex"], "0xC844")
        self.assertEqual(reforge["drift_category"], "COLLISION_AVOIDANCE_RENUMBER")
        self.assertEqual(reforge["minimal_replay_frame"]["frame_bytes_hex"], "0600e05543c8")
        java_files = {b["file"] for b in reforge["java_bindings"]}
        self.assertIn("feature/P12InventoryTransformService.java", java_files)
        self.assertIn("feature/ReforgeDiceService.java", java_files)


if __name__ == "__main__":
    unittest.main()
