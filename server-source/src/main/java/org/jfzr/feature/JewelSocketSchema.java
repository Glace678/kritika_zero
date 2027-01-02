// 【模块职责】管理物品变换领域增量表 p12_item_jewel_sockets 的独立事务建表、缓存与库存/双孔 SQL 读写。
// 【上游入口与下游输出】供 JewelSocketService 在业务写事务前提交 DDL，并在业务事务内原子读写库存与双孔状态。
// 【线程模型与不变量】按 Database 实例加锁；仅在 runAtomic 正常提交后标记就绪，业务回滚不撤销建表。
// 【安全修改指南（供人类与轻量 AI 阅读）】新增表须保持幂等 DDL；改后运行 JewelSocketServiceRegression 验证首写回滚。

package org.jfzr.feature;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Optional;
import java.util.WeakHashMap;
import org.jfzr.data.Database;
import org.jfzr.data.dao.P12WaveStateDao;
import org.jfzr.data.dao.P12WaveStateDao.BusinessRejectionException;
import org.jfzr.economy.TradeModels;

final class JewelSocketSchema {
  private static final int MAX_STACK_COUNT = 9999;
  private static final OutputItemMetadata DEFAULT_OUTPUT_METADATA =
      new OutputItemMetadata(0L, "RARE");
  private static final String JEWEL_SOCKETS_DDL =
      "CREATE TABLE IF NOT EXISTS p12_item_jewel_sockets ("
          + "character_id INTEGER NOT NULL,"
          + "item_row_id INTEGER NOT NULL,"
          + "socket_count INTEGER NOT NULL DEFAULT 0 CHECK(socket_count BETWEEN 0 AND 2),"
          + "primary_socket_shape_id TEXT NOT NULL DEFAULT '',"
          + "secondary_socket_shape_id TEXT NOT NULL DEFAULT '',"
          + "primary_jewel_id TEXT NOT NULL DEFAULT '',"
          + "secondary_jewel_id TEXT NOT NULL DEFAULT '',"
          + "updated_at INTEGER NOT NULL,"
          + "PRIMARY KEY (character_id, item_row_id))";

  private static final WeakHashMap<Database, JewelSocketSchema> GUARDS = new WeakHashMap<>();
  private volatile boolean jewelCommitted;

  record InventoryItemRow(
      long id, int tab, int slotIndex, String itemId, int stackCount, String expireTime) {}

  private record OutputItemMetadata(long itemRowId, String grade) {}

  private JewelSocketSchema() {}

  static void ensureJewelSchema(P12WaveStateDao stateDao) {
    if (stateDao == null || stateDao.database() == null) {
      throw new IllegalArgumentException("stateDao and database must not be null");
    }
    JewelSocketSchema guard = forDatabase(stateDao.database());
    if (!guard.jewelCommitted) {
      guard.commitJewelSchemaOnce(stateDao);
    }
  }

  private static synchronized JewelSocketSchema forDatabase(Database database) {
    return GUARDS.computeIfAbsent(database, ignored -> new JewelSocketSchema());
  }

  private synchronized void commitJewelSchemaOnce(P12WaveStateDao stateDao) {
    if (this.jewelCommitted) {
      return;
    }
    stateDao.runAtomic(
        true,
        connection -> {
          createJewelTable(connection);
          return null;
        });
    this.jewelCommitted = true;
  }

  static void createJewelTable(Connection connection) throws SQLException {
    try (Statement statement = connection.createStatement()) {
      statement.execute(JEWEL_SOCKETS_DDL);
    }
  }

  static Optional<JewelSocketService.ItemSocketState> readSocketState(
      Connection conn, int characterId, long itemRowId) throws SQLException {
    String sql =
        "SELECT socket_count, primary_socket_shape_id, secondary_socket_shape_id, "
            + "primary_jewel_id, secondary_jewel_id, updated_at "
            + "FROM p12_item_jewel_sockets WHERE character_id = ? AND item_row_id = ?";
    try (PreparedStatement query = conn.prepareStatement(sql)) {
      query.setInt(1, characterId);
      query.setLong(2, itemRowId);
      try (ResultSet rows = query.executeQuery()) {
        if (!rows.next()) {
          return Optional.empty();
        }
        return Optional.of(
            new JewelSocketService.ItemSocketState(
                characterId, itemRowId, rows.getInt(1),
                rows.getString(2), rows.getString(3),
                rows.getString(4), rows.getString(5), rows.getLong(6)));
      }
    }
  }

