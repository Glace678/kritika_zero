// 【模块职责】钓鱼加权掉鱼、多槽位家园种植计时及宠物远征的服务器权威实现。
// 【上游入口与下游输出】Phase9Endgame 委托执行；奖励同步写入 p9_goods 与 character_inventory。
// 【线程模型与不变量】沿用现有写通道、时钟和归属校验；不向客户端委托判定。
// 【安全修改指南（供人类与轻量 AI 阅读）】调整鱼获/种子表后同步回归 PhaseFLifeGmRegression 与 Phase9 测试。
package org.jfzr.feature;

import static org.jfzr.feature.Phase9Endgame.*;

import java.sql.*;
import java.util.*;
import org.jfzr.physics.ServerPhysicsWorld;
import org.jfzr.util.InventoryTabIndex;

final class Phase9HomesteadActivities {
  static final int MAX_GARDEN_SLOTS = 6;

  record FishLoot(String itemId, String tabCode, String grade, int weight, int minGold, int maxGold) {}

  private static final List<FishLoot> FISH_LOOT_TABLE =
      List.of(
          new FishLoot("Material_Fishing_Fish02", "MATERIAL_TAB", "LOW", 35, 6, 11),
          new FishLoot("Material_Fishing_Fish03", "MATERIAL_TAB", "HIGH", 15, 12, 20),
          new FishLoot("CN_Event_1306x_Fishing_Reward_08_Bind", "MATERIAL_TAB", "LEGENDARY", 10, 20, 35),
          new FishLoot("Box_Fishing_Random_Drop01", "CONSUME_TAB", "LEGENDARY", 8, 18, 30),
          new FishLoot("material_Lapisium_Shard", "MATERIAL_TAB", "LOW", 25, 5, 9),
          new FishLoot("CN_Event_1306x_Fishing_Reward_01_Bind", "CONSUME_TAB", "RARE", 7, 10, 16));
  private static final int TOTAL_FISH_WEIGHT =
      FISH_LOOT_TABLE.stream().mapToInt(FishLoot::weight).sum();

  private Phase9HomesteadActivities() {}

  static FishLoot pickFishLoot(long seed) {
    int roll = (int) Math.floorMod(seed, (long) TOTAL_FISH_WEIGHT);
    int acc = 0;
    for (FishLoot loot : FISH_LOOT_TABLE) {
      acc += loot.weight();
      if (roll < acc) {
        return loot;
      }
    }
    return FISH_LOOT_TABLE.getFirst();
  }

  static void prepare(Phase9Endgame ctx, ServerPhysicsWorld world, int actor, long nanos)
      throws Exception {
    Phase9Endgame.require(world != null && world.canFish(actor, nanos));
    ctx.write(
        connection ->
            exec(
                connection,
                "INSERT INTO p9_fishing VALUES(?,?,?) ON CONFLICT(owner) DO UPDATE SET"
                    + " at=excluded.at,actor=excluded.actor",
                ctx.who,
                ctx.now(),
                actor));
  }

  static void cancel(Phase9Endgame ctx) throws Exception {
    ctx.write(
        connection ->
            Phase9Endgame.exec(connection, "DELETE FROM p9_fishing WHERE owner=?", ctx.who));
  }

  static int catchFish(Phase9Endgame ctx, ServerPhysicsWorld world, int actor, long nanos)
      throws Exception {
    return catchFishDetail(ctx, world, actor, nanos).gold();
  }

