/* 【模块职责】隔离验证教程只读查询无写事务复用及复活事务异常回滚保留主因。
 * 【上游入口与下游输出】独立运行于临时 SQLite 目录；直接调用 CharacterTutorialDao、ReviveDao 与 DatabaseLease。
 * 【线程模型与不变量】覆盖只读快照、Netty 事件循环连接与语句缓存复用及触发器中止后的 suppressed 异常链。
 * 【安全修改指南（供人类与轻量 AI 阅读）】变更教程读取或复活事务回滚逻辑后必须运行本测试确认全部断言通过。
 */

package org.jfzr.hardening;

import io.netty.channel.DefaultEventLoop;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.Set;
import org.jfzr.balance.SoloBalance;
import org.jfzr.data.Database;
import org.jfzr.data.dao.CharacterTutorialDao;
import org.jfzr.data.dao.ReviveDao;

public final class L130RollbackAndReadOnlyDaoTest {
  private static int checks = 0;

  private L130RollbackAndReadOnlyDaoTest() {}

  public static void main(String[] args) throws Exception {
    Path root = Files.createTempDirectory("jfzr-l130-readonly-rollback-");
    try {
      verifyTutorialReadOnlySnapshotAndReuse(root);
      verifyReviveRollbackPreservesPrimaryCause(root);
      verifyReviveNormalDeductionAndRejections(root);
    } finally {
      deleteTree(root);
    }
    System.out.println("L130RollbackAndReadOnlyDaoTest PASS (" + checks + " checks)");
  }

  private static void verifyTutorialReadOnlySnapshotAndReuse(Path root) throws Exception {
    Path dbPath = root.resolve("tutorial.db");
    try (Database writable = new Database(dbPath.toString())) {
      seedTutorialTables(writable);
      verifyNettyLoopLeaseReuse(writable);
    }
    try (Database snapshot = Database.readOnlySnapshot(dbPath, SoloBalance.VANILLA)) {
      CharacterTutorialDao dao = new CharacterTutorialDao(snapshot);
      CharacterTutorialDao.State first = dao.state(101L);
      CharacterTutorialDao.State second = dao.state(101L);
      assertExpectedTutorialState(first, "read-only snapshot first read");
      check(first.equals(second), "read-only snapshot repeated reads stay consistent");
    }
  }

  private static void seedTutorialTables(Database db) throws SQLException {
    try (Connection conn = db.open();
        Statement st = conn.createStatement()) {
      st.execute(
          "CREATE TABLE character_progress("
              + "character_id INTEGER PRIMARY KEY, tutorial_done INTEGER NOT NULL DEFAULT 0)");
      st.execute(
          "CREATE TABLE tutorial_progress_marker("
              + "tutorial_id TEXT PRIMARY KEY, enabled INTEGER NOT NULL DEFAULT 1)");
      st.execute(
          "CREATE TABLE character_tutorial_state("
              + "character_id INTEGER NOT NULL, tutorial_id TEXT NOT NULL,"
              + " PRIMARY KEY(character_id, tutorial_id))");
      st.execute("INSERT INTO character_progress(character_id, tutorial_done) VALUES(101, 1)");
      st.execute(
          "INSERT INTO tutorial_progress_marker(tutorial_id, enabled)"
              + " VALUES('MarkerEnabled', 1), ('MarkerDisabled', 0)");
      st.execute(
          "INSERT INTO character_tutorial_state(character_id, tutorial_id)"
              + " VALUES(101, 'ReportedExtra')");
    }
  }

  private static void verifyNettyLoopLeaseReuse(Database db) throws Exception {
    CharacterTutorialDao dao = new CharacterTutorialDao(db);
    DefaultEventLoop loop = new DefaultEventLoop();
    try {
      long hitsBefore = db.statementCacheHits();
      CharacterTutorialDao.State first = loop.submit(() -> dao.state(101L)).get();
      int[] afterFirst = db.openLeaseCounts();
      CharacterTutorialDao.State second = loop.submit(() -> dao.state(101L)).get();
      int[] afterSecond = db.openLeaseCounts();
      long hitsAfter = db.statementCacheHits();

      assertExpectedTutorialState(first, "netty loop first read");
      check(first.equals(second), "netty loop repeated reads return identical state");
      check(afterFirst[0] == 0 && afterFirst[1] == 1, "lease parked reusable reader after 1st read");
      check(afterFirst[2] == 3, "all 3 tutorial SELECT PreparedStatements cached");
      check(afterSecond[0] == 0 && afterSecond[1] == 1, "lease stayed reusable after 2nd read");
      check(hitsAfter - hitsBefore >= 3, "2nd read hit all 3 cached PreparedStatements");
    } finally {
      loop.shutdownGracefully().syncUninterruptibly();
    }
  }

