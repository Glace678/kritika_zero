// 【模块职责】封装双人交易表与托管表的 SQLite 查询与写入细节。
// 【上游入口与下游输出】仅由 TradeTransactionService 在既有事务连接内调用。
// 【线程模型与不变量】无内部状态与事务提交；校验并发冲突及单行唯一约束。
// 【安全修改指南（供人类与轻量 AI 阅读）】变更列名时同步 TradeTransactionService.ensureSchema。

package org.jfzr.economy;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.List;
import org.jfzr.economy.TradeModels.EscrowedItem;
import org.jfzr.economy.TradeModels.EscrowedItemSpec;
import org.jfzr.economy.TradeModels.TradeCurrency;
import org.jfzr.economy.TradeModels.TradeSession;

final class TradeEscrowStore {
  private TradeEscrowStore() {}

  static void requireActiveCharacter(Connection conn, long id) throws SQLException {
    try (PreparedStatement stmt =
        conn.prepareStatement("SELECT 1 FROM game_character WHERE id=? AND delete_at IS NULL")) {
      stmt.setLong(1, id);
      try (ResultSet rows = stmt.executeQuery()) {
        if (!rows.next()) {
          throw new IllegalArgumentException("Inactive or unknown character: " + id);
        }
      }
    }
  }

  static void requireNoActiveTrade(Connection conn, long charId) throws SQLException {
    requireNoActiveTrade(conn, charId, null);
  }

  static void requireNoActiveTrade(Connection conn, long charId, String excludeTradeId)
      throws SQLException {
    if (hasActiveParticipantTrade(conn, charId, excludeTradeId)
        || hasActivePendingTargetTrade(conn, charId, excludeTradeId)) {
      throw new IllegalArgumentException("Character already in active trade: " + charId);
    }
  }

  private static boolean hasActiveParticipantTrade(
      Connection conn, long charId, String excludeTradeId) throws SQLException {
    String sql = "SELECT 1 FROM trade_sessions WHERE (initiator_id=? OR partner_id=?) "
        + "AND status IN ('PENDING','OPEN','FIRST_CONFIRMED')"
        + (excludeTradeId != null ? " AND trade_id<>?" : "")
        + " LIMIT 1";
    try (PreparedStatement stmt = conn.prepareStatement(sql)) {
      stmt.setLong(1, charId);
      stmt.setLong(2, charId);
      if (excludeTradeId != null) {
        stmt.setString(3, excludeTradeId);
      }
      try (ResultSet rows = stmt.executeQuery()) {
        return rows.next();
      }
    }
  }

  private static boolean hasActivePendingTargetTrade(
      Connection conn, long charId, String excludeTradeId) throws SQLException {
    if (!TradeModels.tableExists(conn, "game_character")) {
      return false;
    }
    String sql = "SELECT 1 FROM trade_sessions t "
        + "JOIN game_character c ON c.id=? AND c.delete_at IS NULL "
        + "WHERE t.status='PENDING' AND TRIM(t.target_name)=TRIM(c.name)"
        + (excludeTradeId != null ? " AND t.trade_id<>?" : "")
        + " LIMIT 1";
    try (PreparedStatement stmt = conn.prepareStatement(sql)) {
      stmt.setLong(1, charId);
      if (excludeTradeId != null) {
        stmt.setString(2, excludeTradeId);
      }
      try (ResultSet rows = stmt.executeQuery()) {
        return rows.next();
      }
    }
  }

  static TradeSession requireParticipant(Connection conn, long actorId, String tradeId)
      throws SQLException {
    TradeSession session = loadSession(conn, tradeId);
    if (session.initiatorId() != actorId && session.partnerId() != actorId) {
      throw new IllegalArgumentException("Caller is not a trade participant");
    }
    return session;
  }

  static TradeSession requireCancelParticipant(Connection conn, long actorId, String tradeId)
      throws SQLException {
    TradeSession session = loadSession(conn, tradeId);
    if (session.initiatorId() == actorId || session.partnerId() == actorId) {
      return session;
    }
    if ("PENDING".equals(session.status()) && isActivePendingTarget(conn, actorId, session)) {
      return session;
    }
    throw new IllegalArgumentException("Caller is not a trade participant");
  }

  private static boolean isActivePendingTarget(
      Connection conn, long actorId, TradeSession session) throws SQLException {
    String expectedTarget = session.targetName() == null ? "" : session.targetName().trim();
    if (expectedTarget.isEmpty()) {
      return false;
    }
    String sql = "SELECT name FROM game_character WHERE id=? AND delete_at IS NULL LIMIT 1";
    try (PreparedStatement stmt = conn.prepareStatement(sql)) {
      stmt.setLong(1, actorId);
      try (ResultSet rows = stmt.executeQuery()) {
        if (!rows.next()) {
          return false;
        }
        String actorName = rows.getString(1);
        return actorName != null && expectedTarget.equals(actorName.trim());
      }
    }
  }

