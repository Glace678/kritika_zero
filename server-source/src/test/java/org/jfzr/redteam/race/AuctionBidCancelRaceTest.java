// 【职责】32 线程并发打靶验证拍卖买断/撤单/竞价/查询、满钱包退押与 L077 过期撤单守卫。
// 【上下游】使用隔离临时 SQLite 库调用 Phase9Auction、MailService 与 L077_AuctionCancelExpiryGuard。
// 【线程与不变量】32 线程 CyclicBarrier 齐射下零 SQLITE_BUSY、终态唯一、物品唯一守恒、金币零误差。
// 【验证入口】编译后直接运行 org.jfzr.redteam.race.AuctionBidCancelRaceTest（可选 --probe-baseline）。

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
import java.util.concurrent.Callable;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.atomic.AtomicInteger;
import org.jfzr.balance.SoloBalance;
import org.jfzr.data.Database;
import org.jfzr.data.dao.RewardInventory;
import org.jfzr.economy.MailService;
import org.jfzr.economy.TradeModels;
import org.jfzr.economy.TradeModels.EscrowedItemSpec;
import org.jfzr.feature.Phase9Auction;
import org.jfzr.redteam.guards.L077_AuctionCancelExpiryGuard;

public final class AuctionBidCancelRaceTest {
  private static final int THREADS = 32;
  private static final int ROUNDS = 10;
  private static final long SELLER_ID = 1L;
  private static final long BUYOUT_PRICE = 10_000L;
  private static final long START_BID = 100L;
  private static final long BASE_TIME = 1_700_000_000L;

  private record RoundResult(int wins, int expectedRejects, int busyErrors, int unexpectedErrors) {}

  private AuctionBidCancelRaceTest() {}

  public static void main(String[] args) throws Exception {
    boolean probeBaseline = args.length > 0 && "--probe-baseline".equals(args[0]);
    L077_AuctionCancelExpiryGuard.selfTest();
    System.out.println("PASS [Guard] L077_AuctionCancelExpiryGuard.selfTest");

    runScenario1BuyoutCancelBidQueryRace();
    runScenario2FullWalletRefundAndSettlementRace();
    runScenario3GuardedCancelVsExpiryRace();
    runScenario3UnexpiredGuardedCancelRace();
    if (probeBaseline) {
      runScenario3BaselineUnwiredProbe();
    }
    System.out.println("PASS AuctionBidCancelRaceTest (threads=" + THREADS + ", rounds=" + ROUNDS + ")");
  }

  /** Scenario 1: 32-thread buyout / cancel / bid / read race with conservation checks. */
  private static void runScenario1BuyoutCancelBidQueryRace() throws Exception {
    Path dir = Files.createTempDirectory("l077-s1-");
    int soldRounds = 0;
    int cancelledRounds = 0;
    try (Database db = openTestDb(dir.resolve("s1.db"))) {
      seedCharacters(db, 16, 100_000L);
      for (int round = 0; round < ROUNDS; round++) {
        long serial = 10_000L + round;
        long listTime = BASE_TIME + round * 100L;
        long totalGoldBefore = totalGoldAssets(db);
        var listing = listSeededBlade(db, round, serial, listTime);
        long listingId = listing.listingId();

        RoundResult res = runBarrierRound(idx -> {
          if (idx < 8) {
            Phase9Auction.buyout(db, 2L + idx, listingId, listTime + 10L);
            return true;
          }
          if (idx < 14) {
            Phase9Auction.cancelListing(db, SELLER_ID, listingId, listTime + 10L);
            return true;
          }
          if (idx < 24) {
            Phase9Auction.placeBid(db, 10L + (idx - 14), listingId, START_BID + (idx - 13) * 50L, listTime + 5L);
            return false;
          }
          executeReadProbe(db, listingId, idx);
          return false;
        });

        assertNoErrors(res, "Scenario 1");
        check(res.wins() == 1, "Scenario 1 must have exactly 1 terminal winner, got " + res.wins());
        var settled = Phase9Auction.getListing(db, listingId);
        if ("SOLD".equals(settled.status())) {
          soldRounds++;
          long fee = scalar(db, "SELECT fee_amount FROM auction_fee_ledger WHERE listing_id=" + listingId);
          check(fee == Phase9Auction.calculateFee(BUYOUT_PRICE, settled.feeBps()), "5% fee mismatch");
        } else {
          check("CANCELLED".equals(settled.status()), "Unexpected terminal status: " + settled.status());
          cancelledRounds++;
        }
        verifyItemConservation(db, serial);
        check(totalGoldAssets(db) == totalGoldBefore, "Scenario 1 gold conservation violated");
      }
    }
    System.out.println("PASS [Scenario 1] 32T buyout/cancel/bid/query rounds=" + ROUNDS
        + " sold=" + soldRounds + " cancelled=" + cancelledRounds + " busy=0");
  }