  static Map<Long, JewelSocketService.ItemSocketState> readAllSocketStates(
      Connection conn, int characterId) throws SQLException {
    if (conn == null || characterId <= 0 || !TradeModels.tableExists(conn, "p12_item_jewel_sockets")) {
      return Map.of();
    }
    String sql =
        "SELECT item_row_id, socket_count, primary_socket_shape_id, secondary_socket_shape_id, "
            + "primary_jewel_id, secondary_jewel_id, updated_at "
            + "FROM p12_item_jewel_sockets WHERE character_id = ? ORDER BY item_row_id ASC";
    LinkedHashMap<Long, JewelSocketService.ItemSocketState> result = new LinkedHashMap<>();
    try (PreparedStatement query = conn.prepareStatement(sql)) {
      query.setInt(1, characterId);
      try (ResultSet rows = query.executeQuery()) {
        while (rows.next()) {
          long rowId = rows.getLong(1);
          result.put(
              rowId,
              new JewelSocketService.ItemSocketState(
                  characterId, rowId, rows.getInt(2),
                  rows.getString(3), rows.getString(4),
                  rows.getString(5), rows.getString(6), rows.getLong(7)));
        }
      }
    }
    return Collections.unmodifiableMap(result);
  }

  static Optional<JewelSocketService.ItemSocketState> readSocketStateByRowId(
      Connection conn, long itemRowId) throws SQLException {
    if (conn == null || itemRowId <= 0L || !TradeModels.tableExists(conn, "p12_item_jewel_sockets")) {
      return Optional.empty();
    }
    String sql =
        "SELECT character_id, socket_count, primary_socket_shape_id, secondary_socket_shape_id, "
            + "primary_jewel_id, secondary_jewel_id, updated_at "
            + "FROM p12_item_jewel_sockets WHERE item_row_id = ? LIMIT 1";
    try (PreparedStatement query = conn.prepareStatement(sql)) {
      query.setLong(1, itemRowId);
      try (ResultSet rows = query.executeQuery()) {
        if (!rows.next()) {
          return Optional.empty();
        }
        return Optional.of(
            new JewelSocketService.ItemSocketState(
                rows.getInt(1), itemRowId, rows.getInt(2),
                rows.getString(3), rows.getString(4),
                rows.getString(5), rows.getString(6), rows.getLong(7)));
      }
    }
  }

  static void upsertSocketState(
      Connection conn, int characterId, long itemRowId, int socketCount,
      String primaryShape, String secondaryShape, String primaryJewel, String secondaryJewel)
      throws SQLException {
    String sql =
        "INSERT INTO p12_item_jewel_sockets "
            + "(character_id, item_row_id, socket_count, primary_socket_shape_id, "
            + "secondary_socket_shape_id, primary_jewel_id, secondary_jewel_id, updated_at) "
            + "VALUES (?, ?, ?, ?, ?, ?, ?, ?) "
            + "ON CONFLICT(character_id, item_row_id) DO UPDATE SET "
            + "socket_count = excluded.socket_count, "
            + "primary_socket_shape_id = excluded.primary_socket_shape_id, "
            + "secondary_socket_shape_id = excluded.secondary_socket_shape_id, "
            + "primary_jewel_id = excluded.primary_jewel_id, "
            + "secondary_jewel_id = excluded.secondary_jewel_id, "
            + "updated_at = excluded.updated_at";
    try (PreparedStatement upsert = conn.prepareStatement(sql)) {
      upsert.setInt(1, characterId);
      upsert.setLong(2, itemRowId);
      upsert.setInt(3, socketCount);
      upsert.setString(4, primaryShape);
      upsert.setString(5, secondaryShape);
      upsert.setString(6, primaryJewel);
      upsert.setString(7, secondaryJewel);
      upsert.setLong(8, System.currentTimeMillis());
      if (upsert.executeUpdate() != 1) {
        throw new BusinessRejectionException("Socket state upsert not applied");
      }
    }
  }

  static InventoryItemRow loadOwnedItem(
      Connection conn, int characterId, int tab, int slot, boolean requireUnequipped)
      throws SQLException {
    return loadOwnedItem(conn, characterId, tab, slot, requireUnequipped, false);
  }

