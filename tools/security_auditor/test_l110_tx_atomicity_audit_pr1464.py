# 【模块职责】验证 L110 跨方法多表写序审计器的 P5 正负样本检出率、全仓精确行号与基线棘轮退出码。
# 【上游入口与下游输出】通过 python3 -m unittest discover -s tools/security_auditor -p "test_l110_*.py" 运行。
# 【线程模型与不变量】所有测试在临时目录隔离执行，严禁修改 server-source 或存量源码。
# 【安全修改指南】新增反模式检测规则时须同步补充正样本与同序负样本测试，保持负样本误报率为 0%。

#!/usr/bin/env python3
"""Unit tests for L110 lock-order graph builder, cycle detector, and baseline ratchet."""

from __future__ import annotations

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

    def test_full_repo_detects_key_inversions_with_exact_lines(self) -> None:
        report = audit.build_report(SERVER_JAVA_DIR, display_root=REPO_ROOT, max_depth=2)
        by_pair = {tuple(item["pair"]): item for item in report["inversions"]}

        self.assertIn(("auction_bids", "auction_listings"), by_pair)
        auction = by_pair[("auction_bids", "auction_listings")]
        self.assertEqual(auction["forward"][0]["file"], "server-source/src/main/java/org/jfzr/feature/Phase9Auction.java")
        self.assertEqual(auction["forward"][0]["from_line"], 261)
        self.assertEqual(auction["forward"][0]["to_line"], 267)
        self.assertEqual(auction["backward"][0]["from_line"], 350)
        self.assertEqual(auction["backward"][0]["to_line"], 361)

        self.assertIn(("account", "character_cash_storage"), by_pair)
        cash = by_pair[("account", "character_cash_storage")]
        self.assertEqual(cash["forward"][0]["file"], "server-source/src/main/java/org/jfzr/feature/FeatureLedger.java")
        self.assertEqual(cash["forward"][0]["from_line"], 195)
        self.assertEqual(cash["backward"][0]["file"], "server-source/src/main/java/org/jfzr/feature/CashShopStore.java")
        self.assertEqual(cash["backward"][0]["from_line"], 139)
        self.assertEqual(cash["backward"][0]["to_line"], 153)

        self.assertIn(("character_item_enchants", "economy_escrow_enchants"), by_pair)
        escrow = by_pair[("character_item_enchants", "economy_escrow_enchants")]
        escrow_bwd_files = {ev["file"]: ev for ev in escrow["backward"]}
        self.assertIn("server-source/src/main/java/org/jfzr/economy/EscrowMetadataSnapshot.java", escrow_bwd_files)
        snap = escrow_bwd_files["server-source/src/main/java/org/jfzr/economy/EscrowMetadataSnapshot.java"]
        self.assertEqual(snap["from_line"], 128)
        self.assertEqual(snap["to_line"], 138)

        md = audit.render_markdown(report)
        self.assertIn(audit.MITIGATION_NOTE, md)
        self.assertIn("auction_bids <-> auction_listings", md)

    def test_baseline_ratchet_passes_current_and_blocks_new_inversion(self) -> None:
        self.assertTrue(BASELINE_PATH.is_file(), "Baseline JSON must exist")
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
            self.assertNotEqual(rc_fail, 0)


if __name__ == "__main__":
    unittest.main()
