// 【模块职责】验证 L079_BankInitLockSnapshotGuard 的边界契约与并发移槽重锁下的零锁快照撕裂。
// 【上游入口与下游输出】在独立临时 WAL SQLite 库上对比 BankService.initializeSnapshot+activeLocks 原路径与单事务防线胶囊。
// 【线程模型与不变量】后台写线程持续原子移槽并周期性重建锁定物品 ID 与锁行；对照组必须复现撕裂，守护组 600 次采样必须零错位、零丢锁。
// 【安全修改指南（供人类与轻量 AI 阅读）】保持 600 次采样与对照组/守护组强断言，勿弱化 bankItemId 与 (page, slot) 严格匹配校验。

package org.jfzr.redteam.race;

import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Properties;
import java.util.Set;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import org.jfzr.balance.SoloBalance;
import org.jfzr.data.Database;
import org.jfzr.data.dao.InventoryActionDao;
import org.jfzr.economy.BankService;
import org.jfzr.economy.BankService.BankItem;
import org.jfzr.redteam.guards.L079_BankInitLockSnapshotGuard;
import org.jfzr.redteam.guards.L079_BankInitLockSnapshotGuard.AtomicBankInitWithLocks;
import org.jfzr.redteam.guards.L079_BankInitLockSnapshotGuard.BankItemStatusPreview;

public final class L079_BankInitLockSnapshotGuardTest {
  private static final long ACCOUNT_ID = 1L;
  private static final long CHAR_WRITER = 101L;
  private static final long CHAR_READER = 102L;
  private static final long CHAR_DELETED = 103L;
  private static final int PERSONAL_CAT = 0;
  private static final int SHARED_CAT = 1;
  private static final int SAMPLES = 600;
  private static final int MIN_CONCURRENT_WRITES = 600;
  private static final long FIXED_NOW_MS = 1_700_000_000_000L;
  private static final long FUTURE_UNLOCK_MS = FIXED_NOW_MS + 86_400_000L;

  private record RaceOutcome(
      int samples,
      int tornSlotMismatch,
      int tornLockMissing,
      int completedWrites,
      int distinctObservedSlots) {
    int totalTorn() {
      return tornSlotMismatch + tornLockMissing;
    }
  }

  private L079_BankInitLockSnapshotGuardTest() {}

  public static void main(String[] args) throws Exception {
    Path tmpDir = Files.createTempDirectory("l079-bank-init-lock-snapshot-");
    try {
      verifyUnitAndBoundaryContracts(tmpDir.resolve("unit.sqlite"));
      RaceOutcome legacy = runConcurrencyRace(tmpDir.resolve("race-legacy.sqlite"), false);
      RaceOutcome guarded = runConcurrencyRace(tmpDir.resolve("race-guarded.sqlite"), true);

      System.out.printf(
          "L079_R2_LEGACY   samples=%d writes=%d torn=%d (%.2f%%) slotMismatch=%d lockMissing=%d distinctSlots=%d%n",
          legacy.samples(),
          legacy.completedWrites(),
          legacy.totalTorn(),
          legacy.totalTorn() * 100.0 / legacy.samples(),
          legacy.tornSlotMismatch(),
          legacy.tornLockMissing(),
          legacy.distinctObservedSlots());
      System.out.printf(
          "L079_R2_GUARDED  samples=%d writes=%d torn=%d (%.2f%%) slotMismatch=%d lockMissing=%d distinctSlots=%d%n",
          guarded.samples(),
          guarded.completedWrites(),
          guarded.totalTorn(),
          guarded.totalTorn() * 100.0 / guarded.samples(),
          guarded.tornSlotMismatch(),
          guarded.tornLockMissing(),
          guarded.distinctObservedSlots());

      require(
          legacy.completedWrites() >= MIN_CONCURRENT_WRITES,
          "Legacy phase writes below threshold: " + legacy.completedWrites());
      require(
          legacy.totalTorn() > 0,
          "Expected legacy initializeSnapshot + activeLocks to reproduce tearing (> 0), got 0");
      require(
          guarded.completedWrites() >= MIN_CONCURRENT_WRITES,
          "Guarded phase writes below threshold: " + guarded.completedWrites());
      require(
          guarded.tornSlotMismatch() == 0,
          "Expected guarded tornSlotMismatch == 0, got " + guarded.tornSlotMismatch());
      require(
          guarded.tornLockMissing() == 0,
          "Expected guarded tornLockMissing == 0, got " + guarded.tornLockMissing());
      require(
          guarded.distinctObservedSlots() > 1,
          "Expected guarded reader to observe live concurrent slot moves");

      System.out.println("PASS L079_BankInitLockSnapshotGuardTest");
    } finally {
      cleanupDir(tmpDir);
    }
  }

