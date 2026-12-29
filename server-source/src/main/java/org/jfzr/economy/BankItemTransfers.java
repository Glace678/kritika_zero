// 【模块职责】在背包和银行之间移动、拆分、合并原有物品行。
// 【上游入口与下游输出】BankService 验证账户和容量后，传入同一 SQLite 事务连接。
// 【线程模型与不变量】不创建独立事务；保留强化、品质和耐久，禁止覆盖既有保底进度。
// 【安全修改指南（供人类与轻量 AI 阅读）】改动 SQL 时对照存入、部分取出、交换、满栈与事务回滚。
package org.jfzr.economy;

import java.sql.Connection;
import java.sql.SQLException;
import java.util.List;
import java.util.Objects;
import org.jfzr.economy.BankService.BankItem;
import org.jfzr.economy.BankService.MoveResult;
import org.jfzr.economy.zenith.StockIdentity;
import org.jfzr.feature.FeatureDb;
import org.jfzr.util.SlotKey;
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
    DepositSource source = readBagSlot(connection, characterId, fromTab, fromSlot);
    if (source == null) {
      throw new IllegalArgumentException("Bag item not found");
    }
    return source;
  }

  private static DepositSource readBagSlot(
      Connection connection, long characterId, int tab, int slot) throws SQLException {
    try (var findCharacterInventory =
        connection.prepareStatement(
            "SELECT id,slot_index,tab,item_row_id,item_id,stack_count,equipped,COALESCE(option_choice,''),"
                + "COALESCE(enhance_level,0),COALESCE(grade,''),COALESCE(durability,0) "
                + "FROM character_inventory WHERE character_id=? AND equipped=0 "
                + "AND tab=? AND slot_index=?")) {
      findCharacterInventory.setLong(1, characterId);
      findCharacterInventory.setInt(2, tab);
      findCharacterInventory.setInt(3, slot);
      try (var rows = findCharacterInventory.executeQuery()) {
        if (!rows.next()) {
          return null;
        }
        FeatureDb.InvRow bag =
            new FeatureDb.InvRow(
                rows.getLong(1),
                rows.getInt(2),
                rows.getInt(3),
                rows.getLong(4),
                rows.getString(5),
                rows.getInt(6),
                false,
                rows.getString(8));
        return new DepositSource(bag, rows.getInt(9), rows.getString(10), rows.getDouble(11));
      }
    }
  }

  private static int maxStackCount(Connection connection, long itemRowId) throws SQLException {
    if (!StockIdentity.table(connection, "ItemInfo")) {
      return 1;
    }
    try (var query = connection.prepareStatement("SELECT MaxStackCount FROM ItemInfo WHERE row_id=?")) {
      query.setLong(1, itemRowId);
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
      String optionChoice) {
    static MergeItem from(BankItem item) {
      return new MergeItem(
          item.itemRowId(),
          item.itemId(),
          item.stackCount(),
          item.enhanceLevel(),
          item.grade(),
          item.durability(),
          item.optionChoice());
    }

    static MergeItem from(DepositSource source) {
      FeatureDb.InvRow bag = source.bag();
      return new MergeItem(
          bag.itemRowId(),
          bag.itemId(),
          bag.count(),
          source.enhancement(),
          source.grade(),
          source.durability(),
          bag.optionChoice());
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
            && Objects.equals(existing.optionChoice(), incoming.optionChoice());
    if (!sameAttributes) {
      throw new IllegalArgumentException(occupiedMessage);
    }
    int maxStack = maxStackCount(connection, existing.itemRowId());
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
      long owner,
      int toCategory,
      int toPage,
      int toSlot,
      int count,
      BankItem existing,
      DepositSource deposit)
      throws SQLException {
    FeatureDb.InvRow bagBefore = deposit.bag();
    if (existing == null) {
      requireAffected(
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
              bagBefore.optionChoice()),
          1);
      return findSlot(connection, owner, toCategory, toPage, toSlot);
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
      requireAffected(
          EconomyTransaction.change(
              connection,
              "DELETE FROM character_inventory WHERE id=? AND character_id=?",
              bagBefore.id(),
              characterId),
          1);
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

  static DepositSource readDestinationBag(
      Connection connection, long characterId, int toTab, int toSlot) throws SQLException {
    return readBagSlot(connection, characterId, toTab, toSlot);
  }

  static FeatureDb.InvRow creditBag(
      Connection connection,
      long characterId,
      BankItem src,
      DepositSource destExisting,
      int toTab,
      int toSlot,
      int count)
      throws SQLException {
    if (destExisting == null) {
      return insertWithdrawnItem(connection, characterId, src, toTab, toSlot, count);
    }
    FeatureDb.InvRow destBag = destExisting.bag();
    int merged =
        validateMergeStack(
            connection,
            MergeItem.from(destExisting),
            MergeItem.from(src),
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
      Connection connection, long characterId, BankItem src, int toTab, int toSlot, int count)
      throws SQLException {
    long serial = nextSerial(connection);
    requireAffected(
        EconomyTransaction.change(
            connection,
            "INSERT INTO character_inventory(character_id,slot_key,slot_index,item_serial,"
                + "item_serial_hi,item_row_id,item_id,tab,stack_count,equipped,enhance_level,"
                + "grade,durability,option_choice) VALUES(?,?,?,?,0,?,?,?,?,0,?,?,?,?)",
            characterId,
            SlotKey.of(toSlot),
            toSlot,
            serial,
            src.itemRowId(),
            src.itemId(),
            toTab,
            count,
            src.enhanceLevel(),
            src.grade(),
            src.durability(),
            src.optionChoice()),
        1);
    long insertedId = EconomyTransaction.lastId(connection);
    return new FeatureDb.InvRow(
        insertedId,
        toSlot,
        toTab,
        src.itemRowId(),
        src.itemId(),
        count,
        false,
        src.optionChoice());
  }

  private static long nextSerial(Connection connection) throws SQLException {
    try (var statement = connection.createStatement();
        var rows =
            statement.executeQuery(
                "SELECT COALESCE(MAX(item_serial), 100000) + 1 FROM character_inventory")) {
      return rows.next() ? rows.getLong(1) : 100001L;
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
    // Slots are unique and must stay in range, so swap both snapshots inside this transaction.
    int cleared = EconomyTransaction.change(connection,
        "DELETE FROM p8_bank_item WHERE id IN (?,?)", source.id(), target.id());
    requireAffected(cleared, 2);
    to.insert(connection, source, count);
    from.insert(connection, target, target.stackCount());
    return new MoveResult(source, from.read(connection), target, to.read(connection));
  }

  static void requireAffected(int actual, int expected) throws SQLException {
    if (actual != expected) {
      throw new SQLException("Bank item move did not store every row");
    }
  }
}
