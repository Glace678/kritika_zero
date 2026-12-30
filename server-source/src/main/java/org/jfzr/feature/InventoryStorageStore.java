// 【模块职责】管理保存箱容量、物品归属、领取与写入。
// 【上游入口与下游输出】同一原版业务接口读取原有 SQLite 表；不改变表结构、返回码或客户端协议。
// 【线程模型与不变量】沿用每次调用的数据库连接和事务边界，不能越过角色与账号归属。
// 【安全修改指南（供人类与轻量 AI 阅读）】改结算或查询同时检查成功、拒绝和回滚路径，不使用真实存档。
package org.jfzr.feature;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.List;

final class InventoryStorageStore {
  static int storageStoredCount(FeatureDb owner, long characterId) {
    String sql = "SELECT count(*) FROM character_cash_storage WHERE character_id=? AND status='STORED'";
    try (var connection = owner.db.open(); var query = connection.prepareStatement(sql)) {
      query.setLong(1, characterId);
      try (var rows = query.executeQuery()) {
        rows.next();
        return rows.getInt(1);
      }
    } catch (SQLException failure) {
      throw new IllegalStateException("Cannot count stored items", failure);
    }
  }

  private static final String COLUMNS = "SELECT id,item_row_id,item_id,status,purchased_at,tab,slot_index,stack_count"
      + " FROM character_cash_storage WHERE character_id=?";
  private static final String ORDER = " ORDER BY tab,slot_index,id";
  static final String STORED_IN_ORDER = COLUMNS + " AND status='STORED'" + ORDER;

  static List<FeatureDb.StorageRow> storage(FeatureDb owner, long characterId, boolean storedOnly) {
    String sql = storedOnly ? STORED_IN_ORDER : COLUMNS + ORDER;
    var entries = new ArrayList<FeatureDb.StorageRow>();
    try (Connection connection = owner.db.open(); var query = connection.prepareStatement(sql)) {
      query.setLong(1, characterId);
      try (var rows = query.executeQuery()) {
        while (rows.next()) {
          entries.add(readStorageRow(rows));
        }
      }
      return entries;
    } catch (SQLException failure) {
      throw new IllegalStateException("Cannot read character storage", failure);
    }
  }

  static StoragePage page(FeatureDb owner, long characterId, StorageTab tab, long first, int limit) {
    try (var connection = owner.db.open(); var query = connection.prepareStatement(STORED_IN_ORDER)) {
      query.setLong(1, characterId);
      try (var rows = query.executeQuery()) {
        return readPage(rows, tab, first, limit);
      }
    } catch (SQLException failure) {
      throw new IllegalStateException("Cannot read storage page", failure);
    }
  }

  private static StoragePage readPage(ResultSet rows, StorageTab tab, long first, int limit)
      throws SQLException {
    var entries = new ArrayList<FeatureDb.StorageRow>();
    int total = 0;
    while (rows.next()) {
      if (StorageTab.stored(rows.getString(6)) != tab) {
        continue;
      }
      if (total >= first && entries.size() < limit) {
        entries.add(readStorageRow(rows));
      }
      total++;
    }
    return new StoragePage(total, List.copyOf(entries));
  }

  record StoragePage(int total, List<FeatureDb.StorageRow> entries) {}

  private static FeatureDb.StorageRow readStorageRow(ResultSet rows) throws SQLException {
    return new FeatureDb.StorageRow(rows.getLong(1), rows.getLong(2), rows.getString(3), rows.getString(4),
        rows.getString(5), rows.getString(6), rows.getInt(7), rows.getInt(8));
  }

  static long addStorage(FeatureDb owner, long characterId, long itemRow, String item, String product) {
    return addStorage(owner, characterId, itemRow, item, product, "PURCHASE", 1);
  }

  static long addStorage(FeatureDb owner, long characterId, long itemRow, String item, String product,
      String storedTab, int stack) {
    String label = StorageTab.writeLabel(storedTab);
    int quantity = Math.max(1, stack);
    try (var connection = owner.db.open(); var tx = new WriteTxn(connection)) {
      int slot = nextSlotIndex(connection, characterId, label);
      long id = insert(connection, characterId, itemRow, item, product, label, slot, quantity);
      tx.commit();
      FeatureDb.log.info("[storage] added char={} tab={} slot={} item={} count={} id={}",
          characterId, label, slot, item, quantity, id);
      return id;
    } catch (SQLException failure) {
      throw new IllegalStateException("Cannot add item to storage", failure);
    }
  }

  private static long insert(Connection connection, long character, long row, String item,
      String product, String tab, int slot, int quantity) throws SQLException {
    String sql = "INSERT INTO character_cash_storage(character_id,item_row_id,item_id,product_id,"
        + "status,tab,slot_index,stack_count) VALUES(?,?,?,?,'STORED',?,?,?)";
    try (var command = connection.prepareStatement(sql, java.sql.Statement.RETURN_GENERATED_KEYS)) {
      command.setLong(1, character);
      command.setLong(2, row);
      command.setString(3, item);
      command.setString(4, product);
      command.setString(5, tab);
      command.setInt(6, slot);
      command.setInt(7, quantity);
      command.executeUpdate();
      try (var keys = command.getGeneratedKeys()) {
        if (!keys.next()) {
          throw new SQLException("Missing inserted storage id");
        }
        return keys.getLong(1);
      }
    }
  }

  static final String OCCUPIED_SLOTS = "SELECT slot_index,tab FROM character_cash_storage"
      + " WHERE character_id=? AND status='STORED' AND slot_index>=0 ORDER BY slot_index";

