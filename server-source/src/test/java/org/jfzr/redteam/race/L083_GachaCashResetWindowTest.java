/* 【模块职责】验证 L083 商城付费重置扭蛋板活动窗口防线在未开启、已过期、时钟回拨及正常开启/并发场景下的阻断与放行契约。
 * 【上游入口与下游输出】创建隔离临时 SQLite 库与 P12WaveStateDao，在 runAtomic(true) 事务内调用 L083_GachaCashResetWindowGuard 验证回滚与持久化。
 * 【线程模型与不变量】所有用例独占临时数据库并在 finally 清理，不改动任何存量表或玩家正式存档；不依赖私有反射重置高水位。
 * 【安全修改指南（供人类与轻量 AI 阅读）】修改 L083_GachaCashResetWindowGuard 后以 java -ea 运行本类 main。
 */

package org.jfzr.redteam.race;

import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import org.jfzr.data.Database;
import org.jfzr.data.dao.P12WaveStateDao;
import org.jfzr.data.dao.P12WaveStateDao.BusinessRejectionException;
import org.jfzr.feature.P12GachaBoardService;
import org.jfzr.feature.P12WaveRouter;
import org.jfzr.redteam.guards.L083_GachaCashResetWindowGuard;

/** L083 商城扭蛋付费重置活动窗口防线回归与并发靶场。 */
public final class L083_GachaCashResetWindowTest {
  private static final int ACCOUNT_ID = 8301;
  private static final int CHARACTER_ID = 83001;
  private static final long INITIAL_CASH = 5000L;
  private static final long RESET_PRICE = 500L;
  private static int assertions;

  private L083_GachaCashResetWindowTest() {}

  private static void check(boolean condition, String label) {
    assertions++;
    if (!condition) {
      throw new AssertionError("L083_GachaCashResetWindowTest failed: " + label);
    }
  }

  private static void seedEconomySchema(Database db) throws SQLException {
    try (Connection conn = db.open();
        Statement stmt = conn.createStatement()) {
      stmt.execute(
          "CREATE TABLE IF NOT EXISTS account ("
              + "id INTEGER PRIMARY KEY, cash INTEGER NOT NULL DEFAULT 0)");
      stmt.execute(
          "CREATE TABLE IF NOT EXISTS game_character ("
              + "id INTEGER PRIMARY KEY, account_id INTEGER NOT NULL)");
      stmt.execute(
          "INSERT OR REPLACE INTO account(id, cash) VALUES("
              + ACCOUNT_ID + ", " + INITIAL_CASH + ")");
      stmt.execute(
          "INSERT OR REPLACE INTO game_character(id, account_id) VALUES("
              + CHARACTER_ID + ", " + ACCOUNT_ID + ")");
    }
  }

  private static long queryCash(Database db) throws SQLException {
    try (Connection conn = db.open();
        PreparedStatement stmt = conn.prepareStatement("SELECT cash FROM account WHERE id = ?")) {
      stmt.setInt(1, ACCOUNT_ID);
      try (ResultSet rs = stmt.executeQuery()) {
        check(rs.next(), "account row exists");
        return rs.getLong(1);
      }
    }
  }

  private static int queryBoardRowCount(Database db, String eventId) throws SQLException {
    try (Connection conn = db.open();
        PreparedStatement stmt =
            conn.prepareStatement(
                "SELECT COUNT(*) FROM p12_gacha_board WHERE character_id = ? AND event_id = ?")) {
      stmt.setInt(1, CHARACTER_ID);
      stmt.setString(2, eventId);
      try (ResultSet rs = stmt.executeQuery()) {
        check(rs.next(), "board count row exists");
        return rs.getInt(1);
      }
    }
  }

  private static int queryResetCount(Database db, String eventId) throws SQLException {
    try (Connection conn = db.open();
        PreparedStatement stmt =
            conn.prepareStatement(
                "SELECT reset_count FROM p12_gacha_board WHERE character_id = ? AND event_id = ?")) {
      stmt.setInt(1, CHARACTER_ID);
      stmt.setString(2, eventId);
      try (ResultSet rs = stmt.executeQuery()) {
        check(rs.next(), "board reset_count row exists");
        return rs.getInt(1);
      }
    }
  }

  /** 模拟商城付费重置事务：先执行 L083 防线校验，再扣点券并更新 p12_gacha_board。 */
  private static long runGuardedCashReset(
      P12WaveStateDao dao, String eventId, long wallNowMs) {
    return dao.runAtomic(
        true,
        conn -> {
          long monotonicNow =
              L083_GachaCashResetWindowGuard.requireActiveGachaEventInTx(
                  conn, eventId, wallNowMs);
          String safeEventId = L083_GachaCashResetWindowGuard.normalizeEventId(eventId);
          deductCashInTx(conn);
          upsertBoardResetInTx(conn, safeEventId, monotonicNow);
          return monotonicNow;
        });
  }

