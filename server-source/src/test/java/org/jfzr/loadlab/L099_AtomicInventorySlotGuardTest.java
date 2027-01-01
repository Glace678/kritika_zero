/* 【模块职责】实弹并发回归测试：复现原版 InventoryDao.put 槽位撕裂读与重复行，验证 L099_AtomicInventorySlotGuard 零撕裂、零重复与防丢装备。
 * 【上游入口与下游输出】独立 main 入口；在 /tmp 临时 SQLite 库中执行 8 写 + 8 读 1600 次并发覆盖与 SQLITE_BUSY/约束注入验证。
 * 【线程模型与不变量】不触碰真实存档；所有临时库与线程池在 finally 中清理，确保原子快照隔离与非忙异常零重试。
 * 【安全修改指南（供人类与轻量 AI 阅读）】修改 L099_AtomicInventorySlotGuard 后重新编译并运行本类，核对全部断言与控制台指标输出。
 */

package org.jfzr.loadlab;

import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import java.lang.reflect.Proxy;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.Comparator;
import java.util.List;
import java.util.concurrent.Callable;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Supplier;
import org.jfzr.data.Database;
import org.jfzr.data.dao.InventoryDao;
import org.jfzr.redteam.guards.L099_AtomicInventorySlotGuard;
import org.sqlite.SQLiteErrorCode;
import org.sqlite.SQLiteException;

public final class L099_AtomicInventorySlotGuardTest {
  private static final long CHARACTER_ID = 1001L;
  private static final int TARGET_SLOT = 0;
  private static final int WRITER_THREADS = 8;
  private static final int READER_THREADS = 8;
  private static final int WRITES_PER_WRITER = 200;
  private static final int TOTAL_EXPECTED_WRITES = WRITER_THREADS * WRITES_PER_WRITER;

  private L099_AtomicInventorySlotGuardTest() {}

  public static void main(String[] args) throws Exception {
    Path root = Files.createTempDirectory("l099-atomic-inventory-slot-");
    try {
      verifyLegacyInventoryDaoReproducesTear(root.resolve("legacy-d3.db"));
      verifyGuardZeroTearUnderD3Load(root.resolve("guard-d3.db"));
      verifyInsertBusyRetriesAndPreventsLoss(root.resolve("busy-retry.db"));
      verifyWrappedSqliteBusyRetriesAndSucceeds(root.resolve("wrapped-busy-retry.db"));
      verifyNextExceptionWrappedLockedRetries(root.resolve("next-ex-retry.db"));
      verifyCyclicNextExceptionFailsFast(root.resolve("cyclic-next-ex.db"));
      verifyInsertBusyExhaustionPreservesOriginalItem(root.resolve("busy-exhaust.db"));
      verifyInvalidStackCountFailsFastWithoutRetry(root.resolve("invalid-stack.db"));
      verifyForeignKeyConstraintFailsFastWithoutRetry(root.resolve("fk-constraint.db"));
      verifyColumnAndSlotKeyParity(root.resolve("parity.db"));
      System.out.println("L099_AtomicInventorySlotGuardTest PASSED");
    } finally {
      deleteTree(root);
    }
  }

  private static void verifyLegacyInventoryDaoReproducesTear(Path dbFile) throws Exception {
    try (Database db = new Database(dbFile.toString())) {
      initInventoryTable(db, false);
      InventoryDao dao = new InventoryDao(db);
      seedInitialSlot0(dao);
      ConcurrencyStats stats = runD3Stress(db, false);
      System.out.printf(
          "[D3-LEGACY] writesOk=%d totalReads=%d tornEmptySlotReads=%d "
              + "duplicateSlotReads=%d finalSlot0Rows=%d%n",
          stats.writesOk(),
          stats.totalReads(),
          stats.tornEmptySlotReads(),
          stats.duplicateSlotReads(),
          stats.finalSlot0Rows());
      check(stats.totalReads() > 0, "legacy stress must perform concurrent reads");
      check(
          stats.tornEmptySlotReads() > 0 || stats.duplicateSlotReads() > 0,
          "legacy InventoryDao.put expected to reproduce torn empty or duplicate slot reads");
    }
  }

