// 【模块职责】验证按角色定向 OID 归属审计（无跨角色嫁祸）及血蓝滑窗累计回复限额。
// 【上游入口与下游输出】独立 main 入口，覆盖 EconomyAndProtocolValidator 与 FairPlayReportBridge。
// 【线程模型与不变量】每个用例使用独立临时 SQLite 库与会话并在 finally 中清理状态。
// 【安全修改指南（供人类与轻量 AI 阅读）】仅做只读库存审计断言与回复速率边界验证，不引入外部依赖。

package org.jfzr.hardening;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import org.jfzr.data.Database;
import org.jfzr.fairplay.EconomyAndProtocolValidator;
import org.jfzr.fairplay.FairPlayEnforcementEngine;
import org.jfzr.fairplay.FairPlayReportBridge;
import org.jfzr.fairplay.FairPlayRiskRegistry;
import org.jfzr.fairplay.Signal;
import org.jfzr.session.Session;

/** L136 经济定向 OID 审计与血蓝滑窗回复限额回归测试。 */
public final class L136EconomyRecoveryTest {
  private static int assertions;

  private L136EconomyRecoveryTest() {}

  public static void main(String[] args) throws Exception {
    verifyInnocentNotMisattributed();
    verifySelfDuplicateOidDetected();
    verifyCrossCharacterSharedOidDetected();
    verifyGlobalAuditRemainsReadOnly();
    verifySplitHealDetectedAndDeadBlocked();
    verifySplitMpDetected();
    verifyNormalPeriodicRecoveryNoFalsePositive();
    System.out.println("L136EconomyRecoveryTest PASS assertions=" + assertions);
  }

  private static void verifyInnocentNotMisattributed() throws Exception {
    Path dir = Files.createTempDirectory("l136-inv6-innocent-");
    Session innocent = newSession("l136-innocent", 100, "innocent_acc", 1001);
    try (Database db = openInventoryDb(dir)) {
      insertInventoryRows(
          db,
          "INSERT INTO character_inventory(character_id, item_serial, item_serial_hi) VALUES "
              + "(999, 777777, 1), (999, 777777, 1), (100, 100001, 0), (100, 100002, 0)");

      var collisions = FairPlayReportBridge.auditInventorySnapshot(db, innocent);
      check(collisions.isEmpty(), "INV_6_NO_OID_MISATTRIBUTION: innocent character gets 0 collisions");
      check(!FairPlayReportBridge.isHighRisk(innocent), "innocent session must not be highRisk");
      check(
          FairPlayReportBridge.lastSignal(innocent).allowedEvent(),
          "innocent session lastSignal remains OK");
      double score = currentRiskScore(db, innocent);
      check(
          score == 0.0,
          "INV_6_NO_OID_MISATTRIBUTION: innocentScore expected 0.0, actual=" + score);
      check(inventoryRowCount(db) == 4, "targeted audit keeps character_inventory read-only");
    } finally {
      FairPlayReportBridge.clear(innocent);
      deleteTree(dir);
    }
  }

  private static void verifySelfDuplicateOidDetected() throws Exception {
    Path dir = Files.createTempDirectory("l136-self-dup-");
    Session cheater = newSession("l136-self-dup", 100, "self_dup_acc", 1002);
    try (Database db = openInventoryDb(dir)) {
      insertInventoryRows(
          db,
          "INSERT INTO character_inventory(character_id, item_serial, item_serial_hi) VALUES "
              + "(100, 555555, 2), (100, 555555, 2), (200, 666666, 0)");

      var collisions = FairPlayReportBridge.auditInventorySnapshot(db, cheater);
      check(collisions.size() == 1, "self duplicate OID must produce 1 collision");
      check(
          collisions.getFirst().signal().kind() == Signal.Kind.DUPLICATE_OID,
          "self duplicate OID signal must be DUPLICATE_OID");
      check(FairPlayReportBridge.isHighRisk(cheater), "self duplicate marks session highRisk");
      check(currentRiskScore(db, cheater) >= 99.0, "self duplicate raises risk score");
    } finally {
      FairPlayReportBridge.clear(cheater);
      deleteTree(dir);
    }
  }