  private static void verifyUnitAndBoundaryContracts(Path dbFile) throws Exception {
    try (Database db = openTestDb(dbFile)) {
      seedAccountsAndCharacters(db);
      verifyColdStartAndValidation(db);
      verifyMissingLockTableFallback(db);
      verifyPopulatedSnapshotWithStatusesAndLocks(db);
    }
  }

  private static void verifyColdStartAndValidation(Database db) throws Exception {
    AtomicBankInitWithLocks preTable =
        L079_BankInitLockSnapshotGuard.readAtomicInitWithLocks(
            db, CHAR_READER, SHARED_CAT, FIXED_NOW_MS);
    require(preTable.state().category() == SHARED_CAT, "category mismatch");
    require(preTable.state().capacity() == BankService.DEFAULT_CAPACITY, "fallback capacity != 48");
    require(preTable.state().gold() == 0L, "fallback gold != 0");
    require(preTable.state().totalItems() == 0, "fallback totalItems != 0");
    require(preTable.pageCapacity() == BankService.SLOTS_PER_PAGE, "fallback pageCapacity != 48");
    require(preTable.pageItems().isEmpty(), "fallback pageItems not empty");
    require(preTable.statuses().isEmpty(), "fallback statuses not empty");
    require(preTable.activeLocks().isEmpty(), "fallback activeLocks not empty");

    expectIllegalArg(
        () -> L079_BankInitLockSnapshotGuard.readAtomicInitWithLocks(db, CHAR_READER, -1, FIXED_NOW_MS),
        "negative category");
    expectIllegalArg(
        () -> L079_BankInitLockSnapshotGuard.readAtomicInitWithLocks(db, CHAR_READER, 5, FIXED_NOW_MS),
        "category > 4");
    expectIllegalArg(
        () -> L079_BankInitLockSnapshotGuard.readAtomicInitWithLocks(db, 99999L, PERSONAL_CAT, FIXED_NOW_MS),
        "unknown personal character");
    expectIllegalArg(
        () -> L079_BankInitLockSnapshotGuard.readAtomicInitWithLocks(db, CHAR_DELETED, SHARED_CAT, FIXED_NOW_MS),
        "soft-deleted character");
  }

  private static void verifyMissingLockTableFallback(Database db) throws Exception {
    var bank = new BankService(db);
    bank.initialize(CHAR_WRITER, SHARED_CAT);

    // Cold-start personal bank row absent while tables exist
    AtomicBankInitWithLocks missingRow =
        L079_BankInitLockSnapshotGuard.readAtomicInitWithLocks(
            db, CHAR_READER, PERSONAL_CAT, FIXED_NOW_MS);
    require(missingRow.state().capacity() == BankService.DEFAULT_CAPACITY, "missing-row cap != 48");
    require(missingRow.pageItems().isEmpty() && missingRow.activeLocks().isEmpty(), "missing-row non-empty");

    // Populate shared bank item & status without creating p12_bank_item_lock table
    try (Connection conn = db.open();
        Statement st = conn.createStatement()) {
      st.execute(
          "UPDATE p8_bank_account SET capacity=96, gold=55555 "
              + "WHERE owner_id=" + ACCOUNT_ID + " AND category=" + SHARED_CAT);
      st.execute(
          "INSERT INTO p8_bank_item(id,owner_id,category,page,slot,item_row_id,item_id,"
              + "stack_count,enhance_level,grade,durability,option_choice,is_bound) VALUES "
              + "(10,1,1,0,3,7560,'EQ_Sword_01',1,12,'LEGEND',88.5,'ATK+10',1),"
              + "(11,1,1,0,1,2001,'Potion_HP',25,0,'COMMON',0.0,'',0),"
              + "(12,1,1,1,0,7577,'EQ_Sword_02',1,7,'EPIC',42.25,'CRIT+5',0)");
      st.execute(
          "INSERT INTO p8_bank_item_status(bank_item_id,kind,status_key,value,source) VALUES "
              + "(10,'STATUS','ATK',320.5,'base'),"
              + "(10,'ENHANCE','ATK_RATE',1.25,'enh')");
    }

    AtomicBankInitWithLocks withoutLockTable =
        L079_BankInitLockSnapshotGuard.readAtomicInitWithLocks(
            db, CHAR_READER, SHARED_CAT, FIXED_NOW_MS);
    require(withoutLockTable.state().capacity() == 96, "capacity mismatch");
    require(withoutLockTable.state().gold() == 55555L, "gold mismatch");
    require(withoutLockTable.state().totalItems() == 3, "totalItems mismatch");
    require(withoutLockTable.pageCapacity() == 48, "pageCapacity mismatch");
    require(withoutLockTable.pageItems().size() == 2, "page0 items count mismatch");
    require(withoutLockTable.activeLocks().isEmpty(), "missing lock table should return empty locks");
  }

