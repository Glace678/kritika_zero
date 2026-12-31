// 【模块职责】回归验证 Loop G06 家园多槽位种植、休闲钓鱼全生命周期、并发幂等与满包回滚。
// 【上游入口与下游输出】在隔离临时 SQLite 库中执行，覆盖种植/钓鱼/图鉴/库存映射全路径。
// 【线程模型与不变量】不触碰生产库；多并发线程经 CyclicBarrier 同刻收杆验证仅发放一次奖励。
// 【修改后的验证入口】编译 server.jar 后独立运行 org.jfzr.feature.LoopG06HomesteadLifecycleRegression。
package org.jfzr.feature;

import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.Statement;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Comparator;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Properties;
import java.util.Set;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.atomic.AtomicInteger;
import org.jfzr.balance.SoloBalance;
import org.jfzr.data.Database;
import org.jfzr.physics.ServerPhysicsWorld;
import org.jfzr.physics.Vec;
import org.jfzr.physics.WaterZoneInteractionService;
import org.jfzr.protocol.FrameCodec;
import org.jfzr.protocol.ItemHash;
import org.jfzr.protocol.NativeStructuredCodec;
import org.jfzr.protocol.Packet;
import org.jfzr.protocol.PacketReader;
import org.jfzr.protocol.PacketWriter;
import org.jfzr.protocol.Phase9Wire;
import org.jfzr.util.InventoryTabIndex;
import org.jfzr.util.SlotKey;

public final class LoopG06HomesteadLifecycleRegression {
  private static int passed;

  private static final class TestClock extends Clock {
    long sec = 1_740_000_000L;

    @Override
    public ZoneId getZone() {
      return ZoneOffset.UTC;
    }

    @Override
    public Clock withZone(ZoneId zone) {
      return Clock.fixed(instant(), zone);
    }

    @Override
    public Instant instant() {
      return Instant.ofEpochSecond(sec);
    }
  }

  @FunctionalInterface
  private interface ThrowingOp {
    void run() throws Exception;
  }

  private static void check(boolean cond, String label) {
    if (!cond) {
      throw new AssertionError("FAIL: " + label);
    }
    passed++;
  }

  private static void rejects(ThrowingOp op, String label) throws Exception {
    try {
      op.run();
    } catch (IllegalArgumentException expected) {
      passed++;
      return;
    }
    throw new AssertionError("Expected rejection: " + label);
  }

  private static void rejectsWithMessage(ThrowingOp op, String expectedSubstring, String label)
      throws Exception {
    try {
      op.run();
    } catch (IllegalArgumentException expected) {
      if (expected.getMessage() == null || !expected.getMessage().contains(expectedSubstring)) {
        throw new AssertionError(
            "Expected message containing '" + expectedSubstring + "' for " + label
                + ", got: " + expected.getMessage());
      }
      passed++;
      return;
    }
    throw new AssertionError("Expected rejection: " + label);
  }

  private static void seed(Path dir, Database db) throws Exception {
    Path sdb = Files.createDirectories(dir.resolve("Common/Database"));
    Files.writeString(
        sdb.resolve("PlantInfo_CN.xml"),
        """
        <allm><Objects>
          <item><Id value="Plant_Low_Herb"/><Grade value="LOW"/></item>
          <item><Id value="Plant_Rare_Orchid"/><Grade value="RARE"/></item>
          <item><Id value="Plant_Drogon_Egg"/></item>
        </Objects></allm>""");
    db.applySchema();
    Phase9Endgame.install(db);
    try (Connection conn = db.open();
        Statement st = conn.createStatement()) {
      st.execute("INSERT INTO account(id,login,password_hash) VALUES(1,'angler',''),(2,'poor','')");
      st.execute(
          "INSERT INTO game_character(id,account_id,slot_index,name,class_id,level,gold) "
              + "VALUES(1,1,0,'HomesteadOne',1,70,5000),(2,2,0,'PoorFarmer',1,70,5)");
      st.execute(
          "CREATE TABLE IF NOT EXISTS character_inventory("
              + "id INTEGER PRIMARY KEY AUTOINCREMENT,character_id INTEGER NOT NULL,"
              + "slot_key INTEGER NOT NULL,slot_index INTEGER NOT NULL,"
              + "item_serial INTEGER NOT NULL,item_serial_hi INTEGER DEFAULT 0,"
              + "item_id TEXT NOT NULL,item_row_id INTEGER DEFAULT 0,grade TEXT DEFAULT 'LOW',"
              + "durability REAL DEFAULT 100,stack_count INTEGER DEFAULT 1,"
              + "equipped INTEGER DEFAULT 0,tab INTEGER NOT NULL DEFAULT 0)");
    }
  }

  private static ServerPhysicsWorld createWaterWorld(Path dir) throws Exception {
    Path nav = dir.resolve("water_zones_nav.json");
    Files.writeString(
        nav,
        """
        {"version":1,"zones":[{"map":"town","polygon":[[0,0],[10,0],[10,10],[0,10]],
        "surfaceY":1,"limit":1.2,"drag":0.7,"depth":[0.4,0.5,0.6,0.5]}]}""");
    return new ServerPhysicsWorld(
        true, List.of(), WaterZoneInteractionService.load(nav), true, e -> {});
  }

  private static void insertInv(
      Database db, long charId, int tab, int slot, String itemId, int stack) throws Exception {
    try (Connection conn = db.open();
        PreparedStatement ps =
            conn.prepareStatement(
                "INSERT INTO character_inventory(character_id,slot_key,slot_index,item_serial,"
                    + "item_id,grade,stack_count,equipped,tab) "
                    + "VALUES(?,?,?,(SELECT coalesce(max(item_serial),0)+1 FROM character_inventory),"
                    + "?,'LOW',?,0,?)")) {
      ps.setLong(1, charId);
      ps.setInt(2, SlotKey.of(slot));
      ps.setInt(3, slot);
      ps.setString(4, itemId);
      ps.setInt(5, stack);
      ps.setInt(6, tab);
      ps.executeUpdate();
    }
  }

  private static long scalar(Database db, String sql, Object... args) throws Exception {
    try (Connection conn = db.open();
        PreparedStatement ps = conn.prepareStatement(sql)) {
      for (int i = 0; i < args.length; i++) {
        ps.setObject(i + 1, args[i]);
      }
      try (ResultSet rs = ps.executeQuery()) {
        return rs.next() ? rs.getLong(1) : 0L;
      }
    }
  }

  private static String textScalar(Database db, String sql, Object... args) throws Exception {
    try (Connection conn = db.open();
        PreparedStatement ps = conn.prepareStatement(sql)) {
      for (int i = 0; i < args.length; i++) {
        ps.setObject(i + 1, args[i]);
      }
      try (ResultSet rs = ps.executeQuery()) {
        return rs.next() ? rs.getString(1) : "";
      }
    }
  }

  private static void testPlantLifecycle(Path dir, Database db) throws Exception {
    TestClock clock = new TestClock();
    Phase9Endgame game = new Phase9Endgame(db, 1, dir.toString(), clock);
    Phase9Endgame poor = new Phase9Endgame(db, 2, dir.toString(), clock);

    // 1. Out-of-bounds & invalid plant ID guards
    rejects(() -> game.sow("Plant_Low_Herb", -1), "sow negative slot");
    rejects(() -> game.sow("Plant_Low_Herb", 6), "sow slot == MAX_GARDEN_SLOTS");
    rejects(() -> game.sow("Plant_Low_Herb", 99), "sow slot 99");
    rejects(() -> game.sow(null, 0), "sow null plant id");
    rejects(() -> game.sow("  ", 0), "sow blank plant id");
    rejects(() -> game.sow("Plant_Not_Exist", 0), "sow unknown plant id");
    rejects(() -> game.harvest(-1), "harvest negative slot");
    rejects(() -> game.harvest(6), "harvest slot 6");
    rejects(() -> game.uproot(-1), "uproot negative slot");
    rejects(() -> game.uproot(6), "uproot slot 6");
    rejects(() -> PlantPresentation.summon(game, ""), "summon blank id");
    rejects(() -> PlantPresentation.dismiss(game, -1), "dismiss negative slot");
    rejects(() -> PlantPresentation.dismiss(game, 6), "dismiss slot 6");

    // 2. Real seed deduction + atomic rollback on failure
    int matTab = InventoryTabIndex.of("MATERIAL_TAB");
    rejects(
        () -> Phase9HomesteadActivities.sowWithSeed(game, "Plant_Low_Herb", 0, "Plant_Seed_Plant_Low_Herb"),
        "sowWithSeed rejects missing seed");
    insertInv(db, 1, matTab, 0, "Plant_Seed_Plant_Low_Herb", 2);
    long goldBefore = scalar(db, "SELECT gold FROM game_character WHERE id=1");
    Phase9HomesteadActivities.sowWithSeed(game, "Plant_Low_Herb", 0, "Plant_Seed_Plant_Low_Herb");
    check(
        scalar(db, "SELECT stack_count FROM character_inventory WHERE character_id=1 AND item_id='Plant_Seed_Plant_Low_Herb'")
            == 1,
        "seed deducted by 1");
    check(scalar(db, "SELECT gold FROM game_character WHERE id=1") == goldBefore - 10, "seed cost deducted");

    // Duplicate slot rollback must preserve remaining seed and gold
    rejects(
        () -> Phase9HomesteadActivities.sowWithSeed(game, "Plant_Low_Herb", 0, "Plant_Seed_Plant_Low_Herb"),
        "duplicate slot rejected");
    check(
        scalar(db, "SELECT stack_count FROM character_inventory WHERE character_id=1 AND item_id='Plant_Seed_Plant_Low_Herb'")
            == 1,
        "seed rolled back on duplicate slot");
    check(scalar(db, "SELECT gold FROM game_character WHERE id=1") == goldBefore - 10, "gold unchanged on duplicate slot");

    // Insufficient gold rollback must preserve seed and garden slot
    insertInv(db, 2, matTab, 0, "Plant_Seed_Plant_Low_Herb", 1);
    rejects(
        () -> Phase9HomesteadActivities.sowWithSeed(poor, "Plant_Low_Herb", 0, "Plant_Seed_Plant_Low_Herb"),
        "insufficient gold rejected");
    check(
        scalar(db, "SELECT stack_count FROM character_inventory WHERE character_id=2 AND item_id='Plant_Seed_Plant_Low_Herb'")
            == 1,
        "seed rolled back on insufficient gold");
    check(poor.activeGardenSlots().isEmpty(), "garden row rolled back on insufficient gold");

    // 3. Growth stage progression & premature harvest rejection
    var s0 = Phase9HomesteadActivities.activeSlotStatuses(game).getFirst();
    check(s0.stage() == Phase9Plants.GrowthStage.SEED && !s0.mature() && s0.remainingSeconds() == 120L, "stage SEED at t=0");
    rejects(() -> game.harvest(0), "premature harvest rejected at t=0");
    clock.sec += 45;
    var s1 = Phase9HomesteadActivities.activeSlotStatuses(game).getFirst();
    check(s1.stage() == Phase9Plants.GrowthStage.SPROUT && !s1.mature(), "stage SPROUT at t=45");
    clock.sec += 45;
    var s2 = Phase9HomesteadActivities.activeSlotStatuses(game).getFirst();
    check(s2.stage() == Phase9Plants.GrowthStage.GROWING && !s2.mature(), "stage GROWING at t=90");
    clock.sec += 29;
    rejects(() -> game.harvest(0), "premature harvest rejected at t=119");
    clock.sec += 1;
    var s3 = Phase9HomesteadActivities.activeSlotStatuses(game).getFirst();
    check(s3.stage() == Phase9Plants.GrowthStage.MATURE && s3.mature() && s3.remainingSeconds() == 0L, "stage MATURE at t=120");

    // 4. Mature harvest, grade mapping, SlotKey, and anti-duplicate harvest
    game.harvest(0);
    rejects(() -> game.harvest(0), "duplicate harvest rejected");
    check(game.activeGardenSlots().isEmpty(), "slot cleared after harvest");
    check(game.count("Plant_Harvest_Plant_Low_Herb") == 1, "harvest reward in p9_goods");
    check(
        "LOW".equals(textScalar(db, "SELECT grade FROM character_inventory WHERE character_id=1 AND item_id='Plant_Harvest_Plant_Low_Herb'")),
        "harvest reward grade mapped accurately");
    int harvestSlot =
        (int)
            scalar(
                db,
                "SELECT slot_index FROM character_inventory WHERE character_id=1 AND item_id='Plant_Harvest_Plant_Low_Herb'");
    check(
        scalar(
                db,
                "SELECT slot_key FROM character_inventory WHERE character_id=1 AND item_id='Plant_Harvest_Plant_Low_Herb'")
            == SlotKey.of(harvestSlot),
        "harvest reward uses SlotKey.of");

    // 5. Uproot cleanup + PlantViewSession dismissal
    game.sow("Plant_Rare_Orchid", 2);
    PlantPresentation.summon(game, "Plant_Rare_Orchid");
    check(game.plantView.displayedSlot() == 2, "plant displayed before uproot");
    game.uproot(2);
    check(game.plantView.displayedSlot() == -1, "plant view dismissed on uproot");
    check(game.activeGardenSlots().isEmpty(), "uproot clears slot");
    rejects(() -> game.uproot(2), "double uproot rejected");
  }

