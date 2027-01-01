/* 【模块职责】验证旧版 game_character 缺 delete_at 列时，Database.applySchema() 自动补列并建唯一索引的迁移契约。
 * 【上游入口与下游输出】独立 main 入口；在临时 SQLite 数据库上调用 Database.applySchema() 与 CharacterDao，不触碰真实存档。
 * 【线程模型与不变量】补列与建索引位于同一事务内：正常旧库幂等升级且历史行 delete_at 为 NULL；存量重名冲突告警跳过唯一索引并在清理后自动补建。
 * 【安全修改指南（供人类与轻量 AI 阅读）】仅操作临时目录中的合成库；保留缺列升级、存量重名降级补建与大小写列名三组断言。
 */
package org.jfzr.data;

import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import org.jfzr.data.dao.CharacterDao;

public final class LegacyCharacterDeleteAtMigrationRegression {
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

  private static final String LEGACY_CHARACTER_COLUMNS =
      "id INTEGER PRIMARY KEY AUTOINCREMENT,"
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
          + "created_at TEXT NOT NULL DEFAULT (datetime('now')),"
          + "updated_at TEXT NOT NULL DEFAULT (datetime('now')),"
          + "UNIQUE(account_id, slot_index)";

  private LegacyCharacterDeleteAtMigrationRegression() {}

  public static void main(String[] args) throws Exception {
    Path workDir =
        args.length > 0
            ? Path.of(args[0]).toAbsolutePath()
            : Files.createTempDirectory("legacy-character-delete-at-");
    boolean ownDir = args.length == 0;
    Path legacyFixture = workDir.resolve("legacy-missing-delete-at.db");
    Path duplicateFixture = workDir.resolve("legacy-duplicate-active-name.db");
    Path uppercaseFixture = workDir.resolve("legacy-uppercase-delete-at.db");
    try {
      verifyLegacyUpgradeAndIdempotency(legacyFixture);
      verifyDuplicateActiveNameSkipsIndexAndAutoHeals(duplicateFixture);
      verifyUppercaseDeleteAtColumnIsNotDuplicated(uppercaseFixture);
      System.out.println(
          "LEGACY_CHARACTER_DELETE_AT_MIGRATION_OK: upgrade, null-active, dao-query,"
              + " unique-index, idempotent, duplicate-skip-and-heal, case-insensitive-column");
    } finally {
      deleteDbFiles(legacyFixture);
      deleteDbFiles(duplicateFixture);
      deleteDbFiles(uppercaseFixture);
      if (ownDir) {
        Files.deleteIfExists(workDir);
      }
    }
  }

  private static void verifyLegacyUpgradeAndIdempotency(Path fixture) throws Exception {
    try (Database db = new Database(fixture.toString())) {
      seedLegacySchema(db, false);
      insertAccount(db, 1L, "legacy_acc");
      insertAccount(db, 2L, "other_acc");
      insertLegacyCharacter(db, 1L, 0, "LegacyHero");

      require(columnType(db, "delete_at") == null, "legacy table must start without delete_at");
      require(!hasIndex(db, "idx_character_active_name"), "legacy table must start without index");

      db.applySchema();

      require("TEXT".equalsIgnoreCase(columnType(db, "delete_at")), "delete_at TEXT must be added");
      require(hasIndex(db, "idx_character_active_name"), "idx_character_active_name must exist");
      require(queryDeleteAt(db, "LegacyHero") == null, "existing row delete_at must be NULL");

      CharacterDao dao = new CharacterDao(db);
      CharacterDao.Character found = dao.findByLoginAndName("legacy_acc", "LegacyHero");
      require(found != null && "LegacyHero".equals(found.name()), "CharacterDao must read legacy row");
      require(!dao.isDeletePending("legacy_acc", "LegacyHero"), "legacy row must not be pending");
      require(!dao.isDeleteExpired("legacy_acc", "LegacyHero"), "legacy row must not be expired");
      require(dao.deleteRemainingSeconds("legacy_acc", "LegacyHero") == 0L, "remaining must be 0");

      assertRawDuplicateActiveInsertRejected(db, 2L, "LegacyHero");

      // Re-applying schema must remain idempotent.
      db.applySchema();
      require("TEXT".equalsIgnoreCase(columnType(db, "delete_at")), "delete_at must persist");
      require(hasIndex(db, "idx_character_active_name"), "index must persist on re-apply");
    }
  }

