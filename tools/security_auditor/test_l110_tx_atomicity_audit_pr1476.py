# 【模块职责】验证 L110 审计器第 ② 类拆单写与第 ④ 类 DEFERRED 写升级的合成正负样本与全仓扫描准确性。
# 【上游入口与下游输出】通过 python3 -m unittest discover -s tools/security_auditor -p "test_l110_*.py" -v 执行。
# 【线程模型与不变量】纯内存合成源码与只读仓库扫描，绝不修改任何业务源码或数据库文件。
# 【安全修改指南】新增规则时须同步补充对应合成正样本与负样本用例，确保检出率 100% 且负样本零误报。
from __future__ import annotations

import json
from pathlib import Path
import sys
import unittest

AUDITOR_DIR = Path(__file__).resolve().parent
REPO_ROOT = AUDITOR_DIR.parents[1]
JAVA_MAIN_ROOT = REPO_ROOT / "server-source" / "src" / "main" / "java"
if str(AUDITOR_DIR) not in sys.path:
    sys.path.insert(0, str(AUDITOR_DIR))

from l110_tx_atomicity_audit_pr1476 import (
    audit_directory,
    audit_source,
    format_json_report,
    format_markdown_report,
)


P2_DIRECT_SPLIT_JAVA = """
package org.jfzr.economy;
public class ShopSplitOrderService {
  public void purchaseWeapon(Database db, long charId, long price, String itemId) throws Exception {
    try (var conn = db.open(); var tx1 = new WriteTxn(conn)) {
      try (var ps = conn.prepareStatement("UPDATE game_character SET gold = gold - ? WHERE id = ?")) {
        ps.setLong(1, price);
        ps.setLong(2, charId);
        ps.executeUpdate();
      }
      tx1.commit();
    }
    try (var conn = db.open(); var tx2 = new WriteTxn(conn)) {
      try (var ps = conn.prepareStatement("INSERT INTO character_inventory(character_id, item_id) VALUES(?, ?)")) {
        ps.setLong(1, charId);
        ps.setString(2, itemId);
        ps.executeUpdate();
      }
      tx2.commit();
    }
  }
}
"""

P2_ONE_HOP_SPLIT_JAVA = """
package org.jfzr.economy;
public class AuctionClaimService {
  public void exchangeBundle(Database db, long charId, long cost, String itemId) throws Exception {
    deductCurrency(db, charId, cost);
    grantEquipment(db, charId, itemId);
  }
  private void deductCurrency(Database db, long charId, long cost) throws Exception {
    EconomyTransaction.write(db, conn -> {
      try (var ps = conn.prepareStatement("UPDATE game_character SET diamond = diamond - ? WHERE id = ?")) {
        ps.setLong(1, cost);
        ps.setLong(2, charId);
        ps.executeUpdate();
      }
      return null;
    });
  }
  private void grantEquipment(Database db, long charId, String itemId) throws Exception {
    TradeModels.runImmediate(db, conn -> {
      try (var ps = conn.prepareStatement("INSERT INTO character_inventory(character_id, item_id) VALUES(?, ?)")) {
        ps.setLong(1, charId);
        ps.setString(2, itemId);
        ps.executeUpdate();
      }
      return null;
    });
  }
}
"""

P2_LOOP_AUTOCOMMIT_JAVA = """
package org.jfzr.feature;
import java.util.List;
public class MilestoneRewardService {
  private FeatureDb featureDb;
  public int grantBatchSteps(List<Long> characterIds, int maxTier) {
    int granted = 0;
    for (long characterId : characterIds) {
      for (int tier = 1; tier <= maxTier; tier++) {
        if (featureDb.recordStepReward(characterId, tier)) {
          granted++;
        }
      }
    }
    return granted;
  }
}
"""

P4_RUNTIME_DEFERRED_JAVA = """
package org.jfzr.economy;
public class GuildBankService {
  public void depositGold(Database db, long guildId, long amount) throws Exception {
    try (var connection = db.open()) {
      connection.setAutoCommit(false);
      try (var query = connection.prepareStatement("SELECT gold FROM guild_bank WHERE guild_id = ?")) {
        query.setLong(1, guildId);
        query.executeQuery();
      }
      try (var upd = connection.prepareStatement("UPDATE guild_bank SET gold = gold + ? WHERE guild_id = ?")) {
        upd.setLong(1, amount);
        upd.setLong(2, guildId);
        upd.executeUpdate();
      }
      connection.commit();
    }
  }
}
"""

