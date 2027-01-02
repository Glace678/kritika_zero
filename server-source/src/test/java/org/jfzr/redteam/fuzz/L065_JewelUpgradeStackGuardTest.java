/* 【模块职责】验证 L065 宝石升阶拆堆、过期拒单、负槽隔离、托管拦截、满包回滚、双式账本与并发 CAS 互斥。
 * 【上下游】直接驱动 L065_JewelUpgradeStackGuard 与 UnifiedGameLedgerRepository，使用独立临时 SQLite 夹具。
 * 【线程模型与不变量】多线程屏障并发验证零负堆叠、零重复 UID 与总数量守恒；任何拒单均完整回滚金币与背包。
 * 【修改指南】构建 server.jar 后以 java -ea 运行本类 main 入口完成全量实弹回归。
 */
package org.jfzr.redteam.fuzz;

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
import org.jfzr.economy.zenith.StockIdentity;
import org.jfzr.economy.zenith.UnifiedGameLedgerRepository;
import org.jfzr.feature.P12InventoryTransformService;
import org.jfzr.redteam.guards.L065_JewelUpgradeStackGuard;

public final class L065_JewelUpgradeStackGuardTest {
  private static final long GOLD_COST = 250L;
  private static final int CONCURRENCY_THREADS = 16;

  private L065_JewelUpgradeStackGuardTest() {}

  public static void main(String[] args) throws Exception {
    Path workDir = Files.createTempDirectory("l065-jewel-guard-");
    verifyStackSplit50AndDoubleEntryLedger(workDir.resolve("split50.db"));
    verifySingleStackInPlaceAndLedger(workDir.resolve("single-inplace.db"));
    verifyExpiredRejectionAndMixedSkip(workDir.resolve("expired.db"));
    verifyNegativeSlotIsolation(workDir.resolve("negative-slot.db"));
    verifyActiveEscrowAndAuctionListingRejection(workDir.resolve("escrow.db"));
    verifyFullInventoryRollback(workDir.resolve("full-bag.db"));
    verifyFreshGrantAndLedger(workDir.resolve("fresh-grant.db"));
    verifyConcurrentCasMutexAndConservation(workDir.resolve("concurrent-cas.db"));
    System.out.println("PASS L065_JewelUpgradeStackGuardTest: all 8 L065 checks passed");
  }

  private static void verifyStackSplit50AndDoubleEntryLedger(Path dbPath) throws Exception {
    try (Database db = openFixtureDb(dbPath, 1_000L)) {
      insertJewel(db, 1, 0, 1001L, "Jewel_Tier_1", 50, null);
      P12WaveStateDao dao = new P12WaveStateDao(db);
      long uid1 = runGuardedTx(dao, 1, 2, true);
      long uid2 = runGuardedTx(dao, 1, 3, false);
      require(uid1 > 0L && uid1 != 1001L, "First split must allocate distinct UID");
      require(uid2 > 0L && uid2 != 1001L && uid2 != uid1, "Second split must allocate distinct UID");
      require(scalar(db, "SELECT stack_count FROM character_inventory WHERE item_serial=1001") == 48L,
          "Original stack must be 48 after 2 upgrades");
      require(scalar(db, "SELECT count(*) FROM character_inventory WHERE character_id=1 "
          + "AND item_id IN ('Jewel_Tier_2','Jewel_Tier_3') AND stack_count=1 AND slot_index>=0") == 2L,
          "Must create 2 single-stack upgraded jewels in positive slots");
      require(scalar(db, "SELECT gold FROM game_character WHERE id=1") == 500L,
          "Exactly 500 gold must be charged for 2 upgrades");
      verifyBalancedLedger(db, 4L, 8L);
      System.out.println("[L065 Split50+Ledger] stack50 -> 48 + 2 upgraded, gold=500, ledger balanced");
    }
  }

  private static void verifySingleStackInPlaceAndLedger(Path dbPath) throws Exception {
    try (Database db = openFixtureDb(dbPath, 1_000L)) {
      insertJewel(db, 1, 0, 1501L, "Jewel_Tier_1", 1, null);
      P12WaveStateDao dao = new P12WaveStateDao(db);
      long uid = runGuardedTx(dao, 1, 2, true);
      require(uid == 1501L, "Single-stack upgrade must preserve UID");
      require(scalar(db, "SELECT count(*) FROM character_inventory WHERE item_serial=1501 "
          + "AND item_id='Jewel_Tier_2' AND enhance_level=1 AND stack_count=1") == 1L,
          "Single-stack jewel must upgrade in place");
      verifyBalancedLedger(db, 2L, 4L);
      System.out.println("[L065 SingleInPlace] uid preserved, enhance_level=1, ledger balanced");
    }
  }