  private static void verifyGuardZeroTearUnderD3Load(Path dbFile) throws Exception {
    try (Database db = new Database(dbFile.toString())) {
      initInventoryTable(db, false);
      L099_AtomicInventorySlotGuard.putAtomic(
          db, CHARACTER_ID, TARGET_SLOT, 1L, 0L, "SeedWeapon", 100L, "RARE", 100.0, 1);
      ConcurrencyStats stats = runD3Stress(db, true);
      System.out.printf(
          "[D3-GUARD]  writesOk=%d totalReads=%d tornEmptySlotReads=%d "
              + "duplicateSlotReads=%d finalSlot0Rows=%d%n",
          stats.writesOk(),
          stats.totalReads(),
          stats.tornEmptySlotReads(),
          stats.duplicateSlotReads(),
          stats.finalSlot0Rows());
      check(
          stats.writesOk() == TOTAL_EXPECTED_WRITES,
          "expected writesOk=" + TOTAL_EXPECTED_WRITES + ", got " + stats.writesOk());
      check(stats.totalReads() > 0, "guard stress must perform concurrent reads");
      check(
          stats.tornEmptySlotReads() == 0,
          "expected tornEmptySlotReads==0, got " + stats.tornEmptySlotReads());
      check(
          stats.duplicateSlotReads() == 0,
          "expected duplicateSlotReads==0, got " + stats.duplicateSlotReads());
      check(
          stats.finalSlot0Rows() == 1,
          "expected finalSlot0Rows==1, got " + stats.finalSlot0Rows());
    }
  }

  private static ConcurrencyStats runD3Stress(Database db, boolean useGuard) throws Exception {
    ExecutorService pool = Executors.newFixedThreadPool(WRITER_THREADS + READER_THREADS);
    CountDownLatch ready = new CountDownLatch(WRITER_THREADS + READER_THREADS);
    CountDownLatch start = new CountDownLatch(1);
    CountDownLatch writersDone = new CountDownLatch(WRITER_THREADS);
    AtomicBoolean running = new AtomicBoolean(true);
    AtomicInteger writesOk = new AtomicInteger();
    AtomicInteger totalReads = new AtomicInteger();
    AtomicInteger tornEmpty = new AtomicInteger();
    AtomicInteger duplicateRows = new AtomicInteger();
    AtomicReference<Throwable> firstError = new AtomicReference<>();

    try {
      submitWriters(db, useGuard, pool, ready, start, writersDone, writesOk, firstError);
      submitReaders(
          db, pool, ready, start, running, totalReads, tornEmpty, duplicateRows, firstError);
      check(ready.await(15, TimeUnit.SECONDS), "worker threads failed to become ready");
      start.countDown();
      check(writersDone.await(90, TimeUnit.SECONDS), "writer threads timed out");
      running.set(false);
    } finally {
      pool.shutdown();
      check(pool.awaitTermination(30, TimeUnit.SECONDS), "executor failed to terminate");
    }
    if (useGuard && firstError.get() != null) {
      throw new AssertionError("guard stress encountered unexpected error", firstError.get());
    }
    int finalRows = countSlotRows(db, CHARACTER_ID, TARGET_SLOT);
    return new ConcurrencyStats(
        writesOk.get(), totalReads.get(), tornEmpty.get(), duplicateRows.get(), finalRows);
  }

  private static void submitWriters(
      Database db,
      boolean useGuard,
      ExecutorService pool,
      CountDownLatch ready,
      CountDownLatch start,
      CountDownLatch writersDone,
      AtomicInteger writesOk,
      AtomicReference<Throwable> firstError) {
    InventoryDao dao = new InventoryDao(db);
    for (int w = 0; w < WRITER_THREADS; w++) {
      final int writerId = w;
      pool.submit(
          () -> {
            ready.countDown();
            try {
              start.await();
              runWriterLoop(db, dao, useGuard, writerId, writesOk);
            } catch (Throwable failure) {
              firstError.compareAndSet(null, failure);
            } finally {
              writersDone.countDown();
            }
          });
    }
  }

