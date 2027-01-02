// 【模块职责】回归验证 TitleLifecycle 对负值时间戳与非空非标准 PeriodOption 的 fail-closed 判定。
// 【上游入口与下游输出】独立运行于临时 SQLite 库，验证 TitleLifecycle、TitleSelection 与 RoleSnapshotProjector。
// 【线程模型与不变量】单线程隔离临时库，不修改生产存档，结束后自动清理临时目录。
// 【安全修改指南（供人类与轻量 AI 阅读）】构建后用 javac + java 直接执行，全项 PASS 方可交付。

package org.jfzr.feature;

import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.Statement;
import java.util.Comparator;
import java.util.List;
import java.util.Properties;
import org.jfzr.balance.SoloBalance;
import org.jfzr.data.Database;
import org.jfzr.data.dao.QuestAuxiliaryDao;
import org.jfzr.protocol.RoleSnapshotProjector;

public final class TitleLifecycleFailClosedRegression {
  private static final long BASE_NOW = 1_760_000_000L;

  private static final String XML_PERM_NO_PERIOD =
      "<item><Status type=\"associative_array\">"
          + "<item type=\"pair\"><key value=\"AttackPower\"/><value value=\"100\"/></item>"
          + "</Status></item>";

  private static final String XML_PERM_EMPTY_PERIOD =
      "<item><PeriodOption/><Status type=\"associative_array\">"
          + "<item type=\"pair\"><key value=\"AttackPower\"/><value value=\"40\"/></item>"
          + "</Status></item>";

  private static final String XML_PERM_BLANK_PERIOD =
      "<item><PeriodOption>   </PeriodOption><Status type=\"associative_array\">"
          + "<item type=\"pair\"><key value=\"AttackPower\"/><value value=\"45\"/></item>"
          + "</Status></item>";

  private static final String XML_TIMED_NONSTANDARD_HOURS =
      "<item><PeriodOption><Hours>24</Hours>"
          + "<Status type=\"associative_array\">"
          + "<item type=\"pair\"><key value=\"AttackPower\"/><value value=\"60\"/></item>"
          + "</Status></PeriodOption>"
          + "<Status type=\"associative_array\">"
          + "<item type=\"pair\"><key value=\"Strength\"/><value value=\"15\"/></item>"
          + "</Status></item>";

  private static final String XML_TIMED_STATUS_ONLY_PERIOD =
      "<item><PeriodOption><Status type=\"associative_array\">"
          + "<item type=\"pair\"><key value=\"CriticalRating\"/><value value=\"30\"/></item>"
          + "</Status></PeriodOption></item>";

  private static final String XML_TIMED_7_DAYS =
      "<item><PeriodOption><Days value=\"7\"/>"
          + "<Status type=\"associative_array\">"
          + "<item type=\"pair\"><key value=\"AttackPower\"/><value value=\"75\"/></item>"
          + "</Status></PeriodOption>"
          + "<Status type=\"associative_array\">"
          + "<item type=\"pair\"><key value=\"AttackPower\"/><value value=\"25\"/></item>"
          + "</Status></item>";

  private static void check(boolean condition, String detail) {
    if (!condition) {
      throw new AssertionError("FAILED: " + detail);
    }
  }

  private static void exec(Database db, String sql) throws Exception {
    try (Connection conn = db.open();
        Statement st = conn.createStatement()) {
      st.execute(sql);
    }
  }

  private static long queryLong(Database db, String sql) throws Exception {
    try (Connection conn = db.open();
        Statement st = conn.createStatement();
        var rows = st.executeQuery(sql)) {
      return rows.next() ? rows.getLong(1) : -999L;
    }
  }

  private static String queryString(Database db, String sql) throws Exception {
    try (Connection conn = db.open();
        Statement st = conn.createStatement();
        var rows = st.executeQuery(sql)) {
      return rows.next() ? rows.getString(1) : null;
    }
  }

  private static Database openSoloDb(Path dbPath) {
    Properties props = new Properties();
    props.setProperty("singleplayer.rebalance.phase4.enabled", "true");
    return new Database(dbPath.toString(), SoloBalance.from(props));
  }

