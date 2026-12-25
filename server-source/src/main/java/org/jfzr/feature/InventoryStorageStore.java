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
  static int storageStoredCount(FeatureDb owner, long storageStoredCountId) {
    try (Connection connection = owner.db.open();
        PreparedStatement findCharacterCashStorage = connection.prepareStatement(
            "SELECT count(*) FROM character_cash_storage WHERE character_id=? AND"
            + " status='STORED'");) {
      findCharacterCashStorage.setLong(1, storageStoredCountId);

      try (ResultSet rows = findCharacterCashStorage.executeQuery()) {
        return rows.next() ? rows.getInt(1) : 0;
      }
    } catch (Exception currentFailure) {
      throw new IllegalStateException("\u7edf\u8ba1\u4fdd\u5b58\u7bb1\u5931\u8d25", currentFailure);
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
    var entries = new ArrayList<FeatureDb.StorageRow>();
    int total = 0;
    try (var connection = owner.db.open(); var query = connection.prepareStatement(STORED_IN_ORDER)) {
      query.setLong(1, characterId);
      try (var rows = query.executeQuery()) {
        while (rows.next()) {
          if (StorageTab.stored(rows.getString(6)) != tab) {
            continue;
          }
          if (total++ >= first && entries.size() < limit) {
            entries.add(readStorageRow(rows));
          }
        }
      }
      return new StoragePage(total, List.copyOf(entries));
    } catch (SQLException failure) {
      throw new IllegalStateException("Cannot read storage page", failure);
    }
  }

  record StoragePage(int total, List<FeatureDb.StorageRow> entries) {}

  private static FeatureDb.StorageRow readStorageRow(ResultSet rows) throws SQLException {
    return new FeatureDb.StorageRow(rows.getLong(1), rows.getLong(2), rows.getString(3), rows.getString(4),
        rows.getString(5), rows.getString(6), rows.getInt(7), rows.getInt(8));
  }

  static long addStorage(FeatureDb owner, long addStorageId, long inputAddStorageId,
      String addStorageKey, String inputAddStorageKey) {
    return addStorage(
        owner, addStorageId, inputAddStorageId, addStorageKey, inputAddStorageKey, "PURCHASE", 1);
  }

  static long addStorage(FeatureDb owner, long addStorageId, long inputAddStorageId,
      String addStorageKey, String inputAddStorageKey, String localAddStorageKey,
      int addStorageIndex) {
    try (Connection connection = owner.db.open(); WriteTxn tx = new WriteTxn(connection)) {
      long identifier;
      int currentNextSlotIndex = nextSlotIndex(owner, connection, addStorageId, localAddStorageKey);

      try (PreparedStatement insertCharacterCashStorage = connection.prepareStatement(
               "INSERT INTO character_cash_storage(character_id, item_row_id, item_id, product_id,"
                   + " status, tab, slot_index, stack_count) VALUES(?,?,?,?, 'STORED', ?, ?, ?)",
               1)) {
        insertCharacterCashStorage.setLong(1, addStorageId);
        insertCharacterCashStorage.setLong(2, inputAddStorageId);
        insertCharacterCashStorage.setString(3, addStorageKey);
        insertCharacterCashStorage.setString(4, inputAddStorageKey);
        insertCharacterCashStorage.setString(5,
            localAddStorageKey != null && !localAddStorageKey.isBlank() ? localAddStorageKey
                                                                        : "PURCHASE");
        insertCharacterCashStorage.setInt(6, currentNextSlotIndex);
        insertCharacterCashStorage.setInt(7, Math.max(1, addStorageIndex));
        insertCharacterCashStorage.executeUpdate();

        try (ResultSet rows = insertCharacterCashStorage.getGeneratedKeys()) {
          long currentIdentifier = rows.next() ? rows.getLong(1) : -1L;
          FeatureDb.log.info(
              "[storage] \u2605\u5165\u7bb1 char={} tab={} slot={} item={} \u00d7{} id={}",
              new Object[] {addStorageId, localAddStorageKey, currentNextSlotIndex, addStorageKey,
                  Math.max(1, addStorageIndex), currentIdentifier});
          if (currentIdentifier < 0) {
            throw new IllegalStateException("Missing storage id");
          }

          identifier = currentIdentifier;
        }
      }
      tx.commit();
      return identifier;
    } catch (Exception currentFailure) {
      throw new IllegalStateException("\u5199\u5165\u4fdd\u5b58\u7bb1\u5931\u8d25", currentFailure);
    }
  }

  static int nextSlotIndex(FeatureDb owner, Connection connection, long nextSlotIndexId,
      String nextSlotIndexKey) throws java.sql.SQLException {
    String tab = nextSlotIndexKey == null || nextSlotIndexKey.isBlank() ? "PURCHASE" : nextSlotIndexKey;
    String sql = "SELECT slot_index FROM character_cash_storage WHERE character_id=? AND tab=?"
        + " AND status='STORED' ORDER BY slot_index";
    try (var query = connection.prepareStatement(sql)) {
      query.setLong(1, nextSlotIndexId);
      query.setString(2, tab);
      int firstFree = 0;
      try (var rows = query.executeQuery()) {
        while (rows.next()) {
          int occupied = rows.getInt(1);
          if (occupied > firstFree) {
            break;
          }
          if (occupied == firstFree) {
            firstFree++;
          }
        }
      }
      return firstFree;
    }
  }

  static boolean markClaimed(FeatureDb owner, long markClaimedId, long inputMarkClaimedId) {
    try (Connection connection = owner.db.open();
        PreparedStatement updateCharacterCashStorage = connection.prepareStatement(
            "UPDATE character_cash_storage SET status='CLAIMED', claimed_at=CURRENT_TIMESTAMP"
            + " WHERE id=? AND character_id=? AND status='STORED'");) {
      updateCharacterCashStorage.setLong(1, markClaimedId);
      updateCharacterCashStorage.setLong(2, inputMarkClaimedId);
      return updateCharacterCashStorage.executeUpdate() == 1;
    } catch (Exception currentFailure) {
      throw new IllegalStateException("\u6807\u8bb0\u9886\u53d6\u5931\u8d25", currentFailure);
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

    var entries = CashStorageStacks.transferStorageStacks(
        owner, connection, characterId, itemRowId, itemCode, quantity);
    if (entries == null) {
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

    tx.commit();
    return new FeatureDb.ClaimTransfer("OK", List.copyOf(entries));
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
