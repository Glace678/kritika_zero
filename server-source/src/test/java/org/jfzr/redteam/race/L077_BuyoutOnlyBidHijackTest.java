// 【职责】对照验证 L077 一口价专属挂单（start_bid=0 与 0x7373）被 1 金币劫持的基线漏洞与胶囊拦截，并执行 32 线程并发守恒测试。
// 【上下游】在隔离临时 SQLite 库上驱动 Phase9Auction、Phase9GameplayRouter（0x7373/0x9E6C）与 L077_BuyoutOnlyBidGuard。
// 【线程与不变量】32 线程 CyclicBarrier 齐射零 SQLITE_BUSY；胶囊拦截 100% 拒绝一口价挂单竞价，物品唯一且金币严格守恒。
// 【验证入口】编译后直接运行 org.jfzr.redteam.race.L077_BuyoutOnlyBidHijackTest。

package org.jfzr.redteam.race;

import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Properties;
import java.util.concurrent.Callable;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.atomic.AtomicInteger;
import org.jfzr.balance.SoloBalance;
import org.jfzr.data.Database;
import org.jfzr.economy.MailService;
import org.jfzr.economy.TradeModels;
import org.jfzr.feature.P12MarketAudit;
import org.jfzr.feature.Phase9Auction;
import org.jfzr.feature.Phase9Endgame;
import org.jfzr.feature.Phase9GameplayRouter;
import org.jfzr.protocol.FrameCodec;
import org.jfzr.protocol.Packet;
import org.jfzr.protocol.PacketWriter;
import org.jfzr.protocol.Phase9Wire;
import org.jfzr.redteam.guards.L077_BuyoutOnlyBidGuard;
import org.jfzr.util.SlotKey;

public final class L077_BuyoutOnlyBidHijackTest {
  private static final int THREADS = 32;
  private static final int RACE_ROUNDS = 6;
  private static final long BASE_TIME = 1_800_000_000L;
  private static final long FULL_LISTING_OFFSET = 1_000_000_000L;
  private static final long SELLER_ID = 1L;
  private static final long ATTACKER_ID = 2L;
  private static final long BUYER_ID = 3L;
  private static final long HIGH_BUYOUT = 1_000_000L;

  private record RoundResult(int wins, int expectedRejects, int busyErrors, int unexpectedErrors) {}

  private L077_BuyoutOnlyBidHijackTest() {}

  public static void main(String[] args) throws Exception {
    L077_BuyoutOnlyBidGuard.selfTest();
    System.out.println("PASS [Guard] L077_BuyoutOnlyBidGuard.selfTest");

    runScenarioAListItemBuyoutOnlyBaselineVsGuarded();
    runScenarioBWire0x7373BaselineVsGuarded();
    runScenarioCNormalBiddableListingPreserved();
    runScenarioD32ThreadConcurrentBidCancelConservation();
    System.out.println("PASS L077_BuyoutOnlyBidHijackTest (all baseline vs guarded & 32T race checks passed)");
  }