  private static void testFishingLifecycle(Path dir, Database db) throws Exception {
    TestClock clock = new TestClock();
    Phase9Endgame game = new Phase9Endgame(db, 1, dir.toString(), clock);
    ServerPhysicsWorld world = createWaterWorld(dir);
    int consumeTab = InventoryTabIndex.of("CONSUME_TAB");
    insertInv(db, 1, consumeTab, 4, "Consume_Fishing_Bait_01", 3);
    insertInv(db, 1, consumeTab, 5, "Consume_HP_Potion", 2);

    // 1. Out-of-zone rejects and does NOT consume bait
    rejects(
        () -> Phase9HomesteadActivities.prepareWithBait(game, world, 7, 1L, 4),
        "prepareWithBait outside water zone rejected");
    check(
        scalar(db, "SELECT stack_count FROM character_inventory WHERE character_id=1 AND item_id='Consume_Fishing_Bait_01'")
            == 3,
        "bait untouched when outside water zone");

    // 2. Non-bait slot rejected
    world.observe(7, "town", new Vec(3, 1, 3), 10L);
    rejects(
        () -> Phase9HomesteadActivities.prepareWithBait(game, world, 7, 11L, 5),
        "non-bait item rejected");

    // 3. Valid bait cast consumes 1 bait atomically
    String consumedBait = Phase9HomesteadActivities.prepareWithBait(game, world, 7, 12L, 4);
    check("Consume_Fishing_Bait_01".equals(consumedBait), "bait id returned");
    check(
        scalar(db, "SELECT stack_count FROM character_inventory WHERE character_id=1 AND item_id='Consume_Fishing_Bait_01'")
            == 2,
        "bait decremented to 2");

    // 4. Too-early catch rejected without purging cast
    clock.sec += 2;
    world.observe(7, "town", new Vec(3, 1, 3), 2_000_000_000L);
    rejects(() -> game.catchFishDetail(world, 7, 2_000_000_010L), "too-early catch rejected");
    check(Phase9HomesteadActivities.hasActiveCast(game), "cast still active after too-early reject");

    // 5. Timeout (>20s) auto-expires and purges p9_fishing row
    clock.sec += 22;
    world.observe(7, "town", new Vec(3, 1, 3), 25_000_000_000L);
    rejects(() -> game.catchFishDetail(world, 7, 25_000_000_010L), "expired catch rejected");
    check(scalar(db, "SELECT count(*) FROM p9_fishing WHERE owner=1") == 0, "expired cast purged from DB");

    // 6. Successful catch + codex & size persistence
    Phase9HomesteadActivities.prepareWithBaitItem(game, world, 7, 25_000_000_020L, "Consume_Fishing_Bait_01");
    check(
        scalar(db, "SELECT stack_count FROM character_inventory WHERE character_id=1 AND item_id='Consume_Fishing_Bait_01'")
            == 1,
        "bait decremented to 1");
    clock.sec += 5;
    world.observe(7, "town", new Vec(3, 1, 3), 30_000_000_000L);
    var c1 = game.catchFishDetail(world, 7, 30_000_000_010L);
    check(c1 != null && c1.gold() > 0, "catch 1 succeeded");
    var codex = Phase9HomesteadActivities.fishingCodex(game);
    check(codex.size() == 1 && codex.getFirst().catchCount() == 1 && codex.getFirst().maxSizeCm() >= 15,
        "codex persisted with size");

    // 7. Concurrent duplicate reel-in: strictly idempotent (only 1 of 8 succeeds)
    Phase9HomesteadActivities.prepareWithBaitItem(game, world, 7, 30_000_000_020L, "Consume_Fishing_Bait_01");
    check(
        scalar(db, "SELECT count(*) FROM character_inventory WHERE character_id=1 AND item_id='Consume_Fishing_Bait_01'")
            == 0,
        "last bait row deleted on reaching 0");
    clock.sec += 6;
    world.observe(7, "town", new Vec(3, 1, 3), 36_000_000_000L);
    long essenceBefore = game.count("P9_Essence");
    int threads = 8;
    CyclicBarrier barrier = new CyclicBarrier(threads);
    AtomicInteger okCount = new AtomicInteger();
    AtomicInteger rejectCount = new AtomicInteger();
    try (ExecutorService pool = Executors.newFixedThreadPool(threads)) {
      List<Future<?>> futures = new ArrayList<>();
      for (int i = 0; i < threads; i++) {
        long nanos = 36_000_000_010L + i;
        futures.add(
            pool.submit(
                () -> {
                  try {
                    barrier.await();
                    game.catchFishDetail(world, 7, nanos);
                    okCount.incrementAndGet();
                  } catch (IllegalArgumentException expected) {
                    rejectCount.incrementAndGet();
                  } catch (Exception ex) {
                    throw new RuntimeException(ex);
                  }
                }));
      }
      for (Future<?> f : futures) {
        f.get();
      }
    }
    check(okCount.get() == 1 && rejectCount.get() == threads - 1, "concurrent reel-in strictly idempotent");
    check(game.count("P9_Essence") == essenceBefore + 1, "essence granted exactly once under concurrency");

    // 8. FishingDropRules_CN.xml custom rules loading
    Path customRoot = Files.createTempDirectory("g06-fish-xml-");
    try {
      Path xmlDir = Files.createDirectories(customRoot.resolve("Common/Database"));
      Files.writeString(
          xmlDir.resolve("FishingDropRules_CN.xml"),
          """
          <allm><DropRules>
            <item><ItemId value="Fish_Common_Carp"/><Grade value="LOW"/><Weight value="70"/><InventoryTab value="MATERIAL_TAB"/></item>
            <item><ItemId value="Fish_Golden_Koi"/><Grade value="LEGENDARY"/><Weight value="30"/><InventoryTab value="MATERIAL_TAB"/></item>
          </DropRules></allm>""");
      Set<String> seen = new HashSet<>();
      for (long seed = 0; seed < 100; seed++) {
        seen.add(Phase9HomesteadActivities.pickFishLoot(customRoot.toString(), seed).itemId());
      }
      check(seen.contains("Fish_Common_Carp") && seen.contains("Fish_Golden_Koi") && seen.size() == 2,
          "FishingDropRules_CN.xml weighted loot loaded");
    } finally {
      deleteTree(customRoot);
    }
  }