  private static void verifyExpiredRejectionAndMixedSkip(Path dbPath) throws Exception {
    try (Database db = openFixtureDb(dbPath, 1_000L)) {
      insertJewel(db, 1, 0, 2001L, "Jewel_Tier_1", 5, "2020-01-01 00:00:00");
      P12WaveStateDao dao = new P12WaveStateDao(db);
      boolean rejected = expectRejected(() -> runGuardedTx(dao, 1, 2, true));
      require(rejected, "Expired-only jewel must throw BusinessRejectionException");
      require(scalar(db, "SELECT gold FROM game_character WHERE id=1") == 1_000L,
          "Gold must remain untouched on expired rejection");
      require(scalar(db, "SELECT stack_count FROM character_inventory WHERE item_serial=2001") == 5L,
          "Expired jewel stack must remain untouched");
      insertJewel(db, 1, 1, 2002L, "Jewel_Tier_1", 1, "2099-12-31 23:59:59");
      long upgradedUid = runGuardedTx(dao, 1, 2, true);
      require(upgradedUid == 2002L, "Mixed bag must skip expired row and upgrade valid row");
      System.out.println("[L065 Expired] expired-only rejected; mixed bag skipped expired");
    }
  }

  private static void verifyNegativeSlotIsolation(Path dbPath) throws Exception {
    try (Database db = openFixtureDb(dbPath, 1_000L)) {
      insertJewel(db, 1, -5, 3001L, "Jewel_Tier_1", 3, null);
      P12WaveStateDao dao = new P12WaveStateDao(db);
      long grantedUid = runGuardedTx(dao, 1, 2, true);
      require(grantedUid != 3001L, "Negative-slot jewel must not be selected for upgrade");
      require(scalar(db, "SELECT count(*) FROM character_inventory WHERE slot_index=-5 "
          + "AND item_id='Jewel_Tier_1' AND enhance_level=0 AND stack_count=3") == 1L,
          "Negative-slot jewel item_id and enhance_level must remain unchanged");
      require(scalar(db, "SELECT count(*) FROM character_inventory WHERE slot_index>=0 "
          + "AND item_id='Jewel_Tier_2' AND stack_count=1") == 1L,
          "Fresh grant must land in a positive slot");
      System.out.println("[L065 NegativeSlot] slot_index=-5 isolated; fresh grant placed in slot>=0");
    }
  }

  private static void verifyActiveEscrowAndAuctionListingRejection(Path dbPath) throws Exception {
    try (Database db = openFixtureDb(dbPath, 1_000L)) {
      insertJewel(db, 1, 0, 4001L, "Jewel_Tier_1", 5, null);
      exec(db, "INSERT INTO economy_auction_escrow(oid,seller,item_uid,item_id,qty,price,expires,"
          + "item_row_id,grade,durability,origin_uid,tab,origin_slot) "
          + "VALUES(1,1,4001,'Jewel_Tier_1',1,500,9999999,1,'RARE',100.0,4001,0,0)");
      P12WaveStateDao dao = new P12WaveStateDao(db);
      require(expectRejected(() -> runGuardedTx(dao, 1, 2, true)),
          "Jewel in economy_auction_escrow must be rejected");
      require(scalar(db, "SELECT gold FROM game_character WHERE id=1") == 1_000L,
          "Gold must roll back on escrow rejection");
      exec(db, "DELETE FROM economy_auction_escrow WHERE oid=1");
      exec(db, "INSERT INTO auction_listings(listing_id,item_uid,status) VALUES(10,4001,'ACTIVE')");
      require(expectRejected(() -> runGuardedTx(dao, 1, 2, true)),
          "Jewel in active auction_listings must be rejected");
      require(scalar(db, "SELECT stack_count FROM character_inventory WHERE item_serial=4001") == 5L,
          "Escrowed stack must remain unchanged");
      System.out.println("[L065 Custody] economy_auction_escrow & ACTIVE auction_listings rejected");
    }
  }

