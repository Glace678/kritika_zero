// 【模块职责】L092 统一防线门面端到端三线对抗压测：验证扫货限流、128 压价无遮蔽检索、双联号万倍对敲、并发抢拍与满包兜底。
// 【上下游】独立 main 入口直接压测 L092_AuctionWarfareDefenseFacade 及真实 SQLite WAL + SqliteWriteBatchEngine + Phase9Auction。
// 【线程/不变量】独占临时 SQLite 目录与独立门面实例，不触碰存量代码或正式库；全部核心红线指标强断言。
// 【修改后的验证入口】构建 server-source/build.py 后执行 java -ea org.jfzr.loadlab.L092_AuctionWarfareDefenseFacadeTest。

package org.jfzr.loadlab;

import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.Properties;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import org.jfzr.admin.SqliteWriteBatchEngine;
import org.jfzr.balance.SoloBalance;
import org.jfzr.data.Database;
import org.jfzr.data.dao.RewardInventory;
import org.jfzr.economy.EnchantService;
import org.jfzr.feature.P12MarketAudit;
import org.jfzr.feature.Phase9Auction;
import org.jfzr.feature.Phase9Auction.Settlement;
import org.jfzr.feature.Phase9Endgame;
import org.jfzr.redteam.guards.L092_AuctionRateLimitGuard;
import org.jfzr.redteam.guards.L092_AuctionSearchShieldGuard;
import org.jfzr.redteam.guards.L092_AuctionSearchShieldGuard.ProductSnapshot;
import org.jfzr.redteam.guards.L092_AuctionSearchShieldGuard.SearchFilter;
import org.jfzr.redteam.guards.L092_AuctionSearchShieldGuard.SearchView;
import org.jfzr.redteam.guards.L092_AuctionWarfareDefenseFacade;
import org.jfzr.redteam.guards.L092_AuctionWarfareDefenseFacade.BuyoutContext;
import org.jfzr.redteam.guards.L092_BuyoutAuditAndFullBagGuard;
import org.jfzr.redteam.guards.L092_BuyoutAuditAndFullBagGuard.BuyoutGuardResult;
import org.jfzr.redteam.guards.L092_PennyFloodAndWindowGuard;
import org.jfzr.redteam.guards.L092_WashTradeAntiPoisonGuard;
import org.jfzr.redteam.guards.L092_WashTradeAntiPoisonGuard.DealEvaluation;
import org.jfzr.redteam.guards.L092_WashTradeAntiPoisonGuard.DecisionCode;

public final class L092_AuctionWarfareDefenseFacadeTest {
  private static final long FIXED_EPOCH_SEC = 1_770_000_000L;
  private static final AtomicInteger ASSERTIONS = new AtomicInteger();

  private L092_AuctionWarfareDefenseFacadeTest() {}

  private static void check(boolean cond, String message) {
    if (!cond) {
      throw new AssertionError("L092_AuctionWarfareDefenseFacadeTest FAIL: " + message);
    }
    ASSERTIONS.incrementAndGet();
  }

  public static void main(String[] args) throws Exception {
    ASSERTIONS.set(0);
    Path tempDir = Files.createTempDirectory("l092-facade-warfare-");
    try {
      runLine1SniperRateLimitAndPennyFlood(tempDir);
      runLine2WashTradeAntiPoisonAndColdStart(tempDir);
      runLine3ConcurrentSearchSnipeAndFullBag(tempDir);
      System.out.println(
          "PASS L092_AuctionWarfareDefenseFacadeTest assertions=" + ASSERTIONS.get());
    } finally {
      deleteRecursively(tempDir);
    }
  }

  // =========================================================================
  // Line 1: 20 Sniper Bots Rate Limit + 128 Penny Listings Occlusion + Bounded Flood
  // =========================================================================