  /** Scenario A: Phase9Auction.listItem(..., startBid=0) baseline 1-gold hijack vs guard block. */
  private static void runScenarioAListItemBuyoutOnlyBaselineVsGuarded() throws Exception {
    Path dir = Files.createTempDirectory("l077-buyout-sA-");
    try (Database db = openTestDb(dir.resolve("sA.db"))) {
      seedCharacters(db, 4, 2_000_000L);

      // 1) Baseline mode: unwired Phase9Auction.placeBid hijacks 1,000,000 buyout-only listing for 1 gold.
      long baseSerial = 10_001L;
      insertBlade(db, SELLER_ID, 0, baseSerial);
      long goldBeforeBase = totalGoldAssets(db);
      var baseListing = Phase9Auction.listItem(db, SELLER_ID, 0, 0, 1, HIGH_BUYOUT, 0L, 1, BASE_TIME);
      check(baseListing.startBid() == 0L && baseListing.buyoutPrice() == HIGH_BUYOUT, "baseline listing startBid=0");

      var hijacked = Phase9Auction.placeBid(db, ATTACKER_ID, baseListing.listingId(), 1L, BASE_TIME + 10L);
      check(hijacked.currentBid() == 1L && hijacked.currentBidderId() == ATTACKER_ID,
          "baseline reproduces 1-gold hijack");
      expectIllegalArgument(
          () -> Phase9Auction.cancelListing(db, SELLER_ID, baseListing.listingId(), BASE_TIME + 20L),
          "baseline permanently locks seller cancel after 1-gold hijack");

      var expiry = Phase9Auction.settleExpiredListings(db, baseListing.expiresAt() + 1L);
      check(expiry.wonSettled() == 1 && expiry.totalFees() == 1L, "baseline expiry settles for 1g with 1g fee");
      long sellerMailGold = scalar(db, "SELECT coalesce(sum(gold),0) FROM track2_mail WHERE owner=" + SELLER_ID);
      check(sellerMailGold == 0L, "baseline seller net proceeds is 0 gold on 1-gold hijack");
      verifyItemConservation(db, baseSerial);
      check(totalGoldAssets(db) == goldBeforeBase, "baseline gold conservation");

      // 2) Guarded mode: L077_BuyoutOnlyBidGuard blocks 1-gold bid, preserving seller cancel right.
      long guardSerial = 10_002L;
      insertBlade(db, SELLER_ID, 1, guardSerial);
      long goldBeforeGuard = totalGoldAssets(db);
      var guardListing = Phase9Auction.listItem(db, SELLER_ID, 0, 1, 1, HIGH_BUYOUT, 0L, 1, BASE_TIME);
      expectIllegalArgument(
          () -> guardedPlaceBid(db, ATTACKER_ID, guardListing.listingId(), 1L, BASE_TIME + 10L),
          "guard must reject 1-gold bid on listItem startBid=0");
      var afterReject = Phase9Auction.getListing(db, guardListing.listingId());
      check(afterReject.currentBid() == 0L && afterReject.currentBidderId() == 0L, "listing unhijacked");

      var cancelled = Phase9Auction.cancelListing(db, SELLER_ID, guardListing.listingId(), BASE_TIME + 20L);
      check("CANCELLED".equals(cancelled.status()), "seller cancel succeeds under guard");
      verifyItemConservation(db, guardSerial);
      check(totalGoldAssets(db) == goldBeforeGuard, "guarded gold conservation");
    }
    System.out.println("PASS [Scenario A] listItem(startBid=0) baseline=HIJACKED(1g,net=0g) vs guarded=BLOCKED+CANCEL_OK");
  }

