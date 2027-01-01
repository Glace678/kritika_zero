// 【职责】提供 L092 拍卖检索防护胶囊的独立单元测试与三线扫货机器人实弹对抗压测套件。
// 【上下游】驱动 Phase9GameplayRouter 基线路径、L092_AuctionSearchShieldGuard 防护路径与 Phase9Auction/AuctionEscrow 成交路径。
// 【线程模型与不变量】使用独立临时 WAL SQLite 库；验证只读隔离 p99<=50ms、成功率>=99% 以及 20 路秒拍零双卖零退款误差。
// 【修改后的验证入口】编译后执行 org.jfzr.loadlab.L092_AuctionSniperBotWarfareTest 或 org.jfzr.loadlab.AuctionSniperBotWarfareTest。

package org.jfzr.loadlab;

import java.nio.charset.StandardCharsets;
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
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Properties;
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
import org.jfzr.economy.EnchantService;
import org.jfzr.economy.TradeModels;
import org.jfzr.economy.zenith.AuctionEscrow;
import org.jfzr.feature.Phase9Auction;
import org.jfzr.feature.Phase9Endgame;
import org.jfzr.feature.Phase9GameplayRouter;
import org.jfzr.protocol.FrameCodec;
import org.jfzr.protocol.OpcodeHash;
import org.jfzr.protocol.Packet;
import org.jfzr.protocol.PacketReader;
import org.jfzr.protocol.PacketWriter;
import org.jfzr.protocol.Phase9Wire;
import org.jfzr.redteam.guards.L092_AuctionSearchShieldGuard;
import org.jfzr.redteam.guards.L092_AuctionSearchShieldGuard.Metrics;
import org.jfzr.redteam.guards.L092_AuctionSearchShieldGuard.ProductSnapshot;
import org.jfzr.redteam.guards.L092_AuctionSearchShieldGuard.SearchFilter;
import org.jfzr.redteam.guards.L092_AuctionSearchShieldGuard.SearchView;
import org.jfzr.redteam.guards.L092_PennyFloodAndWindowGuard;
import org.jfzr.util.SlotKey;

/**
 * L092 unit test + three-line adversarial sniper-bot warfare suite:
 * - Unit tests: batch enchant equivalence, filter/sort/page equivalence, snapshot cache + category invalidation + TTL, read-only opcodes.
 * - Line 1: Baseline unshielded 20-bot sub-10ms storm measuring write-lock serialization degradation.
 * - Line 2: Shielded 20-bot sub-10ms storm via L092_AuctionSearchShieldGuard (normal player success >= 99%, p99 <= 50ms).
 * - Line 3: 20-way concurrent flash-snipe on both Phase9Auction.buyout and AuctionEscrow.settle under active read storm (0 double-sell, 0 refund error).
 */
public final class L092_AuctionSniperBotWarfareTest_PR1260 {
  private static final long FIXED_EPOCH_SEC = 1_740_000_000L;
  private static final int SNIPER_BOT_COUNT = 20;
  private static final int NORMAL_PLAYER_THREADS = 4;
  private static final int NORMAL_QUERIES_PER_PLAYER = 40;
  private static final long BOT_POLL_INTERVAL_MS = 3L;
  private static final int SEEDED_LISTINGS = 128;
  private static final AtomicInteger ASSERTIONS = new AtomicInteger();

  private record DecodedProduct(
      long id,
      String seller,
      String category,
      String item,
      int level,
      int stock,
      int grade,
      int enhanceLevel,
      Map<Integer, String> enchants,
      long price) {}

  private record Decoded004F(int totalPages, List<DecodedProduct> products) {}

  private record LatencyStats(
      int total, int succeeded, double successRate, double p50Ms, double p95Ms, double p99Ms, double maxMs) {}

  private L092_AuctionSniperBotWarfareTest_PR1260() {}

  public static void main(String[] args) throws Exception {
    ASSERTIONS.set(0);
    testReadOnlyOpcodeClassification();
    testBatchEnchantEquivalence();
    testFilterSortAndPaginationEquivalence();
    testSnapshotCacheInvalidationAndTtl();
    testUnoccludedMythSearchAndSingleBatchEnchant();
    testBoundedLruCacheEviction();

    LatencyStats baseline = runLine1BaselineUnshieldedStorm();
    LatencyStats shielded = runLine2ShieldedStorm();
    runLine3ConcurrentFlashSnipeWarfare();

    System.out.printf(
        "SUMMARY_COMPARE baseline_p99=%.2fms shielded_p99=%.2fms speedup=%.2fx assertions=%d%n",
        baseline.p99Ms(),
        shielded.p99Ms(),
        baseline.p99Ms() / Math.max(0.01, shielded.p99Ms()),
        ASSERTIONS.get());
    System.out.printf("PASS L092_AuctionSniperBotWarfareTest assertions=%d%n", ASSERTIONS.get());
  }

  private static void check(boolean cond, String msg) {
    if (!cond) {
      throw new AssertionError("FAIL: " + msg);
    }
    ASSERTIONS.incrementAndGet();
  }

  // ==================== Unit Test 1: Read-Only Opcode Classification ====================

  private static void testReadOnlyOpcodeClassification() {
    check(L092_AuctionSearchShieldGuard.shouldSkipObserveWrite(0x4498), "0x4498 is read-only");
    check(L092_AuctionSearchShieldGuard.shouldSkipObserveWrite(0x3894), "0x3894 is read-only");
    check(L092_AuctionSearchShieldGuard.shouldSkipObserveWrite(0xB1CA), "0xB1CA is read-only");
    check(L092_AuctionSearchShieldGuard.shouldSkipObserveWrite(0x5D37), "0x5D37 is read-only");
    check(!L092_AuctionSearchShieldGuard.shouldSkipObserveWrite(0x7373), "0x7373 is mutating");
    check(!L092_AuctionSearchShieldGuard.shouldSkipObserveWrite(0x3356), "0x3356 is mutating");
    check(!L092_AuctionSearchShieldGuard.shouldSkipObserveWrite(0x9E6C), "0x9E6C is mutating");
    System.out.println("UNIT_PASS testReadOnlyOpcodeClassification");
  }

  // ==================== Unit Test 2: Batch Enchant Equivalence ====================

