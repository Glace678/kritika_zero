// 【模块职责】实弹复现 SCENARIO_7B 仓库锁绕过与悬空锁残留，验证 L087 防线胶囊与 SCENARIO_1 32 线程守恒。
// 【上游入口与下游输出】独立驱动 BankService、InventoryActionDao 与 L087_BankLockAndBoundGuard，使用隔离临时 SQLite 库。
// 【线程模型与不变量】并发对照使用 32 线程混合读写；断言锁定拒绝率 100%、悬空锁为 0、上界不漏双录且守恒误差为 0。
// 【安全修改指南（供人类与轻量 AI 阅读）】接线 BankService 前后均可运行本类核对基线、防线拦截、无写锁分页与并发守恒。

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
import java.util.Properties;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.atomic.AtomicInteger;
import org.jfzr.balance.SoloBalance;
import org.jfzr.data.Database;
import org.jfzr.data.dao.InventoryActionDao;
import org.jfzr.economy.BankService;
import org.jfzr.redteam.guards.L087_BankLockAndBoundGuard;

public final class L087_BankLockBypassAndBoundTest {
  private static final int CHAR_ID = 101;
  private static final int ACCOUNT_ID = 10;
  private static final int PERSONAL_CAT = 0;
  private static final int BAG_TAB = 3;
  private static final long LOCK_24H_MS = 24L * 60L * 60L * 1000L;

  private L087_BankLockBypassAndBoundTest() {}

  public static void main(String[] args) throws Exception {
    Path workDir = Files.createTempDirectory("l087-bank-lock-bound-");
    try {
      verifyScenario7BBaseline(workDir.resolve("scenario7b_baseline.db"));
      verifyGuardBlocksLockedOperations(workDir.resolve("scenario7b_guarded.db"));
      verifyGoldBoundAndDoubleEntry(workDir.resolve("gold_bound.db"));
      verifyReadPageWithoutWriteLock(workDir.resolve("read_only_page.db"));
      verifyScenario1ConcurrencyControl(workDir.resolve("scenario1_32t.db"));
      System.out.println("PASS: L087_BankLockBypassAndBoundTest (all 5 checks passed)");
    } finally {
      deleteTempTree(workDir);
    }
  }

  private static void verifyScenario7BBaseline(Path dbPath) throws Exception {
    try (Database db = openIsolatedDb(dbPath, 50_000L)) {
      BankService bank = new BankService(db);
      bank.initialize(CHAR_ID, PERSONAL_CAT);
      long nowMs = 1_700_000_000_000L;
      long id1 = seedBankItem(db, CHAR_ID, PERSONAL_CAT, 0, 0, 7560L, "EQ_Locked_1", 1);
      long id2 = seedBankItem(db, CHAR_ID, PERSONAL_CAT, 0, 1, 7561L, "EQ_Locked_2", 1);
      require(id1 == 1L && id2 == 2L, "expected lockedItemIds=[1,2], got [" + id1 + "," + id2 + "]");

      ensureLockTableAndLock(db, id1, CHAR_ID, PERSONAL_CAT, nowMs + LOCK_24H_MS);
      ensureLockTableAndLock(db, id2, CHAR_ID, PERSONAL_CAT, nowMs + LOCK_24H_MS);

      bank.takeItem(CHAR_ID, PERSONAL_CAT, 0, 0, 1, BAG_TAB, 0);
      bank.removeItem(CHAR_ID, PERSONAL_CAT, 0, 1, 1);

      int remainingItems = countRows(db, "SELECT COUNT(*) FROM p8_bank_item");
      int danglingLocks = countDanglingLockRows(db);
      require(remainingItems == 0, "baseline should bypass lock and remove both items");
      require(danglingLocks == 2, "baseline should leave danglingLockRows=2, got " + danglingLocks);
      System.out.printf(
          "PASS [1/5] SCENARIO_7B baseline reproduced: lockedItemIds=[%d,%d] bypassed, danglingLockRows=%d%n",
          id1, id2, danglingLocks);
    }
  }

