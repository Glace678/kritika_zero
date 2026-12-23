// 【模块职责】在背包和银行之间移动、拆分、合并原有物品行。
// 【上游入口与下游输出】BankService 验证账户和容量后，传入同一 SQLite 事务连接。
// 【线程模型与不变量】不创建独立事务；保留强化、品质和耐久，禁止覆盖既有保底进度。
// 【安全修改指南（供人类与轻量 AI 阅读）】改动 SQL 时对照存入、部分取出、交换、满栈与事务回滚。
package org.jfzr.economy;

import java.sql.Connection;
import java.sql.SQLException;
import java.util.List;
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
      FeatureDb.InvRow bag, int enhancement, String grade, double durability) {}

  static DepositSource readDepositSource(
      Connection connection, long characterId, int fromTab, int fromSlot) throws SQLException {
    try (var findCharacterInventory =
        connection.prepareStatement(
            "SELECT id,slot_index,tab,item_row_id,item_id,stack_count,equipped,COALESCE(option_choice,''),"
                + "COALESCE(enhance_level,0),COALESCE(grade,''),COALESCE(durability,0) "
                + "FROM character_inventory WHERE character_id=? AND equipped=0 "
                + "AND tab=? AND slot_index=?")) {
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
        return new DepositSource(bagBefore, rows.getInt(9), rows.getString(10), rows.getDouble(11));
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
      return findSlot(connection, owner, toCategory, toPage, toSlot);
    } else if (existing.itemId().equals(bagBefore.itemId())
        && existing.enhanceLevel() == 0
        && enh == 0) {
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
    } else if (destExisting.itemId().equals(src.itemId()) && src.enhanceLevel() == 0) {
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
        return new FeatureDb.InvRow(
            currentRows.getLong(1),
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

  static MoveResult moveToEmptySlot(
      Connection connection,
      BankItem src,
      int count,
      long fromOwner,
      int fromCat,
      int fromPage,
      int fromSlot,
      long toOwner,
      int toCat,
      int toPage,
      int toSlot)
      throws SQLException {
    if (count == src.stackCount()) {
      EconomyTransaction.change(
          connection,
          "UPDATE p8_bank_item SET owner_id=?,category=?,page=?,slot=? WHERE id=?",
          toOwner,
          toCat,
          toPage,
          toSlot,
          src.id());
      return new MoveResult(src, null, null, findSlot(connection, toOwner, toCat, toPage, toSlot));
    }
    EconomyTransaction.change(
        connection,
        "UPDATE p8_bank_item SET stack_count=? WHERE id=?",
        src.stackCount() - count,
        src.id());
    EconomyTransaction.change(
        connection,
        "INSERT INTO p8_bank_item(owner_id,category,page,slot,item_row_id,item_id,stack_count,enhance_level,grade,durability,option_choice) "
            + "VALUES(?,?,?,?,?,?,?,?,?,?,?)",
        toOwner,
        toCat,
        toPage,
        toSlot,
        src.itemRowId(),
        src.itemId(),
        count,
        src.enhanceLevel(),
        src.grade(),
        src.durability(),
        src.optionChoice());
    return new MoveResult(
        src,
        findSlot(connection, fromOwner, fromCat, fromPage, fromSlot),
        null,
        findSlot(connection, toOwner, toCat, toPage, toSlot));
  }

  static MoveResult swapBankSlots(
      Connection connection,
      BankItem src,
      BankItem dst,
      int count,
      long fromOwner,
      int fromCat,
      int fromPage,
      int fromSlot,
      long toOwner,
      int toCat,
      int toPage,
      int toSlot)
      throws SQLException {
    // Swap full slots cleanly via temporary slot=-1 (impossible due to CHECK, so
    // delete+reinsert inside transaction)
    if (count != src.stackCount()) {
      throw new IllegalArgumentException("Partial swap unsupported");
    }

    EconomyTransaction.change(
        connection, "DELETE FROM p8_bank_item WHERE id IN (?,?)", src.id(), dst.id());
    EconomyTransaction.change(
        connection,
        "INSERT INTO p8_bank_item(owner_id,category,page,slot,item_row_id,item_id,stack_count,enhance_level,grade,durability,option_choice) VALUES(?,?,?,?,?,?,?,?,?,?,?)",
        toOwner,
        toCat,
        toPage,
        toSlot,
        src.itemRowId(),
        src.itemId(),
        src.stackCount(),
        src.enhanceLevel(),
        src.grade(),
        src.durability(),
        src.optionChoice());
    EconomyTransaction.change(
        connection,
        "INSERT INTO p8_bank_item(owner_id,category,page,slot,item_row_id,item_id,stack_count,enhance_level,grade,durability,option_choice) VALUES(?,?,?,?,?,?,?,?,?,?,?)",
        fromOwner,
        fromCat,
        fromPage,
        fromSlot,
        dst.itemRowId(),
        dst.itemId(),
        dst.stackCount(),
        dst.enhanceLevel(),
        dst.grade(),
        dst.durability(),
        dst.optionChoice());
    return new MoveResult(
        src,
        findSlot(connection, fromOwner, fromCat, fromPage, fromSlot),
        dst,
        findSlot(connection, toOwner, toCat, toPage, toSlot));
  }
}