  private static void testBatchEnchantEquivalence() throws Exception {
    Path dir = Files.createTempDirectory("l092-unit-enchant-");
    try (Database db = openSoloDb(dir.resolve("enchant.db"))) {
      seedBaseSchemaAndActors(db, 2);
      List<Long> productIds = new ArrayList<>();
      try (Connection conn = db.open();
          Statement st = conn.createStatement()) {
        st.execute(
            "CREATE TABLE IF NOT EXISTS economy_escrow_enchants ("
                + "item_uid INTEGER NOT NULL, slot_index INTEGER NOT NULL,"
                + " enchant_id TEXT NOT NULL, market_product_id INTEGER NOT NULL DEFAULT 0)");
        for (int i = 1; i <= 12; i++) {
          long pid = -L092_AuctionSearchShieldGuard.FULL_LISTING_OFFSET - i;
          productIds.add(pid);
          if (i % 3 != 0) {
            st.execute(
                "INSERT INTO character_item_enchants(character_id,inventory_id,slot_index,"
                    + "enchant_id,scroll_item_id,grade,stat_key,increase_type,stat_value,"
                    + "relative_rate,market_product_id,applied_at) VALUES "
                    + "(1," + (1000 + i) + ",0,'Enchant_Atk_" + i + "','Scroll','RARE','AttackPower','PLUS',50.0,0.0,"
                    + pid + "," + FIXED_EPOCH_SEC + ")");
          }
          if (i % 2 == 0) {
            st.execute(
                "INSERT INTO character_item_enchants(character_id,inventory_id,slot_index,"
                    + "enchant_id,scroll_item_id,grade,stat_key,increase_type,stat_value,"
                    + "relative_rate,market_product_id,applied_at) VALUES "
                    + "(1," + (1000 + i) + ",1,'Enchant_Crit_" + i + "','Scroll','HIGH','CriticalRate','PLUS',9.5,0.0,"
                    + pid + "," + FIXED_EPOCH_SEC + ")");
          }
          if (i % 4 == 0) {
            // Overlap slot 1 in economy_escrow_enchants to verify identical override precedence.
            st.execute(
                "INSERT INTO economy_escrow_enchants(item_uid,slot_index,enchant_id,market_product_id) VALUES "
                    + "(" + (5000 + i) + ",1,'Escrow_Crit_Override_" + i + "'," + pid + "),"
                    + "(" + (5000 + i) + ",2,'Escrow_Bonus_" + i + "'," + pid + ")");
          }
        }
      }

      try (Connection conn = db.open()) {
        Map<Long, Map<Integer, String>> batch =
            L092_AuctionSearchShieldGuard.batchLoadMarketEnchantIds(conn, productIds);
        check(batch.size() == productIds.size(), "batch map contains all requested product IDs");
        for (long pid : productIds) {
          Map<Integer, String> expected = EnchantService.loadMarketEnchantIds(conn, pid);
          Map<Integer, String> actual = batch.get(pid);
          check(expected.equals(actual), "batch enchant mismatch for pid=" + pid + " expected=" + expected + " actual=" + actual);
        }
      }
    } finally {
      deleteRecursively(dir);
    }
    System.out.println("UNIT_PASS testBatchEnchantEquivalence");
  }

  // ==================== Unit Test 3: Filter, Sort, Pagination Equivalence ====================

  private static void testFilterSortAndPaginationEquivalence() throws Exception {
    Path dir = Files.createTempDirectory("l092-unit-filter-");
    Clock clock = Clock.fixed(Instant.ofEpochSecond(FIXED_EPOCH_SEC), ZoneOffset.UTC);
    try (Database db = openSoloDb(dir.resolve("filter.db"))) {
      seedBaseSchemaAndActors(db, 2);
      seedRichAuctionDataset(db, 36);
      EnchantService.installDefaultDatabase(db);
      Phase9Endgame game = new Phase9Endgame(db, 1L, dir.toString(), clock);
      L092_AuctionSearchShieldGuard guard = new L092_AuctionSearchShieldGuard(500L);

      List<Object[]> queries =
          List.of(
              new Object[] {12, 1, "", 0, 0, 0, 0, 0, "", 0, Map.of(), 0},
              new Object[] {12, 2, "", 0, 0, 0, 0, 0, "", 1, Map.of(), 0},
              new Object[] {10, 1, "Weapon", 3, 60, 75, 5, 0, "", 2, Map.of(), 0},
              new Object[] {10, 1, "Armor", 0, 0, 0, 0, 0, "armor_plate", 3, Map.of(), 1},
              new Object[] {
                12, 1, "Weapon", 0, 0, 0, 0, 0, "", 0, Map.of("AttackPower", 120f), 0
              },
              new Object[] {
                12, 1, "", 0, 0, 0, 0, 0, "", 0, Map.of("Enchant_Atk_Rare", 0f), 0
              },
              new Object[] {6, 1, "Material", 0, 0, 0, 0, 0, "Material_Core", 0, Map.of(), 1});

      for (int q = 0; q < queries.size(); q++) {
        Object[] f = queries.get(q);
        Packet pkt = wirePacket(0x4498, f);
        Packet reply = Phase9GameplayRouter.dispatch(game, pkt, null, 1, 100L + q);
        Decoded004F baseline = decode004F(reply);
        Phase9Wire.Request req = Phase9Wire.decode(pkt);
        SearchView guarded = guard.searchReadOnly(db, null, FIXED_EPOCH_SEC, req);

        check(
            baseline.totalPages() == guarded.pages(),
            "query#" + q + " pages match: baseline=" + baseline.totalPages() + " guarded=" + guarded.pages());
        check(
            baseline.products().size() == guarded.rows().size(),
            "query#" + q + " row count match: baseline=" + baseline.products().size() + " guarded=" + guarded.rows().size());
        for (int i = 0; i < baseline.products().size(); i++) {
          DecodedProduct b = baseline.products().get(i);
          ProductSnapshot g = guarded.rows().get(i);
          check(b.id() == g.id(), "query#" + q + " row#" + i + " id match");
          check(b.price() == g.price(), "query#" + q + " row#" + i + " price match");
          check(b.level() == g.level(), "query#" + q + " row#" + i + " level match");
          check(b.grade() == g.grade(), "query#" + q + " row#" + i + " grade match");
          check(b.enhanceLevel() == g.enhanceLevel(), "query#" + q + " row#" + i + " enhance match");
          check(b.enchants().equals(g.enchants()), "query#" + q + " row#" + i + " enchants match");
        }
      }
    } finally {
      EnchantService.installDefaultDatabase(null);
      deleteRecursively(dir);
    }
    System.out.println("UNIT_PASS testFilterSortAndPaginationEquivalence");
  }

  // ==================== Unit Test 4: Snapshot Cache, Category Invalidation & TTL ====================

