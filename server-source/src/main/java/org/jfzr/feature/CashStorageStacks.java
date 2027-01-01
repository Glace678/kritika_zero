// 【模块职责】将保存箱领取物品合并到原版背包堆栈。
// 【上游入口与下游输出】同一原版业务接口读取原有 SQLite 表；不改变表结构、返回码或客户端协议。
// 【线程模型与不变量】沿用每次调用的数据库连接和事务边界，不能越过角色与账号归属。
// 【安全修改指南（供人类与轻量 AI 阅读）】改结算或查询同时检查成功、拒绝和回滚路径，不使用真实存档。
package org.jfzr.feature;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.time.format.DateTimeParseException;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import org.jfzr.data.dao.InventoryCapacityDao;
import org.jfzr.data.dao.P12WaveStateDao;
import org.jfzr.economy.TradeModels;
import org.jfzr.util.SlotKey;

final class CashStorageStacks {
  record StorageGrant(FeatureDb.InventoryChange change, long itemSerial) {}

  private record PartialStack(long id, int slot, int count, long serial) {}

  private static boolean hasInventoryColumn(Connection db, String columnName) throws SQLException {
    try (PreparedStatement query = db.prepareStatement("PRAGMA table_info(character_inventory)");
        ResultSet rows = query.executeQuery()) {
      while (rows.next()) {
        if (columnName.equalsIgnoreCase(rows.getString("name"))) {
          return true;
        }
      }
      return false;
    }
  }

  private static long serialLow(long serial) {
    return serial & 0xFFFF_FFFFL;
  }

  private static int serialHigh(long serial) {
    return (int) (serial >>> 32);
  }

  private static List<PartialStack> partialStacks(
      Connection db, long characterId, int tab, long itemRow, String itemId, int capacity, int cap)
      throws Exception {
    String expireFilter =
        hasInventoryColumn(db, "expire_time") ? " AND COALESCE(expire_time,'')=''" : "";
    String serialExpr = hasInventoryColumn(db, "item_serial_hi")
        ? "((coalesce(item_serial_hi,0)<<32)|(item_serial&4294967295))"
        : "(item_serial&4294967295)";
    String sql = "SELECT id,slot_index,stack_count, "
        + serialExpr
        + " FROM character_inventory WHERE character_id=?"
        + " AND tab=? AND equipped=0 AND item_row_id=? AND item_id=? AND slot_index>=0"
        + " AND slot_index<? AND stack_count>0 AND stack_count<?"
        + " AND COALESCE(option_choice,'')=''"
        + expireFilter
        + " ORDER BY slot_index";
    try (var query = db.prepareStatement(sql)) {
      query.setLong(1, characterId);
      query.setInt(2, tab);
      query.setLong(3, itemRow);
      query.setString(4, itemId);
      query.setInt(5, capacity);
      query.setInt(6, cap);
      List<PartialStack> stacks = new ArrayList<>();
      try (var rows = query.executeQuery()) {
        while (rows.next()) {
          stacks.add(new PartialStack(rows.getLong(1), rows.getInt(2), rows.getInt(3), rows.getLong(4)));
        }
      }
      return stacks;
    }
  }

  static void backfillStackSerial(
      Connection db, long stackId, long characterId, int tab,
      int previousCount, int added, long serial) throws SQLException {
    boolean hasSerialHi = hasInventoryColumn(db, "item_serial_hi");
    String backfillSql = hasSerialHi
        ? "UPDATE character_inventory SET stack_count=?,item_serial=?,item_serial_hi=?"
            + " WHERE id=? AND character_id=? AND tab=? AND equipped=0 AND stack_count=?"
        : "UPDATE character_inventory SET stack_count=?,item_serial=?"
            + " WHERE id=? AND character_id=? AND tab=? AND equipped=0 AND stack_count=?";
    try (var backfill = db.prepareStatement(backfillSql)) {
      int idx = 1;
      backfill.setInt(idx++, previousCount + added);
      backfill.setLong(idx++, serialLow(serial));
      if (hasSerialHi) {
        backfill.setInt(idx++, serialHigh(serial));
      }
      backfill.setLong(idx++, stackId);
      backfill.setLong(idx++, characterId);
      backfill.setInt(idx++, tab);
      backfill.setInt(idx, previousCount);
      if (backfill.executeUpdate() != 1) {
        throw new SQLException(
            "Cash storage stack merge did not affect expected row: id=" + stackId);
      }
    }
  }