P4_IMPORTER_ONE_HOP_JAVA = """
package org.jfzr.data.sdb;
public class DerivedCatalogImporter {
  public void buildDerived(Database db) throws Exception {
    try (var connection = db.open()) {
      connection.setAutoCommit(false);
      applyDerivedRows(connection);
      connection.commit();
    }
  }
  private static void applyDerivedRows(Connection connection) throws Exception {
    try (var stmt = connection.createStatement()) {
      stmt.executeUpdate("UPDATE SellItem SET RowKind = 'GOODS' WHERE RowKind IS NULL");
    }
  }
}
"""

P4_RAW_BEGIN_DEFERRED_JAVA = """
package org.jfzr.feature;
public class RawBeginWriteService {
  public void saveFlag(Database db, long charId) throws Exception {
    try (var conn = db.open(); var stmt = conn.createStatement()) {
      stmt.execute("BEGIN DEFERRED");
      stmt.executeUpdate("INSERT INTO character_flags(character_id, flag) VALUES(1, 'ON')");
      stmt.execute("COMMIT");
    }
  }
}
"""

NEG_READONLY_AUTOCOMMIT_JAVA = """
package org.jfzr.data.dao;
public class ReadOnlyLoadoutSnapshot {
  public String readSnapshot(Database db, long charId) throws Exception {
    try (var connection = db.open()) {
      // Read-only WAL snapshot: no mutation follows setAutoCommit(false).
      connection.setAutoCommit(false);
      try (var ps = connection.prepareStatement("SELECT name FROM characters WHERE id = ?")) {
        ps.setLong(1, charId);
        try (var rs = ps.executeQuery()) {
          connection.commit();
          return rs.next() ? rs.getString(1) : "";
        }
      }
    }
  }
}
"""

NEG_READONLY_BEGIN_JAVA = """
package org.jfzr.data.dao;
public class ReadOnlyQuestSnapshot {
  public int countActive(Database db, long charId) throws Exception {
    try (var conn = db.open(); var stmt = conn.createStatement()) {
      stmt.execute("BEGIN");
      try (var rs = stmt.executeQuery("SELECT COUNT(*) FROM quest_active")) {
        stmt.execute("COMMIT");
        return rs.next() ? rs.getInt(1) : 0;
      }
    }
  }
}
"""

NEG_ATOMIC_IMMEDIATE_JAVA = """
package org.jfzr.economy;
public class AtomicPurchaseService {
  public void buyItem(Database db, long charId, long price, String itemId) throws Exception {
    try (var conn = db.open(); var tx = new WriteTxn(conn)) {
      try (var ps1 = conn.prepareStatement("UPDATE game_character SET gold = gold - ? WHERE id = ?")) {
        ps1.setLong(1, price);
        ps1.setLong(2, charId);
        ps1.executeUpdate();
      }
      try (var ps2 = conn.prepareStatement("INSERT INTO character_inventory(character_id, item_id) VALUES(?, ?)")) {
        ps2.setLong(1, charId);
        ps2.setString(2, itemId);
        ps2.executeUpdate();
      }
      tx.commit();
    }
  }
}
"""

NEG_PER_ENTITY_RECOVERY_JAVA = """
package org.jfzr.economy;
import java.util.List;
public class EscrowRecoveryService {
  public int recoverPendingEscrows(Database db) throws Exception {
    List<String> pendingIds = TradeModels.runImmediate(db, conn -> listPendingSessions(conn));
    int count = 0;
    for (String tradeId : pendingIds) {
      try {
        if (recoverSingleSession(db, tradeId)) {
          count++;
        }
      } catch (Exception ex) {
        log.warn("recover failed {}", tradeId, ex);
      }
    }
    return count;
  }
  private boolean recoverSingleSession(Database db, String tradeId) throws Exception {
    return TradeModels.runImmediate(db, conn -> {
      var session = loadSession(conn, tradeId);
      if ("COMMITTED".equals(session.status()) || "ROLLED_BACK".equals(session.status())) {
        return false;
      }
      return TradeSettlement.refund(conn, session);
    });
  }
}
"""

NEG_REDLINE_MIGRATION_JAVA = """
package org.jfzr.data;
public class ExampleStartupMigration {
  public static void apply(Database db) throws Exception {
    try (var connection = db.open()) {
      connection.setAutoCommit(false);
      try (var stmt = connection.createStatement()) {
        stmt.executeUpdate("INSERT OR IGNORE INTO schema_meta(key, val) VALUES('v', '1')");
      }
      connection.commit();
    }
  }
}
"""