  private static void runLine1SniperRateLimitAndPennyFlood(Path dir) throws Exception {
    L092_PennyFloodAndWindowGuard boundedPenny =
        new L092_PennyFloodAndWindowGuard(
            L092_PennyFloodAndWindowGuard.Policy.defaults(), 64, 120L, 16);
    L092_AuctionWarfareDefenseFacade facade =
        new L092_AuctionWarfareDefenseFacade(
            new L092_AuctionRateLimitGuard(),
            new L092_AuctionSearchShieldGuard(500L),
            boundedPenny,
            new L092_WashTradeAntiPoisonGuard(L092_WashTradeAntiPoisonGuard.Config.defaults(), true));

    // 1A. 20 sniper bots hammering 0x4498 / 0x3356 / 0x7373 / 0x16B4
    int[] opcodes = {0x4498, 0x3356, 0x7373, 0x16B4};
    int throttledBots = 0;
    int totalBotDenied = 0;
    long baseMs = 100_000L;
    for (int bot = 0; bot < 20; bot++) {
      boolean botHit = false;
      int op = opcodes[bot % opcodes.length];
      for (int req = 0; req < 20; req++) {
        var d = facade.checkOpcodeRateLimit(9000L + bot, "198.51.100.99", op, baseMs + req * 8L);
        if (!d.allowed()) {
          botHit = true;
          totalBotDenied++;
        }
      }
      if (botHit) {
        throttledBots++;
      }
    }
    double triggerRate = (throttledBots * 100.0) / 20.0;
    check(throttledBots == 20, "20/20 sniper bots must be throttled, got " + throttledBots);
    check(totalBotDenied > 0, "sniper bots must have denied requests");

    // Normal player browsing at 1 req/s must have 0% false positives
    int normalAllowed = 0;
    for (int s = 0; s < 10; s++) {
      var d = facade.checkOpcodeRateLimit(1001L, "203.0.113.5", 0x4498, baseMs + s * 1000L);
      if (d.allowed()) {
        normalAllowed++;
      }
    }
    check(normalAllowed == 10, "normal player must have 0% false positives");

    // Non-auction opcode passes through freely
    check(facade.checkOpcodeRateLimit(1001L, 0x12A6, baseMs).allowed(), "non-auction opcode allowed");

    // 1B. Bounded penny flood control (1-gold spam cooldown + 500 spoofed sellers cap)
    var firstPenny = facade.checkPennyListingOrCancel(5001L, 1L, baseMs);
    var secondPenny = facade.checkPennyListingOrCancel(5001L, 1L, baseMs + 1_000L);
    var firstCancel = facade.checkPennyListingOrCancel(5001L, 1L, baseMs, true);
    var secondCancel = facade.checkPennyListingOrCancel(5001L, 1L, baseMs + 1_000L, true);
    check(firstPenny.allowed(), "first 1-gold listing allowed");
    check(!secondPenny.allowed(), "rapid 1-gold listing blocked by cooldown");
    check(firstCancel.allowed(), "first 1-gold cancel allowed");
    check(!secondCancel.allowed(), "rapid 1-gold cancel blocked by cooldown");

    for (int i = 0; i < 500; i++) {
      facade.checkPennyListingOrCancel(20_000L + i, 1L, baseMs + i * 1000L);
    }
    check(
        boundedPenny.trackedAccountCount() <= 64 + 16,
        "penny guard tracked accounts must stay bounded, got=" + boundedPenny.trackedAccountCount());

    // 1C. 128 1-gold penny listings + 129th Myth weapon -> zero occlusion via facade search
    Path dbPath = dir.resolve("line1-unoccluded.db");
    try (Database db = openSoloDb(dbPath)) {
      seedAuctionSchemaAndActors(db, 10);
      insertPennyFloodAndMythTarget(db, 128);
      try (SqliteWriteBatchEngine engine = new SqliteWriteBatchEngine(db, 10, 4)) {
        SearchFilter exactMyth =
            new SearchFilter(12, 1, "Weapon", 0, 0, 0, 0, "Weapon_Myth_Snipe", false, 0, Map.of());
        SearchView view = facade.searchAuctionReadOnly(db, engine, FIXED_EPOCH_SEC, exactMyth);
        check(view.rows().size() == 1, "129th Myth weapon must be visible despite 128 penny listings");
        ProductSnapshot myth = view.rows().getFirst();
        check("Weapon_Myth_Snipe".equals(myth.item()), "exact Myth item returned");
        check("Enchant_Myth_Atk".equals(myth.enchants().get(0)), "batch enchant loaded for Myth item");

        // All-category search also includes listing #129 without LIMIT 128 truncation
        SearchFilter allMyth =
            new SearchFilter(12, 1, "", 0, 0, 0, 0, "Weapon_Myth_Snipe", false, 0, Map.of());
        SearchView allView = facade.searchAuctionReadOnly(db, engine, FIXED_EPOCH_SEC, allMyth);
        check(allView.rows().size() == 1, "all-category search must not occlude listing #129");
      }
    }
    System.out.printf(
        "LINE1_PASS throttled_bots=%d/20 trigger_rate=%.2f%% bot_denied=%d penny_tracked=%d myth_occluded=false%n",
        throttledBots, triggerRate, totalBotDenied, boundedPenny.trackedAccountCount());
  }

