// 【模块职责】解析宠物远征属性（串号、真实等级、魅力、品级）并结算原版奖励表或降级奖励。
// 【上下游】仅由 Phase9WirePetGarden 在事务内调用；只读宠物/特征表并写入奖励账本与背包。
// 【线程模型与不变量】无共享可变状态，复用外层连接；未配置原版 XML 时降级为精华与金币，不臆造魅力。
// 【修改后的验证入口】运行 Phase9PetExpeditionRegression、Phase9EndgameAndWaterRegression 与 PhaseFLifeGmRegression。
package org.jfzr.feature;

import static org.jfzr.feature.Phase9Endgame.*;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.sql.Connection;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.List;

final class Phase9PetExpeditionLedger {
  private static final int DEFAULT_PET_TAB = 6;
  private static final int LEGACY_PET_TAB = 11;
  static final int CLAIM_MODE_SPECIAL = 2;

  record SlotRewards(
      List<Phase9ResponseData.RewardItem> normal, List<Phase9ResponseData.RewardItem> special) {}

  private Phase9PetExpeditionLedger() {}

  static boolean tableExists(Connection connection, String table) throws SQLException {
    return one(
            connection,
            "SELECT count(*) FROM sqlite_master WHERE type='table' AND name=?",
            table)
        == 1;
  }

  static boolean columnExists(Connection connection, String table, String column)
      throws SQLException {
    try (var statement = connection.createStatement();
        var rows = statement.executeQuery("PRAGMA table_info(" + table + ")")) {
      while (rows.next()) {
        if (column.equalsIgnoreCase(rows.getString("name"))) {
          return true;
        }
      }
      return false;
    }
  }

  private static int resolvePetTab(Connection connection) throws SQLException {
    if (!tableExists(connection, "inventory_tab_map")) {
      return DEFAULT_PET_TAB;
    }
    try (var statement =
            connection.prepareStatement(
                "SELECT tab_value FROM inventory_tab_map WHERE code='PET_TAB'"
                    + " ORDER BY CASE WHEN scope='PET' THEN 0 ELSE 1 END, tab_value LIMIT 1");
        var rows = statement.executeQuery()) {
      return rows.next() ? rows.getInt(1) : DEFAULT_PET_TAB;
    }
  }

  static long resolvePetSerial(Connection connection, long owner, String petId)
      throws SQLException {
    long serial = 0L;
    if (tableExists(connection, "character_inventory")
        && columnExists(connection, "character_inventory", "item_serial")
        && columnExists(connection, "character_inventory", "tab")) {
      int petTab = resolvePetTab(connection);
      serial =
          one(
              connection,
              "SELECT coalesce(max(item_serial),0) FROM character_inventory"
                  + " WHERE character_id=? AND item_id=? AND tab=?",
              owner,
              petId,
              petTab);
      if (serial == 0L && petTab != LEGACY_PET_TAB) {
        serial =
            one(
                connection,
                "SELECT coalesce(max(item_serial),0) FROM character_inventory"
                    + " WHERE character_id=? AND item_id=? AND tab=?",
                owner,
                petId,
                LEGACY_PET_TAB);
      }
    }
    if (serial == 0L && tableExists(connection, "p19_pet_instance")) {
      serial =
          one(
              connection,
              "SELECT coalesce(max(pet_serial),0) FROM p19_pet_instance"
                  + " WHERE character_id=? AND pet_id=? AND summoned=0",
              owner,
              petId);
    }
    return serial;
  }

  static int resolvePetLevel(Connection connection, long owner, String petId, long serial)
      throws SQLException {
    if (petId == null || petId.isEmpty()) {
      return 0;
    }
    if (!tableExists(connection, "p19_pet_instance")) {
      return 1;
    }
    if (serial > 0L) {
      int bySerial =
          (int)
              one(
                  connection,
                  "SELECT coalesce(max(level),0) FROM p19_pet_instance"
                      + " WHERE character_id=? AND pet_serial=?",
                  owner,
                  serial);
      if (bySerial > 0) {
        return bySerial;
      }
    }
    int byId =
        (int)
            one(
                connection,
                "SELECT coalesce(max(level),0) FROM p19_pet_instance"
                    + " WHERE character_id=? AND pet_id=?",
                owner,
                petId);
    return byId > 0 ? byId : 1;
  }

  static int resolvePetCharm(Connection connection, long owner, String petId, long serial)
      throws SQLException {
    if (!tableExists(connection, "p9_traits")) {
      return 0;
    }
    long charm =
        one(
            connection,
            "SELECT coalesce(max(v),0) FROM p9_traits WHERE owner=? AND k IN (?,?)",
            owner,
            "pet_charm:" + petId,
            "pet_charm:" + serial);
    return (int) Math.max(0L, Math.min(Integer.MAX_VALUE, charm));
  }

  private static String resolvePetGrade(
      Connection connection,
      long owner,
      String petId,
      long serial,
      StockPetExpeditions.Catalog catalog)
      throws SQLException {
    String invGrade = queryInventoryGrade(connection, owner, petId, serial);
    if (invGrade != null && catalog.claimCosts().containsKey(invGrade)) {
      return invGrade;
    }
    if (catalog.claimCosts().containsKey("N")) {
      return "N";
    }
    return catalog.claimCosts().isEmpty() ? "" : catalog.claimCosts().keySet().iterator().next();
  }