  /** Scenario B: Online 0x7373 non-material listing (start_bid=0) hijack vs guard + 0x9E6C cancel. */
  private static void runScenarioBWire0x7373BaselineVsGuarded() throws Exception {
    Path dir = Files.createTempDirectory("l077-buyout-sB-");
    try (Database db = openTestDb(dir.resolve("sB.db"))) {
      seedCharacters(db, 4, 2_000_000L);
      Clock clock = Clock.fixed(Instant.ofEpochSecond(BASE_TIME), ZoneOffset.UTC);
      var sellerGame = new Phase9Endgame(db, SELLER_ID, dir.toString(), clock);

      // 1) Baseline mode on 0x7373 wire listing
      long baseSerial = 20_001L;
      insertBlade(db, SELLER_ID, 0, baseSerial);
      check(dispatchP9(sellerGame, 0x7373, "eq", 0, 0, HIGH_BUYOUT, 0, 1) == 0, "0x7373 register baseline");
      long baseListingId = scalar(db, "SELECT max(listing_id) FROM auction_listings WHERE seller_id=" + SELLER_ID);
      var baseListing = Phase9Auction.getListing(db, baseListingId);
      check(baseListing.startBid() == 0L && baseListing.buyoutPrice() == HIGH_BUYOUT,
          "0x7373 writes start_bid=0 buyout=1,000,000");

      Phase9Auction.placeBid(db, ATTACKER_ID, baseListingId, 1L, BASE_TIME + 5L);
      long baseMarketId = -FULL_LISTING_OFFSET - baseListingId;
      check(dispatchP9(sellerGame, 0x9E6C, baseMarketId) != 0,
          "baseline 0x9E6C cancel blocked after 1-gold hijack");

      // 2) Guarded mode on 0x7373 wire listing
      long guardSerial = 20_002L;
      insertBlade(db, SELLER_ID, 1, guardSerial);
      long goldBefore = totalGoldAssets(db);
      check(dispatchP9(sellerGame, 0x7373, "eq", 0, 1, HIGH_BUYOUT, 0, 1) == 0, "0x7373 register guarded");
      long guardListingId = scalar(db, "SELECT max(listing_id) FROM auction_listings WHERE seller_id=" + SELLER_ID);
      expectIllegalArgument(
          () -> guardedPlaceBid(db, ATTACKER_ID, guardListingId, 1L, BASE_TIME + 5L),
          "guard must reject 1-gold hijack on 0x7373 listing");

      long guardMarketId = -FULL_LISTING_OFFSET - guardListingId;
      check(dispatchP9(sellerGame, 0x9E6C, guardMarketId) == 0,
          "guarded 0x9E6C cancel succeeds for seller");
      check("CANCELLED".equals(Phase9Auction.getListing(db, guardListingId).status()),
          "0x7373 listing cancelled cleanly");
      verifyItemConservation(db, guardSerial);
      check(totalGoldAssets(db) == goldBefore, "0x7373 guarded gold conservation");
    }
    System.out.println("PASS [Scenario B] wire 0x7373(startBid=0) baseline=HIJACKED+0x9E6C_LOCKED vs guarded=BLOCKED+0x9E6C_OK");
  }

  /** Scenario C: Normal biddable listing (startBid > 0) bidding, outbid refund, and 5% buyout preserved. */
  private static void runScenarioCNormalBiddableListingPreserved() throws Exception {
    Path dir = Files.createTempDirectory("l077-buyout-sC-");
    try (Database db = openTestDb(dir.resolve("sC.db"))) {
      seedCharacters(db, 4, 500_000L);
      long serial = 30_001L;
      insertBlade(db, SELLER_ID, 0, serial);
      long goldBefore = totalGoldAssets(db);

      var listing = Phase9Auction.listItem(db, SELLER_ID, 0, 0, 1, 100_000L, 10_000L, 1, BASE_TIME);
      expectIllegalArgument(
          () -> guardedPlaceBid(db, ATTACKER_ID, listing.listingId(), 9_999L, BASE_TIME + 5L),
          "bid below startBid rejected");

      var bid1 = guardedPlaceBid(db, ATTACKER_ID, listing.listingId(), 10_000L, BASE_TIME + 10L);
      check(bid1.currentBid() == 10_000L && bid1.currentBidderId() == ATTACKER_ID, "initial startBid accepted");

      expectIllegalArgument(
          () -> guardedPlaceBid(db, BUYER_ID, listing.listingId(), 10_000L, BASE_TIME + 15L),
          "non-incrementing bid rejected");

      var bid2 = guardedPlaceBid(db, BUYER_ID, listing.listingId(), 10_001L, BASE_TIME + 20L);
      check(bid2.currentBid() == 10_001L && bid2.currentBidderId() == BUYER_ID, "outbid +1 accepted");
      check(scalar(db, "SELECT gold FROM game_character WHERE id=" + ATTACKER_ID) == 500_000L,
          "previous bidder refunded 10,000");

      var settlement = Phase9Auction.buyout(db, 4L, listing.listingId(), BASE_TIME + 30L);
      check(settlement.fee() == 5_000L && settlement.netProceeds() == 95_000L, "5% buyout fee preserved");
      check(settlement.refundedBidderId() == BUYER_ID && settlement.refundedAmount() == 10_001L,
          "outbid buyer refunded on buyout");
      verifyItemConservation(db, serial);
      check(totalGoldAssets(db) == goldBefore, "normal bidding gold conservation");
    }
    System.out.println("PASS [Scenario C] normal startBid>0 bidding, +1 outbid refund, and 5% buyout preserved");
  }

