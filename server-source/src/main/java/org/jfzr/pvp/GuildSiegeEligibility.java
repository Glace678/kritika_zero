// 【职责】读取角色、公会、规则和攻城资格。
// 【上下游】GuildExpeditionService 保留原入口，本模块只管具体业务。
// 【不变量】只读查询不能创建公会记录或授予新资格。
// 【修改指南】先核对正常 SQLite 落盘与原 P12 报文，再改行为。
package org.jfzr.pvp;

import static org.jfzr.pvp.GuildExpeditionService.AUTH_MASK_MANAGER;
import static org.jfzr.pvp.GuildExpeditionService.DEFAULT_MIN_SIEGE_GUILD_LEVEL;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import org.jfzr.data.dao.P12WaveStateDao.BusinessRejectionException;
import org.jfzr.pvp.GuildExpeditionService.GuildMemberContext;

final class GuildSiegeEligibility {
  private GuildSiegeEligibility() {}

  private static final int SIEGE_AUTHORITY_BIT = 1;

  static GuildMemberContext findSiegeMember(Connection conn, int characterId)
      throws SQLException {
    GuildMemberContext ctx = loadGuildMemberContext(conn, characterId);
    if (ctx == null || ctx.novice() || ctx.level() < minSiegeGuildLevel(conn)) {
      return null;
    }
    return ctx;
  }

  static GuildMemberContext findSiegeOfficer(Connection conn, int characterId)
      throws SQLException {
    GuildMemberContext ctx = findSiegeMember(conn, characterId);
    if (ctx == null) {
      return null;
    }
    boolean isMaster = "MASTER".equalsIgnoreCase(ctx.grade());
    boolean isManager = "MANAGER".equalsIgnoreCase(ctx.grade());
    if (!isMaster && !isManager) {
      return null;
    }
    if (isManager && !hasManagerSiegeAuthority(conn, ctx.guildId())) {
      return null;
    }
    return ctx;
  }

  static GuildMemberContext requireSiegeMember(Connection conn, int characterId)
      throws SQLException {
    GuildMemberContext ctx = findSiegeMember(conn, characterId);
    if (ctx == null) {
      throw new BusinessRejectionException("UNAUTHORIZED");
    }
    return ctx;
  }

  static GuildMemberContext requireSiegeOfficer(Connection conn, int characterId)
      throws SQLException {
    GuildMemberContext ctx = findSiegeOfficer(conn, characterId);
    if (ctx == null) {
      throw new BusinessRejectionException("UNAUTHORIZED");
    }
    return ctx;
  }

  static GuildMemberContext loadGuildMemberContext(Connection conn, int characterId)
      throws SQLException {
    if (!PvpMatchService.hasTable(conn, "guild_member")
        || !PvpMatchService.hasTable(conn, "game_guild")) {
      return null;
    }
    String sql = "SELECT gm.guild_id, gm.grade, g.level, g.novice "
        + "FROM guild_member gm JOIN game_guild g ON g.id = gm.guild_id "
        + "WHERE gm.character_id = ?";
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setInt(1, characterId);
      try (ResultSet rs = ps.executeQuery()) {
        if (!rs.next()) {
          return null;
        }
        return new GuildMemberContext(
            rs.getInt(1), rs.getString(2), rs.getInt(3), rs.getInt(4) != 0);
      }
    }
  }

  private static int minSiegeGuildLevel(Connection conn) throws SQLException {
    if (!PvpMatchService.hasTable(conn, "guild_rule")) {
      return DEFAULT_MIN_SIEGE_GUILD_LEVEL;
    }
    String sql = "SELECT value FROM guild_rule "
        + "WHERE key IN ('SiegeUnlockLevel','SiegeCreatableLevel','MinSiegeGuildLevel') LIMIT 1";
    try (Statement stmt = conn.createStatement(); ResultSet rs = stmt.executeQuery(sql)) {
      if (rs.next()) {
        try {
          return Math.max(1, Integer.parseInt(rs.getString(1).trim()));
        } catch (NumberFormatException ignored) {
          return DEFAULT_MIN_SIEGE_GUILD_LEVEL;
        }
      }
    }
    return DEFAULT_MIN_SIEGE_GUILD_LEVEL;
  }

  static int readGuildRulePositiveInt(
      Connection conn, int defaultValue, int maxValue, String... keys) throws SQLException {
    long value = readGuildRulePositiveLong(conn, defaultValue, maxValue, keys);
    return (int) Math.min(maxValue, value);
  }

  static long readGuildRulePositiveLong(
      Connection conn, long defaultValue, long maxValue, String... keys) throws SQLException {
    if (keys.length == 0 || !PvpMatchService.hasTable(conn, "guild_rule")) {
      return defaultValue;
    }
    String placeholders = String.join(",", java.util.Collections.nCopies(keys.length, "?"));
    String sql = "SELECT value FROM guild_rule WHERE key IN (" + placeholders + ") LIMIT 1";
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      for (int i = 0; i < keys.length; i++) {
        ps.setString(i + 1, keys[i]);
      }
      try (ResultSet rs = ps.executeQuery()) {
        if (!rs.next()) {
          return defaultValue;
        }
        return parsePositiveBoundedLong(rs.getString(1), defaultValue, maxValue);
      }
    }
  }

  private static long parsePositiveBoundedLong(String raw, long defaultValue, long maxValue) {
    if (raw == null || raw.isBlank()) {
      return defaultValue;
    }
    try {
      long parsed = Long.parseLong(raw.trim());
      return parsed > 0L ? Math.min(maxValue, parsed) : defaultValue;
    } catch (NumberFormatException ignored) {
      return defaultValue;
    }
  }

  private static boolean hasManagerSiegeAuthority(Connection conn, int guildId)
      throws SQLException {
    if (!PvpMatchService.hasTable(conn, "guild_management_authority")) {
      return true;
    }
    String sql = "SELECT granted_mask FROM guild_management_authority "
        + "WHERE guild_id=? AND authority_key='SIEGE' LIMIT 1";
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setInt(1, guildId);
      try (ResultSet rs = ps.executeQuery()) {
        return !rs.next() || (rs.getInt(1) & AUTH_MASK_MANAGER) != 0;
      }
    }
  }

  static long lookupReadOnlyGuildId(Connection conn, int characterId) throws SQLException {
    if (characterId <= 0 || !PvpMatchService.hasTable(conn, "guild_member")) {
      return 0L;
    }
    try (PreparedStatement ps = conn.prepareStatement(
        "SELECT guild_id FROM guild_member WHERE character_id=?")) {
      ps.setInt(1, characterId);
      try (ResultSet rs = ps.executeQuery()) {
        return rs.next() ? rs.getLong(1) : 0L;
      }
    }
  }

  static long readExistingBid(
      Connection conn, String cycleKey, int zoneId, int guildId) throws SQLException {
    String sql = "SELECT bid_point FROM guild_siege_bid "
        + "WHERE cycle_key=? AND zone_id=? AND guild_id=?";
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setString(1, cycleKey);
      ps.setInt(2, zoneId);
      ps.setInt(3, guildId);
      try (ResultSet rs = ps.executeQuery()) {
        return rs.next() ? rs.getLong(1) : 0L;
      }
    }
  }

  static void ensureGuildSiegeStatsRow(Connection conn, int guildId) throws SQLException {
    try (PreparedStatement ps = conn.prepareStatement(
        "INSERT OR IGNORE INTO guild_siege_stats(guild_id) VALUES(?)")) {
      ps.setInt(1, guildId);
      ps.executeUpdate();
    }
  }
}