  // =========================================================================
  // Line 2: Dual-Account 10,000x Wash-Trade Anti-Poison + Cold-Start Hard Block
  // =========================================================================

  private static void runLine2WashTradeAntiPoisonAndColdStart(Path dir) throws Exception {
    L092_AuctionWarfareDefenseFacade facade = new L092_AuctionWarfareDefenseFacade();
    Path dbPath = dir.resolve("line2-washtrade.db");
    try (Database db = openSoloDb(dbPath);
        Connection conn = db.open()) {
      P12MarketAudit.ensureAuditSchema(conn);

      // 2A. Cold-start extreme 10,000x wash trade with configured base price MUST hard-block!
      BuyoutContext coldStrike =
          new BuyoutContext(
              "AUCTION_BUYOUT", 1L, "Material_ColdStart_01", "LOW", 0,
              9001L, 9002L, 90010L, 90020L, 1_000_000L, 1, 100L,
              "203.0.113.10", "198.51.100.20", "dev-a", "dev-b", 10_000L);
      DealEvaluation coldEval = facade.evaluateAndAuditBuyout(conn, coldStrike);
      check(!coldEval.allowed(), "cold-start 10,000x strike must be hard-blocked");
      check(
          coldEval.decisionCode() == DecisionCode.BLOCK_EXTREME_PRICE,
          "cold-start hard-block decision must be BLOCK_EXTREME_PRICE");
      check(!coldEval.recordedToCleanBaseline(), "cold-start strike must not pollute clean baseline");

      // 2B. Seed 3 clean baseline deals at 100 gold, then 10 rounds of dual-account 10,000x attack
      for (int i = 0; i < 3; i++) {
        BuyoutContext seed =
            new BuyoutContext(
                "AUCTION_BUYOUT", 10L + i, "Material_Trash_01", "LOW", 0,
                1000L + i * 2L, 1001L + i * 2L, 10000L + i * 2L, 10001L + i * 2L,
                100L, 1, 100L, "10.0.1." + i, "10.0.2." + i, "ds-" + i, "db-" + i, 20_000L + i * 1000L);
        DealEvaluation seedEval = facade.evaluateAndAuditBuyout(conn, seed);
        check(seedEval.allowed() && seedEval.recordedToCleanBaseline(), "clean baseline seed " + i);
      }

      int blockedRounds = 0;
      for (int r = 1; r <= 10; r++) {
        long sAcc = (r % 2 == 1) ? 8001L : 8002L;
        long bAcc = (r % 2 == 1) ? 8002L : 8001L;
        BuyoutContext attack =
            new BuyoutContext(
                "AUCTION_BUYOUT", 100L + r, "Material_Trash_01", "LOW", 0,
                sAcc, bAcc, sAcc * 10, bAcc * 10, 1_000_000L, 1, 100L,
                "192.0.2.10", "198.51.100.30", "fp-a", "fp-b", 30_000L + r * 1000L);
        DealEvaluation eval = facade.evaluateAndAuditBuyout(conn, attack);
        check(!eval.allowed(), "round " + r + " 10,000x dual-account attack must be blocked");
        check(eval.referenceMedianPrice() == 100L, "median must remain unpoisoned at 100");
        blockedRounds++;
      }
      check(blockedRounds == 10, "100% (10/10) extreme wash-trade detection/block rate");

      // 2C. Composite pair detection with unresolved accountId=0 (character-ID fallback)
      BuyoutContext c1 =
          new BuyoutContext(
              "AUCTION_BUYOUT", 201L, "Material_Trash_01", "LOW", 0,
              0L, 0L, 7101L, 7102L, 120L, 1, 100L,
              "10.9.9.1", "10.9.9.1", "fp-1", "fp-2", 50_000L);
      BuyoutContext c2 =
          new BuyoutContext(
              "AUCTION_BUYOUT", 202L, "Material_Trash_01", "LOW", 0,
              0L, 0L, 7102L, 7101L, 120L, 1, 100L,
              "10.9.9.1", "10.9.9.1", "fp-2", "fp-1", 51_000L);
      check(facade.evaluateAndAuditBuyout(conn, c1).allowed(), "1st same-origin char-pair deal allowed");
      DealEvaluation c2Eval = facade.evaluateAndAuditBuyout(conn, c2);
      check(
          !c2Eval.allowed() && c2Eval.decisionCode() == DecisionCode.BLOCK_SAME_ORIGIN_WASH_TRADE,
          "2nd same-origin char-pair deal blocked via composite pair key");

      long blockedAuditRows =
          queryLong(db, "SELECT COUNT(*) FROM p12_market_audit_log WHERE blocked=1");
      check(blockedAuditRows >= 12L, "blocked audit rows persisted in p12_market_audit_log: " + blockedAuditRows);
      System.out.printf(
          "LINE2_PASS wash_blocked=%d/10 rate=100.00%% cold_start_blocked=true audit_rows=%d%n",
          blockedRounds, blockedAuditRows);
    }
  }