  private static void testInventoryFullRollback(Path dir, Database db) throws Exception {
    TestClock clock = new TestClock();
    Phase9Endgame game = new Phase9Endgame(db, 1, dir.toString(), clock);
    ServerPhysicsWorld world = createWaterWorld(dir);

    // Clear existing inventory for character 1 and fill MATERIAL_TAB + CONSUME_TAB to capacity
    int matTab = InventoryTabIndex.of("MATERIAL_TAB");
    int consumeTab = InventoryTabIndex.of("CONSUME_TAB");
    int cap = FeatureConfig.INVENTORY_CAP;
    try (Connection conn = db.open();
        Statement st = conn.createStatement()) {
      st.executeUpdate("DELETE FROM character_inventory WHERE character_id=1");
    }
    for (int s = 0; s < cap; s++) {
      insertInv(db, 1, matTab, s, "Dummy_Mat_" + s, 1);
      if (s == 0) {
        insertInv(db, 1, consumeTab, 0, "Consume_Fishing_Bait_01", 2);
      } else {
        insertInv(db, 1, consumeTab, s, "Dummy_Con_" + s, 1);
      }
    }

    // 1. Harvest rollback on full inventory
    game.sow("Plant_Low_Herb", 3);
    clock.sec += 125;
    long goldBeforeHarvest = scalar(db, "SELECT gold FROM game_character WHERE id=1");
    long essenceBeforeHarvest = game.count("P9_Essence");
    long rewardBeforeHarvest = game.count("Plant_Harvest_Plant_Low_Herb");
    long traitsBeforeHarvest =
        scalar(db, "SELECT coalesce(sum(v),0) FROM p9_traits WHERE owner=1 AND k='harvests'");

    rejects(() -> game.harvest(3), "harvest rejected when MATERIAL_TAB is full");
    check(game.activeGardenSlots().size() == 1, "garden slot preserved on full-bag rollback");
    check(scalar(db, "SELECT gold FROM game_character WHERE id=1") == goldBeforeHarvest, "gold rolled back on full bag");
    check(game.count("P9_Essence") == essenceBeforeHarvest, "essence rolled back on full bag");
    check(game.count("Plant_Harvest_Plant_Low_Herb") == rewardBeforeHarvest, "p9_goods rolled back on full bag");
    check(
        scalar(db, "SELECT coalesce(sum(v),0) FROM p9_traits WHERE owner=1 AND k='harvests'")
            == traitsBeforeHarvest,
        "harvest traits rolled back on full bag");

    // Free slot 5 in MATERIAL_TAB -> harvest succeeds and reuses slot 5
    try (Connection conn = db.open();
        Statement st = conn.createStatement()) {
      st.executeUpdate(
          "DELETE FROM character_inventory WHERE character_id=1 AND tab=" + matTab + " AND slot_index=5");
    }
    game.harvest(3);
    check(game.activeGardenSlots().isEmpty(), "harvest succeeds after freeing slot");
    check(
        scalar(
                db,
                "SELECT slot_index FROM character_inventory WHERE character_id=1 AND item_id='Plant_Harvest_Plant_Low_Herb'")
            == 5,
        "freed slot 5 reused");

    // Refill slot 5 so both MATERIAL_TAB and CONSUME_TAB are completely full again
    try (Connection conn = db.open();
        Statement st = conn.createStatement()) {
      st.executeUpdate(
          "DELETE FROM character_inventory WHERE character_id=1 AND tab=" + matTab + " AND slot_index=5");
    }
    insertInv(db, 1, matTab, 5, "Dummy_Mat_Refill", 1);

    // 2. Fishing catch rollback on full inventory
    world.observe(7, "town", new Vec(3, 1, 3), 100L);
    game.prepare(world, 7, 101L);
    clock.sec += 5;
    world.observe(7, "town", new Vec(3, 1, 3), 5_000_000_100L);
    long goldBeforeFish = scalar(db, "SELECT gold FROM game_character WHERE id=1");
    long essenceBeforeFish = game.count("P9_Essence");
    long codexTotalBefore =
        scalar(db, "SELECT coalesce(sum(catch_count),0) FROM p9_fishing_codex WHERE owner=1");

    rejects(() -> game.catchFishDetail(world, 7, 5_000_000_110L), "fishing catch rejected when bags full");
    check(scalar(db, "SELECT count(*) FROM p9_fishing WHERE owner=1") == 1, "fishing cast preserved on full-bag rollback");
    check(scalar(db, "SELECT gold FROM game_character WHERE id=1") == goldBeforeFish, "fishing gold rolled back");
    check(game.count("P9_Essence") == essenceBeforeFish, "fishing essence rolled back");
    check(
        scalar(db, "SELECT coalesce(sum(catch_count),0) FROM p9_fishing_codex WHERE owner=1")
            == codexTotalBefore,
        "fishing codex rolled back on full bag");

    // Free 1 slot in both tabs -> retry catch succeeds
    try (Connection conn = db.open();
        Statement st = conn.createStatement()) {
      st.executeUpdate(
          "DELETE FROM character_inventory WHERE character_id=1 AND tab IN ("
              + matTab
              + ","
              + consumeTab
              + ") AND slot_index=0");
    }
    var caught = game.catchFishDetail(world, 7, 5_000_000_120L);
    check(caught != null && caught.gold() > 0, "fishing catch succeeds after freeing slot");
    check(scalar(db, "SELECT count(*) FROM p9_fishing WHERE owner=1") == 0, "fishing cast cleared after success");
  }

  private static void testFishingHardening(Path dir, Database db) throws Exception {
    TestClock clock = new TestClock();
    Phase9Endgame game = new Phase9Endgame(db, 1, dir.toString(), clock);
    ServerPhysicsWorld world = createWaterWorld(dir);
    int equipTab = InventoryTabIndex.of("EQUIPMENT_TAB");
    int consumeTab = InventoryTabIndex.of("CONSUME_TAB");
    try (Connection conn = db.open();
        Statement st = conn.createStatement()) {
      st.executeUpdate("DELETE FROM p9_fishing WHERE owner=1");
      st.executeUpdate("DELETE FROM character_inventory WHERE character_id=1");
    }

    // 1. Cross-tab same slot_index: EQUIPMENT_TAB bait-like item must NEVER be consumed
    insertInv(db, 1, equipTab, 2, "Equip_Bait_Charm", 1);
    world.observe(7, "town", new Vec(3, 1, 3), 100L);
    rejects(
        () -> Phase9HomesteadActivities.prepareWithBait(game, world, 7, 101L, 2),
        "prepareWithBait rejects when only EQUIPMENT_TAB has Bait-named item at slot 2");
    check(
        scalar(
                db,
                "SELECT stack_count FROM character_inventory WHERE character_id=1 AND tab=? AND slot_index=2",
                equipTab)
            == 1,
        "EQUIPMENT_TAB item untouched when CONSUME_TAB slot is empty");
    check(scalar(db, "SELECT count(*) FROM p9_fishing WHERE owner=1") == 0, "no cast created on tab mismatch");

    insertInv(db, 1, consumeTab, 2, "Consume_Fishing_Bait_02", 4);
    String baitId = Phase9HomesteadActivities.prepareWithBait(game, world, 7, 102L, 2);
    check("Consume_Fishing_Bait_02".equals(baitId), "consumed bait from CONSUME_TAB at slot 2");
    check(
        scalar(
                db,
                "SELECT stack_count FROM character_inventory WHERE character_id=1 AND tab=? AND slot_index=2",
                equipTab)
            == 1,
        "EQUIPMENT_TAB item preserved when CONSUME_TAB shares slot 2");
    check(
        scalar(
                db,
                "SELECT stack_count FROM character_inventory WHERE character_id=1 AND tab=? AND slot_index=2",
                consumeTab)
            == 3,
        "CONSUME_TAB bait decremented from 4 to 3");

    // 2. Duplicate cast during active window rejected without deducting bait
    rejectsWithMessage(
        () -> Phase9HomesteadActivities.prepareWithBait(game, world, 7, 103L, 2),
        "Active fishing cast already exists",
        "duplicate prepareWithBait rejected during active cast");
    rejectsWithMessage(
        () -> Phase9HomesteadActivities.prepareWithBaitItem(game, world, 7, 104L, "Consume_Fishing_Bait_02"),
        "Active fishing cast already exists",
        "duplicate prepareWithBaitItem rejected during active cast");
    check(
        scalar(
                db,
                "SELECT stack_count FROM character_inventory WHERE character_id=1 AND tab=? AND slot_index=2",
                consumeTab)
            == 3,
        "bait count unchanged after duplicate cast rejections");

    // 3. Clock rollback (now < at) rejects catch without falsely expiring/deleting active cast
    clock.sec -= 5;
    world.observe(7, "town", new Vec(3, 1, 3), 200L);
    rejects(() -> game.catchFishDetail(world, 7, 201L), "clock rollback catch rejected");
    check(scalar(db, "SELECT count(*) FROM p9_fishing WHERE owner=1") == 1, "clock rollback preserves active cast");
    clock.sec += 5;

    // 4. Cancel active cast allows subsequent prepareWithBait and deducts 1 bait
    Phase9HomesteadActivities.cancel(game);
    check(scalar(db, "SELECT count(*) FROM p9_fishing WHERE owner=1") == 0, "cancel removes active cast");
    Phase9HomesteadActivities.prepareWithBait(game, world, 7, 300L, 2);
    check(
        scalar(
                db,
                "SELECT stack_count FROM character_inventory WHERE character_id=1 AND tab=? AND slot_index=2",
                consumeTab)
            == 2,
        "prepareWithBait after cancel deducts 1 bait");

    // 5. After timeout (>20s), re-casting with bait auto-purges expired cast and deducts 1 bait
    clock.sec += 25;
    world.observe(7, "town", new Vec(3, 1, 3), 25_000_000_000L);
    Phase9HomesteadActivities.prepareWithBait(game, world, 7, 25_000_000_010L, 2);
    check(
        scalar(
                db,
                "SELECT stack_count FROM character_inventory WHERE character_id=1 AND tab=? AND slot_index=2",
                consumeTab)
            == 1,
        "re-cast after timeout deducts 1 bait");
    check(
        scalar(db, "SELECT at FROM p9_fishing WHERE owner=1") == clock.sec,
        "expired cast replaced with fresh timestamp");

    // 6. After timeout (>20s), different actor reeling in purges expired cast and throws expired
    clock.sec += 25;
    world.observe(9, "town", new Vec(3, 1, 3), 50_000_000_000L);
    rejectsWithMessage(
        () -> game.catchFishDetail(world, 9, 50_000_000_010L),
        "Fishing cast expired",
        "cross-actor reel-in on expired cast throws expired");
    check(
        scalar(db, "SELECT count(*) FROM p9_fishing WHERE owner=1") == 0,
        "cross-actor reel-in purges expired cast row");

    // 7. Explicit tab overload + authoritative inventory_tab_map lookup
    try (Connection conn = db.open();
        Statement st = conn.createStatement()) {
      st.execute(
          "CREATE TABLE IF NOT EXISTS inventory_tab_map("
              + "tab_value INTEGER PRIMARY KEY,scope TEXT NOT NULL,code TEXT NOT NULL,"
              + "name_cn TEXT NOT NULL,evidence TEXT)");
      st.execute(
          "INSERT OR REPLACE INTO inventory_tab_map VALUES(11,'ROLE','CONSUME_TAB','消耗','test')");
    }
    insertInv(db, 1, 11, 6, "Consume_Mapped_Bait", 2);
    try (Connection conn = db.open()) {
      String mapped = HomesteadInventoryBridge.consumeBaitAtSlot(conn, 1, 6);
      check("Consume_Mapped_Bait".equals(mapped), "inventory_tab_map resolves authoritative CONSUME_TAB");
      String explicit = HomesteadInventoryBridge.consumeBaitAtSlot(conn, 1, 2, equipTab);
      check("Equip_Bait_Charm".equals(explicit), "explicit tab overload consumes requested tab");
    }
    try (Connection conn = db.open();
        Statement st = conn.createStatement()) {
      st.execute("DROP TABLE inventory_tab_map");
    }

    // 8. Minimal 3-column character_inventory (no slot_index/tab) fails fast on consumeBaitAtSlot
    Path minDir = Files.createTempDirectory("g06-min-inv-");
    try {
      Properties props = new Properties();
      props.setProperty("singleplayer.rebalance.enabled", "true");
      try (Database minDb = new Database(minDir.resolve("min.db").toString(), SoloBalance.from(props));
          Connection conn = minDb.open();
          Statement st = conn.createStatement()) {
        st.execute(
            "CREATE TABLE character_inventory("
                + "character_id INTEGER NOT NULL,item_id TEXT NOT NULL,stack_count INTEGER NOT NULL)");
        st.execute("INSERT INTO character_inventory VALUES(1,'Consume_Fishing_Bait_01',2)");
        rejects(
            () -> HomesteadInventoryBridge.consumeBaitAtSlot(conn, 1, 0),
            "minimal 3-column inventory rejects consumeBaitAtSlot");
      }
    } finally {
      deleteTree(minDir);
    }

    // 9. FishingDropRuleInfos.xml read-only fallback probing
    Path fallbackRoot = Files.createTempDirectory("g06-fish-fallback-");
    try {
      Path xmlDir = Files.createDirectories(fallbackRoot.resolve("Common/Database"));
      Files.writeString(
          xmlDir.resolve("FishingDropRuleInfos.xml"),
          """
          <allm><DropRules>
            <item><ItemId value="Fish_Fallback_Trout"/><Grade value="HIGH"/><Weight value="100"/><InventoryTab value="MATERIAL_TAB"/></item>
          </DropRules></allm>""");
      var picked = Phase9HomesteadActivities.pickFishLoot(fallbackRoot.toString(), 42L);
      check("Fish_Fallback_Trout".equals(picked.itemId()), "FishingDropRuleInfos.xml fallback loaded");
    } finally {
      deleteTree(fallbackRoot);
    }
  }

