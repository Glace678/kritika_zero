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
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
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

  static boolean hasInventoryExpireColumn(Connection db) throws SQLException {
    return hasInventoryColumn(db, "expire_time");
  }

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

  private static List<PartialStack> partialStacks(
      Connection db, long characterId, int tab, long itemRow, String itemId, int capacity, int cap,
      String expireTime, boolean hasExpireCol)
      throws Exception {
    String expireFilter = "";
    if (expireTime != null) {
      expireFilter = " AND expire_time=?";
    } else if (hasExpireCol) {
      expireFilter = " AND COALESCE(expire_time,'')=''";
    }
    String sql = "SELECT id,slot_index,stack_count,"
        + " ((coalesce(item_serial_hi,0)<<32)|(item_serial&4294967295))"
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
      if (expireTime != null) {
        query.setString(7, expireTime);
      }
      List<PartialStack> stacks = new ArrayList<>();
      try (var rows = query.executeQuery()) {
        while (rows.next()) {
          stacks.add(new PartialStack(rows.getLong(1), rows.getInt(2), rows.getInt(3), rows.getLong(4)));
        }
      }
      return stacks;
    }
  }

  static int mergeCashStorageStacks(
      Connection db, long characterId, int tab, long itemRow, String itemId, int capacity,
      int cap, int remaining, List<StorageGrant> grants, String expireTime, boolean hasExpireCol)
      throws Exception {
    if (remaining <= 0) {
      return remaining;
    }
    var partial =
        partialStacks(db, characterId, tab, itemRow, itemId, capacity, cap, expireTime, hasExpireCol);
    if (partial.isEmpty()) {
      return remaining;
    }
    String updateSql = "UPDATE character_inventory SET stack_count=?"
        + " WHERE id=? AND character_id=? AND tab=? AND equipped=0 AND stack_count=?";
    String backfillSql = "UPDATE character_inventory SET stack_count=?,item_serial=?"
        + " WHERE id=? AND character_id=? AND tab=? AND equipped=0 AND stack_count=?";
    try (var update = db.prepareStatement(updateSql);
        var backfill = db.prepareStatement(backfillSql)) {
      for (var stack : partial) {
        if (remaining <= 0) {
          break;
        }
        int added = Math.min(remaining, cap - stack.count());
        long serial = stack.serial();
        if (serial == 0L) {
          serial = InventoryBagStore.nextSerial(db);
          backfill.setInt(1, stack.count() + added);
          backfill.setLong(2, serial);
          backfill.setLong(3, stack.id());
          backfill.setLong(4, characterId);
          backfill.setInt(5, tab);
          backfill.setInt(6, stack.count());
          if (backfill.executeUpdate() != 1) {
            throw new SQLException(
                "Cash storage stack merge did not affect expected row: id=" + stack.id());
          }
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
      int number3,
      String expireTime)
      throws Exception {
    long serial = InventoryBagStore.nextSerial(connection);
    String sql = expireTime == null
        ? "INSERT INTO character_inventory(character_id,slot_key,slot_index,item_serial,"
            + "item_serial_hi,item_id,item_row_id,grade,durability,stack_count,equipped,tab)"
            + " SELECT ?,?,?,?,0,i.Id,i.row_id,coalesce(nullif(i.Grade,''),'LOW'),"
            + "coalesce(CAST(i.EquipInfo_MaxDurability AS REAL),100),?,0,?"
            + " FROM ItemInfo i WHERE i.row_id=? AND i.Id=?"
        : "INSERT INTO character_inventory(character_id,slot_key,slot_index,item_serial,"
            + "item_serial_hi,item_id,item_row_id,grade,durability,stack_count,equipped,tab,"
            + "expire_time)"
            + " SELECT ?,?,?,?,0,i.Id,i.row_id,coalesce(nullif(i.Grade,''),'LOW'),"
            + "coalesce(CAST(i.EquipInfo_MaxDurability AS REAL),100),?,0,?,?"
            + " FROM ItemInfo i WHERE i.row_id=? AND i.Id=?";
    try (PreparedStatement insertCharacterInventory = connection.prepareStatement(sql)) {
      insertCharacterInventory.setLong(1, claimToInventoryId);
      insertCharacterInventory.setInt(2, SlotKey.of(number2));
      insertCharacterInventory.setInt(3, number2);
      insertCharacterInventory.setLong(4, serial);
      insertCharacterInventory.setInt(5, number3);
      insertCharacterInventory.setInt(6, currentItemInventoryTab);
      if (expireTime != null) {
        insertCharacterInventory.setString(7, expireTime);
        insertCharacterInventory.setLong(8, identifier);
        insertCharacterInventory.setString(9, text);
      } else {
        insertCharacterInventory.setLong(7, identifier);
        insertCharacterInventory.setString(8, text);
      }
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
      int capacity, int cap, int remaining, List<StorageGrant> grants, String expireTime)
      throws Exception {
    while (remaining > 0) {
      int slot = firstEmptyStorageSlot(db, characterId, tab, capacity);
      if (slot < 0) {
        return false;
      }
      int added = Math.min(remaining, cap);
      long serial =
          insertCashStorageStack(db, characterId, tab, itemRow, itemId, slot, added, expireTime);
      var current = InventoryBagStore.inventoryAt(db, characterId, tab, slot);
      grants.add(new StorageGrant(new FeatureDb.InventoryChange(current, added), serial));
      remaining -= added;
    }
    return true;
  }

  static List<StorageGrant> transferStorageStacksWithSerials(FeatureDb owner,
      Connection connection, long claimToInventoryId, long identifier, String text, int number)
      throws Exception {
    return transferStorageStacksWithSerials(
        owner, connection, claimToInventoryId, identifier, text, number, null);
  }

  static List<StorageGrant> transferStorageStacksWithSerials(FeatureDb owner,
      Connection connection, long claimToInventoryId, long identifier, String text, int number,
      String expireTime)
      throws Exception {
    String normalizedExpire =
        (expireTime == null || expireTime.isBlank()) ? null : expireTime.trim();
    boolean hasExpireCol = hasInventoryColumn(connection, "expire_time");
    if (normalizedExpire != null && !hasExpireCol) {
      throw new IllegalStateException(
          "Legacy character_inventory schema missing expire_time for timed cash item");
    }
    var item = InventoryBagStore.itemForCredit(connection, identifier);
    int tab = item.tab();
    int capacity = InventoryCapacityDao.capacity(connection, claimToInventoryId, tab);
    int cap = item.stackCap();
    var grants = new ArrayList<StorageGrant>();
    int remaining = mergeCashStorageStacks(
        connection, claimToInventoryId, tab, identifier, text, capacity, cap, number, grants,
        normalizedExpire, hasExpireCol);
    if (!insertRemainingCashStorage(
        connection, claimToInventoryId, tab, identifier, text, capacity, cap, remaining, grants,
        normalizedExpire)) {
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
              connection, tab, expireRaw, purchasedRaw, productId, nowMillis, nowTime)) {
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
      LocalDateTime nowTime)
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
        LocalDateTime bought = FeaturePackets.parseExpire(purchasedRaw.trim());
        return bought != null && bought.plusDays(expireDays).isBefore(nowTime);
      } catch (DateTimeParseException ignored) {
        return false;
      }
    }
    return false;
  }

  private static final DateTimeFormatter SQLITE_TS =
      DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss");

  record ExpiryResolution(boolean expired, String expireTime) {
    static final ExpiryResolution PERMANENT = new ExpiryResolution(false, null);
    static final ExpiryResolution EXPIRED = new ExpiryResolution(true, null);
  }

  static ExpiryResolution resolveTimestamp(String raw, long nowMillis, LocalDateTime nowTime) {
    Long numeric = parseOptionalLong(raw);
    if (numeric != null) {
      if (numeric <= 0L) {
        return ExpiryResolution.EXPIRED;
      }
      long millis = numeric < 10_000_000_000L ? numeric * 1000L : numeric;
      if (millis <= nowMillis) {
        return ExpiryResolution.EXPIRED;
      }
      LocalDateTime dt =
          LocalDateTime.ofInstant(Instant.ofEpochMilli(millis), ZoneId.systemDefault());
      return new ExpiryResolution(false, dt.format(SQLITE_TS));
    }
    LocalDateTime parsed = parseTextTimestamp(raw);
    if (parsed == null || !parsed.isAfter(nowTime)) {
      return ExpiryResolution.EXPIRED;
    }
    return new ExpiryResolution(false, parsed.format(SQLITE_TS));
  }

  static ExpiryResolution resolvePurchasedWindow(
      String purchasedRaw, int expireDays, LocalDateTime nowTime) {
    LocalDateTime bought = parseTextTimestamp(purchasedRaw);
    if (bought == null) {
      return ExpiryResolution.EXPIRED;
    }
    LocalDateTime deadline = bought.plusDays(expireDays);
    if (!deadline.isAfter(nowTime)) {
      return ExpiryResolution.EXPIRED;
    }
    return new ExpiryResolution(false, deadline.format(SQLITE_TS));
  }

  private static LocalDateTime parseTextTimestamp(String raw) {
    try {
      if (hasZoneDesignator(raw)) {
        Instant instant = OffsetDateTime.parse(raw.replace(' ', 'T')).toInstant();
        return LocalDateTime.ofInstant(instant, ZoneId.systemDefault());
      }
      return FeaturePackets.parseExpire(raw);
    } catch (DateTimeParseException invalid) {
      return null;
    }
  }

  private static boolean hasZoneDesignator(String raw) {
    if (raw.endsWith("Z") || raw.endsWith("z")) {
      return true;
    }
    int tIdx = Math.max(raw.indexOf('T'), raw.indexOf('t'));
    return tIdx > 0 && (raw.indexOf('+', tIdx) > 0 || raw.indexOf('-', tIdx) > 0);
  }

  private static Long parseOptionalLong(String raw) {
    try {
      return Long.parseLong(raw);
    } catch (NumberFormatException notNumeric) {
      return null;
    }
  }

  private static boolean isTimestampExpired(String raw, long nowMillis, LocalDateTime nowTime) {
    Long numeric = parseOptionalLong(raw);
    if (numeric != null) {
      long millis = numeric < 10_000_000_000L ? numeric * 1000L : numeric;
      return millis > 0L && millis < nowMillis;
    }
    LocalDateTime parsed = parseTextTimestamp(raw);
    return parsed != null && parsed.isBefore(nowTime);
  }

  static Set<String> loadColumns(Connection connection, String table) throws SQLException {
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