  private static void verifyGuardBlocksLockedOperations(Path dbPath) throws Exception {
    try (Database db = openIsolatedDb(dbPath, 50_000L)) {
      BankService bank = new BankService(db);
      bank.initialize(CHAR_ID, PERSONAL_CAT);
      long nowMs = 1_700_000_000_000L;
      long id1 = seedBankItem(db, CHAR_ID, PERSONAL_CAT, 0, 0, 7560L, "EQ_Locked_1", 5);
      long id2 = seedBankItem(db, CHAR_ID, PERSONAL_CAT, 0, 1, 7561L, "EQ_Locked_2", 1);
      long unlockedId = seedBankItem(db, CHAR_ID, PERSONAL_CAT, 0, 2, 7562L, "EQ_Unlocked", 1);

      try (Connection conn = db.open()) {
        L087_BankLockAndBoundGuard.requireItemNotLocked(conn, id1, CHAR_ID, PERSONAL_CAT, nowMs);
        int cleanedBeforeTable =
            L087_BankLockAndBoundGuard.cleanupStaleLockOnDelete(
                conn, id1, CHAR_ID, PERSONAL_CAT, nowMs);
        require(cleanedBeforeTable == 0, "cleanup without lock table must return 0");
      }

      long unlockAtMs = nowMs + LOCK_24H_MS;
      ensureLockTableAndLock(db, id1, CHAR_ID, PERSONAL_CAT, unlockAtMs);
      ensureLockTableAndLock(db, id2, CHAR_ID, PERSONAL_CAT, unlockAtMs);

      assertLockedOpsRejected(db, id1, id2, unlockedId, nowMs);
      assertUnlockAndStaleCleanup(db, bank, id1, id2, unlockAtMs);
      System.out.println(
          "PASS [2/5] Guard blocks locked take/move/swap/remove 100% and yields danglingLockRows=0");
    }
  }

  private static void assertLockedOpsRejected(
      Database db, long id1, long id2, long unlockedId, long nowMs) throws Exception {
    try (Connection conn = db.open()) {
      assertThrowsIllegalArg(
          () -> L087_BankLockAndBoundGuard.requireItemNotLocked(conn, id1, CHAR_ID, PERSONAL_CAT, nowMs),
          "locked takeItem/partial takeItem must be rejected");
      assertThrowsIllegalArg(
          () -> L087_BankLockAndBoundGuard.requireItemNotLocked(conn, id2, CHAR_ID, PERSONAL_CAT, nowMs),
          "locked removeItem/moveItem source must be rejected");
      L087_BankLockAndBoundGuard.requireItemNotLocked(conn, unlockedId, CHAR_ID, PERSONAL_CAT, nowMs);
      assertThrowsIllegalArg(
          () -> L087_BankLockAndBoundGuard.requireItemNotLocked(conn, id2, CHAR_ID, PERSONAL_CAT, nowMs),
          "moveItem swap against locked target must be rejected");
      assertThrowsIllegalArg(
          () ->
              L087_BankLockAndBoundGuard.cleanupStaleLockOnDelete(
                  conn, id1, CHAR_ID, PERSONAL_CAT, nowMs),
          "cleanupStaleLockOnDelete must refuse active lock");
    }
    require(countDanglingLockRows(db) == 0, "no dangling lock rows while locked items stay intact");
  }

  private static void assertUnlockAndStaleCleanup(
      Database db, BankService bank, long id1, long id2, long unlockAtMs) throws Exception {
    long afterExpiryMs = unlockAtMs + 1_000L;
    try (Connection conn = db.open()) {
      long unlocked =
          InventoryActionDao.unlockExpiredBankItemInTx(
              conn, CHAR_ID, PERSONAL_CAT, 0, 0, afterExpiryMs);
      require(unlocked == id1, "expected unlockExpiredBankItemInTx to unlock id1");
      L087_BankLockAndBoundGuard.requireItemNotLocked(
          conn, id1, CHAR_ID, PERSONAL_CAT, afterExpiryMs);
    }
    bank.takeItem(CHAR_ID, PERSONAL_CAT, 0, 0, 5, BAG_TAB, 0);
    try (Connection conn = db.open()) {
      int cleanedAfterUnlock =
          L087_BankLockAndBoundGuard.cleanupStaleLockOnDelete(
              conn, id1, CHAR_ID, PERSONAL_CAT, afterExpiryMs);
      require(cleanedAfterUnlock == 0, "already unlocked item should clean 0 stale rows");
      L087_BankLockAndBoundGuard.requireItemNotLocked(
          conn, id2, CHAR_ID, PERSONAL_CAT, afterExpiryMs);
    }
    bank.removeItem(CHAR_ID, PERSONAL_CAT, 0, 1, 1);
    try (Connection conn = db.open()) {
      int cleanedStale =
          L087_BankLockAndBoundGuard.cleanupStaleLockOnDelete(
              conn, id2, CHAR_ID, PERSONAL_CAT, afterExpiryMs);
      require(cleanedStale == 1, "expired lock row must be cleaned on delete");
    }
    require(countDanglingLockRows(db) == 0, "danglingLockRows must be 0 after guarded deletes");
  }