  private static void seedSchema(Database db) throws Exception {
    exec(db, "CREATE TABLE game_character(id INTEGER PRIMARY KEY, delete_at TEXT)");
    exec(db, "INSERT INTO game_character(id, delete_at) VALUES(1, NULL)");
    exec(
        db,
        "CREATE TABLE quest_title_definition("
            + "title_id TEXT PRIMARY KEY, definition_xml TEXT NOT NULL)");
    exec(
        db,
        "CREATE TABLE character_quest_title("
            + "oid INTEGER PRIMARY KEY AUTOINCREMENT,"
            + "character_id INTEGER NOT NULL,"
            + "title_id TEXT NOT NULL,"
            + "source_quest TEXT NOT NULL,"
            + "UNIQUE(character_id, title_id))");
    exec(
        db,
        "CREATE TABLE p4_selected_title("
            + "character_id INTEGER NOT NULL,"
            + "slot INTEGER NOT NULL CHECK(slot BETWEEN 0 AND 4),"
            + "oid INTEGER NOT NULL REFERENCES character_quest_title(oid) ON DELETE CASCADE,"
            + "PRIMARY KEY(character_id, slot),"
            + "UNIQUE(character_id, oid))");
    exec(
        db,
        "CREATE TABLE TitleSubGroupInfo(row_id INT, Id TEXT, TitleList TEXT, src_file TEXT)");
    exec(
        db,
        "CREATE TABLE TitleGroupInfo(row_id INT, Id TEXT, TitleSubGroupList TEXT, src_file TEXT)");
    exec(
        db,
        "INSERT INTO TitleSubGroupInfo VALUES(1,'SG_1',"
            + "'Title_Perm|Title_EmptyPeriod|Title_BlankPeriod|Title_Neg1|Title_Neg100"
            + "|Title_NonStdHours|Title_PeriodStatusOnly|Title_7Days"
            + "|Title_DirtyInvalid|Title_DirtyEmpty|Title_DirtyReal|Title_DirtySuffix"
            + "|Title_DirtyBlob|Title_NullMeta|Title_NoMetaPerm','Title/SG.xml')");
    exec(db, "INSERT INTO TitleGroupInfo VALUES(1,'G_1','SG_1','Title/G.xml')");
    try (Connection conn = db.open()) {
      QuestAuxiliaryDao.ensureExtSchema(conn);
    }
  }

  private static void insertTitle(Database db, String titleId, String xml) throws Exception {
    try (Connection conn = db.open();
        var defPs =
            conn.prepareStatement(
                "INSERT INTO quest_title_definition(title_id, definition_xml) VALUES(?,?)");
        var ownPs =
            conn.prepareStatement(
                "INSERT INTO character_quest_title(character_id, title_id, source_quest)"
                    + " VALUES(1, ?, 'Q_TEST')")) {
      defPs.setString(1, titleId);
      defPs.setString(2, xml);
      defPs.executeUpdate();
      ownPs.setString(1, titleId);
      ownPs.executeUpdate();
    }
  }

  private static void expectEquipRejected(Database db, int slot, String titleId) {
    boolean rejected = false;
    try {
      TitleSelection.setAt(db, 1L, slot, titleId, BASE_NOW);
    } catch (IllegalArgumentException expected) {
      rejected = true;
    }
    check(rejected, "佩戴已失效或 fail-closed 称号必须被拒绝: " + titleId);
  }