  private static void verifyPopulatedSnapshotWithStatusesAndLocks(Database db) throws Exception {
    try (Connection conn = db.open();
        Statement st = conn.createStatement()) {
      InventoryActionDao.ensureBankItemLockSchema(conn);
      st.execute(
          "INSERT INTO p12_bank_item_lock(bank_item_id,owner_id,category,unlock_at_ms) VALUES "
              + "(10,1,1," + FUTURE_UNLOCK_MS + "),"
              + "(11,1,1," + (FIXED_NOW_MS - 1L) + "),"
              + "(12,1,1," + (FUTURE_UNLOCK_MS + 1000L) + ")");
    }

    AtomicBankInitWithLocks snap =
        L079_BankInitLockSnapshotGuard.readAtomicInitWithLocks(
            db, CHAR_READER, SHARED_CAT, FIXED_NOW_MS);
    BankItem first = snap.pageItems().get(0);
    BankItem second = snap.pageItems().get(1);
    require(first.id() == 11L && first.slot() == 1, "first item order mismatch");
    require(second.id() == 10L && second.slot() == 3 && second.isBound() == 1, "second item mismatch");

    BankItemStatusPreview preview = snap.statuses().get(10L);
    require(preview != null, "missing status preview for item 10");
    require(Float.compare(preview.status().get("ATK"), 320.5f) == 0, "STATUS ATK mismatch");
    require(Float.compare(preview.enhanceFactors().get("ATK_RATE"), 1.25f) == 0, "ENHANCE mismatch");

    require(snap.activeLocks().size() == 2, "expected 2 active locks (expired lock excluded)");
    InventoryActionDao.BankItemLock lock0 = snap.activeLocks().get(0);
    InventoryActionDao.BankItemLock lock1 = snap.activeLocks().get(1);
    require(lock0.bankItemId() == 10L && lock0.page() == 0 && lock0.slot() == 3, "lock0 mismatch");
    require(lock1.bankItemId() == 12L && lock1.page() == 1 && lock1.slot() == 0, "lock1 mismatch");

    verifyImmutability(snap);
  }

  private static RaceOutcome runConcurrencyRace(Path dbFile, boolean useGuard) throws Exception {
    try (Database db = openTestDb(dbFile)) {
      seedAccountsAndCharacters(db);
      var bank = new BankService(db);
      bank.initialize(CHAR_WRITER, SHARED_CAT);
      long initialItemId = seedInitialLockedItem(db);

      AtomicBoolean stopWriter = new AtomicBoolean(false);
      AtomicInteger writeOps = new AtomicInteger(0);
      CountDownLatch writerReady = new CountDownLatch(1);
      ExecutorService pool = Executors.newSingleThreadExecutor();
      Future<?> writerFuture =
          pool.submit(() -> runSlotMoveAndRelockWriter(db, initialItemId, stopWriter, writeOps, writerReady));

      int slotMismatch = 0;
      int lockMissing = 0;
      Set<Integer> observedSlots = new HashSet<>();
      Method initSnapMethod =
          BankService.class.getDeclaredMethod("initializeSnapshot", long.class, int.class);
      initSnapMethod.setAccessible(true);

      try {
        writerReady.await();
        for (int i = 0; i < SAMPLES; i++) {
          List<BankItem> pageItems;
          List<InventoryActionDao.BankItemLock> activeLocks;
          if (useGuard) {
            AtomicBankInitWithLocks snap =
                L079_BankInitLockSnapshotGuard.readAtomicInitWithLocks(
                    db, CHAR_READER, SHARED_CAT, FIXED_NOW_MS);
            pageItems = snap.pageItems();
            activeLocks = snap.activeLocks();
          } else {
            pageItems = invokeLegacyInitSnapshotItems(initSnapMethod, bank);
            activeLocks = bank.activeLocks(CHAR_READER, SHARED_CAT, FIXED_NOW_MS);
          }

          int tearCode = classifyTear(pageItems, activeLocks, observedSlots);
          if (tearCode == 1) {
            slotMismatch++;
          } else if (tearCode == 2) {
            lockMissing++;
          }
        }
        while (writeOps.get() < MIN_CONCURRENT_WRITES) {
          Thread.yield();
        }
      } finally {
        stopWriter.set(true);
        writerFuture.get();
        pool.shutdownNow();
      }
      return new RaceOutcome(SAMPLES, slotMismatch, lockMissing, writeOps.get(), observedSlots.size());
    }
  }