  private static void verifyFullInventoryRollback(Path dbPath) throws Exception {
    try (Database db = openFixtureDb(dbPath, 1_000L)) {
      insertJewel(db, 1, 0, 5001L, "Jewel_Tier_1", 5, null);
      for (int slot = 1; slot < InventoryDao.SLOT_COUNT; slot++) {
        insertFiller(db, 1, slot, 5100L + slot);
      }
      P12WaveStateDao dao = new P12WaveStateDao(db);
      require(expectRejected(() -> runGuardedTx(dao, 1, 2, true)),
          "Full inventory split must throw BusinessRejectionException");
      require(scalar(db, "SELECT stack_count FROM character_inventory WHERE item_serial=5001") == 5L,
          "Full inventory rollback must preserve stack_count=5");
      require(scalar(db, "SELECT gold FROM game_character WHERE id=1") == 1_000L,
          "Full inventory rollback must preserve gold");
      require(scalar(db, "SELECT count(*) FROM character_inventory WHERE item_id='Jewel_Tier_2'") == 0L,
          "No upgraded jewel may exist after full-bag rollback");
      System.out.println("[L065 FullBag] stack5 preserved and gold rolled back on full inventory");
    }
  }

  private static void verifyFreshGrantAndLedger(Path dbPath) throws Exception {
    try (Database db = openFixtureDb(dbPath, 1_000L)) {
      P12WaveStateDao dao = new P12WaveStateDao(db);
      long uid = runGuardedTx(dao, 1, 1, true);
      require(uid > 0L, "Fresh grant must return valid UID");
      require(scalar(db, "SELECT count(*) FROM character_inventory WHERE item_id='Jewel_Tier_1' "
          + "AND stack_count=1 AND slot_index>=0") == 1L, "Fresh grant must create 1 positive-slot jewel");
      verifyBalancedLedger(db, 2L, 2L);
      System.out.println("[L065 FreshGrant] granted 1 Jewel_Tier_1 with balanced ledger");
    }
  }

  private static void verifyConcurrentCasMutexAndConservation(Path dbPath) throws Exception {
    long initialGold = 1_500L; // enough for at most 6 upgrades
    try (Database db = openFixtureDb(dbPath, initialGold);
        SqliteWriteBatchEngine engine = new SqliteWriteBatchEngine(db, 5, 2)) {
      insertJewel(db, 1, 0, 6001L, "Jewel_Tier_1", 10, null);
      P12WaveStateDao dao = new P12WaveStateDao(db, engine);
      int[] counts = runConcurrentUpgrades(dao, 1, 2);
      require(counts[0] == 6, "Expected 6 successful concurrent upgrades, got " + counts[0]);
      require(counts[1] == CONCURRENCY_THREADS - 6, "Expected 10 rejections, got " + counts[1]);
      require(counts[2] == 0, "Unexpected concurrency errors: " + counts[2]);
      long tier1 = scalar(db, "SELECT COALESCE(SUM(stack_count),0) FROM character_inventory "
          + "WHERE character_id=1 AND item_id='Jewel_Tier_1'");
      long tier2 = scalar(db, "SELECT COALESCE(SUM(stack_count),0) FROM character_inventory "
          + "WHERE character_id=1 AND item_id='Jewel_Tier_2'");
      long minStack = scalar(db, "SELECT MIN(stack_count) FROM character_inventory WHERE character_id=1");
      long dupUids = scalar(db, "SELECT count(*) FROM (SELECT ((COALESCE(item_serial_hi,0)<<32) | "
          + "(item_serial & 4294967295)) AS uid FROM character_inventory GROUP BY uid HAVING count(*)>1)");
      require(tier1 == 4L && tier2 == 6L, "Total jewels must conserve (4 + 6 = 10)");
      require(minStack >= 1L, "No zero or negative stack allowed");
      require(dupUids == 0L, "Zero duplicate UIDs allowed");
      require(scalar(db, "SELECT gold FROM game_character WHERE id=1") == 0L, "Gold must be 0");
      verifyBalancedLedger(db, 12L, 24L);
      System.out.println("[L065 ConcurrentCAS] 16T ok=6 rejected=10 tier1=4 tier2=6 dupUids=0");
    }
  }