  /** Scenario D: 32-thread concurrent bid/cancel/buyout conservation on buyout-only & biddable listings. */
  private static void runScenarioD32ThreadConcurrentBidCancelConservation() throws Exception {
    Path dir = Files.createTempDirectory("l077-buyout-sD-");
    try (Database db = openTestDb(dir.resolve("sD.db"))) {
      seedCharacters(db, 20, 2_000_000L);
      int buyoutOnlyBidWins = runBuyoutOnly32ThreadRace(db);
      int[] biddableCounts = runBiddable32ThreadRace(db);
      System.out.println("PASS [Scenario D] 32T race rounds=" + RACE_ROUNDS
          + " buyoutOnlyBidWins=" + buyoutOnlyBidWins
          + " biddableSold=" + biddableCounts[0]
          + " biddableCancelled=" + biddableCounts[1] + " busy=0");
    }
  }

  private static int runBuyoutOnly32ThreadRace(Database db) throws Exception {
    int totalBidWins = 0;
    for (int round = 0; round < RACE_ROUNDS; round++) {
      long serial = 40_000L + round;
      long listTime = BASE_TIME + round * 100L;
      long goldBefore = totalGoldAssets(db);
      insertBlade(db, SELLER_ID, round, serial);
      var listing = Phase9Auction.listItem(db, SELLER_ID, 0, round, 1, HIGH_BUYOUT, 0L, 1, listTime);
      long listingId = listing.listingId();
      AtomicInteger bidWins = new AtomicInteger();

      RoundResult res = runBarrierRound(idx -> {
        if (idx < 16) {
          guardedPlaceBid(db, 2L + idx, listingId, 1L + idx, listTime + 5L);
          bidWins.incrementAndGet();
          return true;
        }
        Phase9Auction.cancelListing(db, SELLER_ID, listingId, listTime + 10L);
        return true;
      });

      assertNoErrors(res, "Scenario D buyout-only round " + round);
      totalBidWins += bidWins.get();
      check(bidWins.get() == 0, "guarded buyout-only listing must never accept bids");
      check(res.wins() == 1, "exactly 1 seller cancel must win, got " + res.wins());
      check("CANCELLED".equals(Phase9Auction.getListing(db, listingId).status()), "status CANCELLED");
      verifyItemConservation(db, serial);
      check(totalGoldAssets(db) == goldBefore, "buyout-only 32T gold conservation");
    }
    return totalBidWins;
  }

  private static int[] runBiddable32ThreadRace(Database db) throws Exception {
    int sold = 0;
    int cancelled = 0;
    for (int round = 0; round < RACE_ROUNDS; round++) {
      long serial = 50_000L + round;
      long listTime = BASE_TIME + 10_000L + round * 100L;
      long goldBefore = totalGoldAssets(db);
      insertBlade(db, SELLER_ID, 10 + round, serial);
      var listing = Phase9Auction.listItem(db, SELLER_ID, 0, 10 + round, 1, 50_000L, 1_000L, 1, listTime);
      long listingId = listing.listingId();

      RoundResult res = runBarrierRound(idx -> {
        if (idx < 10) {
          Phase9Auction.buyout(db, 2L + idx, listingId, listTime + 15L);
          return true;
        }
        if (idx < 20) {
          Phase9Auction.cancelListing(db, SELLER_ID, listingId, listTime + 15L);
          return true;
        }
        guardedPlaceBid(db, 12L + (idx - 20), listingId, 1_000L + (idx - 19) * 100L, listTime + 5L);
        return false;
      });

      assertNoErrors(res, "Scenario D biddable round " + round);
      check(res.wins() == 1, "exactly 1 terminal winner on biddable race, got " + res.wins());
      String status = Phase9Auction.getListing(db, listingId).status();
      if ("SOLD".equals(status)) {
        sold++;
      } else {
        check("CANCELLED".equals(status), "unexpected terminal status: " + status);
        cancelled++;
      }
      verifyItemConservation(db, serial);
      check(totalGoldAssets(db) == goldBefore, "biddable 32T gold conservation");
    }
    return new int[] {sold, cancelled};
  }