  static InventoryItemRow loadOwnedItem(
      Connection conn, int characterId, int tab, int slot,
      boolean requireUnequipped, boolean requirePermanent)
      throws SQLException {
    boolean hasTab = StockLedgerRows.hasColumn(conn, "character_inventory", "tab");
    boolean hasExpire = StockLedgerRows.hasColumn(conn, "character_inventory", "expire_time");
    String expireCol = hasExpire ? ", expire_time" : ", NULL";
    String tabFilter = hasTab ? "AND tab = ? " : "";
    String eqFilter = requireUnequipped ? "AND equipped = 0 " : "";
    String sql = "SELECT id, item_id, stack_count" + expireCol
        + " FROM character_inventory WHERE character_id = ? " + tabFilter
        + "AND slot_index = ? " + eqFilter + "LIMIT 2";
    try (PreparedStatement query = conn.prepareStatement(sql)) {
      int idx = 1;
      query.setInt(idx++, characterId);
      if (hasTab) {
        query.setInt(idx++, tab);
      }
      query.setInt(idx, slot);
      try (ResultSet rows = query.executeQuery()) {
        if (!rows.next()) {
          throw new BusinessRejectionException("Item not found in inventory");
        }
        int resolvedTab = hasTab ? tab : 0;
        InventoryItemRow row = new InventoryItemRow(
            rows.getLong(1), resolvedTab, slot, rows.getString(2), rows.getInt(3), rows.getString(4));
        if (rows.next() || row.stackCount() < 1 || isExpired(row.expireTime())) {
          throw new BusinessRejectionException("Ambiguous, empty, or expired inventory item");
        }
        if (requirePermanent && row.expireTime() != null && !row.expireTime().isBlank()) {
          throw new BusinessRejectionException("Time-limited inventory item is not permitted");
        }
        if (!requireUnequipped) {
          verifyEquipmentCatalogIfPresent(conn, row.itemId());
        }
        return row;
      }
    }
  }

  private static void verifyEquipmentCatalogIfPresent(Connection conn, String itemId)
      throws SQLException {
    if (!TradeModels.tableExists(conn, "ItemInfo")
        || !TradeModels.columnExists(conn, "ItemInfo", "InventoryTab")
        || !TradeModels.columnExists(conn, "ItemInfo", "EquipInfo_EquipPart")) {
      return;
    }
    String sql =
        "SELECT 1 FROM ItemInfo WHERE Id = ? "
            + "AND InventoryTab = 'EQUIPMENT_TAB' "
            + "AND COALESCE(EquipInfo_EquipPart, '') <> '' LIMIT 1";
    try (PreparedStatement query = conn.prepareStatement(sql)) {
      query.setString(1, itemId);
      try (ResultSet rows = query.executeQuery()) {
        if (!rows.next()) {
          throw new BusinessRejectionException("Target item is not catalog equipment");
        }
      }
    }
  }

  static void consumeStackAtomic(
      Connection conn, int characterId, long rowId, int currentStack, int count) throws SQLException {
    if (count <= 0 || currentStack < count) {
      throw new BusinessRejectionException("Insufficient item stack");
    }
    String sql = currentStack == count
        ? "DELETE FROM character_inventory WHERE id = ? AND character_id = ? AND equipped = 0 AND stack_count = ?"
        : "UPDATE character_inventory SET stack_count = stack_count - ? WHERE id = ? AND character_id = ? AND equipped = 0 AND stack_count >= ?";
    try (PreparedStatement stmt = conn.prepareStatement(sql)) {
      int idx = 1;
      if (currentStack != count) {
        stmt.setInt(idx++, count);
      }
      stmt.setLong(idx++, rowId);
      stmt.setInt(idx++, characterId);
      stmt.setInt(idx, count);
      if (stmt.executeUpdate() != 1) {
        throw new BusinessRejectionException("Concurrent stack mutation conflict");
      }
    }
  }

  static P12StockSaveBridge.InventorySlotSync grantOutputJewelInTx(
      Connection conn, int characterId, String itemId, int count, int targetTab) throws SQLException {
    int grantCount = Math.max(1, count);
    boolean hasTab = StockLedgerRows.hasColumn(conn, "character_inventory", "tab");
    int effectiveTab = hasTab ? targetTab : 0;
    P12StockSaveBridge.InventorySlotSync stacked =
        tryStackExistingJewelInTx(conn, characterId, itemId, grantCount, effectiveTab, hasTab);
    if (stacked != null) {
      return stacked;
    }
    OutputItemMetadata metadata = resolveOutputItemMetadata(conn, itemId);
    StockInventoryTransactions.GrantedItem granted =
        StockInventoryTransactions.grantInventoryItemWithSlotInTx(
            conn,
            characterId,
            itemId,
            metadata.itemRowId(),
            metadata.grade(),
            grantCount,
            targetTab,
            0);
    return new P12StockSaveBridge.InventorySlotSync(granted.tab(), granted.slot(), grantCount);
  }

