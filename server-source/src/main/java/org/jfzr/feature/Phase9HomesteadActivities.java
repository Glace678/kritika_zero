// 【模块职责】钓鱼加权掉鱼、多槽位家园种植计时及宠物远征的服务器权威实现。
// 【上游入口与下游输出】Phase9Endgame 委托执行；奖励经 HomesteadInventoryBridge 单源发放（P9_Essence 记入 p9_goods，真实道具直发背包或满包转邮件）。
// 【线程模型与不变量】沿用现有写通道、时钟和归属校验；不向客户端委托判定。
// 【安全修改指南（供人类与轻量 AI 阅读）】调整鱼获/种子表后同步回归 PhaseFLifeGmRegression 与 Phase9 测试。
package org.jfzr.feature;

import static org.jfzr.feature.Phase9Endgame.*;

import java.sql.*;
import java.util.*;
import java.util.concurrent.atomic.AtomicLong;
import org.jfzr.data.dao.P12WaveStateDao;
import org.jfzr.data.dao.RewardInventory;
import org.jfzr.physics.ServerPhysicsWorld;
import org.jfzr.protocol.Phase9Wire;

final class Phase9HomesteadActivities {
  static final int MAX_GARDEN_SLOTS = 6;
  static final long PLANT_FOOD_ACCELERATE_SECONDS = 15L;
  static final long FISHING_MIN_SECONDS = 3L;
  static final long FISHING_MAX_SECONDS = 20L;
  static final float DEFAULT_FISHING_WAITING_SECONDS = (float) FISHING_MIN_SECONDS;

  private static final String FISHING_BAIT_DDL =
      "CREATE TABLE IF NOT EXISTS p9_fishing_bait("
          + "owner INTEGER PRIMARY KEY,"
          + "at INTEGER NOT NULL,"
          + "actor INTEGER NOT NULL)";

  record FishCatchSessionResult(
      boolean success,
      boolean inventoryFull,
      int feverPoint,
      String rewardItemId,
      float waitingSeconds,
      FishCatch fishCatch) {}

  private static final String GARDEN_SLOTS_DDL =
      "CREATE TABLE IF NOT EXISTS p9_garden_slots("
          + "owner INTEGER PRIMARY KEY,"
          + "unlocked_slots INTEGER NOT NULL CHECK(unlocked_slots>=1 AND unlocked_slots<="
          + MAX_GARDEN_SLOTS
          + "))";

  record FishLoot(String itemId, String tabCode, String grade, int weight, int minGold, int maxGold) {}

  record PlantSlotStatus(
      int slot,
      String kind,
      long readyEpochSeconds,
      Phase9Plants.GrowthStage stage,
      long elapsedSeconds,
      long remainingSeconds,
      boolean mature) {}

  private static final Object[] OWNER_LOCKS = new Object[64];
  private static final AtomicLong MAIL_SEQ = new AtomicLong();

  static {
    for (int i = 0; i < OWNER_LOCKS.length; i++) {
      OWNER_LOCKS[i] = new Object();
    }
  }

  private Phase9HomesteadActivities() {}

  private static Object ownerLock(long owner) {
    return OWNER_LOCKS[Math.floorMod(owner, OWNER_LOCKS.length)];
  }

  private static long nextSeq() {
    return MAIL_SEQ.incrementAndGet();
  }

  static FishLoot pickFishLoot(long seed) {
    return HomesteadFishingCatalog.pickDefaultLoot(seed);
  }

  static FishLoot pickFishLoot(String root, long seed) {
    return HomesteadFishingCatalog.pickLoot(root, seed);
  }

  private record CastRow(long at, int actor, String baitItemId) {}

  static void ensureFishingBaitColumn(Connection connection) throws SQLException {
    if (hasFishingBaitColumn(connection)) {
      return;
    }
    try (Statement st = connection.createStatement()) {
      st.execute("ALTER TABLE p9_fishing ADD COLUMN bait_item_id TEXT NOT NULL DEFAULT ''");
    }
  }

  private static boolean hasFishingBaitColumn(Connection connection) throws SQLException {
    try (Statement st = connection.createStatement();
        ResultSet rs = st.executeQuery("PRAGMA table_info('p9_fishing')")) {
      while (rs.next()) {
        if ("bait_item_id".equalsIgnoreCase(rs.getString("name"))) {
          return true;
        }
      }
    }
    return false;
  }