  private static void testBridgeCapacityTabAndMultiStack(Path dir) throws Exception {
    Path subDir = Files.createDirectories(dir.resolve("bridge-cases"));
    Properties props = new Properties();
    props.setProperty("singleplayer.rebalance.enabled", "true");

    // 1. Missing character_inventory_expansion & empty InventoryExtendLevelInfo fallback
    try (Database db = new Database(subDir.resolve("cap.db").toString(), SoloBalance.from(props))) {
      seed(subDir, db);
      try (Connection conn = db.open();
          Statement st = conn.createStatement()) {
        st.execute(
            "CREATE TABLE inventory_tab_map(tab_value INTEGER PRIMARY KEY,scope TEXT NOT NULL,"
                + "code TEXT NOT NULL,name_cn TEXT NOT NULL,evidence TEXT)");
        st.execute(
            "INSERT INTO inventory_tab_map VALUES"
                + "(3,'ROLE','MATERIAL_TAB','材料','test'),"
                + "(6,'PET','PET_TAB','宠物','test'),"
                + "(99,'ROLE','PENDING','待定','test')");
        st.execute(
            "CREATE TABLE InventoryExtendLevelInfo("
                + "src_file TEXT,ExpandLevel INTEGER,SlotSize INTEGER,CashInventoryNumber INTEGER)");
        st.execute(
            "INSERT INTO InventoryExtendLevelInfo VALUES('GeneralInfo_CN.xml',1,40,0)");
        // character_inventory_expansion intentionally absent -> must NOT throw SQLiteException
        int capWithoutExp = HomesteadInventoryBridge.resolveCapacity(conn, 1, 3);
        check(
            capWithoutExp == Math.max(1, FeatureConfig.INVENTORY_CAP),
            "resolveCapacity falls back when character_inventory_expansion is missing");
        HomesteadInventoryBridge.grantItem(conn, 1, "Herb_NoExp", "MATERIAL_TAB", "LOW", 2);
        check(
            scalar(db, "SELECT stack_count FROM character_inventory WHERE character_id=1 AND item_id='Herb_NoExp'")
                == 2,
            "grantItem succeeds when character_inventory_expansion is missing");

        // Add character_inventory_expansion but remove GeneralInfo_CN.xml -> must NOT throw IllegalStateException
        st.execute(
            "CREATE TABLE character_inventory_expansion("
                + "character_id INTEGER PRIMARY KEY,paid_expand_level INTEGER DEFAULT 0)");
        st.execute("DELETE FROM InventoryExtendLevelInfo");
        int capEmptyConfig = HomesteadInventoryBridge.resolveCapacity(conn, 1, 3);
        check(
            capEmptyConfig == Math.max(1, FeatureConfig.INVENTORY_CAP),
            "resolveCapacity falls back when InventoryExtendLevelInfo has no GeneralInfo_CN.xml");

        // Restore GeneralInfo_CN.xml -> uses authoritative InventoryCapacityDao capacity
        st.execute(
            "INSERT INTO InventoryExtendLevelInfo VALUES('GeneralInfo_CN.xml',1,40,0)");
        int capAuthoritative = HomesteadInventoryBridge.resolveCapacity(conn, 1, 3);
        check(capAuthoritative >= 40, "resolveCapacity uses InventoryCapacityDao when all 3 tables ready");

        // 2. Authoritative inventory_tab_map + ItemInfo.InventoryTab resolution
        st.execute(
            "CREATE TABLE ItemInfo(row_id INTEGER PRIMARY KEY,Id TEXT,MaxStackCount INTEGER,"
                + "EquipInfo_MaxDurability REAL,InventoryTab TEXT)");
        st.execute(
            "INSERT INTO ItemInfo VALUES"
                + "(1,'Pet_Egg_Mapped',5,100,'PET_TAB'),"
                + "(2,'Item_Pending_Tab',5,100,'PENDING'),"
                + "(3,'Item_Stack5',5,100,'MATERIAL_TAB'),"
                + "(4,'Item_ZeroStack',0,100,'MATERIAL_TAB')");
        check(
            HomesteadInventoryBridge.resolveTab(conn, "Pet_Egg_Mapped", "MATERIAL_TAB") == 6,
            "resolveTab prefers ItemInfo.InventoryTab via inventory_tab_map (PET_TAB->6)");
        check(
            HomesteadInventoryBridge.resolveTab(conn, "Unknown_Item", "PET_TAB") == 6,
            "resolveTab maps fallbackTabCode via inventory_tab_map");
        check(
            HomesteadInventoryBridge.resolveTab(conn, "Item_Pending_Tab", "UNMAPPED_CODE")
                == InventoryTabIndex.of("UNMAPPED_CODE"),
            "resolveTab ignores PENDING and falls back to InventoryTabIndex.of");
        HomesteadInventoryBridge.grantItem(conn, 1, "Pet_Egg_Mapped", "MATERIAL_TAB", "RARE", 1);
        check(
            scalar(db, "SELECT tab FROM character_inventory WHERE character_id=1 AND item_id='Pet_Egg_Mapped'")
                == 6,
            "grantItem writes authoritative tab from inventory_tab_map");

        // 3. MaxStackCount=5 multi-slot split: count=8 -> 5 + 3
        st.execute("DELETE FROM character_inventory WHERE character_id=1");
        HomesteadInventoryBridge.grantItem(conn, 1, "Item_Stack5", "MATERIAL_TAB", "HIGH", 8);
        List<Integer> stacks = new ArrayList<>();
        try (PreparedStatement ps =
            conn.prepareStatement(
                "SELECT stack_count FROM character_inventory WHERE character_id=1 "
                    + "AND item_id='Item_Stack5' ORDER BY slot_index")) {
          try (ResultSet rs = ps.executeQuery()) {
            while (rs.next()) {
              stacks.add(rs.getInt(1));
            }
          }
        }
        check(
            stacks.size() == 2 && stacks.get(0) == 5 && stacks.get(1) == 3,
            "MaxStackCount=5 splits count=8 into 5+3 across two slots");

        // MaxStackCount <= 0 falls back to DEFAULT_MAX_STACK (9999)
        HomesteadInventoryBridge.grantItem(conn, 1, "Item_ZeroStack", "MATERIAL_TAB", "LOW", 12);
        check(
            scalar(db, "SELECT count(*) FROM character_inventory WHERE character_id=1 AND item_id='Item_ZeroStack'")
                == 1
                && scalar(db, "SELECT stack_count FROM character_inventory WHERE character_id=1 AND item_id='Item_ZeroStack'")
                    == 12,
            "MaxStackCount<=0 falls back to DEFAULT_MAX_STACK");

        // 4. Only 1 free slot left + partial stack(4) cannot fit count=8 (needs 2 new slots) -> atomic rollback
        st.execute("DELETE FROM character_inventory WHERE character_id=1");
        int cap = HomesteadInventoryBridge.resolveCapacity(conn, 1, 3);
        insertInv(db, 1, 3, 0, "Item_Stack5", 4);
        for (int s = 1; s < cap - 1; s++) {
          insertInv(db, 1, 3, s, "Filler_" + s, 1);
        }
        // Exactly 1 free slot (cap - 1) and 1 existing space on slot 0 -> max capacity 6 < 8
        Phase9Endgame txGame = new Phase9Endgame(db, 1, subDir.toString(), new TestClock());
        long goldBefore = scalar(db, "SELECT gold FROM game_character WHERE id=1");
        long goodsBefore = txGame.count("Item_Stack5");
        rejects(
            () ->
                txGame.write(
                    txConn -> {
                      txGame.credit(txConn, "Item_Stack5", 8);
                      txGame.gold(txConn, 100);
                      HomesteadInventoryBridge.grantItem(
                          txConn, 1, "Item_Stack5", "MATERIAL_TAB", "HIGH", 8);
                      return true;
                    }),
            "multi-slot grant with only 1 free slot throws INVENTORY_FULL");
        check(
            scalar(db, "SELECT stack_count FROM character_inventory WHERE character_id=1 AND slot_index=0")
                == 4,
            "existing partial stack untouched on multi-slot INVENTORY_FULL");
        check(
            scalar(db, "SELECT count(*) FROM character_inventory WHERE character_id=1 AND slot_index=" + (cap - 1))
                == 0,
            "last free slot untouched on multi-slot INVENTORY_FULL");
        check(
            scalar(db, "SELECT gold FROM game_character WHERE id=1") == goldBefore,
            "gold rolled back on multi-slot INVENTORY_FULL");
        check(
            txGame.count("Item_Stack5") == goodsBefore,
            "p9_goods rolled back on multi-slot INVENTORY_FULL");
      }
    }

    // 5. Missing required column in character_inventory fails fast with IllegalStateException
    try (Database brokenDb =
        new Database(subDir.resolve("broken-inv.db").toString(), SoloBalance.from(props))) {
      try (Connection conn = brokenDb.open();
          Statement st = conn.createStatement()) {
        // Absent character_inventory table (e.g. Phase18PlantDisplayProof) returns cleanly
        HomesteadInventoryBridge.grantItem(conn, 1, "Herb_NoTable", "MATERIAL_TAB", "LOW", 1);

        st.execute("CREATE TABLE character_inventory(character_id INTEGER NOT NULL)");
        boolean failedFast = false;
        try {
          HomesteadInventoryBridge.grantItem(conn, 1, "Herb_Broken", "MATERIAL_TAB", "LOW", 1);
        } catch (IllegalStateException expected) {
          failedFast = true;
        }
        check(failedFast, "character_inventory missing item_id fails fast with IllegalStateException");
      }
    }

    // 6. Minimal character_inventory (no slot_index/tab) honors maxStack & equipped=0 & pre-check
    try (Database minDb =
        new Database(subDir.resolve("minimal-inv.db").toString(), SoloBalance.from(props))) {
      try (Connection conn = minDb.open();
          Statement st = conn.createStatement()) {
        st.execute(
            "CREATE TABLE character_inventory("
                + "character_id INTEGER,item_id TEXT,stack_count INTEGER,equipped INTEGER DEFAULT 0)");
        st.execute("CREATE TABLE ItemInfo(row_id INTEGER PRIMARY KEY,Id TEXT,MaxStackCount INTEGER)");
        st.execute("INSERT INTO ItemInfo VALUES(1,'Min_Stack5',5)");
        st.execute("INSERT INTO character_inventory VALUES(1,'Min_Stack5',2,1)");
        HomesteadInventoryBridge.grantItem(conn, 1, "Min_Stack5", "MATERIAL_TAB", "LOW", 8);
        check(
            scalar(minDb, "SELECT stack_count FROM character_inventory WHERE character_id=1 AND equipped=1")
                == 2,
            "grantMinimal does not mutate equipped=1 row");
        check(
            scalar(minDb, "SELECT count(*) FROM character_inventory WHERE character_id=1 AND equipped=0")
                == 2
                && scalar(minDb, "SELECT sum(stack_count) FROM character_inventory WHERE character_id=1 AND equipped=0")
                    == 8,
            "grantMinimal splits count=8 into 2 unequipped rows under MaxStackCount=5");
      }
    }
  }