  private static void testNegativeExpiresAtFailClosed(Path tempDir) throws Exception {
    Path dbPath = tempDir.resolve("neg-expiry.db");
    try (Database db = openSoloDb(dbPath)) {
      seedSchema(db);
      insertTitle(db, "Title_Neg1", XML_PERM_NO_PERIOD);
      insertTitle(db, "Title_Neg100", XML_TIMED_7_DAYS);
      exec(
          db,
          "INSERT INTO character_quest_title_meta(character_id, title_id, event_options, expires_at)"
              + " VALUES(1, 'Title_Neg1', '', -1),(1, 'Title_Neg100', '', -100)");

      var evalNeg1 = TitleSelection.evaluateTitle(XML_PERM_NO_PERIOD, -1L, BASE_NOW);
      var evalNeg100 = TitleSelection.evaluateTitle(XML_TIMED_7_DAYS, -100L, BASE_NOW);
      check(
          evalNeg1.expiresAt() == TitleLifecycle.MISSING_TIMED_EXPIRY && !evalNeg1.active(),
          "expires_at=-1 必须 fail-closed 返回 -1 且 inactive");
      check(
          evalNeg100.expiresAt() == TitleLifecycle.MISSING_TIMED_EXPIRY && !evalNeg100.active(),
          "expires_at=-100 必须 fail-closed 返回 -1 且 inactive");

      check(!TitleSelection.isOwnedActiveAt(db, 1L, "Title_Neg1", BASE_NOW), "Title_Neg1 不应有效");
      check(!TitleSelection.isOwnedActiveAt(db, 1L, "Title_Neg100", BASE_NOW), "Title_Neg100 不应有效");
      expectEquipRejected(db, 0, "Title_Neg1");
      expectEquipRejected(db, 1, "Title_Neg100");

      long oidNeg1 =
          queryLong(db, "SELECT oid FROM character_quest_title WHERE title_id='Title_Neg1'");
      long oidNeg100 =
          queryLong(db, "SELECT oid FROM character_quest_title WHERE title_id='Title_Neg100'");
      exec(
          db,
          "INSERT INTO p4_selected_title(character_id, slot, oid) VALUES(1, 0, "
              + oidNeg1
              + "),(1, 1, "
              + oidNeg100
              + ")");

      var summary = TitleSelection.bonusSummary(db, 1L, BASE_NOW);
      check(
          summary.equipped().isEmpty()
              && summary.totalBonuses().isEmpty()
              && summary.expiredUnequipped().equals(List.of("Title_Neg1", "Title_Neg100")),
          "已写入槽位的负值时间戳称号必须自动卸下且属性加成为零");
      check(
          RoleSnapshotProjector.activeOwnedTitles(db, 1L, BASE_NOW).isEmpty(),
          "快照投影必须排除负值时间戳称号");
    }
    System.out.println("PASS 负值时间戳(-1/-100) fail-closed 拒绝佩戴、零属性与快照过滤");
  }

  private static void testNonStandardPeriodOptionFailClosed(Path tempDir) throws Exception {
    Path dbPath = tempDir.resolve("nonstd-period.db");
    try (Database db = openSoloDb(dbPath)) {
      seedSchema(db);
      insertTitle(db, "Title_NonStdHours", XML_TIMED_NONSTANDARD_HOURS);
      insertTitle(db, "Title_PeriodStatusOnly", XML_TIMED_STATUS_ONLY_PERIOD);

      var hoursDef = TitleLifecycle.parseDefinition(XML_TIMED_NONSTANDARD_HOURS);
      var statusOnlyDef = TitleLifecycle.parseDefinition(XML_TIMED_STATUS_ONLY_PERIOD);
      check(
          hoursDef.hasNonEmptyPeriodOption() && hoursDef.isTimedDefinition(),
          "非标准 <PeriodOption><Hours>24</Hours>...</PeriodOption> 必须识别为限时定义");
      check(
          statusOnlyDef.hasNonEmptyPeriodOption() && statusOnlyDef.isTimedDefinition(),
          "仅含 <Status> 的非空 <PeriodOption> 必须识别为限时定义");

      var evalHours = TitleSelection.evaluateTitle(XML_TIMED_NONSTANDARD_HOURS, null, BASE_NOW);
      var evalStatusOnly =
          TitleSelection.evaluateTitle(XML_TIMED_STATUS_ONLY_PERIOD, null, BASE_NOW);
      check(
          evalHours.expiresAt() == TitleLifecycle.MISSING_TIMED_EXPIRY && !evalHours.active(),
          "缺元数据的非标准 Hours PeriodOption 必须 fail-closed");
      check(
          evalStatusOnly.expiresAt() == TitleLifecycle.MISSING_TIMED_EXPIRY
              && !evalStatusOnly.active(),
          "缺元数据的纯 Status PeriodOption 必须 fail-closed");

      check(
          !TitleSelection.isOwnedActiveAt(db, 1L, "Title_NonStdHours", BASE_NOW),
          "缺元数据的 Title_NonStdHours 不应有效");
      check(
          !TitleSelection.isOwnedActiveAt(db, 1L, "Title_PeriodStatusOnly", BASE_NOW),
          "缺元数据的 Title_PeriodStatusOnly 不应有效");
      expectEquipRejected(db, 0, "Title_NonStdHours");
      expectEquipRejected(db, 1, "Title_PeriodStatusOnly");

      long oidHours =
          queryLong(db, "SELECT oid FROM character_quest_title WHERE title_id='Title_NonStdHours'");
      exec(db, "INSERT INTO p4_selected_title(character_id, slot, oid) VALUES(1, 0, " + oidHours + ")");
      var summary = TitleSelection.bonusSummary(db, 1L, BASE_NOW);
      check(
          summary.equipped().isEmpty()
              && summary.totalBonuses().isEmpty()
              && summary.expiredUnequipped().equals(List.of("Title_NonStdHours")),
          "缺元数据非标准 PeriodOption 称号必须自动卸下且零属性");
      check(
          RoleSnapshotProjector.activeOwnedTitles(db, 1L, BASE_NOW).isEmpty(),
          "快照投影必须排除缺元数据的非标准 PeriodOption 称号");
    }
    System.out.println("PASS 非空非标准 PeriodOption 缺失元数据 fail-closed 判定");
  }

