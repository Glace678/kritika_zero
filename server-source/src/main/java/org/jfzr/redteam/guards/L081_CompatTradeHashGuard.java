/* 【模块职责】为 Compat 交易提供全态交易互斥锁、完整附魔/扩展快照 SHA-256 摘要与持久化 fail-closed 校验胶囊。
 * 【上下游】供 EnhanceService/EnchantService/RepairAndOptionService/ReforgeDiceService 与 TradeSettlements/StockTradeSettlement 1 行接线调用。
 * 【线程模型与不变量】所有方法仅复用调用方传入的同一 SQLite Connection，不另开连接；只读校验绝不建表且缺哈希一律 fail-closed 拒单。
 * 【修改指南】变更摘要字段或状态集后运行 L081_CompatTradeHashRaceTest 验证四重绕过阻断与回滚无脏锁。
 */
package org.jfzr.redteam.guards;

import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.stream.Collectors;
import org.jfzr.data.dao.P12WaveStateDao.BusinessRejectionException;
import org.jfzr.economy.TradeModels;
import org.jfzr.feature.P12SocialService.TradeEscrowState;

/** Zero-conflict defense capsule for Compat trade active-state lock and fail-closed snapshot hash. */
public final class L081_CompatTradeHashGuard {
  public static final String SNAPSHOT_HASH_TABLE = "l081_trade_snapshot_hash";
  private static final String DOMAIN_TAG = "JFZR-TRADE-SNAPSHOT-V2-L081";

  private static final String CREATE_HASH_TABLE_SQL =
      "CREATE TABLE IF NOT EXISTS l081_trade_snapshot_hash ("
          + "trade_id TEXT PRIMARY KEY, snapshot_hash TEXT NOT NULL, locked_at INTEGER NOT NULL)";

  private static final String CHECK_P12_ESCROW_SQL =
      "SELECT 1 FROM p12_trade_escrow WHERE state IN ('OPEN','ESCROW','LOCKED') "
          + "AND (initiator_id = ? OR partner_id = ?) LIMIT 1";

  private static final String UPSERT_HASH_SQL =
      "INSERT INTO l081_trade_snapshot_hash (trade_id, snapshot_hash, locked_at) VALUES (?, ?, ?) "
          + "ON CONFLICT(trade_id) DO UPDATE SET "
          + "snapshot_hash = excluded.snapshot_hash, locked_at = excluded.locked_at";

  private static final String SELECT_HASH_SQL =
      "SELECT snapshot_hash FROM l081_trade_snapshot_hash WHERE trade_id = ?";

  private static final String DELETE_HASH_SQL =
      "DELETE FROM l081_trade_snapshot_hash WHERE trade_id = ?";

  private static final String UPSERT_LOCKED_ESCROW_SQL =
      "INSERT INTO p12_trade_escrow (trade_id, initiator_id, partner_id, gold_a, gold_b, dia_a, "
          + "dia_b, items_a, items_b, state, updated_at) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, 'LOCKED', ?) "
          + "ON CONFLICT(trade_id) DO UPDATE SET partner_id = excluded.partner_id, "
          + "gold_a = excluded.gold_a, gold_b = excluded.gold_b, dia_a = excluded.dia_a, "
          + "dia_b = excluded.dia_b, items_a = excluded.items_a, items_b = excluded.items_b, "
          + "state = 'LOCKED', updated_at = excluded.updated_at";

  private static final String[][] EXT_META_QUERIES = {
      {"p12_item_jewel_sockets",
          "SELECT socket_count,primary_socket_shape_id,secondary_socket_shape_id,"
              + "primary_jewel_id,secondary_jewel_id FROM p12_item_jewel_sockets "
              + "WHERE item_row_id=? AND character_id=?"},
      {"p12_item_star_engrave",
          "SELECT star_level FROM p12_item_star_engrave WHERE item_row_id=? AND character_id=?"},
      {"p12_item_star_engrave_pieces",
          "SELECT piece_slot,active,attempt_count FROM p12_item_star_engrave_pieces "
              + "WHERE item_row_id=? AND character_id=? ORDER BY piece_slot"},
      {"p12_base_status_state",
          "SELECT base_status_id,current_value,increase_steps,override_count,block_expiration_ms "
              + "FROM p12_base_status_state WHERE instance_id=? AND character_id=? "
              + "ORDER BY base_status_id"},
      {"p12_dice_reforge_state",
          "SELECT option_slot,event_option_id,reforge_count FROM p12_dice_reforge_state "
              + "WHERE instance_id=? AND character_id=? ORDER BY option_slot"},
      {"solo_enhance_blessing",
          "SELECT misses FROM solo_enhance_blessing WHERE instance_id=? AND character_id=?"},
  };