  private static void testSnapshotCacheInvalidationAndTtl() throws Exception {
    Path dir = Files.createTempDirectory("l092-unit-cache-");
    try (Database db = openSoloDb(dir.resolve("cache.db"))) {
      seedBaseSchemaAndActors(db, 2);
      seedRichAuctionDataset(db, 12);
      L092_AuctionSearchShieldGuard guard = new L092_AuctionSearchShieldGuard(250L);

      SearchFilter weaponFilter =
          new SearchFilter(24, 1, "Weapon", 0, 0, 0, 0, "", false, 0, Map.of());
      SearchFilter armorFilter =
          new SearchFilter(24, 1, "Armor", 0, 0, 0, 0, "", false, 0, Map.of());
      SearchFilter allFilter =
          new SearchFilter(24, 1, "", 0, 0, 0, 0, "", false, 0, Map.of());

      SearchView w1 = guard.searchReadOnly(db, null, FIXED_EPOCH_SEC, weaponFilter);
      SearchView a1 = guard.searchReadOnly(db, null, FIXED_EPOCH_SEC, armorFilter);
      SearchView all1 = guard.searchReadOnly(db, null, FIXED_EPOCH_SEC, allFilter);
      check(guard.metrics().cacheMisses() == 3L && guard.metrics().cacheHits() == 0L, "initial 3 misses");

      SearchView w2 = guard.searchReadOnly(db, null, FIXED_EPOCH_SEC, weaponFilter);
      SearchView a2 = guard.searchReadOnly(db, null, FIXED_EPOCH_SEC, armorFilter);
      check(w1.rows().equals(w2.rows()) && a1.rows().equals(a2.rows()), "cached snapshots identical");
      check(guard.metrics().cacheHits() == 2L && guard.metrics().cacheMisses() == 3L, "2 cache hits");

      // Insert a new Weapon listing and invalidate only "Weapon" category.
      insertRawListing(db, 1L, 99001L, "Weapon_Blade_01", 10L, "Weapon", "LEGENDARY", 75, 15, 7777L);
      guard.invalidateCategory("Weapon");

      // Armor cache must remain warm (cache hit), while Weapon and All reload fresh data.
      guard.searchReadOnly(db, null, FIXED_EPOCH_SEC, armorFilter);
      check(guard.metrics().cacheHits() == 3L && guard.metrics().cacheMisses() == 3L, "Armor stays cached after Weapon invalidation");

      SearchView w3 = guard.searchReadOnly(db, null, FIXED_EPOCH_SEC, weaponFilter);
      check(w3.rows().size() == w1.rows().size() + 1, "Weapon sees newly inserted listing immediately");
      check(w3.rows().stream().anyMatch(p -> p.price() == 7777L), "Weapon includes 7777 gold listing");

      SearchView all2 = guard.searchReadOnly(db, null, FIXED_EPOCH_SEC, allFilter);
      check(all2.rows().size() == all1.rows().size() + 1, "All-category snapshot invalidated by Weapon write");

      // Insert a new Armor listing without manual invalidation and verify TTL expiry refreshes it.
      insertRawListing(db, 1L, 99002L, "Armor_Plate_01", 11L, "Armor", "RARE", 70, 8, 8888L);
      Thread.sleep(280L);
      SearchView a3 = guard.searchReadOnly(db, null, FIXED_EPOCH_SEC, armorFilter);
      check(a3.rows().size() == a1.rows().size() + 1, "Armor refreshes automatically after TTL expiry");
      check(a3.rows().stream().anyMatch(p -> p.price() == 8888L), "Armor includes 8888 gold listing");
    } finally {
      deleteRecursively(dir);
    }
    System.out.println("UNIT_PASS testSnapshotCacheInvalidationAndTtl");
  }

  // ==================== Unit Test 5: Anti-Occlusion (128 Junk + #129 MYTH) & <=1 Enchant SQL ====================

  private static void testUnoccludedMythSearchAndSingleBatchEnchant() throws Exception {
    Path dir = Files.createTempDirectory("l092-unit-unoccluded-");
    try (Database db = openSoloDb(dir.resolve("unoccluded.db"))) {
      seedBaseSchemaAndActors(db, 2);
      exec(
          db,
          "INSERT OR REPLACE INTO ItemInfo(row_id,Id,MarketCategory,ItemLevel,Grade,BindType,InventoryTab,MaxStackCount) VALUES "
              + "(13,'Weapon_Penny_Junk','Weapon',10,'LOW','NONE','EQUIP_TAB',1),"
              + "(14,'Weapon_Myth_Snipe','Weapon',70,'MYTH','NONE','EQUIP_TAB',1)");
      for (int i = 1; i <= 128; i++) {
        insertRawListing(db, 1L, 70_000L + i, "Weapon_Penny_Junk", 13L, "Weapon", "LOW", 10, 0, 1L);
      }
      insertRawListing(db, 2L, 79_999L, "Weapon_Myth_Snipe", 14L, "Weapon", "MYTH", 70, 12, 500_000L);
      long mythListingId = queryLong(db, "SELECT listing_id FROM auction_listings WHERE item_id='Weapon_Myth_Snipe'");
      check(mythListingId == 129L, "MYTH weapon is listing #129, got " + mythListingId);
      long mythProductId = -L092_AuctionSearchShieldGuard.FULL_LISTING_OFFSET - mythListingId;
      exec(
          db,
          "INSERT INTO character_item_enchants(character_id,inventory_id,slot_index,enchant_id,"
              + "scroll_item_id,grade,stat_key,increase_type,stat_value,relative_rate,market_product_id,applied_at) VALUES "
              + "(2,99999,0,'Enchant_Myth_Power','Scroll','MYTH','AttackPower','PLUS',150.0,0.0,"
              + mythProductId + "," + FIXED_EPOCH_SEC + ")");

      L092_AuctionSearchShieldGuard guard = new L092_AuctionSearchShieldGuard(500L);

      // 1. Grade MYTH search must find listing #129 (fixes shield_myth_found=0).
      SearchFilter mythGradeFilter = new SearchFilter(24, 1, "Weapon", 5, 0, 0, 0, "", false, 0, Map.of());
      SearchView byGrade = guard.searchReadOnly(db, null, FIXED_EPOCH_SEC, mythGradeFilter);
      check(byGrade.rows().size() == 1 && byGrade.pages() == 1, "MYTH grade search finds 1 item");
      check("Weapon_Myth_Snipe".equals(byGrade.rows().getFirst().item()), "MYTH item matches #129");
      check("Enchant_Myth_Power".equals(byGrade.rows().getFirst().enchants().get(0)), "MYTH enchant loaded");

      // 2. Exact & substring keyword search must find listing #129.
      SearchView byExact = guard.searchReadOnly(
          db, null, FIXED_EPOCH_SEC,
          new SearchFilter(24, 1, "", 0, 0, 0, 0, "Weapon_Myth_Snipe", false, 0, Map.of()));
      check(byExact.rows().size() == 1 && byExact.rows().getFirst().id() == mythProductId, "exact keyword finds #129");
      SearchView bySub = guard.searchReadOnly(
          db, null, FIXED_EPOCH_SEC,
          new SearchFilter(24, 1, "", 0, 0, 0, 0, "myth_snipe", true, 0, Map.of()));
      check(bySub.rows().size() == 1 && bySub.rows().getFirst().id() == mythProductId, "substring keyword finds #129");

      // 3. 129-row wide search executes <= 1 batch enchant SQL query and paginates all 129 weapons cleanly.
      long enchBefore = guard.metrics().batchEnchantQueries();
      SearchView widePage1 = guard.searchReadOnly(
          db, null, FIXED_EPOCH_SEC,
          new SearchFilter(24, 1, "Weapon", 0, 0, 0, 0, "", false, 0, Map.of()));
      long enchDelta = guard.metrics().batchEnchantQueries() - enchBefore;
      check(enchDelta <= 1L, "129-row wide search enchant SQL count <= 1, actual=" + enchDelta);
      check(widePage1.rows().size() == 24 && widePage1.pages() == 6, "129 weapons -> 6 pages of 24");

      // Out-of-range page still returns exact total page count and empty rows (matches vanilla AuctionMarket.page).
      SearchView outOfRange = guard.searchReadOnly(
          db, null, FIXED_EPOCH_SEC,
          new SearchFilter(24, 99, "Weapon", 0, 0, 0, 0, "", false, 0, Map.of()));
      check(outOfRange.rows().isEmpty() && outOfRange.pages() == 6, "out-of-range page preserves totalPages=6");

      // 4. statsByProductIdReadOnly must find #129 without occlusion.
      SearchView stats = guard.statsByProductIdReadOnly(db, null, FIXED_EPOCH_SEC, mythProductId);
      check(stats.id() == mythProductId && stats.contracts() == 1 && stats.minimum() == 500_000L,
          "statsByProductIdReadOnly finds unoccluded #129");

      // 5. Delegated L092_PennyFloodAndWindowGuard compatibility facade finds #129 with batch enchants.
      L092_PennyFloodAndWindowGuard pennyGuard = new L092_PennyFloodAndWindowGuard();
      try (Connection conn = db.open()) {
        L092_PennyFloodAndWindowGuard.PageResult delegated = pennyGuard.queryUnoccludedFullListings(
            conn, false, 1L, FIXED_EPOCH_SEC,
            new L092_PennyFloodAndWindowGuard.SearchQuery(
                24, 1, "Weapon", 5, 0, 0, 12, "Weapon_Myth_Snipe", 0, Map.of(), false));
        check(delegated.rows().size() == 1 && delegated.totalMatched() == 1,
            "delegated penny guard finds #129");
        check("Enchant_Myth_Power".equals(delegated.rows().getFirst().enchants().get(0)),
            "delegated penny guard loads batch enchants");
      }
    } finally {
      deleteRecursively(dir);
    }
    System.out.println("UNIT_PASS testUnoccludedMythSearchAndSingleBatchEnchant");
  }

