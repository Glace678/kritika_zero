// 【模块职责】在背包和银行之间移动、拆分、合并原有物品行。
// 【上游入口与下游输出】BankService 验证账户和容量后，传入同一 SQLite 事务连接。
// 【线程模型与不变量】不创建独立事务；保留强化、品质和耐久，禁止覆盖既有保底进度。
// 【安全修改指南（供人类与轻量 AI 阅读）】改动 SQL 时对照存入、部分取出、交换、满栈与事务回滚。
package org.jfzr.economy;

import java.sql.Connection;
import java.sql.SQLException;
import java.util.List;
import java.util.Objects;
import java.util.Set;
import org.jfzr.data.dao.InventorySerialAllocator;
import org.jfzr.data.dao.RewardInventory;
import org.jfzr.economy.BankItemAttributes.ExtAttrRow;
import org.jfzr.economy.BankItemSources.DepositSource;
import org.jfzr.economy.BankItemSources.MergeItem;
import org.jfzr.economy.BankLedgerRows.StatusRow;
import org.jfzr.economy.BankService.BankItem;
import org.jfzr.economy.BankService.MoveResult;
import org.jfzr.economy.zenith.StockIdentity;
import org.jfzr.feature.FeatureDb;
import org.jfzr.util.SlotKey;
import static org.jfzr.economy.BankItemAttributes.deleteEquipmentExtAttrs;
import static org.jfzr.economy.BankItemAttributes.hasBankExtAttrs;
import static org.jfzr.economy.BankItemAttributes.readBankExtAttrs;
import static org.jfzr.economy.BankItemAttributes.readEquipmentExtAttrs;
import static org.jfzr.economy.BankItemAttributes.restoreBankExtAttrsToEquipment;
import static org.jfzr.economy.BankItemAttributes.writeBankExtAttrs;
import static org.jfzr.economy.BankItemSources.hasTableColumn;
import static org.jfzr.economy.BankItemSources.normalizeGrade;
import static org.jfzr.economy.BankItemSources.validateMergeStack;
import static org.jfzr.economy.BankLedgerRows.copyEquipmentStatusToBank;
import static org.jfzr.economy.BankLedgerRows.findSlot;
import static org.jfzr.economy.BankLedgerRows.hasBankStatus;
import static org.jfzr.economy.BankLedgerRows.hasEquipmentStatus;
import static org.jfzr.economy.BankLedgerRows.readBankStatus;
import static org.jfzr.economy.BankLedgerRows.restoreBankStatusToEquipment;
import static org.jfzr.economy.BankLedgerRows.writeBankStatus;

final class BankItemTransfers {
  private BankItemTransfers() {}

  static BankItem depositIntoSlot(
      Connection connection,
      long characterId,
      long owner,
      int toCategory,
      int toPage,
      int toSlot,
      int count,
      BankItem existing,
      DepositSource deposit,
      Set<String> attributeTables)
      throws SQLException {
    FeatureDb.InvRow bagBefore = deposit.bag();
    int enh = deposit.enhancement();
    boolean hasStatus = hasEquipmentStatus(connection, bagBefore.id());
    List<ExtAttrRow> extAttrs =
        readEquipmentExtAttrs(connection, attributeTables, characterId, bagBefore.id(), deposit.itemSerial());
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
      Connection connection, long characterId, int count, DepositSource deposit, Set<String> attributeTables)
      throws SQLException {
    FeatureDb.InvRow bagBefore = deposit.bag();
    FeatureDb.InvRow bagAfter = null;
    if (count == bagBefore.count()) {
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
      deleteEquipmentExtAttrs(connection, attributeTables, characterId, bagBefore.id(), deposit.itemSerial());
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
        || !readEquipmentExtAttrs(connection, BankItemAttributes.availableTables(connection),
            characterId, destBag.id(), destExisting.itemSerial())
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
    writeBankExtAttrs(connection, toAfter.id(), sourceExtAttrs);
    writeBankExtAttrs(connection, fromAfter.id(), targetExtAttrs);
    return new MoveResult(source, fromAfter, target, toAfter);
  }

  static void requireAffected(int actual, int expected) throws SQLException {
    if (actual != expected) {
      throw new SQLException("Bank item move did not store every row");
    }
  }
}