  static int mergeCashStorageStacks(
      Connection db, long characterId, int tab, long itemRow, String itemId, int capacity,
      int cap, int remaining, List<StorageGrant> grants) throws Exception {
    if (remaining <= 0 || cap <= 0) {
      return remaining;
    }
    var partial = partialStacks(db, characterId, tab, itemRow, itemId, capacity, cap);
    if (partial.isEmpty()) {
      return remaining;
    }
    String updateSql = "UPDATE character_inventory SET stack_count=?"
        + " WHERE id=? AND character_id=? AND tab=? AND equipped=0 AND stack_count=?";
    try (var update = db.prepareStatement(updateSql)) {
      for (var stack : partial) {
        if (remaining <= 0) {
          break;
        }
        int added = Math.min(remaining, cap - stack.count());
        long serial = stack.serial();
        if (serial == 0L) {
          serial = InventoryBagStore.nextSerial(db);
          backfillStackSerial(db, stack.id(), characterId, tab, stack.count(), added, serial);
        } else {
          update.setInt(1, stack.count() + added);
          update.setLong(2, stack.id());
          update.setLong(3, characterId);
          update.setInt(4, tab);
          update.setInt(5, stack.count());
          if (update.executeUpdate() != 1) {
            throw new SQLException(
                "Cash storage stack merge did not affect expected row: id=" + stack.id());
          }
        }
        var current = InventoryBagStore.inventoryAt(db, characterId, tab, stack.slot());
        grants.add(new StorageGrant(new FeatureDb.InventoryChange(current, added), serial));
        remaining -= added;
      }
    }
    return remaining;
  }

  static long insertCashStorageStack(Connection connection,
      long claimToInventoryId,
      int currentItemInventoryTab,
      long identifier,
      String text,
      int number2,
      int number3)
      throws Exception {
    long serial = InventoryBagStore.nextSerial(connection);
    return insertCashStorageStackWithSerial(
        connection, claimToInventoryId, currentItemInventoryTab, identifier, text,
        number2, number3, serial);
  }

  static long insertCashStorageStackWithSerial(Connection connection,
      long claimToInventoryId,
      int currentItemInventoryTab,
      long identifier,
      String text,
      int number2,
      int number3,
      long serial)
      throws SQLException {
    boolean hasSerialHi = hasInventoryColumn(connection, "item_serial_hi");
    String sql = hasSerialHi
        ? "INSERT INTO"
            + " character_inventory(character_id,slot_key,slot_index,item_serial,"
            + "item_serial_hi,item_id,item_row_id,grade,durability,stack_count,"
            + "equipped,tab)"
            + " SELECT"
            + " ?,?,?,?,?,i.Id,i.row_id,coalesce(nullif(i.Grade,''),'LOW'),"
            + "coalesce(CAST(i.EquipInfo_MaxDurability"
            + " AS REAL),100),?,0,? FROM ItemInfo i WHERE i.row_id=? AND i.Id=?"
        : "INSERT INTO"
            + " character_inventory(character_id,slot_key,slot_index,item_serial,"
            + "item_id,item_row_id,grade,durability,stack_count,equipped,tab)"
            + " SELECT"
            + " ?,?,?,?,i.Id,i.row_id,coalesce(nullif(i.Grade,''),'LOW'),"
            + "coalesce(CAST(i.EquipInfo_MaxDurability"
            + " AS REAL),100),?,0,? FROM ItemInfo i WHERE i.row_id=? AND i.Id=?";
    try (PreparedStatement insertCharacterInventory = connection.prepareStatement(sql)) {
      int idx = 1;
      insertCharacterInventory.setLong(idx++, claimToInventoryId);
      insertCharacterInventory.setInt(idx++, SlotKey.of(number2));
      insertCharacterInventory.setInt(idx++, number2);
      insertCharacterInventory.setLong(idx++, serialLow(serial));
      if (hasSerialHi) {
        insertCharacterInventory.setInt(idx++, serialHigh(serial));
      }
      insertCharacterInventory.setInt(idx++, number3);
      insertCharacterInventory.setInt(idx++, currentItemInventoryTab);
      insertCharacterInventory.setLong(idx++, identifier);
      insertCharacterInventory.setString(idx, text);
      if (insertCharacterInventory.executeUpdate() != 1) {
        throw new IllegalStateException("Unresolved cash item definition");
      }
    }
    return serial;
  }