  // ==================== Unit Test 6: Bounded LRU Cache Eviction ====================

  private static void testBoundedLruCacheEviction() throws Exception {
    Path dir = Files.createTempDirectory("l092-unit-lru-");
    try (Database db = openSoloDb(dir.resolve("lru.db"))) {
      seedBaseSchemaAndActors(db, 2);
      seedRichAuctionDataset(db, 6);
      L092_AuctionSearchShieldGuard guard = new L092_AuctionSearchShieldGuard(5_000L);
      check(guard.maxCacheEntries() == 1024, "default maxCacheEntries == 1024");
      for (int i = 0; i < 1200; i++) {
        SearchFilter f = new SearchFilter(12, 1, "", 0, 0, 0, 0, "scan_kw_" + i, true, 0, Map.of());
        guard.searchReadOnly(db, null, FIXED_EPOCH_SEC, f);
      }
      check(guard.cacheSize() == 1024, "LRU cache bounded at 1024 entries, actual=" + guard.cacheSize());
      check(Phase9Auction.feeBps() == 500, "vanilla 5% auction fee unchanged");
    } finally {
      deleteRecursively(dir);
    }
    System.out.println("UNIT_PASS testBoundedLruCacheEviction");
  }

  // ==================== Line 1: Baseline Unshielded 20-Bot Storm ====================

  private static LatencyStats runLine1BaselineUnshieldedStorm() throws Exception {
    Path dir = Files.createTempDirectory("l092-line1-baseline-");
    Clock clock = Clock.fixed(Instant.ofEpochSecond(FIXED_EPOCH_SEC), ZoneOffset.UTC);
    try (Database db = openSoloDb(dir.resolve("baseline.db"));
        SqliteWriteBatchEngine lane = new SqliteWriteBatchEngine(db, 10, 8)) {
      seedBaseSchemaAndActors(db, SNIPER_BOT_COUNT + NORMAL_PLAYER_THREADS + 2);
      seedRichAuctionDataset(db, SEEDED_LISTINGS);
      EnchantService.installDefaultDatabase(db);

      AtomicBoolean running = new AtomicBoolean(true);
      ExecutorService bots = Executors.newFixedThreadPool(SNIPER_BOT_COUNT);
      List<Future<?>> botFutures = new ArrayList<>();
      for (int b = 0; b < SNIPER_BOT_COUNT; b++) {
        final long botId = 2L + b;
        final String cat = b % 2 == 0 ? "Weapon" : "";
        botFutures.add(
            bots.submit(
                () -> {
                  Phase9Endgame botGame = new Phase9Endgame(db, botId, dir.toString(), clock, lane);
                  Packet req = wirePacket(0x4498, 24, 1, cat, 0, 0, 0, 0, 0, "", 0, Map.of(), 0);
                  while (running.get()) {
                    try {
                      Phase9GameplayRouter.dispatch(botGame, req, null, (int) botId, System.nanoTime());
                      Thread.sleep(BOT_POLL_INTERVAL_MS);
                    } catch (InterruptedException ie) {
                      Thread.currentThread().interrupt();
                      break;
                    } catch (Exception ignored) {
                      // Contention error counted naturally by normal player metrics.
                    }
                  }
                }));
      }

      // Let bot storm saturate the write lane.
      Thread.sleep(150L);

      List<Double> latenciesMs = Collections.synchronizedList(new ArrayList<>());
      AtomicInteger succeeded = new AtomicInteger();
      int totalQueries = NORMAL_PLAYER_THREADS * NORMAL_QUERIES_PER_PLAYER;
      ExecutorService players = Executors.newFixedThreadPool(NORMAL_PLAYER_THREADS);
      CountDownLatch done = new CountDownLatch(NORMAL_PLAYER_THREADS);
      for (int p = 0; p < NORMAL_PLAYER_THREADS; p++) {
        final long playerId = 2L + SNIPER_BOT_COUNT + p;
        players.submit(
            () -> {
              try {
                Phase9Endgame playerGame = new Phase9Endgame(db, playerId, dir.toString(), clock, lane);
                Packet req = wirePacket(0x4498, 20, 1, "Weapon", 0, 0, 0, 0, 0, "", 0, Map.of(), 0);
                for (int i = 0; i < NORMAL_QUERIES_PER_PLAYER; i++) {
                  long t0 = System.nanoTime();
                  try {
                    Packet reply = Phase9GameplayRouter.dispatch(playerGame, req, null, (int) playerId, t0);
                    double elapsedMs = (System.nanoTime() - t0) / 1_000_000.0;
                    latenciesMs.add(elapsedMs);
                    if (reply != null && reply.opcode() == 0x004F) {
                      succeeded.incrementAndGet();
                    }
                  } catch (Exception ex) {
                    latenciesMs.add((System.nanoTime() - t0) / 1_000_000.0);
                  }
                }
              } finally {
                done.countDown();
              }
            });
      }

      done.await(60, TimeUnit.SECONDS);
      running.set(false);
      bots.shutdownNow();
      players.shutdownNow();
      for (Future<?> f : botFutures) {
        try {
          f.get(5, TimeUnit.SECONDS);
        } catch (Exception ignored) {
          // Bot stopped.
        }
      }

      LatencyStats stats = computeLatencyStats(totalQueries, succeeded.get(), latenciesMs);
      System.out.printf(
          "LINE1_BASELINE total=%d ok=%d successRate=%.2f%% p50=%.2fms p95=%.2fms p99=%.2fms max=%.2fms%n",
          stats.total(), stats.succeeded(), stats.successRate(), stats.p50Ms(), stats.p95Ms(), stats.p99Ms(), stats.maxMs());
      check(stats.total() == totalQueries, "baseline collected all normal player samples");
      return stats;
    } finally {
      EnchantService.installDefaultDatabase(null);
      deleteRecursively(dir);
    }
  }

  // ==================== Line 2: Shielded 20-Bot Storm (L092 Guard) ====================

