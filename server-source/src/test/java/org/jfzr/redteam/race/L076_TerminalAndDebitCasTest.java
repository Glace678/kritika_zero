// 【模块职责】32 线程并发实弹回归测试，验证 L076 终态回滚 CAS、扣包/丢弃 stack_count CAS 与内存索引 CAS 清理。
// 【上游入口与下游输出】直接驱动临时 SQLite 库与 ConcurrentHashMap 调用 L076_TerminalAndDebitCasGuard 校验行级与并发不变量。
// 【线程模型与不变量】每个场景使用独立临时 SQLite 库与 CyclicBarrier(32) 齐射，确保终态不可覆写、并发扣减仅 1 次推进、索引不误删。
// 【安全修改指南（供人类与轻量 AI 阅读）】修改 L076_TerminalAndDebitCasGuard 后以 java -ea 运行本类确认 4 组全绿。

package org.jfzr.redteam.race;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import org.jfzr.data.Database;
import org.jfzr.redteam.guards.L076_TerminalAndDebitCasGuard;

public final class L076_TerminalAndDebitCasTest {
  private static final int THREADS = 32;
  private static final int INDEX_RACE_ROUNDS = 200;
  private static final int MAX_BUSY_RETRIES = 64;
  private static final long CHAR_ID = 76001L;
  private static final int BAG_TAB = 0;

  @FunctionalInterface
  private interface SqlIntWork {
    int run(Connection conn) throws Exception;
  }

  private record TradeSnapshot(String tradeId, int initiatorId, int partnerId, String status) {}

  private L076_TerminalAndDebitCasTest() {}

  public static void main(String[] args) throws Exception {
    Path workDir = Files.createTempDirectory("l076-terminal-debit-cas-");
    try {
      verifyTerminalRollbackCas(workDir.resolve("terminal-cas.db"));
      verifyConcurrentBagDebitCas(workDir.resolve("debit-bag-cas.db"));
      verifyConcurrentDiscardAndCrossDebitCas(workDir.resolve("discard-cas.db"));
      verifyConcurrentRemoveTradeCas();
      System.out.println("PASS: L076_TerminalAndDebitCasTest (all 4 suites verified)");
    } finally {
      deleteTree(workDir);
    }
  }

  private static void verifyTerminalRollbackCas(Path dbPath) throws Exception {
    try (Database db = openTestDb(dbPath)) {
      insertTradeSession(db, "tr-committed-1", "COMMITTED", 3, 1700000100L);
      insertTradeSession(db, "tr-open-1", "OPEN", 1, 1700000100L);
      insertTradeSession(db, "tr-race-32", "FIRST_CONFIRMED", 1, 1700000100L);

      expectIllegalState(
          () -> runWriteTx(db, conn ->
              L076_TerminalAndDebitCasGuard.markRolledBackWithTerminalCas(
                  conn, "tr-committed-1", 1700000200L)),
          "COMMITTED trade rollback must throw IllegalStateException");
      require("COMMITTED".equals(queryTradeStatus(db, "tr-committed-1")),
          "COMMITTED trade status must remain COMMITTED");
      require(queryTradeVersion(db, "tr-committed-1") == 3,
          "COMMITTED trade version must remain 3");

      int firstRollback = runWriteTx(db, conn ->
          L076_TerminalAndDebitCasGuard.markRolledBackWithTerminalCas(
              conn, "tr-open-1", 1700000201L));
      int repeatRollback = runWriteTx(db, conn ->
          L076_TerminalAndDebitCasGuard.markRolledBackWithTerminalCas(
              conn, "tr-open-1", 1700000202L));
      require(firstRollback == 1 && repeatRollback == 0,
          "Expected firstRollback=1, repeatRollback=0, got "
              + firstRollback + "/" + repeatRollback);
      require("ROLLED_BACK".equals(queryTradeStatus(db, "tr-open-1")),
          "OPEN trade must transition to ROLLED_BACK");
      require(queryTradeVersion(db, "tr-open-1") == 2,
          "Idempotent repeat rollback must not increment version");

      expectIllegalState(
          () -> runWriteTx(db, conn ->
              L076_TerminalAndDebitCasGuard.markRolledBackWithTerminalCas(
                  conn, "tr-missing-999", 1700000203L)),
          "Missing trade rollback must throw IllegalStateException");

      int[] raceCounts = run32ThreadRollbackRace(db, "tr-race-32");
      require(raceCounts[0] == 1 && raceCounts[1] == THREADS - 1,
          "32-thread rollback race expected 1 transitioned + 31 idempotent, got "
              + raceCounts[0] + "/" + raceCounts[1]);
      require("ROLLED_BACK".equals(queryTradeStatus(db, "tr-race-32"))
              && queryTradeVersion(db, "tr-race-32") == 2,
          "32-thread rollback race must advance version exactly once");
      System.out.println("PASS [1/4]: terminal CAS protects COMMITTED, keeps ROLLED_BACK idempotent");
    }
  }