  private static int firstEmptyStorageSlot(Connection db, long characterId, int tab, int capacity)
      throws Exception {
    for (int slot = 0; slot < capacity; slot++) {
      if (InventoryBagStore.inventoryAt(db, characterId, tab, slot) == null) {
        return slot;
      }
    }
    return -1;
  }

  static boolean insertRemainingCashStorage(
      Connection db, long characterId, int tab, long itemRow, String itemId,
      int capacity, int cap, int remaining, List<StorageGrant> grants) throws Exception {
    if (remaining <= 0) {
      return true;
    }
    if (cap <= 0) {
      return false;
    }
    while (remaining > 0) {
      int slot = firstEmptyStorageSlot(db, characterId, tab, capacity);
      if (slot < 0) {
        return false;
      }
      int added = Math.min(remaining, cap);
      long serial = insertCashStorageStack(db, characterId, tab, itemRow, itemId, slot, added);
      var current = InventoryBagStore.inventoryAt(db, characterId, tab, slot);
      grants.add(new StorageGrant(new FeatureDb.InventoryChange(current, added), serial));
      remaining -= added;
    }
    return true;
  }

  static List<StorageGrant> transferStorageStacksWithSerials(FeatureDb owner,
      Connection connection, long claimToInventoryId, long identifier, String text, int number)
      throws Exception {
    if (number <= 0) {
      return null;
    }
    var item = InventoryBagStore.itemForCredit(connection, identifier);
    int tab = item.tab();
    int capacity = InventoryCapacityDao.capacity(connection, claimToInventoryId, tab);
    int cap = item.stackCap();
    if (cap <= 0) {
      return null;
    }
    var grants = new ArrayList<StorageGrant>();
    int remaining = mergeCashStorageStacks(
        connection, claimToInventoryId, tab, identifier, text, capacity, cap, number, grants);
    if (!insertRemainingCashStorage(
        connection, claimToInventoryId, tab, identifier, text, capacity, cap, remaining, grants)) {
      return null;
    }
    return grants;
  }

  static List<FeatureDb.InventoryChange> transferStorageStacks(FeatureDb owner,
      Connection connection, long claimToInventoryId, long identifier, String text, int number)
      throws Exception {
    var grants = transferStorageStacksWithSerials(
        owner, connection, claimToInventoryId, identifier, text, number);
    return grants == null ? null : grants.stream().map(StorageGrant::change).toList();
  }

  static int deleteExpiredEventProducts(
      P12WaveStateDao stateDao, int characterId, long nowMillis) {
    if (stateDao == null || characterId <= 0) {
      return 0;
    }
    return stateDao.runAtomic(
        true, connection -> deleteExpiredEventProductsInTx(connection, characterId, nowMillis));
  }

  private static int deleteExpiredEventProductsInTx(
      Connection connection, int characterId, long nowMillis) throws SQLException {
    if (!TradeModels.tableExists(connection, "character_cash_storage")) {
      return 0;
    }
    Set<String> cols = loadColumns(connection, "character_cash_storage");
    List<Long> expiredIds = findExpiredEventStorageIds(connection, characterId, cols, nowMillis);
    if (expiredIds.isEmpty()) {
      return 0;
    }
    int deleted = 0;
    String deleteSql =
        "DELETE FROM character_cash_storage WHERE id = ? AND character_id = ? AND status = 'STORED'";
    try (PreparedStatement stmt = connection.prepareStatement(deleteSql)) {
      for (long id : expiredIds) {
        stmt.setLong(1, id);
        stmt.setInt(2, characterId);
        deleted += stmt.executeUpdate();
      }
    }
    return deleted;
  }