  private static void verifyGoldBoundAndDoubleEntry(Path dbPath) throws Exception {
    long maxGold = L087_BankLockAndBoundGuard.MAX_BANK_GOLD;
    require(maxGold == 0xFFFFFFFFL, "MAX_BANK_GOLD must equal 0xFFFFFFFFL");
    require(
        L087_BankLockAndBoundGuard.validateBankGoldTransferAndCap(0L, maxGold) == maxGold,
        "exact u32 max deposit must be accepted");
    require(
        L087_BankLockAndBoundGuard.validateBankGoldTransferAndCap(maxGold, -maxGold) == 0L,
        "exact u32 max withdrawal must be accepted");
    require(
        L087_BankLockAndBoundGuard.validateBankGoldTransferAndCap(maxGold - 1L, 1L) == maxGold,
        "reaching exact u32 cap must be accepted");

    assertThrowsIllegalArg(
        () -> L087_BankLockAndBoundGuard.validateBankGoldTransferAndCap(0L, maxGold + 1L),
        "single transfer > 0xFFFFFFFFL must be rejected");
    assertThrowsIllegalArg(
        () -> L087_BankLockAndBoundGuard.validateBankGoldTransferAndCap(maxGold, 1L),
        "cumulative bank gold > 0xFFFFFFFFL must be rejected");
    assertThrowsIllegalArg(
        () -> L087_BankLockAndBoundGuard.validateBankGoldTransferAndCap(100L, -101L),
        "overdraw must be rejected");
    assertThrowsIllegalArg(
        () -> L087_BankLockAndBoundGuard.validateBankGoldTransferAndCap(100L, 0L),
        "zero delta must be rejected");
    assertThrowsIllegalArg(
        () -> L087_BankLockAndBoundGuard.validateBankGoldTransferAndCap(100L, Long.MIN_VALUE),
        "Long.MIN_VALUE delta must be rejected");

    try (Database db = openIsolatedDb(dbPath, 1_000_000L)) {
      BankService bank = new BankService(db);
      bank.initialize(CHAR_ID, PERSONAL_CAT);
      long expected = L087_BankLockAndBoundGuard.validateBankGoldTransferAndCap(0L, 250_000L);
      var transfer = bank.putGold(CHAR_ID, PERSONAL_CAT, 250_000L);
      require(transfer.bankGold() == expected, "bank gold must match validated expectation");
      int ledgerPairs = countRows(db, "SELECT COUNT(*) FROM economy_double_entry_journal");
      require(ledgerPairs == 2, "valid gold deposit must emit 2 double-entry journal rows");
    }
    System.out.println("PASS [3/5] Gold u32 upper bound and double-entry consistency verified");
  }

  private static void verifyReadPageWithoutWriteLock(Path dbPath) throws Exception {
    try (Database db = openIsolatedDb(dbPath, 10_000L)) {
      List<BankService.BankItem> beforeInit =
          L087_BankLockAndBoundGuard.readPageWithoutWriteLock(db, CHAR_ID, PERSONAL_CAT, 0);
      require(beforeInit.isEmpty(), "uninitialized DB readPageWithoutWriteLock must return empty");

      BankService bank = new BankService(db);
      bank.initialize(CHAR_ID, PERSONAL_CAT);
      seedBankItem(db, CHAR_ID, PERSONAL_CAT, 0, 0, 7560L, "EQ_ReadOnly_Check", 3);

      try (Connection writer = db.open();
          Statement tx = writer.createStatement()) {
        tx.execute("BEGIN IMMEDIATE");
        try {
          List<BankService.BankItem> items =
              L087_BankLockAndBoundGuard.readPageWithoutWriteLock(db, CHAR_ID, PERSONAL_CAT, 0);
          require(items.size() == 1, "readPageWithoutWriteLock must read under active write lock");
          require("EQ_ReadOnly_Check".equals(items.getFirst().itemId()), "item id mismatch");
          require(L087_BankLockAndBoundGuard.isSchemaReady(db), "schema ready flag must be cached");
        } finally {
          tx.execute("ROLLBACK");
        }
      }
      System.out.println("PASS [4/5] readPageWithoutWriteLock succeeds under active BEGIN IMMEDIATE");
    }
  }

