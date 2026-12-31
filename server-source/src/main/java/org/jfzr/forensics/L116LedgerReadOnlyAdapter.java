/* 【模块职责】只读 JDBC 多源账本适配器，从只读 SQLite 读取复式账本、拍卖成交历史与角色账号映射。
 * 【上游入口与下游输出】接收只读 Connection 与时间窗口；委托 L116EscrowHopFolder 输出标准化转账与价格事件流。
 * 【线程模型与不变量】无状态纯只读查询，入口强校验只读连接且全类零写 SQL；禁止任何 DDL/DML 副作用。
 * 【安全修改指南】修改查询逻辑后运行 python3 server-source/build.py 并执行 L116LedgerReadOnlyAdapterTest 全量回归。
 */

package org.jfzr.forensics;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

public final class L116LedgerReadOnlyAdapter {
  private static final long EPOCH_MS_THRESHOLD = 100_000_000_000L;
  private static final String PREFIX_CHARACTER = "character:";
  private static final String PREFIX_ACCOUNT = "account:";

  public enum Channel {
    TRADE, MAIL, AUCTION, GUILD, STAGE_CLEAR
  }

  public record AuctionDealMeta(
      long refId, String marketChannel, String itemId, long unitPrice, int quantity, long grossAmount) {}

  public record AccountTransferEdge(
      String fromNode, String toNode, Channel channel, String assetType, long itemUid,
      long amount, long timestampMs, long txId, boolean legitimateSource, AuctionDealMeta auctionMeta) {}

  public record AuctionPriceEvent(
      long dealId, String marketChannel, long refId, String itemId, long unitPrice, int quantity,
      long grossAmount, String sellerAccount, String buyerAccount, long sellerCharId, long buyerCharId,
      long settledAtMs) {}

  public record GuildRelayAlert(
      String guildNode, String targetAccount, String assetType, Set<String> contributorAccounts,
      long totalInflow, long targetOutflow, double concentrationRatio) {}

  public record LedgerSnapshot(
      List<AccountTransferEdge> transfers,
      List<AuctionPriceEvent> auctionPrices,
      List<AccountTransferEdge> stageClearSources,
      List<GuildRelayAlert> guildRelays,
      Map<String, Long> legitimateGoldByAccount) {

    /** Returns transfers with guild:<id> 2-hop relays projected to direct account-to-account edges. */
    public List<AccountTransferEdge> accountLevelEdges() {
      return L116EscrowHopFolder.projectGuildToAccountEdges(transfers);
    }
  }

  record RawLeg(
      long txId, long timestampMs, String source, String sink, String assetType,
      long itemUid, long amount, int reasonOpcode, String requestKey) {}

  record CharMapper(Map<String, String> byId, Map<String, String> byName) {
    String resolve(String rawAccount) {
      if (rawAccount == null || !rawAccount.startsWith(PREFIX_CHARACTER)) {
        return rawAccount;
      }
      String token = rawAccount.substring(PREFIX_CHARACTER.length());
      String mapped = byId.get(token);
      if (mapped != null) {
        return mapped;
      }
      String byCharName = byName.get(token);
      return byCharName != null ? byCharName : rawAccount;
    }
  }

  private L116LedgerReadOnlyAdapter() {}

  public static void assertReadOnly(Connection conn) throws SQLException {
    if (conn == null || conn.isClosed()) {
      throw new SQLException("Read-only JDBC connection is null or closed");
    }
    if (conn.isReadOnly() || isQueryOnlyPragmaEnabled(conn) || isReadOnlyJdbcUrl(conn)) {
      return;
    }
    throw new SQLException("Connection must be read-only (mode=ro or PRAGMA query_only=ON)");
  }

  public static LedgerSnapshot readWindow(Connection conn, long startMs, long endMs) throws SQLException {
    assertReadOnly(conn);
    if (endMs < startMs) {
      throw new IllegalArgumentException("endMs must be >= startMs");
    }
    CharMapper mapper = loadCharacterMapper(conn);
    List<RawLeg> legs = loadJournalLegs(conn, startMs, endMs);
    List<AuctionPriceEvent> deals = loadMarketDeals(conn, startMs, endMs, mapper);
    return L116EscrowHopFolder.foldAll(legs, deals, mapper);
  }

  private static boolean isQueryOnlyPragmaEnabled(Connection conn) throws SQLException {
    try (Statement st = conn.createStatement(); ResultSet rs = st.executeQuery("PRAGMA query_only")) {
      return rs.next() && rs.getInt(1) == 1;
    }
  }

  private static boolean isReadOnlyJdbcUrl(Connection conn) throws SQLException {
    String url = conn.getMetaData() == null ? null : conn.getMetaData().getURL();
    return url != null && url.toLowerCase(Locale.ROOT).contains("mode=ro");
  }