class TestL110SyntheticSamples(unittest.TestCase):
    def test_p2_positive_direct_cross_tx_split(self) -> None:
        findings = audit_source(P2_DIRECT_SPLIT_JAVA, "org/jfzr/economy/ShopSplitOrderService.java")
        alerts = [f for f in findings if f.is_alert and f.rule_class == "P2"]
        self.assertEqual(len(alerts), 1)
        self.assertEqual(alerts[0].severity, "CRITICAL")
        self.assertEqual(alerts[0].rule_id, "L110-P2-SPLIT-TX")

    def test_p2_positive_one_hop_cross_tx_split(self) -> None:
        findings = audit_source(P2_ONE_HOP_SPLIT_JAVA, "org/jfzr/economy/AuctionClaimService.java")
        alerts = [f for f in findings if f.is_alert and f.rule_class == "P2"]
        self.assertEqual(len(alerts), 1)
        self.assertEqual(alerts[0].severity, "CRITICAL")
        self.assertEqual(alerts[0].method_name, "exchangeBundle")

    def test_p2_positive_loop_autocommit_write(self) -> None:
        findings = audit_source(P2_LOOP_AUTOCOMMIT_JAVA, "org/jfzr/feature/MilestoneRewardService.java")
        alerts = [f for f in findings if f.is_alert and f.rule_class == "P2"]
        self.assertEqual(len(alerts), 1)
        self.assertIn(alerts[0].severity, ("MEDIUM", "HIGH"))
        self.assertEqual(alerts[0].rule_id, "L110-P2-LOOP")

    def test_p4_positive_runtime_deferred_write(self) -> None:
        findings = audit_source(P4_RUNTIME_DEFERRED_JAVA, "org/jfzr/economy/GuildBankService.java")
        alerts = [f for f in findings if f.is_alert and f.rule_class == "P4"]
        self.assertEqual(len(alerts), 1)
        self.assertEqual(alerts[0].category, "runtime")
        self.assertEqual(alerts[0].severity, "HIGH")

    def test_p4_positive_importer_one_hop_deferred_write(self) -> None:
        findings = audit_source(
            P4_IMPORTER_ONE_HOP_JAVA, "org/jfzr/data/sdb/DerivedCatalogImporter.java"
        )
        alerts = [f for f in findings if f.is_alert and f.rule_class == "P4"]
        self.assertEqual(len(alerts), 1)
        self.assertEqual(alerts[0].category, "importer")
        self.assertEqual(alerts[0].severity, "MEDIUM")
        self.assertIn("applyDerivedRows", alerts[0].evidence)

    def test_p4_positive_raw_begin_deferred_write(self) -> None:
        findings = audit_source(
            P4_RAW_BEGIN_DEFERRED_JAVA, "org/jfzr/feature/RawBeginWriteService.java"
        )
        alerts = [f for f in findings if f.is_alert and f.rule_class == "P4"]
        self.assertEqual(len(alerts), 1)
        self.assertEqual(alerts[0].category, "runtime")
        self.assertIn("BEGIN DEFERRED", alerts[0].evidence)

    def test_negative_readonly_autocommit_snapshot_zero_fp(self) -> None:
        findings = audit_source(
            NEG_READONLY_AUTOCOMMIT_JAVA, "org/jfzr/data/dao/ReadOnlyLoadoutSnapshot.java"
        )
        self.assertEqual([f for f in findings if f.is_alert], [])
        self.assertTrue(any(f.rule_id == "L110-P4-READONLY" for f in findings))

    def test_negative_readonly_begin_snapshot_zero_fp(self) -> None:
        findings = audit_source(
            NEG_READONLY_BEGIN_JAVA, "org/jfzr/data/dao/ReadOnlyQuestSnapshot.java"
        )
        self.assertEqual([f for f in findings if f.is_alert], [])
        self.assertTrue(any(f.rule_id == "L110-P4-READONLY" for f in findings))

    def test_negative_atomic_immediate_tx_zero_fp(self) -> None:
        findings = audit_source(
            NEG_ATOMIC_IMMEDIATE_JAVA, "org/jfzr/economy/AtomicPurchaseService.java"
        )
        self.assertEqual([f for f in findings if f.is_alert], [])

    def test_negative_per_entity_recovery_exempt_structured(self) -> None:
        findings = audit_source(
            NEG_PER_ENTITY_RECOVERY_JAVA, "org/jfzr/economy/EscrowRecoveryService.java"
        )
        self.assertEqual([f for f in findings if f.is_alert], [])
        exempts = [f for f in findings if f.rule_id == "L110-P2-EXEMPT"]
        self.assertEqual(len(exempts), 1)
        self.assertEqual(exempts[0].severity, "INFO")
        self.assertEqual(exempts[0].method_name, "recoverPendingEscrows")

    def test_redline_migration_observation_only_no_recommendation(self) -> None:
        findings = audit_source(
            NEG_REDLINE_MIGRATION_JAVA, "org/jfzr/data/ExampleStartupMigration.java"
        )
        self.assertEqual([f for f in findings if f.is_alert], [])
        obs = [f for f in findings if f.category == "redline_migration"]
        self.assertEqual(len(obs), 1)
        self.assertEqual(obs[0].severity, "INFO")
        self.assertIsNone(obs[0].recommendation)