  /** Scenario 2: 32-thread race when current bidder has full 32-bit wallet (mail refund fallback). */
  private static void runScenario2FullWalletRefundAndSettlementRace() throws Exception {
    Path dir = Files.createTempDirectory("l077-s2-");
    try (Database db = openTestDb(dir.resolve("s2.db"))) {
      seedCharacters(db, 16, 100_000L);
      long initialBidder = 2L;
      long serial = 20_001L;
      long listingId = listSeededBlade(db, 0, serial, BASE_TIME).listingId();

      Phase9Auction.placeBid(db, initialBidder, listingId, 500L, BASE_TIME + 5L);
      setGold(db, initialBidder, Integer.MAX_VALUE);
      setGold(db, SELLER_ID, Integer.MAX_VALUE);
      long totalGoldBefore = totalGoldAssets(db);

      RoundResult res = runBarrierRound(idx -> {
        if (idx < 10) {
          Phase9Auction.buyout(db, 3L + (idx % 12), listingId, BASE_TIME + 20L);
          return true;
        }
        if (idx < 24) {
          Phase9Auction.placeBid(db, 3L + (idx % 12), listingId, 600L + (idx - 10) * 100L, BASE_TIME + 15L);
          return false;
        }
        executeReadProbe(db, listingId, idx);
        return false;
      });

      assertNoErrors(res, "Scenario 2");
      check(res.wins() == 1, "Scenario 2 must have exactly 1 buyout winner, got " + res.wins());
      check("SOLD".equals(Phase9Auction.getListing(db, listingId).status()), "Scenario 2 must be SOLD");
      check(scalar(db, "SELECT gold FROM game_character WHERE id=" + initialBidder) == Integer.MAX_VALUE,
          "Full-wallet bidder must remain capped at Integer.MAX_VALUE");
      var bidderMails = new MailService(db).listDetailed(initialBidder);
      check(bidderMails.stream().mapToLong(m -> m.message().gold()).sum() == 500L, "Exact 500 refund mail");
      var sellerMails = new MailService(db).listDetailed(SELLER_ID);
      check(sellerMails.stream().mapToLong(m -> m.message().gold()).sum() == 9_500L, "Exact 9500 net mail");
      verifyItemConservation(db, serial);
      check(totalGoldAssets(db) == totalGoldBefore, "Scenario 2 gold conservation violated");
    }
    System.out.println("PASS [Scenario 2] 32T full-wallet mail refund + buyout conservation busy=0");
  }