  private static OutputItemMetadata resolveOutputItemMetadata(Connection conn, String itemId)
      throws SQLException {
    if (!TradeModels.tableExists(conn, "ItemInfo")
        || !TradeModels.columnExists(conn, "ItemInfo", "row_id")
        || !TradeModels.columnExists(conn, "ItemInfo", "Id")
        || !TradeModels.columnExists(conn, "ItemInfo", "Grade")) {
      return DEFAULT_OUTPUT_METADATA;
    }
    String sql = "SELECT row_id, Grade FROM ItemInfo WHERE Id = ? ORDER BY row_id ASC LIMIT 1";
    try (PreparedStatement query = conn.prepareStatement(sql)) {
      query.setString(1, itemId);
      try (ResultSet rows = query.executeQuery()) {
        if (!rows.next()) {
          throw new BusinessRejectionException("Output jewel not found in ItemInfo: " + itemId);
        }
        long itemRowId = rows.getLong(1);
        String grade = rows.getString(2);
        if (itemRowId <= 0L || grade == null || grade.isBlank()) {
          throw new BusinessRejectionException("Invalid ItemInfo metadata for output jewel: " + itemId);
        }
        return new OutputItemMetadata(itemRowId, grade.trim());
      }
    }
  }

  private static P12StockSaveBridge.InventorySlotSync tryStackExistingJewelInTx(
      Connection conn, int characterId, String itemId, int count, int targetTab, boolean hasTab)
      throws SQLException {
    boolean hasExpire = StockLedgerRows.hasColumn(conn, "character_inventory", "expire_time");
    String tabFilter = hasTab ? "AND tab = ? " : "";
    String expireFilter = hasExpire ? "AND COALESCE(expire_time, '') = '' " : "";
    String selectSql = "SELECT id, slot_index FROM character_inventory WHERE character_id = ? " + tabFilter
        + "AND item_id = ? AND equipped = 0 AND slot_index >= 0 " + expireFilter
        + "AND stack_count + ? <= ? ORDER BY slot_index ASC LIMIT 1";
    long rowId = -1L;
    int slotIndex = -1;
    try (PreparedStatement query = conn.prepareStatement(selectSql)) {
      int idx = 1;
      query.setInt(idx++, characterId);
      if (hasTab) {
        query.setInt(idx++, targetTab);
      }
      query.setString(idx++, itemId);
      query.setInt(idx++, count);
      query.setInt(idx, MAX_STACK_COUNT);
      try (ResultSet rows = query.executeQuery()) {
        if (rows.next()) {
          rowId = rows.getLong(1);
          slotIndex = rows.getInt(2);
        }
      }
    }
    if (rowId <= 0L) {
      return null;
    }
    String updateSql = "UPDATE character_inventory SET stack_count = stack_count + ? "
        + "WHERE id = ? AND character_id = ? AND equipped = 0 AND slot_index >= 0 " + expireFilter
        + "AND stack_count + ? <= ?";
    try (PreparedStatement update = conn.prepareStatement(updateSql)) {
      update.setInt(1, count);
      update.setLong(2, rowId);
      update.setInt(3, characterId);
      update.setInt(4, count);
      update.setInt(5, MAX_STACK_COUNT);
      return update.executeUpdate() == 1
          ? new P12StockSaveBridge.InventorySlotSync(targetTab, slotIndex, count)
          : null;
    }
  }

  static boolean hasStockTables(P12WaveStateDao stateDao) {
    try (Connection connection = stateDao.database().open()) {
      return TradeModels.tableExists(connection, "game_character")
          && TradeModels.tableExists(connection, "character_inventory");
    } catch (SQLException failure) {
      return false;
    }
  }

  private static boolean isExpired(String expireTime) {
    if (expireTime == null || expireTime.isBlank()) {
      return false;
    }
    String trimmed = expireTime.trim();
    try {
      return Instant.parse(trimmed).isBefore(Instant.now());
    } catch (Exception ignored) {
      try {
        Instant parsed = LocalDateTime.parse(trimmed.replace(' ', 'T')).toInstant(ZoneOffset.UTC);
        return parsed.isBefore(Instant.now());
      } catch (Exception invalidFormat) {
        return true;
      }
    }
  }
}
