/* 【模块职责】复现 ReproE1 库存 UID 回滚漂移基线并验证 L093_StockUidSequenceGuard 提交后确认与零漂移不变量。
 * 【上下游】调用 P12WaveStateDao、StockInventoryTransactions 与 L093_StockUidSequenceGuard，仅使用临时目录 SQLite 库。
 * 【线程模型与不变量】单写者事务回滚后 committedSequence 保持原值零漂移；正常提交后单调推进；单事务多物品入包严格递增无冲突。
 * 【修改指南】先编译 server.jar，再用 javac/java 运行 org.jfzr.loadlab.L093_StockUidRollbackDriftTest。
 */
package org.jfzr.loadlab;

import java.lang.reflect.Field;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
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
import java.util.concurrent.atomic.AtomicLong;
import org.jfzr.data.Database;
import org.jfzr.data.dao.P12WaveStateDao;
import org.jfzr.data.dao.P12WaveStateDao.BusinessRejectionException;
import org.jfzr.data.dao.InventoryDao;
import org.jfzr.redteam.guards.L093_StockUidSequenceGuard;

public final class L093_StockUidRollbackDriftTest {
  private static final int CHARACTER_ID = 1001;
  private static final long INITIAL_GOLD = 1_000_000L;
  private static final long ITEM_PRICE = 100_000L;
  private static final int SQLITE_BUSY = 5;
  private static final int SQLITE_IOERR = 10;

  private L093_StockUidRollbackDriftTest() {}

  public static void main(String[] args) throws Exception {
    Path tempDir = Files.createTempDirectory("l093-uid-rollback-");
    try {
      verifyBaselineReproE1Drift(tempDir.resolve("baseline-repro-e1.sqlite"));
      verifyGuardedRollbacksAndCommits(tempDir.resolve("guarded-flow.sqlite"));
      verifyBoundaryAndLifecycleGuards();
      System.out.println("PASS L093_StockUidRollbackDriftTest");
    } finally {
      deleteRecursively(tempDir);
    }
  }

  private static void verifyBaselineReproE1Drift(Path dbPath) throws Exception {
    Class<?> stockClass = Class.forName("org.jfzr.feature.StockInventoryTransactions");
    Field seqField = stockClass.getDeclaredField("UID_SEQUENCE");
    seqField.setAccessible(true);
    AtomicLong staticUidSequence = (AtomicLong) seqField.get(null);
    Method grantMethod =
        stockClass.getDeclaredMethod(
            "grantInventoryItemWithSlotInTx",
            Connection.class,
            int.class,
            String.class,
            long.class,
            String.class,
            int.class,
            int.class,
            int.class);
    grantMethod.setAccessible(true);

    long savedSequence = staticUidSequence.getAndSet(0L);
    try (Database db = new Database(dbPath.toString())) {
      initSchema(db);
      P12WaveStateDao stateDao = new P12WaveStateDao(db);
      IllegalStateException caught = runBaselineIoErrTx(stateDao, grantMethod);
      require(caught != null, "ReproE1 baseline must fail with IllegalStateException on SQLITE_IOERR");
      require(
          caught.getCause() instanceof SQLException sqlEx && sqlEx.getErrorCode() == SQLITE_IOERR,
          "ReproE1 baseline cause must be SQLITE_IOERR");
      require(countInventoryRows(db) == 0, "ReproE1 baseline DB inventory must roll back to 0");
      require(readGold(db) == INITIAL_GOLD, "ReproE1 baseline DB gold must roll back to 1000000");
      require(
          staticUidSequence.get() == 1L,
          "ReproE1 baseline must reproduce UID_SEQUENCE drift 0 -> 1, got " + staticUidSequence.get());
    } finally {
      staticUidSequence.set(savedSequence);
    }
  }

  private static IllegalStateException runBaselineIoErrTx(
      P12WaveStateDao stateDao, Method grantMethod) {
    try {
      stateDao.runAtomic(
          true,
          connection -> {
            deductGoldInTx(connection, ITEM_PRICE);
            invokeBaselineGrant(grantMethod, connection);
            throw new SQLException("injected mid-tx SQLITE_IOERR", "HY000", SQLITE_IOERR);
          });
      return null;
    } catch (IllegalStateException expected) {
      return expected;
    }
  }

