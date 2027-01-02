// 【模块职责】封装攻城据点竞价全场最高价原子校验与战后落选出价全额退点防线胶囊。
// 【上游入口与下游输出】供 GuildExpeditionService.handleBidSiege 与 settleSiegeZoneBattle 在现有 runAtomic 写事务内复用 Connection 调用。
// 【线程模型与不变量】无状态纯静态工具；在 SQLite 写锁内校验 MAX(bid_point) 拒绝低价/平价出价，战后仅向 game_guild 存活公会退点并清空落选行。
// 【安全修改指南（供人类与轻量 AI 阅读）】修改竞价校验或战后退点 SQL 后运行 L087_SiegeBidConservationRaceTest 回归验证。
package org.jfzr.redteam.guards;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import org.jfzr.data.dao.P12WaveStateDao.BusinessRejectionException;

/**
 * Atomic guard capsule for guild siege bidding conservation and post-battle loser bid settlement.
 *
 * <p>Callers must invoke these methods inside an active SQLite write transaction (e.g. {@code
 * P12WaveStateDao.runAtomic(true, conn -> ...)}). The capsule never opens its own connection.
 */
public final class L087_SiegeBidConservationGuard {
  public static final int RESULT_OK = 0;
  public static final int RESULT_INVALID_PARAM = 1;
  public static final int RESULT_BID_TOO_LOW = 3;

  public static final String ERR_INVALID_PARAM = "INVALID_PARAM";
  public static final String ERR_BID_TOO_LOW = "BID_TOO_LOW";

  private static final String SQL_QUERY_ZONE_HIGHEST_BID =
      "SELECT COALESCE(MAX(bid_point), 0) FROM guild_siege_bid WHERE cycle_key=? AND zone_id=?";
  private static final String SQL_SELECT_LOSER_BIDS_WITH_WINNER =
      "SELECT guild_id, bid_point FROM guild_siege_bid "
          + "WHERE cycle_key=? AND zone_id=? AND guild_id!=?";
  private static final String SQL_SELECT_ALL_ZONE_BIDS =
      "SELECT guild_id, bid_point FROM guild_siege_bid WHERE cycle_key=? AND zone_id=?";
  private static final String SQL_CHECK_GUILD_ALIVE =
      "SELECT 1 FROM game_guild WHERE id=?";
  private static final String SQL_CREDIT_GUILD_SIEGE_POINT =
      "INSERT INTO guild_siege_stats(guild_id,point) VALUES(?,?) "
          + "ON CONFLICT(guild_id) DO UPDATE SET point=point+excluded.point";
  private static final String SQL_DELETE_SIEGE_BID =
      "DELETE FROM guild_siege_bid WHERE cycle_key=? AND zone_id=? AND guild_id=?";

  private L087_SiegeBidConservationGuard() {}

  /**
   * Queries the current zone-wide highest bid for {@code (cycleKey, zoneId)} inside the active
   * write transaction.
   */
  public static long queryCurrentHighestBid(Connection conn, String cycleKey, int zoneId)
      throws SQLException {
    Objects.requireNonNull(conn, "conn");
    if (cycleKey == null || cycleKey.isBlank() || zoneId <= 0) {
      return 0L;
    }
    try (PreparedStatement ps = conn.prepareStatement(SQL_QUERY_ZONE_HIGHEST_BID)) {
      ps.setString(1, cycleKey);
      ps.setInt(2, zoneId);
      try (ResultSet rs = ps.executeQuery()) {
        return rs.next() ? rs.getLong(1) : 0L;
      }
    }
  }

  /**
   * Validates that {@code bidPoint} strictly exceeds the zone-wide {@code MAX(bid_point)} for
   * {@code (cycleKey, zoneId)} and returns a protocol-compatible result code.
   *
   * @return {@value #RESULT_OK} if accepted, {@value #RESULT_INVALID_PARAM} for invalid input, or
   *     {@value #RESULT_BID_TOO_LOW} if {@code bidPoint <= currentHighestBid}.
   */
  public static int checkBidExceedsZoneHighest(
      Connection conn, String cycleKey, int zoneId, long bidPoint) throws SQLException {
    Objects.requireNonNull(conn, "conn");
    if (cycleKey == null || cycleKey.isBlank() || zoneId <= 0 || bidPoint <= 0L) {
      return RESULT_INVALID_PARAM;
    }
    long currentHighestBid = queryCurrentHighestBid(conn, cycleKey, zoneId);
    if (bidPoint <= currentHighestBid) {
      return RESULT_BID_TOO_LOW;
    }
    return RESULT_OK;
  }

