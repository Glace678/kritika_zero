// 【模块职责】在背包和银行之间移动、拆分、合并原有物品行。
// 【上游入口与下游输出】BankService 验证账户和容量后，传入同一 SQLite 事务连接。
// 【线程模型与不变量】不创建独立事务；保留强化、品质和耐久，禁止覆盖既有保底进度。
// 【安全修改指南（供人类与轻量 AI 阅读）】改动 SQL 时对照存入、部分取出、交换、满栈与事务回滚。
package org.jfzr.economy;

import java.sql.Connection;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Objects;
import org.jfzr.data.dao.InventorySerialAllocator;
import org.jfzr.data.dao.RewardInventory;
import org.jfzr.economy.BankLedgerRows.ExtAttrRow;
import org.jfzr.economy.BankService.BankItem;
import org.jfzr.economy.BankService.MoveResult;
import org.jfzr.economy.zenith.StockIdentity;
import org.jfzr.feature.FeatureDb;
import org.jfzr.util.SlotKey;
import static org.jfzr.economy.BankLedgerRows.deleteEquipmentExtAttrs;
import static org.jfzr.economy.BankLedgerRows.findSlot;
import static org.jfzr.economy.BankLedgerRows.hasBankExtAttrs;
import static org.jfzr.economy.BankLedgerRows.readBankExtAttrs;
import static org.jfzr.economy.BankLedgerRows.readEquipmentExtAttrs;
import static org.jfzr.economy.BankLedgerRows.restoreBankExtAttrsToEquipment;
import static org.jfzr.economy.BankLedgerRows.writeBankExtAttrs;

final class BankItemTransfers {
  private BankItemTransfers() {}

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

  private record StatusRow(String kind, String key, double value, String source) {}