  /** Scenario 3 (Guarded): 32-thread race at/after expires_at; guard must hold cancelAfterExpiryWins == 0. */
  private static void runScenario3GuardedCancelVsExpiryRace() throws Exception {
    Path dir = Files.createTempDirectory("l077-s3-guarded-");
    int cancelAfterExpiryWins = 0;
    try (Database db = openTestDb(dir.resolve("s3-guarded.db"))) {
      seedCharacters(db, 4, 50_000L);
      for (int round = 0; round < ROUNDS; round++) {
        long serial = 30_000L + round;
        long totalGoldBefore = totalGoldAssets(db);
        var listing = listSeededBlade(db, round, serial, BASE_TIME + round * 100L);
        long listingId = listing.listingId();
        long expiryCheckSec = listing.expiresAt() + (round % 2);

        AtomicInteger cancelWins = new AtomicInteger();
        AtomicInteger expiryWins = new AtomicInteger();
        RoundResult res = runBarrierRound(idx -> {
          if (idx < 16) {
            guardedCancel(db, SELLER_ID, listingId, expiryCheckSec);
            cancelWins.incrementAndGet();
            return true;
          }
          int returned = Phase9Auction.settleExpiredListings(db, expiryCheckSec).expiredReturned();
          expiryWins.addAndGet(returned);
          return returned > 0;
        });

        assertNoErrors(res, "Scenario 3 guarded");
        cancelAfterExpiryWins += cancelWins.get();
        check(cancelWins.get() == 0, "Guarded cancel hijacked expired listing in round " + round);
        check(expiryWins.get() == 1, "Expiry sweep must settle once, got " + expiryWins.get());
        check("EXPIRED".equals(Phase9Auction.getListing(db, listingId).status()), "Must be EXPIRED");
        check(scalar(db, "SELECT count(*) FROM p4_mail_delivery WHERE owner=" + SELLER_ID
            + " AND source_key='auction:expire:" + listingId + "'") == 1L, "EXPIRED mail missing");
        verifyItemConservation(db, serial);
        check(totalGoldAssets(db) == totalGoldBefore, "Scenario 3 guarded gold conservation violated");
      }
    }
    check(cancelAfterExpiryWins == 0, "cancelAfterExpiryWins must be 0");
    System.out.println("PASS [Scenario 3 Guarded] 32T cancel-vs-expiry rounds=" + ROUNDS
        + " cancelAfterExpiryWins=" + cancelAfterExpiryWins + "/" + ROUNDS + " busy=0");
  }

  /** Scenario 3 (Unexpired): 32-thread guarded cancel before expires_at must allow exactly 1 cancel. */
  private static void runScenario3UnexpiredGuardedCancelRace() throws Exception {
    Path dir = Files.createTempDirectory("l077-s3-unexpired-");
    try (Database db = openTestDb(dir.resolve("s3-unexpired.db"))) {
      seedCharacters(db, 4, 50_000L);
      long serial = 35_001L;
      var listing = listSeededBlade(db, 0, serial, BASE_TIME);
      long listingId = listing.listingId();
      long beforeExpirySec = listing.expiresAt() - 1L;

      RoundResult res = runBarrierRound(idx -> {
        guardedCancel(db, SELLER_ID, listingId, beforeExpirySec);
        return true;
      });
      assertNoErrors(res, "Unexpired guarded cancel");
      check(res.wins() == 1, "Exactly 1 guarded cancel must win before expiry, got " + res.wins());
      check("CANCELLED".equals(Phase9Auction.getListing(db, listingId).status()), "Must be CANCELLED");
      verifyItemConservation(db, serial);
    }
    System.out.println("PASS [Scenario 3 Unexpired] 32T guarded cancel before expires_at wins=1 busy=0");
  }

  /** Diagnostic probe measuring unwired baseline Phase9Auction.cancelListing vs settleExpiredListings. */
  private static void runScenario3BaselineUnwiredProbe() throws Exception {
    Path dir = Files.createTempDirectory("l077-s3-baseline-");
    int baselineCancelWins = 0;
    int baselineExpiryWins = 0;
    try (Database db = openTestDb(dir.resolve("s3-baseline.db"))) {
      seedCharacters(db, 4, 50_000L);
      for (int round = 0; round < ROUNDS; round++) {
        long serial = 40_000L + round;
        var listing = listSeededBlade(db, round, serial, BASE_TIME + round * 100L);
        long listingId = listing.listingId();
        long expiryCheckSec = listing.expiresAt();

        RoundResult res = runBarrierRound(idx -> {
          if (idx < 16) {
            Phase9Auction.cancelListing(db, SELLER_ID, listingId, expiryCheckSec);
            return true;
          }
          return Phase9Auction.settleExpiredListings(db, expiryCheckSec).expiredReturned() > 0;
        });
        check(res.busyErrors() == 0, "Baseline probe hit SQLITE_BUSY: " + res.busyErrors());
        String status = Phase9Auction.getListing(db, listingId).status();
        if ("CANCELLED".equals(status)) {
          baselineCancelWins++;
        } else if ("EXPIRED".equals(status)) {
          baselineExpiryWins++;
        }
        verifyItemConservation(db, serial);
      }
    }
    System.out.println("PROBE [Scenario 3 Baseline Unwired] rounds=" + ROUNDS
        + " baselineCancelAfterExpiryWins=" + baselineCancelWins + "/" + ROUNDS
        + " expiredWins=" + baselineExpiryWins + "/" + ROUNDS);
  }