  private static List<Long> findExpiredEventStorageIds(
      Connection connection, int characterId, Set<String> cols, long nowMillis)
      throws SQLException {
    String tabExpr = cols.contains("tab") ? "COALESCE(tab, 'PURCHASE')" : "'PURCHASE'";
    String expireExpr = "''";
    if (cols.contains("expire_at")) {
      expireExpr = "COALESCE(expire_at, '')";
    } else if (cols.contains("expired_at")) {
      expireExpr = "COALESCE(expired_at, '')";
    }
    String purchasedExpr = cols.contains("purchased_at") ? "COALESCE(purchased_at, '')" : "''";
    String productExpr = cols.contains("product_id") ? "COALESCE(product_id, '')" : "''";
    String sql =
        "SELECT id, " + tabExpr + ", " + expireExpr + ", " + purchasedExpr + ", " + productExpr
            + " FROM character_cash_storage WHERE character_id = ? AND status = 'STORED'";
    LocalDateTime nowTime =
        LocalDateTime.ofInstant(Instant.ofEpochMilli(nowMillis), DailyGrants.ZONE);
    LocalDateTime nowUtc =
        LocalDateTime.ofInstant(Instant.ofEpochMilli(nowMillis), ZoneOffset.UTC);
    List<Long> expiredIds = new ArrayList<>();
    try (PreparedStatement stmt = connection.prepareStatement(sql)) {
      stmt.setInt(1, characterId);
      try (ResultSet rows = stmt.executeQuery()) {
        while (rows.next()) {
          long id = rows.getLong(1);
          String tab = rows.getString(2);
          String expireRaw = rows.getString(3);
          String purchasedRaw = rows.getString(4);
          String productId = rows.getString(5);
          if (isExpiredEventEntry(
              connection, tab, expireRaw, purchasedRaw, productId, nowMillis, nowTime, nowUtc)) {
            expiredIds.add(id);
          }
        }
      }
    }
    return expiredIds;
  }

  private static boolean isExpiredEventEntry(
      Connection connection,
      String tab,
      String expireRaw,
      String purchasedRaw,
      String productId,
      long nowMillis,
      LocalDateTime nowTime,
      LocalDateTime nowUtc)
      throws SQLException {
    boolean eventTab = "EVENT".equalsIgnoreCase(tab == null ? "" : tab.trim());
    int expireDays = 0;
    boolean eventCategory = false;
    if (productId != null && !productId.isBlank() && TradeModels.tableExists(connection, "cash_product")) {
      Set<String> prodCols = loadColumns(connection, "cash_product");
      String catExpr = prodCols.contains("category") ? "COALESCE(category, '')" : "''";
      String expExpr = prodCols.contains("expire_product") ? "COALESCE(expire_product, 0)" : "0";
      String sql = "SELECT " + catExpr + ", " + expExpr + " FROM cash_product WHERE product_id = ?";
      try (PreparedStatement stmt = connection.prepareStatement(sql)) {
        stmt.setString(1, productId);
        try (ResultSet rows = stmt.executeQuery()) {
          if (rows.next()) {
            eventCategory = "EVENT".equalsIgnoreCase(rows.getString(1));
            expireDays = rows.getInt(2);
          }
        }
      }
    }
    if (!eventTab && !eventCategory) {
      return false;
    }
    if (expireRaw != null && !expireRaw.isBlank()) {
      return isTimestampExpired(expireRaw.trim(), nowMillis, nowTime);
    }
    if (expireDays > 0 && purchasedRaw != null && !purchasedRaw.isBlank()) {
      try {
        LocalDateTime boughtUtc = parsePurchasedUtc(purchasedRaw);
        return boughtUtc != null && boughtUtc.plusDays(expireDays).isBefore(nowUtc);
      } catch (DateTimeParseException invalid) {
        return false;
      }
    }
    return false;
  }

  private static LocalDateTime parsePurchasedUtc(String raw) {
    String trimmed = raw.trim();
    String iso = trimmed.replace(' ', 'T');
    try {
      return OffsetDateTime.parse(iso).withOffsetSameInstant(ZoneOffset.UTC).toLocalDateTime();
    } catch (DateTimeParseException noOffset) {
      return FeaturePackets.parseExpire(trimmed);
    }
  }

  private static boolean isTimestampExpired(String raw, long nowMillis, LocalDateTime nowTime) {
    try {
      long numeric = Long.parseLong(raw);
      long millis = numeric < 10_000_000_000L ? numeric * 1000L : numeric;
      return millis > 0L && millis < nowMillis;
    } catch (NumberFormatException notNumeric) {
      try {
        LocalDateTime parsed = FeaturePackets.parseExpire(raw);
        return parsed != null && parsed.isBefore(nowTime);
      } catch (DateTimeParseException invalid) {
        return false;
      }
    }
  }

  private static Set<String> loadColumns(Connection connection, String table) throws SQLException {
    Set<String> cols = new HashSet<>();
    try (PreparedStatement stmt = connection.prepareStatement("PRAGMA table_info(" + table + ")");
        ResultSet rows = stmt.executeQuery()) {
      while (rows.next()) {
        cols.add(rows.getString("name").toLowerCase(Locale.ROOT));
      }
    }
    return cols;
  }
}
