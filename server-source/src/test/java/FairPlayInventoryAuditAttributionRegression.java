// 【模块职责】验证选角定向背包 OID 审计、真实归属自动封禁闭环与非法 owner 防污染边界。
// 【上游入口与下游输出】直接调用 EconomyAndProtocolValidator 与 FairPlayReportBridge，校验风险桶、封禁表与只读库存不变量。
// 【线程模型与不变量】每个用例使用独立临时 SQLite 库并清理系统属性与会话状态，不触碰生产数据。
// 【安全修改指南（供人类与轻量 AI 阅读）】保持各场景独立并复跑 P12CombatReportRegression、FairPlayValidatorRegression 与 LiveGmAndBanRegression。

import io.netty.channel.embedded.EmbeddedChannel;
import java.lang.reflect.Method;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.ResultSet;
import java.sql.Statement;
import java.util.Comparator;
import java.util.List;
import org.jfzr.data.Database;
import org.jfzr.fairplay.EconomyAndProtocolValidator;
import org.jfzr.fairplay.FairPlayBanStore;
import org.jfzr.fairplay.FairPlayEnforcementEngine;
import org.jfzr.fairplay.FairPlayReportBridge;
import org.jfzr.fairplay.FairPlayRiskRegistry;
import org.jfzr.fairplay.Signal;
import org.jfzr.session.Session;
import org.jfzr.session.SessionManager;
import org.jfzr.session.Stage;

public final class FairPlayInventoryAuditAttributionRegression {
  private static int assertions;

  private static void check(boolean condition, String label) {
    if (!condition) {
      throw new AssertionError("FAIL: " + label);
    }
    assertions++;
  }

  public static void main(String[] args) throws Exception {
    testInnocentSelectionZeroFraming();
    testCheaterSessionAutoBanAndReadOnlyInventory();
    testGmFullAuditFallbackWithoutAccountTables();
    testNonPositiveOwnerDoesNotPolluteCharOne();
    testInventoryForCharacterEdgeCases();
    System.out.println("FairPlayInventoryAuditAttributionRegression PASSED (" + assertions + " assertions)");
  }

  private static void testInnocentSelectionZeroFraming() throws Exception {
    Path dir = Files.createTempDirectory("fp-inv7-innocent-");
    Session innocent = new Session("innocent-sess-107", null, null);
    innocent.characterId(107);
    innocent.account("innocent_acct");
    try (Database db = new Database(dir.resolve("innocent.sqlite").toString())) {
      createInventoryTable(db);
      try (Connection conn = db.open(); Statement st = conn.createStatement()) {
        st.execute(
            "INSERT INTO character_inventory(character_id, item_serial, item_serial_hi) VALUES "
                + "(9001, 55555, 9), (9002, 55555, 9), (107, 77777, 1)");
      }
      var collisions = FairPlayReportBridge.auditInventorySnapshot(db, innocent);
      check(collisions.isEmpty(), "无辜角色 107 选角不应检出无关角色 9001/9002 的冲突");
      check(
          FairPlayReportBridge.lastSignal(innocent) == Signal.OK,
          "无辜会话 lastSignal 必须保持 Signal.OK");
      check(FairPlayRiskRegistry.size(db) == 0, "无辜玩家选角不得写入任何风险桶");
      var probe =
          FairPlayRiskRegistry.engineFor(
                  db, "innocent_acct", 107L, FairPlayEnforcementEngine.Policy.standard())
              .assessMonotonic(107L, System.currentTimeMillis(), Signal.OK);
      check(probe.score() < 1.0 && probe.grade() == FairPlayEnforcementEngine.Grade.PASS,
          "无辜账号风险分必须保持 0.0 且为 PASS，实测=" + probe);
      check(
          FairPlayBanStore.activeBan(db, "innocent_acct", 107L, "") == null,
          "无辜账号不得存在封禁记录");
    } finally {
      FairPlayReportBridge.clear(innocent);
      deleteTree(dir);
    }
  }

