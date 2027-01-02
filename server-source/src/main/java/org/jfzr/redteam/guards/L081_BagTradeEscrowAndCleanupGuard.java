// 【模块职责】在既有 SQLite 写事务内拦截处于活跃交易托管中的具体背包物品存仓/丢弃/整理，并在丢弃删除时原子清理 pending_reidentify_options。
// 【上游入口与下游输出】供 BankService.putItemWithSnapshot、InventoryActionDao.remove 与 rearrange 1 行接线；查 p12_trade_escrow/trade_sessions/trade_escrow_items，删 pending_reidentify_options。
// 【线程模型与不变量】复用调用方 BEGIN IMMEDIATE 连接，不新开连接/事务、不吞异常；仅拦截具体托管 inventory_id/UID，不误伤同角色其它未托管物品；缺表安全放行。
// 【安全修改指南（供人类与轻量 AI 阅读）】调整托管状态集合或匹配规则后，运行 org.jfzr.redteam.race.L081_BagTradeBypassTest 验证 POC3A/3B/3C 与 32 线程并发压测。

package org.jfzr.redteam.guards;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.Objects;
import org.jfzr.economy.TradeModels;

/**
 * Zero-conflict defense capsule for L081 bag trade-escrow bypass and pending-reidentify orphan
 * cleanup.
 *
 * <p>All database operations execute on the caller's existing SQLite {@code BEGIN IMMEDIATE}
 * transaction connection without opening nested connections or transactions.
 */
public final class L081_BagTradeEscrowAndCleanupGuard {
  private static final String SQL_P12_ACTIVE_ESCROW =
      "SELECT trade_id, initiator_id, partner_id, items_a, items_b, state "
          + "FROM p12_trade_escrow "
          + "WHERE (initiator_id = ? OR partner_id = ?) "
          + "AND UPPER(TRIM(state)) IN ('OPEN', 'ESCROW', 'LOCKED')";

  private static final String SQL_LIVE_TRADE_HELD_WITH_SESSION =
      "SELECT s.trade_id, s.status "
          + "FROM trade_escrow_items e "
          + "JOIN trade_sessions s ON s.trade_id = e.trade_id "
          + "WHERE e.owner_id = ? "
          + "AND UPPER(TRIM(e.state)) = 'HELD' "
          + "AND UPPER(TRIM(s.status)) IN ('OPEN', 'ESCROW', 'LOCKED', 'FIRST_CONFIRMED') "
          + "AND (e.item_uid = ? OR e.origin_uid = ? OR e.item_uid = ? OR e.origin_uid = ?) "
          + "LIMIT 1";

  private static final String SQL_LIVE_TRADE_HELD_ONLY =
      "SELECT trade_id, state "
          + "FROM trade_escrow_items "
          + "WHERE owner_id = ? "
          + "AND UPPER(TRIM(state)) = 'HELD' "
          + "AND (item_uid = ? OR origin_uid = ? OR item_uid = ? OR origin_uid = ?) "
          + "LIMIT 1";

  private static final String SQL_DELETE_PENDING_REIDENTIFY =
      "DELETE FROM pending_reidentify_options WHERE character_id = ? AND instance_id = ?";

  private L081_BagTradeEscrowAndCleanupGuard() {}

  /**
   * Rejects bank deposit, discard, or inventory sort if the specific {@code inventoryId} (or its
   * canonical 64-bit serial UID) is currently referenced by an active trade escrow in {@code
   * p12_trade_escrow} ({@code OPEN}/{@code ESCROW}/{@code LOCKED}) or {@code trade_sessions} +
   * {@code trade_escrow_items} ({@code HELD}).
   *
   * <p>Items in the same character's bag that are not part of an active trade escrow are allowed
   * through without interference.
   */
  public static void assertNotInActiveTrade(
      Connection conn, long characterId, long inventoryId) throws SQLException {
    String conflict = findActiveTradeConflict(conn, characterId, inventoryId);
    if (conflict != null) {
      throw new IllegalStateException(conflict);
    }
  }

  /**
   * Returns {@code true} if the specific {@code inventoryId} is currently escrowed in an active
   * {@code p12_trade_escrow} or {@code trade_sessions} trade.
   */
  public static boolean isInActiveTrade(
      Connection conn, long characterId, long inventoryId) throws SQLException {
    return findActiveTradeConflict(conn, characterId, inventoryId) != null;
  }

  /**
   * Atomically deletes any {@code pending_reidentify_options} row belonging to {@code
   * (characterId, inventoryId)} inside the caller's discard write transaction.
   *
   * @return number of deleted rows (0 when none existed or table is absent)
   */
  public static int cleanupPendingReidentifyOnDiscard(
      Connection conn, long characterId, long inventoryId) throws SQLException {
    validateTarget(conn, characterId, inventoryId);
    if (!TradeModels.tableExists(conn, "pending_reidentify_options")) {
      return 0;
    }
    try (PreparedStatement stmt = conn.prepareStatement(SQL_DELETE_PENDING_REIDENTIFY)) {
      stmt.setLong(1, characterId);
      stmt.setLong(2, inventoryId);
      return stmt.executeUpdate();
    }
  }