  private static void deleteTree(Path root) throws Exception {
    try (var walk = Files.walk(root)) {
      walk.sorted(Comparator.reverseOrder()).forEach(p -> p.toFile().delete());
    }
  }

  public static void main(String[] args) throws Exception {
    Path dir = Files.createTempDirectory("loop-g06-homestead-");
    Path dbFile = dir.resolve("homestead.db");
    Properties props = new Properties();
    props.setProperty("singleplayer.rebalance.enabled", "true");
    try (Database db = new Database(dbFile.toString(), SoloBalance.from(props))) {
      seed(dir, db);
      testPlantLifecycle(dir, db);
      testFishingLifecycle(dir, db);
      testInventoryFullRollback(dir, db);
      testFishingHardening(dir, db);
      testBridgeCapacityTabAndMultiStack(dir);
      testTimedAndExpiredStacksNotMerged(dir);
      testSlotUnlockAccelerationAndMultiSlot(dir, db);
      testOnlinePlantRouterLifecycle(dir, db);
    }
    testOfflineMaturityReopen(dir, dbFile, props);
    try (Database _noop = null) {
      System.out.println("LoopG06HomesteadLifecycleRegression PASS assertions=" + passed);
    } finally {
      deleteTree(dir);
    }
  }

  private static void testSlotUnlockAccelerationAndMultiSlot(Path dir, Database db)
      throws Exception {
    TestClock clock = new TestClock();
    Phase9Endgame game = new Phase9Endgame(db, 1, dir.toString(), clock);
    int matTab = InventoryTabIndex.of("MATERIAL_TAB");
    int consumeTab = InventoryTabIndex.of("CONSUME_TAB");
    try (Connection conn = db.open();
        Statement st = conn.createStatement()) {
      st.executeUpdate("DELETE FROM character_inventory WHERE character_id=1");
      st.executeUpdate("DELETE FROM p9_garden WHERE owner=1");
    }

    // 1. Normalized catalog cache key & slot limits from PlantInfo_CN.xml
    var limits = Phase9Plants.slotLimits(dir.toString());
    check(limits.freeSlots() == 1 && limits.premiumSlots() == 2, "slot limits parsed from XML");
    check(
        Phase9Plants.catalog(dir.toString()) == Phase9Plants.catalog(dir.resolve(".").toString()),
        "Phase9Plants.catalog normalizes root path key");

    // 2. Slot unlock persistence, strict locked-slot rejection, and clarified sow semantics
    check(
        Phase9HomesteadActivities.unlockedSlots(game) == Phase9HomesteadActivities.MAX_GARDEN_SLOTS,
        "uninitialized character defaults to legacy MAX_GARDEN_SLOTS");
    check(Phase9HomesteadActivities.initGardenSlots(game) == 1, "initGardenSlots starts at FreeSlotMaxCount=1");
    check(Phase9HomesteadActivities.unlockedSlots(game) == 1, "unlockedSlots reads persisted 1");
    insertInv(db, 1, matTab, 0, "Plant_Seed_Plant_Low_Herb", 2);
    long goldBeforeLocked = scalar(db, "SELECT gold FROM game_character WHERE id=1");
    rejects(() -> game.sow("Plant_Low_Herb", 1), "sow rejects locked slot 1");
    rejects(
        () -> Phase9HomesteadActivities.sowWithSeed(game, "Plant_Low_Herb", 1, "Plant_Seed_Plant_Low_Herb"),
        "sowWithSeed rejects locked slot 1");
    check(scalar(db, "SELECT gold FROM game_character WHERE id=1") == goldBeforeLocked, "locked sow preserves gold");
    check(
        scalar(db, "SELECT stack_count FROM character_inventory WHERE character_id=1 AND item_id='Plant_Seed_Plant_Low_Herb'")
            == 2,
        "locked sowWithSeed preserves seed");

    rejects(() -> Phase9HomesteadActivities.unlockGardenSlot(game, 0), "cannot re-unlock slot 0");
    rejects(() -> Phase9HomesteadActivities.unlockGardenSlot(game, 2), "cannot skip slot 1");
    rejects(() -> Phase9HomesteadActivities.unlockGardenSlot(game, -1), "reject negative unlock slot");
    rejects(() -> Phase9HomesteadActivities.unlockGardenSlot(game, 6), "reject out-of-bounds unlock slot");
    check(Phase9HomesteadActivities.unlockGardenSlot(game, 1) == 2, "unlock slot 1 -> 2 unlocked slots");
    check(Phase9HomesteadActivities.unlockedSlots(game) == 2, "unlockedSlots reflects 2");
    check(Phase9HomesteadActivities.initGardenSlots(game) == 2, "initGardenSlots does not downgrade unlocked count");

    // Default sow is gold-only compatibility path and does not silently consume inventory seed
    game.sow("Plant_Low_Herb", 0);
    check(
        scalar(db, "SELECT stack_count FROM character_inventory WHERE character_id=1 AND item_id='Plant_Seed_Plant_Low_Herb'")
            == 2,
        "default sow does not silently consume seed");
    // Strict sowWithSeed in newly unlocked slot 1 consumes seed + gold
    Phase9HomesteadActivities.sowWithSeed(game, "Plant_Low_Herb", 1, "Plant_Seed_Plant_Low_Herb");
    check(
        scalar(db, "SELECT stack_count FROM character_inventory WHERE character_id=1 AND item_id='Plant_Seed_Plant_Low_Herb'")
            == 1,
        "sowWithSeed consumes 1 seed in unlocked slot 1");

    // 3. Same-species multi-slot presentation (summon + summonSlot + isolated dismissal)
    PlantPresentation.summon(game, "Plant_Low_Herb");
    check(game.plantView.displayedSlot() == 0, "summon selects lowest owned slot when same species in 0 and 1");
    PlantPresentation.summonSlot(game, 1);
    check(game.plantView.displayedSlot() == 1, "summonSlot switches display to slot 1");
    rejects(() -> PlantPresentation.summonSlot(game, 4), "summonSlot rejects empty slot");
    rejects(() -> PlantPresentation.summonSlot(game, -1), "summonSlot rejects negative slot");
    rejects(() -> PlantPresentation.summonSlot(game, 6), "summonSlot rejects out-of-bounds slot");
    game.uproot(1);
    check(game.plantView.displayedSlot() == -1, "uproot dismisses displayed slot 1");
    check(game.activeGardenSlots().size() == 1 && game.activeGardenSlots().getFirst().slot() == 0,
        "uprooting slot 1 keeps slot 0 intact");
    PlantPresentation.summon(game, "Plant_Low_Herb");
    check(game.plantView.displayedSlot() == 0, "summon displays remaining slot 0");
    game.sow("Plant_Low_Herb", 1);
    game.uproot(1);
    check(game.plantView.displayedSlot() == 0, "uprooting non-displayed slot 1 preserves displayed slot 0");

    // 4. Growth acceleration (15s per food, atomic deduction, clamp to now, mature rejection)
    insertInv(db, 1, consumeTab, 0, "CN_ACBindCash_Plant_Food_01", 5);
    insertInv(db, 1, consumeTab, 1, "Consume_HP_Potion", 2);
    long readyBefore = scalar(db, "SELECT ready FROM p9_garden WHERE owner=1 AND slot=0");
    rejects(
        () -> Phase9HomesteadActivities.accelerateGrowth(game, 0, "CN_ACBindCash_Plant_Food_01", 0),
        "accelerateGrowth rejects count=0");
    rejects(
        () -> Phase9HomesteadActivities.accelerateGrowth(game, 0, "Consume_HP_Potion", 1),
        "accelerateGrowth rejects non-food item");
    rejects(
        () -> Phase9HomesteadActivities.accelerateGrowth(game, 1, "CN_ACBindCash_Plant_Food_01", 1),
        "accelerateGrowth rejects empty slot");
    rejects(
        () -> Phase9HomesteadActivities.accelerateGrowth(game, 0, "CN_ACBindCash_Plant_Food_01", 10),
        "accelerateGrowth rejects insufficient food");
    check(
        scalar(db, "SELECT ready FROM p9_garden WHERE owner=1 AND slot=0") == readyBefore,
        "failed accelerateGrowth rolls back ready time");
    check(
        scalar(db, "SELECT stack_count FROM character_inventory WHERE character_id=1 AND item_id='CN_ACBindCash_Plant_Food_01'")
            == 5,
        "failed accelerateGrowth preserves food stack");

    long readyAfter2 =
        Phase9HomesteadActivities.accelerateGrowth(game, 0, "CN_ACBindCash_Plant_Food_01", 2);
    check(readyAfter2 == readyBefore - 30L, "2 plant foods reduce ready by 30s");
    check(
        scalar(db, "SELECT stack_count FROM character_inventory WHERE character_id=1 AND item_id='CN_ACBindCash_Plant_Food_01'")
            == 3,
        "food stack decremented by 2");
    clock.sec += 80;
    rejects(() -> game.harvest(0), "still immature with 10s remaining");
    long readyClamped =
        Phase9HomesteadActivities.accelerateGrowth(game, 0, "CN_ACBindCash_Plant_Food_01", 1);
    check(readyClamped == clock.sec, "accelerateGrowth clamps ready to ctx.now()");
    check(
        scalar(db, "SELECT stack_count FROM character_inventory WHERE character_id=1 AND item_id='CN_ACBindCash_Plant_Food_01'")
            == 2,
        "clamped acceleration consumed 1 food");
    rejects(
        () -> Phase9HomesteadActivities.accelerateGrowth(game, 0, "CN_ACBindCash_Plant_Food_01", 1),
        "accelerateGrowth rejects already-mature plant");
    check(
        scalar(db, "SELECT stack_count FROM character_inventory WHERE character_id=1 AND item_id='CN_ACBindCash_Plant_Food_01'")
            == 2,
        "mature acceleration rejection preserves food");

    // 5. Concurrent multi-threaded harvest: strictly idempotent (1 of 8 succeeds)
    long goldBeforeConc = scalar(db, "SELECT gold FROM game_character WHERE id=1");
    long essenceBeforeConc = game.count("P9_Essence");
    long rewardBeforeConc = game.count("Plant_Harvest_Plant_Low_Herb");
    long traitsBeforeConc =
        scalar(db, "SELECT coalesce(sum(v),0) FROM p9_traits WHERE owner=1 AND k='harvests'");
    int threads = 8;
    CyclicBarrier barrier = new CyclicBarrier(threads);
    AtomicInteger okCount = new AtomicInteger();
    AtomicInteger rejectCount = new AtomicInteger();
    try (ExecutorService pool = Executors.newFixedThreadPool(threads)) {
      List<Future<?>> futures = new ArrayList<>();
      for (int i = 0; i < threads; i++) {
        futures.add(
            pool.submit(
                () -> {
                  try {
                    barrier.await();
                    game.harvest(0);
                    okCount.incrementAndGet();
                  } catch (IllegalArgumentException expected) {
                    rejectCount.incrementAndGet();
                  } catch (Exception ex) {
                    throw new RuntimeException(ex);
                  }
                }));
      }
      for (Future<?> f : futures) {
        f.get();
      }
    }
    check(okCount.get() == 1 && rejectCount.get() == threads - 1, "concurrent harvest strictly idempotent");
    check(scalar(db, "SELECT gold FROM game_character WHERE id=1") == goldBeforeConc + 20, "concurrent harvest gold once");
    check(game.count("P9_Essence") == essenceBeforeConc + 1, "concurrent harvest essence once");
    check(game.count("Plant_Harvest_Plant_Low_Herb") == rewardBeforeConc + 1, "concurrent harvest reward once");
    check(
        scalar(db, "SELECT coalesce(sum(v),0) FROM p9_traits WHERE owner=1 AND k='harvests'")
            == traitsBeforeConc + 1,
        "concurrent harvest trait once");
    check(game.plantView.displayedSlot() == -1, "harvest dismisses displayed slot 0");

    // 6. Seed an immature plant for offline reopen maturity check
    game.sow("Plant_Low_Herb", 1);
    check(
        Phase9HomesteadActivities.activeSlotStatuses(game).getFirst().remainingSeconds() == 120L,
        "plant seeded before DB close");
  }

