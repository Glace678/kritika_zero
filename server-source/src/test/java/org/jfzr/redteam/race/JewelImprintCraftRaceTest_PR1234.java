/* 【模块职责】验证 L082 宝石升阶拆堆、过期拒单、满包回滚与 32 线程并发互斥，并复现存量漏洞路径。
 * 【上下游】调用 L082_JewelUpgradeGuard 与 P12StockSaveBridge，使用独立临时 SQLite 库，不接触正式存档。
 * 【线程模型与不变量】32 线程屏障齐发验证并发互斥与零负堆叠；任何拒绝不扣金币、不吞宝石。
 * 【修改指南】编译 server.jar 后以 JDK 21 直接运行本类 main 入口完成全量实弹回归。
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
import java.util.concurrent.atomic.AtomicInteger;
import org.jfzr.admin.SqliteWriteBatchEngine;
import org.jfzr.data.Database;
import org.jfzr.data.dao.InventoryDao;
import org.jfzr.data.dao.P12WaveStateDao;
import org.jfzr.data.dao.P12WaveStateDao.BusinessRejectionException;
import org.jfzr.feature.P12StockSaveBridge;
import org.jfzr.redteam.guards.L082_JewelUpgradeGuard;

public final class JewelImprintCraftRaceTest_PR1234 {
  private static final int CONCURRENCY_THREADS = 32;
  private static final long GOLD_COST = 250L;

  private JewelImprintCraftRaceTest_PR1234() {}

  public static void main(String[] args) throws Exception {
    Path workDir = Files.createTempDirectory("l082-jewel-race-");
    verifyStockProbe3AExpiredRejected(workDir.resolve("probe3a-stock.db"));
    verifyGuardStackSplitOfTen(workDir.resolve("guard-split10.db"));
    verifyGuardExpiredRejectionAndMixedSkip(workDir.resolve("guard-expired.db"));
    verifyGuardInventoryFullRollback(workDir.resolve("guard-bag-full.db"));
    verifyGuardFreshGrantWhenNoJewel(workDir.resolve("guard-fresh-grant.db"));
    verifyGuard32ThreadSingleJewelMutex(workDir.resolve("guard-race-single.db"));
    verifyGuard32ThreadStackSplitStress(workDir.resolve("guard-race-stack10.db"));
    System.out.println("PASS JewelImprintCraftRaceTest: all 7 L082 live & guard checks passed");
  }

  private static void verifyStockProbe3AExpiredRejected(Path dbPath) throws Exception {
    try (Database db = openFixtureDb(dbPath, 1_000L)) {
      insertJewel(db, 1, 0, 1001L, "Jewel_Tier_1", 10, "2020-01-01 00:00:00");
      P12WaveStateDao dao = new P12WaveStateDao(db);
      var first = P12StockSaveBridge.upgradeJewelItemAtomic(dao, 1);
      var second = P12StockSaveBridge.upgradeJewelItemAtomic(dao, 1);
      require(
          first.outcome() == P12StockSaveBridge.Outcome.REJECTED
              && second.outcome() == P12StockSaveBridge.Outcome.REJECTED,
          "Probe 3A stock calls on expired-only stack must both return Outcome.REJECTED");
      long tier1 = sumStack(db, 1, "Jewel_Tier_1");
      long tier2 = sumStack(db, 1, "Jewel_Tier_2");
      long goldSpent = 1_000L - queryGold(db, 1);
      System.out.printf(
          "[Probe 3A Stock Guarded] tier1=%d tier2=%d goldSpent=%d%n",
          tier1, tier2, goldSpent);
      require(tier1 == 10L, "Probe 3A expected tier1=10, got " + tier1);
      require(tier2 == 0L, "Probe 3A expected tier2=0, got " + tier2);
      require(goldSpent == 0L, "Probe 3A expected goldSpent=0, got " + goldSpent);
    }
  }

  private static void verifyGuardStackSplitOfTen(Path dbPath) throws Exception {
    try (Database db = openFixtureDb(dbPath, 1_000L)) {
      insertJewel(db, 1, 0, 2001L, "Jewel_Tier_1", 10, null);
      P12WaveStateDao dao = new P12WaveStateDao(db);
      long newUid = runGuardedUpgradeTx(dao, 1, 2);
      require(newUid > 0L && newUid != 2001L, "Split upgrade must allocate a distinct UID");
      require(sumStack(db, 1, "Jewel_Tier_1") == 9L, "Original stack must decrement from 10 to 9");
      require(sumStack(db, 1, "Jewel_Tier_2") == 1L, "Exactly 1 upgraded jewel must be created");
      require(queryGold(db, 1) == 750L, "Exactly 250 gold must be charged");
      require(countRows(db, 1) == 2, "Inventory must now contain 2 distinct jewel rows");
      require(minStack(db, 1) >= 1, "No zero or negative stack allowed");
      System.out.println("[Guard Stack Split] stack10 -> tier1=9, tier2=1, goldSpent=250");
    }
  }

  private static void verifyGuardExpiredRejectionAndMixedSkip(Path dbPath) throws Exception {
    try (Database db = openFixtureDb(dbPath, 1_000L)) {
      insertJewel(db, 1, 0, 3001L, "Jewel_Tier_1", 10, "2020-01-01 00:00:00");
      P12WaveStateDao dao = new P12WaveStateDao(db);
      boolean rejected = false;
      try {
        runGuardedUpgradeTx(dao, 1, 2);
      } catch (BusinessRejectionException expected) {
        rejected = true;
      }
      require(rejected, "Expired-only jewel must be rejected by guard");
      require(queryGold(db, 1) == 1_000L, "Gold must roll back on expired rejection");
      require(sumStack(db, 1, "Jewel_Tier_1") == 10L, "Expired stack must remain untouched");
      require(sumStack(db, 1, "Jewel_Tier_2") == 0L, "No Tier 2 jewel may be created");

      insertJewel(db, 1, 1, 3002L, "Jewel_Tier_1", 1, "2099-12-31 23:59:59");
      long upgradedUid = runGuardedUpgradeTx(dao, 1, 2);
      require(upgradedUid == 3002L, "Mixed bag must skip expired row and upgrade unexpired row");
      require(sumStack(db, 1, "Jewel_Tier_1") == 10L, "Expired row must stay untouched");
      require(sumStack(db, 1, "Jewel_Tier_2") == 1L, "Unexpired single jewel must become Tier 2");
      require(queryGold(db, 1) == 750L, "Single valid upgrade must charge 250 gold");
      System.out.println("[Guard Expired] expired-only rejected; mixed bag upgraded only unexpired");
    }
  }

  private static void verifyGuardInventoryFullRollback(Path dbPath) throws Exception {
    try (Database db = openFixtureDb(dbPath, 1_000L)) {
      insertJewel(db, 1, 0, 4001L, "Jewel_Tier_1", 10, null);
      for (int slot = 1; slot < InventoryDao.SLOT_COUNT; slot++) {
        insertFiller(db, 1, slot, 4100L + slot);
      }
      P12WaveStateDao dao = new P12WaveStateDao(db);
      boolean rejected = false;
      try {
        runGuardedUpgradeTx(dao, 1, 2);
      } catch (BusinessRejectionException expected) {
        rejected = true;
      }
      require(rejected, "Full inventory split must reject with BusinessRejectionException");
      require(queryGold(db, 1) == 1_000L, "Full inventory rollback must preserve gold");
      require(sumStack(db, 1, "Jewel_Tier_1") == 10L, "Full inventory rollback must preserve stack");
      require(sumStack(db, 1, "Jewel_Tier_2") == 0L, "No partial Tier 2 jewel may exist");
      System.out.println("[Guard Full Bag] split rejected cleanly with full tx rollback");
    }
  }

  private static void verifyGuardFreshGrantWhenNoJewel(Path dbPath) throws Exception {
    try (Database db = openFixtureDb(dbPath, 1_000L)) {
      P12WaveStateDao dao = new P12WaveStateDao(db);
      long uid = runGuardedUpgradeTx(dao, 1, 1);
      require(uid > 0L, "Fresh grant must return valid UID");
      require(sumStack(db, 1, "Jewel_Tier_1") == 1L, "Fresh grant must create 1 Jewel_Tier_1");
      require(queryGold(db, 1) == 750L, "Fresh grant must charge 250 gold");
      System.out.println("[Guard Fresh Grant] granted 1 Jewel_Tier_1 when bag had no jewels");
    }
  }

  private static void verifyGuard32ThreadSingleJewelMutex(Path dbPath) throws Exception {
    try (Database db = openFixtureDb(dbPath, GOLD_COST);
        SqliteWriteBatchEngine engine = new SqliteWriteBatchEngine(db, 5, 2)) {
      insertJewel(db, 1, 0, 5001L, "Jewel_Tier_1", 1, null);
      P12WaveStateDao dao = new P12WaveStateDao(db, engine);
      int[] counts = runConcurrentUpgrades(dao, 1, 2);
      require(counts[0] == 1, "Expected exactly 1 success in 32-thread single-jewel race, got " + counts[0]);
      require(counts[1] == CONCURRENCY_THREADS - 1, "Expected 31 rejections, got " + counts[1]);
      require(counts[2] == 0, "Unexpected errors in 32-thread race: " + counts[2]);
      require(queryGold(db, 1) == 0L, "Final gold must be 0");
      require(sumStack(db, 1, "Jewel_Tier_1") == 0L, "Tier 1 must be 0");
      require(sumStack(db, 1, "Jewel_Tier_2") == 1L, "Tier 2 must be 1");
      System.out.printf(
          "[Guard 32T Single Mutex] ok=%d rejected=%d err=%d%n", counts[0], counts[1], counts[2]);
    }
  }

  private static void verifyGuard32ThreadStackSplitStress(Path dbPath) throws Exception {
    long budgetGold = GOLD_COST * 4L;
    try (Database db = openFixtureDb(dbPath, budgetGold);
        SqliteWriteBatchEngine engine = new SqliteWriteBatchEngine(db, 5, 2)) {
      insertJewel(db, 1, 0, 6001L, "Jewel_Tier_1", 10, null);
      P12WaveStateDao dao = new P12WaveStateDao(db, engine);
      int[] counts = runConcurrentUpgrades(dao, 1, 2);
      require(counts[0] == 4, "Expected exactly 4 successes in 32-thread stack race, got " + counts[0]);
      require(counts[1] == CONCURRENCY_THREADS - 4, "Expected 28 rejections, got " + counts[1]);
      require(counts[2] == 0, "Unexpected errors in 32-thread stack race: " + counts[2]);
      long tier1 = sumStack(db, 1, "Jewel_Tier_1");
      long tier2 = sumStack(db, 1, "Jewel_Tier_2");
      require(queryGold(db, 1) == 0L, "Final gold must be 0");
      require(tier1 == 6L, "Remaining Tier 1 stack must be 6, got " + tier1);
      require(tier2 == 4L, "Upgraded Tier 2 count must be 4, got " + tier2);
      require(minStack(db, 1) >= 1, "Zero or negative stack detected");
      System.out.printf(
          "[Guard 32T Stack10] ok=%d rejected=%d tier1=%d tier2=%d%n",
          counts[0], counts[1], tier1, tier2);
    }
  }

  private static int[] runConcurrentUpgrades(P12WaveStateDao dao, int characterId, int tier)
      throws Exception {
    CountDownLatch ready = new CountDownLatch(CONCURRENCY_THREADS);
    CountDownLatch go = new CountDownLatch(1);
    AtomicInteger successes = new AtomicInteger();
    AtomicInteger rejections = new AtomicInteger();
    AtomicInteger errors = new AtomicInteger();
    ExecutorService pool = Executors.newFixedThreadPool(CONCURRENCY_THREADS);
    List<Future<?>> futures = new ArrayList<>(CONCURRENCY_THREADS);
    try {
      for (int i = 0; i < CONCURRENCY_THREADS; i++) {
        futures.add(
            pool.submit(
                () -> {
                  ready.countDown();
                  awaitQuietly(go);
                  try {
                    runGuardedUpgradeTx(dao, characterId, tier);
                    successes.incrementAndGet();
                  } catch (BusinessRejectionException rejected) {
                    rejections.incrementAndGet();
                  } catch (Throwable unexpected) {
                    errors.incrementAndGet();
                  }
                }));
      }
      ready.await();
      go.countDown();
      for (Future<?> f : futures) {
        f.get();
      }
    } finally {
      pool.shutdownNow();
    }
    return new int[] {successes.get(), rejections.get(), errors.get()};
  }

  private static long runGuardedUpgradeTx(P12WaveStateDao dao, int characterId, int tier) {
    return dao.runAtomic(
        true,
        connection -> {
          deductGoldInTx(connection, characterId, GOLD_COST);
          return L082_JewelUpgradeGuard.upgradeSingleUnexpiredJewelInTx(
              connection, characterId, tier);
        });
  }

  private static void deductGoldInTx(Connection connection, int characterId, long cost)
      throws SQLException {
    String sql = "UPDATE game_character SET gold = gold - ? WHERE id = ? AND gold >= ?";
    try (PreparedStatement stmt = connection.prepareStatement(sql)) {
      stmt.setLong(1, cost);
      stmt.setInt(2, characterId);
      stmt.setLong(3, cost);
      if (stmt.executeUpdate() != 1) {
        throw new BusinessRejectionException("Insufficient gold");
      }
    }
  }

  private static Database openFixtureDb(Path dbPath, long initialGold) throws SQLException {
    Database db = new Database(dbPath.toString());
    try (Connection conn = db.open(); Statement st = conn.createStatement()) {
      st.execute(
          "CREATE TABLE game_character("
              + "id INTEGER PRIMARY KEY, name TEXT, account_id INTEGER NOT NULL, "
              + "gold INTEGER NOT NULL, dia INTEGER NOT NULL, updated_at TEXT)");
      st.execute(
          "INSERT INTO game_character(id, name, account_id, gold, dia) "
              + "VALUES (1, 'ProbeChar', 101, " + initialGold + ", 0)");
      st.execute(
          "CREATE TABLE character_inventory("
              + "id INTEGER PRIMARY KEY AUTOINCREMENT, character_id INTEGER NOT NULL, "
              + "slot_key INTEGER NOT NULL, slot_index INTEGER NOT NULL, "
              + "item_serial INTEGER NOT NULL, item_serial_hi INTEGER NOT NULL DEFAULT 0, "
              + "item_id TEXT NOT NULL, item_row_id INTEGER, grade TEXT NOT NULL DEFAULT 'RARE', "
              + "durability REAL NOT NULL DEFAULT 100.0, stack_count INTEGER NOT NULL, "
              + "equipped INTEGER NOT NULL DEFAULT 0, tab INTEGER NOT NULL DEFAULT 0, "
              + "enhance_level INTEGER NOT NULL DEFAULT 0, expire_time TEXT)");
      st.execute(
          "CREATE UNIQUE INDEX idx_inv_slot ON character_inventory(character_id, tab, slot_index) "
              + "WHERE equipped = 0");
    }
    return db;
  }

  private static void insertJewel(
      Database db, int charId, int slot, long serial, String itemId, int stack, String expireTime)
      throws SQLException {
    String sql =
        "INSERT INTO character_inventory("
            + "character_id, slot_key, slot_index, item_serial, item_serial_hi, item_id, "
            + "item_row_id, grade, durability, stack_count, equipped, tab, enhance_level, expire_time) "
            + "VALUES (?, ?, ?, ?, 0, ?, 1, 'RARE', 100.0, ?, 0, 0, 0, ?)";
    try (Connection conn = db.open(); PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setInt(1, charId);
      ps.setInt(2, InventoryDao.SLOT_KEY_BASE + slot);
      ps.setInt(3, slot);
      ps.setLong(4, serial);
      ps.setString(5, itemId);
      ps.setInt(6, stack);
      ps.setString(7, expireTime);
      ps.executeUpdate();
    }
  }

  private static void insertFiller(Database db, int charId, int slot, long serial)
      throws SQLException {
    insertJewel(db, charId, slot, serial, "Potion", 1, null);
  }

  private static long queryGold(Database db, int charId) throws SQLException {
    return queryLong(db, "SELECT gold FROM game_character WHERE id = ?", charId, null);
  }

  private static long sumStack(Database db, int charId, String itemId) throws SQLException {
    return queryLong(
        db,
        "SELECT COALESCE(SUM(stack_count), 0) FROM character_inventory "
            + "WHERE character_id = ? AND item_id = ?",
        charId,
        itemId);
  }

  private static int countRows(Database db, int charId) throws SQLException {
    return (int)
        queryLong(
            db, "SELECT COUNT(*) FROM character_inventory WHERE character_id = ?", charId, null);
  }

  private static int minStack(Database db, int charId) throws SQLException {
    return (int)
        queryLong(
            db,
            "SELECT COALESCE(MIN(stack_count), 0) FROM character_inventory WHERE character_id = ?",
            charId,
            null);
  }

  private static long queryLong(Database db, String sql, int charId, String extra)
      throws SQLException {
    try (Connection conn = db.open(); PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setInt(1, charId);
      if (extra != null) {
        ps.setString(2, extra);
      }
      try (ResultSet rs = ps.executeQuery()) {
        return rs.next() ? rs.getLong(1) : 0L;
      }
    }
  }

  private static void awaitQuietly(CountDownLatch latch) {
    try {
      latch.await();
    } catch (InterruptedException interrupted) {
      Thread.currentThread().interrupt();
    }
  }

  private static void require(boolean condition, String message) {
    if (!condition) {
      throw new AssertionError("L082 test failure: " + message);
    }
  }
}