  private static void testCheaterSessionAutoBanAndReadOnlyInventory() throws Exception {
    Path dir = Files.createTempDirectory("fp-cheater-autoban-");
    String prevEnforce = System.getProperty("jfzr.p9.fairplayEnforce");
    System.setProperty("jfzr.p9.fairplayEnforce", "true");
    EmbeddedChannel chA = new EmbeddedChannel();
    EmbeddedChannel chB = new EmbeddedChannel();
    Session cheaterA = new Session("cheater-a-9001", chA, Stage.GAME);
    cheaterA.characterId(9001);
    cheaterA.account("cheater_a");
    Session cheaterB = new Session("cheater-b-9002", chB, Stage.GAME);
    cheaterB.characterId(9002);
    cheaterB.account("cheater_b");
    SessionManager sessions = new SessionManager();
    sessions.add(cheaterA);
    sessions.add(cheaterB);
    try (Database db = new Database(dir.resolve("cheater.sqlite").toString())) {
      FairPlayBanStore.bindSessions(db, sessions);
      createAccountAndCharacterTables(db);
      createInventoryTable(db);
      try (Connection conn = db.open(); Statement st = conn.createStatement()) {
        st.execute(
            "INSERT INTO account(id, login) VALUES "
                + "(1, 'char1_acct'), (2, 'innocent_acct'), (3, 'cheater_a'), (4, 'cheater_b')");
        st.execute(
            "INSERT INTO game_character(id, account_id) VALUES "
                + "(1, 1), (107, 2), (9001, 3), (9002, 4)");
        st.execute(
            "INSERT INTO character_inventory(character_id, item_serial, item_serial_hi) VALUES "
                + "(9001, 88888, 3), (9002, 88888, 3), (107, 11111, 1)");
      }
      var collisions = FairPlayReportBridge.auditInventorySnapshot(db, cheaterA);
      check(collisions.size() == 1, "作弊角色 9001 选角应检出 1 条跨角色重复 OID 冲突");
      check(
          FairPlayReportBridge.lastSignal(cheaterA).kind() == Signal.Kind.DUPLICATE_OID,
          "作弊会话 lastSignal 应记录 DUPLICATE_OID");
      var banA = FairPlayBanStore.activeBan(db, "cheater_a", 9001L, "");
      var banB = FairPlayBanStore.activeBan(db, "cheater_b", 9002L, "");
      check(banA != null && "ACCOUNT".equals(banA.get("target_type")), "作弊者 9001 应被按账号自动封禁");
      check(banB != null && "ACCOUNT".equals(banB.get("target_type")), "跨角色涉事方 9002 应反查账号并自动封禁");
      check(cheaterA.isRevoked() && !chA.isOpen(), "当前在线作弊会话 9001 应被吊销并断线");
      check(cheaterB.isRevoked() && !chB.isOpen(), "另一在线涉事会话 9002 应通过 SessionManager 被踢线");
      check(FairPlayBanStore.activeBan(db, "innocent_acct", 107L, "") == null, "无辜玩家 107 不得被封禁");
      check(FairPlayBanStore.activeBan(db, "char1_acct", 1L, "") == null, "1 号角色不得被连坐封禁");
      check(countRows(db, "character_inventory") == 3, "character_inventory 必须保持严格只读");
    } finally {
      FairPlayReportBridge.clear(cheaterA);
      FairPlayReportBridge.clear(cheaterB);
      chA.close();
      chB.close();
      restoreProp("jfzr.p9.fairplayEnforce", prevEnforce);
      deleteTree(dir);
    }
  }

  private static void testGmFullAuditFallbackWithoutAccountTables() throws Exception {
    Path dir = Files.createTempDirectory("fp-gm-audit-");
    String prevEnforce = System.getProperty("jfzr.p9.fairplayEnforce");
    System.setProperty("jfzr.p9.fairplayEnforce", "true");
    try (Database db = new Database(dir.resolve("gm-audit.sqlite").toString())) {
      createInventoryTable(db);
      try (Connection conn = db.open(); Statement st = conn.createStatement()) {
        st.execute(
            "INSERT INTO character_inventory(character_id, item_serial, item_serial_hi) VALUES "
                + "(9001, 66666, 5), (9002, 66666, 5)");
      }
      var collisions = FairPlayReportBridge.auditInventorySnapshot(db);
      check(collisions.size() == 1, "GM 全库无会话审计应检出重复 OID 冲突");
      var ban9001 = FairPlayBanStore.activeBan(db, "", 9001L, "");
      var ban9002 = FairPlayBanStore.activeBan(db, "", 9002L, "");
      check(ban9001 != null && "CHARACTER".equals(ban9001.get("target_type")),
          "缺少 account 表时应安全降级按 CHARACTER 封禁 9001");
      check(ban9002 != null && "CHARACTER".equals(ban9002.get("target_type")),
          "缺少 account 表时应安全降级按 CHARACTER 封禁 9002");
      check(FairPlayBanStore.activeBan(db, "", 1L, "") == null, "1 号角色不得被封禁");
      check(countRows(db, "character_inventory") == 2, "GM 全库审计不得修改 character_inventory");
    } finally {
      restoreProp("jfzr.p9.fairplayEnforce", prevEnforce);
      deleteTree(dir);
    }
  }