  /**
   * Returns 0 if consistent, 1 if lock slot mismatches pageItems, 2 if lock/item pairing is missing.
   */
  private static int classifyTear(
      List<BankItem> pageItems,
      List<InventoryActionDao.BankItemLock> activeLocks,
      Set<Integer> observedSlots) {
    Map<Long, BankItem> byId = new HashMap<>();
    for (BankItem item : pageItems) {
      byId.put(item.id(), item);
      observedSlots.add(item.slot());
    }
    if (pageItems.size() != 1 || activeLocks.size() != 1) {
      return 2;
    }
    InventoryActionDao.BankItemLock lock = activeLocks.get(0);
    BankItem matched = byId.get(lock.bankItemId());
    if (matched == null) {
      return 2;
    }
    if (matched.page() != lock.page() || matched.slot() != lock.slot()) {
      return 1;
    }
    return 0;
  }

  @SuppressWarnings("unchecked")
  private static List<BankItem> invokeLegacyInitSnapshotItems(
      Method initSnapMethod, BankService bank) throws Exception {
    try {
      Object initSnap = initSnapMethod.invoke(bank, CHAR_READER, SHARED_CAT);
      Method pageItemsMethod = initSnap.getClass().getDeclaredMethod("pageItems");
      pageItemsMethod.setAccessible(true);
      return (List<BankItem>) pageItemsMethod.invoke(initSnap);
    } catch (InvocationTargetException ex) {
      Throwable cause = ex.getCause();
      if (cause instanceof Exception e) {
        throw e;
      }
      throw new RuntimeException(cause);
    }
  }

  private static long seedInitialLockedItem(Database db) throws SQLException {
    try (Connection conn = db.open();
        Statement st = conn.createStatement()) {
      InventoryActionDao.ensureBankItemLockSchema(conn);
      st.execute(
          "INSERT INTO p8_bank_item(owner_id,category,page,slot,item_row_id,item_id,"
              + "stack_count,enhance_level,grade,durability,option_choice,is_bound) "
              + "VALUES(1,1,0,0,9001,'Locked_Sword',1,10,'LEGEND',100.0,'',0)");
      long id;
      try (ResultSet rs = st.executeQuery("SELECT last_insert_rowid()")) {
        rs.next();
        id = rs.getLong(1);
      }
      st.execute(
          "INSERT INTO p12_bank_item_lock(bank_item_id,owner_id,category,unlock_at_ms) "
              + "VALUES(" + id + ",1,1," + FUTURE_UNLOCK_MS + ")");
      return id;
    }
  }

  private static void runSlotMoveAndRelockWriter(
      Database db,
      long initialItemId,
      AtomicBoolean stop,
      AtomicInteger writeOps,
      CountDownLatch ready) {
    long currentId = initialItemId;
    int slot = 0;
    int cycle = 0;
    try (Connection conn = db.open();
        Statement tx = conn.createStatement();
        PreparedStatement moveSlot =
            conn.prepareStatement("UPDATE p8_bank_item SET slot=? WHERE id=?");
        PreparedStatement deleteLock =
            conn.prepareStatement("DELETE FROM p12_bank_item_lock WHERE bank_item_id=?");
        PreparedStatement deleteItem =
            conn.prepareStatement("DELETE FROM p8_bank_item WHERE id=?");
        PreparedStatement insertItem =
            conn.prepareStatement(
                "INSERT INTO p8_bank_item(owner_id,category,page,slot,item_row_id,item_id,"
                    + "stack_count,enhance_level,grade,durability,option_choice,is_bound) "
                    + "VALUES(1,1,0,?,9001,'Locked_Sword',1,10,'LEGEND',100.0,'',0)");
        PreparedStatement insertLock =
            conn.prepareStatement(
                "INSERT INTO p12_bank_item_lock(bank_item_id,owner_id,category,unlock_at_ms) "
                    + "VALUES(?,1,1,?)")) {
      ready.countDown();
      while (!stop.get() || writeOps.get() < MIN_CONCURRENT_WRITES) {
        int nextSlot = (slot + 1) % 32;
        cycle++;
        tx.execute("BEGIN IMMEDIATE");
        try {
          if (cycle % 8 == 0) {
            currentId =
                rekeyAndRelockInTx(
                    conn, currentId, nextSlot, deleteLock, deleteItem, insertItem, insertLock);
          } else {
            moveSlot.setInt(1, nextSlot);
            moveSlot.setLong(2, currentId);
            moveSlot.executeUpdate();
          }
          tx.execute("COMMIT");
          slot = nextSlot;
          writeOps.incrementAndGet();
        } catch (SQLException ex) {
          rollbackQuietly(tx, ex);
          throw ex;
        }
      }
    } catch (SQLException failure) {
      throw new RuntimeException("Concurrent bank slot/lock writer failed", failure);
    }
  }