  private static int[] run32ThreadRollbackRace(Database db, String tradeId) throws Exception {
    AtomicInteger transitioned = new AtomicInteger();
    AtomicInteger idempotent = new AtomicInteger();
    runBarrierTasks(THREADS, idx -> {
      int result = runWriteTx(db, conn ->
          L076_TerminalAndDebitCasGuard.markRolledBackWithTerminalCas(
              conn, tradeId, 1700000300L + idx));
      if (result == 1) {
        transitioned.incrementAndGet();
      } else if (result == 0) {
        idempotent.incrementAndGet();
      } else {
        throw new IllegalStateException("Unexpected rollback return: " + result);
      }
    });
    return new int[] {transitioned.get(), idempotent.get()};
  }

  private static void verifyConcurrentBagDebitCas(Path dbPath) throws Exception {
    try (Database db = openTestDb(dbPath)) {
      long stackRowId = insertInventoryRow(db, CHAR_ID, BAG_TAB, 0, 10, 0);
      long equippedRowId = insertInventoryRow(db, CHAR_ID, BAG_TAB, 1, 1, 1);

      int[] partial = run32ThreadCasOperation(db, (conn, idx) ->
          L076_TerminalAndDebitCasGuard.debitBagWithStackCas(conn, CHAR_ID, stackRowId, 10, 4));
      require(partial[0] == 1 && partial[1] == THREADS - 1,
          "32-thread partial debitBag expected 1 win + 31 conflicts, got "
              + partial[0] + "/" + partial[1]);
      require(queryStackCount(db, stackRowId) == 6,
          "Partial debitBag must leave stack_count=6");

      int[] full = run32ThreadCasOperation(db, (conn, idx) ->
          L076_TerminalAndDebitCasGuard.debitBagWithStackCas(conn, CHAR_ID, stackRowId, 6, 6));
      require(full[0] == 1 && full[1] == THREADS - 1,
          "32-thread full debitBag expected 1 win + 31 conflicts, got "
              + full[0] + "/" + full[1]);
      require(queryRowCount(db, stackRowId) == 0,
          "Full debitBag must delete row");

      expectIllegalState(
          () -> runWriteTx(db, conn ->
              L076_TerminalAndDebitCasGuard.debitBagWithStackCas(
                  conn, CHAR_ID, equippedRowId, 1, 1)),
          "Equipped row debitBag must throw IllegalStateException");
      require(queryRowCount(db, equippedRowId) == 1,
          "Equipped row must remain intact after CAS rejection");
      System.out.println("PASS [2/4]: 32-thread debitBagWithStackCas allows exact 1 win per stack");
    }
  }

  private static void verifyConcurrentDiscardAndCrossDebitCas(Path dbPath) throws Exception {
    try (Database db = openTestDb(dbPath)) {
      long discardRowId = insertInventoryRow(db, CHAR_ID, BAG_TAB, 2, 10, 0);
      long crossRowId = insertInventoryRow(db, CHAR_ID, BAG_TAB, 3, 5, 0);
      long equippedRowId = insertInventoryRow(db, CHAR_ID, BAG_TAB, 4, 1, 1);

      int[] partial = run32ThreadCasOperation(db, (conn, idx) ->
          L076_TerminalAndDebitCasGuard.updateDiscardedStackWithCas(
              conn, CHAR_ID, discardRowId, BAG_TAB, 10, 7));
      require(partial[0] == 1 && partial[1] == THREADS - 1,
          "32-thread partial discard expected 1 win + 31 conflicts, got "
              + partial[0] + "/" + partial[1]);
      require(queryStackCount(db, discardRowId) == 7,
          "Partial discard must leave stack_count=7");

      int[] full = run32ThreadCasOperation(db, (conn, idx) ->
          L076_TerminalAndDebitCasGuard.updateDiscardedStackWithCas(
              conn, CHAR_ID, discardRowId, BAG_TAB, 7, 0));
      require(full[0] == 1 && full[1] == THREADS - 1,
          "32-thread full discard expected 1 win + 31 conflicts, got "
              + full[0] + "/" + full[1]);
      require(queryRowCount(db, discardRowId) == 0,
          "Full discard must delete row");

      int[] cross = run32ThreadCasOperation(db, (conn, idx) -> {
        if (idx % 2 == 0) {
          return L076_TerminalAndDebitCasGuard.debitBagWithStackCas(
              conn, CHAR_ID, crossRowId, 5, 5);
        }
        return L076_TerminalAndDebitCasGuard.updateDiscardedStackWithCas(
            conn, CHAR_ID, crossRowId, BAG_TAB, 5, 0);
      });
      require(cross[0] == 1 && cross[1] == THREADS - 1,
          "32-thread cross debitBag/discard race expected 1 win + 31 conflicts, got "
              + cross[0] + "/" + cross[1]);
      require(queryRowCount(db, crossRowId) == 0,
          "Cross debitBag/discard winner must delete row once");

      expectIllegalState(
          () -> runWriteTx(db, conn ->
              L076_TerminalAndDebitCasGuard.updateDiscardedStackWithCas(
                  conn, CHAR_ID, equippedRowId, BAG_TAB, 1, 0)),
          "Equipped row discard must throw IllegalStateException");
      expectIllegalState(
          () -> runWriteTx(db, conn ->
              L076_TerminalAndDebitCasGuard.updateDiscardedStackWithCas(
                  conn, CHAR_ID, equippedRowId, BAG_TAB + 1, 1, 0)),
          "Wrong tab discard must throw IllegalStateException");
      System.out.println("PASS [3/4]: 32-thread discard & cross-module debit CAS verified");
    }
  }

