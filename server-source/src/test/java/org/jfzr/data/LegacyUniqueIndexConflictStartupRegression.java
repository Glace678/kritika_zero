/* 【模块职责】验证存量账号大小写重名与活跃角色重名旧库在冷启动 applySchema() 时告警跳过唯一索引并在清理后自动补建。
 * 【上游入口与下游输出】独立 main 入口；操作临时目录 SQLite 库并调用 Database.applySchema()、AccountDao、LauncherAccounts 与 CharacterDao。
 * 【线程模型与不变量】冲突旧库冷启动不抛异常且幂等，不修改历史数据；干净库与冲突清理后自动建立全部三个唯一索引。
 * 【安全修改指南（供人类与轻量 AI 阅读）】仅使用临时合成库；保留 REPRO-3、REPRO-4、NEGATIVE-CONTROL-6 与冲突修复后补建索引四组断言。
 */
package org.jfzr.data;

import ch.qos.logback.classic.Level;
import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.List;
import org.jfzr.data.dao.AccountDao;
import org.jfzr.data.dao.CharacterDao;
import org.jfzr.launcher.LauncherAccounts;
import org.slf4j.LoggerFactory;

public final class LegacyUniqueIndexConflictStartupRegression {
  private static final String LEGACY_ACCOUNT_DDL =
      "CREATE TABLE account ("
          + "id INTEGER PRIMARY KEY AUTOINCREMENT,"
          + "login TEXT NOT NULL UNIQUE,"
          + "password_hash TEXT NOT NULL DEFAULT '',"
          + "publisher TEXT NOT NULL DEFAULT 'tencent',"
          + "banned INTEGER NOT NULL DEFAULT 0,"
          + "cash_point INTEGER NOT NULL DEFAULT 0,"
          + "created_at TEXT NOT NULL DEFAULT (datetime('now')),"
          + "last_login_at TEXT)";

  private static final String LEGACY_CHARACTER_DDL =
      "CREATE TABLE game_character ("
          + "id INTEGER PRIMARY KEY AUTOINCREMENT,"
          + "account_id INTEGER NOT NULL REFERENCES account(id) ON DELETE CASCADE,"
          + "slot_index INTEGER NOT NULL,"
          + "name TEXT NOT NULL,"
          + "class_id INTEGER NOT NULL DEFAULT 0,"
          + "level INTEGER NOT NULL DEFAULT 1,"
          + "exp INTEGER NOT NULL DEFAULT 0,"
          + "gold INTEGER NOT NULL DEFAULT 0,"
          + "dia INTEGER NOT NULL DEFAULT 0,"
          + "raw_blob BLOB,"
          + "part_head INTEGER NOT NULL DEFAULT 0,"
          + "part_upper INTEGER NOT NULL DEFAULT 0,"
          + "part_lower INTEGER NOT NULL DEFAULT 0,"
          + "part_hand INTEGER NOT NULL DEFAULT 0,"
          + "part_foot INTEGER NOT NULL DEFAULT 0,"
          + "part_face INTEGER NOT NULL DEFAULT 0,"
          + "part_eye INTEGER NOT NULL DEFAULT 0,"
          + "color_head INTEGER NOT NULL DEFAULT 0,"
          + "color_upper INTEGER NOT NULL DEFAULT 0,"
          + "color_lower INTEGER NOT NULL DEFAULT 0,"
          + "color_hand INTEGER NOT NULL DEFAULT 0,"
          + "color_foot INTEGER NOT NULL DEFAULT 0,"
          + "color_face INTEGER NOT NULL DEFAULT 0,"
          + "color_eye INTEGER NOT NULL DEFAULT 0,"
          + "gender INTEGER NOT NULL DEFAULT 0,"
          + "delete_at TEXT,"
          + "created_at TEXT NOT NULL DEFAULT (datetime('now')),"
          + "updated_at TEXT NOT NULL DEFAULT (datetime('now')),"
          + "UNIQUE(account_id, slot_index))";

  private LegacyUniqueIndexConflictStartupRegression() {}

  public static void main(String[] args) throws Exception {
    Path workDir =
        args.length > 0
            ? Path.of(args[0]).toAbsolutePath()
            : Files.createTempDirectory("legacy-unique-index-conflict-");
    boolean ownDir = args.length == 0;
    Path accountConflictDb = workDir.resolve("repro3-account-case-conflict.db");
    Path characterConflictDb = workDir.resolve("repro4-character-active-conflict.db");
    Path cleanControlDb = workDir.resolve("negative-control6-clean.db");
    Logger dbLogger = (Logger) LoggerFactory.getLogger(Database.class);
    ListAppender<ILoggingEvent> appender = new ListAppender<>();
    appender.start();
    dbLogger.addAppender(appender);
    try {
      verifyLegacyAccountCaseConflictAndHeal(accountConflictDb, appender);
      verifyLegacyActiveCharacterConflictAndHeal(characterConflictDb, appender);
      verifyCleanDatabaseIdempotencyAndSoftDelete(cleanControlDb);
      System.out.println(
          "LEGACY_UNIQUE_INDEX_CONFLICT_STARTUP_OK: repro3-account-conflict,"
              + " repro4-character-conflict, negative-control6-clean, conflict-heal");
    } finally {
      dbLogger.detachAppender(appender);
      appender.stop();
      deleteDbFiles(accountConflictDb);
      deleteDbFiles(characterConflictDb);
      deleteDbFiles(cleanControlDb);
      if (ownDir) {
        Files.deleteIfExists(workDir);
      }
    }
  }

