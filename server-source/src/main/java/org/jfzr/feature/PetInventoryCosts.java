/* 【职责】按原顺序核验并扣除宠物成长所需食物、材料及金币。
 * 【上下游】喂食、进化与变形共用调用者事务；扣物后返回需要刷新的背包格。
 * 【不变量】不消费已装备、过期或不可用的堆栈，按槽位再行号扣；不足时保留业务原因。
 * 【修改指南】复测整堆/部分扣除、回滚、旧背包列及有无原始食物目录的行为。 */
package org.jfzr.feature;

import static org.jfzr.economy.TradeModels.tableExists;
import static org.jfzr.feature.PetAndServantLifecycleService.SAFE_ITEM_ID_PATTERN;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import org.jfzr.data.dao.P12WaveStateDao.BusinessRejectionException;
import org.jfzr.economy.zenith.StockIdentity;
import org.jfzr.economy.zenith.UnifiedGameLedgerRepository;
import java.util.Optional;
import java.util.regex.Pattern;
import org.jfzr.feature.PetAndServantLifecycleService.LifecycleException;
import org.jfzr.feature.PetAndServantLifecycleService.MaterialCost;
import org.jfzr.feature.PetAndServantLifecycleService.Reason;

final class PetInventoryCosts {
  private PetInventoryCosts() {}

  private static final Pattern ALLOWED_PET_FOOD_PATTERN =
      Pattern.compile("^[A-Z0-9_-]*PET[A-Z0-9_-]*FOOD[A-Z0-9_-]*$");

  private record InventoryStack(long rowId, int tab, int slotIndex, int stackCount) {}

  static long countAvailable(
      Connection connection, long characterId, String itemId) throws SQLException {
    String expireClause = PetRosterInventory.expiry(connection);
    String sql =
        "SELECT COALESCE(SUM(stack_count), 0) FROM character_inventory"
            + " WHERE character_id = ? AND item_id = ? AND equipped = 0 AND slot_index >= 0"
            + " AND stack_count > 0"
            + expireClause;
    try (PreparedStatement ps = connection.prepareStatement(sql)) {
      ps.setLong(1, characterId);
      ps.setString(2, itemId);
      try (ResultSet rs = ps.executeQuery()) {
        return rs.next() ? rs.getLong(1) : 0L;
      }
    }
  }

  static void requireFood(Connection connection, String foodItemId)
      throws SQLException {
    if (tableExists(connection, "ItemInfo") && hasPetFoodCatalogColumns(connection)) {
      String sql =
          """
          SELECT 1
            FROM ItemInfo
           WHERE Id = ?
             AND InventoryTab = 'PET_CONSUME_TAB'
             AND UsableInfo_CooldownCategory = 'PET_Food'
             AND UsableInfo_UseEffect = 'RESTORE_DURABILITY'
           LIMIT 1
          """;
      try (PreparedStatement ps = connection.prepareStatement(sql)) {
        ps.setString(1, foodItemId);
        try (ResultSet rs = ps.executeQuery()) {
          if (rs.next()) {
            return;
          }
        }
      }
      throw new LifecycleException(
          Reason.INVALID_ARGUMENT, "Item is not an allowed pet food template: " + foodItemId);
    }
    String normalized = foodItemId.trim().toUpperCase(Locale.ROOT);
    if (!SAFE_ITEM_ID_PATTERN.matcher(normalized).matches()
        || !ALLOWED_PET_FOOD_PATTERN.matcher(normalized).matches()) {
      throw new LifecycleException(
          Reason.INVALID_ARGUMENT, "Item is not an allowed pet food template: " + foodItemId);
    }
  }

  private static boolean hasPetFoodCatalogColumns(Connection connection) throws SQLException {
    String sql =
        """
        SELECT count(*)
          FROM pragma_table_info('ItemInfo')
         WHERE name IN ('Id', 'InventoryTab', 'UsableInfo_CooldownCategory', 'UsableInfo_UseEffect')
        """;
    try (PreparedStatement ps = connection.prepareStatement(sql);
        ResultSet rs = ps.executeQuery()) {
      return rs.next() && rs.getInt(1) == 4;
    }
  }

  static List<P12StockSaveBridge.InventorySlotSync> takeItems(
      Connection connection, long characterId, String itemId, int requiredCount) throws SQLException {
    return consume(connection, characterId, itemId, requiredCount, null, null);
  }

  static List<P12StockSaveBridge.InventorySlotSync> takeShopCrest(Connection connection, int characterId,
      PetShopCrests.Cost cost, UnifiedGameLedgerRepository journal) throws SQLException {
    try {
      return consume(connection, characterId, cost.item(), cost.count(), cost.tab(), journal);
    } catch (LifecycleException ex) {
      if (ex.reason() == Reason.INSUFFICIENT_ITEM) {
        throw new BusinessRejectionException(ex.getMessage());
      }
      throw ex;
    }
  }