  private static void runWriterLoop(
      Database db, InventoryDao dao, boolean useGuard, int writerId, AtomicInteger writesOk) {
    for (int i = 0; i < WRITES_PER_WRITER; i++) {
      long serial = ((long) writerId << 16) + i + 10L;
      String itemId = "Weapon_" + writerId + "_" + i;
      if (useGuard) {
        L099_AtomicInventorySlotGuard.putAtomic(
            db, CHARACTER_ID, TARGET_SLOT, serial, 0L, itemId, 500L + i, "EPIC", 99.5, 1);
      } else {
        dao.put(CHARACTER_ID, TARGET_SLOT, serial, 0L, itemId, 500L + i, "EPIC", 99.5, 1);
      }
      writesOk.incrementAndGet();
    }
  }

  private static void submitReaders(
      Database db,
      ExecutorService pool,
      CountDownLatch ready,
      CountDownLatch start,
      AtomicBoolean running,
      AtomicInteger totalReads,
      AtomicInteger tornEmpty,
      AtomicInteger duplicateRows,
      AtomicReference<Throwable> firstError) {
    for (int r = 0; r < READER_THREADS; r++) {
      pool.submit(
          () -> {
            ready.countDown();
            try {
              start.await();
              runReaderLoop(db, running, totalReads, tornEmpty, duplicateRows);
            } catch (Throwable failure) {
              firstError.compareAndSet(null, failure);
            }
          });
    }
  }

  private static void runReaderLoop(
      Database db,
      AtomicBoolean running,
      AtomicInteger totalReads,
      AtomicInteger tornEmpty,
      AtomicInteger duplicateRows)
      throws SQLException {
    while (running.get()) {
      int count = countSlotRows(db, CHARACTER_ID, TARGET_SLOT);
      totalReads.incrementAndGet();
      if (count == 0) {
        tornEmpty.incrementAndGet();
      } else if (count > 1) {
        duplicateRows.incrementAndGet();
      }
    }
  }

  private static void verifyInsertBusyRetriesAndPreventsLoss(Path dbFile) throws Exception {
    try (Database db = new Database(dbFile.toString())) {
      initInventoryTable(db, false);
      L099_AtomicInventorySlotGuard.putAtomic(
          db, CHARACTER_ID, TARGET_SLOT, 10L, 0L, "OriginalSword", 10L, "LEGEND", 100.0, 1);
      AtomicInteger attempts = new AtomicInteger();
      AtomicInteger remainingBusyFailures = new AtomicInteger(2);
      Callable<Connection> opener =
          () -> {
            attempts.incrementAndGet();
            return wrapInsertBusy(db.open(), remainingBusyFailures);
          };
      L099_AtomicInventorySlotGuard.putAtomicWithOpener(
          opener, 5, 1L, CHARACTER_ID, TARGET_SLOT, 20L, 0L, "UpgradedSword", 20L, "MYTHIC", 88.0, 1);
      check(attempts.get() == 3, "expected 3 attempts after 2 SQLITE_BUSY faults, got " + attempts.get());
      InventoryDao dao = new InventoryDao(db);
      List<InventoryDao.Item> items = dao.listByCharacter(CHARACTER_ID);
      check(items.size() == 1, "expected 1 item after retry success, got " + items.size());
      check("UpgradedSword".equals(items.get(0).itemId()), "expected UpgradedSword after retry");
    }
  }