  static int nextSlotIndex(Connection connection, long characterId, String storedTab) throws SQLException {
    String label = StorageTab.writeLabel(storedTab);
    try (var query = connection.prepareStatement(OCCUPIED_SLOTS)) {
      query.setLong(1, characterId);
      try (var rows = query.executeQuery()) {
        return firstGap(rows, label);
      }
    }
  }

  private static int firstGap(ResultSet rows, String label) throws SQLException {
    var page = StorageTab.stored(label);
    int free = 0;
    while (rows.next()) {
      int slot = rows.getInt(1);
      if (slot > free) {
        break;
      }
      String occupied = rows.getString(2);
      boolean samePage = page == null ? label.equals(occupied) : page == StorageTab.stored(occupied);
      if (samePage && slot == free) {
        free++;
      }
    }
    return free;
  }

  static boolean markClaimed(FeatureDb owner, long orderId, long characterId) {
    String sql = "UPDATE character_cash_storage SET status='CLAIMED',claimed_at=CURRENT_TIMESTAMP"
        + " WHERE id=? AND character_id=? AND status='STORED'";
    try (var connection = owner.db.open(); var update = connection.prepareStatement(sql)) {
      update.setLong(1, orderId);
      update.setLong(2, characterId);
      return update.executeUpdate() == 1;
    } catch (SQLException failure) {
      throw new IllegalStateException("Cannot mark storage claim", failure);
    }
  }

  static FeatureDb.ClaimTransfer transferCashStorage(FeatureDb owner, Connection connection,
      WriteTxn tx, long characterId, long orderId, int category)
      throws Exception {
    long itemRowId;
    String itemCode;
    String status;
    String storedTab;
    int quantity;
    try (PreparedStatement lookup = connection.prepareStatement(
             "SELECT item_row_id,item_id,stack_count,status,tab FROM character_cash_storage"
             + " WHERE id=? AND character_id=?")) {
      lookup.setLong(1, orderId);
      lookup.setLong(2, characterId);

      try (ResultSet rows = lookup.executeQuery()) {
        if (!rows.next()) {
          tx.rollback();
          return new FeatureDb.ClaimTransfer("NO_ITEM", List.of());
        }

        itemRowId = rows.getLong(1);
        itemCode = rows.getString(2);
        quantity = rows.getInt(3);
        status = rows.getString(4);
        storedTab = rows.getString(5);
      }
    }

    if (!"STORED".equals(status)) {
      tx.rollback();
      return new FeatureDb.ClaimTransfer("ALREADY_RECEIVE", List.of());
    }

    var requested = StorageTab.selected(category);
    if (requested == null || requested != StorageTab.stored(storedTab)) {
      tx.rollback();
      return new FeatureDb.ClaimTransfer("NO_ITEM", List.of());
    }

    if (quantity <= 0) {
      throw new IllegalStateException("Invalid storage quantity");
    }

    var grants = CashStorageStacks.transferStorageStacksWithSerials(
        owner, connection, characterId, itemRowId, itemCode, quantity);
    if (grants == null) {
      tx.rollback();
      return new FeatureDb.ClaimTransfer("INVENTORY_FULL", List.of());
    }
    try (PreparedStatement markClaimed = connection.prepareStatement(
             "UPDATE character_cash_storage SET status='CLAIMED',claimed_at=CURRENT_TIMESTAMP"
             + " WHERE id=? AND character_id=? AND status='STORED'")) {
      markClaimed.setLong(1, orderId);
      markClaimed.setLong(2, characterId);
      if (markClaimed.executeUpdate() != 1) {
        throw new IllegalStateException("Storage claim changed during transfer");
      }
    }
    if (org.jfzr.economy.zenith.UnifiedGameLedgerRepository.enabled()) {
      recordCashStorageLedger(connection, characterId, orderId, itemCode, grants);
    }

    tx.commit();
    return new FeatureDb.ClaimTransfer(
        "OK", grants.stream().map(CashStorageStacks.StorageGrant::change).toList());
  }

  private static void recordCashStorageLedger(
      Connection connection,
      long characterId,
      long orderId,
      String itemCode,
      List<CashStorageStacks.StorageGrant> grants)
      throws SQLException {
    if (grants.isEmpty()) {
      return;
    }
    String key = "cash-storage:claim:" + characterId + ":" + orderId;
    var ledger = new org.jfzr.economy.zenith.UnifiedGameLedgerRepository(connection, 0x8A57, key);
    String asset = org.jfzr.economy.zenith.UnifiedGameLedgerRepository.item(itemCode);
    for (var grant : grants) {
      long serial = grant.itemSerial();
      if (serial == 0L) {
        throw new IllegalStateException("Cash storage item serial must be non-zero");
      }
      var change = grant.change();
      ledger.grant(characterId, "cash_storage", asset, serial, change.added(), change.item().count());
    }
  }

  static FeatureDb.ClaimTransfer claimToInventory(
      FeatureDb owner, long claimToInventoryId, long inputItemTabCache, int claimToInventoryIndex) {
    try (Connection connection = owner.db.open();
        org.jfzr.feature.WriteTxn tx = new org.jfzr.feature.WriteTxn(connection)) {
      return transferCashStorage(
          owner, connection, tx, claimToInventoryId, inputItemTabCache, claimToInventoryIndex);
    } catch (Exception localFailure) {
      throw new IllegalStateException("Storage inventory transfer failed", localFailure);
    }
  }
}