  static String prepareWithAutoBait(
      Phase9Endgame ctx, ServerPhysicsWorld world, int actor, long nanos) throws Exception {
    Phase9Endgame.require(world != null && world.canFish(actor, nanos));
    synchronized (ownerLock(ctx.who)) {
      return ctx.write(
          connection -> {
            ensureFishingBaitColumn(connection);
            long now = ctx.now();
            ensureNoActiveCast(connection, ctx.who, now);
            String baitId =
                HomesteadInventoryBridge.consumeDefaultBait(connection, ctx.who, ctx.root, now);
            Phase9Endgame.require(HomesteadFishingCatalog.isValidBaitItem(ctx.root, baitId));
            recordPreparedCast(connection, ctx.who, now, actor, baitId);
            return baitId;
          });
    }
  }

  static String prepareWithBait(
      Phase9Endgame ctx, ServerPhysicsWorld world, int actor, long nanos, int baitSlot)
      throws Exception {
    Phase9Endgame.require(world != null && world.canFish(actor, nanos));
    Phase9Endgame.require(baitSlot >= 0);
    synchronized (ownerLock(ctx.who)) {
      return ctx.write(
          connection -> {
            ensureFishingBaitColumn(connection);
            long now = ctx.now();
            ensureNoActiveCast(connection, ctx.who, now);
            int consumeTab = HomesteadInventoryBridge.resolveTabValue(connection, "CONSUME_TAB");
            String baitId =
                HomesteadInventoryBridge.consumeBaitAtSlot(
                    connection, ctx.who, baitSlot, consumeTab, now);
            Phase9Endgame.require(HomesteadFishingCatalog.isValidBaitItem(ctx.root, baitId));
            recordPreparedCast(connection, ctx.who, now, actor, baitId);
            return baitId;
          });
    }
  }

  static void prepareWithBaitItem(
      Phase9Endgame ctx, ServerPhysicsWorld world, int actor, long nanos, String baitItemId)
      throws Exception {
    Phase9Endgame.require(world != null && world.canFish(actor, nanos));
    Phase9Endgame.require(HomesteadFishingCatalog.isValidBaitItem(ctx.root, baitItemId));
    String normalizedBait = baitItemId.trim();
    synchronized (ownerLock(ctx.who)) {
      ctx.write(
          connection -> {
            ensureFishingBaitColumn(connection);
            long now = ctx.now();
            ensureNoActiveCast(connection, ctx.who, now);
            Phase9Endgame.require(
                HomesteadInventoryBridge.consumeBaitById(
                    connection, ctx.who, normalizedBait, 1, now));
            recordPreparedCast(connection, ctx.who, now, actor, normalizedBait);
            return true;
          });
    }
  }

  static int startFishingWithBait(
      Phase9Endgame ctx,
      ServerPhysicsWorld world,
      int actor,
      long nanos,
      List<Integer> baitSlots,
      int countParam)
      throws Exception {
    Phase9Endgame.require(world != null && world.canFish(actor, nanos));
    Phase9Endgame.require(countParam >= 0);
    synchronized (ownerLock(ctx.who)) {
      return ctx.write(
          connection -> {
            ensureFishingBaitColumn(connection);
            ensureFishingBaitTable(connection);
            long now = ctx.now();
            purgeExpiredCastInTx(connection, ctx.who, now);
            CastRow existing = readCastOptional(connection, ctx.who);
            if (existing != null) {
              return confirmPreparedCast(ctx, connection, existing, actor, now, baitSlots);
            }
            Phase9Endgame.require(baitSlots != null && !baitSlots.isEmpty());
            int primarySlot = baitSlots.getFirst();
            Phase9Endgame.require(primarySlot >= 0);
            int consumeTab = HomesteadInventoryBridge.resolveTabValue(connection, "CONSUME_TAB");
            String baitId =
                HomesteadInventoryBridge.consumeBaitAtSlot(
                    connection, ctx.who, primarySlot, consumeTab, now);
            Phase9Endgame.require(HomesteadFishingCatalog.isValidBaitItem(ctx.root, baitId));
            recordPreparedCast(connection, ctx.who, now, actor, baitId);
            markFishingBaitStarted(connection, ctx.who, now, actor);
            return (int) FISHING_MIN_SECONDS;
          });
    }
  }