  private static void verifyDuplicateActiveNameSkipsIndexAndAutoHeals(Path fixture)
      throws Exception {
    try (Database db = new Database(fixture.toString())) {
      seedLegacySchema(db, false);
      insertAccount(db, 1L, "dup_acc_1");
      insertAccount(db, 2L, "dup_acc_2");
      insertLegacyCharacter(db, 1L, 0, "DupHero");
      insertLegacyCharacter(db, 2L, 0, "DupHero");

      // Legacy DB with duplicate active names must still boot and add delete_at, skipping unique
      // indexes with a WARN instead of aborting startup.
      db.applySchema();
      require("TEXT".equalsIgnoreCase(columnType(db, "delete_at")), "delete_at must be added");
      require(
          !hasIndex(db, "idx_character_active_name"),
          "conflicted idx_character_active_name must be skipped");
      require(
          !hasIndex(db, "idx_character_active_name_nocase"),
          "conflicted idx_character_active_name_nocase must be skipped");
      require(
          hasIndex(db, "idx_account_login_nocase"),
          "unrelated idx_account_login_nocase must still be created");

      // Once the legacy conflict is cleaned up, re-running applySchema() auto-creates the indexes.
      try (Connection conn = db.open();
          Statement stmt = conn.createStatement()) {
        stmt.execute("UPDATE game_character SET name = 'DupHero_2' WHERE account_id = 2");
      }
      db.applySchema();
      require(
          hasIndex(db, "idx_character_active_name"),
          "idx_character_active_name must be created once conflict is resolved");
      require(
          hasIndex(db, "idx_character_active_name_nocase"),
          "idx_character_active_name_nocase must be created once conflict is resolved");
    }
  }

  private static void verifyUppercaseDeleteAtColumnIsNotDuplicated(Path fixture) throws Exception {
    try (Database db = new Database(fixture.toString())) {
      seedLegacySchema(db, true);
      insertAccount(db, 1L, "upper_acc");
      insertAccount(db, 2L, "upper_acc_2");
      insertLegacyCharacter(db, 1L, 0, "UpperHero");

      db.applySchema();

      require("TEXT".equalsIgnoreCase(columnType(db, "delete_at")), "DELETE_AT must be recognized");
      require(hasIndex(db, "idx_character_active_name"), "index must be created for DELETE_AT");
      assertRawDuplicateActiveInsertRejected(db, 2L, "UpperHero");
    }
  }

  private static void seedLegacySchema(Database db, boolean withUppercaseDeleteAt)
      throws SQLException {
    String characterDdl =
        withUppercaseDeleteAt
            ? "CREATE TABLE game_character (DELETE_AT TEXT, " + LEGACY_CHARACTER_COLUMNS + ")"
            : "CREATE TABLE game_character (" + LEGACY_CHARACTER_COLUMNS + ")";
    try (Connection conn = db.open();
        Statement stmt = conn.createStatement()) {
      stmt.execute(LEGACY_ACCOUNT_DDL);
      stmt.execute(characterDdl);
    }
  }

  private static void insertAccount(Database db, long id, String login) throws SQLException {
    try (Connection conn = db.open();
        PreparedStatement ps = conn.prepareStatement("INSERT INTO account(id, login) VALUES(?, ?)")) {
      ps.setLong(1, id);
      ps.setString(2, login);
      ps.executeUpdate();
    }
  }

  private static void insertLegacyCharacter(Database db, long accountId, int slot, String name)
      throws SQLException {
    try (Connection conn = db.open();
        PreparedStatement ps =
            conn.prepareStatement(
                "INSERT INTO game_character(account_id, slot_index, name) VALUES(?, ?, ?)")) {
      ps.setLong(1, accountId);
      ps.setInt(2, slot);
      ps.setString(3, name);
      ps.executeUpdate();
    }
  }

  private static String columnType(Database db, String lowerColumnName) throws SQLException {
    String sql = "SELECT type FROM pragma_table_info('game_character') WHERE lower(name) = ?";
    try (Connection conn = db.open();
        PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setString(1, lowerColumnName);
      try (ResultSet rs = ps.executeQuery()) {
        return rs.next() ? rs.getString(1) : null;
      }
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

  private static String queryDeleteAt(Database db, String name) throws SQLException {
    String sql = "SELECT delete_at FROM game_character WHERE name = ?";
    try (Connection conn = db.open();
        PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setString(1, name);
      try (ResultSet rs = ps.executeQuery()) {
        require(rs.next(), "expected character row for " + name);
        return rs.getString(1);
      }
    }
  }

  private static void assertRawDuplicateActiveInsertRejected(
      Database db, long accountId, String name) {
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
    require(rejected, "idx_character_active_name must reject duplicate active name: " + name);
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
