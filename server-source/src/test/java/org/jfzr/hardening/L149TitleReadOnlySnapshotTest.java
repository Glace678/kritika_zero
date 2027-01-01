// 【模块职责】回归验证 TitleSelection.bonusSummary/bonusesAt 在只读快照库上跳过过期称号写清理并准确汇总属性。
// 【上游入口与下游输出】独立运行于临时 SQLite 库，直接调用 TitleSelection 与 Database.readOnlySnapshot。
// 【线程模型与不变量】单线程隔离临时库；只读快照严禁开启写事务或修改 p4_selected_title，读写库仍正常物理清理过期槽位。
// 【安全修改指南（供人类与轻量 AI 阅读）】修改 TitleSelection 后构建 server.jar 并运行本测试确认全项 PASS。

package org.jfzr.hardening;

import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.Statement;
import java.util.List;
import java.util.Map;
import java.util.Properties;
import org.jfzr.balance.SoloBalance;
import org.jfzr.data.Database;
import org.jfzr.feature.TitleSelection;

public final class L149TitleReadOnlySnapshotTest {
  private static final long OWNER_ID = 1L;
  private static final long NOW_SEC = 1_750_000_000L;
  private static final String TITLE_ACTIVE = "Title_Active_RO";
  private static final String TITLE_EXPIRED = "Title_Expired_RO";
  private static final String XML_ACTIVE =
      "<item><Status type=\"associative_array\">"
          + "<item type=\"pair\"><key value=\"AttackPower\"/><value value=\"120.0\"/></item>"
          + "</Status></item>";
  private static final String XML_EXPIRED =
      "<item><PeriodOption><Days>7</Days></PeriodOption><Status type=\"associative_array\">"
          + "<item type=\"pair\"><key value=\"Defense\"/><value value=\"80.0\"/></item>"
          + "</Status></item>";

  private static int checks;

  private L149TitleReadOnlySnapshotTest() {}

  private static void check(boolean condition, String detail) {
    if (!condition) {
      throw new AssertionError("FAILED: " + detail);
    }
    checks++;
  }

  private static SoloBalance soloEnabled() {
    Properties props = new Properties();
    props.setProperty("singleplayer.rebalance.phase4.enabled", "true");
    return SoloBalance.from(props);
  }

  private static void exec(Database db, String... statements) throws Exception {
    try (Connection conn = db.open();
        Statement st = conn.createStatement()) {
      for (String sql : statements) {
        st.execute(sql);
      }
    }
  }

  private static long countSelectedSlots(Database db, long owner) throws Exception {
    try (Connection conn = db.open();
        PreparedStatement ps =
            conn.prepareStatement("SELECT COUNT(*) FROM p4_selected_title WHERE character_id=?")) {
      ps.setLong(1, owner);
      try (ResultSet rs = ps.executeQuery()) {
        check(rs.next(), "count query must return a row");
        return rs.getLong(1);
      }
    }
  }

  private static void seedSchema(Database db) throws Exception {
    exec(
        db,
        "CREATE TABLE game_character(id INTEGER PRIMARY KEY,delete_at TEXT)",
        "CREATE TABLE quest_title_definition(title_id TEXT PRIMARY KEY,definition_xml TEXT NOT NULL)",
        "CREATE TABLE character_quest_title(oid INTEGER PRIMARY KEY AUTOINCREMENT,"
            + "character_id INTEGER NOT NULL,title_id TEXT NOT NULL,source_quest TEXT NOT NULL,"
            + "UNIQUE(character_id,title_id))",
        "CREATE TABLE character_quest_title_meta(character_id INTEGER NOT NULL,"
            + "title_id TEXT NOT NULL,event_options TEXT NOT NULL DEFAULT '',"
            + "expires_at INTEGER NOT NULL DEFAULT 0,PRIMARY KEY(character_id,title_id))",
        "CREATE TABLE p4_selected_title(character_id INTEGER NOT NULL,slot INTEGER NOT NULL,"
            + "oid INTEGER NOT NULL,PRIMARY KEY(character_id,slot))",
        "INSERT INTO game_character(id,delete_at) VALUES(1,NULL)",
        "INSERT INTO quest_title_definition VALUES('" + TITLE_ACTIVE + "','" + XML_ACTIVE + "')",
        "INSERT INTO quest_title_definition VALUES('" + TITLE_EXPIRED + "','" + XML_EXPIRED + "')",
        "INSERT INTO character_quest_title(character_id,title_id,source_quest) VALUES"
            + "(1,'" + TITLE_ACTIVE + "','Q_A'),"
            + "(1,'" + TITLE_EXPIRED + "','Q_B')");
  }

  private static void seedMixedEquippedDb(Path dbPath, SoloBalance solo) throws Exception {
    try (Database rw = new Database(dbPath.toString(), solo)) {
      seedSchema(rw);
      exec(
          rw,
          "INSERT INTO character_quest_title_meta(character_id,title_id,event_options,expires_at)"
              + " VALUES(1,'" + TITLE_ACTIVE + "','',0),"
              + "(1,'" + TITLE_EXPIRED + "',''," + (NOW_SEC - 60L) + ")",
          "INSERT INTO p4_selected_title(character_id,slot,oid)"
              + " SELECT 1,0,oid FROM character_quest_title WHERE title_id='" + TITLE_ACTIVE + "'",
          "INSERT INTO p4_selected_title(character_id,slot,oid)"
              + " SELECT 1,1,oid FROM character_quest_title WHERE title_id='" + TITLE_EXPIRED + "'");
    }
  }