  private static void verifyCrossCharacterSharedOidDetected() throws Exception {
    Path dir = Files.createTempDirectory("l136-cross-dup-");
    Session involved = newSession("l136-cross-100", 100, "shared_100_acc", 1003);
    Session bystander = newSession("l136-cross-200", 200, "bystander_200_acc", 1004);
    try (Database db = openInventoryDb(dir)) {
      insertInventoryRows(
          db,
          "INSERT INTO character_inventory(character_id, item_serial, item_serial_hi) VALUES "
              + "(100, 888888, 3), (999, 888888, 3), (200, 200001, 0)");

      var involvedCollisions = FairPlayReportBridge.auditInventorySnapshot(db, involved);
      check(involvedCollisions.size() == 1, "cross-character shared OID hits character 100");
      check(
          involvedCollisions.getFirst().signal().kind() == Signal.Kind.DUPLICATE_OID,
          "cross-character shared OID produces DUPLICATE_OID");
      check(currentRiskScore(db, involved) >= 99.0, "involved character 100 penalized");

      var bystanderCollisions = FairPlayReportBridge.auditInventorySnapshot(db, bystander);
      check(bystanderCollisions.isEmpty(), "bystander character 200 has 0 collisions");
      check(currentRiskScore(db, bystander) == 0.0, "bystander character 200 risk score = 0.0");

      // Also verify collision against external container entry (e.g. ESCROW)
      var extra =
          List.of(
              new EconomyAndProtocolValidator.Entry(
                  200001L,
                  new EconomyAndProtocolValidator.Position(
                      999L, EconomyAndProtocolValidator.Container.ESCROW, 7L)));
      var escrowCollisions = FairPlayReportBridge.auditInventorySnapshot(db, bystander, extra);
      check(escrowCollisions.size() == 1, "external escrow collision hits character 200");
      check(
          escrowCollisions.getFirst().signal().kind() == Signal.Kind.DUPLICATE_OID,
          "external escrow collision produces DUPLICATE_OID");
    } finally {
      FairPlayReportBridge.clear(involved);
      FairPlayReportBridge.clear(bystander);
      deleteTree(dir);
    }
  }

  private static void verifyGlobalAuditRemainsReadOnly() throws Exception {
    Path dir = Files.createTempDirectory("l136-global-audit-");
    try (Database db = openInventoryDb(dir)) {
      insertInventoryRows(
          db,
          "INSERT INTO character_inventory(character_id, item_serial, item_serial_hi) VALUES "
              + "(999, 999001, 0), (999, 999001, 0), (100, 100001, 0)");

      var collisions = FairPlayReportBridge.auditInventorySnapshot(db);
      check(collisions.size() == 1, "sessionless auditInventorySnapshot(db) still scans full table");
      check(inventoryRowCount(db) == 3, "sessionless audit preserves all rows read-only");
    } finally {
      deleteTree(dir);
    }
  }

  private static void verifySplitHealDetectedAndDeadBlocked() throws Exception {
    Path dir = Files.createTempDirectory("l136-split-heal-");
    Session session = newSession("l136-split-heal", 301, "split_heal_acc", 3001);
    session.actorStatusValues(Map.of("MaxHp", 1000.0, "MaxMp", 1000.0));
    session.combatPlayerHp(100.0);
    session.combatPlayerMp(100.0);
    try (Database db = openInventoryDb(dir)) {
      Signal first = FairPlayReportBridge.checkHeal(db, session, 3001L, 490L, false);
      check(first.allowedEvent(), "first 49% heal packet passes single and window caps");

      Thread.sleep(50L);
      Signal second = FairPlayReportBridge.checkHeal(db, session, 3001L, 490L, false);
      check(!second.allowedEvent(), "second 49% heal within 1s must be rejected");
      check(second.kind() == Signal.Kind.HP, "split heal triggers HP signal");
      check(currentRiskScore(db, session) > 0.0, "split heal records risk score");

      // Dead-state heal must still be strictly blocked
      Signal deadHeal = FairPlayReportBridge.checkHeal(db, session, 3001L, 10L, true);
      check(!deadHeal.allowedEvent() && deadHeal.kind() == Signal.Kind.HP, "dead heal blocked");
    } finally {
      FairPlayReportBridge.clear(session);
      deleteTree(dir);
    }
  }

