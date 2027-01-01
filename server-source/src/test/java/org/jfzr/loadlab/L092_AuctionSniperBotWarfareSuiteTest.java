// 【职责】提供 L092 拍卖行三线对抗压测与 5 颗防线胶囊的统一聚合回归入口。
// 【上下游】依次驱动 5 份既有 L092 测试类，并在隔离临时 SQLite 库与虚拟时钟下验证关键经济与防遮蔽不变量。
// 【线程/不变量】每个实弹用例独占临时库并在 finally 清理静态引用与临时目录；严守原版分类筛选、排序及 5% 交易税率契约。
// 【修改后的验证入口】编译 L092_*.java 后运行 java -ea org.jfzr.loadlab.L092_AuctionSniperBotWarfareSuiteTest。

package org.jfzr.loadlab;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.Properties;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.stream.Stream;
import org.jfzr.balance.SoloBalance;
import org.jfzr.data.Database;
import org.jfzr.economy.EnchantService;
import org.jfzr.feature.P12MarketAudit;
import org.jfzr.feature.Phase9Auction;
import org.jfzr.feature.Phase9Endgame;
import org.jfzr.redteam.guards.L091_AuctionWashTradeGuard;
import org.jfzr.redteam.guards.L091_AuctionWashTradeGuard.ItemAnchorHint;
import org.jfzr.redteam.guards.L092_AuctionRateLimitGuard;
import org.jfzr.redteam.guards.L092_AuctionRateLimitGuard.AuctionOp;
import org.jfzr.redteam.guards.L092_PennyFloodAndWindowGuard;
import org.jfzr.redteam.guards.L092_PennyFloodAndWindowGuard.MarketItem;
import org.jfzr.redteam.guards.L092_PennyFloodAndWindowGuard.PageResult;
import org.jfzr.redteam.guards.L092_PennyFloodAndWindowGuard.SearchQuery;
import org.jfzr.redteam.guards.L092_WashTradeAntiPoisonGuard;
import org.jfzr.redteam.guards.L092_WashTradeAntiPoisonGuard.DealEvaluation;
import org.jfzr.redteam.guards.L092_WashTradeAntiPoisonGuard.DealRequest;
import org.jfzr.redteam.guards.L092_WashTradeAntiPoisonGuard.DecisionCode;
import org.jfzr.util.SlotKey;

public final class L092_AuctionSniperBotWarfareSuiteTest {
  private static final long BASE_EPOCH_SEC = 1_750_000_000L;
  private static final long ONE_DAY_MS = 86_400_000L;
  private static final String JUNK_WEAPON = "Weapon_Suite_Penny_Junk";
  private static final String MYTH_WEAPON = "Weapon_Suite_Myth_Edge";
  private static final String ARMOR_ITEM = "Armor_Suite_Plate_01";
  private static int suiteAssertions;

  private L092_AuctionSniperBotWarfareSuiteTest() {}

  public static void main(String[] args) throws Exception {
    suiteAssertions = 0;
    runAllExistingL092SubSuites();
    verifyPennyFloodDoesNotOccludeMythAndPreservesContracts();
    verifyColdStartHardBlockFairRepeatBuyAndBoundedClockAdvance();
    verifyTwentyBotConcurrentSnipeZeroDoubleSellAndZeroRefundDrift();
    System.out.printf(
        "PASS L092_AuctionSniperBotWarfareSuiteTest subSuites=5 extraAssertions=%d%n",
        suiteAssertions);
  }

  private static void runAllExistingL092SubSuites() throws Exception {
    L092_AuctionSniperBotWarfareTest.main(new String[0]);
    L092_AuctionSniperBotWarfareTest_PR1242.main(new String[0]);
    L092_AuctionSniperBotWarfareTest_PR1252.main(new String[0]);
    L092_AuctionSniperBotWarfareTest_PR1259.main(new String[0]);
    L092_AuctionSniperBotWarfareTest_PR1260.main(new String[0]);
  }