  private static void verifyWrappedSqliteBusyRetriesAndSucceeds(Path dbFile) throws Exception {
    try (Database db = new Database(dbFile.toString())) {
      initInventoryTable(db, false);
      L099_AtomicInventorySlotGuard.putAtomic(
          db, CHARACTER_ID, TARGET_SLOT, 15L, 0L, "WrappedOriginal", 15L, "LEGEND", 100.0, 1);
      AtomicInteger attempts = new AtomicInteger();
      AtomicInteger remainingFaults = new AtomicInteger(1);
      Supplier<SQLException> wrappedBusy =
          () ->
              new SQLException(
                  "wrapped driver error",
                  new SQLiteException("locked", SQLiteErrorCode.SQLITE_BUSY));
      Callable<Connection> opener =
          () -> {
            attempts.incrementAndGet();
            return wrapInsertFailure(db.open(), remainingFaults, wrappedBusy);
          };
      L099_AtomicInventorySlotGuard.putAtomicWithOpener(
          opener, 4, 1L, CHARACTER_ID, TARGET_SLOT, 25L, 0L, "WrappedUpgraded", 25L, "MYTHIC", 95.0, 1);
      check(
          attempts.get() == 2,
          "expected 2 attempts after 1 wrapped SQLITE_BUSY fault, got " + attempts.get());
      InventoryDao dao = new InventoryDao(db);
      List<InventoryDao.Item> items = dao.listByCharacter(CHARACTER_ID);
      check(items.size() == 1, "expected 1 item after wrapped retry, got " + items.size());
      check("WrappedUpgraded".equals(items.get(0).itemId()), "expected WrappedUpgraded after retry");
    }
  }

  private static void verifyNextExceptionWrappedLockedRetries(Path dbFile) throws Exception {
    try (Database db = new Database(dbFile.toString())) {
      initInventoryTable(db, false);
      L099_AtomicInventorySlotGuard.putAtomic(
          db, CHARACTER_ID, TARGET_SLOT, 16L, 0L, "NextExOriginal", 16L, "RARE", 100.0, 1);
      AtomicInteger attempts = new AtomicInteger();
      AtomicInteger remainingFaults = new AtomicInteger(1);
      Supplier<SQLException> nextExWrappedLocked =
          () -> {
            SQLException outer = new SQLException("outer batch error");
            outer.setNextException(
                new SQLException(
                    "wrapped next error",
                    new SQLiteException("table locked", SQLiteErrorCode.SQLITE_LOCKED)));
            return outer;
          };
      Callable<Connection> opener =
          () -> {
            attempts.incrementAndGet();
            return wrapInsertFailure(db.open(), remainingFaults, nextExWrappedLocked);
          };
      L099_AtomicInventorySlotGuard.putAtomicWithOpener(
          opener, 4, 1L, CHARACTER_ID, TARGET_SLOT, 26L, 0L, "NextExUpgraded", 26L, "EPIC", 90.0, 1);
      check(
          attempts.get() == 2,
          "expected 2 attempts for nextException wrapped SQLITE_LOCKED, got " + attempts.get());
      InventoryDao.Item updated = new InventoryDao(db).at(CHARACTER_ID, TARGET_SLOT);
      check(updated != null && "NextExUpgraded".equals(updated.itemId()), "expected NextExUpgraded");
    }
  }

  private static void verifyCyclicNextExceptionFailsFast(Path dbFile) throws Exception {
    try (Database db = new Database(dbFile.toString())) {
      initInventoryTable(db, false);
      L099_AtomicInventorySlotGuard.putAtomic(
          db, CHARACTER_ID, TARGET_SLOT, 17L, 0L, "CyclicOriginal", 17L, "RARE", 100.0, 1);
      AtomicInteger attempts = new AtomicInteger();
      AtomicInteger remainingFaults = new AtomicInteger(1);
      Supplier<SQLException> cyclicFailure =
          () ->
              new SQLException("cyclic non-busy error") {
                @Override
                public SQLException getNextException() {
                  return this;
                }
              };
      Callable<Connection> opener =
          () -> {
            attempts.incrementAndGet();
            return wrapInsertFailure(db.open(), remainingFaults, cyclicFailure);
          };
      IllegalStateException caught = null;
      try {
        L099_AtomicInventorySlotGuard.putAtomicWithOpener(
            opener, 4, 1L, CHARACTER_ID, TARGET_SLOT, 27L, 0L, "CyclicItem", 27L, "LOW", 50.0, 1);
      } catch (IllegalStateException ex) {
        caught = ex;
      }
      check(caught != null, "cyclic non-busy SQLException must fail fast with IllegalStateException");
      check(
          attempts.get() == 1,
          "cyclic non-busy SQLException must not retry, attempts=" + attempts.get());
      InventoryDao.Item existing = new InventoryDao(db).at(CHARACTER_ID, TARGET_SLOT);
      check(existing != null && "CyclicOriginal".equals(existing.itemId()), "original item intact");
    }
  }

