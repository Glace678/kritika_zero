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
import org.jfzr.economy.BankService.BankItem;
import org.jfzr.economy.BankService.MoveResult;
import org.jfzr.economy.zenith.StockIdentity;
import org.jfzr.feature.FeatureDb;
import static org.jfzr.economy.BankLedgerRows.findSlot;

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
      int enhancement,
      String grade,
      double durability,
      String expireTime,
      String bindType,
      String inventoryTab) {}

  private record StatusRow(String kind, String key, double value, String source) {}

  static DepositSource readDepositSource(
      Connection connection, long characterId, int fromTab, int fromSlot) throws SQLException {
    String sql =
        "SELECT v.id,v.slot_index,v.tab,v.item_row_id,v.item_id,v.stack_count,v.equipped,"
            + "COALESCE(v.option_choice,''),COALESCE(v.enhance_level,0),COALESCE(v.grade,''),"
            + "COALESCE(v.durability,0),v.expire_time,i.BindType,i.InventoryTab "
            + "FROM character_inventory v "
            + "JOIN ItemInfo i ON i.row_id=v.item_row_id AND i.Id=v.item_id "
            + "WHERE v.character_id=? AND v.equipped=0 AND v.tab=? AND v.slot_index=?";
    try (var findCharacterInventory = connection.prepareStatement(sql)) {
      findCharacterInventory.setLong(1, characterId);
      findCharacterInventory.setInt(2, fromTab);
      findCharacterInventory.setInt(3, fromSlot);
      try (var rows = findCharacterInventory.executeQuery()) {
        if (!rows.next()) {
          throw new IllegalArgumentException("Bag item not found");
        }
        FeatureDb.InvRow bagBefore =
            new FeatureDb.InvRow(
                rows.getLong(1),
                rows.getInt(2),
                rows.getInt(3),
                rows.getLong(4),
                rows.getString(5),
                rows.getInt(6),
                false,
                rows.getString(8));
        return new DepositSource(
            bagBefore,
            rows.getInt(9),
            rows.getString(10),
            rows.getDouble(11),
            rows.getString(12),
            rows.getString(13),
            rows.getString(14));
      }
    }
  }

  static void requireBankableItem(int toCategory, DepositSource deposit) {
    String expireTime = deposit.expireTime();
    if (expireTime != null && !expireTime.isBlank()) {
      throw new IllegalArgumentException("Timed items cannot be stored in bank");
    }
    String rawTab = deposit.inventoryTab();
    String tab = rawTab == null ? "" : rawTab.trim().toUpperCase(Locale.ROOT);
    if ("QUEST_TAB".equals(tab) || "PENDING".equals(tab)) {
      throw new IllegalArgumentException("Quest or pending items cannot be stored in bank");
    }
    if (toCategory >= 1 && !TradeModels.isTradable(deposit.bindType(), rawTab)) {
      throw new IllegalArgumentException("Bound or non-tradable item cannot enter shared bank");
    }
  }

  static void requireSharedBankable(Connection connection, BankItem item) throws SQLException {
    String sql = "SELECT BindType,InventoryTab FROM ItemInfo WHERE row_id=? AND Id=? LIMIT 1";
    try (var query = connection.prepareStatement(sql)) {
      query.setLong(1, item.itemRowId());
      query.setString(2, item.itemId());
      try (var rows = query.executeQuery()) {
        if (!rows.next() || !TradeModels.isTradable(rows.getString(1), rows.getString(2))) {
          throw new IllegalArgumentException("Bound or non-tradable item cannot enter shared bank");
        }
      }
    }
  }

  static BankItem depositIntoSlot(
      Connection connection,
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
    if (existing == null) {
      EconomyTransaction.change(
          connection,
          "INSERT INTO p8_bank_item(owner_id,category,page,slot,item_row_id,item_id,stack_count,enhance_level,grade,durability,option_choice) "
              + "VALUES(?,?,?,?,?,?,?,?,?,?,?)",
          owner,
          toCategory,
          toPage,
          toSlot,
          bagBefore.itemRowId(),
          bagBefore.itemId(),
          count,
          enh,
          deposit.grade(),
          deposit.durability(),
          bagBefore.optionChoice());
      BankItem stored = findSlot(connection, owner, toCategory, toPage, toSlot);
      if (hasStatus) {
        copyEquipmentStatusToBank(connection, bagBefore.id(), stored.id());
      }
      return stored;
    } else if (existing.itemId().equals(bagBefore.itemId())
        && existing.enhanceLevel() == 0
        && enh == 0
        && !hasStatus
        && !hasBankStatus(connection, existing.id())) {
      int merged = Math.addExact(existing.stackCount(), count);
      EconomyTransaction.change(
          connection, "UPDATE p8_bank_item SET stack_count=? WHERE id=?", merged, existing.id());
      return findSlot(connection, owner, toCategory, toPage, toSlot);
    } else {
      throw new IllegalArgumentException("Destination bank slot occupied");
    }
  }

  static FeatureDb.InvRow debitBag(
      Connection connection, long characterId, int count, FeatureDb.InvRow bagBefore)
      throws SQLException {
    FeatureDb.InvRow bagAfter = null;
    if (count == bagBefore.count()) {
      EconomyTransaction.change(
          connection,
          "DELETE FROM character_inventory WHERE id=? AND character_id=?",
          bagBefore.id(),
          characterId);
      if (TradeModels.tableExists(connection, "equipment_instance_status")) {
        EconomyTransaction.change(
            connection,
            "DELETE FROM equipment_instance_status WHERE instance_id=?",
            bagBefore.id());
      }
    } else {
      int left = bagBefore.count() - count;
      EconomyTransaction.change(
          connection,
          "UPDATE character_inventory SET stack_count=? WHERE id=? AND character_id=?",
          left,
          bagBefore.id(),
          characterId);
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

  static FeatureDb.InvRow readDestinationBag(
      Connection connection, long characterId, int toTab, int toSlot) throws SQLException {
    // Check destination bag slot
    FeatureDb.InvRow destExisting = null;
    try (var findCharacterInventory =
        connection.prepareStatement(
            "SELECT id,slot_index,tab,item_row_id,item_id,stack_count,equipped,COALESCE(option_choice,'') "
                + "FROM character_inventory WHERE character_id=? AND equipped=0 "
                + "AND tab=? AND slot_index=?")) {
      findCharacterInventory.setLong(1, characterId);
      findCharacterInventory.setInt(2, toTab);
      findCharacterInventory.setInt(3, toSlot);
      try (var rows = findCharacterInventory.executeQuery()) {
        if (rows.next()) {
          destExisting =
              new FeatureDb.InvRow(
                  rows.getLong(1),
                  rows.getInt(2),
                  rows.getInt(3),
                  rows.getLong(4),
                  rows.getString(5),
                  rows.getInt(6),
                  false,
                  rows.getString(8));
        }
      }
    }
    return destExisting;
  }

  static FeatureDb.InvRow creditBag(
      Connection connection,
      long characterId,
      BankItem src,
      FeatureDb.InvRow destExisting,
      int toTab,
      int toSlot,
      int count)
      throws SQLException {
    if (destExisting == null) {
      return insertWithdrawnItem(connection, characterId, src, toTab, toSlot, count);
    } else if (destExisting.itemId().equals(src.itemId())
        && src.enhanceLevel() == 0
        && !hasBankStatus(connection, src.id())
        && !hasEquipmentStatus(connection, destExisting.id())) {
      int merged = Math.addExact(destExisting.count(), count);
      EconomyTransaction.change(
          connection,
          "UPDATE character_inventory SET stack_count=? WHERE id=? AND character_id=?",
          merged,
          destExisting.id(),
          characterId);
      return new FeatureDb.InvRow(
          destExisting.id(),
          toSlot,
          toTab,
          destExisting.itemRowId(),
          destExisting.itemId(),
          merged,
          false,
          destExisting.optionChoice());
    } else {
      throw new IllegalArgumentException("Destination bag slot occupied");
    }
  }

  static FeatureDb.InvRow insertWithdrawnItem(
      Connection connection, long characterId, BankItem src, int toTab, int toSlot, int count)
      throws SQLException {
    EconomyTransaction.change(
        connection,
        "INSERT INTO character_inventory(character_id,item_row_id,item_id,tab,slot_index,stack_count,equipped,enhance_level,grade,durability,option_choice) "
            + "VALUES(?,?,?,?,?,?,0,?,?,?,?)",
        characterId,
        src.itemRowId(),
        src.itemId(),
        toTab,
        toSlot,
        count,
        src.enhanceLevel(),
        src.grade(),
        src.durability(),
        src.optionChoice());
    try (var currentFindCharacterInventory =
        connection.prepareStatement(
            "SELECT id FROM character_inventory WHERE character_id=? AND equipped=0 AND tab=? AND slot_index=?")) {
      currentFindCharacterInventory.setLong(1, characterId);
      currentFindCharacterInventory.setInt(2, toTab);
      currentFindCharacterInventory.setInt(3, toSlot);
      try (var currentRows = currentFindCharacterInventory.executeQuery()) {
        currentRows.next();
        long newInstanceId = currentRows.getLong(1);
        restoreBankStatusToEquipment(connection, src.id(), newInstanceId);
        return new FeatureDb.InvRow(
            newInstanceId,
            toSlot,
            toTab,
            src.itemRowId(),
            src.itemId(),
            count,
            false,
            src.optionChoice());
      }
    }
  }

  record Address(long owner, int category, int page, int slot) {
    BankItem read(Connection connection) throws SQLException {
      return findSlot(connection, owner, category, page, slot);
    }

    void insert(Connection connection, BankItem item, int count) throws SQLException {
      String insert = """
          INSERT INTO p8_bank_item(owner_id,category,page,slot,item_row_id,item_id,stack_count,
            enhance_level,grade,durability,option_choice) VALUES(?,?,?,?,?,?,?,?,?,?,?)
          """;
      requireAffected(EconomyTransaction.change(connection, insert, owner, category, page, slot,
          item.itemRowId(), item.itemId(), count, item.enhanceLevel(), item.grade(),
          item.durability(), item.optionChoice()), 1);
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
    // Slots are unique and must stay in range, so swap both snapshots inside this transaction.
    int cleared = EconomyTransaction.change(connection,
        "DELETE FROM p8_bank_item WHERE id IN (?,?)", source.id(), target.id());
    requireAffected(cleared, 2);
    to.insert(connection, source, count);
    from.insert(connection, target, target.stackCount());
    BankItem fromAfter = from.read(connection);
    BankItem toAfter = to.read(connection);
    writeBankStatus(connection, toAfter.id(), sourceStatus);
    writeBankStatus(connection, fromAfter.id(), targetStatus);
    return new MoveResult(source, fromAfter, target, toAfter);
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

  private static void requireAffected(int actual, int expected) throws SQLException {
    if (actual != expected) {
      throw new SQLException("Bank item move did not store every row");
    }
  }
}