  // =========================================================================
  // Line 3: 20-Bot Flood Normal Search Latency + 20-Way Snipe + Full-Bag Guard
  // =========================================================================

  private static void runLine3ConcurrentSearchSnipeAndFullBag(Path dir) throws Exception {
    L092_AuctionWarfareDefenseFacade facade = new L092_AuctionWarfareDefenseFacade();
    Path dbPath = dir.resolve("line3-concurrent.db");
    try (Database db = openSoloDb(dbPath)) {
      seedAuctionSchemaAndActors(db, 25);
      insertPennyFloodAndMythTarget(db, 128);
      long snipeListingId = insertSnipeTargetListing(db, 1L, 10_000L);
      long fullBagListingId = insertSnipeTargetListing(db, 1L, 2_500L);
      fillBuyerInventory(db, 24L);

      // 3A. 20 bots flooding search while 4 normal players run 160 concurrent queries
      try (SqliteWriteBatchEngine engine = new SqliteWriteBatchEngine(db, 10, 8)) {
        AtomicBoolean stopBots = new AtomicBoolean(false);
        ExecutorService botPool = Executors.newFixedThreadPool(20);
        ExecutorService playerPool = Executors.newFixedThreadPool(4);
        List<Future<?>> botFutures = new ArrayList<>();
        try {
          SearchFilter botFilter = new SearchFilter(12, 1, "", 0, 0, 0, 0, "", false, 0, Map.of());
          for (int b = 0; b < 20; b++) {
            botFutures.add(
                botPool.submit(
                    () -> {
                      while (!stopBots.get()) {
                        try {
                          facade.searchAuctionReadOnly(db, engine, FIXED_EPOCH_SEC, botFilter);
                          Thread.sleep(3L);
                        } catch (Exception ignored) {
                          break;
                        }
                      }
                    }));
          }

          List<Double> latenciesMs = new CopyOnWriteArrayList<>();
          AtomicInteger okCount = new AtomicInteger();
          CountDownLatch done = new CountDownLatch(4);
          SearchFilter playerFilter =
              new SearchFilter(12, 1, "Weapon", 0, 0, 0, 0, "Weapon_Myth_Snipe", false, 0, Map.of());
          for (int p = 0; p < 4; p++) {
            playerPool.submit(
                () -> {
                  try {
                    for (int q = 0; q < 40; q++) {
                      long t0 = System.nanoTime();
                      SearchView view =
                          facade.searchAuctionReadOnly(db, engine, FIXED_EPOCH_SEC, playerFilter);
                      double elapsedMs = (System.nanoTime() - t0) / 1_000_000.0;
                      latenciesMs.add(elapsedMs);
                      if (view.rows().size() == 1) {
                        okCount.incrementAndGet();
                      }
                    }
                  } catch (Exception e) {
                    throw new RuntimeException(e);
                  } finally {
                    done.countDown();
                  }
                });
          }
          check(done.await(30, TimeUnit.SECONDS), "normal players finished within 30s");
          stopBots.set(true);
          for (Future<?> f : botFutures) {
            f.get(5, TimeUnit.SECONDS);
          }

          List<Double> sorted = new ArrayList<>(latenciesMs);
          Collections.sort(sorted);
          double successRate = (okCount.get() * 100.0) / 160.0;
          double p99 = sorted.get(Math.min(sorted.size() - 1, (int) Math.ceil(0.99 * sorted.size()) - 1));
          check(successRate >= 99.0, "normal search successRate must be >= 99%, got=" + successRate);
          check(p99 <= 50.0, "normal search p99 must be <= 50ms, got=" + p99);
          System.out.printf("LINE3A_SEARCH successRate=%.2f%% p99=%.2fms%n", successRate, p99);
        } finally {
          stopBots.set(true);
          botPool.shutdownNow();
          playerPool.shutdownNow();
        }
      }

      // 3B. 20-way concurrent buyout snipe via facade.executeBuyoutGuarded
      long sellerGoldBefore = queryLong(db, "SELECT gold FROM game_character WHERE id=1");
      ExecutorService snipePool = Executors.newFixedThreadPool(20);
      CountDownLatch ready = new CountDownLatch(20);
      CountDownLatch go = new CountDownLatch(1);
      List<Future<BuyoutGuardResult>> snipeResults = new ArrayList<>();
      try {
        for (int i = 0; i < 20; i++) {
          final long buyerId = 2L + i;
          snipeResults.add(
              snipePool.submit(
                  () -> {
                    ready.countDown();
                    go.await();
                    return facade.executeBuyoutGuarded(
                        db,
                        buyerId,
                        snipeListingId,
                        () -> Phase9Auction.buyout(db, buyerId, snipeListingId, FIXED_EPOCH_SEC));
                  }));
        }
        check(ready.await(10, TimeUnit.SECONDS), "all 20 snipers ready");
        go.countDown();
        int winners = 0;
        int rejections = 0;
        long winnerId = 0L;
        for (Future<BuyoutGuardResult> fut : snipeResults) {
          BuyoutGuardResult res = fut.get(15, TimeUnit.SECONDS);
          if (res.succeeded()) {
            winners++;
            winnerId = res.settlement().buyerId();
          } else {
            rejections++;
          }
        }
        check(winners == 1 && rejections == 19, "exactly 1 winner and 19 rejections, got " + winners + "/" + rejections);
        long sellerGoldAfter = queryLong(db, "SELECT gold FROM game_character WHERE id=1");
        check(sellerGoldAfter - sellerGoldBefore == 9_500L, "seller net proceeds conserved (5% fee = 500)");
        for (int i = 0; i < 20; i++) {
          long buyerId = 2L + i;
          long gold = queryLong(db, "SELECT gold FROM game_character WHERE id=" + buyerId);
          long expected = buyerId == winnerId ? 90_000L : 100_000L;
          check(gold == expected, "buyer " + buyerId + " gold mismatch: " + gold + " != " + expected);
        }
        System.out.printf("LINE3B_SNIPE winners=%d rejections=%d double_sell=0 gold_error=0%n", winners, rejections);
      } finally {
        snipePool.shutdownNow();
      }

      // 3C. Full-bag buyout via facade.executeBuyoutGuarded -> structured code, zero IllegalStateException
      long fullBuyerGoldBefore = queryLong(db, "SELECT gold FROM game_character WHERE id=24");
      BuyoutGuardResult directFull =
          facade.executeBuyoutGuarded(
              db,
              24L,
              fullBagListingId,
              () -> Phase9Auction.buyout(db, 24L, fullBagListingId, FIXED_EPOCH_SEC));
      check(!directFull.succeeded() && directFull.status() == 1, "full-bag buyout returns status=1");
      check(
          L092_BuyoutAuditAndFullBagGuard.ERR_BUYOUT_FULL_BAG.equals(directFull.errorCode()),
          "full-bag buyout errorCode=" + directFull.errorCode());
      long fullBuyerGoldAfter = queryLong(db, "SELECT gold FROM game_character WHERE id=24");
      check(fullBuyerGoldAfter == fullBuyerGoldBefore, "full-bag buyer gold untouched");
      long activeCount =
          queryLong(
              db, "SELECT COUNT(*) FROM auction_listings WHERE listing_id=" + fullBagListingId + " AND status='ACTIVE'");
      check(activeCount == 1L, "full-bag listing remains ACTIVE");

      // Wrapped IllegalStateException(RewardInventory.Full) also maps to ERR_BUYOUT_FULL_BAG
      BuyoutGuardResult wrappedFull =
          facade.executeBuyoutGuarded(
              db,
              24L,
              fullBagListingId,
              () -> {
                throw new IllegalStateException("router wrap", new RewardInventory.Full());
              });
      check(
          wrappedFull.status() == 1
              && L092_BuyoutAuditAndFullBagGuard.ERR_BUYOUT_FULL_BAG.equals(wrappedFull.errorCode()),
          "wrapped RewardInventory.Full maps to controlled business rejection");
      System.out.println("LINE3C_FULLBAG status=1 code=" + directFull.errorCode() + " illegalStateThrown=false");
    }
  }

