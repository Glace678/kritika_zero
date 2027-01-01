# 【模块职责】验证 L110 跨方法多表写序审计器的 P5 正负样本检出率、全仓精确行号与基线棘轮退出码。
# 【上游入口与下游输出】通过 python3 -m unittest discover -s tools/security_auditor -p "test_l110_*.py" 运行。
# 【线程模型与不变量】所有测试在临时目录隔离执行，严禁修改 server-source 或存量源码。
# 【安全修改指南】新增反模式检测规则时须同步补充正样本与同序负样本测试，保持负样本误报率为 0%。

#!/usr/bin/env python3
"""Unit tests for L110 lock-order graph builder, cycle detector, and baseline ratchet."""

from __future__ import annotations

import json
from pathlib import Path
import shutil
import sys
import tempfile
import unittest

AUDITOR_DIR = Path(__file__).resolve().parent
REPO_ROOT = AUDITOR_DIR.parents[1]
if str(AUDITOR_DIR) not in sys.path:
    sys.path.insert(0, str(AUDITOR_DIR))

import l110_tx_atomicity_audit_pr1464 as audit  # noqa: E402

FIXTURES_DIR = AUDITOR_DIR / "l110_fixtures"
BASELINE_PATH = AUDITOR_DIR / "l110_lock_order_baseline.json"
SERVER_JAVA_DIR = REPO_ROOT / "server-source/src/main/java"


def scan_single_fixture(filename: str) -> dict:
    with tempfile.TemporaryDirectory() as tmp:
        tmp_dir = Path(tmp)
        shutil.copy2(FIXTURES_DIR / filename, tmp_dir / filename)
        return audit.build_report(tmp_dir, display_root=tmp_dir, max_depth=2)