  private static int confirmPreparedCast(
      Phase9Endgame ctx,
      Connection connection,
      CastRow existing,
      int actor,
      long now,
      List<Integer> baitSlots)
      throws SQLException {
    Phase9Endgame.require(
        existing.actor() == actor
            && now >= existing.at()
            && now - existing.at() <= FISHING_MAX_SECONDS
            && HomesteadFishingCatalog.isValidBaitItem(ctx.root, existing.baitItemId()));
    if (baitSlots != null) {
      for (int slot : baitSlots) {
        Phase9Endgame.require(
            slot >= 0
                && !HomesteadInventoryBridge.isSlotOccupiedByInvalidBait(
                    connection, ctx.who, slot, ctx.root, now));
      }
    }
    markFishingBaitStarted(connection, ctx.who, now, actor);
    return (int) FISHING_MIN_SECONDS;
  }

  private static void ensureFishingBaitTable(Connection connection) throws SQLException {
    try (Statement st = connection.createStatement()) {
      st.execute(FISHING_BAIT_DDL);
    }
  }

  private static boolean hasFishingBaitTable(Connection connection) throws SQLException {
    return one(
            connection,
            "SELECT count(*) FROM sqlite_master WHERE type='table' AND name='p9_fishing_bait'")
        > 0;
  }

  private static void deleteFishingBait(Connection connection, long owner) throws SQLException {
    if (hasFishingBaitTable(connection)) {
      exec(connection, "DELETE FROM p9_fishing_bait WHERE owner=?", owner);
    }
  }

  private static void markFishingBaitStarted(
      Connection connection, long owner, long now, int actor) throws SQLException {
    ensureFishingBaitTable(connection);
    int inserted =
        exec(
            connection,
            "INSERT OR IGNORE INTO p9_fishing_bait(owner,at,actor) VALUES(?,?,?)",
            owner,
            now,
            actor);
    if (inserted != 1) {
      throw new IllegalArgumentException("Active fishing cast already exists");
    }
  }

  private static void purgeExpiredCastInTx(Connection connection, long owner, long now)
      throws SQLException {
    long cutoff = now - FISHING_MAX_SECONDS;
    if (hasFishingBaitTable(connection)) {
      exec(
          connection,
          "DELETE FROM p9_fishing_bait WHERE owner=?"
              + " AND NOT EXISTS (SELECT 1 FROM p9_fishing WHERE owner=?)",
          owner,
          owner);
      exec(connection, "DELETE FROM p9_fishing_bait WHERE owner=? AND at<?", owner, cutoff);
    }
    exec(connection, "DELETE FROM p9_fishing WHERE owner=? AND at<?", owner, cutoff);
  }

  private static void ensureNoActiveCast(Connection connection, long owner, long now)
      throws SQLException {
    purgeExpiredCastInTx(connection, owner, now);
    if (one(connection, "SELECT count(*) FROM p9_fishing WHERE owner=?", owner) > 0) {
      throw new IllegalArgumentException("Active fishing cast already exists");
    }
  }

  private static void recordPreparedCast(
      Connection connection, long owner, long now, int actor, String baitItemId)
      throws SQLException {
    int inserted =
        exec(
            connection,
            "INSERT OR IGNORE INTO p9_fishing(owner,at,actor,bait_item_id) VALUES(?,?,?,?)",
            owner,
            now,
            actor,
            baitItemId);
    if (inserted != 1) {
      throw new IllegalArgumentException("Active fishing cast already exists");
    }
  }

  static void cancel(Phase9Endgame ctx) throws Exception {
    synchronized (ownerLock(ctx.who)) {
      ctx.write(
          connection -> {
            deleteFishingBait(connection, ctx.who);
            return Phase9Endgame.exec(
                connection, "DELETE FROM p9_fishing WHERE owner=?", ctx.who);
          });
    }
  }

  static void cancelPrepare(Phase9Endgame ctx) throws Exception {
    synchronized (ownerLock(ctx.who)) {
      long cutoff = ctx.now() - FISHING_MAX_SECONDS;
      ctx.write(
          connection -> {
            if (hasFishingBaitTable(connection)) {
              exec(connection, "DELETE FROM p9_fishing_bait WHERE owner=? AND at<?", ctx.who, cutoff);
              return exec(
                  connection,
                  "DELETE FROM p9_fishing WHERE owner=?"
                      + " AND NOT EXISTS (SELECT 1 FROM p9_fishing_bait WHERE owner=?)",
                  ctx.who,
                  ctx.who);
            }
            return exec(connection, "DELETE FROM p9_fishing WHERE owner=?", ctx.who);
          });
    }
  }