  private static void verifyLegacyAccountCaseConflictAndHeal(
      Path fixture, ListAppender<ILoggingEvent> appender) throws Exception {
    try (Database db = new Database(fixture.toString())) {
      seedLegacyTables(db);
      executeSql(db, "INSERT INTO account(id, login) VALUES (1, 'Alice'), (2, 'alice')");

      // REPRO-3: cold start must succeed and remain idempotent without modifying legacy rows.
      appender.list.clear();
      db.applySchema();
      db.applySchema();

      requireWarnContains(
          appender.list, "idx_account_login_nocase", "table=account", "sample='alice'", "count=2");
      require(!hasIndex(db, "idx_account_login_nocase"), "conflicted account index must be skipped");
      require(hasIndex(db, "idx_character_active_name"), "unrelated character index must exist");
      require(
          hasIndex(db, "idx_character_active_name_nocase"),
          "unrelated character nocase index must exist");
      require(countAccounts(db) == 2, "legacy accounts must remain intact");

      verifyAccountAppLayerGuards(db);

      // After operator resolves conflict, next applySchema() must auto-create the unique index.
      executeSql(db, "UPDATE account SET login = 'alice_renamed' WHERE id = 2");
      db.applySchema();
      require(hasIndex(db, "idx_account_login_nocase"), "account index must auto-heal after cleanup");
      assertRawAccountInsertRejected(db, "ALICE");
    }
  }

  private static void verifyAccountAppLayerGuards(Database db) throws Exception {
    LauncherAccounts launcher = new LauncherAccounts(db);
    boolean registerRejected = false;
    try {
      launcher.register("ALICE", "secret123");
    } catch (IllegalArgumentException expected) {
      registerRejected = true;
    }
    require(registerRejected, "LauncherAccounts.register must reject case-variant duplicate");

    AccountDao dao = new AccountDao(db);
    AccountDao.Account existing = dao.findOrCreate("ALICE", "secret123");
    require(existing != null && countAccounts(db) == 2, "AccountDao must not insert duplicate");
  }

  private static void verifyLegacyActiveCharacterConflictAndHeal(
      Path fixture, ListAppender<ILoggingEvent> appender) throws Exception {
    try (Database db = new Database(fixture.toString())) {
      seedLegacyTables(db);
      executeSql(
          db,
          "INSERT INTO account(id, login) VALUES (1, 'acc_one'), (2, 'acc_two'), (3, 'acc_three')");
      executeSql(
          db,
          "INSERT INTO game_character(account_id, slot_index, name) VALUES"
              + " (1, 0, 'Hero'), (2, 0, 'Hero')");

      // REPRO-4: cold start must succeed and remain idempotent without modifying legacy rows.
      appender.list.clear();
      db.applySchema();
      db.applySchema();

      requireWarnContains(
          appender.list,
          "idx_character_active_name",
          "table=game_character",
          "sample='Hero'",
          "count=2");
      requireWarnContains(
          appender.list,
          "idx_character_active_name_nocase",
          "table=game_character",
          "sample='hero'",
          "count=2");
      require(hasIndex(db, "idx_account_login_nocase"), "clean account index must exist");
      require(!hasIndex(db, "idx_character_active_name"), "conflicted active index must be skipped");
      require(
          !hasIndex(db, "idx_character_active_name_nocase"),
          "conflicted active nocase index must be skipped");

      CharacterDao dao = new CharacterDao(db);
      require(dao.nameExists("Hero"), "nameExists must still detect exact duplicate");
      require(dao.nameExists("hero"), "nameExists must still detect case-variant duplicate");
      require(dao.create(3L, 0, "Hero", 1) == null, "CharacterDao.create must block duplicate");
      require(dao.create(3L, 0, "hero", 1) == null, "CharacterDao.create must block case variant");

      // Resolve conflict by renaming one duplicate row, then re-apply schema to auto-heal.
      executeSql(db, "UPDATE game_character SET name = 'Hero_2' WHERE account_id = 2");
      db.applySchema();
      require(
          hasIndex(db, "idx_character_active_name"),
          "idx_character_active_name must auto-heal after cleanup");
      require(
          hasIndex(db, "idx_character_active_name_nocase"),
          "idx_character_active_name_nocase must auto-heal after cleanup");
      assertRawCharacterInsertRejected(db, 3L, "Hero");
      assertRawCharacterInsertRejected(db, 3L, "hero");
    }
  }

