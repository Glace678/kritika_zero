// 【模块职责】验证 L079_BankInitSnapshotGuard 的功能边界与共享金库并发写入下的零快照撕裂。
// 【上游入口与下游输出】独立临时 WAL SQLite 库实测原两事务路径与单事务防线胶囊，输出采样与撕裂对比。
// 【线程模型与不变量】并发写线程持续执行 570+ 次真实事务写，读线程采样 600 次；原路径必复现撕裂，防线路径撕裂数必须为 0。
// 【安全修改指南（供人类与轻量 AI 阅读）】保持并发压力不低于 570 次写与 600 次采样，勿弱化原路径复现或防线零撕裂断言。

package org.jfzr.redteam.race;

import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.HashSet;
import java.util.List;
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
import org.jfzr.economy.BankService;
import org.jfzr.redteam.guards.L079_BankInitSnapshotGuard;
import org.jfzr.redteam.guards.L079_BankInitSnapshotGuard.BankInitSnapshot;

public final class L079_BankInitSnapshotGuardTest {
  private static final long ACCOUNT_ID = 1L;
  private static final long CHAR_WRITER = 101L;
  private static final long CHAR_READER = 102L;
  private static final long CHAR_DELETED = 103L;
  private static final int PERSONAL_CAT = 0;
  private static final int SHARED_CAT = 1;
  private static final int SAMPLES = 600;
  private static final int MIN_CONCURRENT_WRITES = 570;

  private record RaceOutcome(
      int samples, int tornSnapshots, int completedWrites, int distinctObservedCounts) {}

  private L079_BankInitSnapshotGuardTest() {}

  public static void main(String[] args) throws Exception {
    Path tmpDir = Files.createTempDirectory("l079-bank-init-snapshot-");
    try {
      verifyUnitAndBoundaryContracts(tmpDir.resolve("unit.sqlite"));
      RaceOutcome legacy = runConcurrencyRace(tmpDir.resolve("race-legacy.sqlite"), false);
      RaceOutcome guarded = runConcurrencyRace(tmpDir.resolve("race-guarded.sqlite"), true);

      System.out.printf(
          "L079_PROBE_LEGACY  samples=%d writes=%d torn=%d (%.2f%%) distinct_counts=%d%n",
          legacy.samples(),
          legacy.completedWrites(),
          legacy.tornSnapshots(),
          legacy.tornSnapshots() * 100.0 / legacy.samples(),
          legacy.distinctObservedCounts());
      System.out.printf(
          "L079_GUARD_ATOMIC  samples=%d writes=%d torn=%d (%.2f%%) distinct_counts=%d%n",
          guarded.samples(),
          guarded.completedWrites(),
          guarded.tornSnapshots(),
          guarded.tornSnapshots() * 100.0 / guarded.samples(),
          guarded.distinctObservedCounts());

      require(
          legacy.completedWrites() >= MIN_CONCURRENT_WRITES,
          "Legacy phase completed writes below threshold: " + legacy.completedWrites());
      require(
          legacy.tornSnapshots() > 0,
          "Expected legacy 2-tx path to reproduce torn snapshots (> 0), got 0");
      require(
          guarded.completedWrites() >= MIN_CONCURRENT_WRITES,
          "Guarded phase completed writes below threshold: " + guarded.completedWrites());
      require(
          guarded.tornSnapshots() == 0,
          "Expected guarded atomic snapshot path to have 0 torn snapshots, got "
              + guarded.tornSnapshots());
      require(
          guarded.distinctObservedCounts() > 1,
          "Expected guarded reader to observe live mutations across snapshots");

      System.out.println("PASS L079_BankInitSnapshotGuardTest");
    } finally {
      cleanupDir(tmpDir);
    }
  }

  private static void verifyUnitAndBoundaryContracts(Path dbFile) throws Exception {
    try (Database db = openTestDb(dbFile)) {
      seedAccountsAndCharacters(db);
      verifyEmptyAndValidationContracts(db);
      verifyPopulatedMultiPageSnapshot(db);
    }
  }