  // =========================================================================
  // Test DB Seed Helpers (Isolated Temp SQLite)
  // =========================================================================

  private static Database openSoloDb(Path dbPath) {
    Properties props = new Properties();
    props.setProperty("singleplayer.rebalance.enabled", "true");
    Database db = new Database(dbPath.toString(), SoloBalance.from(props));
    db.applySchema();
    return db;
  }

  private static void seedAuctionSchemaAndActors(Database db, int actorCount) throws Exception {
    Phase9Endgame.install(db);
    Phase9Auction.installSchema(db);
    try (Connection conn = db.open();
        Statement st = conn.createStatement()) {
      P12MarketAudit.ensureAuditSchema(conn);
      EnchantService.ensureSchema(conn);
      st.execute(
          "CREATE TABLE IF NOT EXISTS character_inventory ("
              + "id INTEGER PRIMARY KEY AUTOINCREMENT, character_id INTEGER NOT NULL,"
              + "slot_key INTEGER NOT NULL, slot_index INTEGER NOT NULL, item_serial INTEGER NOT NULL,"
              + "item_serial_hi INTEGER NOT NULL DEFAULT 0, item_id TEXT NOT NULL, item_row_id INTEGER NOT NULL DEFAULT 0,"
              + "grade TEXT NOT NULL DEFAULT 'LOW', durability REAL NOT NULL DEFAULT 100.0,"
              + "stack_count INTEGER NOT NULL DEFAULT 1, equipped INTEGER NOT NULL DEFAULT 0,"
              + "enhance_level INTEGER NOT NULL DEFAULT 0, option_choice TEXT, expire_time TEXT,"
              + "tab INTEGER NOT NULL DEFAULT 0)");
      st.execute(
          "CREATE TABLE IF NOT EXISTS ItemInfo ("
              + "row_id INTEGER PRIMARY KEY AUTOINCREMENT, Id TEXT NOT NULL,"
              + " MarketCategory TEXT, ItemLevel INTEGER, Grade TEXT, BindType TEXT, InventoryTab TEXT,"
              + " MaxStackCount INTEGER DEFAULT 9999, MaxPossessionLimit INTEGER DEFAULT 29997)");
      st.execute(
          "INSERT INTO ItemInfo(Id,MarketCategory,ItemLevel,Grade,BindType,InventoryTab,MaxStackCount) VALUES "
              + "('Weapon_Myth_Snipe','Weapon',70,'MYTH','NONE','EQUIP_TAB',1),"
              + "('Armor_Penny_Trash','Armor',10,'LOW','NONE','EQUIP_TAB',1),"
              + "('Weapon_Snipe_Target','Weapon',70,'LEGENDARY','NONE','EQUIP_TAB',1)");
      for (int i = 1; i <= actorCount; i++) {
        st.execute(
            "INSERT OR IGNORE INTO account(id,login,password_hash) VALUES ("
                + (1000 + i) + ",'acct_" + i + "','')");
        st.execute(
            "INSERT OR IGNORE INTO game_character(id,account_id,slot_index,name,class_id,level,gold,dia) VALUES ("
                + i + "," + (1000 + i) + ",0,'Actor" + i + "',1,70,100000,0)");
      }
    }
  }