  private static Phase9Auction.Listing listSeededBlade(
      Database db, int slot, long serial, long listTime) throws Exception {
    insertBlade(db, SELLER_ID, slot, serial);
    return Phase9Auction.listItem(db, SELLER_ID, 0, slot, 1, BUYOUT_PRICE, START_BID, 1, listTime);
  }

  private static void assertNoErrors(RoundResult res, String label) {
    check(res.busyErrors() == 0, label + " hit SQLITE_BUSY: " + res.busyErrors());
    check(res.unexpectedErrors() == 0, label + " unexpected errors: " + res.unexpectedErrors());
  }

  /** Simulates the exact 1-line wiring of L077_AuctionCancelExpiryGuard inside an immediate txn. */
  private static void guardedCancel(Database db, long sellerId, long listingId, long nowSec)
      throws Exception {
    TradeModels.runImmediate(db, conn -> {
      L077_AuctionCancelExpiryGuard.assertAtomicCancelUnexpired(conn, listingId, sellerId, nowSec);
      EscrowedItemSpec spec = loadEscrowedSpec(conn, listingId);
      EscrowedItemSpec resolved = TradeModels.reallocateUidIfColliding(conn, spec);
      try {
        TradeModels.insertRestoredItem(conn, sellerId, resolved);
      } catch (RewardInventory.Full bagFull) {
        MailService.deliverEscrowedItem(
            conn, sellerId, "auction:cancel:" + listingId, "拍卖取消退回",
            "背包已满，已将取消挂牌的物品退回至邮件。", 0, 0L, 0L, "拍卖行", "AUCTION", resolved);
      }
      return null;
    });
  }

  private static EscrowedItemSpec loadEscrowedSpec(Connection conn, long listingId) throws SQLException {
    String sql = "SELECT item_uid,origin_uid,item_id,item_row_id,grade,durability,stack_count,"
        + "enhance_level,option_choice,tab,origin_slot FROM auction_listings WHERE listing_id=?";
    try (PreparedStatement stmt = conn.prepareStatement(sql)) {
      stmt.setLong(1, listingId);
      try (ResultSet rows = stmt.executeQuery()) {
        check(rows.next(), "Missing listing spec: " + listingId);
        return new EscrowedItemSpec(rows.getLong(1), rows.getLong(2), rows.getString(3),
            rows.getLong(4), rows.getString(5), rows.getDouble(6), rows.getInt(7),
            rows.getInt(8), rows.getString(9), rows.getInt(10), rows.getInt(11));
      }
    }
  }

  @FunctionalInterface
  private interface WorkerTask {
    boolean run(int threadIndex) throws Exception;
  }

  private static RoundResult runBarrierRound(WorkerTask task) throws Exception {
    ExecutorService pool = Executors.newFixedThreadPool(THREADS);
    CyclicBarrier barrier = new CyclicBarrier(THREADS);
    AtomicInteger[] stats = {
        new AtomicInteger(), new AtomicInteger(), new AtomicInteger(), new AtomicInteger()};
    try {
      List<Callable<Void>> jobs = new ArrayList<>(THREADS);
      for (int i = 0; i < THREADS; i++) {
        final int idx = i;
        jobs.add(() -> runOneWorker(barrier, task, idx, stats));
      }
      for (Future<Void> f : pool.invokeAll(jobs)) {
        f.get();
      }
      return new RoundResult(stats[0].get(), stats[1].get(), stats[2].get(), stats[3].get());
    } finally {
      pool.shutdownNow();
    }
  }