  private static List<P12StockSaveBridge.InventorySlotSync> consume(Connection connection, long characterId,
      String itemId, int requiredCount, Integer requiredTab, UnifiedGameLedgerRepository journal) throws SQLException {
    String expireClause = PetRosterInventory.expiry(connection);
    boolean withTab = requiredTab != null || hasColumn(connection, "character_inventory", "tab");
    String tabExpr = withTab ? "tab" : "0";
    String querySql =
        "SELECT id, " + tabExpr + ", slot_index, stack_count FROM character_inventory"
            + " WHERE character_id = ? AND item_id = ? AND equipped = 0 AND slot_index >= 0"
            + " AND stack_count > 0"
            + expireClause
            + (requiredTab == null ? "" : " AND tab=?")
            + " ORDER BY slot_index ASC, id ASC";
    List<InventoryStack> stacks = new ArrayList<>();
    long totalAvailable = 0L;
    try (PreparedStatement ps = connection.prepareStatement(querySql)) {
      ps.setLong(1, characterId);
      ps.setString(2, itemId);
      if (requiredTab != null) {
        ps.setInt(3, requiredTab);
      }
      try (ResultSet rs = ps.executeQuery()) {
        while (rs.next()) {
          int count = rs.getInt(4);
          stacks.add(new InventoryStack(rs.getLong(1), rs.getInt(2), rs.getInt(3), count));
          totalAvailable += count;
        }
      }
    }
    if (totalAvailable < requiredCount) {
      throw new LifecycleException(
          Reason.INSUFFICIENT_ITEM,
          "Insufficient item " + itemId + ": required=" + requiredCount + ", available=" + totalAvailable);
    }
    List<P12StockSaveBridge.InventorySlotSync> syncedSlots = new ArrayList<>();
    int remaining = requiredCount;
    for (InventoryStack stack : stacks) {
      if (remaining == 0) {
        break;
      }
      int take = Math.min(remaining, stack.stackCount());
      long uid = requiredTab == null ? 0 : StockIdentity.owned(connection, characterId, stack.rowId());
      consumeStack(connection, characterId, stack, take, expireClause);
      if (requiredTab != null) {
        int left = stack.stackCount() - take;
        StockIdentity.assertStack(connection, characterId, uid, itemId, left);
        if (journal != null) {
          journal.consume(characterId, "shop", UnifiedGameLedgerRepository.item(itemId), uid, take, left);
        }
      }
      syncedSlots.add(new P12StockSaveBridge.InventorySlotSync(stack.tab(), stack.slotIndex(), 0));
      remaining -= take;
    }
    return List.copyOf(syncedSlots);
  }

  private static void consumeStack(Connection connection, long owner, InventoryStack stack,
      int amount, String expiry) throws SQLException {
    boolean remove = amount == stack.stackCount();
    String ownerAndSlot = " WHERE id = ? AND character_id = ? AND equipped = 0 AND slot_index >= 0";
    String sql = remove
        ? "DELETE FROM character_inventory" + ownerAndSlot + " AND stack_count = ?" + expiry
        : "UPDATE character_inventory SET stack_count = stack_count - ?" + ownerAndSlot + " AND stack_count >= ?" + expiry;
    try (var change = connection.prepareStatement(sql)) {
      int index = 1;
      if (!remove) {
        change.setInt(index++, amount);
      }
      change.setLong(index++, stack.rowId());
      change.setLong(index++, owner);
      change.setInt(index, amount);
      if (change.executeUpdate() != 1) {
        String action = remove ? "deleting" : "deducting";
        throw new LifecycleException(Reason.INSUFFICIENT_ITEM,
            "Concurrent inventory modification while " + action + " stack " + stack.rowId());
      }
    }
  }

  private static boolean hasColumn(Connection connection, String tableName, String columnName)
      throws SQLException {
    String sql = "PRAGMA table_info(" + tableName + ")";
    try (Statement st = connection.createStatement();
        ResultSet rs = st.executeQuery(sql)) {
      while (rs.next()) {
        if (columnName.equalsIgnoreCase(rs.getString("name"))) {
          return true;
        }
      }
      return false;
    }
  }

  static void takeGold(
      Connection connection, long characterId, long goldCost, Reason insufficientReason)
      throws SQLException {
    if (goldCost <= 0L) {
      return;
    }
    if (!tableExists(connection, "game_character")
        || !hasColumn(connection, "game_character", "gold")) {
      throw new LifecycleException(
          insufficientReason,
          "Cannot deduct gold (" + goldCost + "): game_character.gold is unavailable");
    }
    String sql =
        """
        UPDATE game_character
           SET gold = gold - ?
         WHERE id = ? AND delete_at IS NULL AND gold >= ?
        """;
    try (PreparedStatement ps = connection.prepareStatement(sql)) {
      ps.setLong(1, goldCost);
      ps.setLong(2, characterId);
      ps.setLong(3, goldCost);
      if (ps.executeUpdate() != 1) {
        throw new LifecycleException(
            insufficientReason,
            "Insufficient gold for character " + characterId + ": required=" + goldCost);
      }
    }
  }

  static void takeMaterial(
      Connection connection,
      long characterId,
      Optional<MaterialCost> cost,
      boolean zeroCostAllowed,
      String actionName)
      throws SQLException {
    if (cost.isPresent()) {
      MaterialCost material = cost.get();
      takeItems(connection, characterId, material.itemId(), material.count());
      return;
    }
    if (!zeroCostAllowed) {
      throw new LifecycleException(
          Reason.TRANSFORM_REQUIREMENT_NOT_MET,
          "Transform cost not configured (fail-closed) for " + actionName);
    }
  }
}