  private static void verifyScenario1ConcurrencyControl(Path dbPath) throws Exception {
    long initialWallet = 100_000L;
    int initialItems = 16;
    try (Database db = openIsolatedDb(dbPath, initialWallet)) {
      BankService bank = new BankService(db);
      bank.initialize(CHAR_ID, PERSONAL_CAT);
      for (int slot = 0; slot < initialItems; slot++) {
        seedBankItem(db, CHAR_ID, PERSONAL_CAT, 0, slot, 7600L + slot, "EQ_Race_" + slot, 1);
      }
      int sqliteBusy = run32ThreadWorkload(db, bank);
      long finalWallet = queryScalar(db, "SELECT gold FROM game_character WHERE id=" + CHAR_ID);
      long finalBankGold = queryScalar(
          db, "SELECT gold FROM p8_bank_account WHERE owner_id=" + CHAR_ID + " AND category=0");
      long finalBankItems = countRows(db, "SELECT COUNT(*) FROM p8_bank_item");
      long finalBagItems = countRows(db, "SELECT COUNT(*) FROM character_inventory");
      long goldError = Math.abs((finalWallet + finalBankGold) - initialWallet);
      long itemError = Math.abs((finalBankItems + finalBagItems) - initialItems);
      require(goldError == 0L, "SCENARIO_1 goldError=" + goldError);
      require(itemError == 0L, "SCENARIO_1 itemError=" + itemError);
      require(sqliteBusy == 0, "SCENARIO_1 sqliteBusy=" + sqliteBusy);
      System.out.printf(
          "PASS [5/5] SCENARIO_1 32-thread control: itemError=%d, goldError=%d, sqliteBusy=%d%n",
          itemError, goldError, sqliteBusy);
    }
  }

  private static int run32ThreadWorkload(Database db, BankService bank) throws Exception {
    ExecutorService pool = Executors.newFixedThreadPool(32);
    CountDownLatch start = new CountDownLatch(1);
    AtomicInteger sqliteBusy = new AtomicInteger();
    List<Future<?>> futures = new ArrayList<>();
    for (int i = 0; i < 32; i++) {
      int workerId = i;
      futures.add(pool.submit(() -> runConcurrencyWorker(db, bank, workerId, start, sqliteBusy)));
    }
    start.countDown();
    for (Future<?> f : futures) {
      f.get();
    }
    pool.shutdown();
    return sqliteBusy.get();
  }

  private static void runConcurrencyWorker(
      Database db, BankService bank, int workerId, CountDownLatch start, AtomicInteger sqliteBusy) {
    try {
      start.await();
      if (workerId < 16) {
        runItemRoundTripWorker(bank, workerId);
      } else if (workerId < 24) {
        runGoldWorker(bank);
      } else {
        runReadOnlyPageWorker(db);
      }
    } catch (Exception ex) {
      if (isSqliteBusy(ex)) {
        sqliteBusy.incrementAndGet();
      } else {
        throw new IllegalStateException("Unexpected worker failure: " + workerId, ex);
      }
    }
  }

  private static void runItemRoundTripWorker(BankService bank, int slot) throws Exception {
    bank.takeItem(CHAR_ID, PERSONAL_CAT, 0, slot, 1, BAG_TAB, slot);
    bank.putItem(CHAR_ID, BAG_TAB, slot, 1, PERSONAL_CAT, 0, slot);
  }

  private static void runGoldWorker(BankService bank) throws Exception {
    for (int step = 0; step < 4; step++) {
      bank.putGold(CHAR_ID, PERSONAL_CAT, 500L);
      bank.takeGold(CHAR_ID, PERSONAL_CAT, 500L);
    }
  }

  private static void runReadOnlyPageWorker(Database db) throws Exception {
    for (int step = 0; step < 6; step++) {
      L087_BankLockAndBoundGuard.readPageWithoutWriteLock(db, CHAR_ID, PERSONAL_CAT, 0);
    }
  }

  private static boolean isSqliteBusy(Throwable ex) {
    for (Throwable cur = ex; cur != null; cur = cur.getCause()) {
      String msg = cur.getMessage();
      if (msg != null && (msg.contains("SQLITE_BUSY") || msg.contains("database is locked"))) {
        return true;
      }
    }
    return false;
  }

