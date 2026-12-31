// 【模块职责】读取银行存取所需的背包物品、原版定义与叠放限制。
// 【上游入口与下游输出】BankService/BankItemTransfers 传入事务连接，获取来源、目标和可合并数量。
// 【线程模型与不变量】只读当前事务；序列号和绑定标记依据具名结果列，绝不互换。
// 【安全修改指南】变更旧库列或物品归属校验时验证普通、已冠名、个人与共享仓的往返。
package org.jfzr.economy;

import java.sql.Connection;
import java.sql.SQLException;
import java.util.List;
import java.util.Locale;
import java.util.Objects;
import org.jfzr.economy.BankService.BankItem;
import org.jfzr.economy.zenith.StockIdentity;
import org.jfzr.feature.FeatureDb;

final class BankItemSources {
  private BankItemSources() {}

  static void requireBankablePity(Connection connection, long instance) throws SQLException {
    for (String table : List.of("solo_enhance_blessing", "economy_enhance_pity")) {
      if (StockIdentity.table(connection, table) && hasAccruedPity(connection, table, instance)) {
        throw new IllegalArgumentException("Bank does not yet preserve accrued enhancement protection");
      }
    }
  }

  static boolean hasAccruedPity(Connection connection, String table, long instance) throws SQLException {
    try (var query = connection.prepareStatement(
        "SELECT 1 FROM " + table + " WHERE instance_id=? AND misses>0")) {
      query.setLong(1, instance);
      try (var rows = query.executeQuery()) {
        return rows.next();
      }
    }
  }

  record DepositSource(
      FeatureDb.InvRow bag,
      long resolvedItemRowId,
      long itemSerial,
      int enhancement,
      String grade,
      double durability,
      String expireTime,
      String bindType,
      String inventoryTab,
      boolean metadataMissing,
      int isBound) {}

  record ItemMetadata(long rowId, String bindType, String inventoryTab) {}

  static DepositSource readDepositSource(
      Connection connection, long characterId, int fromTab, int fromSlot) throws SQLException {
    DepositSource source = readBagSlot(connection, characterId, fromTab, fromSlot);
    if (source == null) {
      throw new IllegalArgumentException("Bag item not found");
    }
    return source;
  }

  static boolean hasItemInfoIdColumn(Connection connection) throws SQLException {
    return StockIdentity.table(connection, "ItemInfo")
        && hasTableColumn(connection, "ItemInfo", "Id");
  }

  private static boolean hasItemInfoMetadataColumns(Connection connection) throws SQLException {
    return StockIdentity.table(connection, "ItemInfo")
        && hasTableColumn(connection, "ItemInfo", "BindType")
        && hasTableColumn(connection, "ItemInfo", "InventoryTab");
  }

  static ItemMetadata resolveItemMetadata(Connection connection, long itemRowId, String itemId)
      throws SQLException {
    if (!hasItemInfoMetadataColumns(connection)) {
      return null;
    }
    boolean hasId = hasTableColumn(connection, "ItemInfo", "Id");
    if (itemRowId > 0) {
      String sql = hasId
          ? "SELECT row_id,BindType,InventoryTab FROM ItemInfo WHERE row_id=? AND Id=? LIMIT 1"
          : "SELECT row_id,BindType,InventoryTab FROM ItemInfo WHERE row_id=? LIMIT 1";
      try (var query = connection.prepareStatement(sql)) {
        query.setLong(1, itemRowId);
        if (hasId) {
          query.setString(2, itemId);
        }
        try (var rows = query.executeQuery()) {
          if (!rows.next()) {
            return null;
          }
          return new ItemMetadata(rows.getLong(1), rows.getString(2), rows.getString(3));
        }
      }
    }
    if (!hasId || itemId == null || itemId.isBlank()) {
      return null;
    }
    String fallbackSql =
        "SELECT row_id,BindType,InventoryTab FROM ItemInfo WHERE Id=? ORDER BY row_id LIMIT 1";
    try (var query = connection.prepareStatement(fallbackSql)) {
      query.setString(1, itemId);
      try (var rows = query.executeQuery()) {
        if (!rows.next()) {
          return null;
        }
        return new ItemMetadata(rows.getLong(1), rows.getString(2), rows.getString(3));
      }
    }
  }