  /** Simulates the exact 1-line L077_BuyoutOnlyBidGuard wiring at Phase9Auction.executeBid:L273. */
  private static Phase9Auction.Listing guardedPlaceBid(
      Database db, long bidderId, long listingId, long bidAmount, long nowSec) throws Exception {
    var listing = Phase9Auction.getListing(db, listingId);
    L077_BuyoutOnlyBidGuard.requireBiddableListing(
        listing.startBid(), listing.buyoutPrice(), listing.currentBid(), bidAmount);
    return Phase9Auction.placeBid(db, bidderId, listingId, bidAmount, nowSec);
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

  private static boolean isSqliteBusy(SQLException ex) {
    int code = ex.getErrorCode();
    String msg = ex.getMessage();
    return code == 5 || code == 6
        || (msg != null && (msg.contains("SQLITE_BUSY") || msg.contains("database is locked")));
  }

  private static void assertNoErrors(RoundResult res, String label) {
    check(res.busyErrors() == 0, label + " hit SQLITE_BUSY: " + res.busyErrors());
    check(res.unexpectedErrors() == 0, label + " unexpected errors: " + res.unexpectedErrors());
  }

  private static Database openTestDb(Path dbPath) throws Exception {
    Database db = new Database(dbPath.toString(), SoloBalance.from(new Properties()));
    initSchema(db);
    Phase9Endgame.install(db);
    Phase9Auction.installSchema(db);
    return db;
  }

  private static void initSchema(Database db) throws SQLException {
    String[] ddls = {
        "CREATE TABLE game_character (id INTEGER PRIMARY KEY, account_id INTEGER NOT NULL, name TEXT, gold INTEGER, dia INTEGER, level INTEGER DEFAULT 60, delete_at TEXT)",
        "CREATE TABLE inventory_tab_map (tab_value INTEGER PRIMARY KEY, code TEXT)",
        "INSERT INTO inventory_tab_map VALUES (0,'EQUIPMENT_TAB'),(1,'CONSUME_TAB'),(2,'QUEST_TAB'),(3,'MATERIAL_TAB'),(4,'AVATAR_TAB')",
        "CREATE TABLE character_inventory (id INTEGER PRIMARY KEY AUTOINCREMENT, character_id INTEGER, slot_key INTEGER, slot_index INTEGER, item_serial INTEGER, item_serial_hi INTEGER DEFAULT 0, item_id TEXT, item_row_id INTEGER, grade TEXT DEFAULT 'RARE', durability REAL DEFAULT 100.0, stack_count INTEGER, equipped INTEGER DEFAULT 0, tab INTEGER, enhance_level INTEGER DEFAULT 0, option_choice TEXT, expire_time TEXT)",
        "CREATE TABLE ItemInfo (row_id INTEGER PRIMARY KEY, Id TEXT, BindType TEXT, InventoryTab TEXT, MarketCategory TEXT, ItemLevel INTEGER DEFAULT 60, Grade TEXT DEFAULT 'RARE', MaxStackCount INTEGER DEFAULT 1, MaxPossessionLimit INTEGER DEFAULT 0, EquipInfo_MaxDurability REAL DEFAULT 100)",
        "CREATE TABLE track2_mail (id INTEGER PRIMARY KEY AUTOINCREMENT, owner INTEGER NOT NULL REFERENCES game_character(id) ON DELETE CASCADE, milestone INTEGER NOT NULL, title TEXT NOT NULL, message TEXT NOT NULL, sent_at INTEGER NOT NULL, gold INTEGER NOT NULL CHECK(gold>=0), item TEXT NOT NULL, quantity INTEGER NOT NULL CHECK(quantity>=0), is_read INTEGER NOT NULL DEFAULT 0, claimed INTEGER NOT NULL DEFAULT 0, deleted INTEGER NOT NULL DEFAULT 0, UNIQUE(owner,milestone))",
        "CREATE TABLE p4_mail_delivery (owner INTEGER NOT NULL, source_key TEXT NOT NULL, mail_id INTEGER NOT NULL UNIQUE, PRIMARY KEY(owner,source_key))",
        "INSERT INTO ItemInfo(row_id,Id,BindType,InventoryTab,MarketCategory,ItemLevel,Grade,MaxStackCount) VALUES (10,'Equip_Blade_01','NONE','EQUIPMENT_TAB','010101',60,'RARE',1)"
    };
    try (Connection conn = db.open(); Statement st = conn.createStatement()) {
      for (String ddl : ddls) {
        st.execute(ddl);
      }
      MailService.ensureSchema(conn);
      P12MarketAudit.ensureAuditSchema(conn);
    }
  }

  private static void seedCharacters(Database db, int count, long gold) throws SQLException {
    String sql = "INSERT INTO game_character(id,account_id,name,gold,dia,level) VALUES(?,?,?,?,1000,60)";
    try (Connection conn = db.open(); PreparedStatement stmt = conn.prepareStatement(sql)) {
      for (int id = 1; id <= count; id++) {
        stmt.setLong(1, id);
        stmt.setLong(2, id);
        stmt.setString(3, "Player_" + id);
        stmt.setLong(4, gold);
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
      stmt.setInt(2, SlotKey.of(slot));
      stmt.setInt(3, slot);
      stmt.setLong(4, serial);
      stmt.executeUpdate();
    }
  }

  private static int dispatchP9(Phase9Endgame actor, int opcode, Object... args) throws Exception {
    var shape = Phase9Wire.shapes().stream()
        .filter(entry -> entry.opcode() == opcode)
        .findFirst()
        .orElseThrow();
    var req = new Phase9Wire.Request(shape, List.of(args));
    byte[] payload = Phase9Wire.encode(req);
    Packet reply = Phase9GameplayRouter.dispatch(
        actor, signedPacket(opcode, payload), null, 1, System.nanoTime());
    check(reply != null && reply.opcode() == req.shape().response(),
        "P9 response mismatch for opcode 0x" + Integer.toHexString(opcode));
    return reply.body()[0];
  }

  private static Packet signedPacket(int opcode, byte[] body) {
    byte[] wire = Arrays.copyOf(body, body.length + 3);
    byte[] frame = new PacketWriter()
        .u16(FrameCodec.HEADER_LEN + wire.length)
        .u16(FrameCodec.HASH_NETSTREAM)
        .u16(opcode)
        .bytes(body)
        .u8(0)
        .toByteArray();
    int crc = 0;
    for (byte part : frame) {
      crc ^= (part & 255) << 8;
      for (int i = 0; i < 8; i++) {
        crc = (crc << 1 ^ ((crc & 32768) == 0 ? 0 : 0x8005)) & 65535;
      }
    }
    wire[wire.length - 2] = (byte) (crc >>> 8);
    wire[wire.length - 1] = (byte) crc;
    return new Packet(opcode, wire);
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

  @FunctionalInterface
  private interface ThrowingCheck {
    void run() throws Exception;
  }

  private static void expectIllegalArgument(ThrowingCheck action, String label) {
    try {
      action.run();
    } catch (IllegalArgumentException expected) {
      return;
    } catch (Exception unexpected) {
      throw new AssertionError(label + " threw unexpected exception: " + unexpected, unexpected);
    }
    throw new AssertionError("Expected IllegalArgumentException: " + label);
  }

  private static void check(boolean condition, String message) {
    if (!condition) {
      throw new AssertionError("L077_BuyoutOnlyBidHijackTest failed: " + message);
    }
  }
}