  private static String findActiveTradeConflict(
      Connection conn, long characterId, long inventoryId) throws SQLException {
    validateTarget(conn, characterId, inventoryId);
    long canonicalUid = resolveCanonicalUid(conn, characterId, inventoryId);
    String p12Conflict = findP12TradeEscrowConflict(conn, characterId, inventoryId, canonicalUid);
    if (p12Conflict != null) {
      return p12Conflict;
    }
    return findTradeSessionEscrowConflict(conn, characterId, inventoryId, canonicalUid);
  }

  private static void validateTarget(Connection conn, long characterId, long inventoryId) {
    Objects.requireNonNull(conn, "conn");
    if (characterId <= 0L || inventoryId <= 0L) {
      throw new IllegalArgumentException(
          "Invalid trade guard target: characterId=" + characterId + ", inventoryId=" + inventoryId);
    }
  }

  private static long resolveCanonicalUid(Connection conn, long characterId, long inventoryId)
      throws SQLException {
    if (!TradeModels.tableExists(conn, "character_inventory")
        || !TradeModels.columnExists(conn, "character_inventory", "item_serial")) {
      return inventoryId;
    }
    boolean hasHi = TradeModels.columnExists(conn, "character_inventory", "item_serial_hi");
    String sql =
        "SELECT COALESCE(item_serial, 0), "
            + (hasHi ? "COALESCE(item_serial_hi, 0)" : "0")
            + " FROM character_inventory WHERE id = ? AND character_id = ? LIMIT 1";
    try (PreparedStatement stmt = conn.prepareStatement(sql)) {
      stmt.setLong(1, inventoryId);
      stmt.setLong(2, characterId);
      try (ResultSet rows = stmt.executeQuery()) {
        if (!rows.next()) {
          return inventoryId;
        }
        long serial = (rows.getLong(2) << 32) | (rows.getLong(1) & 0xFFFFFFFFL);
        return serial == 0L ? inventoryId : serial;
      }
    }
  }

  private static String findP12TradeEscrowConflict(
      Connection conn, long characterId, long inventoryId, long canonicalUid) throws SQLException {
    if (!TradeModels.tableExists(conn, "p12_trade_escrow")) {
      return null;
    }
    String invToken = Long.toString(inventoryId);
    String uidToken = canonicalUid == inventoryId ? null : Long.toString(canonicalUid);
    try (PreparedStatement stmt = conn.prepareStatement(SQL_P12_ACTIVE_ESCROW)) {
      stmt.setLong(1, characterId);
      stmt.setLong(2, characterId);
      try (ResultSet rows = stmt.executeQuery()) {
        while (rows.next()) {
          String conflict =
              matchP12Row(rows, characterId, inventoryId, invToken, uidToken);
          if (conflict != null) {
            return conflict;
          }
        }
      }
    }
    return null;
  }

  private static String matchP12Row(
      ResultSet rows, long characterId, long inventoryId, String invToken, String uidToken)
      throws SQLException {
    long initiatorId = rows.getLong(2);
    long partnerId = rows.getLong(3);
    boolean inA = initiatorId == characterId && csvContainsAny(rows.getString(4), invToken, uidToken);
    boolean inB = partnerId == characterId && csvContainsAny(rows.getString(5), invToken, uidToken);
    if (!inA && !inB) {
      return null;
    }
    return "Item is locked in active p12_trade_escrow: characterId="
        + characterId
        + ", inventoryId="
        + inventoryId
        + ", tradeId="
        + rows.getString(1)
        + ", state="
        + rows.getString(6);
  }

  private static String findTradeSessionEscrowConflict(
      Connection conn, long characterId, long inventoryId, long canonicalUid) throws SQLException {
    if (!TradeModels.tableExists(conn, "trade_escrow_items")) {
      return null;
    }
    boolean hasSessions = TradeModels.tableExists(conn, "trade_sessions");
    String sql = hasSessions ? SQL_LIVE_TRADE_HELD_WITH_SESSION : SQL_LIVE_TRADE_HELD_ONLY;
    try (PreparedStatement stmt = conn.prepareStatement(sql)) {
      stmt.setLong(1, characterId);
      stmt.setLong(2, inventoryId);
      stmt.setLong(3, inventoryId);
      stmt.setLong(4, canonicalUid);
      stmt.setLong(5, canonicalUid);
      try (ResultSet rows = stmt.executeQuery()) {
        if (!rows.next()) {
          return null;
        }
        return "Item is held in active trade_sessions escrow: characterId="
            + characterId
            + ", inventoryId="
            + inventoryId
            + ", tradeId="
            + rows.getString(1)
            + ", status="
            + rows.getString(2);
      }
    }
  }

  private static boolean csvContainsAny(String csv, String firstToken, String secondToken) {
    if (csv == null || csv.isBlank()) {
      return false;
    }
    int len = csv.length();
    int start = 0;
    while (start <= len) {
      int comma = csv.indexOf(',', start);
      int end = comma < 0 ? len : comma;
      String token = csv.substring(start, end).trim();
      if (!token.isEmpty()
          && (token.equals(firstToken) || (secondToken != null && token.equals(secondToken)))) {
        return true;
      }
      if (comma < 0) {
        break;
      }
      start = comma + 1;
    }
    return false;
  }
}