  static boolean purgeExpiredCast(Phase9Endgame ctx) throws Exception {
    synchronized (ownerLock(ctx.who)) {
      long cutoff = ctx.now() - FISHING_MAX_SECONDS;
      return ctx.write(
          connection -> {
            if (hasFishingBaitTable(connection)) {
              exec(connection, "DELETE FROM p9_fishing_bait WHERE owner=? AND at<?", ctx.who, cutoff);
            }
            return exec(connection, "DELETE FROM p9_fishing WHERE owner=? AND at<?", ctx.who, cutoff)
                > 0;
          });
    }
  }

  static boolean hasActiveCast(Phase9Endgame ctx) throws Exception {
    purgeExpiredCast(ctx);
    return ctx.read(
        connection ->
            one(connection, "SELECT count(*) FROM p9_fishing WHERE owner=?", ctx.who) > 0);
  }

  static int catchFish(Phase9Endgame ctx, ServerPhysicsWorld world, int actor, long nanos)
      throws Exception {
    return catchFishDetail(ctx, world, actor, nanos).gold();
  }

  static FishCatchSessionResult catchFishForSession(
      Phase9Endgame ctx, ServerPhysicsWorld world, int actor, long nanos) throws Exception {
    try {
      FishCatch caught = catchFishDetail(ctx, world, actor, nanos);
      String itemId = caught.itemId() == null ? "" : caught.itemId();
      return new FishCatchSessionResult(
          true, false, 0, itemId, DEFAULT_FISHING_WAITING_SECONDS, caught);
    } catch (RewardInventory.Full full) {
      return new FishCatchSessionResult(false, true, 0, "", 0.0f, null);
    } catch (IllegalArgumentException
        | ArithmeticException
        | P12WaveStateDao.BusinessRejectionException rejected) {
      boolean full = isInventoryFullError(rejected);
      return new FishCatchSessionResult(false, full, 0, "", 0.0f, null);
    }
  }

  private static boolean isInventoryFullError(Throwable ex) {
    String msg = ex == null ? null : ex.getMessage();
    return msg != null && msg.startsWith("INVENTORY_FULL");
  }

  static FishCatch catchFishDetail(
      Phase9Endgame ctx, ServerPhysicsWorld world, int actor, long nanos) throws Exception {
    Phase9Endgame.require(world != null && world.canFish(actor, nanos));
    FishCatch caught;
    synchronized (ownerLock(ctx.who)) {
      caught = ctx.write(connection -> settleCatch(ctx, connection, actor, nanos));
    }
    if (caught == null) {
      throw new IllegalArgumentException("Fishing cast expired");
    }
    ctx.setLastFishCatch(caught);
    return caught;
  }

  private static CastRow readCastOptional(Connection connection, long owner) throws SQLException {
    String sql = "SELECT at,actor,bait_item_id FROM p9_fishing WHERE owner=?";
    try (PreparedStatement ps = connection.prepareStatement(sql)) {
      ps.setLong(1, owner);
      try (ResultSet rs = ps.executeQuery()) {
        if (!rs.next()) {
          return null;
        }
        return new CastRow(rs.getLong(1), rs.getInt(2), rs.getString(3));
      }
    }
  }

  private static CastRow readCast(Connection connection, long owner) throws SQLException {
    CastRow cast = readCastOptional(connection, owner);
    if (cast == null) {
      throw new IllegalArgumentException("No matching record");
    }
    return cast;
  }