  private static void insertPennyFloodAndMythTarget(Database db, int pennyCount) throws Exception {
    try (Connection conn = db.open()) {
      conn.setAutoCommit(false);
      String sql =
          "INSERT INTO auction_listings(seller_id,item_uid,origin_uid,item_id,item_row_id,category,"
              + "grade,durability,item_level,stack_count,enhance_level,option_choice,tab,origin_slot,"
              + "buyout_price,start_bid,current_bid,current_bidder_id,fee_bps,created_at,expires_at,status) "
              + "VALUES(?,?,?,?,?,?,?,100.0,?,1,?,'',0,0,?,0,0,0,500,?,?,'ACTIVE') RETURNING listing_id";
      try (PreparedStatement ps = conn.prepareStatement(sql)) {
        for (int i = 1; i <= pennyCount; i++) {
          ps.setLong(1, 1L);
          ps.setLong(2, 10_000L + i);
          ps.setLong(3, 10_000L + i);
          ps.setString(4, "Armor_Penny_Trash");
          ps.setLong(5, 2L);
          ps.setString(6, "Armor");
          ps.setString(7, "LOW");
          ps.setInt(8, 10);
          ps.setInt(9, 0);
          ps.setLong(10, 1L);
          ps.setLong(11, FIXED_EPOCH_SEC);
          ps.setLong(12, FIXED_EPOCH_SEC + 86_400L);
          try (ResultSet rs = ps.executeQuery()) {
            rs.next();
          }
        }
        // 129th listing: high-value Myth weapon
        ps.setLong(1, 1L);
        ps.setLong(2, 99_999L);
        ps.setLong(3, 99_999L);
        ps.setString(4, "Weapon_Myth_Snipe");
        ps.setLong(5, 1L);
        ps.setString(6, "Weapon");
        ps.setString(7, "MYTH");
        ps.setInt(8, 70);
        ps.setInt(9, 15);
        ps.setLong(10, 50_000L);
        ps.setLong(11, FIXED_EPOCH_SEC);
        ps.setLong(12, FIXED_EPOCH_SEC + 86_400L);
        long mythListingId;
        try (ResultSet rs = ps.executeQuery()) {
          rs.next();
          mythListingId = rs.getLong(1);
        }
        long displayedId = -L092_AuctionSearchShieldGuard.FULL_LISTING_OFFSET - mythListingId;
        try (Statement st = conn.createStatement()) {
          st.execute(
              "INSERT INTO character_item_enchants(character_id,inventory_id,slot_index,enchant_id,"
                  + "scroll_item_id,grade,stat_key,increase_type,stat_value,relative_rate,"
                  + "market_product_id,applied_at) VALUES (1,99999,0,'Enchant_Myth_Atk','Scroll',"
                  + "'MYTH','AttackPower','PLUS',120.0,0.0," + displayedId + "," + FIXED_EPOCH_SEC + ")");
        }
      }
      conn.commit();
    }
  }