  private static void verifyPennyFloodDoesNotOccludeMythAndPreservesContracts() throws Exception {
    Path dir = Files.createTempDirectory("l092-suite-occlusion-");
    try (Database db = openSoloDb(dir.resolve("occlusion.db"))) {
      seedAuctionSchema(db, 6);
      EnchantService.installDefaultDatabase(db);
      seedPennyFloodAndMyth(db);
      L092_PennyFloodAndWindowGuard guard = new L092_PennyFloodAndWindowGuard();
      try (Connection conn = db.open()) {
        assertMythVisibleAndFiltersMatch(conn, guard);
        assertSortingAndVanillaTaxContracts(conn, guard);
      }
    } finally {
      EnchantService.installDefaultDatabase(null);
      deleteRecursively(dir);
    }
  }

  private static void seedPennyFloodAndMyth(Database db) throws Exception {
    long serial = 70_000L;
    for (int bot = 1; bot <= 4; bot++) {
      for (int slot = 0; slot < 32; slot++) {
        insertEquipRow(db, bot, slot, serial++, JUNK_WEAPON, 100L, "LOW", 0, null);
        Phase9Auction.listItem(db, bot, 0, slot, 1, 1L, 0L, 1, BASE_EPOCH_SEC);
      }
    }
    insertEquipRow(db, 5L, 0, 990_129L, MYTH_WEAPON, 101L, "MYTH", 12, "AttackPower=360");
    Phase9Auction.Listing myth =
        Phase9Auction.listItem(db, 5L, 0, 0, 1, 500_000L, 0L, 1, BASE_EPOCH_SEC);
    check(myth.listingId() == 129L, "MYTH 武器应为第 129 号拍品, 实际=" + myth.listingId());

    insertEquipRow(db, 5L, 1, 990_130L, ARMOR_ITEM, 102L, "RARE", 5, "DefensePower=120");
    Phase9Auction.listItem(db, 5L, 0, 1, 1, 25_000L, 0L, 1, BASE_EPOCH_SEC);
  }

  private static void assertMythVisibleAndFiltersMatch(
      Connection conn, L092_PennyFloodAndWindowGuard guard) throws Exception {
    SearchQuery exactMyth =
        new SearchQuery(
            24, 1, "Weapon", 5, 60, 75, 12, MYTH_WEAPON, 0, Map.of("AttackPower", 300.0f), false);
    PageResult exactRes =
        guard.queryUnoccludedFullListings(conn, false, 6L, BASE_EPOCH_SEC, exactMyth);
    check(exactRes.totalMatched() == 1 && exactRes.rows().size() == 1, "128 条 1 金币挂单不得遮蔽第 129 条 MYTH 武器");
    MarketItem found = exactRes.rows().getFirst();
    check(MYTH_WEAPON.equals(found.item()) && found.price() == 500_000L, "第 129 条 MYTH 武器价格与名称契约匹配");

    SearchQuery weaponOnly =
        new SearchQuery(24, 1, "Weapon", 0, 0, 0, 0, "", 1, Map.of(), false);
    PageResult weaponRes =
        guard.queryUnoccludedFullListings(conn, false, 6L, BASE_EPOCH_SEC, weaponOnly);
    check(weaponRes.totalMatched() == 129, "Weapon 分类筛选应恰好命中 129 条且排除 Armor");
    check(MYTH_WEAPON.equals(weaponRes.rows().getFirst().item()), "价格降序排序首页首条应为 500,000 金币 MYTH 武器");

    SearchQuery armorOnly =
        new SearchQuery(24, 1, "Armor", 0, 0, 0, 0, "", 0, Map.of(), false);
    PageResult armorRes =
        guard.queryUnoccludedFullListings(conn, false, 6L, BASE_EPOCH_SEC, armorOnly);
    check(armorRes.totalMatched() == 1 && ARMOR_ITEM.equals(armorRes.rows().getFirst().item()),
        "Armor 分类筛选契约保持一致");
  }