  private static int[] runConcurrentUpgrades(P12WaveStateDao dao, int characterId, int tier)
      throws Exception {
    AtomicInteger ok = new AtomicInteger();
    AtomicInteger rejected = new AtomicInteger();
    AtomicInteger errors = new AtomicInteger();
    CountDownLatch ready = new CountDownLatch(CONCURRENCY_THREADS);
    CountDownLatch go = new CountDownLatch(1);
    ExecutorService pool = Executors.newFixedThreadPool(CONCURRENCY_THREADS);
    try {
      List<Future<?>> futures = new ArrayList<>();
      for (int i = 0; i < CONCURRENCY_THREADS; i++) {
        futures.add(pool.submit(() -> executeConcurrentWorker(dao, characterId, tier, ready, go, ok, rejected, errors)));
      }
      ready.await();
      go.countDown();
      for (Future<?> f : futures) {
        f.get();
      }
    } finally {
      pool.shutdownNow();
    }
    return new int[] {ok.get(), rejected.get(), errors.get()};
  }

  private static void executeConcurrentWorker(
      P12WaveStateDao dao,
      int characterId,
      int tier,
      CountDownLatch ready,
      CountDownLatch go,
      AtomicInteger ok,
      AtomicInteger rejected,
      AtomicInteger errors) {
    ready.countDown();
    try {
      go.await();
      runGuardedTx(dao, characterId, tier, true);
      ok.incrementAndGet();
    } catch (BusinessRejectionException expected) {
      rejected.incrementAndGet();
    } catch (Exception unexpected) {
      errors.incrementAndGet();
    }
  }

  private static long runGuardedTx(
      P12WaveStateDao dao, int characterId, int tier, boolean passSharedJournal) throws Exception {
    return dao.runAtomic(true, conn -> {
      long afterGold = chargeGoldCas(conn, characterId, GOLD_COST);
      if (passSharedJournal) {
        var journal =
            new UnifiedGameLedgerRepository(
                conn, P12InventoryTransformService.OP_UPGRADE_JEWEL_ITEM, null);
        long uid = L065_JewelUpgradeStackGuard.upgradeSingleValidJewelInTx(conn, characterId, tier, journal);
        StockIdentity.assertWallet(conn, characterId, afterGold, 0L);
        journal.consume(characterId, "jewel_upgrade", "GOLD", 0L, GOLD_COST, afterGold);
        return uid;
      }
      long uid = L065_JewelUpgradeStackGuard.upgradeSingleValidJewelInTx(conn, characterId, tier);
      var journal =
          new UnifiedGameLedgerRepository(
              conn, P12InventoryTransformService.OP_UPGRADE_JEWEL_ITEM, null);
      StockIdentity.assertWallet(conn, characterId, afterGold, 0L);
      journal.consume(characterId, "jewel_upgrade", "GOLD", 0L, GOLD_COST, afterGold);
      return uid;
    });
  }