  private static void deductCashInTx(Connection conn) throws SQLException {
    String sql = "UPDATE account SET cash = cash - ? WHERE id = ? AND cash >= ?";
    try (PreparedStatement stmt = conn.prepareStatement(sql)) {
      stmt.setLong(1, RESET_PRICE);
      stmt.setInt(2, ACCOUNT_ID);
      stmt.setLong(3, RESET_PRICE);
      if (stmt.executeUpdate() != 1) {
        throw new BusinessRejectionException("Insufficient cash balance");
      }
    }
  }

  private static void upsertBoardResetInTx(Connection conn, String eventId, long nowMs)
      throws SQLException {
    String sql =
        "INSERT INTO p12_gacha_board("
            + "character_id, event_id, board_size, opened_mask, grand_prize_mask,"
            + " reset_count, max_reset_count, cell_rewards_json, updated_at)"
            + " VALUES(?, ?, 16, 0, 1, 1, 3, '[]', ?)"
            + " ON CONFLICT(character_id, event_id) DO UPDATE SET"
            + " opened_mask = 0, reset_count = reset_count + 1,"
            + " max_reset_count = MAX(max_reset_count, reset_count + 1),"
            + " updated_at = excluded.updated_at";
    try (PreparedStatement stmt = conn.prepareStatement(sql)) {
      stmt.setInt(1, CHARACTER_ID);
      stmt.setString(2, eventId);
      stmt.setLong(3, nowMs);
      stmt.executeUpdate();
    }
  }

  private static void expectRejected(
      P12WaveStateDao dao, String eventId, long wallNowMs, String label) {
    boolean rejected = false;
    try {
      runGuardedCashReset(dao, eventId, wallNowMs);
    } catch (BusinessRejectionException expected) {
      rejected = true;
    }
    check(rejected, label + " must throw BusinessRejectionException");
  }

  /** 用例 1：活动未配置与活动显式关闭（enabled=false）均被 100% 拒绝且点券/盘面零变化。 */
  private static void testEventNotStartedOrDisabled(
      Database db, P12WaveStateDao dao, long tBase) throws SQLException {
    String unconfiguredEvent = "L083_EVT_UNCONFIGURED";
    expectRejected(dao, unconfiguredEvent, tBase, "unconfigured event");
    check(queryCash(db) == INITIAL_CASH, "unconfigured event cash unchanged");
    check(queryBoardRowCount(db, unconfiguredEvent) == 0, "unconfigured event board rows == 0");

    String disabledEvent = "L083_EVT_DISABLED";
    P12GachaBoardService.configureEventWindow(
        dao, disabledEvent, false, tBase - 10_000L, tBase + 60_000L);
    expectRejected(dao, disabledEvent, tBase, "disabled event");
    check(queryCash(db) == INITIAL_CASH, "disabled event cash unchanged");
    check(queryBoardRowCount(db, disabledEvent) == 0, "disabled event board rows == 0");
  }

  /** 用例 2：活动已过期（wallNowMs > endAt）时被 100% 拒绝且点券/盘面零变化。 */
  private static void testEventExpired(
      Database db, P12WaveStateDao dao, long tBase) throws SQLException {
    String expiredEvent = "L083_EVT_EXPIRED";
    P12GachaBoardService.configureEventWindow(
        dao, expiredEvent, true, tBase - 30_000L, tBase - 10_000L);
    expectRejected(dao, expiredEvent, tBase, "expired event");
    check(queryCash(db) == INITIAL_CASH, "expired event cash unchanged");
    check(queryBoardRowCount(db, expiredEvent) == 0, "expired event board rows == 0");
  }

  /** 用例 3：系统时钟回拨——先用过期时间推进高水位，再回拨至窗口内仍被单调时钟拦截。 */
  private static void testClockRollbackRejected(
      Database db, P12WaveStateDao dao, long tBase) throws SQLException {
    String rollbackEvent = "L083_EVT_ROLLBACK";
    long winStart = tBase + 10_000L;
    long winEnd = tBase + 20_000L;
    long afterEnd = tBase + 30_000L;
    long rolledBackInsideWindow = tBase + 15_000L;
    P12GachaBoardService.configureEventWindow(dao, rollbackEvent, true, winStart, winEnd);

    expectRejected(dao, rollbackEvent, afterEnd, "advance monotonic high-water past end");
    expectRejected(dao, rollbackEvent, rolledBackInsideWindow, "clock rollback back inside window");
    check(queryCash(db) == INITIAL_CASH, "clock rollback cash unchanged");
    check(queryBoardRowCount(db, rollbackEvent) == 0, "clock rollback board rows == 0");
  }