  private static void assertSortingAndVanillaTaxContracts(
      Connection conn, L092_PennyFloodAndWindowGuard guard) throws Exception {
    SearchQuery levelDesc =
        new SearchQuery(24, 1, "Weapon", 0, 0, 0, 0, "", 3, Map.of(), false);
    PageResult levelRes =
        guard.queryUnoccludedFullListings(conn, false, 6L, BASE_EPOCH_SEC, levelDesc);
    check(MYTH_WEAPON.equals(levelRes.rows().getFirst().item()), "等级降序排序首位应为 70 级 MYTH 武器");

    SearchQuery priceAscPage6 =
        new SearchQuery(24, 6, "Weapon", 0, 0, 0, 0, "", 0, Map.of(), false);
    PageResult ascPage6 =
        guard.queryUnoccludedFullListings(conn, false, 6L, BASE_EPOCH_SEC, priceAscPage6);
    check(ascPage6.totalPages() == 6 && ascPage6.rows().size() == 9, "价格升序分页总数与末页条数契约正确");
    check(MYTH_WEAPON.equals(ascPage6.rows().getLast().item()), "价格升序末条应为最高价 MYTH 武器");

    check(Phase9Auction.feeBps() == 500, "原版拍卖行税率契约必须保持 500 bps (5%)");
    check(Phase9Auction.calculateFee(500_000L, Phase9Auction.feeBps()) == 25_000L,
        "500,000 金币原版 5% 税额必须为 25,000");
  }

  private static void verifyColdStartHardBlockFairRepeatBuyAndBoundedClockAdvance()
      throws Exception {
    verifyL091ColdStartHardBlockAndFiveFairRepeatBuys();
    verifyL092WashGuardColdStartFairRepeatAnd24hReset();
    verifyRateLimitGuard24hBoundedMapEviction();
  }

  private static void verifyL091ColdStartHardBlockAndFiveFairRepeatBuys() throws Exception {
    Path dir = Files.createTempDirectory("l092-suite-coldstart-");
    L091_AuctionWashTradeGuard.clearConcentrationState();
    try (Database db = openSoloDb(dir.resolve("coldstart.db"));
        Connection conn = db.open()) {
      P12MarketAudit.ensureAuditSchema(conn);
      ItemAnchorHint anchor = new ItemAnchorHint("LOW", 0, 100L);
      boolean coldStartHardBlocked = false;
      try {
        L091_AuctionWashTradeGuard.guardAuctionDeal(
            conn, "AUCTION_BUYOUT", 10_001L, 101L, 201L, "Material_ColdStart_Ore",
            1_000_000L, 1, BASE_EPOCH_SEC, true, anchor);
      } catch (P12MarketAudit.AbnormalPriceBlockedException blocked) {
        coldStartHardBlocked = blocked.deviationRatio() >= 10_000.0;
      }
      check(coldStartHardBlocked, "冷启动 0 历史下 10,000x 对敲必须立即硬拦截");

      for (int i = 1; i <= 5; i++) {
        L091_AuctionWashTradeGuard.Evaluation fair =
            L091_AuctionWashTradeGuard.guardAuctionDeal(
                conn, "AUCTION_BUYOUT", 10_100L + i, 101L, 201L, "Material_ColdStart_Ore",
                100L, 1, BASE_EPOCH_SEC + i * 5L, true, anchor);
        check(!fair.blocked() && fair.verdict() == L091_AuctionWashTradeGuard.Verdict.ALLOW,
            "1.0x 公允价第 " + i + " 笔正常复购必须零误杀放行");
      }
    } finally {
      L091_AuctionWashTradeGuard.clearConcentrationState();
      deleteRecursively(dir);
    }
  }