  private static void testOfflineMaturityReopen(Path dir, Path dbFile, Properties props)
      throws Exception {
    TestClock offlineClock = new TestClock();
    offlineClock.sec += 80 + 120;
    try (Database reopened = new Database(dbFile.toString(), SoloBalance.from(props))) {
      Phase9Endgame game = new Phase9Endgame(reopened, 1, dir.toString(), offlineClock);
      check(
          Phase9HomesteadActivities.unlockedSlots(game) == 2,
          "unlockedSlots persisted across DB reopen");
      var statuses = Phase9HomesteadActivities.activeSlotStatuses(game);
      check(
          statuses.size() == 1
              && statuses.getFirst().slot() == 1
              && statuses.getFirst().mature()
              && statuses.getFirst().stage() == Phase9Plants.GrowthStage.MATURE
              && statuses.getFirst().remainingSeconds() == 0L,
          "plant matured offline across DB reopen");
      long rewardBefore = game.count("Plant_Harvest_Plant_Low_Herb");
      game.harvest(1);
      rejects(() -> game.harvest(1), "offline mature plant cannot be harvested twice");
      check(
          game.count("Plant_Harvest_Plant_Low_Herb") == rewardBefore + 1,
          "offline harvest granted reward once");
      check(game.activeGardenSlots().isEmpty(), "garden empty after offline harvest");
    }
  }

  private static Packet wireEnvelope(int op, Object... fields) {
    Phase9Wire.Shape shape =
        Phase9Wire.shapes().stream().filter(s -> s.opcode() == op).findFirst().orElseThrow();
    byte[] payload = Phase9Wire.encode(new Phase9Wire.Request(shape, List.of(fields)));
    byte[] framed = Arrays.copyOf(payload, payload.length + 3);
    int crc = 0;
    PacketWriter header =
        new PacketWriter()
            .u16(FrameCodec.HEADER_LEN + framed.length)
            .u16(FrameCodec.HASH_NETSTREAM)
            .u16(op);
    for (byte v : header.bytes(payload).u8(0).toByteArray()) {
      crc ^= (v & 255) << 8;
      for (int i = 0; i < 8; i++) {
        crc = ((crc << 1) ^ ((crc & 32768) != 0 ? 0x8005 : 0)) & 65535;
      }
    }
    framed[framed.length - 2] = (byte) (crc >>> 8);
    framed[framed.length - 1] = (byte) crc;
    return new Packet(op, framed);
  }

  @SuppressWarnings("unchecked")
  private static void verifySyncPacket(
      Packet syncPacket, long expectedPlantHash, int expectedHarvestCount, List<Integer> expectedRewards) {
    check(syncPacket.opcode() == 0xC911, "0xC911 SyncAccountInfo opcode");
    var decoded = NativeStructuredCodec.decode(0xC911, syncPacket.body());
    List<Map<String, Object>> harvested =
        (List<Map<String, Object>>) decoded.values().get("HarvestedPlants");
    List<Map<String, Object>> rewarded =
        (List<Map<String, Object>>) decoded.values().get("RewardedPlantCollectionIndices");
    boolean matchedPlant = false;
    for (Map<String, Object> entry : harvested) {
      long key = ((Number) entry.get("Key")).longValue();
      int count = ((Number) entry.get("Value")).intValue();
      if (key == expectedPlantHash && count == expectedHarvestCount) {
        matchedPlant = true;
      }
    }
    check(matchedPlant, "0xC911 HarvestedPlants contains expected hash and count");
    List<Integer> actualRewards = new ArrayList<>();
    for (Map<String, Object> entry : rewarded) {
      actualRewards.add(((Number) entry.get("Value")).intValue());
    }
    check(actualRewards.equals(expectedRewards), "0xC911 RewardedPlantCollectionIndices matches");
  }

