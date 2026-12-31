// 【模块职责】在既有 SQLite 写事务内拦截活跃交易/托管期内的并发丢弃与存仓，并对背包槽位执行 UID 强核对与同槽多行冲突检测。
// 【上游入口与下游输出】供 InventoryActionDao.remove、BankService.putItem/putGold 与 P12SocialService.dispatchLiveTradeOp 即插即用接入；只读查询交易/托管/背包表并在违规时抛出明确拒绝异常。
// 【线程模型与不变量】严格只读、不新开连接、不启停事务，依赖调用方 BEGIN IMMEDIATE 事务快照；放行 PENDING 邀请态与未建表空态，永不吞异常。
// 【安全修改指南（供人类与轻量 AI 阅读）】调整状态集合或 UID 规则后，运行 org.jfzr.redteam.race.TradeDoubleSpendRaceTest 验证边界与 32 线程 × 200 轮齐射。

package org.jfzr.redteam.guards;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.Objects;
import org.jfzr.economy.TradeModels;

/**
 * Production-grade zero-conflict defense capsule for L076 trade/slot TOCTOU isolation.
 *
 * <p>All database checks run strictly read-only on the caller's existing SQLite {@code BEGIN
 * IMMEDIATE} transaction connection so no nested transaction or lock upgrade occurs.
 */
public final class L076TradeSlotIsolationGuard {
  private static final int EXTENDED_PUT_ITEM_PAYLOAD_BYTES = 24;
  private static final int EXPECTED_UID_OFFSET = 16;

  private L076TradeSlotIsolationGuard() {}

  /**
   * Rejects inventory or bank mutations while the character participates in an active trade
   * ({@code OPEN} / {@code FIRST_CONFIRMED}) or holds any {@code HELD} trade escrow items or
   * currency.
   *
   * <p>{@code PENDING} trade invitations (not yet accepted into {@code OPEN}) and databases where
   * trade tables have not yet been initialized are safely allowed through.
   */
  public static void requireNoActiveTradeOrHeldEscrow(Connection conn, long characterId)
      throws SQLException {
    Objects.requireNonNull(conn, "connection");
    if (characterId <= 0L) {
      throw new IllegalArgumentException("Invalid character id: " + characterId);
    }
    String activeTradeId = findActiveTradeSession(conn, characterId);
    if (activeTradeId != null) {
      throw new IllegalStateException(
          "Active trade blocks inventory/bank mutation: characterId="
              + characterId
              + " source=trade_sessions tradeId="
              + activeTradeId);
    }
    String heldItemTradeId = findHeldEscrowItem(conn, characterId);
    if (heldItemTradeId != null) {
      throw new IllegalStateException(
          "Held trade item escrow blocks inventory/bank mutation: characterId="
              + characterId
              + " source=trade_escrow_items tradeId="
              + heldItemTradeId);
    }
    String heldCurrencyTradeId = findHeldEscrowCurrency(conn, characterId);
    if (heldCurrencyTradeId != null) {
      throw new IllegalStateException(
          "Held trade currency escrow blocks inventory/bank mutation: characterId="
              + characterId
              + " source=trade_escrow_currency tradeId="
              + heldCurrencyTradeId);
    }
  }

  /**
   * Verifies that {@code (characterId, tab, slotIndex)} has no duplicate unequipped rows and, when
   * {@code expectedUid > 0}, matches the canonical item UID ({@code item_serial}/{@code
   * item_serial_hi} or row {@code id}).
   *
   * @param tab either a tab code in {@code inventory_tab_map} (e.g. {@code "EQUIPMENT_TAB"}) or a
   *     non-negative numeric tab index string (e.g. {@code "0"})
   * @return the verified canonical item UID in that slot, or {@code 0L} when the slot is empty and
   *     {@code expectedUid == 0L}
   */
  public static long requireSlotUidMatch(
      Connection conn, long characterId, String tab, int slotIndex, long expectedUid)
      throws SQLException {
    Objects.requireNonNull(conn, "connection");
    if (tab == null || tab.isBlank()) {
      throw new IllegalArgumentException("Inventory tab is required");
    }
    int tabNumber = resolveTabNumber(conn, tab.trim());
    return requireSlotUidMatch(conn, characterId, tabNumber, slotIndex, expectedUid);
  }

  /**
   * Numeric-tab overload of {@link #requireSlotUidMatch(Connection, long, String, int, long)} for
   * callers such as {@code BankService.putItem} and {@code TradeTransactionService.putItem}.
   */
  public static long requireSlotUidMatch(
      Connection conn, long characterId, int tabNumber, int slotIndex, long expectedUid)
      throws SQLException {
    Objects.requireNonNull(conn, "connection");
    validateSlotArgs(characterId, tabNumber, slotIndex, expectedUid);
    if (!TradeModels.tableExists(conn, "character_inventory")) {
      if (expectedUid > 0L) {
        throw new IllegalStateException(
            "Inventory table missing while verifying expectedUid=" + expectedUid);
      }
      return 0L;
    }
    long actualUid = querySingleSlotUid(conn, characterId, tabNumber, slotIndex);
    if (actualUid == 0L) {
      if (expectedUid > 0L) {
        throw new IllegalStateException(
            "Slot is empty; expected item UID not found: characterId="
                + characterId
                + " tab="
                + tabNumber
                + " slot="
                + slotIndex
                + " expectedUid="
                + expectedUid);
      }
      return 0L;
    }
    if (expectedUid > 0L && actualUid != expectedUid) {
      throw new IllegalStateException(
          "Slot UID mismatch: characterId="
              + characterId
              + " tab="
              + tabNumber
              + " slot="
              + slotIndex
              + " expectedUid="
              + expectedUid
              + " actualUid="
              + actualUid);
    }
    return actualUid;
  }