  private static LatencyStats runLine2ShieldedStorm() throws Exception {
    Path dir = Files.createTempDirectory("l092-line2-shielded-");
    try (Database db = openSoloDb(dir.resolve("shielded.db"));
        SqliteWriteBatchEngine lane = new SqliteWriteBatchEngine(db, 10, 8)) {
      seedBaseSchemaAndActors(db, SNIPER_BOT_COUNT + NORMAL_PLAYER_THREADS + 2);
      seedRichAuctionDataset(db, SEEDED_LISTINGS);
      L092_AuctionSearchShieldGuard guard = new L092_AuctionSearchShieldGuard(500L);
      check(guard.isMarketEpochReadyReadOnly(db, lane, FIXED_EPOCH_SEC), "market epoch ready via read-only probe");

      AtomicBoolean running = new AtomicBoolean(true);
      ExecutorService bots = Executors.newFixedThreadPool(SNIPER_BOT_COUNT);
      List<Future<?>> botFutures = new ArrayList<>();
      for (int b = 0; b < SNIPER_BOT_COUNT; b++) {
        final String cat = b % 2 == 0 ? "Weapon" : "";
        final SearchFilter botFilter =
            new SearchFilter(24, 1, cat, 0, 0, 0, 0, "", false, 0, Map.of());
        botFutures.add(
            bots.submit(
                () -> {
                  while (running.get()) {
                    try {
                      guard.searchReadOnly(db, lane, FIXED_EPOCH_SEC, botFilter);
                      Thread.sleep(BOT_POLL_INTERVAL_MS);
                    } catch (InterruptedException ie) {
                      Thread.currentThread().interrupt();
                      break;
                    } catch (Exception ignored) {
                      // Bot loop continues.
                    }
                  }
                }));
      }

      Thread.sleep(100L);

      List<Double> latenciesMs = Collections.synchronizedList(new ArrayList<>());
      AtomicInteger succeeded = new AtomicInteger();
      int totalQueries = NORMAL_PLAYER_THREADS * NORMAL_QUERIES_PER_PLAYER;
      ExecutorService players = Executors.newFixedThreadPool(NORMAL_PLAYER_THREADS);
      CountDownLatch done = new CountDownLatch(NORMAL_PLAYER_THREADS);
      for (int p = 0; p < NORMAL_PLAYER_THREADS; p++) {
        final int idx = p;
        players.submit(
            () -> {
              try {
                SearchFilter filter =
                    new SearchFilter(20, 1, "Weapon", 0, 0, 0, 0, "", false, idx % 4, Map.of());
                for (int i = 0; i < NORMAL_QUERIES_PER_PLAYER; i++) {
                  if (idx == 0 && i > 0 && i % 20 == 0) {
                    // Simulate live auction write invalidation mid-storm.
                    guard.invalidateCategory("Weapon");
                  }
                  long t0 = System.nanoTime();
                  try {
                    SearchView view = guard.searchReadOnly(db, lane, FIXED_EPOCH_SEC, filter);
                    double elapsedMs = (System.nanoTime() - t0) / 1_000_000.0;
                    latenciesMs.add(elapsedMs);
                    if (view != null && !view.rows().isEmpty()) {
                      succeeded.incrementAndGet();
                    }
                  } catch (Exception ex) {
                    latenciesMs.add((System.nanoTime() - t0) / 1_000_000.0);
                  }
                }
              } finally {
                done.countDown();
              }
            });
      }

      done.await(30, TimeUnit.SECONDS);
      running.set(false);
      bots.shutdownNow();
      players.shutdownNow();
      for (Future<?> f : botFutures) {
        try {
          f.get(5, TimeUnit.SECONDS);
        } catch (Exception ignored) {
          // Bot stopped.
        }
      }

      LatencyStats stats = computeLatencyStats(totalQueries, succeeded.get(), latenciesMs);
      Metrics m = guard.metrics();
      System.out.printf(
          "LINE2_SHIELDED total=%d ok=%d successRate=%.2f%% p50=%.2fms p95=%.2fms p99=%.2fms max=%.2fms"
              + " hits=%d misses=%d batchEnchants=%d writeLocksAvoided=%d%n",
          stats.total(), stats.succeeded(), stats.successRate(), stats.p50Ms(), stats.p95Ms(), stats.p99Ms(), stats.maxMs(),
          m.cacheHits(), m.cacheMisses(), m.batchEnchantQueries(), m.writeLocksAvoided());

      check(stats.successRate() >= 99.0, "shielded success rate >= 99%, actual=" + stats.successRate());
      check(stats.p99Ms() <= 50.0, "shielded p99 <= 50ms, actual=" + stats.p99Ms());
      check(m.writeLocksAvoided() > 0L, "shielded path avoided SQLite write locks");
      check(lane.commits() == 0L, "zero write-lane commits during read-only shielded storm, actual=" + lane.commits());
      return stats;
    } finally {
      deleteRecursively(dir);
    }
  }

  // ==================== Line 3: 20-Way Concurrent Flash-Snipe Escrow Warfare ====================

  private static void runLine3ConcurrentFlashSnipeWarfare() throws Exception {
    Path dir = Files.createTempDirectory("l092-line3-snipe-");
    try (Database db = openSoloDb(dir.resolve("snipe.db"));
        SqliteWriteBatchEngine lane = new SqliteWriteBatchEngine(db, 10, 8)) {
      // Actors: 1 = equip seller, 2 = material seller, 101..120 = 20 distinct buyer accounts.
      seedBaseSchemaAndActors(db, 2);
      try (Connection conn = db.open();
          Statement st = conn.createStatement()) {
        for (int i = 101; i <= 120; i++) {
          st.execute("INSERT INTO account(id,login,password_hash) VALUES (" + i + ",'buyer_" + i + "','')");
          st.execute(
              "INSERT INTO game_character(id,account_id,slot_index,name,class_id,level,gold,dia) VALUES "
                  + "(" + i + "," + i + ",0,'Sniper_" + i + "',1,70,100000,1000)");
        }
      }
      seedRichAuctionDataset(db, 20);
      L092_AuctionSearchShieldGuard guard = new L092_AuctionSearchShieldGuard(500L);

      // Start 20 background read bots hammering L092 guard throughout flash-snipe battles.
      AtomicBoolean botsRunning = new AtomicBoolean(true);
      ExecutorService readBots = Executors.newFixedThreadPool(SNIPER_BOT_COUNT);
      SearchFilter botFilter = new SearchFilter(24, 1, "", 0, 0, 0, 0, "", false, 0, Map.of());
      for (int b = 0; b < SNIPER_BOT_COUNT; b++) {
        readBots.submit(
            () -> {
              while (botsRunning.get()) {
                try {
                  guard.searchReadOnly(db, lane, FIXED_EPOCH_SEC, botFilter);
                  Thread.sleep(BOT_POLL_INTERVAL_MS);
                } catch (InterruptedException ie) {
                  Thread.currentThread().interrupt();
                  break;
                } catch (Exception ignored) {
                  // Continue read storm.
                }
              }
            });
      }

      try {
        verify20WayFullEquipmentBuyout(db, lane, guard);
        verify20WayMaterialEscrowSettle(db, lane, guard);
      } finally {
        botsRunning.set(false);
        readBots.shutdownNow();
        readBots.awaitTermination(5, TimeUnit.SECONDS);
      }
    } finally {
      deleteRecursively(dir);
    }
  }