  private static FishCatch settleCatch(
      Phase9Endgame ctx, Connection connection, int actor, long nanos) throws Exception {
    ensureFishingBaitColumn(connection);
    CastRow cast = readCast(connection, ctx.who);
    long now = ctx.now();
    long elapsed = now - cast.at();
    if (elapsed > FISHING_MAX_SECONDS) {
      exec(connection, "DELETE FROM p9_fishing WHERE owner=? AND at=?", ctx.who, cast.at());
      deleteFishingBait(connection, ctx.who);
      return null;
    }
    Phase9Endgame.require(
        cast.actor() == actor
            && elapsed >= FISHING_MIN_SECONDS
            && HomesteadFishingCatalog.isValidBaitItem(ctx.root, cast.baitItemId()));
    Phase9Endgame.require(
        exec(
                connection,
                "DELETE FROM p9_fishing WHERE owner=? AND at=? AND actor=? AND bait_item_id=?",
                ctx.who,
                cast.at(),
                actor,
                cast.baitItemId())
            == 1);
    deleteFishingBait(connection, ctx.who);
    long seed = cast.at() * 31L + ctx.who * 17L + Math.abs(nanos % 997L);
    FishLoot loot = pickFishLoot(ctx.root, seed);
    int spread = Math.max(1, loot.maxGold() - loot.minGold() + 1);
    int gold = loot.minGold() + (int) Math.floorMod(seed, (long) spread);
    int sizeCm = HomesteadFishingCatalog.fishSizeCm(loot, seed);
    ctx.credit(connection, "P9_Essence", 1);
    String mailKey =
        "fishing_catch:" + ctx.who + ":" + now + ":" + loot.itemId() + ":" + nextSeq();
    HomesteadInventoryBridge.grantSingleSourceItem(
        connection,
        ctx,
        ctx.who,
        loot.itemId(),
        1,
        loot.tabCode(),
        loot.grade(),
        mailKey,
        "Fishing Catch",
        "Homestead fishing catch");
    HomesteadFishingCatalog.recordCatch(connection, ctx.who, loot, sizeCm, now);
    ctx.gold(connection, gold);
    return new FishCatch(loot.itemId(), 1, gold);
  }

  static List<HomesteadFishingCatalog.FishCodexEntry> fishingCodex(Phase9Endgame ctx)
      throws Exception {
    return HomesteadFishingCatalog.listCodex(ctx);
  }

  private static void ensureGardenSlotsTable(Connection connection) throws SQLException {
    try (Statement st = connection.createStatement()) {
      st.execute(GARDEN_SLOTS_DDL);
    }
  }

  private static Integer queryExplicitUnlockedSlots(Connection connection, long owner)
      throws SQLException {
    if (one(
            connection,
            "SELECT count(*) FROM sqlite_master WHERE type='table' AND name='p9_garden_slots'")
        == 0) {
      return null;
    }
    try (PreparedStatement ps =
        connection.prepareStatement(
            "SELECT unlocked_slots FROM p9_garden_slots WHERE owner=?")) {
      ps.setLong(1, owner);
      try (ResultSet rs = ps.executeQuery()) {
        return rs.next() ? rs.getInt(1) : null;
      }
    }
  }

  private static void validateSlotUnlocked(Connection connection, long owner, int slot)
      throws SQLException {
    Integer explicit = queryExplicitUnlockedSlots(connection, owner);
    if (explicit != null) {
      Phase9Endgame.require(explicit >= 1 && explicit <= MAX_GARDEN_SLOTS && slot < explicit);
    }
  }

  static boolean isPlantFoodItem(String foodItemId) {
    if (foodItemId == null || foodItemId.isBlank()) {
      return false;
    }
    String lower = foodItemId.toLowerCase(Locale.ROOT);
    int plantPos = lower.indexOf("plant");
    return plantPos >= 0 && lower.indexOf("food", plantPos + 5) >= 0;
  }

  static int unlockedSlots(Phase9Endgame ctx) throws Exception {
    return ctx.read(
        connection -> {
          Integer explicit = queryExplicitUnlockedSlots(connection, ctx.who);
          return explicit == null ? MAX_GARDEN_SLOTS : explicit;
        });
  }

  static int initGardenSlots(Phase9Endgame ctx) throws Exception {
    return initGardenSlots(ctx, false);
  }

  static int initGardenSlots(Phase9Endgame ctx, boolean includePremium) throws Exception {
    Phase9Plants.GardenSlotLimits limits = Phase9Plants.slotLimits(ctx.root);
    int configured =
        includePremium
            ? Math.addExact(limits.freeSlots(), limits.premiumSlots())
            : limits.freeSlots();
    int baseline = Math.min(MAX_GARDEN_SLOTS, Math.max(1, configured));
    synchronized (ownerLock(ctx.who)) {
      return ctx.write(
          connection -> {
            ensureGardenSlotsTable(connection);
            exec(
                connection,
                "INSERT OR IGNORE INTO p9_garden_slots(owner,unlocked_slots) VALUES(?,?)",
                ctx.who,
                baseline);
            return (int)
                one(
                    connection,
                    "SELECT unlocked_slots FROM p9_garden_slots WHERE owner=?",
                    ctx.who);
          });
    }
  }

