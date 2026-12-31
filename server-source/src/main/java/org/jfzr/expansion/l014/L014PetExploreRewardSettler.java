// 【模块职责】提供宠物探险原版目录奖励的单账本原子结算器，彻底消除背包与 p9_goods 双写翻倍。
// 【上下游】由外层探险领奖入口或后续 Phase9PetExpeditionLedger 委托调用；只读目录与宠物表，按单账本写背包或回退 p9_goods。
// 【线程模型与不变量】无共享可变状态；在单次 WriteTxn.withFiveSecondWait 内原子完成槽位核销与发奖，满包或非法 claimMode 整体回滚。
// 【修改后的验证入口】运行 L014PetExploreNoDoubleGrantTest 与 Phase9PetExpeditionRegression。
package org.jfzr.expansion.l014;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.List;
import org.jfzr.data.Database;
import org.jfzr.data.dao.InventorySerialAllocator;
import org.jfzr.data.dao.RewardInventory;
import org.jfzr.feature.StockPetExpeditions;
import org.jfzr.feature.WriteTxn;

public final class L014PetExploreRewardSettler {
  public static final int CLAIM_MODE_NORMAL = 0;
  public static final int CLAIM_MODE_SPECIAL = 1;
  private static final int MAX_EXPLORE_SLOTS = 3;

  public enum LedgerTarget {
    CHARACTER_INVENTORY,
    P9_GOODS
  }

  public record GrantedReward(String itemId, int quantity, LedgerTarget ledger) {}

  public record SettlementOutcome(
      int slot,
      int tier,
      List<GrantedReward> normalRewards,
      List<GrantedReward> specialRewards,
      LedgerTarget ledger) {
    public SettlementOutcome {
      normalRewards = normalRewards == null ? List.of() : List.copyOf(normalRewards);
      specialRewards = specialRewards == null ? List.of() : List.copyOf(specialRewards);
    }
  }

  private record ExploreBinding(String petId, long petSerial, int repeatCount) {}

  private L014PetExploreRewardSettler() {}

  public static void validateClaimMode(int claimMode) {
    if (claimMode != CLAIM_MODE_NORMAL && claimMode != CLAIM_MODE_SPECIAL) {
      throw new IllegalArgumentException(
          "Invalid pet explore claimMode: " + claimMode + " (expected 0 or 1)");
    }
  }

  public static boolean isInventoryReady(Connection connection) throws SQLException {
    if (connection == null) {
      return false;
    }
    return tableExists(connection, "character_inventory")
        && tableExists(connection, "ItemInfo")
        && tableExists(connection, "inventory_tab_map");
  }

  public static GrantedReward grantCatalogReward(
      Connection connection, long owner, StockPetExpeditions.Reward reward) throws Exception {
    if (connection == null || owner <= 0L || reward == null) {
      throw new IllegalArgumentException("Invalid catalog reward grant arguments");
    }
    if (reward.item() == null || reward.item().isBlank() || reward.quantity() <= 0) {
      throw new IllegalArgumentException("Invalid catalog reward item or quantity");
    }
    if (isInventoryReady(connection)) {
      RewardInventory.give(connection, owner, reward.item(), reward.quantity());
      return new GrantedReward(reward.item(), reward.quantity(), LedgerTarget.CHARACTER_INVENTORY);
    }
    creditGoodsFallback(connection, owner, reward.item(), reward.quantity());
    return new GrantedReward(reward.item(), reward.quantity(), LedgerTarget.P9_GOODS);
  }

  public static SettlementOutcome settleSlot(
      Database db,
      StockPetExpeditions.Catalog catalog,
      long owner,
      long nowEpochSec,
      int slot,
      int claimMode)
      throws Exception {
    validateClaimMode(claimMode);
    if (db == null || catalog == null || owner <= 0L || nowEpochSec <= 0L) {
      throw new IllegalArgumentException("Invalid pet explore settlement arguments");
    }
    if (slot < 0 || slot >= MAX_EXPLORE_SLOTS) {
      throw new IllegalArgumentException("Invalid pet explore slot: " + slot);
    }
    try (Connection connection = db.open()) {
      boolean inventoryReady = isInventoryReady(connection);
      if (inventoryReady) {
        InventorySerialAllocator.ensureSchema(connection);
      }
      try (WriteTxn tx = WriteTxn.withFiveSecondWait(connection)) {
        SettlementOutcome outcome =
            settleSlotInTxn(connection, catalog, owner, nowEpochSec, slot, claimMode, inventoryReady);
        tx.commit();
        return outcome;
      }
    }
  }