  /**
   * Enforces that {@code bidPoint} strictly exceeds the zone-wide {@code MAX(bid_point)} inside
   * the caller's write transaction, throwing {@link BusinessRejectionException} to abort and roll
   * back without debiting {@code guild_siege_stats.point}.
   */
  public static void requireBidExceedsZoneHighest(
      Connection conn, String cycleKey, int zoneId, long bidPoint) throws SQLException {
    int resultCode = checkBidExceedsZoneHighest(conn, cycleKey, zoneId, bidPoint);
    if (resultCode == RESULT_INVALID_PARAM) {
      throw new BusinessRejectionException(ERR_INVALID_PARAM);
    }
    if (resultCode != RESULT_OK) {
      throw new BusinessRejectionException(ERR_BID_TOO_LOW);
    }
  }

  /**
   * Refunds frozen bid points to every losing guild still alive in {@code game_guild} and deletes
   * all losing bid rows for {@code (cycleKey, zoneId)}.
   *
   * <p>When {@code winnerGuildId <= 0}, all bids in the zone are treated as losers and cleared.
   *
   * @return total siege points refunded to alive losing guilds.
   */
  public static long settleAndRefundLoserBids(
      Connection conn, String cycleKey, int zoneId, int winnerGuildId) throws SQLException {
    Objects.requireNonNull(conn, "conn");
    if (cycleKey == null || cycleKey.isBlank() || zoneId <= 0) {
      return 0L;
    }
    List<long[]> loserBids = loadLoserBids(conn, cycleKey, zoneId, winnerGuildId);
    long totalRefunded = 0L;
    for (long[] row : loserBids) {
      int guildId = (int) row[0];
      long bidPoint = row[1];
      if (bidPoint > 0L && isGuildAlive(conn, guildId)) {
        creditGuildSiegePoint(conn, guildId, bidPoint);
        totalRefunded += bidPoint;
      }
      deleteSiegeBid(conn, cycleKey, zoneId, guildId);
    }
    return totalRefunded;
  }

  private static List<long[]> loadLoserBids(
      Connection conn, String cycleKey, int zoneId, int winnerGuildId) throws SQLException {
    List<long[]> loserBids = new ArrayList<>();
    String sql = winnerGuildId > 0 ? SQL_SELECT_LOSER_BIDS_WITH_WINNER : SQL_SELECT_ALL_ZONE_BIDS;
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setString(1, cycleKey);
      ps.setInt(2, zoneId);
      if (winnerGuildId > 0) {
        ps.setInt(3, winnerGuildId);
      }
      try (ResultSet rs = ps.executeQuery()) {
        while (rs.next()) {
          loserBids.add(new long[] {rs.getInt(1), rs.getLong(2)});
        }
      }
    }
    return loserBids;
  }

  private static boolean isGuildAlive(Connection conn, int guildId) throws SQLException {
    if (guildId <= 0) {
      return false;
    }
    try (PreparedStatement ps = conn.prepareStatement(SQL_CHECK_GUILD_ALIVE)) {
      ps.setInt(1, guildId);
      try (ResultSet rs = ps.executeQuery()) {
        return rs.next();
      }
    }
  }

  private static void creditGuildSiegePoint(Connection conn, int guildId, long amount)
      throws SQLException {
    try (PreparedStatement ps = conn.prepareStatement(SQL_CREDIT_GUILD_SIEGE_POINT)) {
      ps.setInt(1, guildId);
      ps.setLong(2, amount);
      ps.executeUpdate();
    }
  }

  private static void deleteSiegeBid(
      Connection conn, String cycleKey, int zoneId, int guildId) throws SQLException {
    try (PreparedStatement ps = conn.prepareStatement(SQL_DELETE_SIEGE_BID)) {
      ps.setString(1, cycleKey);
      ps.setInt(2, zoneId);
      ps.setInt(3, guildId);
      ps.executeUpdate();
    }
  }
}