  private static long rekeyAndRelockInTx(
      Connection conn,
      long oldId,
      int nextSlot,
      PreparedStatement deleteLock,
      PreparedStatement deleteItem,
      PreparedStatement insertItem,
      PreparedStatement insertLock)
      throws SQLException {
    deleteLock.setLong(1, oldId);
    deleteLock.executeUpdate();
    deleteItem.setLong(1, oldId);
    deleteItem.executeUpdate();
    insertItem.setInt(1, nextSlot);
    insertItem.executeUpdate();
    long newId;
    try (Statement st = conn.createStatement();
        ResultSet rs = st.executeQuery("SELECT last_insert_rowid()")) {
      rs.next();
      newId = rs.getLong(1);
    }
    insertLock.setLong(1, newId);
    insertLock.setLong(2, FUTURE_UNLOCK_MS);
    insertLock.executeUpdate();
    return newId;
  }

  private static Database openTestDb(Path dbFile) {
    var props = new Properties();
    props.setProperty("singleplayer.rebalance.enabled", "false");
    return new Database(dbFile.toString(), SoloBalance.from(props));
  }

  private static void seedAccountsAndCharacters(Database db) throws SQLException {
    db.applySchema();
    try (Connection conn = db.open();
        Statement st = conn.createStatement()) {
      st.execute("INSERT INTO account(id,login,password_hash) VALUES(1,'l079_r2_tester','')");
      st.execute(
          "INSERT INTO game_character(id,account_id,slot_index,name,class_id,level,gold) VALUES"
              + "(101,1,0,'WriterChar',1,10,50000),"
              + "(102,1,1,'ReaderChar',1,10,50000)");
      st.execute(
          "INSERT INTO game_character(id,account_id,slot_index,name,class_id,level,gold,delete_at) "
              + "VALUES(103,1,2,'DeletedChar',1,10,0,'2026-01-01T00:00:00Z')");
    }
  }

  private static void verifyImmutability(AtomicBankInitWithLocks snap) {
    expectUnsupported(() -> snap.pageItems().clear(), "pageItems");
    expectUnsupported(() -> snap.statuses().clear(), "statuses");
    expectUnsupported(() -> snap.activeLocks().clear(), "activeLocks");
  }

  private static void expectUnsupported(Runnable action, String label) {
    try {
      action.run();
      throw new AssertionError("Expected unmodifiable collection for: " + label);
    } catch (UnsupportedOperationException expected) {
      // Expected for immutable snapshot view.
    }
  }

  @FunctionalInterface
  private interface ThrowingRunnable {
    void run() throws Exception;
  }

  private static void expectIllegalArg(ThrowingRunnable action, String label) throws Exception {
    try {
      action.run();
      throw new AssertionError("Expected IllegalArgumentException for: " + label);
    } catch (IllegalArgumentException expected) {
      // Expected validation failure.
    }
  }

  private static void rollbackQuietly(Statement tx, Throwable original) {
    try {
      tx.execute("ROLLBACK");
    } catch (SQLException rollbackFailure) {
      original.addSuppressed(rollbackFailure);
    }
  }

  private static void require(boolean condition, String message) {
    if (!condition) {
      throw new AssertionError(message);
    }
  }

  private static void cleanupDir(Path dir) throws Exception {
    try (var stream = Files.walk(dir)) {
      List<Path> paths = stream.sorted((a, b) -> b.compareTo(a)).toList();
      for (Path p : paths) {
        Files.deleteIfExists(p);
      }
    }
  }
}