  private static void verify20WayFullEquipmentBuyout(
      Database db, SqliteWriteBatchEngine lane, L092_AuctionSearchShieldGuard guard)
      throws Exception {
    long sellerGoldBefore = queryLong(db, "SELECT gold FROM game_character WHERE id=1");
    exec(
        db,
        "INSERT INTO character_inventory(id,character_id,slot_key,slot_index,item_serial,item_serial_hi,"
            + "item_id,item_row_id,grade,durability,stack_count,equipped,tab,enhance_level,option_choice) VALUES "
            + "(8801,1," + SlotKey.of(5) + ",5,880001,0,'Weapon_Blade_01',10,'LEGENDARY',100.0,1,0,0,15,'AttackPower=300')");
    Phase9Auction.Listing listing =
        Phase9Auction.listItem(db, 1L, 0, 5, 1, 10_000L, 0L, 1, FIXED_EPOCH_SEC);
    guard.invalidateCategory("Weapon");

    CountDownLatch ready = new CountDownLatch(20);
    CountDownLatch fire = new CountDownLatch(1);
    ExecutorService snipers = Executors.newFixedThreadPool(20);
    AtomicInteger winners = new AtomicInteger();
    AtomicInteger rejections = new AtomicInteger();
    List<Future<Long>> futures = new ArrayList<>();
    for (int i = 101; i <= 120; i++) {
      final long buyerId = i;
      futures.add(
          snipers.submit(
              () -> {
                ready.countDown();
                fire.await();
                try {
                  Phase9Auction.buyout(db, buyerId, listing.listingId(), FIXED_EPOCH_SEC);
                  winners.incrementAndGet();
                  return buyerId;
                } catch (Exception ex) {
                  rejections.incrementAndGet();
                  return -1L;
                }
              }));
    }
    ready.await(10, TimeUnit.SECONDS);
    fire.countDown();
    long winnerId = -1L;
    for (Future<Long> f : futures) {
      long res = f.get(30, TimeUnit.SECONDS);
      if (res > 0) {
        winnerId = res;
      }
    }
    snipers.shutdownNow();
    guard.invalidateCategory("Weapon");

    check(winners.get() == 1, "full buyout: exactly 1 winner, actual=" + winners.get());
    check(rejections.get() == 19, "full buyout: exactly 19 rejections, actual=" + rejections.get());
    check(winnerId >= 101L && winnerId <= 120L, "full buyout: valid winnerId=" + winnerId);
    check(
        queryLong(db, "SELECT count(*) FROM auction_listings WHERE listing_id=" + listing.listingId() + " AND status='SOLD'") == 1L,
        "full buyout: listing marked SOLD");
    long expectedFee = Phase9Auction.calculateFee(10_000L, Phase9Auction.feeBps());
    long expectedNet = 10_000L - expectedFee;
    check(
        queryLong(db, "SELECT gold FROM game_character WHERE id=1") == sellerGoldBefore + expectedNet,
        "full buyout: seller credited exact net proceeds");
    check(
        queryLong(db, "SELECT fee_amount FROM auction_fee_ledger WHERE listing_id=" + listing.listingId()) == expectedFee,
        "full buyout: fee ledger exact match");
    for (int i = 101; i <= 120; i++) {
      long gold = queryLong(db, "SELECT gold FROM game_character WHERE id=" + i);
      long expected = i == winnerId ? 90_000L : 100_000L;
      check(gold == expected, "full buyout: buyer " + i + " gold expected=" + expected + " actual=" + gold);
    }
    check(
        queryLong(db, "SELECT count(*) FROM character_inventory WHERE character_id=" + winnerId + " AND item_id='Weapon_Blade_01'") == 1L,
        "full buyout: winner received exact 1 weapon");
    check(
        queryLong(db, "SELECT count(*) FROM character_inventory WHERE character_id BETWEEN 101 AND 120 AND item_id='Weapon_Blade_01'") == 1L,
        "full buyout: zero double-sell across all 20 buyers");
    long soldDisplayedId = -L092_AuctionSearchShieldGuard.FULL_LISTING_OFFSET - listing.listingId();
    SearchView postView =
        guard.searchReadOnly(
            db, lane, FIXED_EPOCH_SEC, new SearchFilter(24, 1, "Weapon", 0, 0, 0, 0, "", false, 0, Map.of()));
    check(
        postView.rows().stream().noneMatch(p -> p.id() == soldDisplayedId),
        "full buyout: invalidated guard snapshot no longer returns sold listing");
    System.out.printf(
        "LINE3A_EQUIP_SNIPE winners=%d rejections=%d winner=%d fee=%d goldConserved=true%n",
        winners.get(), rejections.get(), winnerId, expectedFee);
  }

  private static void verify20WayMaterialEscrowSettle(
      Database db, SqliteWriteBatchEngine lane, L092_AuctionSearchShieldGuard guard)
      throws Exception {
    long sellerGoldBefore = queryLong(db, "SELECT gold FROM game_character WHERE id=2");
    exec(
        db,
        "INSERT INTO character_inventory(id,character_id,slot_key,slot_index,item_serial,item_serial_hi,"
            + "item_id,item_row_id,grade,durability,stack_count,equipped,tab,enhance_level,option_choice) VALUES "
            + "(9802,2," + SlotKey.of(0) + ",0,880002,0,'Material_Core_01',12,'MIDDLE',100.0,1,0,3,0,NULL)");
    long oid =
        TradeModels.runImmediate(
            db,
            conn -> {
              AuctionEscrow.register(conn, 2L, 9802L, 1, 1_000L, FIXED_EPOCH_SEC + 86_400L);
              try (PreparedStatement ps = conn.prepareStatement("SELECT max(oid) FROM p9_trades WHERE owner=2");
                  ResultSet rs = ps.executeQuery()) {
                rs.next();
                return rs.getLong(1);
              }
            });
    guard.invalidateCategory("Material");

    // Snapshot buyers' gold before material snipe (winner of 3A has 90_000, others 100_000).
    Map<Long, Long> goldBefore = new LinkedHashMap<>();
    for (long i = 101; i <= 120; i++) {
      goldBefore.put(i, queryLong(db, "SELECT gold FROM game_character WHERE id=" + i));
    }

    CountDownLatch ready = new CountDownLatch(20);
    CountDownLatch fire = new CountDownLatch(1);
    ExecutorService snipers = Executors.newFixedThreadPool(20);
    AtomicInteger winners = new AtomicInteger();
    AtomicInteger rejections = new AtomicInteger();
    List<Future<Long>> futures = new ArrayList<>();
    for (int i = 101; i <= 120; i++) {
      final long buyerId = i;
      futures.add(
          snipers.submit(
              () -> {
                ready.countDown();
                fire.await();
                try {
                  TradeModels.runImmediate(
                      db,
                      conn -> AuctionEscrow.settle(conn, buyerId, oid, 1, FIXED_EPOCH_SEC, false));
                  winners.incrementAndGet();
                  return buyerId;
                } catch (Exception ex) {
                  rejections.incrementAndGet();
                  return -1L;
                }
              }));
    }
    ready.await(10, TimeUnit.SECONDS);
    fire.countDown();
    long winnerId = -1L;
    for (Future<Long> f : futures) {
      long res = f.get(30, TimeUnit.SECONDS);
      if (res > 0) {
        winnerId = res;
      }
    }
    snipers.shutdownNow();
    guard.invalidateCategory("Material");

    check(winners.get() == 1, "escrow settle: exactly 1 winner, actual=" + winners.get());
    check(rejections.get() == 19, "escrow settle: exactly 19 rejections, actual=" + rejections.get());
    check(queryLong(db, "SELECT count(*) FROM economy_auction_escrow WHERE oid=" + oid) == 0L, "escrow emptied");
    check(
        queryLong(db, "SELECT gold FROM game_character WHERE id=2") == sellerGoldBefore + 950L,
        "escrow settle: seller credited 950 (5% tax=50)");
    check(
        queryLong(db, "SELECT coalesce(sum(balance),0) FROM economy_system_account WHERE account='system:auction_fee' AND asset='GOLD'") == 50L,
        "escrow settle: system:auction_fee credited 50");
    for (long i = 101; i <= 120; i++) {
      long actual = queryLong(db, "SELECT gold FROM game_character WHERE id=" + i);
      long expected = i == winnerId ? goldBefore.get(i) - 1_000L : goldBefore.get(i);
      check(actual == expected, "escrow settle: buyer " + i + " gold expected=" + expected + " actual=" + actual);
    }
    check(
        queryLong(db, "SELECT count(*) FROM character_inventory WHERE character_id BETWEEN 101 AND 120 AND item_id='Material_Core_01'") == 1L,
        "escrow settle: zero double-sell across all 20 buyers");
    System.out.printf(
        "LINE3B_ESCROW_SNIPE winners=%d rejections=%d winner=%d fee=50 goldConserved=true%n",
        winners.get(), rejections.get(), winnerId);
  }