  private static void testNonPositiveOwnerDoesNotPolluteCharOne() throws Exception {
    Path dir = Files.createTempDirectory("fp-owner-zero-");
    String prevEnforce = System.getProperty("jfzr.p9.fairplayEnforce");
    System.setProperty("jfzr.p9.fairplayEnforce", "true");
    try (Database db = new Database(dir.resolve("owner-zero.sqlite").toString())) {
      Class<?> stateClass = Class.forName("org.jfzr.fairplay.FairPlayReportBridge$SessionState");
      Method recordMethod =
          FairPlayReportBridge.class.getDeclaredMethod(
              "recordReadOnlyRiskSignal",
              Database.class,
              Session.class,
              stateClass,
              long.class,
              String.class,
              Signal.class,
              boolean.class);
      recordMethod.setAccessible(true);
      Signal dupSignal = new Signal(Signal.Kind.DUPLICATE_OID, 100, 2, 1, true);
      recordMethod.invoke(null, db, null, null, 0L, "", dupSignal, true);
      recordMethod.invoke(null, db, null, null, -5L, "", dupSignal, true);

      check(FairPlayRiskRegistry.size(db) == 0, "owner <= 0 不得向 FairPlayRiskRegistry 写入任何桶");
      var char1Probe =
          FairPlayRiskRegistry.engineFor(db, "", 1L, FairPlayEnforcementEngine.Policy.standard())
              .assessMonotonic(1L, System.currentTimeMillis(), Signal.OK);
      check(
          char1Probe.score() == 0.0 && char1Probe.grade() == FairPlayEnforcementEngine.Grade.PASS,
          "char:1 风险分必须保持 0.0，实测=" + char1Probe);
      check(FairPlayBanStore.activeBan(db, "", 1L, "") == null, "owner <= 0 不得封禁 1 号角色");
      check(countEvidenceForOwner(db, 1L) == 0, "p9_fairplay_evidence 不得出现 owner=1 误归属记录");
    } finally {
      restoreProp("jfzr.p9.fairplayEnforce", prevEnforce);
      deleteTree(dir);
    }
  }

  private static void testInventoryForCharacterEdgeCases() throws Exception {
    Path dir = Files.createTempDirectory("fp-char-query-");
    try (Database db = new Database(dir.resolve("char-query.sqlite").toString())) {
      createInventoryTable(db);
      try (Connection conn = db.open(); Statement st = conn.createStatement()) {
        st.execute(
            "INSERT INTO character_inventory(character_id, item_serial, item_serial_hi) VALUES "
                + "(9001, 1234, 0), (9002, 1234, 0), (107, 5678, 0), (107, 0, 0), (9001, 0, 0)");
        check(
            EconomyAndProtocolValidator.inventoryForCharacter(conn, 0L, List.of()).isEmpty(),
            "characterId <= 0 必须返回空列表");
        check(
            EconomyAndProtocolValidator.inventoryForCharacter(conn, 107L, List.of()).isEmpty(),
            "零 OID 行与无关角色冲突均不应命中角色 107");
        var escrowEntry =
            new EconomyAndProtocolValidator.Entry(
                5678L,
                new EconomyAndProtocolValidator.Position(
                    208L, EconomyAndProtocolValidator.Container.ESCROW, 99L));
        var extraCollisions =
            EconomyAndProtocolValidator.inventoryForCharacter(conn, 107L, List.of(escrowEntry));
        check(extraCollisions.size() == 1, "other 中与角色 107 相同 OID 的托管条目应被检出");
      }
    } finally {
      deleteTree(dir);
    }
  }

  private static void createInventoryTable(Database db) throws Exception {
    try (Connection conn = db.open(); Statement st = conn.createStatement()) {
      st.execute(
          "CREATE TABLE IF NOT EXISTS character_inventory ("
              + "id INTEGER PRIMARY KEY AUTOINCREMENT, "
              + "character_id INTEGER NOT NULL, "
              + "item_serial INTEGER NOT NULL, "
              + "item_serial_hi INTEGER NOT NULL)");
    }
  }

  private static void createAccountAndCharacterTables(Database db) throws Exception {
    try (Connection conn = db.open(); Statement st = conn.createStatement()) {
      st.execute("CREATE TABLE IF NOT EXISTS account (id INTEGER PRIMARY KEY, login TEXT NOT NULL)");
      st.execute(
          "CREATE TABLE IF NOT EXISTS game_character (id INTEGER PRIMARY KEY, account_id INTEGER NOT NULL)");
    }
  }

  private static int countRows(Database db, String table) throws Exception {
    try (Connection conn = db.open();
        Statement st = conn.createStatement();
        ResultSet rs = st.executeQuery("SELECT COUNT(*) FROM " + table)) {
      return rs.next() ? rs.getInt(1) : 0;
    }
  }

  private static int countEvidenceForOwner(Database db, long owner) throws Exception {
    try (Connection conn = db.open(); Statement st = conn.createStatement()) {
      try (ResultSet exists =
          st.executeQuery(
              "SELECT COUNT(*) FROM sqlite_master WHERE type='table' AND name='p9_fairplay_evidence'")) {
        if (!exists.next() || exists.getInt(1) == 0) {
          return 0;
        }
      }
      try (ResultSet rs =
          st.executeQuery("SELECT COUNT(*) FROM p9_fairplay_evidence WHERE owner=" + owner)) {
        return rs.next() ? rs.getInt(1) : 0;
      }
    }
  }

  private static void restoreProp(String key, String previous) {
    if (previous == null) {
      System.clearProperty(key);
    } else {
      System.setProperty(key, previous);
    }
  }

  private static void deleteTree(Path dir) throws Exception {
    if (dir == null || !Files.exists(dir)) {
      return;
    }
    try (var stream = Files.walk(dir)) {
      stream.sorted(Comparator.reverseOrder()).forEach(path -> path.toFile().delete());
    }
  }
}
