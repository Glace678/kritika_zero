/* 【模块职责】验证 CharacterDao 删除截止时间查询在合法值与故障场景下的契约行为。
 * 【上游入口与下游输出】使用临时合成 SQLite 数据库调用 CharacterDao，不触碰真实存档或网络。
 * 【线程模型与不变量】无删除标记与空串保持返回 null 语义；SQL 故障与损坏时间必须抛 IllegalStateException。
 * 【安全修改指南（供人类与轻量 AI 阅读）】仅在临时目录创建与清理合成库，不得连接生产数据库。
 */

package org.jfzr.data.dao;

import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.SQLException;
import java.sql.Statement;
import java.time.LocalDateTime;
import java.time.format.DateTimeParseException;
import org.jfzr.data.Database;

public final class CharacterDeletionDeadlineRegression {
  private CharacterDeletionDeadlineRegression() {}

  public static void main(String[] args) throws Exception {
    Path workDir = args.length > 0
        ? Path.of(args[0]).toAbsolutePath()
        : Files.createTempDirectory("character-deletion-deadline-");
    boolean ownDir = args.length == 0;
    Path fixture = workDir.resolve("character-deletion-deadline.fixture.db");
    Path missingTableFixture = workDir.resolve("character-deletion-missing-table.fixture.db");
    try {
      checkDeadlineStates(fixture);
      checkMissingTableFault(missingTableFixture);
      System.out.println("CHARACTER_DELETION_DEADLINE_OK: null, blank, missing, future, past, malformed, missing-table");
    } finally {
      deleteDbFiles(fixture);
      deleteDbFiles(missingTableFixture);
      if (ownDir) {
        Files.deleteIfExists(workDir);
      }
    }
  }

  private static void checkDeadlineStates(Path fixture) throws Exception {
    try (var db = new Database(fixture.toString())) {
      seedSchemaAndRows(db);
      CharacterDao dao = new CharacterDao(db);

      assertNoDeadline(dao, "acc1", "active_null", "NULL delete_at");
      assertNoDeadline(dao, "acc1", "active_blank", "blank delete_at");
      assertNoDeadline(dao, "acc1", "no_such_role", "missing character");

      require(dao.isDeletePending("acc1", "pending_future"), "future delete_at must be pending");
      require(!dao.isDeleteExpired("acc1", "pending_future"), "future delete_at must not be expired");
      long remaining = dao.deleteRemainingSeconds("acc1", "pending_future");
      require(remaining > 0L && remaining <= 7200L, "future remaining seconds out of range: " + remaining);

      require(!dao.isDeletePending("acc1", "expired_past"), "past delete_at must not be pending");
      require(dao.isDeleteExpired("acc1", "expired_past"), "past delete_at must be expired");
      require(dao.deleteRemainingSeconds("acc1", "expired_past") == 0L, "past remaining seconds must be 0");

      assertThrowsIllegalState(
          () -> dao.isDeletePending("acc1", "corrupted_time"),
          DateTimeParseException.class,
          "isDeletePending malformed timestamp");
      assertThrowsIllegalState(
          () -> dao.isDeleteExpired("acc1", "corrupted_time"),
          DateTimeParseException.class,
          "isDeleteExpired malformed timestamp");
      assertThrowsIllegalState(
          () -> dao.deleteRemainingSeconds("acc1", "corrupted_time"),
          DateTimeParseException.class,
          "deleteRemainingSeconds malformed timestamp");
    }
  }

  private static void checkMissingTableFault(Path fixture) throws Exception {
    try (var db = new Database(fixture.toString())) {
      CharacterDao dao = new CharacterDao(db);
      assertThrowsIllegalState(
          () -> dao.isDeletePending("acc1", "any"),
          SQLException.class,
          "isDeletePending missing table");
      assertThrowsIllegalState(
          () -> dao.isDeleteExpired("acc1", "any"),
          SQLException.class,
          "isDeleteExpired missing table");
      assertThrowsIllegalState(
          () -> dao.deleteRemainingSeconds("acc1", "any"),
          SQLException.class,
          "deleteRemainingSeconds missing table");
    }
  }

  private static void seedSchemaAndRows(Database db) throws SQLException {
    String future = LocalDateTime.now().plusHours(2).toString();
    String past = LocalDateTime.now().minusHours(2).toString();
    try (var connection = db.open(); Statement sql = connection.createStatement()) {
      sql.execute("CREATE TABLE account(id INTEGER PRIMARY KEY, login TEXT NOT NULL UNIQUE)");
      sql.execute(
          "CREATE TABLE game_character("
              + "id INTEGER PRIMARY KEY, account_id INTEGER NOT NULL, name TEXT NOT NULL, delete_at TEXT)");
      sql.execute("INSERT INTO account(id, login) VALUES (1, 'acc1')");
      sql.execute(
          "INSERT INTO game_character(id, account_id, name, delete_at) VALUES "
              + "(1, 1, 'active_null', NULL),"
              + "(2, 1, 'active_blank', '   '),"
              + "(3, 1, 'pending_future', '" + future + "'),"
              + "(4, 1, 'expired_past', '" + past + "'),"
              + "(5, 1, 'corrupted_time', 'not-a-timestamp')");
    }
  }

  private static void assertNoDeadline(
      CharacterDao dao, String login, String characterName, String label) {
    require(!dao.isDeletePending(login, characterName), label + " must not be pending");
    require(!dao.isDeleteExpired(login, characterName), label + " must not be expired");
    require(dao.deleteRemainingSeconds(login, characterName) == 0L, label + " remaining seconds must be 0");
  }

  private static void assertThrowsIllegalState(
      Runnable action, Class<? extends Throwable> expectedCause, String label) {
    try {
      action.run();
    } catch (IllegalStateException expected) {
      if (!expectedCause.isInstance(expected.getCause())) {
        throw new AssertionError(label + " unexpected cause: " + expected.getCause(), expected);
      }
      return;
    }
    throw new AssertionError(label + " must throw IllegalStateException");
  }

  private static void deleteDbFiles(Path dbPath) throws Exception {
    Files.deleteIfExists(dbPath);
    Files.deleteIfExists(Path.of(dbPath + "-wal"));
    Files.deleteIfExists(Path.of(dbPath + "-shm"));
  }

  private static void require(boolean condition, String reason) {
    if (!condition) {
      throw new AssertionError(reason);
    }
  }
}
