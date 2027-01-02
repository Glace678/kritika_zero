// 【职责】处理攻城报名、出价、退款和改价。
// 【上下游】GuildExpeditionService 保留原入口，本模块只管具体业务。
// 【不变量】扣除、公会退款及竞价记录必须保持同一事务。
// 【修改指南】先核对正常 SQLite 落盘与原 P12 报文，再改行为。
package org.jfzr.pvp;

import static org.jfzr.pvp.GuildExpeditionService.DEFAULT_MAX_SIEGE_BID_POINT;
import static org.jfzr.pvp.GuildExpeditionService.DEFAULT_MAX_SIEGE_ZONE_ID;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import org.jfzr.data.dao.P12WaveStateDao.BusinessRejectionException;
import org.jfzr.data.dao.P12WaveStateDao;
import org.jfzr.game.GuildSync;
import org.jfzr.pvp.GuildExpeditionService.GuildMemberContext;

final class GuildSiegeBids {
  private GuildSiegeBids() {}

  static void handleWithdrawSiegeZone(
      P12WaveStateDao dao, int characterId, byte[] body, Map<String, Object> overrides) {
    int zoneId = GuildSiegePresence.parseZoneId(body);
    if (characterId <= 0 || zoneId <= 0) {
      overrides.put("Result", "INVALID_PAYLOAD");
      return;
    }
    try {
      long[] syncedGuildId = {0L};
      String outcome = dao.runAtomic(true, conn -> {
        GuildMemberContext ctx = GuildSiegeEligibility.requireSiegeOfficer(conn, characterId);
        GuildExpeditionSchema.ensureSchema(conn);
        overrides.put("OidGuild", (long) ctx.guildId());
        String sql = "UPDATE guild_siege_zone SET state='WITHDRAWN' "
            + "WHERE zone_id=? AND owner_guild_id=? AND state='OCCUPIED'";
        try (PreparedStatement ps = conn.prepareStatement(sql)) {
          ps.setInt(1, zoneId);
          ps.setInt(2, ctx.guildId());
          if (ps.executeUpdate() == 0) {
            throw new BusinessRejectionException("NOT_OCCUPIED");
          }
        }
        syncedGuildId[0] = ctx.guildId();
        return "OK";
      });
      overrides.put("Result", outcome);
      if (syncedGuildId[0] > 0L) {
        GuildSync.refreshGuild(dao.database(), syncedGuildId[0]);
      }
    } catch (BusinessRejectionException rejected) {
      overrides.put("Result", rejected.getMessage());
    }
  }

  static void handleBidSiege(
      P12WaveStateDao dao, int characterId, byte[] body, Map<String, Object> overrides) {
    if (characterId <= 0 || body == null || body.length < 8) {
      overrides.put("Result", 1);
      return;
    }
    int zoneId = GuildSiegePresence.readLeInt(body, 0);
    int bidPoint = GuildSiegePresence.readLeInt(body, 4);
    if (zoneId <= 0 || bidPoint <= 0) {
      overrides.put("Result", 1);
      return;
    }
    long now = System.currentTimeMillis();
    String cycleKey = GuildExpeditionService.siegeCycleKey(now);
    try {
      long[] syncedGuildId = {0L};
      dao.runAtomic(true, conn -> {
        int maxZoneId = GuildSiegeEligibility.readGuildRulePositiveInt(
            conn, DEFAULT_MAX_SIEGE_ZONE_ID, Integer.MAX_VALUE, "MaxSiegeZoneId", "SiegeMaxZoneId");
        int maxBidPoint = GuildSiegeEligibility.readGuildRulePositiveInt(
            conn, DEFAULT_MAX_SIEGE_BID_POINT, Integer.MAX_VALUE - 1, "MaxSiegeBidPoint", "SiegeMaxBidPoint");
        if (zoneId > maxZoneId || bidPoint > maxBidPoint) {
          throw new BusinessRejectionException("INVALID_PARAM");
        }
        GuildMemberContext ctx = GuildSiegeEligibility.requireSiegeOfficer(conn, characterId);
        GuildExpeditionSchema.ensureSchema(conn);
        overrides.put("OidGuild", (long) ctx.guildId());
        long prevBid = GuildSiegeEligibility.readExistingBid(conn, cycleKey, zoneId, ctx.guildId());
        if (bidPoint <= prevBid) {
          throw new BusinessRejectionException("BID_TOO_LOW");
        }
        long delta = (long) bidPoint - prevBid;
        GuildSiegeEligibility.ensureGuildSiegeStatsRow(conn, ctx.guildId());
        if (!debitGuildSiegePoint(conn, ctx.guildId(), delta)) {
          throw new BusinessRejectionException("INSUFFICIENT_POINT");
        }
        upsertGuildSiegeBid(conn, cycleKey, zoneId, ctx.guildId(), bidPoint, now / 1000L);
        syncedGuildId[0] = ctx.guildId();
        refundOutbidGuilds(conn, cycleKey, zoneId, ctx.guildId(), bidPoint);
        return null;
      });
      overrides.put("Result", 0);
      if (syncedGuildId[0] > 0L) {
        GuildSync.refreshGuild(dao.database(), syncedGuildId[0]);
      }
    } catch (BusinessRejectionException rejected) {
      overrides.put("Result", mapBidRejectionResult(rejected.getMessage()));
    }
  }