  private static long insertSnipeTargetListing(Database db, long sellerId, long buyoutPrice)
      throws Exception {
    try (Connection conn = db.open();
        PreparedStatement ps =
            conn.prepareStatement(
                "INSERT INTO auction_listings(seller_id,item_uid,origin_uid,item_id,item_row_id,category,"
                    + "grade,durability,item_level,stack_count,enhance_level,option_choice,tab,origin_slot,"
                    + "buyout_price,start_bid,current_bid,current_bidder_id,fee_bps,created_at,expires_at,status) "
                    + "VALUES(?,?,?,?,3,'Weapon','LEGENDARY',100.0,70,1,12,'',0,0,?,0,0,0,500,?,?,'ACTIVE')"
                    + " RETURNING listing_id")) {
      long uid = System.nanoTime() & 0x7FFF_FFFFL;
      ps.setLong(1, sellerId);
      ps.setLong(2, uid);
      ps.setLong(3, uid);
      ps.setString(4, "Weapon_Snipe_Target");
      ps.setLong(5, buyoutPrice);
      ps.setLong(6, FIXED_EPOCH_SEC);
      ps.setLong(7, FIXED_EPOCH_SEC + 86_400L);
      try (ResultSet rs = ps.executeQuery()) {
        rs.next();
        return rs.getLong(1);
      }
    }
  }