  private static void invokeBaselineGrant(Method grantMethod, Connection connection)
      throws SQLException {
    try {
      grantMethod.invoke(null, connection, CHARACTER_ID, "L093_TEST_ITEM", 7001L, "Rare", 1, 0, 0);
    } catch (InvocationTargetException wrapped) {
      if (wrapped.getCause() instanceof SQLException sqlEx) {
        throw sqlEx;
      }
      throw new IllegalStateException("Unexpected baseline grant failure", wrapped.getCause());
    } catch (ReflectiveOperationException reflectionFailure) {
      throw new IllegalStateException("Unable to invoke baseline grant", reflectionFailure);
    }
  }

  private static void verifyGuardedRollbacksAndCommits(Path dbPath) throws Exception {
    L093_StockUidSequenceGuard guard = new L093_StockUidSequenceGuard(0L);
    try (Database db = new Database(dbPath.toString())) {
      initSchema(db);
      P12WaveStateDao stateDao = new P12WaveStateDao(db);

      verifyTenConsecutiveFaultRollbacks(db, stateDao, guard);
      verifyBusinessRejectionRollback(db, stateDao, guard);
      verifyTwoNormalCommits(db, stateDao, guard);
      verifyMultiItemSingleTransaction(db, stateDao, guard);
    }
  }

  private static void verifyTenConsecutiveFaultRollbacks(
      Database db, P12WaveStateDao stateDao, L093_StockUidSequenceGuard guard) throws SQLException {
    for (int i = 0; i < 10; i++) {
      int errorCode = (i % 2 == 0) ? SQLITE_IOERR : SQLITE_BUSY;
      String label = (errorCode == SQLITE_IOERR) ? "SQLITE_IOERR" : "SQLITE_BUSY";
      boolean threw = false;
      try {
        runAtomicGuarded(
            stateDao,
            guard,
            connection -> {
              deductGoldInTx(connection, ITEM_PRICE);
              long uid = guard.reserveInCurrentTransaction(queryMaxUid(connection));
              insertInventoryRow(connection, 0, uid, "L093_FAULT_" + errorCode);
              throw new SQLException("injected mid-tx " + label, "HY000", errorCode);
            });
      } catch (IllegalStateException expected) {
        threw = true;
      }
      require(threw, "Fault iteration " + i + " must throw IllegalStateException");
      require(
          guard.committedSequence() == 0L,
          "committedSequence must remain 0 after rollback #" + i + ", got " + guard.committedSequence());
      require(guard.currentReservation() == null, "ThreadLocal reservation must be cleared after rollback");
    }
    require(countInventoryRows(db) == 0, "DB inventory must stay 0 after 10 rollbacks");
    require(readGold(db) == INITIAL_GOLD, "DB gold must stay 1000000 after 10 rollbacks");
  }

  private static void verifyBusinessRejectionRollback(
      Database db, P12WaveStateDao stateDao, L093_StockUidSequenceGuard guard) throws SQLException {
    boolean rejected = false;
    try {
      runAtomicGuarded(
          stateDao,
          guard,
          connection -> {
            long uid = guard.reserveInCurrentTransaction(queryMaxUid(connection));
            insertInventoryRow(connection, 0, uid, "L093_REJECTED");
            throw new BusinessRejectionException("Business rejection after UID reservation");
          });
    } catch (BusinessRejectionException expected) {
      rejected = true;
    }
    require(rejected, "BusinessRejectionException must propagate");
    require(guard.committedSequence() == 0L, "Business rejection must not advance committedSequence");
    require(countInventoryRows(db) == 0, "Business rejection must roll back inventory row");
  }

  private static void verifyTwoNormalCommits(
      Database db, P12WaveStateDao stateDao, L093_StockUidSequenceGuard guard) throws SQLException {
    long uid1 =
        runAtomicGuarded(
            stateDao,
            guard,
            connection -> {
              long allocated = guard.reserveInCurrentTransaction(queryMaxUid(connection));
              insertInventoryRow(connection, 0, allocated, "L093_COMMIT_1");
              return allocated;
            });
    require(uid1 == 1L, "First committed UID must be 1, got " + uid1);
    require(guard.committedSequence() == 1L, "committedSequence must advance to 1");

    long uid2 =
        runAtomicGuarded(
            stateDao,
            guard,
            connection -> {
              long allocated = guard.reserveInCurrentTransaction(queryMaxUid(connection));
              insertInventoryRow(connection, 1, allocated, "L093_COMMIT_2");
              return allocated;
            });
    require(uid2 == 2L, "Second committed UID must be 2, got " + uid2);
    require(guard.committedSequence() == 2L, "committedSequence must advance to 2");
    require(countInventoryRows(db) == 2, "DB inventory count must be 2 after 2 commits");
  }