  private static SettlementOutcome settleSlotInTxn(
      Connection connection,
      StockPetExpeditions.Catalog catalog,
      long owner,
      long nowEpochSec,
      int slot,
      int claimMode,
      boolean inventoryReady)
      throws Exception {
    int tier = loadReadyTier(connection, owner, slot, nowEpochSec);
    ExploreBinding binding = readBindingOptional(connection, owner, slot);
    deleteReadyExplore(connection, owner, slot, nowEpochSec, binding != null);

    List<StockPetExpeditions.Reward> normalPool = new ArrayList<>();
    List<StockPetExpeditions.Reward> specialPool = new ArrayList<>();
    splitRewardPools(catalog.rewardsForArea(tier), normalPool, specialPool);

    long seed = owner * 31L + slot * 17L + tier * 13L + nowEpochSec + binding.repeatCount();
    List<GrantedReward> normal = new ArrayList<>();
    List<GrantedReward> special = new ArrayList<>();
    if (!normalPool.isEmpty()) {
      normal.add(grantCatalogReward(connection, owner, pickWeighted(normalPool, seed)));
    }
    if (claimMode == CLAIM_MODE_SPECIAL && !specialPool.isEmpty()) {
      consumeSpecialTicketIfNeeded(connection, catalog, owner, binding, inventoryReady);
      StockPetExpeditions.Reward picked = pickWeighted(specialPool, seed ^ 0x9E3779B9L);
      special.add(grantCatalogReward(connection, owner, picked));
    }
    LedgerTarget ledger =
        inventoryReady ? LedgerTarget.CHARACTER_INVENTORY : LedgerTarget.P9_GOODS;
    return new SettlementOutcome(slot, tier, normal, special, ledger);
  }

  private static int loadReadyTier(
      Connection connection, long owner, int slot, long nowEpochSec) throws SQLException {
    String sql = "SELECT tier FROM p9_explore WHERE owner=? AND slot=? AND ready<=?";
    try (PreparedStatement ps = connection.prepareStatement(sql)) {
      ps.setLong(1, owner);
      ps.setInt(2, slot);
      ps.setLong(3, nowEpochSec);
      try (ResultSet rs = ps.executeQuery()) {
        if (!rs.next()) {
          throw new IllegalArgumentException("Pet explore slot not found or not ready: " + slot);
        }
        return rs.getInt(1);
      }
    }
  }

  private static void deleteReadyExplore(
      Connection connection, long owner, int slot, long nowEpochSec, boolean hasBinding)
      throws SQLException {
    int deleted =
        exec(
            connection,
            "DELETE FROM p9_explore WHERE owner=? AND slot=? AND ready<=?",
            owner,
            slot,
            nowEpochSec);
    if (deleted != 1) {
      throw new IllegalArgumentException("Failed to consume ready pet explore slot: " + slot);
    }
    if (hasBinding && tableExists(connection, "p9_explore_pet_binding")) {
      exec(
          connection,
          "DELETE FROM p9_explore_pet_binding WHERE owner=? AND slot=?",
          owner,
          slot);
    }
  }

  private static ExploreBinding readBindingOptional(
      Connection connection, long owner, int slot) throws SQLException {
    if (!tableExists(connection, "p9_explore_pet_binding")) {
      return new ExploreBinding("", 0L, 0);
    }
    String sql =
        "SELECT pet_id,pet_serial,repeat_count FROM p9_explore_pet_binding"
            + " WHERE owner=? AND slot=?";
    try (PreparedStatement ps = connection.prepareStatement(sql)) {
      ps.setLong(1, owner);
      ps.setInt(2, slot);
      try (ResultSet rs = ps.executeQuery()) {
        if (!rs.next()) {
          return new ExploreBinding("", 0L, 0);
        }
        String petId = rs.getString(1);
        return new ExploreBinding(petId == null ? "" : petId, rs.getLong(2), rs.getInt(3));
      }
    }
  }

  private static void splitRewardPools(
      List<StockPetExpeditions.Reward> rewards,
      List<StockPetExpeditions.Reward> normalPool,
      List<StockPetExpeditions.Reward> specialPool) {
    for (StockPetExpeditions.Reward reward : rewards) {
      if (Boolean.TRUE.equals(reward.special())) {
        specialPool.add(reward);
      } else {
        normalPool.add(reward);
      }
    }
  }

