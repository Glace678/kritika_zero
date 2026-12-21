// 【模块职责】管理保存箱容量、物品归属、领取与写入。
// 【上游入口与下游输出】同一原版业务接口读取原有 SQLite 表；不改变表结构、返回码或客户端协议。
// 【线程模型与不变量】沿用每次调用的数据库连接和事务边界，不能越过角色与账号归属。
// 【安全修改指南（供人类与轻量 AI 阅读）】改结算或查询同时检查成功、拒绝和回滚路径，不使用真实存档。
package org.jfzr.feature;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;

final class InventoryStorageStore {
  static int storageStoredCount(FeatureDb owner, long storageStoredCountId) {
    try {
      int number;
      try (Connection connection = owner.db.open();
          PreparedStatement findCharacterCashStorage =
              connection.prepareStatement(
                  "SELECT count(*) FROM character_cash_storage WHERE character_id=? AND"
                      + " status='STORED'"); ) {
        findCharacterCashStorage.setLong(1, storageStoredCountId);

        try (ResultSet rows = findCharacterCashStorage.executeQuery()) {
          number = rows.next() ? rows.getInt(1) : 0;
        }
      }

      return number;
    } catch (Exception currentFailure) {
      throw new IllegalStateException("\u7edf\u8ba1\u4fdd\u5b58\u7bb1\u5931\u8d25", currentFailure);
    }
  }

  static List<FeatureDb.StorageRow> storage(FeatureDb owner, long storageId, boolean enabled) {
    String text =
        "SELECT id, item_row_id, item_id, status, purchased_at, tab, slot_index, stack_count FROM"
            + " character_cash_storage WHERE character_id=?"
            + (enabled ? " AND status='STORED'" : "")
            + " ORDER BY tab, slot_index, id";
    ArrayList entries = new ArrayList();

    try {
      try (Connection connection = owner.db.open();
          PreparedStatement statement = connection.prepareStatement(text); ) {
        statement.setLong(1, storageId);

        try (ResultSet rows = statement.executeQuery()) {
          while (rows.next()) {
            entries.add(
                new FeatureDb.StorageRow(
                    rows.getLong("id"),
                    rows.getLong("item_row_id"),
                    rows.getString("item_id"),
                    rows.getString("status"),
                    rows.getString("purchased_at"),
                    rows.getString("tab"),
                    rows.getInt("slot_index"),
                    rows.getInt("stack_count")));
          }
        }
      }

      return entries;
    } catch (Exception currentFailure) {
      throw new IllegalStateException("\u8bfb\u53d6\u4fdd\u5b58\u7bb1\u5931\u8d25", currentFailure);
    }
  }

  static long addStorage(FeatureDb owner,
      long addStorageId, long inputAddStorageId, String addStorageKey, String inputAddStorageKey) {
    return addStorage(owner,
        addStorageId, inputAddStorageId, addStorageKey, inputAddStorageKey, "PURCHASE", 1);
  }

