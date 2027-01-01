#!/usr/bin/env python3
# 【模块职责】L110 SQLite 事务原子性审计器回归测试套件，校验 15 正样本 100% 检出、>=20 负样本误报率 <=5% 及全仓基线。
# 【上游入口与下游输出】由 unittest discover 调用；扫描 l110_fixtures 靶场与 kritika_zero 主仓，验证 JSON/Markdown 与退出码。
# 【线程模型与不变量】只读扫描源码，临时报告写入 tempfile 目录并自动清理；零第三方依赖。
# 【安全修改指南（供人类与轻量 AI 阅读）】新增反模式或原语时补充对应正/负样本并保持 100% 检出率与 <=5% 误报率。

from __future__ import annotations

import json
import sys
import tempfile
import unittest
from pathlib import Path

AUDITOR_DIR = Path(__file__).resolve().parent
REPO_ROOT = AUDITOR_DIR.parent.parent
FIXTURES_DIR = AUDITOR_DIR / "l110_fixtures"

if str(AUDITOR_DIR) not in sys.path:
    sys.path.insert(0, str(AUDITOR_DIR))

import l110_tx_atomicity_audit_pr1469 as auditor  # noqa: E402


POSITIVE_EXPECTATIONS: dict[str, str] = {
    # 类别 1：脱离事务保护的跨连接/自动提交多语句 TOCTOU
    "L110Pos01ToctouAutocommitGold.java": auditor.RULE_TOCTOU,
    "L110Pos02ToctouCrossConnItem.java": auditor.RULE_TOCTOU,
    "L110Pos03ToctouDeleteInsertMail.java": auditor.RULE_TOCTOU,
    # 类别 2：跨独立事务拆单写
    "L110Pos04SplitTxGoldAndItem.java": auditor.RULE_SPLIT_TX,
    "L110Pos05SplitTxAuctionSettle.java": auditor.RULE_SPLIT_TX,
    "L110Pos06SplitTxEconomyWrite.java": auditor.RULE_SPLIT_TX,
    # 类别 3：手工事务缺失 rollback、提前 return 或连接未 close
    "L110Pos07ManualTxMissingRollback.java": auditor.RULE_MANUAL_LEAK,
    "L110Pos08ManualTxEarlyReturn.java": auditor.RULE_MANUAL_LEAK,
    "L110Pos09ManualTxUnclosedConn.java": auditor.RULE_MANUAL_LEAK,
    # 类别 4：setAutoCommit(false) / BEGIN DEFERRED 写升级
    "L110Pos10DeferredSetAutoCommitWrite.java": auditor.RULE_DEFERRED_UPGRADE,
    "L110Pos11DeferredBeginSqlWrite.java": auditor.RULE_DEFERRED_UPGRADE,
    "L110Pos12DeferredCrossMethodWrite.java": auditor.RULE_DEFERRED_UPGRADE,
    # 类别 5：跨方法多表写入顺序倒置 (A->B 与 B->A)
    "L110Pos13LockOrderAuctionPair.java": auditor.RULE_LOCK_INVERSION,
    "L110Pos14LockOrderTradePair.java": auditor.RULE_LOCK_INVERSION,
    "L110Pos15LockOrderMailEscrowPair.java": auditor.RULE_LOCK_INVERSION,
}

NEGATIVE_FIXTURES: tuple[str, ...] = (
    "L110Neg01SingleStmtGuardedCash.java",
    "L110Neg02SingleStmtGuardedGold.java",
    "L110Neg03SingleStmtDelete.java",
    "L110Neg04SingleStmtInsertIgnore.java",
    "L110Neg05SingleStmtUpsert.java",
    "L110Neg06SqliteTxWithTransaction.java",
    "L110Neg07WriteTxnTryWithResources.java",
    "L110Neg08WriteTxnFqnFiveSecondWait.java",
    "L110Neg09EconomyTransactionWrite.java",
    "L110Neg10EconomyTransactionBegin.java",
    "L110Neg11TradeModelsRunImmediate.java",
    "L110Neg12TwoHopProtectedHelper.java",
    "L110Neg13BatchEngineSubmit.java",
    "L110Neg14BatchEngineWrite.java",
    "L110Neg15ManualBeginImmediateWithRollback.java",
    "L110Neg16ReadOnlySelectOnly.java",
    "L110Neg17ReadOnlyDeferredSnapshot.java",
    "L110Neg18ConsistentLockOrder.java",
    "L110Neg19CatchBlockAuditAfterTx.java",
    "L110Neg20ReadLeaseCheckPattern.java",
)