  private record ItemDigestRow(
      long rowId, long canonicalUid, String itemId, long itemRowId, String grade, int stackCount,
      int enhanceLevel, String optionChoice, String durabilityToken, int isBound,
      String expireTime, int equipped) {}

  private L081_CompatTradeHashGuard() {}

  public static void ensureSnapshotHashTable(Connection connection) throws SQLException {
    if (connection == null) {
      throw new IllegalArgumentException("Connection must not be null");
    }
    try (Statement stmt = connection.createStatement()) {
      stmt.execute(CREATE_HASH_TABLE_SQL);
    }
  }

  public static void assertNoActiveTrade(Connection connection, long characterId)
      throws SQLException {
    if (connection == null) {
      throw new IllegalArgumentException("Connection must not be null");
    }
    if (characterId <= 0L) {
      return;
    }
    if (TradeModels.tableExists(connection, "p12_trade_escrow")
        && existsForCharacter(connection, CHECK_P12_ESCROW_SQL, characterId)) {
      throw new IllegalArgumentException(
          "Active p12 trade escrow blocks gear mutation for character " + characterId);
    }
    String sessionCol = resolveTradeSessionStateColumn(connection);
    if (sessionCol == null) {
      return;
    }
    String sessionSql =
        "SELECT 1 FROM trade_sessions WHERE " + sessionCol
            + " IN ('PENDING','OPEN','FIRST_CONFIRMED') "
            + "AND (initiator_id = ? OR partner_id = ?) LIMIT 1";
    if (existsForCharacter(connection, sessionSql, characterId)) {
      throw new IllegalArgumentException(
          "Active trade session blocks gear mutation for character " + characterId);
    }
  }

  public static String computeFullSnapshotHash(
      Connection connection, TradeEscrowState state, Map<Long, Integer> quantities)
      throws SQLException {
    if (state == null) {
      throw new BusinessRejectionException("TradeEscrowState must not be null");
    }
    MessageDigest md = sha256();
    updateString(md, DOMAIN_TAG);
    updateString(md, state.tradeId());
    updateInt(md, state.initiatorId());
    updateInt(md, state.partnerId());
    updateLong(md, state.gold());
    updateLong(md, state.dia());
    updateLong(md, state.partnerGold());
    updateLong(md, state.partnerDia());
    boolean stockBacked = isStockBacked(connection, state.initiatorId(), state.partnerId());
    updateInt(md, stockBacked ? 1 : 0);
    hashSideItems(md, connection, "A", state.initiatorId(), state.itemsA(), quantities, stockBacked);
    hashSideItems(md, connection, "B", state.partnerId(), state.itemsB(), quantities, stockBacked);
    return HexFormat.of().formatHex(md.digest());
  }

  public static void lockAndPersistHashInTx(Connection connection, String tradeId, String hash)
      throws SQLException {
    if (connection == null || isBlank(tradeId) || isBlank(hash)) {
      throw new BusinessRejectionException("Invalid arguments for persisting locked snapshot hash");
    }
    if (!TradeModels.tableExists(connection, SNAPSHOT_HASH_TABLE)) {
      ensureSnapshotHashTable(connection);
    }
    try (PreparedStatement ps = connection.prepareStatement(UPSERT_HASH_SQL)) {
      ps.setString(1, tradeId);
      ps.setString(2, hash);
      ps.setLong(3, System.currentTimeMillis());
      ps.executeUpdate();
    }
  }

  public static void verifyLockedHashFailClosed(
      Connection connection, String tradeId, String actualHash) throws SQLException {
    if (connection == null || isBlank(tradeId) || isBlank(actualHash)) {
      throw new BusinessRejectionException("Missing snapshot hash verification parameters");
    }
    if (!TradeModels.tableExists(connection, SNAPSHOT_HASH_TABLE)) {
      throw new BusinessRejectionException(
          "Locked snapshot hash table missing for trade: " + tradeId);
    }
    String expectedHash = queryStoredHash(connection, tradeId);
    if (isBlank(expectedHash)) {
      throw new BusinessRejectionException("Locked snapshot hash missing for trade: " + tradeId);
    }
    if (!constantTimeEquals(expectedHash, actualHash)) {
      throw new BusinessRejectionException("Trade snapshot hash mismatch for trade: " + tradeId);
    }
  }