  private static void verifySplitMpDetected() throws Exception {
    Path dir = Files.createTempDirectory("l136-split-mp-");
    Session session = newSession("l136-split-mp", 302, "split_mp_acc", 3002);
    session.actorStatusValues(Map.of("MaxHp", 1000.0, "MaxMp", 1000.0));
    session.combatPlayerHp(500.0);
    session.combatPlayerMp(100.0);
    try (Database db = openInventoryDb(dir)) {
      Signal first = FairPlayReportBridge.checkMpDelta(db, session, 3002, 490);
      check(first.allowedEvent(), "first 49% MP packet passes single and window caps");

      Thread.sleep(50L);
      Signal second = FairPlayReportBridge.checkMpDelta(db, session, 3002, 490);
      check(!second.allowedEvent(), "second 49% MP within 1s must be rejected");
      check(second.kind() == Signal.Kind.RESOURCE, "split MP triggers RESOURCE signal");
      check(currentRiskScore(db, session) > 0.0, "split MP records risk score");
    } finally {
      FairPlayReportBridge.clear(session);
      deleteTree(dir);
    }
  }

  private static void verifyNormalPeriodicRecoveryNoFalsePositive() throws Exception {
    Path dir = Files.createTempDirectory("l136-normal-recovery-");
    Session session = newSession("l136-normal-rec", 303, "normal_rec_acc", 3003);
    session.actorStatusValues(Map.of("MaxHp", 1000.0, "MaxMp", 1000.0));
    session.combatPlayerHp(200.0);
    session.combatPlayerMp(200.0);
    try (Database db = openInventoryDb(dir)) {
      check(
          FairPlayReportBridge.checkHeal(db, session, 3003L, 400L, false).allowedEvent(),
          "first 40% HP potion allowed");
      check(
          FairPlayReportBridge.checkMpDelta(db, session, 3003, 400).allowedEvent(),
          "first 40% MP potion allowed");
      // Natural regen tick (5%) within same window -> total 45% <= 65%
      check(
          FairPlayReportBridge.checkHeal(db, session, 3003L, 50L, false).allowedEvent(),
          "natural HP regen alongside potion allowed");
      check(
          FairPlayReportBridge.checkMpDelta(db, session, 3003, 50).allowedEvent(),
          "natural MP regen alongside potion allowed");

      Thread.sleep(2000L);
      check(
          FairPlayReportBridge.checkHeal(db, session, 3003L, 400L, false).allowedEvent(),
          "second 40% HP potion after 2s allowed");
      check(
          FairPlayReportBridge.checkMpDelta(db, session, 3003, 400).allowedEvent(),
          "second 40% MP potion after 2s allowed");
      check(currentRiskScore(db, session) == 0.0, "normal recovery has 0.0 risk score");
    } finally {
      FairPlayReportBridge.clear(session);
      deleteTree(dir);
    }
  }

  private static Session newSession(String id, int characterId, String account, int playerSerial) {
    Session session = new Session(id, null, null);
    session.characterId(characterId);
    session.account(account);
    session.playerSerial(playerSerial);
    return session;
  }

  private static Database openInventoryDb(Path dir) throws Exception {
    Database db = new Database(dir.resolve("l136.sqlite").toString());
    try (var conn = db.open();
        var st = conn.createStatement()) {
      st.execute(
          "CREATE TABLE IF NOT EXISTS character_inventory ("
              + "id INTEGER PRIMARY KEY AUTOINCREMENT, "
              + "character_id INTEGER NOT NULL, "
              + "item_serial INTEGER NOT NULL, "
              + "item_serial_hi INTEGER NOT NULL)");
    }
    return db;
  }

  private static void insertInventoryRows(Database db, String sql) throws Exception {
    try (var conn = db.open();
        var st = conn.createStatement()) {
      st.execute(sql);
    }
  }

  private static int inventoryRowCount(Database db) throws Exception {
    try (var conn = db.open();
        var st = conn.createStatement();
        var rs = st.executeQuery("SELECT COUNT(*) FROM character_inventory")) {
      return rs.next() ? rs.getInt(1) : -1;
    }
  }

  private static double currentRiskScore(Database db, Session session) {
    var engine =
        FairPlayRiskRegistry.engineFor(
            db,
            session.account(),
            session.characterId(),
            FairPlayEnforcementEngine.Policy.standard());
    return engine.assessMonotonic(session.characterId(), System.currentTimeMillis(), Signal.OK)
        .score();
  }

  private static void check(boolean condition, String label) {
    if (!condition) {
      throw new AssertionError(label);
    }
    assertions++;
  }

  private static void deleteTree(Path dir) {
    try (var stream = Files.walk(dir)) {
      stream.sorted(Comparator.reverseOrder()).forEach(path -> path.toFile().delete());
    } catch (Exception ignored) {
      // Best-effort cleanup of temp directory.
    }
  }
}