  private static void verifyInsertBusyExhaustionPreservesOriginalItem(Path dbFile) throws Exception {
    try (Database db = new Database(dbFile.toString())) {
      initInventoryTable(db, false);
      L099_AtomicInventorySlotGuard.putAtomic(
          db, CHARACTER_ID, TARGET_SLOT, 77L, 0L, "PreciousRelic", 77L, "MYTHIC", 100.0, 1);
      AtomicInteger attempts = new AtomicInteger();
      AtomicInteger alwaysBusy = new AtomicInteger(100);
      Callable<Connection> opener =
          () -> {
            attempts.incrementAndGet();
            return wrapInsertBusy(db.open(), alwaysBusy);
          };
      IllegalStateException caught = null;
      try {
        L099_AtomicInventorySlotGuard.putAtomicWithOpener(
            opener, 4, 1L, CHARACTER_ID, TARGET_SLOT, 88L, 0L, "NewRelic", 88L, "EPIC", 50.0, 1);
      } catch (IllegalStateException ex) {
        caught = ex;
      }
      check(caught != null, "expected IllegalStateException on SQLITE_BUSY exhaustion");
      check(attempts.get() == 4, "expected 4 bounded attempts, got " + attempts.get());
      InventoryDao dao = new InventoryDao(db);
      List<InventoryDao.Item> items = dao.listByCharacter(CHARACTER_ID);
      check(items.size() == 1, "original item must survive rollback, got count=" + items.size());
      check("PreciousRelic".equals(items.get(0).itemId()), "original item must remain PreciousRelic");
    }
  }

  private static void verifyInvalidStackCountFailsFastWithoutRetry(Path dbFile) throws Exception {
    try (Database db = new Database(dbFile.toString())) {
      initInventoryTable(db, false);
      L099_AtomicInventorySlotGuard.putAtomic(
          db, CHARACTER_ID, TARGET_SLOT, 11L, 0L, "SafeItem", 11L, "RARE", 100.0, 1);
      AtomicInteger openCalls = new AtomicInteger();
      Callable<Connection> opener =
          () -> {
            openCalls.incrementAndGet();
            return db.open();
          };
      for (int badStack : new int[] {0, -5}) {
        IllegalArgumentException caught = null;
        try {
          L099_AtomicInventorySlotGuard.putAtomicWithOpener(
              opener, 5, 1L, CHARACTER_ID, TARGET_SLOT, 12L, 0L, "BadItem", 12L, "LOW", 10.0, badStack);
        } catch (IllegalArgumentException ex) {
          caught = ex;
        }
        check(caught != null, "stackCount=" + badStack + " must throw IllegalArgumentException");
      }
      check(openCalls.get() == 0, "invalid stackCount must not open DB or retry");
      InventoryDao.Item existing = new InventoryDao(db).at(CHARACTER_ID, TARGET_SLOT);
      check(existing != null && "SafeItem".equals(existing.itemId()), "existing item must remain intact");
    }
  }