  private static Void runOneWorker(
      CyclicBarrier barrier, WorkerTask task, int idx, AtomicInteger[] stats) throws Exception {
    barrier.await();
    try {
      if (task.run(idx)) {
        stats[0].incrementAndGet();
      }
    } catch (IllegalArgumentException | IllegalStateException expected) {
      stats[1].incrementAndGet();
    } catch (SQLException sqlEx) {
      stats[isSqliteBusy(sqlEx) ? 2 : 3].incrementAndGet();
    } catch (Exception other) {
      stats[3].incrementAndGet();
    }
    return null;
  }

  private static void executeReadProbe(Database db, long listingId, int idx) throws Exception {
    if (idx % 3 == 0) {
      Phase9Auction.getListing(db, listingId);
    } else if (idx % 3 == 1) {
      Phase9Auction.listActive(db, "01", 32);
    } else {
      Phase9Auction.listBySeller(db, SELLER_ID);
    }
  }

  private static boolean isSqliteBusy(SQLException ex) {
    int code = ex.getErrorCode();
    String msg = ex.getMessage();
    return code == 5 || code == 6
        || (msg != null && (msg.contains("SQLITE_BUSY") || msg.contains("database is locked")));
  }

  private static Database openTestDb(Path dbPath) throws Exception {
    Database db = new Database(dbPath.toString(), SoloBalance.VANILLA);
    initSchema(db);
    Phase9Auction.installSchema(db);
    return db;
  }

  private static void initSchema(Database db) throws SQLException {
    String[] ddls = {
        "CREATE TABLE game_character (id INTEGER PRIMARY KEY, name TEXT, gold INTEGER, dia INTEGER, level INTEGER DEFAULT 1, delete_at TEXT)",
        "CREATE TABLE inventory_tab_map (tab_value INTEGER PRIMARY KEY, code TEXT)",
        "INSERT INTO inventory_tab_map VALUES (0,'EQUIPMENT_TAB'),(1,'CONSUME_TAB'),(2,'QUEST_TAB'),(3,'MATERIAL_TAB'),(4,'AVATAR_TAB')",
        "CREATE TABLE character_inventory (id INTEGER PRIMARY KEY AUTOINCREMENT, character_id INTEGER, slot_key INTEGER, slot_index INTEGER, item_serial INTEGER, item_serial_hi INTEGER DEFAULT 0, item_id TEXT, item_row_id INTEGER, grade TEXT, durability REAL, stack_count INTEGER, equipped INTEGER DEFAULT 0, tab INTEGER, enhance_level INTEGER DEFAULT 0, option_choice TEXT, expire_time TEXT)",
        "CREATE TABLE ItemInfo (row_id INTEGER PRIMARY KEY, Id TEXT, BindType TEXT, InventoryTab TEXT, MarketCategory TEXT, ItemLevel INTEGER DEFAULT 10, Grade TEXT DEFAULT 'RARE', MaxStackCount INTEGER DEFAULT 1, MaxPossessionLimit INTEGER DEFAULT 0, EquipInfo_MaxDurability REAL DEFAULT 100)",
        "CREATE TABLE track2_mail (id INTEGER PRIMARY KEY AUTOINCREMENT, owner INTEGER NOT NULL REFERENCES game_character(id) ON DELETE CASCADE, milestone INTEGER NOT NULL, title TEXT NOT NULL, message TEXT NOT NULL, sent_at INTEGER NOT NULL, gold INTEGER NOT NULL CHECK(gold>=0), item TEXT NOT NULL, quantity INTEGER NOT NULL CHECK(quantity>=0), is_read INTEGER NOT NULL DEFAULT 0, claimed INTEGER NOT NULL DEFAULT 0, deleted INTEGER NOT NULL DEFAULT 0, UNIQUE(owner,milestone))",
        "CREATE TABLE p4_mail_delivery (owner INTEGER NOT NULL, source_key TEXT NOT NULL, mail_id INTEGER NOT NULL UNIQUE, PRIMARY KEY(owner,source_key))",
        "INSERT INTO ItemInfo(row_id,Id,BindType,InventoryTab,MarketCategory,ItemLevel,Grade,MaxStackCount) VALUES (10,'Equip_Blade_01','NONE','EQUIPMENT_TAB','010101',60,'RARE',1)"
    };
    try (Connection conn = db.open(); Statement st = conn.createStatement()) {
      for (String ddl : ddls) {
        st.execute(ddl);
      }
    }
  }