  static TradeSession requireOpenParticipant(Connection conn, long actorId, String tradeId)
      throws SQLException {
    TradeSession session = requireParticipant(conn, actorId, tradeId);
    if (!"OPEN".equals(session.status())) {
      throw new IllegalArgumentException("Trade is not open for escrow edits");
    }
    return session;
  }

  static void requireUidNotHeld(Connection conn, long uid) throws SQLException {
    try (PreparedStatement stmt =
        conn.prepareStatement("SELECT 1 FROM trade_escrow_items WHERE item_uid=? AND state='HELD' LIMIT 1")) {
      stmt.setLong(1, uid);
      try (ResultSet rows = stmt.executeQuery()) {
        if (rows.next()) {
          throw new IllegalArgumentException("Item UID already held in escrow: " + uid);
        }
      }
    }
  }

  static void bumpOfferVersion(Connection conn, String tradeId, long nowMillis) throws SQLException {
    EconomyTransaction.change(
        conn,
        "UPDATE trade_sessions SET version=version+1,updated_at=?,offer_updated_ms=? WHERE trade_id=?",
        nowMillis / 1000L, nowMillis, tradeId);
  }

  static int updateFirstConfirm(
      Connection conn, long actorId, String tradeId, long nowSec, int expectedVersion)
      throws SQLException {
    return EconomyTransaction.change(
        conn,
        "UPDATE trade_sessions SET status='FIRST_CONFIRMED',first_confirmer_id=?,"
            + "version=version+1,updated_at=? "
            + "WHERE trade_id=? AND status='OPEN' AND partner_id>0 AND version=?",
        actorId, nowSec, tradeId, expectedVersion);
  }

  static int updateFirstConfirmLegacyUnversioned(
      Connection conn, long actorId, String tradeId, long nowSec)
      throws SQLException {
    if (!TradeTransactionService.allowLegacyZeroByteConfirm()) {
      throw new IllegalStateException("Legacy unversioned trade confirm is disabled");
    }
    return EconomyTransaction.change(
        conn,
        "UPDATE trade_sessions SET status='FIRST_CONFIRMED',first_confirmer_id=?,"
            + "version=version+1,updated_at=? WHERE trade_id=? AND status='OPEN' AND partner_id>0",
        actorId, nowSec, tradeId);
  }

  static int updateSecondConfirm(
      Connection conn, long actorId, String tradeId, long nowSec, int expectedVersion)
      throws SQLException {
    return EconomyTransaction.change(
        conn,
        "UPDATE trade_sessions SET status='COMMITTED',version=version+1,updated_at=? "
            + "WHERE trade_id=? AND status='FIRST_CONFIRMED' AND first_confirmer_id<>? AND version=?",
        nowSec, tradeId, actorId, expectedVersion);
  }

  static int updateSecondConfirmLegacyUnversioned(
      Connection conn, long actorId, String tradeId, long nowSec)
      throws SQLException {
    if (!TradeTransactionService.allowLegacyZeroByteConfirm()) {
      throw new IllegalStateException("Legacy unversioned trade confirm is disabled");
    }
    return EconomyTransaction.change(
        conn,
        "UPDATE trade_sessions SET status='COMMITTED',version=version+1,updated_at=? "
            + "WHERE trade_id=? AND status='FIRST_CONFIRMED' AND first_confirmer_id<>?",
        nowSec, tradeId, actorId);
  }

  static List<TradeCurrency> loadCurrencies(Connection conn, String tradeId, boolean heldOnly)
      throws SQLException {
    String sql = "SELECT trade_id,owner_id,asset,amount,state FROM trade_escrow_currency WHERE trade_id=?";
    if (heldOnly) {
      sql += " AND state='HELD'";
    }
    var currencies = new ArrayList<TradeCurrency>();
    try (PreparedStatement stmt = conn.prepareStatement(sql)) {
      stmt.setString(1, tradeId);
      try (ResultSet rows = stmt.executeQuery()) {
        while (rows.next()) {
          currencies.add(new TradeCurrency(rows.getString(1), rows.getLong(2),
              rows.getString(3), rows.getLong(4), rows.getString(5)));
        }
      }
    }
    return List.copyOf(currencies);
  }

  static long readEscrowCurrency(Connection conn, String tradeId, long ownerId, String asset)
      throws SQLException {
    String sql = "SELECT amount FROM trade_escrow_currency "
        + "WHERE trade_id=? AND owner_id=? AND asset=? AND state='HELD'";
    try (PreparedStatement stmt = conn.prepareStatement(sql)) {
      stmt.setString(1, tradeId);
      stmt.setLong(2, ownerId);
      stmt.setString(3, asset);
      try (ResultSet rows = stmt.executeQuery()) {
        return rows.next() ? rows.getLong(1) : 0L;
      }
    }
  }

  static TradeSession loadSession(Connection conn, String tradeId) throws SQLException {
    String sql = "SELECT trade_id,initiator_id,partner_id,target_name,status,"
        + "first_confirmer_id,version,created_at,updated_at,offer_updated_ms "
        + "FROM trade_sessions WHERE trade_id=?";
    try (PreparedStatement stmt = conn.prepareStatement(sql)) {
      stmt.setString(1, tradeId);
      try (ResultSet rows = stmt.executeQuery()) {
        if (!rows.next()) {
          throw new IllegalArgumentException("Trade session not found: " + tradeId);
        }
        return mapSession(rows);
      }
    }
  }