  private static void verifyForeignKeyConstraintFailsFastWithoutRetry(Path dbFile) throws Exception {
    try (Database db = new Database(dbFile.toString())) {
      initInventoryTable(db, true);
      exec(db, "INSERT INTO game_character(id) VALUES(" + CHARACTER_ID + ")");
      L099_AtomicInventorySlotGuard.putAtomic(
          db, CHARACTER_ID, TARGET_SLOT, 31L, 0L, "ValidFkItem", 31L, "RARE", 100.0, 1);
      AtomicInteger attempts = new AtomicInteger();
      Callable<Connection> opener =
          () -> {
            attempts.incrementAndGet();
            return db.open();
          };
      IllegalStateException caught = null;
      try {
        L099_AtomicInventorySlotGuard.putAtomicWithOpener(
            opener, 5, 1L, 999999L, TARGET_SLOT, 32L, 0L, "OrphanItem", 32L, "LOW", 10.0, 1);
      } catch (IllegalStateException ex) {
        caught = ex;
      }
      check(caught != null, "foreign key violation must throw IllegalStateException");
      check(caught.getCause() instanceof SQLException, "cause must be SQLException");
      check(attempts.get() == 1, "SQLITE_CONSTRAINT must not retry, attempts=" + attempts.get());
      InventoryDao.Item existing = new InventoryDao(db).at(CHARACTER_ID, TARGET_SLOT);
      check(existing != null && "ValidFkItem".equals(existing.itemId()), "valid character row intact");
    }
  }

  private static void verifyColumnAndSlotKeyParity(Path dbFile) throws Exception {
    try (Database db = new Database(dbFile.toString())) {
      initInventoryTable(db, false);
      InventoryDao dao = new InventoryDao(db);
      dao.put(CHARACTER_ID, 3, 1234L, 56L, "ParityBlade", 999L, "EPIC", 77.25, 4);
      L099_AtomicInventorySlotGuard.putAtomic(
          db, CHARACTER_ID + 1, 3, 1234L, 56L, "ParityBlade", 999L, "EPIC", 77.25, 4);
      InventoryDao.Item legacy = dao.at(CHARACTER_ID, 3);
      InventoryDao.Item guarded = dao.at(CHARACTER_ID + 1, 3);
      check(legacy != null && guarded != null, "both parity items must exist");
      check(guarded.slotKey() == InventoryDao.SLOT_KEY_BASE + 3, "slot_key formula mismatch");
      check(legacy.slotKey() == guarded.slotKey(), "slotKey parity mismatch");
      check(legacy.slotIndex() == guarded.slotIndex(), "slotIndex parity mismatch");
      check(legacy.serial() == guarded.serial(), "serial parity mismatch");
      check(legacy.serialHi() == guarded.serialHi(), "serialHi parity mismatch");
      check(legacy.itemId().equals(guarded.itemId()), "itemId parity mismatch");
      check(legacy.rowId() == guarded.rowId(), "rowId parity mismatch");
      check(legacy.grade().equals(guarded.grade()), "grade parity mismatch");
      check(Double.compare(legacy.durability(), guarded.durability()) == 0, "durability parity mismatch");
      check(legacy.stackCount() == guarded.stackCount(), "stackCount parity mismatch");
      check(!guarded.equipped() && legacy.equipped() == guarded.equipped(), "equipped parity mismatch");
    }
  }

  private static Connection wrapInsertBusy(Connection delegate, AtomicInteger remainingBusy) {
    return wrapInsertFailure(
        delegate,
        remainingBusy,
        () ->
            new SQLException(
                "[SQLITE_BUSY] The database file is locked (injected on INSERT)",
                "SQLITE_BUSY",
                SQLiteErrorCode.SQLITE_BUSY.code));
  }

  private static Connection wrapInsertFailure(
      Connection delegate, AtomicInteger remainingFaults, Supplier<SQLException> failureFactory) {
    return (Connection)
        Proxy.newProxyInstance(
            Connection.class.getClassLoader(),
            new Class<?>[] {Connection.class},
            (proxy, method, args) -> {
              if ("prepareStatement".equals(method.getName()) && args != null && args.length >= 1) {
                String sql = String.valueOf(args[0]);
                PreparedStatement realStmt = (PreparedStatement) invokeUnwrapped(method, delegate, args);
                if (sql.trim().toUpperCase().startsWith("INSERT")) {
                  return wrapStatementFailure(realStmt, remainingFaults, failureFactory);
                }
                return realStmt;
              }
              return invokeUnwrapped(method, delegate, args);
            });
  }