  private static void verifyMultiItemSingleTransaction(
      Database db, P12WaveStateDao stateDao, L093_StockUidSequenceGuard guard) throws SQLException {
    boolean rolledBack = false;
    try {
      runAtomicGuarded(
          stateDao,
          guard,
          connection -> {
            long staleFloor = queryMaxUid(connection);
            long a = guard.reserveInCurrentTransaction(staleFloor);
            long b = guard.reserveInCurrentTransaction(staleFloor);
            require(a == 3L && b == 4L, "Cursor must increment locally before rollback");
            insertInventoryRow(connection, 2, a, "L093_BATCH_RB_1");
            insertInventoryRow(connection, 3, b, "L093_BATCH_RB_2");
            throw new SQLException("injected multi-item rollback", "HY000", SQLITE_IOERR);
          });
    } catch (IllegalStateException expected) {
      rolledBack = true;
    }
    require(rolledBack, "Multi-item rollback transaction must fail");
    require(guard.committedSequence() == 2L, "Multi-item rollback must preserve committedSequence=2");

    List<Long> batchUids =
        runAtomicGuarded(
            stateDao,
            guard,
            connection -> {
              long staleFloor = queryMaxUid(connection);
              List<Long> allocated = new ArrayList<>();
              for (int idx = 0; idx < 3; idx++) {
                long uid = guard.reserveInCurrentTransaction(staleFloor);
                insertInventoryRow(connection, 2 + idx, uid, "L093_BATCH_OK_" + idx);
                allocated.add(uid);
              }
              return allocated;
            });
    require(
        batchUids.equals(List.of(3L, 4L, 5L)),
        "Multi-item commit UIDs must be strictly [3, 4, 5], got " + batchUids);
    require(guard.committedSequence() == 5L, "committedSequence must advance to 5");
    require(readAllInventoryUids(db).equals(List.of(1L, 2L, 3L, 4L, 5L)), "Persisted UIDs mismatch");
  }

  private static void verifyBoundaryAndLifecycleGuards() {
    L093_StockUidSequenceGuard guard = new L093_StockUidSequenceGuard(0L);
    boolean unboundRejected = false;
    try {
      guard.reserveInCurrentTransaction(0L);
    } catch (IllegalStateException expected) {
      unboundRejected = true;
    }
    require(unboundRejected, "reserveInCurrentTransaction without active tx must fail closed");

    boolean exhausted = false;
    try (L093_StockUidSequenceGuard.Reservation tx = guard.beginTransaction()) {
      tx.reserveNextUid(
          L093_StockUidSequenceGuard.DEFAULT_SPLIT_UID_FLOOR - 1L,
          L093_StockUidSequenceGuard.DEFAULT_SPLIT_UID_FLOOR);
    } catch (BusinessRejectionException expected) {
      exhausted = "Inventory UID space exhausted".equals(expected.getMessage());
    }
    require(exhausted, "Exceeding SPLIT_UID_FLOOR must throw BusinessRejectionException");
    require(guard.committedSequence() == 0L, "Exhaustion failure must not advance committedSequence");

    L093_StockUidSequenceGuard.Reservation finished = guard.beginTransaction();
    finished.reserveNextUid(0L);
    finished.commit();
    boolean postCommitRejected = false;
    try {
      finished.reserveNextUid(0L);
    } catch (IllegalStateException expected) {
      postCommitRejected = true;
    }
    require(postCommitRejected, "Reserving on a committed handle must throw IllegalStateException");
  }

  private static <T> T runAtomicGuarded(
      P12WaveStateDao stateDao,
      L093_StockUidSequenceGuard guard,
      P12WaveStateDao.SqlWriteWork<T> work) {
    try (L093_StockUidSequenceGuard.Reservation uidTx = guard.beginTransaction()) {
      T result = stateDao.runAtomic(true, work);
      uidTx.commit();
      return result;
    }
  }