  static List<TradeSession> listPendingSessions(Connection conn) throws SQLException {
    var out = new ArrayList<TradeSession>();
    String sql = "SELECT trade_id,initiator_id,partner_id,target_name,status,"
        + "first_confirmer_id,version,created_at,updated_at,offer_updated_ms FROM trade_sessions "
        + "WHERE status IN ('PENDING','OPEN','FIRST_CONFIRMED') ORDER BY created_at";
    try (PreparedStatement stmt = conn.prepareStatement(sql);
        ResultSet rows = stmt.executeQuery()) {
      while (rows.next()) {
        out.add(mapSession(rows));
      }
    }
    return List.copyOf(out);
  }

  private static TradeSession mapSession(ResultSet rows) throws SQLException {
    return new TradeSession(
        rows.getString(1), rows.getLong(2), rows.getLong(3), rows.getString(4),
        rows.getString(5), rows.getLong(6), rows.getInt(7), rows.getLong(8), rows.getLong(9),
        rows.getLong(10));
  }

  static long insertEscrowItem(
      Connection conn, String tradeId, long ownerId, EscrowedItemSpec spec) throws SQLException {
    String sql = "INSERT INTO trade_escrow_items("
        + "trade_id,owner_id,item_uid,origin_uid,item_id,item_row_id,grade,durability,"
        + "stack_count,enhance_level,option_choice,tab,origin_slot,state) "
        + "VALUES(?,?,?,?,?,?,?,?,?,?,?,?,?,'HELD') RETURNING escrow_id";
    try (PreparedStatement stmt = conn.prepareStatement(sql)) {
      stmt.setString(1, tradeId);
      stmt.setLong(2, ownerId);
      stmt.setLong(3, spec.itemUid());
      stmt.setLong(4, spec.originUid());
      stmt.setString(5, spec.itemId());
      stmt.setLong(6, spec.itemRowId());
      stmt.setString(7, spec.grade());
      stmt.setDouble(8, spec.durability());
      stmt.setInt(9, spec.stackCount());
      stmt.setInt(10, spec.enhanceLevel());
      stmt.setString(11, spec.optionChoice());
      stmt.setInt(12, spec.tab());
      stmt.setInt(13, spec.originSlot());
      try (ResultSet rows = stmt.executeQuery()) {
        if (!rows.next()) {
          throw new SQLException("Failed to insert trade escrow item");
        }
        return rows.getLong(1);
      }
    }
  }

  static EscrowedItem loadEscrowItem(Connection conn, long escrowId) throws SQLException {
    String sql = "SELECT escrow_id,trade_id,owner_id,item_uid,origin_uid,item_id,item_row_id,"
        + "grade,durability,stack_count,enhance_level,option_choice,tab,origin_slot,state "
        + "FROM trade_escrow_items WHERE escrow_id=?";
    try (PreparedStatement stmt = conn.prepareStatement(sql)) {
      stmt.setLong(1, escrowId);
      try (ResultSet rows = stmt.executeQuery()) {
        if (!rows.next()) {
          throw new SQLException("Escrow item missing: " + escrowId);
        }
        return mapItem(rows);
      }
    }
  }

  static List<EscrowedItem> loadEscrowedItems(Connection conn, String tradeId, String state)
      throws SQLException {
    var out = new ArrayList<EscrowedItem>();
    String sql = state == null
        ? "SELECT escrow_id,trade_id,owner_id,item_uid,origin_uid,item_id,item_row_id,"
            + "grade,durability,stack_count,enhance_level,option_choice,tab,origin_slot,state "
            + "FROM trade_escrow_items WHERE trade_id=? ORDER BY escrow_id"
        : "SELECT escrow_id,trade_id,owner_id,item_uid,origin_uid,item_id,item_row_id,"
            + "grade,durability,stack_count,enhance_level,option_choice,tab,origin_slot,state "
            + "FROM trade_escrow_items WHERE trade_id=? AND state=? ORDER BY escrow_id";
    try (PreparedStatement stmt = conn.prepareStatement(sql)) {
      stmt.setString(1, tradeId);
      if (state != null) {
        stmt.setString(2, state);
      }
      try (ResultSet rows = stmt.executeQuery()) {
        while (rows.next()) {
          out.add(mapItem(rows));
        }
      }
    }
    return List.copyOf(out);
  }

  private static EscrowedItem mapItem(ResultSet rows) throws SQLException {
    return new EscrowedItem(
        rows.getLong(1), rows.getString(2), rows.getLong(3), rows.getLong(4), rows.getLong(5),
        rows.getString(6), rows.getLong(7), rows.getString(8), rows.getDouble(9),
        rows.getInt(10), rows.getInt(11), rows.getString(12), rows.getInt(13),
        rows.getInt(14), rows.getString(15));
  }
}