  static FishCatch catchFishDetail(
      Phase9Endgame ctx, ServerPhysicsWorld world, int actor, long nanos) throws Exception {
    Phase9Endgame.require(world != null && world.canFish(actor, nanos));
    FishCatch caught =
        ctx.write(
            connection -> {
              long at =
                  one(
                      connection,
                      "SELECT at FROM p9_fishing WHERE owner=? AND actor=?",
                      ctx.who,
                      actor);
              Phase9Endgame.require(ctx.now() - at >= 3 && ctx.now() - at <= 20);
              Phase9Endgame.require(
                  exec(connection, "DELETE FROM p9_fishing WHERE owner=? AND at=?", ctx.who, at)
                      == 1);
              long seed = at * 31L + ctx.who * 17L + Math.abs(nanos % 997L);
              FishLoot loot = pickFishLoot(seed);
              int spread = Math.max(1, loot.maxGold() - loot.minGold() + 1);
              int gold = loot.minGold() + (int) Math.floorMod(seed, (long) spread);
              ctx.credit(connection, "P9_Essence", 1);
              ctx.credit(connection, loot.itemId(), 1);
              grantInventoryItem(connection, ctx.who, loot.itemId(), loot.tabCode(), loot.grade(), 1);
              ctx.gold(connection, gold);
              return new FishCatch(loot.itemId(), 1, gold);
            });
    ctx.setLastFishCatch(caught);
    return caught;
  }

  static void sow(Phase9Endgame ctx, String id) throws Exception {
    sow(ctx, id, 0);
  }