  private static void verifyMixedTitlesOnReadOnlySnapshotAndRwCleanup(
      Path tempDir, SoloBalance solo) throws Exception {
    Path dbPath = tempDir.resolve("mixed-title-ro.db");
    seedMixedEquippedDb(dbPath, solo);

    try (Database ro = Database.readOnlySnapshot(dbPath, solo)) {
      check(ro.isReadOnlySnapshot(), "snapshot must report isReadOnlySnapshot=true");
      TitleSelection.BonusSummary summary = TitleSelection.bonusSummary(ro, OWNER_ID, NOW_SEC);
      Map<String, Double> bonuses = TitleSelection.bonusesAt(ro, OWNER_ID, NOW_SEC);

      check(summary.equipped().size() == 1, "only active title remains equipped in summary");
      check(TITLE_ACTIVE.equals(summary.equipped().get(0).id()), "equipped title is active title");
      check(
          Double.valueOf(120.0).equals(summary.totalBonuses().get("AttackPower")),
          "active title AttackPower included in totalBonuses");
      check(
          !summary.totalBonuses().containsKey("Defense"),
          "expired title Defense excluded from totalBonuses");
      check(bonuses.equals(summary.totalBonuses()), "bonusesAt matches bonusSummary.totalBonuses");
      check(
          List.of(TITLE_EXPIRED).equals(summary.expiredUnequipped()),
          "expired title reported in expiredUnequipped");
      check(
          countSelectedSlots(ro, OWNER_ID) == 2L,
          "read-only snapshot must not physically delete expired slot");
    }

    try (Database rw = new Database(dbPath.toString(), solo)) {
      check(!rw.isReadOnlySnapshot(), "rw database must report isReadOnlySnapshot=false");
      TitleSelection.BonusSummary first = TitleSelection.bonusSummary(rw, OWNER_ID, NOW_SEC);
      check(
          List.of(TITLE_EXPIRED).equals(first.expiredUnequipped()),
          "rw first bonusSummary reports expired title");
      check(
          Double.valueOf(120.0).equals(first.totalBonuses().get("AttackPower"))
              && !first.totalBonuses().containsKey("Defense"),
          "rw bonusSummary computes active bonuses only");
      check(countSelectedSlots(rw, OWNER_ID) == 1L, "rw bonusSummary physically deletes expired slot");

      TitleSelection.BonusSummary second = TitleSelection.bonusSummary(rw, OWNER_ID, NOW_SEC);
      check(second.expiredUnequipped().isEmpty(), "rw second bonusSummary sees no expired slots");
      check(second.totalBonuses().equals(first.totalBonuses()), "rw second totalBonuses unchanged");
    }
    System.out.println("PASS mixed active/expired titles on read-only snapshot and rw cleanup");
  }

  private static void verifyAllExpiredOnReadOnlySnapshot(Path tempDir, SoloBalance solo)
      throws Exception {
    Path dbPath = tempDir.resolve("all-expired-ro.db");
    try (Database rw = new Database(dbPath.toString(), solo)) {
      seedSchema(rw);
      exec(
          rw,
          "INSERT INTO character_quest_title_meta(character_id,title_id,event_options,expires_at)"
              + " VALUES(1,'" + TITLE_EXPIRED + "',''," + (NOW_SEC - 120L) + ")",
          "INSERT INTO p4_selected_title(character_id,slot,oid)"
              + " SELECT 1,0,oid FROM character_quest_title WHERE title_id='" + TITLE_EXPIRED + "'");
    }

    try (Database ro = Database.readOnlySnapshot(dbPath, solo)) {
      TitleSelection.BonusSummary summary = TitleSelection.bonusSummary(ro, OWNER_ID, NOW_SEC);
      Map<String, Double> bonuses = TitleSelection.bonusesAt(ro, OWNER_ID, NOW_SEC);

      check(summary.equipped().isEmpty(), "all-expired read-only snapshot returns empty equipped");
      check(summary.totalBonuses().isEmpty(), "all-expired read-only snapshot returns empty bonuses");
      check(bonuses.isEmpty(), "all-expired bonusesAt returns empty map");
      check(
          List.of(TITLE_EXPIRED).equals(summary.expiredUnequipped()),
          "all-expired read-only snapshot returns expired title list");
      check(countSelectedSlots(ro, OWNER_ID) == 1L, "all-expired read-only snapshot keeps row intact");
    }
    System.out.println("PASS all-expired titles edge case on read-only snapshot");
  }

  private static void deleteRecursively(Path root) throws Exception {
    if (!Files.exists(root)) {
      return;
    }
    try (var walk = Files.walk(root)) {
      for (Path p : walk.sorted((a, b) -> b.compareTo(a)).toList()) {
        Files.deleteIfExists(p);
      }
    }
  }

  public static void main(String[] args) throws Exception {
    Path tempDir = Files.createTempDirectory("l149-title-ro-snapshot-");
    SoloBalance solo = soloEnabled();
    try {
      verifyMixedTitlesOnReadOnlySnapshotAndRwCleanup(tempDir, solo);
      verifyAllExpiredOnReadOnlySnapshot(tempDir, solo);
      System.out.println("ALL PASS: L149TitleReadOnlySnapshotTest (" + checks + " checks)");
    } finally {
      deleteRecursively(tempDir);
    }
  }
}