  private static void testOnlinePlantRouterLifecycle(Path dir, Database db) throws Exception {
    Path routerDir = Files.createDirectories(dir.resolve("online-router"));
    Properties props = new Properties();
    props.setProperty("singleplayer.rebalance.enabled", "true");
    try (Database routerDb =
        new Database(routerDir.resolve("router.db").toString(), SoloBalance.from(props))) {
      seed(routerDir, routerDb);
      TestClock clock = new TestClock();
      PlantViewSession view = new PlantViewSession(1);
      Phase9Endgame game = new Phase9Endgame(routerDb, 1, routerDir.toString(), clock, null, view);
      int matTab = InventoryTabIndex.of("MATERIAL_TAB");
      int consumeTab = InventoryTabIndex.of("CONSUME_TAB");
      check(Phase9HomesteadActivities.initGardenSlots(game) == 1, "router starts with 1 free slot");

      // 1. Missing seed on 0x848B must atomically reject without changing gold/garden
      long goldStart = scalar(routerDb, "SELECT gold FROM game_character WHERE id=1");
      Packet noSeed =
          Phase9GameplayRouter.dispatch(game, wireEnvelope(0x848B, "Plant_Low_Herb"), null, 1, 1L);
      PacketReader noSeedReader = new PacketReader(noSeed.body());
      check(
          noSeed.opcode() == 0x9EDB && noSeedReader.u32() == 1 && noSeedReader.u32() == 0,
          "0x848B rejects missing seed with Result=1 NpcSerial=0");
      check(
          scalar(routerDb, "SELECT gold FROM game_character WHERE id=1") == goldStart,
          "missing seed preserves gold");
      check(game.activeGardenSlots().isEmpty(), "missing seed leaves garden empty");

      // 2. Online sow via 0x848B with valid seed -> non-zero NpcSerial + seed/gold deduction
      insertInv(routerDb, 1, matTab, 0, "Plant_Seed_Plant_Low_Herb", 2);
      insertInv(routerDb, 1, matTab, 1, "Plant_Seed_Plant_Rare_Orchid", 1);
      insertInv(routerDb, 1, consumeTab, 0, "cn_lowercase_plant_food_01", 3);
      Packet sowed =
          Phase9GameplayRouter.dispatch(game, wireEnvelope(0x848B, "Plant_Low_Herb"), null, 1, 2L);
      PacketReader sowedReader = new PacketReader(sowed.body());
      long sowResult = sowedReader.u32();
      int sowNpcSerial = (int) sowedReader.u32();
      check(
          sowed.opcode() == 0x9EDB && sowResult == 0 && sowNpcSerial > 0,
          "0x848B online sow returns Result=0 and non-zero NpcSerial");
      check(view.displayedSlot() == 0 && view.displayedNpcSerial() == sowNpcSerial, "PlantViewSession tracks summoned slot");
      check(
          scalar(routerDb, "SELECT stack_count FROM character_inventory WHERE character_id=1 AND item_id='Plant_Seed_Plant_Low_Herb'")
              == 1,
          "0x848B online sow deducted 1 seed");

      // Locked slot 1 rejects second species without consuming orchid seed
      Packet lockedSow =
          Phase9GameplayRouter.dispatch(game, wireEnvelope(0x848B, "Plant_Rare_Orchid"), null, 1, 3L);
      check(lockedSow.opcode() == 0x9EDB && lockedSow.body()[0] == 1, "locked slot rejects 0x848B sow");
      check(
          scalar(routerDb, "SELECT stack_count FROM character_inventory WHERE character_id=1 AND item_id='Plant_Seed_Plant_Rare_Orchid'")
              == 1,
          "locked slot preserves orchid seed");

      // 3. 0xB4D4 case-insensitive plant food acceleration + out-of-bounds slot guard
      long readyBefore = scalar(routerDb, "SELECT ready FROM p9_garden WHERE owner=1 AND slot=0");
      Packet badFoodSlot =
          Phase9GameplayRouter.dispatch(
              game,
              wireEnvelope(0xB4D4, List.of(new Phase9Wire.Trace(consumeTab, 0, 1)), 6),
              null,
              1,
              4L);
      check(badFoodSlot.opcode() == 0xAC03 && badFoodSlot.body()[0] == 1, "0xB4D4 rejects slot=6");
      Packet okFood =
          Phase9GameplayRouter.dispatch(
              game,
              wireEnvelope(0xB4D4, List.of(new Phase9Wire.Trace(consumeTab, 0, 2)), 0),
              null,
              1,
              5L);
      check(okFood.opcode() == 0xAC03 && okFood.body()[0] == 0, "0xB4D4 accepts lowercase plant food");
      check(
          scalar(routerDb, "SELECT ready FROM p9_garden WHERE owner=1 AND slot=0")
              == readyBefore - 30L,
          "0xB4D4 accelerated growth by 30s");
      check(
          scalar(routerDb, "SELECT stack_count FROM character_inventory WHERE character_id=1 AND item_id='cn_lowercase_plant_food_01'")
              == 1,
          "0xB4D4 deducted 2 food");

      // 4. 0xF077 out-of-bounds slot guard
      Packet badRevive =
          Phase9GameplayRouter.dispatch(game, wireEnvelope(0xF077, 6, 0, 0), null, 1, 6L);
      check(badRevive.opcode() == 0xB928 && badRevive.body()[0] == 1, "0xF077 rejects slot=6");

      // 5. 0x848B re-summon existing plant + 0x0C24 unsummon (no 0x4D7B emitted)
      Packet resummon =
          Phase9GameplayRouter.dispatch(game, wireEnvelope(0x848B, "Plant_Low_Herb"), null, 1, 7L);
      PacketReader resummonReader = new PacketReader(resummon.body());
      check(
          resummon.opcode() == 0x9EDB
              && resummonReader.u32() == 0
              && (int) resummonReader.u32() == sowNpcSerial,
          "0x848B re-summon keeps non-zero NpcSerial");
      List<Packet> unsummonFrames =
          Phase9GameplayRouter.dispatchFrames(game, wireEnvelope(0x0C24, 0), null, 1, 8L);
      check(unsummonFrames.isEmpty(), "0x0C24 emits no 0x4D7B Remove packet");
      check(view.displayedSlot() == -1 && view.displayedNpcSerial() == 0, "0x0C24 clears PlantViewSession");
      check(
          scalar(routerDb, "SELECT count(*) FROM p9_garden WHERE owner=1 AND slot=0") == 1,
          "0x0C24 preserves planted crop");

      // 6. 0x4C03 first harvest -> IsFirst=1 + 0xC911 SyncAccountInfo push
      clock.sec += 95;
      List<Packet> firstHarvestFrames =
          Phase9GameplayRouter.dispatchFrames(game, wireEnvelope(0x4C03, 0), null, 1, 9L);
      check(firstHarvestFrames.size() == 2, "0x4C03 emits 0x044B reply + 0xC911 sync");
      PacketReader h1 = new PacketReader(firstHarvestFrames.get(0).body());
      check(
          firstHarvestFrames.get(0).opcode() == 0x044B
              && h1.u32() == 0
              && h1.u8() == 1
              && h1.u32() == 0,
          "first harvest sets IsFirst=1");
      long herbHash = Integer.toUnsignedLong(ItemHash.of("Plant_Low_Herb"));
      verifySyncPacket(firstHarvestFrames.get(1), herbHash, 1, List.of());

      // 7. Second harvest of same species -> IsFirst=0 + 0xC911 count=2
      Packet sowAgain =
          Phase9GameplayRouter.dispatch(game, wireEnvelope(0x848B, "Plant_Low_Herb"), null, 1, 10L);
      check(sowAgain.opcode() == 0x9EDB && sowAgain.body()[0] == 0, "second online sow succeeds");
      clock.sec += 125;
      List<Packet> secondHarvestFrames =
          Phase9GameplayRouter.dispatchFrames(game, wireEnvelope(0x4C03, 0), null, 1, 11L);
      check(secondHarvestFrames.size() == 2, "second harvest emits 0x044B + 0xC911");
      PacketReader h2 = new PacketReader(secondHarvestFrames.get(0).body());
      check(
          secondHarvestFrames.get(0).opcode() == 0x044B
              && h2.u32() == 0
              && h2.u8() == 0
              && h2.u32() == 0,
          "second harvest of same species sets IsFirst=0");
      verifySyncPacket(secondHarvestFrames.get(1), herbHash, 2, List.of());

      // 8. 0xFCA0 milestone gated by distinct species count + 0xC911 push
      List<Packet> milestone2Denied =
          Phase9GameplayRouter.dispatchFrames(game, wireEnvelope(0xFCA0, 2), null, 1, 12L);
      check(
          milestone2Denied.size() == 1
              && milestone2Denied.getFirst().opcode() == 0xBBD2
              && milestone2Denied.getFirst().body()[0] == 1,
          "0xFCA0(2) rejected with only 1 distinct harvested species");
      List<Packet> milestone1Ok =
          Phase9GameplayRouter.dispatchFrames(game, wireEnvelope(0xFCA0, 1), null, 1, 13L);
      check(
          milestone1Ok.size() == 2
              && milestone1Ok.get(0).opcode() == 0xBBD2
              && milestone1Ok.get(0).body()[0] == 0,
          "0xFCA0(1) succeeds and pushes 0xC911");
      verifySyncPacket(milestone1Ok.get(1), herbHash, 2, List.of(1));
      List<Packet> milestone1Dup =
          Phase9GameplayRouter.dispatchFrames(game, wireEnvelope(0xFCA0, 1), null, 1, 14L);
      check(
          milestone1Dup.size() == 1 && milestone1Dup.getFirst().body()[0] == 1,
          "duplicate 0xFCA0(1) rejected without 0xC911");

      // 9. Phase9Offline sow/harvest CLI compatibility preserved
      Phase9Offline.dispatch(game, new String[] {"1", "sow", "Plant_Low_Herb"});
      clock.sec += 125;
      Phase9Offline.dispatch(game, new String[] {"1", "harvest", "0"});
      check(game.activeGardenSlots().isEmpty(), "Phase9Offline sow/harvest CLI compatibility preserved");
    }
  }

  private static void insertInvWithExpire(
      Database db, long charId, int tab, int slot, String itemId, int stack, String expireTime)
      throws Exception {
    try (Connection conn = db.open();
        PreparedStatement ps =
            conn.prepareStatement(
                "INSERT INTO character_inventory(character_id,slot_key,slot_index,item_serial,"
                    + "item_id,grade,stack_count,equipped,tab,expire_time) "
                    + "VALUES(?,?,?,(SELECT coalesce(max(item_serial),0)+1 FROM character_inventory),"
                    + "?,'LOW',?,0,?,?)")) {
      ps.setLong(1, charId);
      ps.setInt(2, SlotKey.of(slot));
      ps.setInt(3, slot);
      ps.setString(4, itemId);
      ps.setInt(5, stack);
      ps.setInt(6, tab);
      ps.setString(7, expireTime);
      ps.executeUpdate();
    }
  }

  private static void testTimedAndExpiredStacksNotMerged(Path dir) throws Exception {
    Path subDir = Files.createDirectories(dir.resolve("expire-stack-cases"));
    Properties props = new Properties();
    props.setProperty("singleplayer.rebalance.enabled", "true");
    try (Database db = new Database(subDir.resolve("expire.db").toString(), SoloBalance.from(props))) {
      seed(subDir, db);
      Path xmlDir = Files.createDirectories(subDir.resolve("Common/Database"));
      Files.writeString(
          xmlDir.resolve("FishingDropRules_CN.xml"),
          """
          <allm><DropRules>
            <item><ItemId value="Fish_Timed_Test_Carp"/><Grade value="HIGH"/><Weight value="100"/><InventoryTab value="MATERIAL_TAB"/></item>
          </DropRules></allm>""");
      try (Connection conn = db.open();
          Statement st = conn.createStatement()) {
        st.execute("ALTER TABLE character_inventory ADD COLUMN expire_time TEXT");
      }
      verifyHarvestSkipsTimedAndExpiredStacks(subDir, db);
      verifyFishingSkipsTimedAndExpiredStacks(subDir, db);
      verifyMinimalSkipsTimedAndExpiredStacks(subDir, props);
    }
  }