  private static void fillBuyerInventory(Database db, long buyerId) throws Exception {
    try (Connection conn = db.open();
        PreparedStatement ps =
            conn.prepareStatement(
                "INSERT INTO character_inventory(character_id,tab,slot_key,slot_index,item_serial,item_id,stack_count,equipped)"
                    + " VALUES(?,0,?,?,?,'Armor_Penny_Trash',1,0)")) {
      conn.setAutoCommit(false);
      for (int slot = 0; slot < 128; slot++) {
        ps.setLong(1, buyerId);
        ps.setInt(2, slot);
        ps.setInt(3, slot);
        ps.setLong(4, 800_000L + slot);
        ps.addBatch();
      }
      ps.executeBatch();
      conn.commit();
    }
  }

  private static long queryLong(Database db, String sql) throws Exception {
    try (Connection conn = db.open();
        Statement st = conn.createStatement();
        ResultSet rs = st.executeQuery(sql)) {
      return rs.next() ? rs.getLong(1) : 0L;
    }
  }

  private static void deleteRecursively(Path root) {
    try (var stream = Files.walk(root)) {
      stream.sorted((a, b) -> b.compareTo(a)).forEach(p -> p.toFile().delete());
    } catch (Exception ignored) {
      // Best-effort temp cleanup.
    }
  }
}