  private record LockRow(long ownerId, int category, long unlockAtMs) {}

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
            + "COALESCE(durability,0)," + expireCol + "," + isBoundCol + "," + serialCol + " "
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
            rows.getLong(13),
            rows.getInt(9),
            rows.getString(10),
            rows.getDouble(11),
            rows.getString(12),
            rows.getInt(13));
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

  private record MergeItem(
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

  private static int validateMergeStack(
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

  static BankItem depositIntoSlot(
      Connection connection,
      long characterId,
      long owner,
      int toCategory,
      int toPage,
      int toSlot,
      int count,
      BankItem existing,
      DepositSource deposit)
      throws SQLException {
    FeatureDb.InvRow bagBefore = deposit.bag();
    int enh = deposit.enhancement();
    boolean hasStatus = hasEquipmentStatus(connection, bagBefore.id());
    List<ExtAttrRow> extAttrs =
        readEquipmentExtAttrs(connection, characterId, bagBefore.id(), deposit.itemSerial());
    boolean hasExtAttrs = !extAttrs.isEmpty();
    if (existing == null) {
      if (count < bagBefore.count() && (hasStatus || hasExtAttrs)) {
        throw new IllegalArgumentException("Partial deposit unsupported for customized item");
      }
      requireAffected(
          EconomyTransaction.change(
              connection,
              "INSERT INTO p8_bank_item(owner_id,category,page,slot,item_row_id,item_id,stack_count,enhance_level,grade,durability,option_choice,is_bound) "
                  + "VALUES(?,?,?,?,?,?,?,?,?,?,?,?)",
              owner,
              toCategory,
              toPage,
              toSlot,
              deposit.resolvedItemRowId(),
              bagBefore.itemId(),
              count,
              enh,
              deposit.grade(),
              deposit.durability(),
              bagBefore.optionChoice(),
              deposit.isBound()),
          1);
      BankItem stored = findSlot(connection, owner, toCategory, toPage, toSlot);
      if (hasStatus) {
        copyEquipmentStatusToBank(connection, bagBefore.id(), stored.id());
      }
      if (hasExtAttrs) {
        writeBankExtAttrs(connection, stored.id(), extAttrs);
      }
      return stored;
    }
    if (hasStatus
        || hasBankStatus(connection, existing.id())
        || hasExtAttrs
        || hasBankExtAttrs(connection, existing.id())) {
      throw new IllegalArgumentException("Destination bank slot occupied");
    }
    int merged =
        validateMergeStack(
            connection,
            MergeItem.from(existing),
            MergeItem.from(deposit),
            count,
            "Destination bank slot occupied");
    requireAffected(
        EconomyTransaction.change(
            connection, "UPDATE p8_bank_item SET stack_count=? WHERE id=?", merged, existing.id()),
        1);
    return findSlot(connection, owner, toCategory, toPage, toSlot);
  }

  static FeatureDb.InvRow debitBag(
      Connection connection, long characterId, int count, FeatureDb.InvRow bagBefore)
      throws SQLException {
    FeatureDb.InvRow bagAfter = null;
    if (count == bagBefore.count()) {
      long itemSerial = readInventoryItemSerial(connection, characterId, bagBefore.id());
      requireAffected(
          EconomyTransaction.change(
              connection,
              "DELETE FROM character_inventory WHERE id=? AND character_id=?",
              bagBefore.id(),
              characterId),
          1);
      if (TradeModels.tableExists(connection, "equipment_instance_status")) {
        EconomyTransaction.change(
            connection,
            "DELETE FROM equipment_instance_status WHERE instance_id=?",
            bagBefore.id());
      }
      deleteEquipmentExtAttrs(connection, characterId, bagBefore.id(), itemSerial);
    } else {
      int left = bagBefore.count() - count;
      requireAffected(
          EconomyTransaction.change(
              connection,
              "UPDATE character_inventory SET stack_count=? WHERE id=? AND character_id=?",
              left,
              bagBefore.id(),
              characterId),
          1);
      bagAfter =
          new FeatureDb.InvRow(
              bagBefore.id(),
              bagBefore.slot(),
              bagBefore.tab(),
              bagBefore.itemRowId(),
              bagBefore.itemId(),
              left,
              false,
              bagBefore.optionChoice());
    }
    return bagAfter;
  }

  static void requireWithdrawWithinPossessionLimit(
      Connection connection, long characterId, int fromCategory, BankItem src, int count)
      throws Exception {
    int maxPossession = maxPossessionLimit(connection, src);
    if (maxPossession <= 0) {
      return;
    }
    long currentTotal =
        fromCategory >= 1
            ? RewardInventory.totalCount(connection, characterId, src.itemId())
            : characterBagTotal(connection, characterId, src.itemId());
    if (Math.addExact(currentTotal, count) > maxPossession) {
      throw new IllegalArgumentException("Withdrawal exceeds max possession limit");
    }
  }

  static void requireMoveWithinPossessionLimit(
      Connection connection, long characterId, BankItem source, BankItem target, int count)
      throws Exception {
    int maxPossession = maxPossessionLimit(connection, source);
    if (maxPossession <= 0) {
      return;
    }
    long currentTotal = RewardInventory.totalCount(connection, characterId, source.itemId());
    long releasedCount =
        (target != null && Objects.equals(source.itemId(), target.itemId()))
            ? target.stackCount()
            : 0L;
    long projected = Math.addExact(Math.subtractExact(currentTotal, releasedCount), count);
    if (projected > maxPossession) {
      throw new IllegalArgumentException("Bank move exceeds max possession limit");
    }
  }

  private static int maxPossessionLimit(Connection connection, BankItem src) throws SQLException {
    if (!StockIdentity.table(connection, "ItemInfo")
        || !hasTableColumn(connection, "ItemInfo", "MaxPossessionLimit")) {
      return 0;
    }
    if (src.itemRowId() > 0) {
      try (var query =
          connection.prepareStatement(
              "SELECT MaxPossessionLimit FROM ItemInfo WHERE row_id=? LIMIT 1")) {
        query.setLong(1, src.itemRowId());
        try (var rows = query.executeQuery()) {
          return rows.next() ? rows.getInt(1) : 0;
        }
      }
    }
    if (!hasTableColumn(connection, "ItemInfo", "Id")
        || src.itemId() == null
        || src.itemId().isBlank()) {
      return 0;
    }
    try (var query =
        connection.prepareStatement(
            "SELECT MaxPossessionLimit FROM ItemInfo WHERE Id=? ORDER BY row_id LIMIT 1")) {
      query.setString(1, src.itemId());
      try (var rows = query.executeQuery()) {
        return rows.next() ? rows.getInt(1) : 0;
      }
    }
  }

  private static long characterBagTotal(Connection connection, long characterId, String itemId)
      throws SQLException {
    try (var query =
        connection.prepareStatement(
            "SELECT COALESCE(SUM(stack_count),0) FROM character_inventory"
                + " WHERE character_id=? AND item_id=?")) {
      query.setLong(1, characterId);
      query.setString(2, itemId);
      try (var rows = query.executeQuery()) {
        rows.next();
        return rows.getLong(1);
      }
    }
  }

  static DepositSource readDestinationBag(
      Connection connection, long characterId, int toTab, int toSlot) throws SQLException {
    return readBagSlot(connection, characterId, toTab, toSlot);
  }

  static FeatureDb.InvRow creditBag(
      Connection connection,
      long characterId,
      BankItem src,
      long resolvedItemRowId,
      DepositSource destExisting,
      int toTab,
      int toSlot,
      int count)
      throws SQLException {
    boolean srcCustomized =
        hasBankStatus(connection, src.id()) || hasBankExtAttrs(connection, src.id());
    if (destExisting == null) {
      if (count < src.stackCount() && srcCustomized) {
        throw new IllegalArgumentException("Partial withdrawal unsupported for customized item");
      }
      return insertWithdrawnItem(
          connection, characterId, src, resolvedItemRowId, toTab, toSlot, count);
    }
    String expireTime = destExisting.expireTime();
    if (expireTime != null && !expireTime.isBlank()) {
      throw new IllegalArgumentException("Destination bag slot occupied");
    }
    FeatureDb.InvRow destBag = destExisting.bag();
    if (srcCustomized
        || hasEquipmentStatus(connection, destBag.id())
        || !readEquipmentExtAttrs(connection, characterId, destBag.id(), destExisting.itemSerial())
            .isEmpty()) {
      throw new IllegalArgumentException("Destination bag slot occupied");
    }
    int merged =
        validateMergeStack(
            connection,
            MergeItem.from(destExisting),
            MergeItem.from(src, resolvedItemRowId),
            count,
            "Destination bag slot occupied");
    requireAffected(
        EconomyTransaction.change(
            connection,
            "UPDATE character_inventory SET stack_count=? WHERE id=? AND character_id=?",
            merged,
            destBag.id(),
            characterId),
        1);
    return new FeatureDb.InvRow(
        destBag.id(),
        toSlot,
        toTab,
        destBag.itemRowId(),
        destBag.itemId(),
        merged,
        false,
        destBag.optionChoice());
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

  static FeatureDb.InvRow insertWithdrawnItem(
      Connection connection,
      long characterId,
      BankItem src,
      long resolvedItemRowId,
      int toTab,
      int toSlot,
      int count)
      throws SQLException {
    String grade = normalizeGrade(connection, resolvedItemRowId, src.itemId(), src.grade());
    boolean hasSerialCols =
        TradeModels.columnExists(connection, "character_inventory", "item_serial")
            && TradeModels.columnExists(connection, "character_inventory", "slot_key");
    boolean hasIsBound = TradeModels.columnExists(connection, "character_inventory", "is_bound");
    long serial = insertWithdrawnRow(
        connection, characterId, src, resolvedItemRowId, toTab, toSlot, count, grade, hasSerialCols, hasIsBound);
    long insertedId = EconomyTransaction.lastId(connection);
    restoreBankStatusToEquipment(connection, src.id(), insertedId);
    restoreBankExtAttrsToEquipment(connection, src.id(), characterId, insertedId, serial);
    return new FeatureDb.InvRow(
        insertedId,
        toSlot,
        toTab,
        resolvedItemRowId,
        src.itemId(),
        count,
        false,
        src.optionChoice());
  }

  private static long insertWithdrawnRow(
      Connection connection,
      long characterId,
      BankItem src,
      long resolvedItemRowId,
      int toTab,
      int toSlot,
      int count,
      String grade,
      boolean hasSerialCols,
      boolean hasIsBound)
      throws SQLException {
    if (hasSerialCols) {
      long serial = InventorySerialAllocator.nextLowSerial(connection);
      if (hasIsBound) {
        requireAffected(
            EconomyTransaction.change(
                connection,
                "INSERT INTO character_inventory(character_id,slot_key,slot_index,item_serial,"
                    + "item_serial_hi,item_row_id,item_id,tab,stack_count,equipped,enhance_level,"
                    + "grade,durability,option_choice,is_bound) VALUES(?,?,?,?,0,?,?,?,?,0,?,?,?,?,?)",
                characterId, SlotKey.of(toSlot), toSlot, serial, resolvedItemRowId, src.itemId(),
                toTab, count, src.enhanceLevel(), grade, src.durability(), src.optionChoice(),
                src.isBound()),
            1);
      } else {
        requireAffected(
            EconomyTransaction.change(
                connection,
                "INSERT INTO character_inventory(character_id,slot_key,slot_index,item_serial,"
                    + "item_serial_hi,item_row_id,item_id,tab,stack_count,equipped,enhance_level,"
                    + "grade,durability,option_choice) VALUES(?,?,?,?,0,?,?,?,?,0,?,?,?,?)",
                characterId, SlotKey.of(toSlot), toSlot, serial, resolvedItemRowId, src.itemId(),
                toTab, count, src.enhanceLevel(), grade, src.durability(), src.optionChoice()),
            1);
      }
      return serial;
    }
    if (hasIsBound) {
      requireAffected(
          EconomyTransaction.change(
              connection,
              "INSERT INTO character_inventory(character_id,slot_index,item_row_id,item_id,tab,"
                  + "stack_count,equipped,enhance_level,grade,durability,option_choice,is_bound) "
                  + "VALUES(?,?,?,?,?,?,0,?,?,?,?,?)",
              characterId, toSlot, resolvedItemRowId, src.itemId(), toTab, count,
              src.enhanceLevel(), grade, src.durability(), src.optionChoice(), src.isBound()),
          1);
      return 0L;
    }
    requireAffected(
        EconomyTransaction.change(
            connection,
            "INSERT INTO character_inventory(character_id,slot_index,item_row_id,item_id,tab,"
                + "stack_count,equipped,enhance_level,grade,durability,option_choice) "
                + "VALUES(?,?,?,?,?,?,0,?,?,?,?)",
            characterId, toSlot, resolvedItemRowId, src.itemId(), toTab, count,
            src.enhanceLevel(), grade, src.durability(), src.optionChoice()),
        1);
    return 0L;
  }

  record Address(long owner, int category, int page, int slot) {
    BankItem read(Connection connection) throws SQLException {
      return findSlot(connection, owner, category, page, slot);
    }

    void insert(Connection connection, BankItem item, int count) throws SQLException {
      String insert = """
          INSERT INTO p8_bank_item(owner_id,category,page,slot,item_row_id,item_id,stack_count,
            enhance_level,grade,durability,option_choice,is_bound) VALUES(?,?,?,?,?,?,?,?,?,?,?,?)
          """;
      requireAffected(EconomyTransaction.change(connection, insert, owner, category, page, slot,
          item.itemRowId(), item.itemId(), count, item.enhanceLevel(), item.grade(),
          item.durability(), item.optionChoice(), item.isBound()), 1);
    }
  }

  static MoveResult moveToEmptySlot(Connection connection, Address from, Address to,
      BankItem source, int count) throws SQLException {
    if (count == source.stackCount()) {
      int moved = EconomyTransaction.change(connection,
          "UPDATE p8_bank_item SET owner_id=?,category=?,page=?,slot=? WHERE id=?",
          to.owner(), to.category(), to.page(), to.slot(), source.id());
      requireAffected(moved, 1);
      return new MoveResult(source, null, null, to.read(connection));
    }
    if (hasBankStatus(connection, source.id()) || hasBankExtAttrs(connection, source.id())) {
      throw new IllegalArgumentException("Partial move unsupported for customized item");
    }
    int left = EconomyTransaction.change(connection,
        "UPDATE p8_bank_item SET stack_count=? WHERE id=?", source.stackCount() - count, source.id());
    requireAffected(left, 1);
    to.insert(connection, source, count);
    return new MoveResult(source, from.read(connection), null, to.read(connection));
  }

  static MoveResult swapBankSlots(Connection connection, Address from, Address to,
      BankItem source, BankItem target, int count) throws SQLException {
    if (count != source.stackCount()) {
      throw new IllegalArgumentException("Partial swap unsupported");
    }
    List<StatusRow> sourceStatus = readBankStatus(connection, source.id());
    List<StatusRow> targetStatus = readBankStatus(connection, target.id());
    List<ExtAttrRow> sourceExtAttrs = readBankExtAttrs(connection, source.id());
    List<ExtAttrRow> targetExtAttrs = readBankExtAttrs(connection, target.id());
    LockRow sourceLock = readBankItemLock(connection, source.id());
    LockRow targetLock = readBankItemLock(connection, target.id());
    // Slots are unique and must stay in range, so swap both snapshots inside this transaction.
    int cleared = EconomyTransaction.change(connection,
        "DELETE FROM p8_bank_item WHERE id IN (?,?)", source.id(), target.id());
    requireAffected(cleared, 2);
    deleteBankItemLockIfPresent(connection, source.id(), sourceLock);
    deleteBankItemLockIfPresent(connection, target.id(), targetLock);
    to.insert(connection, source, count);
    from.insert(connection, target, target.stackCount());
    BankItem fromAfter = from.read(connection);
    BankItem toAfter = to.read(connection);
    writeBankStatus(connection, toAfter.id(), sourceStatus);
    writeBankStatus(connection, fromAfter.id(), targetStatus);
    writeBankExtAttrs(connection, toAfter.id(), sourceExtAttrs);
    writeBankExtAttrs(connection, fromAfter.id(), targetExtAttrs);
    writeBankItemLock(connection, toAfter.id(), to.owner(), to.category(), sourceLock);
    writeBankItemLock(connection, fromAfter.id(), from.owner(), from.category(), targetLock);
    return new MoveResult(source, fromAfter, target, toAfter);
  }

  static boolean isBankItemLocked(Connection connection, long bankItemId) throws SQLException {
    return isBankItemLocked(connection, bankItemId, System.currentTimeMillis());
  }

  static boolean isBankItemLocked(Connection connection, long bankItemId, long nowMillis)
      throws SQLException {
    LockRow lock = readBankItemLock(connection, bankItemId);
    return lock != null && lock.unlockAtMs() > nowMillis;
  }

  private static LockRow readBankItemLock(Connection connection, long bankItemId)
      throws SQLException {
    if (bankItemId <= 0L || !TradeModels.tableExists(connection, "p12_bank_item_lock")) {
      return null;
    }
    String sql =
        "SELECT owner_id, category, unlock_at_ms FROM p12_bank_item_lock WHERE bank_item_id=? LIMIT 1";
    try (var query = connection.prepareStatement(sql)) {
      query.setLong(1, bankItemId);
      try (var rows = query.executeQuery()) {
        if (!rows.next()) {
          return null;
        }
        return new LockRow(rows.getLong(1), rows.getInt(2), rows.getLong(3));
      }
    }
  }

  private static void deleteBankItemLockIfPresent(
      Connection connection, long bankItemId, LockRow lock) throws SQLException {
    if (lock == null) {
      return;
    }
    EconomyTransaction.change(
        connection, "DELETE FROM p12_bank_item_lock WHERE bank_item_id=?", bankItemId);
  }

  private static void writeBankItemLock(
      Connection connection, long bankItemId, long ownerId, int category, LockRow lock)
      throws SQLException {
    if (lock == null) {
      return;
    }
    requireAffected(
        EconomyTransaction.change(
            connection,
            "INSERT OR REPLACE INTO p12_bank_item_lock(bank_item_id,owner_id,category,unlock_at_ms) "
                + "VALUES(?,?,?,?)",
            bankItemId,
            ownerId,
            category,
            lock.unlockAtMs()),
        1);
  }

  private static boolean hasEquipmentStatus(Connection connection, long instanceId)
      throws SQLException {
    if (!TradeModels.tableExists(connection, "equipment_instance_status")) {
      return false;
    }
    try (var query = connection.prepareStatement(
        "SELECT 1 FROM equipment_instance_status WHERE instance_id=? LIMIT 1")) {
      query.setLong(1, instanceId);
      try (var rows = query.executeQuery()) {
        return rows.next();
      }
    }
  }

  private static boolean hasBankStatus(Connection connection, long bankItemId) throws SQLException {
    try (var query = connection.prepareStatement(
        "SELECT 1 FROM p8_bank_item_status WHERE bank_item_id=? LIMIT 1")) {
      query.setLong(1, bankItemId);
      try (var rows = query.executeQuery()) {
        return rows.next();
      }
    }
  }

  private static void copyEquipmentStatusToBank(
      Connection connection, long instanceId, long bankItemId) throws SQLException {
    EconomyTransaction.change(
        connection,
        "INSERT INTO p8_bank_item_status(bank_item_id,kind,status_key,value,source) "
            + "SELECT ?,kind,status_key,value,source FROM equipment_instance_status WHERE instance_id=?",
        bankItemId,
        instanceId);
  }

  private static void restoreBankStatusToEquipment(
      Connection connection, long bankItemId, long instanceId) throws SQLException {
    if (!TradeModels.tableExists(connection, "equipment_instance_status")) {
      return;
    }
    EconomyTransaction.change(
        connection,
        "INSERT INTO equipment_instance_status(instance_id,kind,status_key,value,source) "
            + "SELECT ?,kind,status_key,value,source FROM p8_bank_item_status WHERE bank_item_id=?",
        instanceId,
        bankItemId);
  }

  private static List<StatusRow> readBankStatus(Connection connection, long bankItemId)
      throws SQLException {
    var out = new ArrayList<StatusRow>();
    try (var query = connection.prepareStatement(
        "SELECT kind,status_key,value,source FROM p8_bank_item_status WHERE bank_item_id=?")) {
      query.setLong(1, bankItemId);
      try (var rows = query.executeQuery()) {
        while (rows.next()) {
          out.add(new StatusRow(
              rows.getString(1), rows.getString(2), rows.getDouble(3), rows.getString(4)));
        }
      }
    }
    return out;
  }

  private static void writeBankStatus(
      Connection connection, long bankItemId, List<StatusRow> rows) throws SQLException {
    if (rows.isEmpty()) {
      return;
    }
    String sql =
        "INSERT INTO p8_bank_item_status(bank_item_id,kind,status_key,value,source) VALUES(?,?,?,?,?)";
    try (var insert = connection.prepareStatement(sql)) {
      for (StatusRow row : rows) {
        insert.setLong(1, bankItemId);
        insert.setString(2, row.kind());
        insert.setString(3, row.key());
        insert.setDouble(4, row.value());
        insert.setString(5, row.source());
        insert.addBatch();
      }
      insert.executeBatch();
    }
  }

  static void requireAffected(int actual, int expected) throws SQLException {
    if (actual != expected) {
      throw new SQLException("Bank item move did not store every row");
    }
  }

  private static long readInventoryItemSerial(
      Connection connection, long characterId, long instanceId) throws SQLException {
    if (!hasTableColumn(connection, "character_inventory", "item_serial")) {
      return 0L;
    }
    try (var query = connection.prepareStatement(
        "SELECT COALESCE(item_serial,0) FROM character_inventory WHERE id=? AND character_id=?")) {
      query.setLong(1, instanceId);
      query.setLong(2, characterId);
      try (var rows = query.executeQuery()) {
        return rows.next() ? rows.getLong(1) : 0L;
      }
    }
  }

  private static boolean hasTableColumn(Connection connection, String table, String column)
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