  private static void testUpsertMetaRejectsNegativeExpiry(Path tempDir) throws Exception {
    Path dbPath = tempDir.resolve("upsert-guard.db");
    try (Database db = openSoloDb(dbPath)) {
      seedSchema(db);
      try (Connection conn = db.open()) {
        boolean rejectedMinus1 = false;
        try {
          TitleLifecycle.upsertMeta(conn, 1L, "Title_Perm", List.of(), -1L);
        } catch (IllegalArgumentException expected) {
          rejectedMinus1 = true;
        }
        check(rejectedMinus1, "upsertMeta 必须拒绝写入 -1L");

        boolean rejectedMinus100 = false;
        try {
          TitleLifecycle.upsertMeta(conn, 1L, "Title_Perm", List.of("E1"), -100L);
        } catch (IllegalArgumentException expected) {
          rejectedMinus100 = true;
        }
        check(rejectedMinus100, "upsertMeta 必须拒绝写入 -100L");

        TitleLifecycle.upsertMeta(conn, 1L, "Title_Perm", List.of(), 0L);
        TitleLifecycle.upsertMeta(conn, 1L, "Title_7Days", List.of(), BASE_NOW + 604_800L);
      }
      check(
          queryLong(db, "SELECT count(*) FROM character_quest_title_meta") == 2L,
          "仅合法的 0L 与正值时间戳允许写入 character_quest_title_meta");
      check(
          queryLong(
                  db,
                  "SELECT expires_at FROM character_quest_title_meta WHERE title_id='Title_Perm'")
              == 0L,
          "永久称号 0L 写入应保留");
    }
    System.out.println("PASS upsertMeta 拒绝负值时间戳且允许 0L 与正值写入");
  }

  private static void testPermanentAndValidTimedRegression(Path tempDir) throws Exception {
    Path dbPath = tempDir.resolve("valid-regression.db");
    long sevenDaysLater = BASE_NOW + 7L * 86400L;
    try (Database db = openSoloDb(dbPath)) {
      seedSchema(db);
      insertTitle(db, "Title_Perm", XML_PERM_NO_PERIOD);
      insertTitle(db, "Title_EmptyPeriod", XML_PERM_EMPTY_PERIOD);
      insertTitle(db, "Title_BlankPeriod", XML_PERM_BLANK_PERIOD);
      insertTitle(db, "Title_7Days", XML_TIMED_7_DAYS);
      exec(
          db,
          "INSERT INTO character_quest_title_meta(character_id, title_id, event_options, expires_at)"
              + " VALUES(1, 'Title_Perm', '', 0),(1, 'Title_7Days', '', "
              + sevenDaysLater
              + ")");

      check(
          !TitleLifecycle.parseDefinition(XML_PERM_EMPTY_PERIOD).hasNonEmptyPeriodOption()
              && !TitleLifecycle.parseDefinition(XML_PERM_EMPTY_PERIOD).isTimedDefinition(),
          "空 <PeriodOption/> 必须保持永久定义");
      check(
          !TitleLifecycle.parseDefinition(XML_PERM_BLANK_PERIOD).hasNonEmptyPeriodOption()
              && !TitleLifecycle.parseDefinition(XML_PERM_BLANK_PERIOD).isTimedDefinition(),
          "仅含空白字符的 <PeriodOption>   </PeriodOption> 必须保持永久定义");

      TitleSelection.setAt(db, 1L, 0, "Title_Perm", BASE_NOW);
      TitleSelection.setAt(db, 1L, 1, "Title_EmptyPeriod", BASE_NOW);
      TitleSelection.setAt(db, 1L, 2, "Title_BlankPeriod", BASE_NOW);
      TitleSelection.setAt(db, 1L, 3, "Title_7Days", BASE_NOW);

      var summaryActive = TitleSelection.bonusSummary(db, 1L, BASE_NOW + 100L);
      check(
          summaryActive.equipped().size() == 4
              && Double.compare(summaryActive.totalBonuses().get("AttackPower"), 285.0) == 0,
          "永久称号(含 0L/空 PeriodOption/空白 PeriodOption)与 7 天限时称号应正常累加属性");
      check(
          RoleSnapshotProjector.activeOwnedTitles(db, 1L, BASE_NOW + 100L).size() == 4,
          "快照投影应保留全部 4 个有效称号");

      var summaryAfter7Days = TitleSelection.bonusSummary(db, 1L, sevenDaysLater);
      check(
          summaryAfter7Days.equipped().size() == 3
              && summaryAfter7Days.expiredUnequipped().equals(List.of("Title_7Days"))
              && Double.compare(summaryAfter7Days.totalBonuses().get("AttackPower"), 185.0) == 0,
          "7 天限时称号到期后应自动卸下，3 个永久称号保持有效");
    }
    System.out.println("PASS 空/空白 PeriodOption 永久称号与正常 7 天限时称号回归通过");
  }