  static long addStorage(FeatureDb owner,
      long addStorageId,
      long inputAddStorageId,
      String addStorageKey,
      String inputAddStorageKey,
      String localAddStorageKey,
      int addStorageIndex) {
    try (Connection connection = owner.db.open();
        WriteTxn tx = new WriteTxn(connection)) {
      long identifier;
      int currentNextSlotIndex = nextSlotIndex(owner, connection, addStorageId, localAddStorageKey);

      try (PreparedStatement insertCharacterCashStorage =
          connection.prepareStatement(
              "INSERT INTO character_cash_storage(character_id, item_row_id, item_id, product_id,"
                  + " status, tab, slot_index, stack_count) VALUES(?,?,?,?, 'STORED', ?, ?, ?)",
              1)) {
        insertCharacterCashStorage.setLong(1, addStorageId);
        insertCharacterCashStorage.setLong(2, inputAddStorageId);
        insertCharacterCashStorage.setString(3, addStorageKey);
        insertCharacterCashStorage.setString(4, inputAddStorageKey);
        insertCharacterCashStorage.setString(
            5,
            localAddStorageKey != null && !localAddStorageKey.isBlank()
                ? localAddStorageKey
                : "PURCHASE");
        insertCharacterCashStorage.setInt(6, currentNextSlotIndex);
        insertCharacterCashStorage.setInt(7, Math.max(1, addStorageIndex));
        insertCharacterCashStorage.executeUpdate();

        try (ResultSet rows = insertCharacterCashStorage.getGeneratedKeys()) {
          long currentIdentifier = rows.next() ? rows.getLong(1) : -1L;
          FeatureDb.log.info(
              "[storage] \u2605\u5165\u7bb1 char={} tab={} slot={} item={} \u00d7{} id={}",
              new Object[] {
                addStorageId,
                localAddStorageKey,
                currentNextSlotIndex,
                addStorageKey,
                Math.max(1, addStorageIndex),
                currentIdentifier
              });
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

  static int nextSlotIndex(FeatureDb owner, Connection connection, long nextSlotIndexId, String nextSlotIndexKey)
      throws java.sql.SQLException {
    HashSet members = new HashSet();

    try (PreparedStatement findCharacterCashStorage =
        connection.prepareStatement(
            "SELECT slot_index FROM character_cash_storage WHERE character_id=? AND tab=? AND"
                + " status='STORED'")) {
      findCharacterCashStorage.setLong(1, nextSlotIndexId);
      findCharacterCashStorage.setString(
          2,
          nextSlotIndexKey != null && !nextSlotIndexKey.isBlank() ? nextSlotIndexKey : "PURCHASE");

      try (ResultSet rows = findCharacterCashStorage.executeQuery()) {
        while (rows.next()) {
          members.add(rows.getInt(1));
        }
      }
    }

    int number = 0;

    while (members.contains(number)) {
      number++;
    }

    return number;
  }

  static boolean markClaimed(FeatureDb owner, long markClaimedId, long inputMarkClaimedId) {
    try {
      boolean enabled;
      try (Connection connection = owner.db.open();
          PreparedStatement updateCharacterCashStorage =
              connection.prepareStatement(
                  "UPDATE character_cash_storage SET status='CLAIMED', claimed_at=CURRENT_TIMESTAMP"
                      + " WHERE id=? AND character_id=? AND status='STORED'"); ) {
        updateCharacterCashStorage.setLong(1, markClaimedId);
        updateCharacterCashStorage.setLong(2, inputMarkClaimedId);
        enabled = updateCharacterCashStorage.executeUpdate() == 1;
      }

      return enabled;
    } catch (Exception currentFailure) {
      throw new IllegalStateException("\u6807\u8bb0\u9886\u53d6\u5931\u8d25", currentFailure);
    }
  }

  static FeatureDb.ClaimTransfer transferCashStorage(FeatureDb owner,
      Connection connection,
      WriteTxn tx,
      long claimToInventoryId,
      long inputItemTabCache,
      int claimToInventoryIndex)
      throws Exception {
    long identifier;
    String text;
    String currentText;
    String localText;
    int number;
    try (PreparedStatement findCharacterCashStorage =
        connection.prepareStatement(
            "SELECT item_row_id,item_id,stack_count,status,tab FROM character_cash_storage"
                + " WHERE id=? AND character_id=?")) {
      findCharacterCashStorage.setLong(1, inputItemTabCache);
      findCharacterCashStorage.setLong(2, claimToInventoryId);

      try (ResultSet rows = findCharacterCashStorage.executeQuery()) {
        if (!rows.next()) {
          tx.rollback();
          return new FeatureDb.ClaimTransfer("NO_ITEM", List.of());
        }

        identifier = rows.getLong(1);
        text = rows.getString(2);
        number = rows.getInt(3);
        currentText = rows.getString(4);
        localText = rows.getString(5);
      }
    }

    if (!"STORED".equals(currentText)) {
      tx.rollback();
      return new FeatureDb.ClaimTransfer("ALREADY_RECEIVE", List.of());
    }

    String text2 =
        switch (claimToInventoryIndex) {
          case 1 -> "ACCOUNT";
          case 2 -> "PLAYER";
          case 3 -> "EVENT";
          default -> "";
        };

    String text3 =
        localText != null && !localText.isBlank() && !"PURCHASE".equals(localText)
            ? localText
            : "ACCOUNT";
    if (!text2.equals(text3)) {
      tx.rollback();
      return new FeatureDb.ClaimTransfer("NO_ITEM", List.of());
    }

    if (number <= 0) {
      throw new IllegalStateException("Invalid storage quantity");
    }

    var entries = CashStorageStacks.transferStorageStacks(owner, connection, claimToInventoryId, identifier, text, number);
    if (entries == null) {
      tx.rollback();
      return new FeatureDb.ClaimTransfer("INVENTORY_FULL", List.of());
    }
    try (PreparedStatement updateCharacterCashStorage =
        connection.prepareStatement(
            "UPDATE character_cash_storage SET status='CLAIMED',claimed_at=CURRENT_TIMESTAMP"
                + " WHERE id=? AND character_id=? AND status='STORED'")) {
      updateCharacterCashStorage.setLong(1, inputItemTabCache);
      updateCharacterCashStorage.setLong(2, claimToInventoryId);
      if (updateCharacterCashStorage.executeUpdate() != 1) {
        throw new IllegalStateException("Storage claim changed during transfer");
      }
    }

    tx.commit();
    return new FeatureDb.ClaimTransfer("OK", List.copyOf(entries));
  }

  static FeatureDb.ClaimTransfer claimToInventory(FeatureDb owner,
      long claimToInventoryId, long inputItemTabCache, int claimToInventoryIndex) {
    try (Connection connection = owner.db.open();
        org.jfzr.feature.WriteTxn tx = new org.jfzr.feature.WriteTxn(connection)) {
      return transferCashStorage(owner,
          connection, tx, claimToInventoryId, inputItemTabCache, claimToInventoryIndex);
    } catch (Exception localFailure) {
      throw new IllegalStateException("Storage inventory transfer failed", localFailure);
    }
  }
}