  private static void verifyHarvestSkipsTimedAndExpiredStacks(Path subDir, Database db)
      throws Exception {
    TestClock clock = new TestClock();
    Phase9Endgame game = new Phase9Endgame(db, 1, subDir.toString(), clock);
    int matTab = InventoryTabIndex.of("MATERIAL_TAB");
    String harvestItem = "Plant_Harvest_Plant_Low_Herb";

    insertInvWithExpire(db, 1, matTab, 0, harvestItem, 1, "2020-01-01 00:00:00");
    insertInvWithExpire(db, 1, matTab, 1, harvestItem, 1, "2099-01-01 00:00:00");
    game.sow("Plant_Low_Herb", 0);
    clock.sec += 125;
    game.harvest(0);

    check(
        scalar(db, "SELECT stack_count FROM character_inventory WHERE character_id=1 AND tab=? AND slot_index=0", matTab)
            == 1,
        "expired harvest stack unchanged at 1");
    check(
        scalar(db, "SELECT stack_count FROM character_inventory WHERE character_id=1 AND tab=? AND slot_index=1", matTab)
            == 1,
        "timed harvest stack unchanged at 1");
    check(
        scalar(
                db,
                "SELECT count(*) FROM character_inventory WHERE character_id=1 AND tab=? AND item_id=? "
                    + "AND slot_index>=2 AND stack_count=1 AND trim(coalesce(expire_time,''))=''",
                matTab,
                harvestItem)
            == 1,
        "permanent harvest reward written to new free slot with empty expire_time");

    // Second harvest merges into the newly created permanent stack (not expired/timed rows)
    game.sow("Plant_Low_Herb", 0);
    clock.sec += 125;
    game.harvest(0);
    check(
        scalar(
                db,
                "SELECT stack_count FROM character_inventory WHERE character_id=1 AND tab=? AND item_id=? "
                    + "AND trim(coalesce(expire_time,''))=''",
                matTab,
                harvestItem)
            == 2,
        "subsequent permanent harvest merges into permanent stack");

    // Full bag with only expired/timed matching rows -> INVENTORY_FULL and rollback
    int cap = FeatureConfig.INVENTORY_CAP;
    try (Connection conn = db.open();
        Statement st = conn.createStatement()) {
      st.executeUpdate("DELETE FROM character_inventory WHERE character_id=1");
    }
    insertInvWithExpire(db, 1, matTab, 0, harvestItem, 1, "2020-01-01 00:00:00");
    insertInvWithExpire(db, 1, matTab, 1, harvestItem, 1, "2099-01-01 00:00:00");
    for (int s = 2; s < cap; s++) {
      insertInvWithExpire(db, 1, matTab, s, "Dummy_Expire_Filler_" + s, 1, null);
    }
    game.sow("Plant_Low_Herb", 0);
    clock.sec += 125;
    long goodsBefore = game.count(harvestItem);
    rejectsWithMessage(
        () -> game.harvest(0),
        "INVENTORY_FULL",
        "full bag with only expired/timed harvest rows throws INVENTORY_FULL");
    check(scalar(db, "SELECT count(*) FROM p9_garden WHERE owner=1 AND slot=0") == 1, "p9_garden rolled back on expire-only full bag");
    check(game.count(harvestItem) == goodsBefore, "p9_goods rolled back on expire-only full bag");
    check(
        scalar(db, "SELECT stack_count FROM character_inventory WHERE character_id=1 AND tab=? AND slot_index=0", matTab)
            == 1
            && scalar(db, "SELECT stack_count FROM character_inventory WHERE character_id=1 AND tab=? AND slot_index=1", matTab)
                == 1,
        "expired/timed harvest rows untouched after INVENTORY_FULL rollback");
  }

  private static void verifyFishingSkipsTimedAndExpiredStacks(Path subDir, Database db)
      throws Exception {
    TestClock clock = new TestClock();
    Phase9Endgame game = new Phase9Endgame(db, 1, subDir.toString(), clock);
    ServerPhysicsWorld world = createWaterWorld(subDir);
    int matTab = InventoryTabIndex.of("MATERIAL_TAB");
    int consumeTab = InventoryTabIndex.of("CONSUME_TAB");
    String fishItem = "Fish_Timed_Test_Carp";

    try (Connection conn = db.open();
        Statement st = conn.createStatement()) {
      st.executeUpdate("DELETE FROM character_inventory WHERE character_id=1");
      st.executeUpdate("DELETE FROM p9_fishing WHERE owner=1");
    }
    insertInvWithExpire(db, 1, consumeTab, 0, "Consume_Fishing_Bait_01", 3, null);
    insertInvWithExpire(db, 1, matTab, 0, fishItem, 1, "2020-01-01 00:00:00");
    insertInvWithExpire(db, 1, matTab, 1, fishItem, 1, "2099-01-01 00:00:00");
    world.observe(7, "town", new Vec(3, 1, 3), 100L);
    game.prepare(world, 7, 101L);
    clock.sec += 5;
    world.observe(7, "town", new Vec(3, 1, 3), 5_000_000_100L);
    var caught = game.catchFishDetail(world, 7, 5_000_000_110L);
    check(fishItem.equals(caught.itemId()), "deterministic fish loot caught");
    check(
        scalar(db, "SELECT stack_count FROM character_inventory WHERE character_id=1 AND tab=? AND slot_index=0", matTab)
            == 1
            && scalar(db, "SELECT stack_count FROM character_inventory WHERE character_id=1 AND tab=? AND slot_index=1", matTab)
                == 1,
        "expired and timed fish stacks unchanged at 1");
    check(
        scalar(
                db,
                "SELECT count(*) FROM character_inventory WHERE character_id=1 AND tab=? AND item_id=? "
                    + "AND slot_index>=2 AND stack_count=1 AND trim(coalesce(expire_time,''))=''",
                matTab,
                fishItem)
            == 1,
        "permanent fish reward written to new free slot with empty expire_time");

    // Full bag with only expired/timed fish stacks -> INVENTORY_FULL and rollback p9_fishing & p9_goods
    int cap = FeatureConfig.INVENTORY_CAP;
    try (Connection conn = db.open();
        Statement st = conn.createStatement()) {
      st.executeUpdate("DELETE FROM character_inventory WHERE character_id=1");
    }
    insertInvWithExpire(db, 1, consumeTab, 0, "Consume_Fishing_Bait_01", 2, null);
    insertInvWithExpire(db, 1, matTab, 0, fishItem, 1, "2020-01-01 00:00:00");
    insertInvWithExpire(db, 1, matTab, 1, fishItem, 1, "2099-01-01 00:00:00");
    for (int s = 2; s < cap; s++) {
      insertInvWithExpire(db, 1, matTab, s, "Dummy_Fish_Filler_" + s, 1, "   ");
    }
    world.observe(7, "town", new Vec(3, 1, 3), 6_000_000_100L);
    game.prepare(world, 7, 6_000_000_101L);
    clock.sec += 5;
    world.observe(7, "town", new Vec(3, 1, 3), 11_000_000_100L);
    long fishGoodsBefore = game.count(fishItem);
    rejectsWithMessage(
        () -> game.catchFishDetail(world, 7, 11_000_000_110L),
        "INVENTORY_FULL",
        "full bag with only expired/timed fish rows throws INVENTORY_FULL");
    check(scalar(db, "SELECT count(*) FROM p9_fishing WHERE owner=1") == 1, "p9_fishing rolled back on expire-only full bag");
    check(game.count(fishItem) == fishGoodsBefore, "fish p9_goods rolled back on expire-only full bag");
    check(
        scalar(db, "SELECT stack_count FROM character_inventory WHERE character_id=1 AND tab=? AND slot_index=0", matTab)
            == 1
            && scalar(db, "SELECT stack_count FROM character_inventory WHERE character_id=1 AND tab=? AND slot_index=1", matTab)
                == 1,
        "expired/timed fish rows untouched after INVENTORY_FULL rollback");
  }

  private static void verifyMinimalSkipsTimedAndExpiredStacks(Path subDir, Properties props)
      throws Exception {
    try (Database minDb =
        new Database(subDir.resolve("minimal-expire.db").toString(), SoloBalance.from(props))) {
      try (Connection conn = minDb.open();
          Statement st = conn.createStatement()) {
        st.execute(
            "CREATE TABLE character_inventory("
                + "character_id INTEGER,item_id TEXT,stack_count INTEGER,"
                + "equipped INTEGER DEFAULT 0,expire_time TEXT)");
        st.execute("INSERT INTO character_inventory VALUES(1,'Min_Timed_Item',1,0,'2020-01-01 00:00:00')");
        st.execute("INSERT INTO character_inventory VALUES(1,'Min_Timed_Item',1,0,'2099-01-01 00:00:00')");
        st.execute("INSERT INTO character_inventory VALUES(1,'Min_Blank_Item',2,0,'   ')");
        HomesteadInventoryBridge.grantItem(conn, 1, "Min_Timed_Item", "MATERIAL_TAB", "LOW", 1);
        HomesteadInventoryBridge.grantItem(conn, 1, "Min_Blank_Item", "MATERIAL_TAB", "LOW", 3);
        check(
            scalar(minDb, "SELECT count(*) FROM character_inventory WHERE character_id=1 AND item_id='Min_Timed_Item' AND trim(coalesce(expire_time,''))<>'' AND stack_count=1")
                == 2,
            "grantMinimal leaves expired and timed rows at stack_count=1");
        check(
            scalar(minDb, "SELECT count(*) FROM character_inventory WHERE character_id=1 AND item_id='Min_Timed_Item' AND trim(coalesce(expire_time,''))='' AND stack_count=1")
                == 1,
            "grantMinimal inserts new permanent row when only timed/expired rows exist");
        check(
            scalar(minDb, "SELECT stack_count FROM character_inventory WHERE character_id=1 AND item_id='Min_Blank_Item'")
                == 5,
            "grantMinimal merges into whitespace-only expire_time row");
      }
    }
  }
}