  static int unlockGardenSlot(Phase9Endgame ctx, int slotIndex) throws Exception {
    Phase9Endgame.require(slotIndex >= 0 && slotIndex < MAX_GARDEN_SLOTS);
    Phase9Plants.GardenSlotLimits limits = Phase9Plants.slotLimits(ctx.root);
    int defaultBaseline = Math.min(MAX_GARDEN_SLOTS, Math.max(1, limits.freeSlots()));
    synchronized (ownerLock(ctx.who)) {
      return ctx.write(
          connection -> {
            ensureGardenSlotsTable(connection);
            Integer explicit = queryExplicitUnlockedSlots(connection, ctx.who);
            int currentUnlocked = explicit == null ? defaultBaseline : explicit;
            Phase9Endgame.require(slotIndex == currentUnlocked);
            int nextUnlocked = slotIndex + 1;
            exec(
                connection,
                "INSERT INTO p9_garden_slots(owner,unlocked_slots) VALUES(?,?)"
                    + " ON CONFLICT(owner) DO UPDATE SET unlocked_slots=excluded.unlocked_slots",
                ctx.who,
                nextUnlocked);
            return nextUnlocked;
          });
    }
  }

  static void sow(Phase9Endgame ctx, String id) throws Exception {
    sow(ctx, id, 0);
  }

  static void sow(Phase9Endgame ctx, String id, int slot) throws Exception {
    Phase9Endgame.require(slot >= 0 && slot < MAX_GARDEN_SLOTS);
    Phase9Plants.PlantSpec spec = Phase9Plants.spec(ctx.root, id);
    Phase9Endgame.require(spec != null);
    synchronized (ownerLock(ctx.who)) {
      ctx.write(
          connection -> {
            validateSlotUnlocked(connection, ctx.who, slot);
            Phase9Endgame.require(
                exec(
                        connection,
                        "INSERT OR IGNORE INTO p9_garden VALUES(?,?,?,?)",
                        ctx.who,
                        slot,
                        spec.id(),
                        Math.addExact(ctx.now(), spec.growthSeconds()))
                    == 1);
            ctx.gold(connection, -spec.seedCost());
            return true;
          });
    }
  }

  static void sowWithSeed(Phase9Endgame ctx, String id, int slot, String seedItemId)
      throws Exception {
    Phase9Endgame.require(slot >= 0 && slot < MAX_GARDEN_SLOTS);
    Phase9Plants.PlantSpec spec = Phase9Plants.spec(ctx.root, id);
    Phase9Endgame.require(spec != null);
    Phase9Endgame.require(
        seedItemId != null
            && (seedItemId.equals(spec.seedItem()) || seedItemId.equals(spec.id())));
    synchronized (ownerLock(ctx.who)) {
      ctx.write(
          connection -> {
            validateSlotUnlocked(connection, ctx.who, slot);
            Phase9Endgame.require(
                HomesteadInventoryBridge.consumeItemById(connection, ctx.who, seedItemId, 1));
            Phase9Endgame.require(
                exec(
                        connection,
                        "INSERT OR IGNORE INTO p9_garden VALUES(?,?,?,?)",
                        ctx.who,
                        slot,
                        spec.id(),
                        Math.addExact(ctx.now(), spec.growthSeconds()))
                    == 1);
            ctx.gold(connection, -spec.seedCost());
            return true;
          });
    }
  }

  static long accelerateGrowth(Phase9Endgame ctx, int slot, String foodItemId, int count)
      throws Exception {
    Phase9Endgame.require(slot >= 0 && slot < MAX_GARDEN_SLOTS);
    Phase9Endgame.require(count > 0);
    Phase9Endgame.require(isPlantFoodItem(foodItemId));
    long reductionSeconds = Math.multiplyExact((long) count, PLANT_FOOD_ACCELERATE_SECONDS);
    synchronized (ownerLock(ctx.who)) {
      return ctx.write(
          connection -> {
            long now = ctx.now();
            Phase9Endgame.require(
                exec(
                        connection,
                        "UPDATE p9_garden SET ready=max(?,ready-?) WHERE owner=? AND slot=? AND"
                            + " ready>?",
                        now,
                        reductionSeconds,
                        ctx.who,
                        slot,
                        now)
                    == 1);
            Phase9Endgame.require(
                HomesteadInventoryBridge.consumeItemById(connection, ctx.who, foodItemId, count));
            return one(
                connection,
                "SELECT ready FROM p9_garden WHERE owner=? AND slot=?",
                ctx.who,
                slot);
          });
    }
  }