  // ==================== Helpers & Seeders ====================

  private static Database openSoloDb(Path path) {
    Properties props = new Properties();
    props.setProperty("singleplayer.rebalance.enabled", "true");
    return new Database(path.toString(), SoloBalance.from(props));
  }

  private static void seedBaseSchemaAndActors(Database db, int actorCount) throws Exception {
    db.applySchema();
    Phase9Endgame.install(db);
    Phase9Auction.installSchema(db);
    try (Connection conn = db.open()) {
      EnchantService.ensureSchema(conn);
    }
    exec(
        db,
        "CREATE TABLE IF NOT EXISTS ItemInfo ("
            + "row_id INTEGER PRIMARY KEY, Id TEXT, MarketCategory TEXT, ItemLevel INTEGER,"
            + " Grade TEXT, BindType TEXT, InventoryTab TEXT, MaxStackCount INTEGER DEFAULT 9999,"
            + " MaxPossessionLimit INTEGER DEFAULT 29997)");
    exec(
        db,
        "INSERT OR REPLACE INTO ItemInfo(row_id,Id,MarketCategory,ItemLevel,Grade,BindType,InventoryTab,MaxStackCount) VALUES "
            + "(10,'Weapon_Blade_01','Weapon',70,'RARE','NONE','EQUIP_TAB',1),"
            + "(11,'Armor_Plate_01','Armor',65,'HIGH','NONE','EQUIP_TAB',1),"
            + "(12,'Material_Core_01','Material',30,'MIDDLE','NONE','MATERIAL_TAB',9999)");
    exec(
        db,
        "CREATE TABLE IF NOT EXISTS character_inventory ("
            + "id INTEGER PRIMARY KEY AUTOINCREMENT, character_id INTEGER NOT NULL,"
            + "slot_key INTEGER NOT NULL, slot_index INTEGER NOT NULL, item_serial INTEGER NOT NULL,"
            + "item_serial_hi INTEGER NOT NULL DEFAULT 0, item_id TEXT NOT NULL, item_row_id INTEGER NOT NULL DEFAULT 0,"
            + "grade TEXT NOT NULL DEFAULT 'LOW', durability REAL NOT NULL DEFAULT 100.0,"
            + "stack_count INTEGER NOT NULL DEFAULT 1, equipped INTEGER NOT NULL DEFAULT 0,"
            + "enhance_level INTEGER NOT NULL DEFAULT 0, option_choice TEXT, expire_time TEXT,"
            + "tab INTEGER NOT NULL DEFAULT 0)");
    for (int i = 1; i <= actorCount; i++) {
      exec(db, "INSERT OR IGNORE INTO account(id,login,password_hash) VALUES (" + i + ",'acct_" + i + "','')");
      exec(
          db,
          "INSERT OR IGNORE INTO game_character(id,account_id,slot_index,name,class_id,level,gold,dia) VALUES "
              + "(" + i + "," + i + ",0,'Hero_" + i + "',1,70,500000,1000)");
    }
    long epoch = FIXED_EPOCH_SEC / 1800L;
    exec(
        db,
        "INSERT OR REPLACE INTO p9_market(oid,epoch,item,price,stock) VALUES "
            + "(201," + epoch + ",'Material_Core_01',50,12),"
            + "(202," + epoch + ",'Material_Core_01',75,8)");
  }

  private static void seedRichAuctionDataset(Database db, int count) throws Exception {
    try (Connection conn = db.open()) {
      conn.setAutoCommit(false);
      String insertListing =
          "INSERT INTO auction_listings(seller_id,item_uid,origin_uid,item_id,item_row_id,category,"
              + "grade,durability,item_level,stack_count,enhance_level,option_choice,tab,origin_slot,"
              + "buyout_price,start_bid,current_bid,current_bidder_id,fee_bps,created_at,expires_at,status) "
              + "VALUES(?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,0,0,500,?,?,'ACTIVE') RETURNING listing_id";
      String insertEnchant =
          "INSERT INTO character_item_enchants(character_id,inventory_id,slot_index,enchant_id,"
              + "scroll_item_id,grade,stat_key,increase_type,stat_value,relative_rate,market_product_id,applied_at) "
              + "VALUES(?,?,?,?,?,?,?,?,?,?,?,?)";
      try (PreparedStatement psList = conn.prepareStatement(insertListing);
          PreparedStatement psEnch = conn.prepareStatement(insertEnchant)) {
        for (int i = 0; i < count; i++) {
          boolean isWeapon = i % 2 == 0;
          String itemId = isWeapon ? "Weapon_Blade_01" : "Armor_Plate_01";
          long itemRow = isWeapon ? 10L : 11L;
          String category = isWeapon ? "Weapon" : "Armor";
          String grade = i % 3 == 0 ? "RARE" : "HIGH";
          int level = 60 + (i % 16);
          int enhance = i % 15;
          String opts =
              isWeapon
                  ? "AttackPower=" + (100 + i * 5) + "|CriticalRate=10.5"
                  : "DefensePower=" + (80 + i * 4);
          long price = 2_000L + (i * 350L);
          long uid = 50_000L + i;
          psList.setLong(1, 1L);
          psList.setLong(2, uid);
          psList.setLong(3, uid);
          psList.setString(4, itemId);
          psList.setLong(5, itemRow);
          psList.setString(6, category);
          psList.setString(7, grade);
          psList.setDouble(8, 95.0);
          psList.setInt(9, level);
          psList.setInt(10, 1);
          psList.setInt(11, enhance);
          psList.setString(12, opts);
          psList.setInt(13, 0);
          psList.setInt(14, i % 32);
          psList.setLong(15, price);
          psList.setLong(16, 0L);
          psList.setLong(17, FIXED_EPOCH_SEC);
          psList.setLong(18, FIXED_EPOCH_SEC + 86_400L);
          long listingId;
          try (ResultSet rs = psList.executeQuery()) {
            rs.next();
            listingId = rs.getLong(1);
          }
          long marketProductId = -L092_AuctionSearchShieldGuard.FULL_LISTING_OFFSET - listingId;
          if (i % 3 == 0) {
            psEnch.setLong(1, 1L);
            psEnch.setLong(2, 20_000L + i);
            psEnch.setInt(3, 0);
            psEnch.setString(4, "Enchant_Atk_Rare");
            psEnch.setString(5, "Enchant_Atk_Rare");
            psEnch.setString(6, "RARE");
            psEnch.setString(7, "AttackPower");
            psEnch.setString(8, "PLUS");
            psEnch.setFloat(9, 45.0f);
            psEnch.setFloat(10, 0.0f);
            psEnch.setLong(11, marketProductId);
            psEnch.setLong(12, FIXED_EPOCH_SEC);
            psEnch.executeUpdate();
          }
        }
      }
      conn.commit();
    }
  }