  private static void consumeSpecialTicketIfNeeded(
      Connection connection,
      StockPetExpeditions.Catalog catalog,
      long owner,
      ExploreBinding binding,
      boolean inventoryReady)
      throws Exception {
    String grade = resolvePetGrade(connection, owner, binding, catalog);
    int cost = catalog.specialClaimCost(grade);
    if (cost <= 0) {
      return;
    }
    String ticketItem = catalog.specialClaimItem();
    if (ticketItem == null || ticketItem.isBlank()) {
      throw new IllegalArgumentException("Missing special claim ticket item id");
    }
    if (tableExists(connection, "p9_goods") && deductGoods(connection, owner, ticketItem, cost)) {
      return;
    }
    if (inventoryReady && RewardInventory.count(connection, owner, ticketItem) >= cost) {
      RewardInventory.remove(connection, owner, ticketItem, cost);
      return;
    }
    throw new IllegalArgumentException("Insufficient special claim ticket: " + ticketItem);
  }

  private static String resolvePetGrade(
      Connection connection,
      long owner,
      ExploreBinding binding,
      StockPetExpeditions.Catalog catalog)
      throws SQLException {
    String invGrade = queryInventoryGrade(connection, owner, binding);
    if (invGrade != null && catalog.claimCosts().containsKey(invGrade)) {
      return invGrade;
    }
    if (catalog.claimCosts().containsKey("N")) {
      return "N";
    }
    if (catalog.claimCosts().isEmpty()) {
      return "";
    }
    return catalog.claimCosts().keySet().iterator().next();
  }

  private static String queryInventoryGrade(
      Connection connection, long owner, ExploreBinding binding) throws SQLException {
    if (binding.petId().isEmpty()
        || !tableExists(connection, "character_inventory")
        || !columnExists(connection, "character_inventory", "grade")) {
      return null;
    }
    String sql =
        "SELECT grade FROM character_inventory WHERE character_id=? AND item_id=?"
            + " ORDER BY CASE WHEN item_serial=? THEN 0 ELSE 1 END, id LIMIT 1";
    try (PreparedStatement ps = connection.prepareStatement(sql)) {
      ps.setLong(1, owner);
      ps.setString(2, binding.petId());
      ps.setLong(3, binding.petSerial());
      try (ResultSet rs = ps.executeQuery()) {
        return rs.next() ? rs.getString(1) : null;
      }
    }
  }

  private static StockPetExpeditions.Reward pickWeighted(
      List<StockPetExpeditions.Reward> pool, long seed) {
    BigDecimal total = BigDecimal.ZERO;
    for (StockPetExpeditions.Reward reward : pool) {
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
    for (StockPetExpeditions.Reward reward : pool) {
      if (reward.weight().signum() <= 0) {
        continue;
      }
      lastPositive = reward;
      cumulative = cumulative.add(reward.weight());
      if (target.compareTo(cumulative) < 0) {
        return reward;
      }
    }
    return lastPositive;
  }

  private static void creditGoodsFallback(
      Connection connection, long owner, String item, int quantity) throws SQLException {
    exec(
        connection,
        "INSERT INTO p9_goods(owner,item,n) VALUES(?,?,?)"
            + " ON CONFLICT(owner,item) DO UPDATE SET n=n+excluded.n",
        owner,
        item,
        quantity);
  }

  private static boolean deductGoods(
      Connection connection, long owner, String item, int cost) throws SQLException {
    int updated =
        exec(
            connection,
            "UPDATE p9_goods SET n=n-? WHERE owner=? AND item=? AND n>=?",
            cost,
            owner,
            item,
            cost);
    return updated == 1;
  }

  private static boolean tableExists(Connection connection, String tableName) throws SQLException {
    String sql = "SELECT 1 FROM sqlite_master WHERE type='table' AND name=? LIMIT 1";
    try (PreparedStatement ps = connection.prepareStatement(sql)) {
      ps.setString(1, tableName);
      try (ResultSet rs = ps.executeQuery()) {
        return rs.next();
      }
    }
  }

  private static boolean columnExists(Connection connection, String tableName, String columnName)
      throws SQLException {
    try (var st = connection.createStatement();
        var rs = st.executeQuery("PRAGMA table_info('" + tableName + "')")) {
      while (rs.next()) {
        if (columnName.equalsIgnoreCase(rs.getString("name"))) {
          return true;
        }
      }
      return false;
    }
  }

  private static int exec(Connection connection, String sql, Object... args) throws SQLException {
    try (PreparedStatement ps = connection.prepareStatement(sql)) {
      for (int i = 0; i < args.length; i++) {
        ps.setObject(i + 1, args[i]);
      }
      return ps.executeUpdate();
    }
  }
}