  static int accelerateGrowth(
      Phase9Endgame ctx, Connection connection, int slot, List<Phase9Wire.Trace> traces)
      throws Exception {
    Phase9Endgame.require(slot >= 0 && slot < MAX_GARDEN_SLOTS);
    Phase9Endgame.require(traces != null && !traces.isEmpty());
    int total = 0;
    for (Phase9Wire.Trace trace : traces) {
      Phase9Endgame.require(
          trace != null
              && trace.tab() >= 0
              && trace.slot() >= 0
              && trace.slot() < 4096
              && trace.count() > 0
              && trace.count() <= 9999);
      total = Math.addExact(total, trace.count());
      Phase9Endgame.require(total <= 100);
      consumePlantFoodAtSlot(connection, ctx.who, trace.tab(), trace.slot(), trace.count());
    }
    long now = ctx.now();
    long reductionSeconds = Math.multiplyExact((long) total, PLANT_FOOD_ACCELERATE_SECONDS);
    Phase9Endgame.require(
        exec(
                connection,
                "UPDATE p9_garden SET ready=max(?,ready-?) WHERE owner=? AND slot=? AND ready>?",
                now,
                reductionSeconds,
                ctx.who,
                slot,
                now)
            == 1);
    return total;
  }

  private static void consumePlantFoodAtSlot(
      Connection connection, long owner, int tab, int invSlot, int count) throws SQLException {
    String sql =
        "SELECT rowid,item_id,stack_count FROM character_inventory"
            + " WHERE character_id=? AND tab=? AND slot_index=? AND equipped=0 AND stack_count>=?"
            + " ORDER BY rowid LIMIT 1";
    long rowId;
    String itemId;
    int stackCount;
    try (PreparedStatement ps = connection.prepareStatement(sql)) {
      ps.setLong(1, owner);
      ps.setInt(2, tab);
      ps.setInt(3, invSlot);
      ps.setInt(4, count);
      try (ResultSet rs = ps.executeQuery()) {
        Phase9Endgame.require(rs.next());
        rowId = rs.getLong(1);
        itemId = rs.getString(2);
        stackCount = rs.getInt(3);
      }
    }
    Phase9Endgame.require(isPlantFoodItem(itemId));
    if (stackCount == count) {
      Phase9Endgame.require(
          exec(
                  connection,
                  "DELETE FROM character_inventory WHERE rowid=? AND character_id=? AND"
                      + " stack_count=?",
                  rowId,
                  owner,
                  count)
              == 1);
      return;
    }
    Phase9Endgame.require(
        exec(
                connection,
                "UPDATE character_inventory SET stack_count=stack_count-?"
                    + " WHERE rowid=? AND character_id=? AND stack_count>?",
                count,
                rowId,
                owner,
                count)
            == 1);
  }

  static List<GardenSlot> activeSlots(Phase9Endgame ctx) throws Exception {
    return ctx.read(
        connection -> {
          List<GardenSlot> out = new ArrayList<>();
          String sql = "SELECT slot,kind,ready FROM p9_garden WHERE owner=? ORDER BY slot";
          try (PreparedStatement ps = connection.prepareStatement(sql)) {
            ps.setLong(1, ctx.who);
            try (ResultSet rs = ps.executeQuery()) {
              while (rs.next()) {
                out.add(new GardenSlot(rs.getInt(1), rs.getString(2), rs.getLong(3)));
              }
            }
          }
          return List.copyOf(out);
        });
  }