  private static void insertRawListing(
      Database db,
      long sellerId,
      long uid,
      String itemId,
      long itemRowId,
      String category,
      String grade,
      int level,
      int enhance,
      long price)
      throws Exception {
    try (Connection conn = db.open();
        PreparedStatement ps =
            conn.prepareStatement(
                "INSERT INTO auction_listings(seller_id,item_uid,origin_uid,item_id,item_row_id,category,"
                    + "grade,durability,item_level,stack_count,enhance_level,option_choice,tab,origin_slot,"
                    + "buyout_price,start_bid,current_bid,current_bidder_id,fee_bps,created_at,expires_at,status) "
                    + "VALUES(?,?,?,?,?,?,?,100.0,?,1,?,'AttackPower=200',0,0,?,0,0,0,500,?,?,'ACTIVE')")) {
      ps.setLong(1, sellerId);
      ps.setLong(2, uid);
      ps.setLong(3, uid);
      ps.setString(4, itemId);
      ps.setLong(5, itemRowId);
      ps.setString(6, category);
      ps.setString(7, grade);
      ps.setInt(8, level);
      ps.setInt(9, enhance);
      ps.setLong(10, price);
      ps.setLong(11, FIXED_EPOCH_SEC);
      ps.setLong(12, FIXED_EPOCH_SEC + 86_400L);
      ps.executeUpdate();
    }
  }

  private static void exec(Database db, String sql) throws SQLException {
    try (Connection conn = db.open();
        Statement st = conn.createStatement()) {
      st.execute(sql);
    }
  }

  private static long queryLong(Database db, String sql) throws SQLException {
    try (Connection conn = db.open();
        Statement st = conn.createStatement();
        ResultSet rs = st.executeQuery(sql)) {
      rs.next();
      return rs.getLong(1);
    }
  }

  private static LatencyStats computeLatencyStats(int total, int succeeded, List<Double> samples) {
    List<Double> sorted = new ArrayList<>(samples);
    Collections.sort(sorted);
    double successRate = total == 0 ? 0.0 : (succeeded * 100.0) / total;
    return new LatencyStats(
        total,
        succeeded,
        successRate,
        percentile(sorted, 0.50),
        percentile(sorted, 0.95),
        percentile(sorted, 0.99),
        sorted.isEmpty() ? 0.0 : sorted.getLast());
  }

  private static double percentile(List<Double> sorted, double q) {
    if (sorted.isEmpty()) {
      return 0.0;
    }
    int idx = (int) Math.ceil(q * sorted.size()) - 1;
    return sorted.get(Math.max(0, Math.min(sorted.size() - 1, idx)));
  }

  private static Packet signed(int opcode, byte[] payload) {
    byte[] body = Arrays.copyOf(payload, payload.length + 3);
    int crc = 0;
    var header =
        new PacketWriter()
            .u16(FrameCodec.HEADER_LEN + body.length)
            .u16(FrameCodec.HASH_NETSTREAM)
            .u16(opcode);
    for (byte v : header.bytes(payload).u8(0).toByteArray()) {
      crc ^= (v & 255) << 8;
      for (int i = 0; i < 8; i++) {
        crc = ((crc << 1) ^ ((crc & 32768) != 0 ? 0x8005 : 0)) & 65535;
      }
    }
    body[body.length - 2] = (byte) (crc >>> 8);
    body[body.length - 1] = (byte) crc;
    return new Packet(opcode, body);
  }

  private static Packet wirePacket(int opcode, Object... fields) {
    var shape =
        Phase9Wire.shapes().stream()
            .filter(s -> s.opcode() == opcode)
            .findFirst()
            .orElseThrow();
    byte[] payload = Phase9Wire.encode(new Phase9Wire.Request(shape, List.of(fields)));
    return signed(opcode, payload);
  }

  private static String readWide(PacketReader reader) {
    int units = reader.u16();
    byte[] raw = reader.bytes((units - 1) * 2);
    reader.u16();
    return new String(raw, StandardCharsets.UTF_16LE);
  }

  private static void expectObject(PacketReader reader, String field, String type) {
    check(reader.u16() == OpcodeHash.hash16(field), "object field " + field);
    check(reader.u16() == OpcodeHash.hash16("Apple::" + type), "object type " + type);
  }

  private static int expectGroup(PacketReader reader, String name, boolean map) {
    check(reader.u16() == OpcodeHash.hash16(name), "group tag " + name);
    check(reader.u16() == (map ? 52878 : 14652), "group type " + name);
    return (int) reader.u32();
  }

  private static Decoded004F decode004F(Packet reply) {
    check(reply != null && reply.opcode() == 0x004F, "expected 0x004F reply");
    PacketReader reader = new PacketReader(reply.body());
    check(reader.u32() == 0L, "0x004F status must be 0");
    int totalPages = (int) reader.u32();
    expectObject(reader, "CurrentServerDate", "DateTime");
    reader.u64();
    int count = expectGroup(reader, "Products", false);
    List<DecodedProduct> out = new ArrayList<>(count);
    for (int i = 0; i < count; i++) {
      expectObject(reader, "item_" + i, "MarketProductInfo");
      long id = reader.u64();
      String seller = readWide(reader);
      String category = readWide(reader);
      String item = readWide(reader);
      int level = (int) reader.u32();
      reader.u32();
      readWide(reader);
      int stock = (int) reader.u32();
      reader.u32(); // durability
      int grade = (int) reader.u32();
      int enhance = (int) reader.u32();
      readWide(reader);
      readWide(reader);
      readWide(reader);
      int enchantCount = expectGroup(reader, "EnchantIds", true);
      Map<Integer, String> enchants = new LinkedHashMap<>();
      for (int e = 0; e < enchantCount; e++) {
        int slot = (int) reader.u32();
        enchants.put(slot, readWide(reader));
      }
      readWide(reader);
      reader.bytes(5);
      expectObject(reader, "ExpirationTime", "DateTime");
      reader.u64();
      long price = reader.u64();
      expectObject(reader, "ExpireDate", "DateTime");
      reader.u64();
      readWide(reader);
      readWide(reader);
      readWide(reader);
      expectGroup(reader, "DyePartColors", true);
      reader.u32();
      expectGroup(reader, "TalismanStatus", true);
      expectObject(reader, "StarEngraveInfo", "Item::StarEngraveData");
      reader.u32();
      expectGroup(reader, "Pieces", true);
      out.add(new DecodedProduct(id, seller, category, item, level, stock, grade, enhance, Map.copyOf(enchants), price));
    }
    return new Decoded004F(totalPages, out);
  }

  private static void deleteRecursively(Path root) {
    try (var stream = Files.walk(root)) {
      stream.sorted((a, b) -> b.compareTo(a)).forEach(p -> p.toFile().delete());
    } catch (Exception ignored) {
      // Best-effort temp cleanup.
    }
  }
}

/** Alias CLI entry point matching Requirement 2 without creating an extra file. */
final class AuctionSniperBotWarfareTest {
  private AuctionSniperBotWarfareTest() {}

  public static void main(String[] args) throws Exception {
    L092_AuctionSniperBotWarfareTest_PR1260.main(args);
  }
}