  private static void verifyConcurrentRemoveTradeCas() throws Exception {
    ConcurrentHashMap<String, TradeSnapshot> tradesById = new ConcurrentHashMap<>();
    ConcurrentHashMap<Integer, String> charToTrade = new ConcurrentHashMap<>();
    int initiator = 1001;
    int partner = 2002;
    TradeSnapshot stale = new TradeSnapshot("tr-stale", initiator, partner, "OPEN");
    TradeSnapshot current = new TradeSnapshot("tr-stale", initiator, partner, "LOCKED");
    tradesById.put("tr-stale", current);
    charToTrade.put(initiator, "tr-stale");
    charToTrade.put(partner, "tr-stale");

    AtomicInteger staleWins = new AtomicInteger();
    runBarrierTasks(THREADS, idx -> {
      if (L076_TerminalAndDebitCasGuard.removeTradeCas(
          tradesById, charToTrade, "tr-stale", stale, initiator, partner)) {
        staleWins.incrementAndGet();
      }
    });
    require(staleWins.get() == 0, "Stale removeTradeCas must never succeed");
    require(tradesById.get("tr-stale") == current, "Current trade entry must remain intact");
    require("tr-stale".equals(charToTrade.get(initiator))
            && "tr-stale".equals(charToTrade.get(partner)),
        "Failed removeTradeCas must never touch CHAR_TO_TRADE");

    for (int round = 0; round < INDEX_RACE_ROUNDS; round++) {
      verifySingleRemoveTradeRaceRound(round, initiator, partner);
    }
    System.out.println("PASS [4/4]: 32-thread removeTradeCas x " + INDEX_RACE_ROUNDS
        + " rounds never clobbers new CHAR_TO_TRADE mapping");
  }

  private static void verifySingleRemoveTradeRaceRound(int round, int initiator, int partner)
      throws Exception {
    String oldId = "tr-old-" + round;
    String newId = "tr-new-" + round;
    TradeSnapshot oldTrade = new TradeSnapshot(oldId, initiator, partner, "OPEN");
    TradeSnapshot newTrade = new TradeSnapshot(newId, initiator, partner + 1, "OPEN");
    ConcurrentHashMap<String, TradeSnapshot> tradesById = new ConcurrentHashMap<>();
    ConcurrentHashMap<Integer, String> charToTrade = new ConcurrentHashMap<>();
    tradesById.put(oldId, oldTrade);
    charToTrade.put(initiator, oldId);
    charToTrade.put(partner, oldId);

    AtomicInteger winners = new AtomicInteger();
    runBarrierTasks(THREADS, idx -> {
      if (idx == 0) {
        tradesById.put(newId, newTrade);
        charToTrade.put(initiator, newId);
        return;
      }
      if (idx % 2 == 1) {
        if (L076_TerminalAndDebitCasGuard.removeTradeCas(
            tradesById, charToTrade, oldId, oldTrade, initiator, partner)) {
          winners.incrementAndGet();
        }
        return;
      }
      L076_TerminalAndDebitCasGuard.removeCharTradeIndexCas(charToTrade, initiator, oldId);
    });

    require(winners.get() == 1, "Round " + round + ": expected exact 1 removeTradeCas winner");
    require(!tradesById.containsKey(oldId), "Old trade must be removed from TRADES_BY_ID");
    require(tradesById.get(newId) == newTrade, "New trade must remain in TRADES_BY_ID");
    require(newId.equals(charToTrade.get(initiator)),
        "Round " + round + ": stale cleanup clobbered new CHAR_TO_TRADE mapping");
    require(!charToTrade.containsKey(partner),
        "Round " + round + ": partner index for old trade must be cleaned");
  }