class TestL110RepositoryScan(unittest.TestCase):
    @classmethod
    def setUpClass(cls) -> None:
        cls.report = audit_directory(JAVA_MAIN_ROOT)

    def test_repo_detects_non_redline_deferred_importers(self) -> None:
        importer_pairs = {(f.class_name, f.method_name) for f in self.report.p4_importer}
        self.assertIn(("StageLicenseRulesImporter", "apply"), importer_pairs)
        self.assertIn(("QuestTopologyStore", "write"), importer_pairs)
        self.assertIn(("QuestXmlGraphExport", "write"), importer_pairs)
        # RelationBuilder.buildDerived 已在 R4 迁移至 WriteTxn，不应再触发 DEFERRED 告警
        self.assertNotIn(("RelationBuilder", "buildDerived"), importer_pairs)
        self.assertGreaterEqual(len(self.report.p4_importer), 3)

    def test_repo_detects_feature_service_grant_step_rewards(self) -> None:
        p2_pairs = {(f.class_name, f.method_name): f for f in self.report.p2_alerts}
        self.assertIn(("FeatureService", "grantStepRewards"), p2_pairs)
        finding = p2_pairs[("FeatureService", "grantStepRewards")]
        self.assertIn(finding.severity, ("MEDIUM", "HIGH"))

    def test_repo_exempts_trade_recover_pending_escrows(self) -> None:
        p2_alert_methods = {(f.class_name, f.method_name) for f in self.report.p2_alerts}
        self.assertNotIn(("TradeTransactionService", "recoverPendingEscrows"), p2_alert_methods)
        exempt_methods = {
            (f.class_name, f.method_name)
            for f in self.report.exemptions
            if f.rule_id == "L110-P2-EXEMPT"
        }
        self.assertIn(("TradeTransactionService", "recoverPendingEscrows"), exempt_methods)

    def test_repo_zero_fp_on_readonly_snapshots(self) -> None:
        p4_alert_files = {f.file_path for f in (self.report.p4_runtime + self.report.p4_importer)}
        self.assertNotIn("org/jfzr/data/dao/EquipmentLoadoutSnapshot.java", p4_alert_files)
        self.assertNotIn("org/jfzr/data/dao/QuestHistorySnapshot.java", p4_alert_files)
        self.assertNotIn("org/jfzr/data/dao/CharacterTutorialDao.java", p4_alert_files)
        self.assertNotIn("org/jfzr/economy/MailService.java", p4_alert_files)

    def test_repo_redline_migrations_are_observation_only(self) -> None:
        migrations = self.report.p4_redline_migrations
        self.assertEqual(len(migrations), 23)
        for item in migrations:
            self.assertFalse(item.is_alert)
            self.assertEqual(item.severity, "INFO")
            self.assertIsNone(item.recommendation)

    def test_report_formats_markdown_and_json(self) -> None:
        md = format_markdown_report(self.report)
        self.assertIn("StageLicenseRulesImporter.apply", md)
        self.assertIn("QuestTopologyStore.write", md)
        self.assertIn("FeatureService.grantStepRewards", md)
        self.assertIn("TradeTransactionService.recoverPendingEscrows", md)
        self.assertIn("观测总数: `23`", md)
        parsed = json.loads(format_json_report(self.report))
        self.assertEqual(parsed["p4_redline_migration_count"], 23)
        self.assertGreaterEqual(parsed["summary"]["p4_importer_alerts"], 3)


if __name__ == "__main__":
    unittest.main()