  private static void seedCharacters(Database db, int count, long gold) throws SQLException {
    String sql = "INSERT INTO game_character(id,name,gold,dia,level) VALUES(?,?,?,1000,60)";
    try (Connection conn = db.open(); PreparedStatement stmt = conn.prepareStatement(sql)) {
      for (int id = 1; id <= count; id++) {
        stmt.setLong(1, id);
        stmt.setString(2, "Player_" + id);
        stmt.setLong(3, gold);
        stmt.executeUpdate();
      }
    }
  }

  private static void insertBlade(Database db, long charId, int slot, long serial) throws SQLException {
    String sql = "INSERT INTO character_inventory(character_id,slot_key,slot_index,item_serial,"
        + "item_serial_hi,item_id,item_row_id,grade,durability,stack_count,equipped,tab,enhance_level)"
        + " VALUES(?,?,?,?,0,'Equip_Blade_01',10,'RARE',95.0,1,0,0,7)";
    try (Connection conn = db.open(); PreparedStatement stmt = conn.prepareStatement(sql)) {
      stmt.setLong(1, charId);
      stmt.setInt(2, slot + 1);
      stmt.setInt(3, slot);
      stmt.setLong(4, serial);
      stmt.executeUpdate();
    }
  }

  private static void setGold(Database db, long charId, long gold) throws SQLException {
    try (Connection conn = db.open();
        PreparedStatement stmt = conn.prepareStatement("UPDATE game_character SET gold=? WHERE id=?")) {
      stmt.setLong(1, gold);
      stmt.setLong(2, charId);
      stmt.executeUpdate();
    }
  }

  private static void verifyItemConservation(Database db, long serial) throws SQLException {
    long inInventory = scalar(db, "SELECT count(*) FROM character_inventory WHERE item_serial=" + serial);
    long inEscrow = scalar(db,
        "SELECT count(*) FROM auction_listings WHERE item_uid=" + serial + " AND status='ACTIVE'");
    long inMail = 0L;
    try (Connection conn = db.open()) {
      if (TradeModels.tableExists(conn, "mail_attachments")) {
        inMail = scalar(db,
            "SELECT count(*) FROM mail_attachments WHERE item_uid=" + serial + " AND state='HELD'");
      }
    }
    check(inInventory + inEscrow + inMail == 1L,
        "Item conservation violated for serial=" + serial
            + " inv=" + inInventory + " escrow=" + inEscrow + " mail=" + inMail);
  }

  private static long totalGoldAssets(Database db) throws SQLException {
    long wallets = scalar(db, "SELECT coalesce(sum(gold),0) FROM game_character");
    long mailGold = scalar(db, "SELECT coalesce(sum(gold),0) FROM track2_mail WHERE claimed=0 AND deleted=0");
    long escrowedBids = scalar(db,
        "SELECT coalesce(sum(current_bid),0) FROM auction_listings WHERE status='ACTIVE'");
    long fees = scalar(db, "SELECT coalesce(sum(fee_amount),0) FROM auction_fee_ledger");
    return wallets + mailGold + escrowedBids + fees;
  }

  private static long scalar(Database db, String sql) throws SQLException {
    try (Connection conn = db.open();
        Statement st = conn.createStatement();
        ResultSet rs = st.executeQuery(sql)) {
      return rs.next() ? rs.getLong(1) : 0L;
    }
  }

  private static void check(boolean condition, String message) {
    if (!condition) {
      throw new AssertionError("AuctionBidCancelRaceTest failed: " + message);
    }
  }
}