  private static void verifyEmptyAndValidationContracts(Database db) throws Exception {
    // 1. Before p8_bank_* tables exist: read-only fallback 48 / 0 / 0 / []
    BankInitSnapshot preTable =
        L079_BankInitSnapshotGuard.loadAtomicInitSnapshot(db, CHAR_READER, SHARED_CAT);
    require(preTable.ownerId() == ACCOUNT_ID, "shared ownerId should resolve to account_id");
    require(preTable.category() == SHARED_CAT, "category mismatch");
    require(preTable.capacity() == BankService.DEFAULT_CAPACITY, "fallback capacity != 48");
    require(preTable.gold() == 0L, "fallback gold != 0");
    require(preTable.totalItems() == 0, "fallback totalItems != 0");
    require(preTable.page0Items().isEmpty(), "fallback page0Items not empty");

    // 2. Personal bank resolves ownerId = characterId
    BankInitSnapshot personal =
        L079_BankInitSnapshotGuard.loadAtomicInitSnapshot(db, CHAR_READER, PERSONAL_CAT);
    require(personal.ownerId() == CHAR_READER, "personal ownerId should equal characterId");

    // 3. Invalid category / unknown / deleted character must throw IllegalArgumentException
    expectIllegalArg(
        () -> L079_BankInitSnapshotGuard.loadAtomicInitSnapshot(db, CHAR_READER, -1),
        "negative category");
    expectIllegalArg(
        () -> L079_BankInitSnapshotGuard.loadAtomicInitSnapshot(db, CHAR_READER, 5),
        "category > 4");
    expectIllegalArg(
        () -> L079_BankInitSnapshotGuard.loadAtomicInitSnapshot(db, 99999L, SHARED_CAT),
        "unknown character");
    expectIllegalArg(
        () -> L079_BankInitSnapshotGuard.loadAtomicInitSnapshot(db, CHAR_DELETED, SHARED_CAT),
        "soft-deleted character");
  }

  private static void verifyPopulatedMultiPageSnapshot(Database db) throws Exception {
    var bank = new BankService(db);
    bank.initialize(CHAR_WRITER, SHARED_CAT);

    // Tables exist, but personal account row for CHAR_READER does not yet exist: fallback 48 / 0
    BankInitSnapshot missingRow =
        L079_BankInitSnapshotGuard.loadAtomicInitSnapshot(db, CHAR_READER, PERSONAL_CAT);
    require(missingRow.capacity() == BankService.DEFAULT_CAPACITY, "missing-row capacity != 48");
    require(missingRow.gold() == 0L && missingRow.totalItems() == 0, "missing-row gold/items != 0");

    try (Connection conn = db.open();
        Statement st = conn.createStatement()) {
      st.execute(
          "UPDATE p8_bank_account SET capacity=96, gold=123456 "
              + "WHERE owner_id="
              + ACCOUNT_ID
              + " AND category="
              + SHARED_CAT);
      st.execute(
          "INSERT INTO p8_bank_item(owner_id,category,page,slot,item_row_id,item_id,"
              + "stack_count,enhance_level,grade,durability,option_choice) VALUES "
              + "("
              + ACCOUNT_ID
              + ",1,0,5,7560,'EQ_Sword_01',1,12,'LEGEND',88.5,'ATK+10'),"
              + "("
              + ACCOUNT_ID
              + ",1,0,1,2001,'Potion_HP',25,0,'COMMON',0.0,''),"
              + "("
              + ACCOUNT_ID
              + ",1,1,0,7577,'EQ_Sword_02',1,7,'EPIC',42.25,'CRIT+5')");
    }

    BankInitSnapshot populated =
        L079_BankInitSnapshotGuard.loadAtomicInitSnapshot(db, CHAR_READER, SHARED_CAT);
    require(populated.capacity() == 96, "capacity mismatch");
    require(populated.gold() == 123456L, "gold mismatch");
    require(populated.totalItems() == 3, "totalItems should include page 0 and page 1");
    require(populated.page0Items().size() == 2, "page0Items should only include page 0");
    BankService.BankItem first = populated.page0Items().get(0);
    BankService.BankItem second = populated.page0Items().get(1);
    require(first.slot() == 1 && "Potion_HP".equals(first.itemId()), "slot ordering mismatch");
    require(first.stackCount() == 25 && first.itemRowId() == 2001L, "first item fields mismatch");
    require(
        second.slot() == 5
            && second.enhanceLevel() == 12
            && "LEGEND".equals(second.grade())
            && second.durability() == 88.5
            && "ATK+10".equals(second.optionChoice()),
        "second item fields mismatch");
    verifyUnmodifiable(populated.page0Items());
  }