def scan_single_fixture(filename: str) -> dict:
    """将单个靶场样本隔离扫描，避免不同样本间的跨文件写序干扰。"""
    src_file = FIXTURES_DIR / filename
    if not src_file.is_file():
        raise FileNotFoundError(f"缺少靶场样本文件: {src_file}")
    with tempfile.TemporaryDirectory(prefix="l110_case_") as tmp:
        tmp_dir = Path(tmp)
        target = tmp_dir / filename
        target.write_text(src_file.read_text(encoding="utf-8"), encoding="utf-8")
        return auditor.run_audit(tmp_dir, scan_dir=tmp_dir)


class TestL110TxAtomicityAudit(unittest.TestCase):
    def test_15_positive_fixtures_100_percent_recall(self) -> None:
        self.assertEqual(len(POSITIVE_EXPECTATIONS), 15)
        detected = 0
        misses: list[str] = []

        for filename, expected_rule in POSITIVE_EXPECTATIONS.items():
            report = scan_single_fixture(filename)
            matched_rules = {f["rule_id"] for f in report["findings"]}
            if expected_rule in matched_rules:
                detected += 1
            else:
                misses.append(f"{filename}: 期望 {expected_rule}, 实际 {sorted(matched_rules)}")

        recall = detected / len(POSITIVE_EXPECTATIONS)
        self.assertEqual(
            detected,
            15,
            f"正样本检出率必须为 100% (15/15)，当前 {detected}/15 ({recall:.1%})，漏报: {misses}",
        )

    def test_20_negative_fixtures_false_positive_rate_le_5_percent(self) -> None:
        self.assertGreaterEqual(len(NEGATIVE_FIXTURES), 20)
        false_positives: list[str] = []

        for filename in NEGATIVE_FIXTURES:
            report = scan_single_fixture(filename)
            if report["findings"]:
                rules = [(f["rule_id"], f["method_name"]) for f in report["findings"]]
                false_positives.append(f"{filename}: {rules}")

        fp_rate = len(false_positives) / len(NEGATIVE_FIXTURES)
        self.assertLessEqual(
            fp_rate,
            0.05,
            f"负样本误报率必须 <= 5%，当前 {len(false_positives)}/{len(NEGATIVE_FIXTURES)} "
            f"({fp_rate:.1%})，误报明细: {false_positives}",
        )

    def test_real_repository_scan_baseline_and_performance(self) -> None:
        report = auditor.run_audit(REPO_ROOT)
        meta = report["metadata"]
        findings = report["findings"]

        self.assertGreaterEqual(meta["scanned_files_count"], 506)
        self.assertLessEqual(
            meta["elapsed_seconds"],
            10.0,
            f"全仓扫描耗时 {meta['elapsed_seconds']}s 超过 10 秒性能边界",
        )

        # 确认核心事务与租约原语均被识别
        prims = meta["primitives_detected"]
        for expected_prim in (
            "SqliteTx.withTransaction",
            "WriteTxn",
            "EconomyTransaction.write",
            "TradeModels.runImmediate",
            "SqliteWriteBatchEngine",
            "setAutoCommit(false)",
            "BEGIN_IMMEDIATE",
            "TransactionRollback",
            "DatabaseLease",
            "ReadLeaseCheck",
        ):
            self.assertGreater(
                prims.get(expected_prim, 0),
                0,
                f"未识别仓库事务/租约原语: {expected_prim}",
            )

        def hits_for(symbol: str) -> list[dict]:
            out = []
            for f in findings:
                if f"{f['class_name']}.{f['method_name']}" == symbol:
                    out.append(f)
                elif f.get("peer"):
                    p = f["peer"]
                    if f"{p['class_name']}.{p['method_name']}" == symbol:
                        out.append(f)
            return out

        # 核验必须检出的仓库基线项
        self.assertTrue(
            any(h["rule_id"] == auditor.RULE_TOCTOU for h in hits_for("InventoryDao.put")),
            "基线漏报: InventoryDao.put",
        )
        self.assertTrue(
            any(h["rule_id"] == auditor.RULE_MANUAL_LEAK for h in hits_for("BackpackSender.sendAll")),
            "基线漏报: BackpackSender.sendAll",
        )
        self.assertTrue(
            any(
                h["rule_id"] == auditor.RULE_MANUAL_LEAK
                for h in hits_for("EquipmentLoadoutSnapshot.snapshot")
            ),
            "基线漏报: EquipmentLoadoutSnapshot.snapshot",
        )
        self.assertTrue(
            any(
                h["rule_id"] == auditor.RULE_DEFERRED_UPGRADE
                for h in hits_for("RelationBuilder.buildDerived")
            ),
            "基线漏报: RelationBuilder.buildDerived",
        )
        self.assertTrue(
            any(
                h["rule_id"] == auditor.RULE_LOCK_INVERSION
                for h in hits_for("Phase9Auction.executeBid")
            ),
            "基线漏报: Phase9Auction.executeBid",
        )
        self.assertTrue(
            any(
                h["rule_id"] == auditor.RULE_LOCK_INVERSION
                for h in hits_for("Phase9Auction.executeBuyout")
            ),
            "基线漏报: Phase9Auction.executeBuyout",
        )

        # 核验真实单语句原子守卫负样本被正确放行
        self.assertEqual(
            hits_for("CharacterWalletStore.deductCash"),
            [],
            "真实单语句原子守卫负样本 CharacterWalletStore.deductCash 不应误报",
        )

        # 核验 Astra 红线文件均标注 redline=True
        redline_findings = [f for f in findings if f["redline"]]
        self.assertGreater(len(redline_findings), 0, "应存在标注 redline=true 的红线观测项")
        for f in findings:
            fname = Path(f["file"]).name
            if fname in ("Database.java", "MailService.java", "ContractStore.java") or (
                "/data/" in f["file"] and fname.endswith("Migration.java")
            ):
                self.assertTrue(f["redline"], f"红线文件未标记 redline=true: {f['file']}")

    def test_cli_reports_and_fail_on_gate(self) -> None:
        with tempfile.TemporaryDirectory(prefix="l110_cli_") as tmp:
            tmp_dir = Path(tmp)
            pos_dir = tmp_dir / "pos"
            neg_dir = tmp_dir / "neg"
            pos_dir.mkdir()
            neg_dir.mkdir()
            (pos_dir / "L110Pos01ToctouAutocommitGold.java").write_text(
                (FIXTURES_DIR / "L110Pos01ToctouAutocommitGold.java").read_text(encoding="utf-8"),
                encoding="utf-8",
            )
            (neg_dir / "L110Neg01SingleStmtGuardedCash.java").write_text(
                (FIXTURES_DIR / "L110Neg01SingleStmtGuardedCash.java").read_text(encoding="utf-8"),
                encoding="utf-8",
            )

            json_out = tmp_dir / "tx_atomicity_report.json"
            md_out = tmp_dir / "tx_atomicity_report.md"

            # 默认 --fail-on NONE 返回 0
            rc_none = auditor.main([
                "--repo",
                str(pos_dir),
                "--scan-dir",
                str(pos_dir),
                "--json-out",
                str(json_out),
                "--md-out",
                str(md_out),
            ])
            self.assertEqual(rc_none, 0)
            self.assertTrue(json_out.is_file())
            self.assertTrue(md_out.is_file())
            payload = json.loads(json_out.read_text(encoding="utf-8"))
            self.assertEqual(payload["summary"]["by_severity"]["CRITICAL"], 1)
            md_text = md_out.read_text(encoding="utf-8")
            self.assertIn("资产域风险等级表", md_text)
            self.assertIn("L110-TOCTOU-UNPROTECTED", md_text)

            # 正样本开启 --fail-on CRITICAL 应返回非零门禁码 2
            rc_fail = auditor.main([
                "--repo",
                str(pos_dir),
                "--scan-dir",
                str(pos_dir),
                "--fail-on",
                "CRITICAL",
            ])
            self.assertEqual(rc_fail, 2)

            # 安全负样本开启 --fail-on LOW 应返回 0
            rc_pass = auditor.main([
                "--repo",
                str(neg_dir),
                "--scan-dir",
                str(neg_dir),
                "--fail-on",
                "LOW",
            ])
            self.assertEqual(rc_pass, 0)

    def test_single_stmt_upsert_zero_false_positives_and_edge_cases(self) -> None:
        # 1. L110Neg05SingleStmtUpsert 必须为 0 告警，且 20 个合成负样本误报率为 0%
        neg05_report = scan_single_fixture("L110Neg05SingleStmtUpsert.java")
        self.assertEqual(neg05_report["findings"], [])
        for filename in NEGATIVE_FIXTURES:
            rep = scan_single_fixture(filename)
            self.assertEqual(
                rep["findings"],
                [],
                f"合成负样本不应存在误报: {filename} -> {rep['findings']}",
            )

        # 2. 真实仓库单语句 UPSERT 代表案例应为 0 告警
        wave_file = REPO_ROOT / "server-source/src/main/java/org/jfzr/data/dao/WaveMarketOrders.java"
        wave_report = auditor.run_audit(REPO_ROOT, scan_dir=wave_file.parent)
        wave_hits = [
            f
            for f in wave_report["findings"]
            if f["class_name"] == "WaveMarketOrders" and f["method_name"] == "upsertTradeEscrow"
        ]
        self.assertEqual(wave_hits, [], f"WaveMarketOrders.upsertTradeEscrow 不应误报: {wave_hits}")

        progress_hits = [
            f
            for f in wave_report["findings"]
            if f["class_name"] == "CharacterProgressDao" and f["method_name"] == "upsert"
        ]
        self.assertEqual(progress_hits, [], f"CharacterProgressDao.upsert 不应误报: {progress_hits}")

        # 3. 确认真实多语句写入与提前 return 仍 100% 检出
        inv_hits = [
            f
            for f in wave_report["findings"]
            if f["class_name"] == "InventoryDao"
            and f["method_name"] == "put"
            and f["rule_id"] == auditor.RULE_TOCTOU
        ]
        self.assertGreaterEqual(len(inv_hits), 1, "InventoryDao.put 多语句写入必须继续检出")
        equip_hits = [
            f
            for f in wave_report["findings"]
            if f["class_name"] == "EquipmentLoadoutSnapshot"
            and f["method_name"] == "snapshot"
            and f["rule_id"] == auditor.RULE_MANUAL_LEAK
        ]
        self.assertGreaterEqual(len(equip_hits), 1, "EquipmentLoadoutSnapshot.snapshot 必须继续检出")

        # 4. 边界：跨行 DO\n  UPDATE 仍计为 1 条守卫写
        tables_ml, w_ml, r_ml, _, guarded_ml = auditor.analyze_sql_in_slice(
            'conn.prepareStatement("""INSERT INTO auction_fee_ledger(id, fee) VALUES(?, ?) '
            'ON CONFLICT(id)\n  DO\n  UPDATE SET fee = excluded.fee""");'
        )
        self.assertEqual(tables_ml, ["auction_fee_ledger"])
        self.assertEqual(w_ml, 1)
        self.assertEqual(r_ml, 0)
        self.assertTrue(guarded_ml)

        # 5. 边界：同 SQL 字面量分号分隔的 UPSERT + UPDATE 仍计为 2 条并告警
        tables_semi, w_semi, _, _, guarded_semi = auditor.analyze_sql_in_slice(
            'st.execute("INSERT INTO auction_fee_ledger(id, fee) VALUES(1, 2) '
            'ON CONFLICT(id) DO UPDATE SET fee=2; UPDATE game_character SET gold=gold-2 WHERE id=1");'
        )
        self.assertEqual(w_semi, 2)
        self.assertEqual(tables_semi, ["auction_fee_ledger", "game_character"])
        self.assertFalse(guarded_semi)

        # 6. 边界：同方法两次独立 prepareStatement（UPSERT + UPDATE）仍触发 TOCTOU
        two_stmt_java = """
package org.jfzr.l110.fixtures;
import java.sql.Connection;
import java.sql.PreparedStatement;
import org.jfzr.data.Database;
public final class UpsertPlusUpdateEdge {
  public void upsertThenUpdate(Database db, long id, long fee) throws Exception {
    try (Connection conn = db.open();
        PreparedStatement ps1 = conn.prepareStatement(
            "INSERT INTO auction_fee_ledger(listing_id, fee_amount) VALUES(?, ?) "
                + "ON CONFLICT(listing_id) DO UPDATE SET fee_amount = excluded.fee_amount");
        PreparedStatement ps2 = conn.prepareStatement(
            "UPDATE game_character SET gold = gold - ? WHERE id = ?")) {
      ps1.executeUpdate();
      ps2.executeUpdate();
    }
  }
}
"""
        with tempfile.TemporaryDirectory(prefix="l110_upsert_edge_") as tmp:
            tmp_dir = Path(tmp)
            (tmp_dir / "UpsertPlusUpdateEdge.java").write_text(two_stmt_java, encoding="utf-8")
            edge_report = auditor.run_audit(tmp_dir, scan_dir=tmp_dir)
            edge_rules = {f["rule_id"] for f in edge_report["findings"]}
            self.assertIn(auditor.RULE_TOCTOU, edge_rules)


if __name__ == "__main__":
    unittest.main()