  public static void deleteLockedHashInTx(Connection connection, String tradeId)
      throws SQLException {
    if (connection == null || isBlank(tradeId)
        || !TradeModels.tableExists(connection, SNAPSHOT_HASH_TABLE)) {
      return;
    }
    try (PreparedStatement ps = connection.prepareStatement(DELETE_HASH_SQL)) {
      ps.setString(1, tradeId);
      ps.executeUpdate();
    }
  }

  public static String lockEscrowAndPersistHashInTx(
      Connection connection, TradeEscrowState lockedState, Map<Long, Integer> quantities)
      throws SQLException {
    if (connection == null || lockedState == null || isBlank(lockedState.tradeId())) {
      throw new BusinessRejectionException("Invalid arguments for atomic first-confirm lock");
    }
    String hash = computeFullSnapshotHash(connection, lockedState, quantities);
    if (TradeModels.tableExists(connection, "p12_trade_escrow")) {
      upsertLockedEscrowRow(connection, lockedState);
    }
    lockAndPersistHashInTx(connection, lockedState.tradeId(), hash);
    return hash;
  }

  private static void upsertLockedEscrowRow(Connection connection, TradeEscrowState state)
      throws SQLException {
    try (PreparedStatement ps = connection.prepareStatement(UPSERT_LOCKED_ESCROW_SQL)) {
      ps.setString(1, state.tradeId());
      ps.setInt(2, state.initiatorId());
      ps.setInt(3, state.partnerId());
      ps.setLong(4, Math.max(0L, state.gold()));
      ps.setLong(5, Math.max(0L, state.partnerGold()));
      ps.setLong(6, Math.max(0L, state.dia()));
      ps.setLong(7, Math.max(0L, state.partnerDia()));
      ps.setString(8, joinUids(state.itemsA()));
      ps.setString(9, joinUids(state.itemsB()));
      ps.setLong(10, System.currentTimeMillis());
      ps.executeUpdate();
    }
  }

  private static String resolveTradeSessionStateColumn(Connection connection) throws SQLException {
    if (!TradeModels.tableExists(connection, "trade_sessions")) {
      return null;
    }
    if (TradeModels.columnExists(connection, "trade_sessions", "status")) {
      return "status";
    }
    return TradeModels.columnExists(connection, "trade_sessions", "state") ? "state" : null;
  }