  private static void verifyL092WashGuardColdStartFairRepeatAnd24hReset() {
    L092_WashTradeAntiPoisonGuard washGuard = new L092_WashTradeAntiPoisonGuard();
    long nowMs = BASE_EPOCH_SEC * 1000L;

    // 冷启动同源对敲 10,000x：首笔不污染基线，次笔立即硬拦截
    DealEvaluation wash1 =
        washGuard.validateAndRecordDeal(
            new DealRequest(
                "AUCTION_BUYOUT", 20_001L, "Material_Cold_Wash", "LOW", 0,
                901L, 902L, 9010L, 9020L, 1_000_000L, 1, 100L,
                "198.51.100.8", "198.51.100.8", "fp-w1", "fp-w2", nowMs));
    DealEvaluation wash2 =
        washGuard.validateAndRecordDeal(
            new DealRequest(
                "AUCTION_BUYOUT", 20_002L, "Material_Cold_Wash", "LOW", 0,
                902L, 901L, 9020L, 9010L, 1_000_000L, 1, 100L,
                "198.51.100.8", "198.51.100.8", "fp-w2", "fp-w1", nowMs + 1_000L));
    check(!wash1.recordedToCleanBaseline(), "冷启动 10,000x 异常成交不得污染干净参考价基线");
    check(!wash2.allowed() && wash2.decisionCode() == DecisionCode.BLOCK_SAME_ORIGIN_WASH_TRADE,
        "冷启动 10,000x 同源对敲必须触发硬拦截");
    check(washGuard.cleanSampleCount("Material_Cold_Wash", "LOW", 0) == 0,
        "冷启动对敲后干净样本数保持为 0");

    // 1.0x 公允价 5 笔正常复购零误杀
    for (int i = 0; i < 5; i++) {
      long sellerAcc = 3000L + i;
      DealEvaluation fair =
          washGuard.validateAndRecordDeal(
              new DealRequest(
                  "AUCTION_BUYOUT", 21_000L + i, "Material_Fair_Item", "LOW", 0,
                  sellerAcc, 4000L, sellerAcc * 10L, 40_000L, 100L, 1, 100L,
                  "10.1.0." + i, "10.2.0.1", "fp-s-" + i, "fp-buyer", nowMs + 5_000L + i * 1_000L));
      check(fair.allowed(), "L092 防投毒胶囊 1.0x 公允价第 " + (i + 1) + " 笔正常复购零误杀");
    }

    // 推进时钟 24h，验证滑动窗重置且干净价格窗口有界（<= windowSize=20）
    long after24h = nowMs + ONE_DAY_MS;
    DealEvaluation resetPair =
        washGuard.validateAndRecordDeal(
            new DealRequest(
                "AUCTION_BUYOUT", 22_001L, "Material_Fair_Item", "LOW", 0,
                3000L, 4000L, 30_000L, 40_000L, 100L, 1, 100L,
                "10.1.0.0", "10.2.0.1", "fp-s-0", "fp-buyer", after24h));
    check(resetPair.allowed() && resetPair.pairDealCount() == 1, "推进 24h 时钟后对敲滑动窗应重置为 1");
    check(washGuard.cleanSampleCount("Material_Fair_Item", "LOW", 0) <= 20,
        "干净价格样本窗受有界上限约束");
  }

  private static void verifyRateLimitGuard24hBoundedMapEviction() {
    L092_AuctionRateLimitGuard.Config boundedCfg =
        new L092_AuctionRateLimitGuard.Config(
            L092_AuctionRateLimitGuard.Config.standard().accountLimits(),
            L092_AuctionRateLimitGuard.Config.standard().ipOpLimits(),
            L092_AuctionRateLimitGuard.Config.standard().ipAggregateLimit(),
            60_000L, 64, 32, 16);
    L092_AuctionRateLimitGuard rateGuard = new L092_AuctionRateLimitGuard(boundedCfg, null);
    long startMs = BASE_EPOCH_SEC * 1000L;
    for (int i = 0; i < 400; i++) {
      rateGuard.tryAcquire("flood_acct_" + i, "192.0.2." + (i % 150), AuctionOp.SEARCH, startMs + i);
    }
    check(rateGuard.trackedAccountCount() <= 80, "账号限流 Map 必须保持有界");
    check(rateGuard.trackedIpCount() <= 48, "IP 限流 Map 必须保持有界");

    int evicted = rateGuard.evictIdle(startMs + ONE_DAY_MS);
    check(evicted > 0, "推进 24h 时钟后应回收全部空闲限流桶");
    check(rateGuard.trackedAccountCount() == 0 && rateGuard.trackedIpCount() == 0,
        "24h 时钟推进清理后账号与 IP Map 应完全归零");
  }

  private static void verifyTwentyBotConcurrentSnipeZeroDoubleSellAndZeroRefundDrift()
      throws Exception {
    Path dir = Files.createTempDirectory("l092-suite-snipe20-");
    try (Database db = openSoloDb(dir.resolve("snipe20.db"))) {
      seedAuctionSchema(db, 21);
      long sellerGoldBefore = queryLong(db, "SELECT gold FROM game_character WHERE id=1");
      insertEquipRow(db, 1L, 0, 888_001L, MYTH_WEAPON, 101L, "MYTH", 12, "AttackPower=360");
      Phase9Auction.Listing listing =
          Phase9Auction.listItem(db, 1L, 0, 0, 1, 10_000L, 0L, 1, BASE_EPOCH_SEC);

      SnipeOutcome outcome = raceTwentyBuyers(db, listing.listingId());
      assertSnipeConservation(db, listing.listingId(), sellerGoldBefore, outcome);
    } finally {
      deleteRecursively(dir);
    }
  }