  /** 用例 4：活动正常开启期间允许重置、支持空白 eventId 回落，并验证并发开窗/关窗一致性。 */
  private static void testActiveWindowAndConcurrency(
      Database db, P12WaveStateDao dao, long tBase) throws Exception {
    long winStart = tBase + 40_000L;
    long winEnd = tBase + 100_000L;
    long insideActive = tBase + 50_000L;
    P12GachaBoardService.configureEventWindow(
        dao, P12GachaBoardService.DEFAULT_EVENT_ID, true, winStart, winEnd);

    long effectiveNow = runGuardedCashReset(dao, "   ", insideActive);
    check(effectiveNow >= insideActive, "active reset returns monotonic timestamp");
    check(queryCash(db) == INITIAL_CASH - RESET_PRICE, "single active reset deducted exact price");
    check(
        queryBoardRowCount(db, P12GachaBoardService.DEFAULT_EVENT_ID) == 1,
        "single active reset created board row");
    check(
        queryResetCount(db, P12GachaBoardService.DEFAULT_EVENT_ID) == 1,
        "single active reset count == 1");

    int concurrentResets = 4;
    int activeOk = runConcurrentResets(dao, P12GachaBoardService.DEFAULT_EVENT_ID, insideActive, concurrentResets);
    check(activeOk == concurrentResets, "concurrent active resets all succeeded");
    check(
        queryCash(db) == INITIAL_CASH - RESET_PRICE * (1 + concurrentResets),
        "concurrent active resets deducted exact cash");
    check(
        queryResetCount(db, P12GachaBoardService.DEFAULT_EVENT_ID) == 1 + concurrentResets,
        "concurrent active resets incremented reset_count accurately");

    long cashBeforeClose = queryCash(db);
    int resetCountBeforeClose = queryResetCount(db, P12GachaBoardService.DEFAULT_EVENT_ID);
    P12GachaBoardService.configureEventWindow(
        dao, P12GachaBoardService.DEFAULT_EVENT_ID, false, winStart, winEnd);
    int closedOk = runConcurrentResets(dao, P12GachaBoardService.DEFAULT_EVENT_ID, insideActive, 8);
    check(closedOk == 0, "concurrent closed-window resets 100% rejected");
    check(queryCash(db) == cashBeforeClose, "closed-window concurrent resets cash unchanged");
    check(
        queryResetCount(db, P12GachaBoardService.DEFAULT_EVENT_ID) == resetCountBeforeClose,
        "closed-window concurrent resets board unchanged");
  }

  private static int runConcurrentResets(
      P12WaveStateDao dao, String eventId, long wallNowMs, int threads) throws Exception {
    ExecutorService pool = Executors.newFixedThreadPool(threads);
    CountDownLatch gate = new CountDownLatch(1);
    List<Future<Boolean>> futures = new ArrayList<>(threads);
    try {
      for (int i = 0; i < threads; i++) {
        futures.add(
            pool.submit(
                () -> {
                  gate.await();
                  try {
                    runGuardedCashReset(dao, eventId, wallNowMs);
                    return true;
                  } catch (BusinessRejectionException rejected) {
                    return false;
                  }
                }));
      }
      gate.countDown();
      int okCount = 0;
      for (Future<Boolean> future : futures) {
        if (Boolean.TRUE.equals(future.get())) {
          okCount++;
        }
      }
      return okCount;
    } finally {
      pool.shutdownNow();
    }
  }

  public static void main(String[] args) throws Exception {
    Path tempDir = Files.createTempDirectory("jfzr-l083-gacha-");
    Path dbPath = tempDir.resolve("l083-gacha.db");
    Database db = new Database(dbPath.toString());
    try {
      seedEconomySchema(db);
      P12WaveStateDao dao = new P12WaveStateDao(db, P12WaveRouter.batchEngineFor(db));
      P12GachaBoardService.ensureSchema(dao);
      long tBase = System.currentTimeMillis();

      testEventNotStartedOrDisabled(db, dao, tBase);
      testEventExpired(db, dao, tBase);
      testClockRollbackRejected(db, dao, tBase);
      testActiveWindowAndConcurrency(db, dao, tBase);

      System.out.println(
          "PASS L083_GachaCashResetWindowTest (assertions=" + assertions + ")");
    } finally {
      P12WaveRouter.shutdownBatchEngine(db);
      db.close();
      Files.deleteIfExists(dbPath);
      Files.deleteIfExists(Path.of(dbPath + "-wal"));
      Files.deleteIfExists(Path.of(dbPath + "-shm"));
      Files.deleteIfExists(tempDir);
    }
  }
}