  static List<PlantSlotStatus> activeSlotStatuses(Phase9Endgame ctx) throws Exception {
    long now = ctx.now();
    List<GardenSlot> slots = activeSlots(ctx);
    List<PlantSlotStatus> out = new ArrayList<>(slots.size());
    for (GardenSlot slot : slots) {
      Phase9Plants.PlantSpec spec = Phase9Plants.spec(ctx.root, slot.kind());
      Phase9Plants.GrowthProgress progress =
          Phase9Plants.progress(spec, slot.readyEpochSeconds(), now);
      out.add(
          new PlantSlotStatus(
              slot.slot(),
              slot.kind(),
              slot.readyEpochSeconds(),
              progress.stage(),
              progress.elapsedSeconds(),
              progress.remainingSeconds(),
              progress.mature()));
    }
    return List.copyOf(out);
  }

  static void harvest(Phase9Endgame ctx, int slot) throws Exception {
    harvestReturningFirst(ctx, slot);
  }

  static boolean harvestReturningFirst(Phase9Endgame ctx, int slot) throws Exception {
    Phase9Endgame.require(slot >= 0 && slot < MAX_GARDEN_SLOTS);
    boolean firstHarvest;
    synchronized (ownerLock(ctx.who)) {
      firstHarvest =
          ctx.write(
              connection -> {
                long now = ctx.now();
                String kind = queryReadyPlant(connection, ctx.who, slot, now);
                Phase9Endgame.require(
                    exec(
                            connection,
                            "DELETE FROM p9_garden WHERE owner=? AND slot=? AND ready<=?",
                            ctx.who,
                            slot,
                            now)
                        == 1);
                Phase9Plants.PlantSpec spec = Phase9Plants.spec(ctx.root, kind);
                int essence = spec == null ? 2 : spec.harvestEssence();
                int gold = spec == null ? 35 : spec.harvestGold();
                String grade = spec == null ? "HIGH" : spec.grade();
                String rewardItem = spec == null ? "Plant_Harvest_" + kind : spec.rewardItem();
                ctx.credit(connection, "P9_Essence", essence);
                String mailKey =
                    "garden_harvest:"
                        + ctx.who
                        + ":"
                        + now
                        + ":"
                        + slot
                        + ":"
                        + rewardItem
                        + ":"
                        + nextSeq();
                HomesteadInventoryBridge.grantSingleSourceItem(
                    connection,
                    ctx,
                    ctx.who,
                    rewardItem,
                    1,
                    "MATERIAL_TAB",
                    grade,
                    mailKey,
                    "Garden Harvest",
                    "Homestead garden harvest");
                exec(
                    connection,
                    "INSERT INTO p9_traits VALUES(?,'harvests',1) ON CONFLICT(owner,k) DO UPDATE"
                        + " SET v=v+1",
                    ctx.who);
                boolean isFirst = Phase9Plants.recordHarvest(connection, ctx.who, kind);
                ctx.gold(connection, gold);
                return isFirst;
              });
    }
    ctx.plantView.dismiss(slot);
    return firstHarvest;
  }

  private static String queryReadyPlant(Connection connection, long owner, int slot, long now)
      throws SQLException {
    String sql = "SELECT kind FROM p9_garden WHERE owner=? AND slot=? AND ready<=?";
    try (PreparedStatement ps = connection.prepareStatement(sql)) {
      ps.setLong(1, owner);
      ps.setInt(2, slot);
      ps.setLong(3, now);
      try (ResultSet rs = ps.executeQuery()) {
        Phase9Endgame.require(rs.next());
        return rs.getString(1);
      }
    }
  }

  static void uproot(Phase9Endgame ctx, int slot) throws Exception {
    Phase9Endgame.require(slot >= 0 && slot < MAX_GARDEN_SLOTS);
    synchronized (ownerLock(ctx.who)) {
      ctx.write(
          connection -> {
            Phase9Endgame.require(
                exec(connection, "DELETE FROM p9_garden WHERE owner=? AND slot=?", ctx.who, slot)
                    == 1);
            return true;
          });
    }
    ctx.plantView.dismiss(slot);
  }

  static void explore(Phase9Endgame ctx, int tier, int slot) throws Exception {
    Phase9Endgame.require(tier >= 1 && tier <= 5 && slot >= 0 && slot < 3);
    ctx.write(
        connection -> {
          Phase9WirePetGarden.dispatchExplore(connection, ctx, ctx.who, ctx.now(), tier, slot, false);
          return true;
        });
  }

  static int returnPet(Phase9Endgame ctx, int slot) throws Exception {
    return ctx.write(
        connection ->
            Phase9WirePetGarden.returnSlotOffline(connection, ctx, ctx.who, ctx.now(), slot));
  }
}