  private record SnipeOutcome(int winners, int rejections, long winnerId) {}

  private static SnipeOutcome raceTwentyBuyers(Database db, long listingId) throws Exception {
    CountDownLatch ready = new CountDownLatch(20);
    CountDownLatch fire = new CountDownLatch(1);
    ExecutorService pool = Executors.newFixedThreadPool(20);
    AtomicInteger winners = new AtomicInteger();
    AtomicInteger rejections = new AtomicInteger();
    List<Future<Long>> futures = new ArrayList<>();
    try {
      for (int id = 2; id <= 21; id++) {
        final long buyerId = id;
        futures.add(
            pool.submit(
                () -> {
                  ready.countDown();
                  fire.await();
                  try {
                    Phase9Auction.buyout(db, buyerId, listingId, BASE_EPOCH_SEC + 5L);
                    winners.incrementAndGet();
                    return buyerId;
                  } catch (Exception rejected) {
                    rejections.incrementAndGet();
                    return -1L;
                  }
                }));
      }
      check(ready.await(10, TimeUnit.SECONDS), "20 机器人发令就绪");
      fire.countDown();
      long winnerId = -1L;
      for (Future<Long> future : futures) {
        long candidate = future.get(30, TimeUnit.SECONDS);
        if (candidate > 0L) {
          winnerId = candidate;
        }
      }
      return new SnipeOutcome(winners.get(), rejections.get(), winnerId);
    } finally {
      pool.shutdownNow();
    }
  }

  private static void assertSnipeConservation(
      Database db, long listingId, long sellerGoldBefore, SnipeOutcome outcome) throws Exception {
    check(outcome.winners() == 1, "20 机器人并发抢拍必须恰好 1 胜, 实际=" + outcome.winners());
    check(outcome.rejections() == 19, "20 机器人并发抢拍必须恰好 19 拒, 实际=" + outcome.rejections());
    check(outcome.winnerId() >= 2L && outcome.winnerId() <= 21L, "胜者角色 ID 合法");

    long expectedFee = Phase9Auction.calculateFee(10_000L, Phase9Auction.feeBps());
    check(expectedFee == 500L, "10,000 金币 5% 税额应为 500");
    check(queryLong(db, "SELECT gold FROM game_character WHERE id=1") == sellerGoldBefore + 9_500L,
        "卖家实得金币应严格等于扣 5% 税净额");
    check(queryLong(db, "SELECT count(*) FROM auction_listings WHERE listing_id=? AND status='SOLD'",
        listingId) == 1L, "拍品状态必须为 SOLD");

    for (long id = 2L; id <= 21L; id++) {
      long actualGold = queryLong(db, "SELECT gold FROM game_character WHERE id=?", id);
      long expectedGold = id == outcome.winnerId() ? 90_000L : 100_000L;
      check(actualGold == expectedGold, "买家 " + id + " 金币零退款误差: expected=" + expectedGold + " actual=" + actualGold);
    }
    long totalItems =
        queryLong(
            db,
            "SELECT count(*) FROM character_inventory WHERE character_id BETWEEN 2 AND 21 AND item_id=?",
            MYTH_WEAPON);
    check(totalItems == 1L, "20 机器人并发抢拍全员背包中拍品总数必须严格为 1（零双卖）");
  }

  private static Database openSoloDb(Path dbPath) {
    Properties props = new Properties();
    props.setProperty("singleplayer.rebalance.enabled", "true");
    return new Database(dbPath.toString(), SoloBalance.from(props));
  }