  static void sow(Phase9Endgame ctx, String id, int slot) throws Exception {
    Phase9Endgame.require(slot >= 0 && slot < MAX_GARDEN_SLOTS);
    Phase9Plants.PlantSpec spec = Phase9Plants.spec(ctx.root, id);
    Phase9Endgame.require(spec != null);
    ctx.write(
        connection -> {
          Phase9Endgame.require(
              exec(
                      connection,
                      "INSERT OR IGNORE INTO p9_garden VALUES(?,?,?,?)",
                      ctx.who,
                      slot,
                      id,
                      Math.addExact(ctx.now(), spec.growthSeconds()))
                  == 1);
          ctx.gold(connection, -spec.seedCost());
          return true;
        });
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

  static void harvest(Phase9Endgame ctx, int slot) throws Exception {
    Phase9Endgame.require(slot >= 0 && slot < MAX_GARDEN_SLOTS);
    ctx.write(
        connection -> {
          String kind = queryReadyPlant(connection, ctx.who, slot, ctx.now());
          Phase9Endgame.require(
              exec(
                      connection,
                      "DELETE FROM p9_garden WHERE owner=? AND slot=? AND ready<=?",
                      ctx.who,
                      slot,
                      ctx.now())
                  == 1);
          Phase9Plants.PlantSpec spec = Phase9Plants.spec(ctx.root, kind);
          int essence = spec == null ? 2 : spec.harvestEssence();
          int gold = spec == null ? 35 : spec.harvestGold();
          String rewardItem = spec == null ? "Plant_Harvest_" + kind : spec.rewardItem();
          ctx.credit(connection, "P9_Essence", essence);
          ctx.credit(connection, rewardItem, 1);
          grantInventoryItem(connection, ctx.who, rewardItem, "MATERIAL_TAB", "HIGH", 1);
          exec(
              connection,
              "INSERT INTO p9_traits VALUES(?,'harvests',1) ON CONFLICT(owner,k) DO UPDATE SET"
                  + " v=v+1",
              ctx.who);
          ctx.gold(connection, gold);
          return true;
        });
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
    ctx.write(
        connection -> {
          Phase9Endgame.require(
              exec(connection, "DELETE FROM p9_garden WHERE owner=? AND slot=?", ctx.who, slot)
                  == 1);
          return true;
        });
  }

  static void explore(Phase9Endgame ctx, int tier, int slot) throws Exception {
    Phase9Endgame.require(tier >= 1 && tier <= 5 && slot >= 0 && slot < 3);
    long duration = ctx.expeditionSeconds(tier);
    ctx.write(
        connection -> {
          Phase9Endgame.require(
              one(connection, "SELECT level FROM game_character WHERE id=?", ctx.who) >= tier * 5);
          long acct =
              one(connection, "SELECT account_id FROM game_character WHERE id=?", ctx.who);
          Phase9Endgame.require(
              one(
                      connection,
                      "SELECT count(*) FROM p4_account_collection WHERE account_id=? AND"
                          + " category='PET'",
                      acct)
                  > slot);
          Phase9Endgame.require(
              exec(
                      connection,
                      "INSERT OR IGNORE INTO p9_explore VALUES(?,?,?,?)",
                      ctx.who,
                      slot,
                      tier,
                      Math.addExact(ctx.now(), duration))
                  == 1);
          return true;
        });
  }

  static int returnPet(Phase9Endgame ctx, int slot) throws Exception {
    return ctx.write(
        connection -> {
          int tier =
              (int)
                  one(
                      connection,
                      "SELECT tier FROM p9_explore WHERE owner=? AND slot=? AND ready<=?",
                      ctx.who,
                      slot,
                      ctx.now());
          Phase9Endgame.require(
              exec(connection, "DELETE FROM p9_explore WHERE owner=? AND slot=?", ctx.who, slot)
                  == 1);
          ctx.credit(connection, "P9_Essence", tier);
          ctx.gold(connection, 25L * tier);
          return tier;
        });
  }

  private static void grantInventoryItem(
      Connection connection, long owner, String itemId, String tabCode, String grade, int count)
      throws SQLException {
    Set<String> cols = inventoryColumns(connection);
    if (!cols.containsAll(Set.of("character_id", "item_id", "stack_count"))) {
      throw new SQLException("Ordinary homestead inventory is unavailable");
    }
    String total = "SELECT coalesce(sum(stack_count),0) FROM character_inventory "
        + "WHERE character_id=? AND item_id=?";
    long before = one(connection, total, owner, itemId);
    boolean full = cols.containsAll(Set.of("slot_key", "slot_index", "item_serial", "tab", "equipped"));
    int changed;
    if (full) {
      changed = grantSlottedInventory(connection, owner, itemId, InventoryTabIndex.of(tabCode), grade, count);
    } else {
      changed = exec(connection,
          "INSERT INTO character_inventory(character_id,item_id,stack_count) VALUES(?,?,?)",
          owner, itemId, count);
    }
    if (changed != 1 || one(connection, total, owner, itemId) != Math.addExact(before, count)) {
      throw new SQLException("Ordinary homestead inventory reward was not persisted");
    }
  }

  private static int grantSlottedInventory(
      Connection connection, long owner, String itemId, int tab, String grade, int count)
      throws SQLException {
    long stack = one(connection,
        "SELECT coalesce((SELECT rowid FROM character_inventory WHERE character_id=? AND item_id=? "
            + "AND tab=? AND equipped=0 ORDER BY slot_index,rowid LIMIT 1),0)", owner, itemId, tab);
    if (stack != 0) {
      String quantity = "SELECT stack_count FROM character_inventory WHERE rowid=?";
      long before = one(connection, quantity, stack);
      int changed = exec(connection,
          "UPDATE character_inventory SET stack_count=stack_count+? WHERE rowid=?", count, stack);
      if (changed != 1 || one(connection, quantity, stack) != Math.addExact(before, count)) {
        throw new SQLException("Ordinary homestead stack increase was not persisted");
      }
      return changed;
    }
    int nextSlot = (int) one(connection,
        "SELECT coalesce(max(slot_index),-1)+1 FROM character_inventory WHERE character_id=? AND tab=?",
        owner, tab);
    long serial = Math.max(1L, one(connection,
        "SELECT coalesce(max(item_serial),0)+1 FROM character_inventory"));
    int slotKey = 0x5362 + (tab * 64) + nextSlot;
    return exec(connection,
        "INSERT INTO character_inventory(character_id,slot_key,slot_index,item_serial,item_id,grade,"
            + "stack_count,equipped,tab) VALUES(?,?,?,?,?,?,?,0,?)",
        owner, slotKey, nextSlot, serial, itemId, grade, count, tab);
  }

  private static Set<String> inventoryColumns(Connection connection) throws SQLException {
    Set<String> cols = new HashSet<>();
    try (Statement st = connection.createStatement();
        ResultSet rs = st.executeQuery("PRAGMA table_info('character_inventory')")) {
      while (rs.next()) {
        cols.add(rs.getString("name").toLowerCase(Locale.ROOT));
      }
    }
    return cols;
  }
}