  private static void initSchema(Database db) throws SQLException {
    try (Connection connection = db.open();
        Statement stmt = connection.createStatement()) {
      stmt.execute("CREATE TABLE game_character(id INTEGER PRIMARY KEY, gold INTEGER NOT NULL)");
      stmt.execute(
          "INSERT INTO game_character(id, gold) VALUES(" + CHARACTER_ID + ", " + INITIAL_GOLD + ")");
      stmt.execute(
          "CREATE TABLE character_inventory("
              + "id INTEGER PRIMARY KEY AUTOINCREMENT, "
              + "character_id INTEGER NOT NULL, "
              + "slot_key INTEGER NOT NULL, "
              + "slot_index INTEGER NOT NULL, "
              + "item_serial INTEGER NOT NULL, "
              + "item_serial_hi INTEGER NOT NULL DEFAULT 0, "
              + "item_id TEXT NOT NULL, "
              + "item_row_id INTEGER NOT NULL, "
              + "grade TEXT NOT NULL, "
              + "durability REAL NOT NULL, "
              + "stack_count INTEGER NOT NULL, "
              + "equipped INTEGER NOT NULL DEFAULT 0, "
              + "tab INTEGER NOT NULL DEFAULT 0)");
    }
  }

  private static void deductGoldInTx(Connection connection, long amount) throws SQLException {
    try (PreparedStatement stmt =
        connection.prepareStatement("UPDATE game_character SET gold = gold - ? WHERE id = ?")) {
      stmt.setLong(1, amount);
      stmt.setInt(2, CHARACTER_ID);
      stmt.executeUpdate();
    }
  }

  private static void insertInventoryRow(
      Connection connection, int slotIndex, long uid, String itemId) throws SQLException {
    long lo = uid & 0xFFFFFFFFL;
    long hi = (uid >>> 32) & 0xFFFFFFFFL;
    String sql =
        "INSERT INTO character_inventory("
            + "character_id, slot_key, slot_index, item_serial, item_serial_hi, item_id, "
            + "item_row_id, grade, durability, stack_count, equipped, tab) "
            + "VALUES(?, ?, ?, ?, ?, ?, 7001, 'Rare', 100.0, 1, 0, 0)";
    try (PreparedStatement stmt = connection.prepareStatement(sql)) {
      stmt.setInt(1, CHARACTER_ID);
      stmt.setInt(2, InventoryDao.SLOT_KEY_BASE + slotIndex);
      stmt.setInt(3, slotIndex);
      stmt.setLong(4, lo);
      stmt.setLong(5, hi);
      stmt.setString(6, itemId);
      stmt.executeUpdate();
    }
  }

  private static long queryMaxUid(Connection connection) throws SQLException {
    String sql =
        "SELECT COALESCE(MAX((COALESCE(item_serial_hi,0) << 32) | (item_serial & 4294967295)), 0) "
            + "FROM character_inventory";
    try (PreparedStatement stmt = connection.prepareStatement(sql);
        ResultSet rows = stmt.executeQuery()) {
      return rows.next() ? rows.getLong(1) : 0L;
    }
  }

  private static int countInventoryRows(Database db) throws SQLException {
    try (Connection connection = db.open();
        Statement stmt = connection.createStatement();
        ResultSet rows = stmt.executeQuery("SELECT COUNT(*) FROM character_inventory")) {
      return rows.next() ? rows.getInt(1) : 0;
    }
  }

  private static long readGold(Database db) throws SQLException {
    try (Connection connection = db.open();
        PreparedStatement stmt =
            connection.prepareStatement("SELECT gold FROM game_character WHERE id = ?")) {
      stmt.setInt(1, CHARACTER_ID);
      try (ResultSet rows = stmt.executeQuery()) {
        return rows.next() ? rows.getLong(1) : -1L;
      }
    }
  }

  private static List<Long> readAllInventoryUids(Database db) throws SQLException {
    List<Long> uids = new ArrayList<>();
    String sql =
        "SELECT ((COALESCE(item_serial_hi,0) << 32) | (item_serial & 4294967295)) AS uid "
            + "FROM character_inventory ORDER BY uid ASC";
    try (Connection connection = db.open();
        Statement stmt = connection.createStatement();
        ResultSet rows = stmt.executeQuery(sql)) {
      while (rows.next()) {
        uids.add(rows.getLong(1));
      }
    }
    return uids;
  }

  private static void deleteRecursively(Path dir) throws Exception {
    if (dir == null || !Files.exists(dir)) {
      return;
    }
    List<Path> paths;
    try (var stream = Files.walk(dir)) {
      paths = stream.sorted(Comparator.reverseOrder()).toList();
    }
    for (Path path : paths) {
      Files.deleteIfExists(path);
    }
  }

  private static void require(boolean condition, String message) {
    if (!condition) {
      throw new AssertionError(message);
    }
  }
}