  private static void seedAuctionSchema(Database db, int actorCount) throws Exception {
    db.applySchema();
    Phase9Endgame.install(db);
    Phase9Auction.installSchema(db);
    try (Connection conn = db.open()) {
      EnchantService.ensureSchema(conn);
    }
    exec(db, "CREATE TABLE IF NOT EXISTS ItemInfo ("
        + "row_id INTEGER PRIMARY KEY, Id TEXT, MarketCategory TEXT, ItemLevel INTEGER,"
        + " Grade TEXT, BindType TEXT, InventoryTab TEXT)");
    exec(db, "INSERT OR REPLACE INTO ItemInfo(row_id,Id,MarketCategory,ItemLevel,Grade,BindType,InventoryTab) VALUES "
        + "(100,'" + JUNK_WEAPON + "','Weapon',10,'LOW','NONE','EQUIP_TAB'),"
        + "(101,'" + MYTH_WEAPON + "','Weapon',70,'MYTH','NONE','EQUIP_TAB'),"
        + "(102,'" + ARMOR_ITEM + "','Armor',65,'RARE','NONE','EQUIP_TAB')");
    exec(db, "CREATE TABLE IF NOT EXISTS character_inventory ("
        + "id INTEGER PRIMARY KEY AUTOINCREMENT, character_id INTEGER NOT NULL,"
        + "slot_key INTEGER NOT NULL, slot_index INTEGER NOT NULL, item_serial INTEGER NOT NULL,"
        + "item_serial_hi INTEGER DEFAULT 0, item_id TEXT NOT NULL, item_row_id INTEGER DEFAULT 0,"
        + "grade TEXT DEFAULT 'LOW', durability REAL DEFAULT 100.0, stack_count INTEGER DEFAULT 1,"
        + "equipped INTEGER DEFAULT 0, enhance_level INTEGER NOT NULL DEFAULT 0,"
        + "option_choice TEXT, expire_time TEXT, tab INTEGER NOT NULL DEFAULT 0)");
    for (int i = 1; i <= actorCount; i++) {
      exec(db, "INSERT OR IGNORE INTO account(id,login,password_hash) VALUES (" + i + ",'suite_acc_" + i + "','')");
      exec(db, "INSERT OR IGNORE INTO game_character(id,account_id,slot_index,name,class_id,level,gold,dia) VALUES "
          + "(" + i + "," + i + ",0,'SuiteHero_" + i + "',1,70,100000,1000)");
    }
  }

  private static void insertEquipRow(
      Database db, long charId, int slot, long serial, String itemId, long rowId,
      String grade, int enhance, String optionChoice) throws Exception {
    String sql =
        "INSERT INTO character_inventory(character_id,slot_key,slot_index,item_serial,"
            + "item_serial_hi,item_id,item_row_id,grade,durability,stack_count,equipped,"
            + "enhance_level,option_choice,tab) VALUES(?,?,?,?,0,?,?,?,100.0,1,0,?,?,0)";
    try (Connection conn = db.open(); PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setLong(1, charId);
      ps.setInt(2, SlotKey.of(slot));
      ps.setInt(3, slot);
      ps.setLong(4, serial);
      ps.setString(5, itemId);
      ps.setLong(6, rowId);
      ps.setString(7, grade);
      ps.setInt(8, enhance);
      ps.setString(9, optionChoice);
      ps.executeUpdate();
    }
  }

  private static void exec(Database db, String sql) throws Exception {
    try (Connection conn = db.open(); Statement st = conn.createStatement()) {
      st.execute(sql);
    }
  }

  private static long queryLong(Database db, String sql, Object... args) throws Exception {
    try (Connection conn = db.open(); PreparedStatement ps = conn.prepareStatement(sql)) {
      for (int i = 0; i < args.length; i++) {
        ps.setObject(i + 1, args[i]);
      }
      try (ResultSet rs = ps.executeQuery()) {
        return rs.next() ? rs.getLong(1) : 0L;
      }
    }
  }

  private static void deleteRecursively(Path root) throws IOException {
    if (root == null || !Files.exists(root)) {
      return;
    }
    try (Stream<Path> walk = Files.walk(root)) {
      List<Path> paths = walk.sorted(Comparator.reverseOrder()).toList();
      for (Path p : paths) {
        Files.deleteIfExists(p);
      }
    }
  }

  private static void check(boolean cond, String label) {
    suiteAssertions++;
    if (!cond) {
      throw new AssertionError("L092_AuctionSniperBotWarfareSuiteTest failed: " + label);
    }
  }
}