  private static boolean tableExists(Connection conn, String tableName) throws SQLException {
    String sql = "SELECT 1 FROM sqlite_schema WHERE type='table' AND name=? LIMIT 1";
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setString(1, tableName);
      try (ResultSet rs = ps.executeQuery()) {
        return rs.next();
      }
    }
  }

  private static boolean hasColumn(Connection conn, String tableName, String columnName) throws SQLException {
    String sql = "SELECT 1 FROM pragma_table_info(?) WHERE name=? LIMIT 1";
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setString(1, tableName);
      ps.setString(2, columnName);
      try (ResultSet rs = ps.executeQuery()) {
        return rs.next();
      }
    }
  }

  private static CharMapper loadCharacterMapper(Connection conn) throws SQLException {
    if (!tableExists(conn, "game_character") || !hasColumn(conn, "game_character", "account_id")) {
      return new CharMapper(Map.of(), Map.of());
    }
    boolean hasName = hasColumn(conn, "game_character", "name");
    String sql = hasName
        ? "SELECT id, name, account_id FROM game_character"
        : "SELECT id, '' AS name, account_id FROM game_character";
    var byId = new HashMap<String, String>();
    var byName = new HashMap<String, String>();
    try (Statement st = conn.createStatement(); ResultSet rs = st.executeQuery(sql)) {
      while (rs.next()) {
        String accNode = PREFIX_ACCOUNT + rs.getLong(3);
        byId.put(String.valueOf(rs.getLong(1)), accNode);
        String name = rs.getString(2);
        if (name != null && !name.isBlank()) {
          byName.put(name, accNode);
        }
      }
    }
    return new CharMapper(byId, byName);
  }

  private static List<RawLeg> loadJournalLegs(Connection conn, long startMs, long endMs) throws SQLException {
    if (!tableExists(conn, "economy_double_entry_journal")) {
      return List.of();
    }
    boolean hasTxTable = tableExists(conn, "economy_ledger_tx");
    String sql = hasTxTable
        ? "SELECT j.tx_id, j.timestamp_ms, j.source_account, j.sink_account, j.asset_type,"
            + " j.item_uid, j.delta_amount, j.reason_opcode, coalesce(t.request_key, '')"
            + " FROM economy_double_entry_journal j"
            + " LEFT JOIN economy_ledger_tx t ON t.tx_id = j.tx_id"
            + " WHERE j.side = 1 AND j.delta_amount > 0 AND j.timestamp_ms >= ? AND j.timestamp_ms <= ?"
            + " ORDER BY j.timestamp_ms ASC, j.tx_id ASC, j.pair_no ASC"
        : "SELECT tx_id, timestamp_ms, source_account, sink_account, asset_type,"
            + " item_uid, delta_amount, reason_opcode, ''"
            + " FROM economy_double_entry_journal"
            + " WHERE side = 1 AND delta_amount > 0 AND timestamp_ms >= ? AND timestamp_ms <= ?"
            + " ORDER BY timestamp_ms ASC, tx_id ASC, pair_no ASC";
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setLong(1, startMs);
      ps.setLong(2, endMs);
      return readJournalRows(ps);
    }
  }

  private static List<RawLeg> readJournalRows(PreparedStatement ps) throws SQLException {
    var legs = new ArrayList<RawLeg>();
    try (ResultSet rs = ps.executeQuery()) {
      while (rs.next()) {
        legs.add(new RawLeg(rs.getLong(1), rs.getLong(2), rs.getString(3), rs.getString(4),
            rs.getString(5), rs.getLong(6), rs.getLong(7), rs.getInt(8), rs.getString(9)));
      }
    }
    return legs;
  }

  private static List<AuctionPriceEvent> loadMarketDeals(
      Connection conn, long startMs, long endMs, CharMapper mapper) throws SQLException {
    if (!tableExists(conn, "p12_market_deal_history")) {
      return List.of();
    }
    String sql = "SELECT deal_id, channel, ref_id, item_id, unit_price, quantity,"
        + " seller_id, buyer_id, settled_at FROM p12_market_deal_history"
        + " WHERE (settled_at >= ? AND settled_at <= ?) OR (settled_at >= ? AND settled_at <= ?)"
        + " ORDER BY settled_at ASC, deal_id ASC";
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setLong(1, startMs);
      ps.setLong(2, endMs);
      ps.setLong(3, startMs / 1000L);
      ps.setLong(4, endMs / 1000L);
      return readMarketDealRows(ps, startMs, endMs, mapper);
    }
  }

  private static List<AuctionPriceEvent> readMarketDealRows(
      PreparedStatement ps, long startMs, long endMs, CharMapper mapper) throws SQLException {
    var events = new ArrayList<AuctionPriceEvent>();
    try (ResultSet rs = ps.executeQuery()) {
      while (rs.next()) {
        long settledMs = normalizeTimestampMs(rs.getLong(9), endMs);
        if (settledMs < startMs || settledMs > endMs) {
          continue;
        }
        long unitPrice = rs.getLong(5);
        int qty = Math.max(1, rs.getInt(6));
        long sellerId = rs.getLong(7);
        long buyerId = rs.getLong(8);
        events.add(new AuctionPriceEvent(rs.getLong(1), rs.getString(2), rs.getLong(3),
            rs.getString(4), unitPrice, qty, Math.multiplyExact(unitPrice, qty),
            mapper.resolve(PREFIX_CHARACTER + sellerId), mapper.resolve(PREFIX_CHARACTER + buyerId),
            sellerId, buyerId, settledMs));
      }
    }
    return events;
  }

  private static long normalizeTimestampMs(long rawTs, long windowEndMs) {
    if (windowEndMs >= EPOCH_MS_THRESHOLD && rawTs > 0L && rawTs < EPOCH_MS_THRESHOLD) {
      return rawTs * 1000L;
    }
    return rawTs;
  }
}