  private static String queryInventoryGrade(
      Connection connection, long owner, String petId, long serial) throws SQLException {
    if (petId == null
        || petId.isEmpty()
        || !tableExists(connection, "character_inventory")
        || !columnExists(connection, "character_inventory", "grade")) {
      return null;
    }
    boolean hasSerial = columnExists(connection, "character_inventory", "item_serial");
    String sql =
        hasSerial
            ? "SELECT grade FROM character_inventory WHERE character_id=? AND item_id=?"
                + " ORDER BY CASE WHEN item_serial=? THEN 0 ELSE 1 END, id LIMIT 1"
            : "SELECT grade FROM character_inventory WHERE character_id=? AND item_id=?"
                + " ORDER BY id LIMIT 1";
    try (var ps = connection.prepareStatement(sql)) {
      ps.setLong(1, owner);
      ps.setString(2, petId);
      if (hasSerial) {
        ps.setLong(3, serial);
      }
      try (var rs = ps.executeQuery()) {
        return rs.next() ? rs.getString(1) : null;
      }
    }
  }

  private static StockPetExpeditions.Reward pickWeighted(
      List<StockPetExpeditions.Reward> pool, long seed) {
    BigDecimal total = BigDecimal.ZERO;
    for (var reward : pool) {
      total = total.add(reward.weight());
    }
    if (total.signum() <= 0) {
      return pool.getFirst();
    }
    BigDecimal target =
        BigDecimal.valueOf(Math.floorMod(seed, 1_000_000L))
            .multiply(total)
            .divide(BigDecimal.valueOf(1_000_000L), 12, RoundingMode.DOWN);
    BigDecimal cumulative = BigDecimal.ZERO;
    StockPetExpeditions.Reward lastPositive = pool.getFirst();
    for (var reward : pool) {
      if (reward.weight().signum() > 0) {
        lastPositive = reward;
        cumulative = cumulative.add(reward.weight());
        if (target.compareTo(cumulative) < 0) {
          return reward;
        }
      }
    }
    return lastPositive;
  }

  private static boolean consumeSpecialTicket(
      Connection connection, long owner, String itemId, int cost) throws SQLException {
    if (itemId == null || itemId.isBlank() || cost <= 0) {
      return false;
    }
    if (tableExists(connection, "p9_goods")
        && exec(
                connection,
                "UPDATE p9_goods SET n=n-? WHERE owner=? AND item=? AND n>=?",
                cost,
                owner,
                itemId,
                cost)
            == 1) {
      return true;
    }
    return HomesteadInventoryBridge.consumeItemById(connection, owner, itemId, cost);
  }

  private static Phase9ResponseData.RewardItem grantCatalogReward(
      Connection connection,
      Phase9Endgame game,
      long owner,
      int slot,
      int tier,
      long now,
      int repeatCount,
      boolean special,
      StockPetExpeditions.Reward reward)
      throws Exception {
    String kind = special ? "special" : "normal";
    String mailSourceKey =
        "pet_explore:"
            + owner
            + ":"
            + slot
            + ":"
            + tier
            + ":"
            + now
            + ":"
            + repeatCount
            + ":"
            + kind
            + ":"
            + reward.item();
    HomesteadInventoryBridge.grantSingleSourceItem(
        connection,
        game,
        owner,
        reward.item(),
        reward.quantity(),
        "MATERIAL_TAB",
        "HIGH",
        mailSourceKey,
        "宠物远征奖励",
        "背包空间不足，宠物远征奖励已通过系统邮件发送。");
    return new Phase9ResponseData.RewardItem(reward.item(), reward.quantity(), 0L, "");
  }

  static SlotRewards settleSlotRewards(
      Connection connection,
      Phase9Endgame game,
      StockPetExpeditions.Catalog catalog,
      long owner,
      long now,
      int slot,
      int tier,
      String petId,
      long petSerial,
      int repeatCount,
      int claimMode)
      throws Exception {
    if (catalog == null) {
      game.credit(connection, "P9_Essence", tier);
      game.gold(connection, 25L * tier);
      return new SlotRewards(List.of(), List.of());
    }
    List<StockPetExpeditions.Reward> normalPool = new ArrayList<>();
    List<StockPetExpeditions.Reward> specialPool = new ArrayList<>();
    for (var reward : catalog.rewardsForArea(tier)) {
      if (Boolean.TRUE.equals(reward.special())) {
        specialPool.add(reward);
      } else {
        normalPool.add(reward);
      }
    }
    long seed = owner * 31L + slot * 17L + tier * 13L + now + repeatCount;
    List<Phase9ResponseData.RewardItem> normal = new ArrayList<>();
    List<Phase9ResponseData.RewardItem> special = new ArrayList<>();
    if (!normalPool.isEmpty()) {
      normal.add(
          grantCatalogReward(
              connection,
              game,
              owner,
              slot,
              tier,
              now,
              repeatCount,
              false,
              pickWeighted(normalPool, seed)));
    }
    if (!specialPool.isEmpty() && claimMode != 0) {
      String grade = resolvePetGrade(connection, owner, petId, petSerial, catalog);
      int cost = catalog.specialClaimCost(grade);
      boolean paid =
          cost <= 0 || consumeSpecialTicket(connection, owner, catalog.specialClaimItem(), cost);
      if (paid) {
        special.add(
            grantCatalogReward(
                connection,
                game,
                owner,
                slot,
                tier,
                now,
                repeatCount,
                true,
                pickWeighted(specialPool, seed ^ 0x9E3779B9L)));
      } else if (claimMode == CLAIM_MODE_SPECIAL) {
        require(false);
      }
    }
    return new SlotRewards(normal, special);
  }
}