  private static void testNonIntegerDirtyExpiryFailClosedAndSelfHeal(Path tempDir)
      throws Exception {
    Path dbPath = tempDir.resolve("dirty-expiry.db");
    String[] titles = {
      "Title_DirtyInvalid",
      "Title_DirtyEmpty",
      "Title_DirtyReal",
      "Title_DirtySuffix",
      "Title_DirtyBlob"
    };
    String[] rawSqlLiterals = {"'invalid'", "''", "0.5", "'9999999999abc'", "X'0102'"};
    try (Database db = openSoloDb(dbPath)) {
      seedSchema(db);
      for (int i = 0; i < titles.length; i++) {
        insertTitle(db, titles[i], XML_PERM_NO_PERIOD);
        exec(
            db,
            "INSERT INTO character_quest_title_meta(character_id, title_id, event_options,"
                + " expires_at) VALUES(1, '"
                + titles[i]
                + "', '', "
                + rawSqlLiterals[i]
                + ")");
        check(
            !TitleSelection.isOwnedActiveAt(db, 1L, titles[i], BASE_NOW),
            "非整型脏值 expires_at 必须 fail-closed: " + titles[i]);
        expectEquipRejected(db, i, titles[i]);
        long oid =
            queryLong(
                db, "SELECT oid FROM character_quest_title WHERE title_id='" + titles[i] + "'");
        exec(
            db,
            "INSERT INTO p4_selected_title(character_id, slot, oid) VALUES(1, "
                + i
                + ", "
                + oid
                + ")");
      }

      var summary = TitleSelection.bonusSummary(db, 1L, BASE_NOW);
      check(
          summary.equipped().isEmpty()
              && summary.totalBonuses().isEmpty()
              && summary.expiredUnequipped().equals(List.of(titles)),
          "非整型脏值称号必须自动卸下且属性加成为零");
      check(
          RoleSnapshotProjector.activeOwnedTitleViews(db, 1L, BASE_NOW).isEmpty(),
          "RoleSnapshotProjector 必须过滤全部非整型脏值称号");

      long expectedExpiry = BASE_NOW + 3600L;
      for (String titleId : titles) {
        long renewed = TitleSelection.renewAt(db, 1L, titleId, 3600L, BASE_NOW);
        check(renewed == expectedExpiry, "脏值续期必须从 nowEpochSec 叠加而非固化永久 0L: " + titleId);
        check(
            "integer"
                .equals(
                    queryString(
                        db,
                        "SELECT typeof(expires_at) FROM character_quest_title_meta WHERE title_id='"
                            + titleId
                            + "'")),
            "续期后库中列必须覆写为 integer 存储类型: " + titleId);
        check(
            queryLong(
                    db,
                    "SELECT expires_at FROM character_quest_title_meta WHERE title_id='"
                        + titleId
                        + "'")
                == expectedExpiry,
            "续期后库中时间戳必须等于 BASE_NOW + 3600: " + titleId);
        check(
            TitleSelection.isOwnedActiveAt(db, 1L, titleId, BASE_NOW),
            "续期自愈后称号应恢复有效: " + titleId);
      }
      check(
          RoleSnapshotProjector.activeOwnedTitleViews(db, 1L, BASE_NOW).size() == titles.length,
          "续期自愈后 RoleSnapshotProjector 应投影全部恢复有效的称号");
    }
    System.out.println("PASS 非整型脏值(TEXT/REAL/BLOB) fail-closed、自动卸下与续期自愈");
  }

