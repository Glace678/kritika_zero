// 【模块职责】管理保存箱容量、物品归属、领取与写入。
// 【上游入口与下游输出】同一原版业务接口读取原有 SQLite 表；不改变表结构、返回码或客户端协议。
// 【线程模型与不变量】沿用每次调用的数据库连接和事务边界，不能越过角色与账号归属。
// 【安全修改指南（供人类与轻量 AI 阅读）】改结算或查询同时检查成功、拒绝和回滚路径，不使用真实存档。
package org.jfzr.feature;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.time.ZonedDateTime;
import java.time.format.DateTimeParseException;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import org.jfzr.economy.TradeModels;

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
    try (var connection = owner.db.open()) {
      Set<String> cols = loadColumns(connection, "character_cash_storage");
      String sql = "SELECT id,item_row_id,item_id,status,purchased_at,tab,slot_index,stack_count,"
          + expireColumnExpr(cols) + "," + optionalTextExpr(cols, "product_id")
          + " FROM character_cash_storage WHERE character_id=? AND status='STORED'" + ORDER;
      Instant now = Instant.now();
      try (var query = connection.prepareStatement(sql)) {
        query.setLong(1, characterId);
        try (var rows = query.executeQuery()) {
          return readPage(connection, rows, tab, first, limit, now);
        }
      }
    } catch (SQLException failure) {
      throw new IllegalStateException("Cannot read storage page", failure);
    }
  }

  private static StoragePage readPage(
      Connection connection, ResultSet rows, StorageTab tab, long first, int limit, Instant now)
      throws SQLException {
    var entries = new ArrayList<FeatureDb.StorageRow>();
    int total = 0;
    while (rows.next()) {
      String storedTab = rows.getString(6);
      if (StorageTab.stored(storedTab) != tab) {
        continue;
      }
      if (isExpiredEventRow(
          connection, storedTab, rows.getString(9), rows.getString(5), rows.getString(10), now)) {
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

  private record StorageClaimRow(long itemRowId, String itemCode, int quantity, String status,
      String storedTab, String expireRaw, String purchasedRaw, String productId) {}

  private record ProductExpiryPolicy(boolean eventCategory, int expireDays) {}

  private static StorageClaimRow loadStorageClaimRow(
      Connection connection, long characterId, long orderId) throws SQLException {
    Set<String> cols = loadColumns(connection, "character_cash_storage");
    String sql = "SELECT item_row_id,item_id,stack_count,status,tab,"
        + expireColumnExpr(cols) + "," + optionalTextExpr(cols, "purchased_at") + ","
        + optionalTextExpr(cols, "product_id")
        + " FROM character_cash_storage WHERE id=? AND character_id=?";
    try (PreparedStatement lookup = connection.prepareStatement(sql)) {
      lookup.setLong(1, orderId);
      lookup.setLong(2, characterId);
      try (ResultSet rows = lookup.executeQuery()) {
        if (!rows.next()) {
          return null;
        }
        return new StorageClaimRow(
            rows.getLong(1), rows.getString(2), rows.getInt(3), rows.getString(4),
            rows.getString(5), rows.getString(6), rows.getString(7), rows.getString(8));
      }
    }
  }

  static FeatureDb.ClaimTransfer transferCashStorage(FeatureDb owner, Connection connection,
      WriteTxn tx, long characterId, long orderId, int category) throws Exception {
    StorageClaimRow row = loadStorageClaimRow(connection, characterId, orderId);
    if (row == null) {
      tx.rollback();
      return new FeatureDb.ClaimTransfer("NO_ITEM", List.of());
    }
    if (!"STORED".equals(row.status())) {
      tx.rollback();
      return new FeatureDb.ClaimTransfer("ALREADY_RECEIVE", List.of());
    }
    var requested = StorageTab.selected(category);
    if (requested == null || requested != StorageTab.stored(row.storedTab())) {
      tx.rollback();
      return new FeatureDb.ClaimTransfer("NO_ITEM", List.of());
    }
    if (isExpiredEventRowNow(connection, row)) {
      tx.rollback();
      return new FeatureDb.ClaimTransfer("NO_ITEM", List.of());
    }
    if (row.quantity() <= 0) {
      throw new IllegalStateException("Invalid storage quantity");
    }
    var grants = CashStorageStacks.transferStorageStacksWithSerials(
        owner, connection, characterId, row.itemRowId(), row.itemCode(), row.quantity());
    if (grants == null) {
      tx.rollback();
      return new FeatureDb.ClaimTransfer("INVENTORY_FULL", List.of());
    }
    markClaimedInTx(connection, characterId, orderId);
    if (org.jfzr.economy.zenith.UnifiedGameLedgerRepository.enabled()) {
      recordCashStorageLedger(connection, characterId, orderId, row.itemCode(), grants);
    }
    tx.commit();
    return new FeatureDb.ClaimTransfer(
        "OK", grants.stream().map(CashStorageStacks.StorageGrant::change).toList());
  }

  private static void markClaimedInTx(Connection connection, long characterId, long orderId)
      throws SQLException {
    String sql = "UPDATE character_cash_storage SET status='CLAIMED',claimed_at=CURRENT_TIMESTAMP"
        + " WHERE id=? AND character_id=? AND status='STORED'";
    try (PreparedStatement markClaimed = connection.prepareStatement(sql)) {
      markClaimed.setLong(1, orderId);
      markClaimed.setLong(2, characterId);
      if (markClaimed.executeUpdate() != 1) {
        throw new IllegalStateException("Storage claim changed during transfer");
      }
    }
  }

  private static boolean isExpiredEventRowNow(Connection connection, StorageClaimRow row)
      throws SQLException {
    return isExpiredEventRow(
        connection, row.storedTab(), row.expireRaw(), row.purchasedRaw(), row.productId(),
        Instant.now());
  }

  private static boolean isExpiredEventRow(Connection connection, String tab, String expireRaw,
      String purchasedRaw, String productId, Instant now)
      throws SQLException {
    boolean eventTab = "EVENT".equalsIgnoreCase(tab == null ? "" : tab.trim());
    if (eventTab && expireRaw != null && !expireRaw.isBlank()) {
      return isTimestampExpired(expireRaw.trim(), now);
    }
    ProductExpiryPolicy policy = loadProductExpiryPolicy(connection, productId);
    if (!eventTab && !policy.eventCategory()) {
      return false;
    }
    if (expireRaw != null && !expireRaw.isBlank()) {
      return isTimestampExpired(expireRaw.trim(), now);
    }
    if (policy.expireDays() > 0 && purchasedRaw != null && !purchasedRaw.isBlank()) {
      return isPurchasedWindowExpired(purchasedRaw.trim(), policy.expireDays(), now);
    }
    return false;
  }

  private static ProductExpiryPolicy loadProductExpiryPolicy(
      Connection connection, String productId) throws SQLException {
    if (productId == null || productId.isBlank()
        || !TradeModels.tableExists(connection, "cash_product")) {
      return new ProductExpiryPolicy(false, 0);
    }
    Set<String> prodCols = loadColumns(connection, "cash_product");
    String catExpr = optionalTextExpr(prodCols, "category");
    String expExpr = prodCols.contains("expire_product") ? "COALESCE(expire_product,0)" : "0";
    String sql = "SELECT " + catExpr + "," + expExpr + " FROM cash_product WHERE product_id=?";
    try (PreparedStatement stmt = connection.prepareStatement(sql)) {
      stmt.setString(1, productId);
      try (ResultSet rows = stmt.executeQuery()) {
        if (rows.next()) {
          return new ProductExpiryPolicy(
              "EVENT".equalsIgnoreCase(rows.getString(1)), rows.getInt(2));
        }
      }
    }
    return new ProductExpiryPolicy(false, 0);
  }

  private static boolean isTimestampExpired(String raw, Instant now) {
    Long numeric = parseOptionalLong(raw);
    if (numeric != null) {
      long millis = numeric < 10_000_000_000L ? numeric * 1000L : numeric;
      return millis > 0L && millis < now.toEpochMilli();
    }
    try {
      return parseUtcInstant(raw).isBefore(now);
    } catch (DateTimeParseException invalid) {
      return true;
    }
  }

  private static boolean isPurchasedWindowExpired(
      String purchasedRaw, int expireDays, Instant now) {
    try {
      Instant deadline = parseUtcInstant(purchasedRaw).plus(Duration.ofDays(expireDays));
      return deadline.isBefore(now);
    } catch (DateTimeParseException invalid) {
      return true;
    }
  }

  private static Instant parseUtcInstant(String raw) {
    String text = raw.trim();
    if (text.length() > 10 && text.charAt(10) == ' ') {
      text = text.substring(0, 10) + 'T' + text.substring(11);
    }
    if (hasZoneOrOffset(text)) {
      return ZonedDateTime.parse(text).toInstant();
    }
    if (text.length() == 10) {
      return LocalDate.parse(text).atStartOfDay(ZoneOffset.UTC).toInstant();
    }
    return LocalDateTime.parse(text).toInstant(ZoneOffset.UTC);
  }

  private static boolean hasZoneOrOffset(String text) {
    if (text.length() <= 10) {
      return false;
    }
    char last = text.charAt(text.length() - 1);
    if (last == 'Z' || last == ']') {
      return true;
    }
    return text.indexOf('+', 10) >= 0 || text.indexOf('-', 10) >= 0;
  }

  private static Long parseOptionalLong(String raw) {
    try {
      return Long.parseLong(raw);
    } catch (NumberFormatException notNumeric) {
      return null;
    }
  }

  private static String expireColumnExpr(Set<String> cols) {
    boolean hasExpireAt = cols.contains("expire_at");
    boolean hasExpiredAt = cols.contains("expired_at");
    if (hasExpireAt && hasExpiredAt) {
      return "COALESCE(NULLIF(TRIM(expire_at),''),COALESCE(expired_at,''))";
    }
    if (hasExpireAt) {
      return "COALESCE(expire_at,'')";
    }
    if (hasExpiredAt) {
      return "COALESCE(expired_at,'')";
    }
    return "''";
  }

  private static String optionalTextExpr(Set<String> cols, String column) {
    return cols.contains(column) ? "COALESCE(" + column + ",'')" : "''";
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