  /**
   * Parses an optional 64-bit little-endian {@code expectedUid} appended to {@code
   * OP_TRADE_PUT_ITEM} (24-byte extended payload). Legacy 16-byte payloads return {@code 0L}.
   */
  public static long parseExpectedUid(byte[] body) {
    if (body == null || body.length < EXTENDED_PUT_ITEM_PAYLOAD_BYTES) {
      return 0L;
    }
    long uid = 0L;
    for (int i = 0; i < 8; i++) {
      uid |= (body[EXPECTED_UID_OFFSET + i] & 0xFFL) << (i * 8);
    }
    if (uid < 0L) {
      throw new IllegalArgumentException("Invalid negative expectedUid in trade payload");
    }
    return uid;
  }

  private static void validateSlotArgs(
      long characterId, int tabNumber, int slotIndex, long expectedUid) {
    if (characterId <= 0L) {
      throw new IllegalArgumentException("Invalid character id: " + characterId);
    }
    if (tabNumber < 0) {
      throw new IllegalArgumentException("Invalid inventory tab: " + tabNumber);
    }
    if (slotIndex < 0) {
      throw new IllegalArgumentException("Invalid inventory slot: " + slotIndex);
    }
    if (expectedUid < 0L) {
      throw new IllegalArgumentException("Invalid expected item UID: " + expectedUid);
    }
  }

  private static String findActiveTradeSession(Connection conn, long characterId)
      throws SQLException {
    if (!TradeModels.tableExists(conn, "trade_sessions")) {
      return null;
    }
    String sql =
        "SELECT trade_id FROM trade_sessions "
            + "WHERE (initiator_id=? OR partner_id=?) "
            + "AND status IN ('OPEN','FIRST_CONFIRMED') LIMIT 1";
    try (PreparedStatement stmt = conn.prepareStatement(sql)) {
      stmt.setLong(1, characterId);
      stmt.setLong(2, characterId);
      try (ResultSet rows = stmt.executeQuery()) {
        return rows.next() ? rows.getString(1) : null;
      }
    }
  }

  private static String findHeldEscrowItem(Connection conn, long characterId) throws SQLException {
    if (!TradeModels.tableExists(conn, "trade_escrow_items")) {
      return null;
    }
    String sql =
        "SELECT trade_id FROM trade_escrow_items WHERE owner_id=? AND state='HELD' LIMIT 1";
    return queryFirstString(conn, sql, characterId);
  }

  private static String findHeldEscrowCurrency(Connection conn, long characterId)
      throws SQLException {
    if (!TradeModels.tableExists(conn, "trade_escrow_currency")) {
      return null;
    }
    String sql =
        "SELECT trade_id FROM trade_escrow_currency WHERE owner_id=? AND state='HELD' LIMIT 1";
    return queryFirstString(conn, sql, characterId);
  }

  private static String queryFirstString(Connection conn, String sql, long characterId)
      throws SQLException {
    try (PreparedStatement stmt = conn.prepareStatement(sql)) {
      stmt.setLong(1, characterId);
      try (ResultSet rows = stmt.executeQuery()) {
        return rows.next() ? rows.getString(1) : null;
      }
    }
  }

  private static int resolveTabNumber(Connection conn, String tab) throws SQLException {
    Integer parsed = tryParseNonNegativeInt(tab);
    if (parsed != null) {
      return parsed;
    }
    if (!TradeModels.tableExists(conn, "inventory_tab_map")) {
      throw new IllegalArgumentException("Unknown inventory tab (inventory_tab_map missing): " + tab);
    }
    String sql = "SELECT tab_value FROM inventory_tab_map WHERE code=? AND code<>'PENDING' LIMIT 1";
    try (PreparedStatement stmt = conn.prepareStatement(sql)) {
      stmt.setString(1, tab);
      try (ResultSet rows = stmt.executeQuery()) {
        if (!rows.next()) {
          throw new IllegalArgumentException("Unknown inventory tab: " + tab);
        }
        return rows.getInt(1);
      }
    }
  }

  private static Integer tryParseNonNegativeInt(String value) {
    if (value.isEmpty() || value.length() > 9) {
      return null;
    }
    for (int i = 0; i < value.length(); i++) {
      char ch = value.charAt(i);
      if (ch < '0' || ch > '9') {
        return null;
      }
    }
    return Integer.parseInt(value);
  }

  private static long querySingleSlotUid(
      Connection conn, long characterId, int tabNumber, int slotIndex) throws SQLException {
    boolean hasSerialHi = TradeModels.columnExists(conn, "character_inventory", "item_serial_hi");
    String hiExpr = hasSerialHi ? "COALESCE(item_serial_hi,0)" : "0";
    String sql =
        "SELECT id, COALESCE(item_serial,0), "
            + hiExpr
            + " FROM character_inventory "
            + "WHERE character_id=? AND tab=? AND slot_index=? AND equipped=0 LIMIT 2";
    try (PreparedStatement stmt = conn.prepareStatement(sql)) {
      stmt.setLong(1, characterId);
      stmt.setInt(2, tabNumber);
      stmt.setInt(3, slotIndex);
      try (ResultSet rows = stmt.executeQuery()) {
        if (!rows.next()) {
          return 0L;
        }
        long uid = TradeModels.canonicalUid(rows.getLong(1), rows.getLong(2), rows.getLong(3));
        if (rows.next()) {
          throw new IllegalStateException(
              "Duplicate inventory rows in same slot: characterId="
                  + characterId
                  + " tab="
                  + tabNumber
                  + " slot="
                  + slotIndex);
        }
        return uid;
      }
    }
  }
}