  private static DepositSource readBagSlot(
      Connection connection, long characterId, int tab, int slot) throws SQLException {
    boolean hasExpire = hasTableColumn(connection, "character_inventory", "expire_time");
    boolean hasIsBound = hasTableColumn(connection, "character_inventory", "is_bound");
    boolean hasSerial = hasTableColumn(connection, "character_inventory", "item_serial");
    String expireCol = hasExpire ? "expire_time" : "NULL";
    String isBoundCol = hasIsBound ? "COALESCE(is_bound,0)" : "0";
    String serialCol = hasSerial ? "COALESCE(item_serial,0)" : "0";
    String sql =
        "SELECT id,slot_index,tab,item_row_id,item_id,stack_count,equipped,"
            + "COALESCE(option_choice,''),COALESCE(enhance_level,0),COALESCE(grade,''),"
            + "COALESCE(durability,0)," + expireCol + " AS expire_time,"
            + isBoundCol + " AS is_bound," + serialCol + " AS item_serial "
            + "FROM character_inventory WHERE character_id=? AND equipped=0 AND tab=? AND slot_index=?";
    try (var findCharacterInventory = connection.prepareStatement(sql)) {
      findCharacterInventory.setLong(1, characterId);
      findCharacterInventory.setInt(2, tab);
      findCharacterInventory.setInt(3, slot);
      try (var rows = findCharacterInventory.executeQuery()) {
        if (!rows.next()) {
          return null;
        }
        long rawRowId = rows.getLong(4);
        String itemId = rows.getString(5);
        FeatureDb.InvRow bag =
            new FeatureDb.InvRow(
                rows.getLong(1),
                rows.getInt(2),
                rows.getInt(3),
                rawRowId,
                itemId,
                rows.getInt(6),
                false,
                rows.getString(8));
        return buildDepositSource(
            connection,
            bag,
            rows.getLong("item_serial"),
            rows.getInt(9),
            rows.getString(10),
            rows.getDouble(11),
            rows.getString("expire_time"),
            rows.getInt("is_bound"));
      }
    }
  }

  private static DepositSource buildDepositSource(
      Connection connection,
      FeatureDb.InvRow bag,
      long itemSerial,
      int enhancement,
      String grade,
      double durability,
      String expireTime,
      int isBound)
      throws SQLException {
    long resolvedRowId = bag.itemRowId();
    if (!hasItemInfoMetadataColumns(connection)) {
      return new DepositSource(
          bag, resolvedRowId, itemSerial, enhancement, grade, durability, expireTime, null, null, false, isBound);
    }
    ItemMetadata metadata = resolveItemMetadata(connection, bag.itemRowId(), bag.itemId());
    if (metadata == null) {
      return new DepositSource(
          bag, resolvedRowId, itemSerial, enhancement, grade, durability, expireTime, null, null, true, isBound);
    }
    if (bag.itemRowId() <= 0 && metadata.rowId() > 0) {
      resolvedRowId = metadata.rowId();
    }
    return new DepositSource(
        bag,
        resolvedRowId,
        itemSerial,
        enhancement,
        grade,
        durability,
        expireTime,
        metadata.bindType(),
        metadata.inventoryTab(),
        false,
        isBound);
  }

  static void requireBankableItem(int toCategory, DepositSource deposit) {
    String expireTime = deposit.expireTime();
    if (expireTime != null && !expireTime.isBlank()) {
      throw new IllegalArgumentException("Timed items cannot be stored in bank");
    }
    if (deposit.metadataMissing()) {
      throw new IllegalArgumentException("Unknown item cannot be stored in bank");
    }
    String rawTab = deposit.inventoryTab();
    String tab = rawTab == null ? "" : rawTab.trim().toUpperCase(Locale.ROOT);
    if ("QUEST_TAB".equals(tab) || "PENDING".equals(tab)) {
      throw new IllegalArgumentException("Quest or pending items cannot be stored in bank");
    }
    if (toCategory >= 1) {
      boolean instanceBound =
          TradeModels.isInstanceBoundForTrade(
              deposit.bindType(), deposit.isBound(), deposit.enhancement());
      if (!TradeModels.isTradable(deposit.bindType(), rawTab, instanceBound)) {
        throw new IllegalArgumentException("Bound or non-tradable item cannot enter shared bank");
      }
    }
  }

  static void requireSharedBankable(Connection connection, BankItem item) throws SQLException {
    ItemMetadata metadata = resolveItemMetadata(connection, item.itemRowId(), item.itemId());
    if (metadata == null) {
      throw new IllegalArgumentException("Bound or non-tradable item cannot enter shared bank");
    }
    boolean instanceBound =
        TradeModels.isInstanceBoundForTrade(
            metadata.bindType(), item.isBound(), item.enhanceLevel());
    if (!TradeModels.isTradable(metadata.bindType(), metadata.inventoryTab(), instanceBound)) {
      throw new IllegalArgumentException("Bound or non-tradable item cannot enter shared bank");
    }
  }