  private static int mapBidRejectionResult(String reason) {
    if ("INVALID_PARAM".equals(reason)) {
      return 1;
    }
    if ("BID_TOO_LOW".equals(reason)) {
      return 3;
    }
    if ("INSUFFICIENT_POINT".equals(reason)) {
      return 4;
    }
    return 2;
  }

  static long refundSiegeBids(
      P12WaveStateDao dao, String cycleKey, int zoneId, int winnerGuildId) {
    if (dao == null || cycleKey == null || cycleKey.isBlank() || zoneId <= 0) {
      return 0L;
    }
    return dao.runAtomic(true, conn -> {
      GuildExpeditionSchema.ensureSchema(conn);
      List<long[]> toRefund = new ArrayList<>();
      String query = winnerGuildId > 0
          ? "SELECT guild_id, bid_point FROM guild_siege_bid "
              + "WHERE cycle_key=? AND zone_id=? AND guild_id!=?"
          : "SELECT guild_id, bid_point FROM guild_siege_bid WHERE cycle_key=? AND zone_id=?";
      try (PreparedStatement ps = conn.prepareStatement(query)) {
        ps.setString(1, cycleKey);
        ps.setInt(2, zoneId);
        if (winnerGuildId > 0) {
          ps.setInt(3, winnerGuildId);
        }
        try (ResultSet rs = ps.executeQuery()) {
          while (rs.next()) {
            toRefund.add(new long[] {rs.getInt(1), rs.getLong(2)});
          }
        }
      }
      long totalRefunded = 0L;
      for (long[] row : toRefund) {
        int guildId = (int) row[0];
        long amount = row[1];
        if (amount > 0L) {
          creditGuildSiegePoint(conn, guildId, amount);
          totalRefunded += amount;
        }
        deleteSiegeBid(conn, cycleKey, zoneId, guildId);
      }
      return totalRefunded;
    });
  }

  private static boolean debitGuildSiegePoint(Connection conn, int guildId, long delta)
      throws SQLException {
    if (delta <= 0L) {
      return false;
    }
    String sql = "UPDATE guild_siege_stats SET point=point-? WHERE guild_id=? AND point>=?";
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setLong(1, delta);
      ps.setInt(2, guildId);
      ps.setLong(3, delta);
      return ps.executeUpdate() == 1;
    }
  }

  private static void upsertGuildSiegeBid(
      Connection conn, String cycleKey, int zoneId, int guildId, int bidPoint, long nowSec)
      throws SQLException {
    String sql = "INSERT INTO guild_siege_bid(cycle_key,zone_id,guild_id,bid_point,updated_at) "
        + "VALUES(?,?,?,?,?) ON CONFLICT(cycle_key,zone_id,guild_id) "
        + "DO UPDATE SET bid_point=excluded.bid_point, updated_at=excluded.updated_at";
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setString(1, cycleKey);
      ps.setInt(2, zoneId);
      ps.setInt(3, guildId);
      ps.setInt(4, bidPoint);
      ps.setLong(5, nowSec);
      ps.executeUpdate();
    }
  }

  private static void creditGuildSiegePoint(Connection conn, int guildId, long delta)
      throws SQLException {
    if (delta <= 0L) {
      return;
    }
    String sql = "INSERT INTO guild_siege_stats(guild_id,point) VALUES(?,?) "
        + "ON CONFLICT(guild_id) DO UPDATE SET point=point+excluded.point";
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setInt(1, guildId);
      ps.setLong(2, delta);
      ps.executeUpdate();
    }
  }

  private static void refundOutbidGuilds(
      Connection conn, String cycleKey, int zoneId, int bidderGuildId, int bidPoint)
      throws SQLException {
    List<long[]> outbid = new ArrayList<>();
    String sql = "SELECT guild_id, bid_point FROM guild_siege_bid "
        + "WHERE cycle_key=? AND zone_id=? AND guild_id!=? AND bid_point<?";
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setString(1, cycleKey);
      ps.setInt(2, zoneId);
      ps.setInt(3, bidderGuildId);
      ps.setInt(4, bidPoint);
      try (ResultSet rs = ps.executeQuery()) {
        while (rs.next()) {
          outbid.add(new long[] {rs.getInt(1), rs.getLong(2)});
        }
      }
    }
    for (long[] row : outbid) {
      int otherGuildId = (int) row[0];
      long refund = row[1];
      if (refund > 0L) {
        creditGuildSiegePoint(conn, otherGuildId, refund);
      }
      deleteSiegeBid(conn, cycleKey, zoneId, otherGuildId);
    }
  }

  private static void deleteSiegeBid(
      Connection conn, String cycleKey, int zoneId, int guildId) throws SQLException {
    String sql = "DELETE FROM guild_siege_bid WHERE cycle_key=? AND zone_id=? AND guild_id=?";
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setString(1, cycleKey);
      ps.setInt(2, zoneId);
      ps.setInt(3, guildId);
      ps.executeUpdate();
    }
  }
}