  private static void verifyCleanDatabaseIdempotencyAndSoftDelete(Path fixture) throws Exception {
    try (Database db = new Database(fixture.toString())) {
      // NEGATIVE-CONTROL-6: clean DB with two consecutive applySchema() calls.
      db.applySchema();
      db.applySchema();

      require(hasIndex(db, "idx_account_login_nocase"), "clean DB must have account nocase index");
      require(hasIndex(db, "idx_character_active_name"), "clean DB must have active name index");
      require(
          hasIndex(db, "idx_character_active_name_nocase"),
          "clean DB must have active name nocase index");

      executeSql(db, "INSERT INTO account(id, login) VALUES (1, 'CleanUser'), (2, 'OtherUser')");
      assertRawAccountInsertRejected(db, "cleanuser");
      require(
          explainPlan(db, "SELECT id FROM account WHERE LOWER(login) = ?", "cleanuser")
              .contains("idx_account_login_nocase"),
          "account LOWER(login) lookup must use idx_account_login_nocase");

      executeSql(
          db,
          "INSERT INTO game_character(account_id, slot_index, name, delete_at) VALUES"
              + " (1, 0, 'SoftDup', '2026-01-01T00:00:00'),"
              + " (2, 0, 'SoftDup', '2026-01-01T00:00:00'),"
              + " (1, 1, 'ActiveHero', NULL)");
      // Soft-deleted duplicate names must not interfere with idempotent re-apply.
      db.applySchema();
      require(hasIndex(db, "idx_character_active_name"), "soft-delete must keep active index");
      assertRawCharacterInsertRejected(db, 2L, "ActiveHero");
      assertRawCharacterInsertRejected(db, 2L, "activehero");
    }
  }

  private static void requireWarnContains(List<ILoggingEvent> events, String... tokens) {
    for (ILoggingEvent event : events) {
      if (event.getLevel() != Level.WARN) {
        continue;
      }
      String msg = event.getFormattedMessage();
      boolean allMatch = true;
      for (String token : tokens) {
        if (!msg.contains(token)) {
          allMatch = false;
          break;
        }
      }
      if (allMatch) {
        return;
      }
    }
    throw new AssertionError("Expected WARN log containing: " + String.join(", ", tokens));
  }

  private static String explainPlan(Database db, String sql, String param) throws SQLException {
    StringBuilder plan = new StringBuilder();
    try (Connection conn = db.open();
        PreparedStatement ps = conn.prepareStatement("EXPLAIN QUERY PLAN " + sql)) {
      ps.setString(1, param);
      try (ResultSet rs = ps.executeQuery()) {
        while (rs.next()) {
          plan.append(rs.getString(4)).append('\n');
        }
      }
    }
    return plan.toString();
  }

  private static void seedLegacyTables(Database db) throws SQLException {
    try (Connection conn = db.open();
        Statement stmt = conn.createStatement()) {
      stmt.execute(LEGACY_ACCOUNT_DDL);
      stmt.execute(LEGACY_CHARACTER_DDL);
    }
  }

  private static void executeSql(Database db, String sql) throws SQLException {
    try (Connection conn = db.open();
        Statement stmt = conn.createStatement()) {
      stmt.execute(sql);
    }
  }

  private static int countAccounts(Database db) throws SQLException {
    try (Connection conn = db.open();
        Statement stmt = conn.createStatement();
        ResultSet rs = stmt.executeQuery("SELECT COUNT(*) FROM account")) {
      return rs.next() ? rs.getInt(1) : 0;
    }
  }

  private static boolean hasIndex(Database db, String indexName) throws SQLException {
    String sql = "SELECT 1 FROM sqlite_master WHERE type = 'index' AND name = ?";
    try (Connection conn = db.open();
        PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setString(1, indexName);
      try (ResultSet rs = ps.executeQuery()) {
        return rs.next();
      }
    }
  }

  private static void assertRawAccountInsertRejected(Database db, String login) {
    boolean rejected = false;
    try (Connection conn = db.open();
        PreparedStatement ps = conn.prepareStatement("INSERT INTO account(login) VALUES(?)")) {
      ps.setString(1, login);
      ps.executeUpdate();
    } catch (SQLException expected) {
      rejected = true;
    }
    require(rejected, "idx_account_login_nocase must reject raw duplicate login: " + login);
  }

  private static void assertRawCharacterInsertRejected(Database db, long accountId, String name) {
    boolean rejected = false;
    try (Connection conn = db.open();
        PreparedStatement ps =
            conn.prepareStatement(
                "INSERT INTO game_character(account_id, slot_index, name) VALUES(?, 0, ?)")) {
      ps.setLong(1, accountId);
      ps.setString(2, name);
      ps.executeUpdate();
    } catch (SQLException expected) {
      rejected = true;
    }
    require(rejected, "active character unique index must reject raw duplicate name: " + name);
  }

  private static void deleteDbFiles(Path dbFile) throws Exception {
    Files.deleteIfExists(dbFile);
    Files.deleteIfExists(Path.of(dbFile + "-wal"));
    Files.deleteIfExists(Path.of(dbFile + "-shm"));
  }

  private static void require(boolean condition, String message) {
    if (!condition) {
      throw new AssertionError(message);
    }
  }
}