  private static long chargeGoldCas(Connection conn, int characterId, long cost)
      throws SQLException {
    String sql = "UPDATE game_character SET gold = gold - ? WHERE id = ? AND gold >= ?";
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setLong(1, cost);
      ps.setInt(2, characterId);
      ps.setLong(3, cost);
      if (ps.executeUpdate() != 1) {
        throw new BusinessRejectionException("Insufficient gold");
      }
    }
    try (PreparedStatement ps = conn.prepareStatement("SELECT gold FROM game_character WHERE id = ?")) {
      ps.setInt(1, characterId);
      try (ResultSet rs = ps.executeQuery()) {
        return rs.next() ? rs.getLong(1) : -1L;
      }
    }
  }

  private static void verifyBalancedLedger(Database db, long expectedGoldRows, long expectedItemRows)
      throws SQLException {
    long unbalanced = scalar(db, """
        SELECT count(*) FROM (
          SELECT tx_id, pair_no FROM economy_double_entry_journal
          GROUP BY tx_id, pair_no
          HAVING count(*) <> 2 OR sum(delta_amount) <> 0 OR sum(side) <> 0
        )""");
    require(unbalanced == 0L, "Unbalanced double-entry journal pairs found: " + unbalanced);
    long fkViolations = scalar(db, "SELECT count(*) FROM pragma_foreign_key_check");
    require(fkViolations == 0L, "Foreign key violations found: " + fkViolations);
    long goldRows = scalar(db,
        "SELECT count(*) FROM economy_double_entry_journal WHERE asset_type='GOLD'");
    long itemRows = scalar(db,
        "SELECT count(*) FROM economy_double_entry_journal WHERE asset_type GLOB 'ITEM:Jewel_Tier_*'");
    require(goldRows == expectedGoldRows,
        "Expected GOLD ledger rows=" + expectedGoldRows + ", got " + goldRows);
    require(itemRows == expectedItemRows,
        "Expected ITEM ledger rows=" + expectedItemRows + ", got " + itemRows);
  }

  @FunctionalInterface
  private interface ThrowingCall {
    void run() throws Exception;
  }

  private static boolean expectRejected(ThrowingCall call) throws Exception {
    try {
      call.run();
      return false;
    } catch (BusinessRejectionException expected) {
      return true;
    }
  }

  private static Database openFixtureDb(Path dbPath, long initialGold) throws Exception {
    Database db = new Database(dbPath.toString());
    try (Connection conn = db.open(); Statement st = conn.createStatement()) {
      st.execute("CREATE TABLE game_character("
          + "id INTEGER PRIMARY KEY, name TEXT, account_id INTEGER NOT NULL, "
          + "gold INTEGER NOT NULL, dia INTEGER NOT NULL, updated_at TEXT)");
      st.execute("CREATE TABLE character_inventory("
          + "id INTEGER PRIMARY KEY AUTOINCREMENT, character_id INTEGER NOT NULL, "
          + "slot_key INTEGER NOT NULL, slot_index INTEGER NOT NULL, "
          + "item_serial INTEGER NOT NULL, item_serial_hi INTEGER NOT NULL DEFAULT 0, "
          + "item_id TEXT NOT NULL, item_row_id INTEGER NOT NULL DEFAULT 1, "
          + "grade TEXT NOT NULL DEFAULT 'RARE', durability REAL NOT NULL DEFAULT 100.0, "
          + "stack_count INTEGER NOT NULL DEFAULT 1, equipped INTEGER NOT NULL DEFAULT 0, "
          + "tab INTEGER NOT NULL DEFAULT 0, enhance_level INTEGER NOT NULL DEFAULT 0, "
          + "expire_time TEXT)");
      st.execute("CREATE TABLE economy_auction_escrow("
          + "oid INTEGER PRIMARY KEY, seller INTEGER NOT NULL, item_uid INTEGER NOT NULL UNIQUE, "
          + "item_id TEXT NOT NULL, qty INTEGER NOT NULL, price INTEGER NOT NULL, "
          + "expires INTEGER NOT NULL, item_row_id INTEGER NOT NULL, grade TEXT NOT NULL, "
          + "durability REAL NOT NULL, origin_uid INTEGER NOT NULL, tab INTEGER NOT NULL, "
          + "origin_slot INTEGER NOT NULL)");
      st.execute("CREATE TABLE auction_listings("
          + "listing_id INTEGER PRIMARY KEY, item_uid INTEGER NOT NULL, status TEXT NOT NULL)");
      st.execute("INSERT INTO game_character(id, name, account_id, gold, dia) "
          + "VALUES(1, 'L065Tester', 100, " + initialGold + ", 0)");
    }
    return db;
  }

  private static void insertJewel(
      Database db, int charId, int slot, long uid, String itemId, int stack, String expireTime)
      throws SQLException {
    String sql = "INSERT INTO character_inventory("
        + "character_id, slot_key, slot_index, item_serial, item_serial_hi, item_id, "
        + "item_row_id, grade, durability, stack_count, equipped, tab, enhance_level, expire_time) "
        + "VALUES(?, ?, ?, ?, ?, ?, 1, 'RARE', 100.0, ?, 0, 0, 0, ?)";
    try (Connection conn = db.open(); PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setInt(1, charId);
      ps.setInt(2, InventoryDao.SLOT_KEY_BASE + slot);
      ps.setInt(3, slot);
      ps.setLong(4, uid & 0xFFFFFFFFL);
      ps.setLong(5, (uid >>> 32) & 0xFFFFFFFFL);
      ps.setString(6, itemId);
      ps.setInt(7, stack);
      ps.setString(8, expireTime);
      ps.executeUpdate();
    }
  }

  private static void insertFiller(Database db, int charId, int slot, long uid) throws SQLException {
    insertJewel(db, charId, slot, uid, "Filler_Stone_" + slot, 1, null);
  }

  private static void exec(Database db, String sql) throws SQLException {
    try (Connection conn = db.open(); Statement st = conn.createStatement()) {
      st.execute(sql);
    }
  }

  private static long scalar(Database db, String sql) throws SQLException {
    try (Connection conn = db.open();
        PreparedStatement ps = conn.prepareStatement(sql);
        ResultSet rs = ps.executeQuery()) {
      return rs.next() ? rs.getLong(1) : 0L;
    }
  }

  private static void require(boolean condition, String message) {
    if (!condition) {
      throw new AssertionError(message);
    }
  }
}