  private static RaceOutcome runConcurrencyRace(Path dbFile, boolean useGuard) throws Exception {
    try (Database db = openTestDb(dbFile)) {
      seedAccountsAndCharacters(db);
      var bank = new BankService(db);
      bank.initialize(CHAR_WRITER, SHARED_CAT);

      AtomicBoolean stopWriter = new AtomicBoolean(false);
      AtomicInteger writeOps = new AtomicInteger(0);
      CountDownLatch writerReady = new CountDownLatch(1);
      ExecutorService pool = Executors.newSingleThreadExecutor();
      Future<?> writerFuture =
          pool.submit(() -> runSharedBankWriter(db, stopWriter, writeOps, writerReady));

      int torn = 0;
      Set<Integer> distinctCounts = new HashSet<>();
      try {
        writerReady.await();
        for (int i = 0; i < SAMPLES; i++) {
          int totalItems;
          int page0Count;
          if (useGuard) {
            BankInitSnapshot snap =
                L079_BankInitSnapshotGuard.loadAtomicInitSnapshot(db, CHAR_READER, SHARED_CAT);
            totalItems = snap.totalItems();
            page0Count = snap.page0Items().size();
          } else {
            BankService.BankState state = bank.initialize(CHAR_READER, SHARED_CAT);
            List<BankService.BankItem> items = bank.pageItems(CHAR_READER, SHARED_CAT, 0);
            totalItems = state.totalItems();
            page0Count = items.size();
          }
          distinctCounts.add(totalItems);
          if (totalItems != page0Count) {
            torn++;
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
      return new RaceOutcome(SAMPLES, torn, writeOps.get(), distinctCounts.size());
    }
  }

  private static void runSharedBankWriter(
      Database db, AtomicBoolean stop, AtomicInteger writeOps, CountDownLatch ready) {
    int slot = 0;
    boolean inserting = true;
    try (Connection conn = db.open();
        Statement tx = conn.createStatement();
        PreparedStatement insert =
            conn.prepareStatement(
                "INSERT OR REPLACE INTO p8_bank_item("
                    + "owner_id,category,page,slot,item_row_id,item_id,stack_count,"
                    + "enhance_level,grade,durability,option_choice) "
                    + "VALUES(?,?,0,?,2001,'RaceItem',1,0,'COMMON',100.0,'')");
        PreparedStatement delete =
            conn.prepareStatement(
                "DELETE FROM p8_bank_item WHERE owner_id=? AND category=? AND page=0 AND slot=?")) {
      ready.countDown();
      while (!stop.get() || writeOps.get() < MIN_CONCURRENT_WRITES) {
        tx.execute("BEGIN IMMEDIATE");
        try {
          if (inserting) {
            insert.setLong(1, ACCOUNT_ID);
            insert.setInt(2, SHARED_CAT);
            insert.setInt(3, slot);
            insert.executeUpdate();
          } else {
            delete.setLong(1, ACCOUNT_ID);
            delete.setInt(2, SHARED_CAT);
            delete.setInt(3, slot);
            delete.executeUpdate();
          }
          tx.execute("COMMIT");
          writeOps.incrementAndGet();
          slot++;
          if (slot >= 16) {
            slot = 0;
            inserting = !inserting;
          }
        } catch (SQLException ex) {
          rollbackQuietly(tx, ex);
          throw ex;
        }
      }
    } catch (SQLException failure) {
      throw new RuntimeException("Concurrent shared-bank writer failed", failure);
    }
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
      st.execute("INSERT INTO account(id,login,password_hash) VALUES(1,'l079_tester','')");
      st.execute(
          "INSERT INTO game_character(id,account_id,slot_index,name,class_id,level,gold) VALUES"
              + "(101,1,0,'WriterChar',1,10,50000),"
              + "(102,1,1,'ReaderChar',1,10,50000)");
      st.execute(
          "INSERT INTO game_character(id,account_id,slot_index,name,class_id,level,gold,delete_at) "
              + "VALUES(103,1,2,'DeletedChar',1,10,0,'2026-01-01T00:00:00Z')");
    }
  }

  private static void verifyUnmodifiable(List<BankService.BankItem> items) {
    try {
      items.clear();
      throw new AssertionError("Expected page0Items to be unmodifiable");
    } catch (UnsupportedOperationException expected) {
      // Expected for immutable snapshot list.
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