  private static PreparedStatement wrapStatementFailure(
      PreparedStatement delegate,
      AtomicInteger remainingFaults,
      Supplier<SQLException> failureFactory) {
    return (PreparedStatement)
        Proxy.newProxyInstance(
            PreparedStatement.class.getClassLoader(),
            new Class<?>[] {PreparedStatement.class},
            (proxy, method, args) -> {
              if ("executeUpdate".equals(method.getName())
                  && remainingFaults.getAndDecrement() > 0) {
                throw failureFactory.get();
              }
              return invokeUnwrapped(method, delegate, args);
            });
  }

  private static Object invokeUnwrapped(Method method, Object target, Object[] args)
      throws Throwable {
    try {
      return method.invoke(target, args);
    } catch (InvocationTargetException ex) {
      throw ex.getTargetException();
    }
  }

  private static void initInventoryTable(Database db, boolean withForeignKey) throws Exception {
    if (withForeignKey) {
      exec(db, "CREATE TABLE IF NOT EXISTS game_character(id INTEGER PRIMARY KEY)");
    }
    String fkClause = withForeignKey ? " REFERENCES game_character(id)" : "";
    exec(
        db,
        "CREATE TABLE IF NOT EXISTS character_inventory("
            + "id INTEGER PRIMARY KEY AUTOINCREMENT,"
            + "character_id INTEGER NOT NULL"
            + fkClause
            + ","
            + "slot_key INTEGER NOT NULL,"
            + "slot_index INTEGER NOT NULL,"
            + "item_serial INTEGER NOT NULL,"
            + "item_serial_hi INTEGER DEFAULT 0,"
            + "item_id TEXT NOT NULL,"
            + "item_row_id INTEGER DEFAULT 0,"
            + "grade TEXT DEFAULT 'LOW',"
            + "durability REAL DEFAULT 100,"
            + "stack_count INTEGER DEFAULT 1,"
            + "equipped INTEGER DEFAULT 0,"
            + "enhance_level INTEGER NOT NULL DEFAULT 0,"
            + "created_at TEXT DEFAULT CURRENT_TIMESTAMP,"
            + "option_choice TEXT,"
            + "expire_time TEXT,"
            + "tab INTEGER NOT NULL DEFAULT 0)");
  }

  private static void seedInitialSlot0(InventoryDao dao) {
    dao.put(CHARACTER_ID, TARGET_SLOT, 1L, 0L, "SeedWeapon", 100L, "RARE", 100.0, 1);
  }

  private static int countSlotRows(Database db, long characterId, int slotIndex)
      throws SQLException {
    String sql =
        "SELECT COUNT(*) FROM character_inventory WHERE character_id = ? AND slot_index = ?";
    try (Connection conn = db.open();
        PreparedStatement stmt = conn.prepareStatement(sql)) {
      stmt.setLong(1, characterId);
      stmt.setInt(2, slotIndex);
      try (ResultSet rs = stmt.executeQuery()) {
        return rs.next() ? rs.getInt(1) : 0;
      }
    }
  }

  private static void exec(Database db, String sql) throws Exception {
    try (Connection conn = db.open();
        Statement stmt = conn.createStatement()) {
      stmt.execute(sql);
    }
  }

  private static void check(boolean condition, String message) {
    if (!condition) {
      throw new AssertionError("FAIL: " + message);
    }
  }

  private static void deleteTree(Path root) throws Exception {
    if (!Files.exists(root)) {
      return;
    }
    try (var walk = Files.walk(root)) {
      for (Path path : walk.sorted(Comparator.reverseOrder()).toList()) {
        Files.deleteIfExists(path);
      }
    }
  }

  private record ConcurrencyStats(
      int writesOk,
      int totalReads,
      int tornEmptySlotReads,
      int duplicateSlotReads,
      int finalSlot0Rows) {}
}