  @FunctionalInterface
  private interface IndexedSqlOp {
    int run(Connection conn, int threadIndex) throws Exception;
  }

  @FunctionalInterface
  private interface IndexedWork {
    void run(int threadIndex) throws Exception;
  }

  @FunctionalInterface
  private interface ThrowingRunnable {
    void run() throws Exception;
  }

  private static int[] run32ThreadCasOperation(Database db, IndexedSqlOp op) throws Exception {
    AtomicInteger wins = new AtomicInteger();
    AtomicInteger conflicts = new AtomicInteger();
    runBarrierTasks(THREADS, idx -> {
      try {
        runWriteTx(db, conn -> op.run(conn, idx));
        wins.incrementAndGet();
      } catch (IllegalStateException expectedConflict) {
        conflicts.incrementAndGet();
      }
    });
    return new int[] {wins.get(), conflicts.get()};
  }

  private static void runBarrierTasks(int threads, IndexedWork task) throws Exception {
    ExecutorService pool = Executors.newFixedThreadPool(threads);
    CyclicBarrier barrier = new CyclicBarrier(threads);
    List<Future<?>> futures = new ArrayList<>(threads);
    try {
      for (int i = 0; i < threads; i++) {
        final int idx = i;
        futures.add(pool.submit(() -> {
          barrier.await(15, TimeUnit.SECONDS);
          task.run(idx);
          return null;
        }));
      }
      for (Future<?> future : futures) {
        future.get(30, TimeUnit.SECONDS);
      }
    } finally {
      pool.shutdownNow();
      pool.awaitTermination(5, TimeUnit.SECONDS);
    }
  }

  private static int runWriteTx(Database db, SqlIntWork work) throws Exception {
    for (int attempt = 0; attempt < MAX_BUSY_RETRIES; attempt++) {
      try (Connection conn = db.open(); Statement tx = conn.createStatement()) {
        tx.execute("BEGIN IMMEDIATE");
        return commitOrRollback(conn, tx, work);
      } catch (SQLException sqlEx) {
        if (!isSqliteBusy(sqlEx) || attempt == MAX_BUSY_RETRIES - 1) {
          throw sqlEx;
        }
        Thread.sleep(2L + (attempt % 5));
      }
    }
    throw new IllegalStateException("Exhausted SQLite busy retries");
  }

  private static int commitOrRollback(Connection conn, Statement tx, SqlIntWork work)
      throws Exception {
    try {
      int result = work.run(conn);
      tx.execute("COMMIT");
      return result;
    } catch (Exception | Error failure) {
      try {
        tx.execute("ROLLBACK");
      } catch (SQLException rollbackErr) {
        failure.addSuppressed(rollbackErr);
      }
      throw failure;
    }
  }

  private static boolean isSqliteBusy(SQLException ex) {
    int code = ex.getErrorCode() & 0xFF;
    if (code == 5 || code == 6) {
      return true;
    }
    String msg = ex.getMessage();
    return msg != null && (msg.contains("SQLITE_BUSY") || msg.contains("database is locked"));
  }

  private static Database openTestDb(Path dbPath) throws Exception {
    Database db = new Database(dbPath.toString());
    try (Connection conn = db.open(); Statement stmt = conn.createStatement()) {
      stmt.execute(
          "CREATE TABLE IF NOT EXISTS trade_sessions ("
              + "trade_id TEXT PRIMARY KEY, initiator_id INTEGER NOT NULL,"
              + "partner_id INTEGER NOT NULL DEFAULT 0, target_name TEXT NOT NULL,"
              + "status TEXT NOT NULL CHECK(status IN "
              + "('PENDING','OPEN','FIRST_CONFIRMED','COMMITTED','ROLLED_BACK')),"
              + "first_confirmer_id INTEGER NOT NULL DEFAULT 0, version INTEGER NOT NULL DEFAULT 0,"
              + "created_at INTEGER NOT NULL, updated_at INTEGER NOT NULL,"
              + "offer_updated_ms INTEGER NOT NULL DEFAULT 0)");
      stmt.execute(
          "CREATE TABLE IF NOT EXISTS character_inventory ("
              + "id INTEGER PRIMARY KEY AUTOINCREMENT,"
              + "character_id INTEGER NOT NULL, tab INTEGER NOT NULL,"
              + "slot_index INTEGER NOT NULL, item_row_id INTEGER NOT NULL,"
              + "item_id TEXT NOT NULL, stack_count INTEGER NOT NULL,"
              + "equipped INTEGER NOT NULL DEFAULT 0, option_choice TEXT)");
    }
    return db;
  }