  private static void assertExpectedTutorialState(CharacterTutorialDao.State state, String label) {
    check(state.tutorialDone(), label + ": tutorialDone=true");
    check(
        state.managed().equals(Set.of("MarkerEnabled", "MarkerDisabled")),
        label + ": managed markers match");
    check(
        state.markers().equals(Set.of("MarkerEnabled", "ReportedExtra")),
        label + ": synthesized markers match");
  }

  private static void verifyReviveRollbackPreservesPrimaryCause(Path root) throws Exception {
    Path dbPath = root.resolve("revive-rollback.db");
    try (Database db = new Database(dbPath.toString(), SoloBalance.VANILLA)) {
      seedReviveTables(db, 201L, 1, 0);
      try (Connection conn = db.open();
          Statement st = conn.createStatement()) {
        st.execute(
            "CREATE TRIGGER trg_abort_revive_update BEFORE UPDATE ON game_character "
                + "BEGIN SELECT RAISE(ROLLBACK, 'primary_trigger_rollback_error'); END");
      }

      ReviveDao dao = new ReviveDao(db);
      IllegalStateException thrown = null;
      try {
        dao.claim(201L, "run-trigger-abort", 1L);
      } catch (IllegalStateException ex) {
        thrown = ex;
      }

      check(thrown != null, "ReviveDao.claim throws IllegalStateException on SQL failure");
      Throwable cause = thrown.getCause();
      check(cause instanceof SQLException, "primary cause is SQLException");
      check(
          cause.getMessage() != null
              && cause.getMessage().contains("primary_trigger_rollback_error"),
          "primary trigger SQLException is preserved instead of overwritten by rollback error");
      Throwable[] suppressed = cause.getSuppressed();
      check(suppressed.length >= 1, "secondary rollback exception is attached to suppressed");
      check(
          suppressed[0] instanceof SQLException,
          "suppressed rollback failure is SQLException");
    }
  }

  private static void verifyReviveNormalDeductionAndRejections(Path root) throws Exception {
    Path dbPath = root.resolve("revive-normal.db");
    SoloBalance soloEnabled = new SoloBalance(true, 12, 8, 12, 2, 12, 300);
    try (Database db = new Database(dbPath.toString(), soloEnabled)) {
      seedReviveTables(db, 301L, 1, 1);
      ReviveDao dao = new ReviveDao(db);

      ReviveDao.Receipt free1 = dao.claim(301L, "run-normal", 1L);
      check(free1.equals(new ReviveDao.Receipt(true, 1, 1, 1)), "1st free allowance claim");

      ReviveDao.Receipt dup = dao.claim(301L, "run-normal", 1L);
      check(dup.equals(new ReviveDao.Receipt(false, 1, 1, 1)), "duplicate death ordinal rejected");

      ReviveDao.Receipt free2 = dao.claim(301L, "run-normal", 2L);
      check(free2.equals(new ReviveDao.Receipt(true, 0, 1, 1)), "2nd free allowance claim");

      ReviveDao.Receipt daily = dao.claim(301L, "run-normal", 3L);
      check(daily.equals(new ReviveDao.Receipt(true, 0, 0, 1)), "daily stone claim");

      ReviveDao.Receipt owned = dao.claim(301L, "run-normal", 4L);
      check(owned.equals(new ReviveDao.Receipt(true, 0, 0, 0)), "owned stone claim");

      ReviveDao.Receipt exhausted = dao.claim(301L, "run-normal", 5L);
      check(exhausted.equals(new ReviveDao.Receipt(false, 0, 0, 0)), "exhausted quota rejected");
    }
  }

  private static void seedReviveTables(Database db, long charId, int daily, int owned)
      throws SQLException {
    try (Connection conn = db.open();
        Statement st = conn.createStatement()) {
      st.execute(
          "CREATE TABLE game_character("
              + "id INTEGER PRIMARY KEY,"
              + " revive_stone_daily INTEGER NOT NULL DEFAULT 0,"
              + " revive_stone INTEGER NOT NULL DEFAULT 0)");
      st.execute(
          "CREATE TABLE solo_revive_history("
              + "character_id INTEGER NOT NULL,"
              + " run_id TEXT NOT NULL,"
              + " death_ordinal INTEGER NOT NULL,"
              + " source TEXT NOT NULL,"
              + " PRIMARY KEY(character_id, run_id, death_ordinal))");
      st.execute(
          "INSERT INTO game_character(id, revive_stone_daily, revive_stone) VALUES("
              + charId
              + ", "
              + daily
              + ", "
              + owned
              + ")");
    }
  }

  private static void check(boolean condition, String label) {
    if (!condition) {
      throw new AssertionError("FAIL: " + label);
    }
    checks++;
  }

  private static void deleteTree(Path root) {
    try (var walk = Files.walk(root)) {
      walk.sorted((a, b) -> b.compareTo(a))
          .forEach(
              path -> {
                try {
                  Files.deleteIfExists(path);
                } catch (Exception ignored) {
                  // Best-effort cleanup of temp test directory.
                }
              });
    } catch (Exception ignored) {
      // Best-effort cleanup of temp test directory.
    }
  }
}