  private static int maxStackCount(Connection connection, long itemRowId, String itemId)
      throws SQLException {
    if (!StockIdentity.table(connection, "ItemInfo")
        || !hasTableColumn(connection, "ItemInfo", "MaxStackCount")) {
      return 1;
    }
    if (itemRowId > 0) {
      try (var query = connection.prepareStatement("SELECT MaxStackCount FROM ItemInfo WHERE row_id=?")) {
        query.setLong(1, itemRowId);
        try (var rows = query.executeQuery()) {
          return rows.next() ? Math.max(1, rows.getInt(1)) : 1;
        }
      }
    }
    if (!hasTableColumn(connection, "ItemInfo", "Id") || itemId == null || itemId.isBlank()) {
      return 1;
    }
    try (var query = connection.prepareStatement(
        "SELECT MaxStackCount FROM ItemInfo WHERE Id=? ORDER BY row_id LIMIT 1")) {
      query.setString(1, itemId);
      try (var rows = query.executeQuery()) {
        return rows.next() ? Math.max(1, rows.getInt(1)) : 1;
      }
    }
  }

  record MergeItem(
      long itemRowId,
      String itemId,
      int stackCount,
      int enhanceLevel,
      String grade,
      double durability,
      String optionChoice,
      int isBound) {
    static MergeItem from(BankItem item) {
      return from(item, item.itemRowId());
    }

    static MergeItem from(BankItem item, long resolvedItemRowId) {
      return new MergeItem(
          resolvedItemRowId,
          item.itemId(),
          item.stackCount(),
          item.enhanceLevel(),
          item.grade(),
          item.durability(),
          item.optionChoice(),
          item.isBound());
    }

    static MergeItem from(DepositSource source) {
      FeatureDb.InvRow bag = source.bag();
      return new MergeItem(
          source.resolvedItemRowId(),
          bag.itemId(),
          bag.count(),
          source.enhancement(),
          source.grade(),
          source.durability(),
          bag.optionChoice(),
          source.isBound());
    }
  }

  static int validateMergeStack(
      Connection connection,
      MergeItem existing,
      MergeItem incoming,
      int count,
      String occupiedMessage)
      throws SQLException {
    boolean sameAttributes =
        existing.itemRowId() == incoming.itemRowId()
            && Objects.equals(existing.itemId(), incoming.itemId())
            && existing.enhanceLevel() == 0
            && incoming.enhanceLevel() == 0
            && Objects.equals(existing.grade(), incoming.grade())
            && Double.compare(existing.durability(), incoming.durability()) == 0
            && Objects.equals(existing.optionChoice(), incoming.optionChoice())
            && existing.isBound() == incoming.isBound();
    if (!sameAttributes) {
      throw new IllegalArgumentException(occupiedMessage);
    }
    int maxStack = maxStackCount(connection, existing.itemRowId(), existing.itemId());
    if (maxStack <= 1) {
      throw new IllegalArgumentException(occupiedMessage);
    }
    if (existing.stackCount() > maxStack - count) {
      throw new IllegalArgumentException("Destination stack exceeds max stack count");
    }
    return Math.addExact(existing.stackCount(), count);
  }

  static DepositSource readDestinationBag(
      Connection connection, long characterId, int toTab, int toSlot) throws SQLException {
    return readBagSlot(connection, characterId, toTab, toSlot);
  }

  static String normalizeGrade(
      Connection connection, long itemRowId, String itemId, String rawGrade) throws SQLException {
    if (rawGrade != null && !rawGrade.isBlank()) {
      return rawGrade.trim();
    }
    if (StockIdentity.table(connection, "ItemInfo")
        && hasTableColumn(connection, "ItemInfo", "Grade")) {
      if (itemRowId > 0) {
        String byRowId =
            queryItemGrade(
                connection, "SELECT Grade FROM ItemInfo WHERE row_id=? LIMIT 1", itemRowId);
        if (byRowId != null) {
          return byRowId;
        }
      }
      if (hasTableColumn(connection, "ItemInfo", "Id") && itemId != null && !itemId.isBlank()) {
        String byId =
            queryItemGrade(
                connection, "SELECT Grade FROM ItemInfo WHERE Id=? ORDER BY row_id LIMIT 1", itemId);
        if (byId != null) {
          return byId;
        }
      }
    }
    return "LOW";
  }

  private static String queryItemGrade(Connection connection, String sql, Object key)
      throws SQLException {
    try (var query = connection.prepareStatement(sql)) {
      query.setObject(1, key);
      try (var rows = query.executeQuery()) {
        if (!rows.next()) {
          return null;
        }
        String grade = rows.getString(1);
        return grade != null && !grade.isBlank() ? grade.trim() : null;
      }
    }
  }

  static boolean hasTableColumn(Connection connection, String table, String column)
      throws SQLException {
    try (var st = connection.createStatement();
        var rs = st.executeQuery("PRAGMA table_info(" + table + ")")) {
      while (rs.next()) {
        if (column.equalsIgnoreCase(rs.getString(2))) {
          return true;
        }
      }
      return false;
    }
  }
}