  private static void testNullableMetaNullConsistencyAndSelfHeal(Path tempDir) throws Exception {
    Path dbPath = tempDir.resolve("nullable-meta.db");
    try (Database db = openSoloDb(dbPath)) {
      seedSchema(db);
      exec(db, "DROP TABLE character_quest_title_meta");
      exec(
          db,
          "CREATE TABLE character_quest_title_meta("
              + "character_id INTEGER NOT NULL,"
              + "title_id TEXT NOT NULL,"
              + "event_options TEXT NOT NULL DEFAULT '',"
              + "expires_at INTEGER,"
              + "PRIMARY KEY(character_id, title_id))");
      insertTitle(db, "Title_NullMeta", XML_PERM_NO_PERIOD);
      insertTitle(db, "Title_NoMetaPerm", XML_PERM_NO_PERIOD);
      exec(
          db,
          "INSERT INTO character_quest_title_meta(character_id, title_id, event_options,"
              + " expires_at) VALUES(1, 'Title_NullMeta', '', NULL)");

      check(
          !TitleSelection.isOwnedActiveAt(db, 1L, "Title_NullMeta", BASE_NOW),
          "可空表 expires_at IS NULL 的元数据行必须由 TitleSelection 判为 fail-closed");
      check(
          TitleSelection.isOwnedActiveAt(db, 1L, "Title_NoMetaPerm", BASE_NOW),
          "无元数据行的永久称号必须保持有效");
      expectEquipRejected(db, 0, "Title_NullMeta");

      long oidNull =
          queryLong(db, "SELECT oid FROM character_quest_title WHERE title_id='Title_NullMeta'");
      exec(
          db,
          "INSERT INTO p4_selected_title(character_id, slot, oid) VALUES(1, 0, " + oidNull + ")");
      var summary = TitleSelection.bonusSummary(db, 1L, BASE_NOW);
      check(
          summary.equipped().isEmpty()
              && summary.totalBonuses().isEmpty()
              && summary.expiredUnequipped().equals(List.of("Title_NullMeta")),
          "可空表 NULL 脏行已佩戴时必须自动卸下且属性为零");

      var views = RoleSnapshotProjector.activeOwnedTitleViews(db, 1L, BASE_NOW);
      check(
          views.size() == 1
              && "Title_NoMetaPerm".equals(views.get(0).id())
              && views.get(0).permanent(),
          "RoleSnapshotProjector 必须与 TitleSelection 一致过滤 NULL 脏行并保留无元数据永久称号");

      long expectedExpiry = BASE_NOW + 3600L;
      long renewed = TitleSelection.renewAt(db, 1L, "Title_NullMeta", 3600L, BASE_NOW);
      check(renewed == expectedExpiry, "NULL 脏行续期必须自愈为 BASE_NOW + 3600");
      check(
          "integer"
              .equals(
                  queryString(
                      db,
                      "SELECT typeof(expires_at) FROM character_quest_title_meta"
                          + " WHERE title_id='Title_NullMeta'")),
          "NULL 脏行续期后存储类型必须变为 integer");
      var viewsAfterHeal = RoleSnapshotProjector.activeOwnedTitleViews(db, 1L, BASE_NOW);
      check(viewsAfterHeal.size() == 2, "NULL 脏行自愈后两端快照应一致包含该称号");
    }
    System.out.println("PASS 可空表 expires_at IS NULL 两端一致 fail-closed 与续期自愈");
  }

  public static void main(String[] args) throws Exception {
    Path tempDir = Files.createTempDirectory("title-lifecycle-fail-closed-");
    try {
      testNegativeExpiresAtFailClosed(tempDir);
      testNonStandardPeriodOptionFailClosed(tempDir);
      testUpsertMetaRejectsNegativeExpiry(tempDir);
      testPermanentAndValidTimedRegression(tempDir);
      testNonIntegerDirtyExpiryFailClosedAndSelfHeal(tempDir);
      testNullableMetaNullConsistencyAndSelfHeal(tempDir);
      System.out.println("ALL TITLE LIFECYCLE FAIL-CLOSED REGRESSION CHECKS PASSED");
    } finally {
      try (var stream = Files.walk(tempDir)) {
        stream.sorted(Comparator.reverseOrder()).forEach(path -> path.toFile().delete());
      }
    }
  }
}