class TestL110LockOrderAudit(unittest.TestCase):
    def test_p5_positive_1_direct_reverse_pair(self) -> None:
        report = scan_single_fixture("P5DirectReversePairFixture.java")
        pairs = {tuple(item["pair"]) for item in report["inversions"]}
        self.assertIn(("p5_ledger", "p5_wallet"), pairs)
        self.assertEqual(report["summary"]["inversion_count"], 1)

    def test_p5_positive_2_helper_indirect_reverse_pair(self) -> None:
        report = scan_single_fixture("P5HelperIndirectReverseFixture.java")
        pairs = {tuple(item["pair"]) for item in report["inversions"]}
        self.assertIn(("p5_account", "p5_cash_storage"), pairs)
        self.assertEqual(report["summary"]["inversion_count"], 1)

    def test_p5_positive_3_three_table_directed_cycle(self) -> None:
        report = scan_single_fixture("P5ThreeTableCycleFixture.java")
        self.assertEqual(report["summary"]["inversion_count"], 0)
        cycles = [tuple(cyc) for cyc in report["cycles_3plus"]]
        self.assertIn(("p5_alpha", "p5_beta", "p5_gamma"), cycles)

    def test_p5_negative_consistent_order_and_noise_filtering(self) -> None:
        report = scan_single_fixture("P5ConsistentOrderNegativeFixture.java")
        self.assertEqual(report["summary"]["inversion_count"], 0)
        self.assertEqual(report["summary"]["cycles_3plus_count"], 0)
        graph = audit.build_write_order_graph(FIXTURES_DIR, display_root=FIXTURES_DIR, max_depth=2)
        tables = set(graph["tables"])
        for noise in ("set", "values", "did", "cache", "failed"):
            self.assertNotIn(noise, tables)

    @staticmethod
    def _find_edge_by_symbol(edges: list[dict], cls_name: str, method_name: str) -> dict | None:
        return next(
            (ev for ev in edges if ev["class"] == cls_name and ev["method"] == method_name),
            None,
        )

    def test_full_repo_detects_key_inversions_with_exact_lines(self) -> None:
        report = audit.build_report(SERVER_JAVA_DIR, display_root=REPO_ROOT, max_depth=2)
        by_pair = {tuple(item["pair"]): item for item in report["inversions"]}

        self.assertEqual(report["dual_scope"]["core_4dirs_depth1"]["inversion_count"], 48)
        self.assertEqual(report["dual_scope"]["full_repo_depth2"]["inversion_count"], 60)

        self.assertIn(("auction_bids", "auction_listings"), by_pair)
        auction = by_pair[("auction_bids", "auction_listings")]
        exec_bid = self._find_edge_by_symbol(auction["forward"], "Phase9Auction", "executeBid")
        self.assertIsNotNone(exec_bid)
        self.assertEqual(exec_bid["file"], "server-source/src/main/java/org/jfzr/feature/Phase9Auction.java")
        self.assertGreater(exec_bid["from_line"], 0)
        self.assertGreater(exec_bid["to_line"], 0)
        exec_buyout = self._find_edge_by_symbol(auction["backward"], "Phase9Auction", "executeBuyout")
        self.assertIsNotNone(exec_buyout)
        self.assertGreater(exec_buyout["from_line"], 0)
        self.assertGreater(exec_buyout["to_line"], 0)

        self.assertIn(("character_item_enchants", "economy_escrow_enchants"), by_pair)
        escrow = by_pair[("character_item_enchants", "economy_escrow_enchants")]
        snap = self._find_edge_by_symbol(escrow["backward"], "EscrowMetadataSnapshot", "captureEnchants")
        self.assertIsNotNone(snap)
        self.assertEqual(snap["file"], "server-source/src/main/java/org/jfzr/economy/EscrowMetadataSnapshot.java")
        self.assertGreater(snap["from_line"], 0)
        self.assertGreater(snap["to_line"], 0)

        for econ_pair in (
            ("character_inventory", "pending_reidentify_options"),
            ("equipment_instance_status", "pending_reidentify_options"),
        ):
            self.assertIn(econ_pair, by_pair)
            inv = by_pair[econ_pair]
            self.assertEqual(inv["risk"], "HIGH")
            self.assertEqual(inv["domain"], "economy")
            fwd = self._find_edge_by_symbol(inv["forward"], "CraftingService", "craft")
            bwd = self._find_edge_by_symbol(inv["backward"], "RepairAndOptionService", "reidentifyWithModifiers")
            self.assertIsNotNone(fwd)
            self.assertIsNotNone(bwd)
            self.assertGreater(fwd["from_line"], 0)
            self.assertGreater(bwd["from_line"], 0)

        md = audit.render_markdown(report)
        self.assertIn(audit.MITIGATION_NOTE, md)
        self.assertIn(audit.REDLINE_POLICY_NOTE, md)
        self.assertIn("auction_bids <-> auction_listings", md)
        self.assertIn("character_inventory <-> pending_reidentify_options", md)
        self.assertIn("equipment_instance_status <-> pending_reidentify_options", md)
        self.assertIn("CraftingService.craft", md)
        self.assertIn("RepairAndOptionService.reidentifyWithModifiers", md)
        self.assertIn("| `48` |", md)
        self.assertIn("| `60` |", md)

    def test_baseline_ratchet_passes_current_and_blocks_new_inversion(self) -> None:
        self.assertTrue(BASELINE_PATH.is_file(), "Baseline JSON must exist")
        baseline = json.loads(BASELINE_PATH.read_text(encoding="utf-8"))
        self.assertEqual(baseline["baseline_commit"], "c76e293b7")
        self.assertEqual(baseline["inversion_count"], 60)
        self.assertEqual(baseline["dual_scope_summary"]["core_4dirs_depth1"]["inversion_count"], 48)
        self.assertEqual(baseline["delta_from_previous"]["previous_commit"], "7762519c")
        self.assertEqual(baseline["delta_from_previous"]["added_count"], 22)
        self.assertEqual(baseline["delta_from_previous"]["resolved_count"], 5)

        rc_ok = audit.main([
            "--source-dir", str(SERVER_JAVA_DIR),
            "--display-root", str(REPO_ROOT),
            "--lock-order-baseline", str(BASELINE_PATH),
        ])
        self.assertEqual(rc_ok, 0)

        with tempfile.TemporaryDirectory() as tmp:
            tmp_dir = Path(tmp)
            shutil.copy2(FIXTURES_DIR / "P5DirectReversePairFixture.java", tmp_dir / "P5DirectReversePairFixture.java")
            rc_fail = audit.main([
                "--source-dir", str(tmp_dir),
                "--display-root", str(tmp_dir),
                "--lock-order-baseline", str(BASELINE_PATH),
            ])
            self.assertEqual(rc_fail, 1)


if __name__ == "__main__":
    unittest.main()