  private static void insertTradeSession(
      Database db, String tradeId, String status, int version, long epochSec) throws Exception {
    runWriteTx(db, conn -> {
      String sql =
          "INSERT INTO trade_sessions(trade_id,initiator_id,partner_id,target_name,status,"
              + "first_confirmer_id,version,created_at,updated_at,offer_updated_ms) "
              + "VALUES(?,1001,2002,'Bob',?,0,?,?,?,0)";
      try (PreparedStatement stmt = conn.prepareStatement(sql)) {
        stmt.setString(1, tradeId);
        stmt.setString(2, status);
        stmt.setInt(3, version);
        stmt.setLong(4, epochSec);
        stmt.setLong(5, epochSec);
        return stmt.executeUpdate();
      }
    });
  }

  private static long insertInventoryRow(
      Database db, long charId, int tab, int slot, int stackCount, int equipped) throws Exception {
    long[] rowId = new long[1];
    runWriteTx(db, conn -> {
      String sql =
          "INSERT INTO character_inventory(character_id,tab,slot_index,item_row_id,item_id,"
              + "stack_count,equipped) VALUES(?,?,?,10001,'IT_CAS_TEST',?,?)";
      try (PreparedStatement stmt = conn.prepareStatement(sql, Statement.RETURN_GENERATED_KEYS)) {
        stmt.setLong(1, charId);
        stmt.setInt(2, tab);
        stmt.setInt(3, slot);
        stmt.setInt(4, stackCount);
        stmt.setInt(5, equipped);
        stmt.executeUpdate();
        try (ResultSet keys = stmt.getGeneratedKeys()) {
          rowId[0] = keys.next() ? keys.getLong(1) : 0L;
        }
      }
      return 1;
    });
    return rowId[0];
  }

  private static String queryTradeStatus(Database db, String tradeId) throws SQLException {
    try (Connection conn = db.open();
        PreparedStatement stmt = conn.prepareStatement(
            "SELECT status FROM trade_sessions WHERE trade_id=?")) {
      stmt.setString(1, tradeId);
      try (ResultSet rs = stmt.executeQuery()) {
        return rs.next() ? rs.getString(1) : null;
      }
    }
  }

  private static int queryTradeVersion(Database db, String tradeId) throws SQLException {
    try (Connection conn = db.open();
        PreparedStatement stmt = conn.prepareStatement(
            "SELECT version FROM trade_sessions WHERE trade_id=?")) {
      stmt.setString(1, tradeId);
      try (ResultSet rs = stmt.executeQuery()) {
        return rs.next() ? rs.getInt(1) : -1;
      }
    }
  }

  private static int queryStackCount(Database db, long rowId) throws SQLException {
    try (Connection conn = db.open();
        PreparedStatement stmt = conn.prepareStatement(
            "SELECT stack_count FROM character_inventory WHERE id=?")) {
      stmt.setLong(1, rowId);
      try (ResultSet rs = stmt.executeQuery()) {
        return rs.next() ? rs.getInt(1) : -1;
      }
    }
  }

  private static int queryRowCount(Database db, long rowId) throws SQLException {
    try (Connection conn = db.open();
        PreparedStatement stmt = conn.prepareStatement(
            "SELECT COUNT(*) FROM character_inventory WHERE id=?")) {
      stmt.setLong(1, rowId);
      try (ResultSet rs = stmt.executeQuery()) {
        return rs.next() ? rs.getInt(1) : -1;
      }
    }
  }

  private static void expectIllegalState(ThrowingRunnable action, String message) throws Exception {
    try {
      action.run();
    } catch (IllegalStateException expected) {
      return;
    }
    throw new AssertionError(message);
  }

  private static void require(boolean condition, String message) {
    if (!condition) {
      throw new AssertionError(message);
    }
  }

  private static void deleteTree(Path root) throws IOException {
    if (root == null || !Files.exists(root)) {
      return;
    }
    try (var walk = Files.walk(root)) {
      List<Path> paths = walk.sorted(Comparator.reverseOrder()).toList();
      for (Path path : paths) {
        Files.deleteIfExists(path);
      }
    }
  }
}