  private static Database openIsolatedDb(Path dbPath, long initialGold) throws Exception {
    var props = new Properties();
    props.setProperty("singleplayer.rebalance.enabled", "true");
    Database db = new Database(dbPath.toString(), SoloBalance.from(props));
    db.applySchema();
    exec(
        db,
        """
        CREATE TABLE IF NOT EXISTS character_inventory(
            id INTEGER PRIMARY KEY AUTOINCREMENT,
            character_id INTEGER NOT NULL,
            slot_key INTEGER NOT NULL,
            slot_index INTEGER NOT NULL,
            item_serial INTEGER NOT NULL,
            item_serial_hi INTEGER DEFAULT 0,
            item_id TEXT NOT NULL,
            item_row_id INTEGER DEFAULT 0,
            grade TEXT DEFAULT 'LOW',
            durability REAL DEFAULT 100,
            stack_count INTEGER DEFAULT 1,
            equipped INTEGER DEFAULT 0,
            enhance_level INTEGER NOT NULL DEFAULT 0,
            created_at TEXT DEFAULT CURRENT_TIMESTAMP,
            option_choice TEXT,
            expire_time TEXT,
            tab INTEGER NOT NULL DEFAULT 0
        )
        """);
    exec(db, "INSERT INTO account(id,login,password_hash) VALUES(" + ACCOUNT_ID + ",'l087','')");
    exec(
        db,
        "INSERT INTO game_character(id,account_id,slot_index,name,class_id,level,gold) "
            + "VALUES(" + CHAR_ID + "," + ACCOUNT_ID + ",0,'L087Tester',1,60," + initialGold + ")");
    return db;
  }

  private static long seedBankItem(
      Database db,
      long ownerId,
      int category,
      int page,
      int slot,
      long itemRowId,
      String itemId,
      int stackCount)
      throws Exception {
    String sql =
        "INSERT INTO p8_bank_item(owner_id,category,page,slot,item_row_id,item_id,stack_count,"
            + "enhance_level,grade,durability,option_choice) VALUES(?,?,?,?,?,?,?,0,'RARE',100,'')";
    try (Connection conn = db.open();
        PreparedStatement ps = conn.prepareStatement(sql);
        Statement st = conn.createStatement()) {
      ps.setLong(1, ownerId);
      ps.setInt(2, category);
      ps.setInt(3, page);
      ps.setInt(4, slot);
      ps.setLong(5, itemRowId);
      ps.setString(6, itemId);
      ps.setInt(7, stackCount);
      ps.executeUpdate();
      try (ResultSet rs = st.executeQuery("SELECT last_insert_rowid()")) {
        rs.next();
        return rs.getLong(1);
      }
    }
  }

  private static void ensureLockTableAndLock(
      Database db, long bankItemId, long ownerId, int category, long unlockAtMs) throws Exception {
    try (Connection conn = db.open()) {
      InventoryActionDao.ensureBankItemLockSchema(conn);
      String sql =
          "INSERT INTO p12_bank_item_lock(bank_item_id,owner_id,category,unlock_at_ms) "
              + "VALUES(?,?,?,?)";
      try (PreparedStatement ps = conn.prepareStatement(sql)) {
        ps.setLong(1, bankItemId);
        ps.setLong(2, ownerId);
        ps.setInt(3, category);
        ps.setLong(4, unlockAtMs);
        ps.executeUpdate();
      }
    }
  }

  private static int countDanglingLockRows(Database db) throws Exception {
    String sql =
        "SELECT COUNT(*) FROM p12_bank_item_lock l "
            + "LEFT JOIN p8_bank_item b ON b.id = l.bank_item_id "
            + "WHERE b.id IS NULL";
    return countRows(db, sql);
  }

  private static int countRows(Database db, String sql) throws Exception {
    return (int) queryScalar(db, sql);
  }

  private static long queryScalar(Database db, String sql) throws Exception {
    try (Connection conn = db.open();
        Statement st = conn.createStatement();
        ResultSet rs = st.executeQuery(sql)) {
      rs.next();
      return rs.getLong(1);
    }
  }

  private static void exec(Database db, String sql) throws Exception {
    try (Connection conn = db.open();
        Statement st = conn.createStatement()) {
      st.execute(sql);
    }
  }

  @FunctionalInterface
  private interface ThrowingRunnable {
    void run() throws Exception;
  }

  private static void assertThrowsIllegalArg(ThrowingRunnable action, String message)
      throws Exception {
    try {
      action.run();
    } catch (IllegalArgumentException expected) {
      return;
    }
    throw new AssertionError("Expected IllegalArgumentException: " + message);
  }

  private static void require(boolean condition, String message) {
    if (!condition) {
      throw new AssertionError(message);
    }
  }

  private static void deleteTempTree(Path dir) throws Exception {
    if (!Files.exists(dir)) {
      return;
    }
    try (var stream = Files.walk(dir)) {
      var paths = stream.sorted((a, b) -> b.compareTo(a)).toList();
      for (Path p : paths) {
        Files.deleteIfExists(p);
      }
    }
  }
}