  private static boolean existsForCharacter(Connection conn, String sql, long characterId)
      throws SQLException {
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setLong(1, characterId);
      ps.setLong(2, characterId);
      try (ResultSet rs = ps.executeQuery()) {
        return rs.next();
      }
    }
  }

  private static String queryStoredHash(Connection conn, String tradeId) throws SQLException {
    try (PreparedStatement ps = conn.prepareStatement(SELECT_HASH_SQL)) {
      ps.setString(1, tradeId);
      try (ResultSet rs = ps.executeQuery()) {
        return rs.next() ? rs.getString(1) : null;
      }
    }
  }

  private static boolean isStockBacked(Connection conn, int partyA, int partyB)
      throws SQLException {
    if (conn == null
        || !TradeModels.tableExists(conn, "game_character")
        || !TradeModels.tableExists(conn, "character_inventory")) {
      return false;
    }
    return hasStockCharacter(conn, partyA) && hasStockCharacter(conn, partyB);
  }

  private static boolean hasStockCharacter(Connection conn, int characterId) throws SQLException {
    if (characterId <= 0) {
      return false;
    }
    try (PreparedStatement ps =
        conn.prepareStatement("SELECT 1 FROM game_character WHERE id = ? LIMIT 1")) {
      ps.setInt(1, characterId);
      try (ResultSet rs = ps.executeQuery()) {
        return rs.next();
      }
    }
  }

  private static void hashSideItems(
      MessageDigest md, Connection conn, String sideTag, int ownerId, Set<Long> uids,
      Map<Long, Integer> quantities, boolean stockBacked) throws SQLException {
    updateString(md, sideTag);
    List<Long> sorted = new ArrayList<>(uids == null ? Set.of() : uids);
    Collections.sort(sorted);
    updateInt(md, sorted.size());
    if (sorted.isEmpty()) {
      return;
    }
    Map<Long, ItemDigestRow> rows = stockBacked ? loadOwnerItemRows(conn, ownerId) : Map.of();
    for (long uid : sorted) {
      updateLong(md, uid);
      updateInt(md, quantities == null ? -1 : quantities.getOrDefault(uid, -1));
      if (!stockBacked) {
        continue;
      }
      ItemDigestRow row = rows.get(uid);
      if (row == null) {
        throw new BusinessRejectionException("Escrowed item UID missing in snapshot: " + uid);
      }
      hashItemRow(md, conn, ownerId, row);
    }
  }

  private static Map<Long, ItemDigestRow> loadOwnerItemRows(Connection conn, int ownerId)
      throws SQLException {
    Map<Long, ItemDigestRow> result = new HashMap<>();
    Set<Long> seen = new HashSet<>();
    try (PreparedStatement stmt = conn.prepareStatement(buildInventorySnapshotQuery(conn))) {
      stmt.setInt(1, ownerId);
      try (ResultSet rs = stmt.executeQuery()) {
        while (rs.next()) {
          ItemDigestRow row = readItemDigestRow(rs, seen);
          if (row.equipped() == 0) {
            result.put(row.canonicalUid(), row);
          }
        }
      }
    }
    return result;
  }

  private static String buildInventorySnapshotQuery(Connection conn) throws SQLException {
    String t = "character_inventory";
    return "SELECT id, item_serial, "
        + colOr(conn, t, "item_serial_hi", "COALESCE(item_serial_hi, 0)", "0") + ", "
        + colOr(conn, t, "item_id", "COALESCE(item_id, '')", "''") + ", "
        + colOr(conn, t, "item_row_id", "COALESCE(item_row_id, 0)", "0") + ", "
        + colOr(conn, t, "grade", "COALESCE(grade, '')", "''") + ", "
        + colOr(conn, t, "stack_count", "COALESCE(stack_count, 1)", "1") + ", "
        + colOr(conn, t, "enhance_level", "COALESCE(enhance_level, 0)", "0") + ", "
        + colOr(conn, t, "option_choice", "COALESCE(option_choice, '')", "''") + ", "
        + colOr(conn, t, "durability", "durability", "NULL") + ", "
        + colOr(conn, t, "is_bound", "COALESCE(is_bound, 0)", "0") + ", "
        + colOr(conn, t, "expire_time", "COALESCE(expire_time, '')", "''") + ", "
        + colOr(conn, t, "equipped", "COALESCE(equipped, 0)", "0")
        + " FROM character_inventory WHERE character_id = ?";
  }

  private static String colOr(
      Connection conn, String table, String col, String expr, String fallback) throws SQLException {
    return TradeModels.columnExists(conn, table, col) ? expr : fallback;
  }

  private static ItemDigestRow readItemDigestRow(ResultSet rs, Set<Long> seen) throws SQLException {
    long rowId = rs.getLong(1);
    long serial = (rs.getLong(3) << 32) | (rs.getLong(2) & 0xffffffffL);
    long uid = serial == 0L ? rowId : serial;
    if (!seen.add(uid)) {
      throw new BusinessRejectionException("Duplicate stock item identity");
    }
    String durability = rs.getObject(10) == null ? null : canonicalValue(rs.getDouble(10));
    return new ItemDigestRow(rowId, uid, rs.getString(4), rs.getLong(5), rs.getString(6),
        rs.getInt(7), rs.getInt(8), rs.getString(9), durability,
        rs.getInt(11), rs.getString(12), rs.getInt(13));
  }

  private static void hashItemRow(
      MessageDigest md, Connection conn, int ownerId, ItemDigestRow row) throws SQLException {
    updateLong(md, row.rowId());
    updateString(md, row.itemId());
    updateLong(md, row.itemRowId());
    updateString(md, row.grade());
    updateInt(md, row.stackCount());
    updateInt(md, row.enhanceLevel());
    updateString(md, row.optionChoice());
    updateString(md, row.durabilityToken());
    updateInt(md, row.isBound());
    updateString(md, row.expireTime());
    updateInt(md, row.equipped());
    hashFullEnchants(md, conn, ownerId, row.rowId());
    hashExtensionMetadata(md, conn, ownerId, row.rowId());
  }

  private static void hashFullEnchants(
      MessageDigest md, Connection conn, int ownerId, long rowId) throws SQLException {
    if (!TradeModels.tableExists(conn, "character_item_enchants")) {
      return;
    }
    updateString(md, "character_item_enchants");
    String t = "character_item_enchants";
    String sql = "SELECT slot_index, enchant_id, scroll_item_id, "
        + colOr(conn, t, "grade", "COALESCE(grade, '')", "''") + ", "
        + colOr(conn, t, "stat_key", "COALESCE(stat_key, '')", "''") + ", "
        + colOr(conn, t, "increase_type", "COALESCE(increase_type, '')", "''") + ", "
        + colOr(conn, t, "stat_value", "stat_value", "NULL") + ", "
        + colOr(conn, t, "relative_rate", "relative_rate", "NULL")
        + " FROM character_item_enchants WHERE inventory_id = ? AND character_id = ? "
        + "ORDER BY slot_index, enchant_id, scroll_item_id";
    try (PreparedStatement stmt = conn.prepareStatement(sql)) {
      stmt.setLong(1, rowId);
      stmt.setInt(2, ownerId);
      hashResultRows(md, stmt);
    }
  }

  private static void hashExtensionMetadata(
      MessageDigest md, Connection conn, int ownerId, long rowId) throws SQLException {
    for (String[] entry : EXT_META_QUERIES) {
      if (!TradeModels.tableExists(conn, entry[0])) {
        continue;
      }
      updateString(md, entry[0]);
      try (PreparedStatement stmt = conn.prepareStatement(entry[1])) {
        stmt.setLong(1, rowId);
        stmt.setInt(2, ownerId);
        hashResultRows(md, stmt);
      }
    }
    if (TradeModels.tableExists(conn, "equipment_instance_status")) {
      updateString(md, "equipment_instance_status");
      String sql = "SELECT kind,status_key,value,source FROM equipment_instance_status "
          + "WHERE instance_id=? ORDER BY kind,status_key";
      try (PreparedStatement stmt = conn.prepareStatement(sql)) {
        stmt.setLong(1, rowId);
        hashResultRows(md, stmt);
      }
    }
  }

  private static void hashResultRows(MessageDigest md, PreparedStatement stmt) throws SQLException {
    try (ResultSet rs = stmt.executeQuery()) {
      int cols = rs.getMetaData().getColumnCount();
      while (rs.next()) {
        updateInt(md, cols);
        for (int i = 1; i <= cols; i++) {
          updateString(md, canonicalValue(rs.getObject(i)));
        }
      }
    }
  }

  private static String canonicalValue(Object val) {
    if (val == null) {
      return null;
    }
    if (val instanceof Double || val instanceof Float) {
      double d = ((Number) val).doubleValue();
      return Long.toHexString(Double.doubleToLongBits(d == 0.0d ? 0.0d : d));
    }
    return String.valueOf(val);
  }

  private static String joinUids(Set<Long> uids) {
    if (uids == null || uids.isEmpty()) {
      return "";
    }
    return uids.stream().sorted().map(String::valueOf).collect(Collectors.joining(","));
  }

  private static boolean constantTimeEquals(String expectedHex, String actualHex) {
    return MessageDigest.isEqual(
        expectedHex.getBytes(StandardCharsets.UTF_8),
        actualHex.getBytes(StandardCharsets.UTF_8));
  }

  private static boolean isBlank(String value) {
    return value == null || value.isBlank();
  }

  private static MessageDigest sha256() {
    try {
      return MessageDigest.getInstance("SHA-256");
    } catch (NoSuchAlgorithmException impossible) {
      throw new IllegalStateException("SHA-256 unavailable", impossible);
    }
  }

  private static void updateInt(MessageDigest md, int value) {
    md.update(ByteBuffer.allocate(4).putInt(value).array());
  }

  private static void updateLong(MessageDigest md, long value) {
    md.update(ByteBuffer.allocate(8).putLong(value).array());
  }

  private static void updateString(MessageDigest md, String value) {
    if (value == null) {
      updateInt(md, -1);
      return;
    }
    byte[] bytes = value.getBytes(StandardCharsets.UTF_8);
    updateInt(md, bytes.length);
    md.update(bytes);
  }
}
