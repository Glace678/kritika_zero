// 【职责】记录占城、公会出席与原生区号、禁用技能列表。
// 【上下游】GuildExpeditionService 保留原入口，本模块只管具体业务。
// 【不变量】保存旧存档已有的区域和值，保持解析边界和顺序。
// 【修改指南】先核对正常 SQLite 落盘与原 P12 报文，再改行为。
package org.jfzr.pvp;

import static org.jfzr.pvp.GuildSiegeParticipation.MAX_BANNED_SKILLS;

import java.nio.charset.StandardCharsets;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.DateTimeException;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.TreeSet;
import org.jfzr.data.dao.P12WaveStateDao.BusinessRejectionException;
import org.jfzr.data.dao.P12WaveStateDao;
import org.jfzr.game.GuildSync;
import org.jfzr.protocol.P12BinaryWireCodec;

final class GuildSiegePresence {
  private GuildSiegePresence() {}

  static void occupySiegeZone(
      P12WaveStateDao dao, int guildId, int zoneId, boolean isAttackWin) {
    if (dao == null || guildId <= 0 || zoneId <= 0) {
      throw new BusinessRejectionException("Invalid siege zone occupation request");
    }
    long nowSec = System.currentTimeMillis() / 1000L;
    dao.runAtomic(true, conn -> {
      GuildExpeditionSchema.ensureSchema(conn);
      occupySiegeZoneAtomic(conn, guildId, zoneId, isAttackWin, nowSec);
      return null;
    });
    GuildSync.refreshGuild(dao.database(), guildId);
  }

  static void occupySiegeZoneAtomic(
      Connection conn, int guildId, int zoneId, boolean isAttackWin, long nowSec)
      throws SQLException {
    String zoneSql = "INSERT INTO guild_siege_zone(zone_id,owner_guild_id,occupied_at,state) "
        + "VALUES(?,?,?,'OCCUPIED') ON CONFLICT(zone_id) DO UPDATE SET "
        + "owner_guild_id=excluded.owner_guild_id, occupied_at=excluded.occupied_at, state='OCCUPIED'";
    try (PreparedStatement ps = conn.prepareStatement(zoneSql)) {
      ps.setInt(1, zoneId);
      ps.setInt(2, guildId);
      ps.setLong(3, nowSec);
      ps.executeUpdate();
    }
    String winCol = isAttackWin ? "attack_win_count" : "defence_win_count";
    String statsSql = "INSERT INTO guild_siege_stats(guild_id," + winCol + ") VALUES(?,1) "
        + "ON CONFLICT(guild_id) DO UPDATE SET " + winCol + "=" + winCol + "+1";
    try (PreparedStatement ps = conn.prepareStatement(statsSql)) {
      ps.setInt(1, guildId);
      ps.executeUpdate();
    }
  }

  static void recordSiegeAttendance(
      P12WaveStateDao dao, int guildId, int characterId, int zoneId) {
    if (dao == null || guildId <= 0 || characterId <= 0 || zoneId <= 0) {
      throw new BusinessRejectionException("Invalid siege attendance record");
    }
    long nowSec = System.currentTimeMillis() / 1000L;
    dao.runAtomic(true, conn -> {
      GuildExpeditionSchema.ensureSchema(conn);
      recordSiegeAttendanceAtomic(conn, guildId, characterId, zoneId, nowSec);
      return null;
    });
    GuildSync.refreshGuild(dao.database(), guildId);
  }

  static void recordSiegeAttendanceAtomic(
      Connection conn, int guildId, int characterId, int zoneId, long nowSec)
      throws SQLException {
    GuildExpeditionRuns.requireGuildMember(conn, guildId, characterId);
    String existing = loadAttendedZones(conn, guildId, characterId);
    String merged = mergeAttendedZone(existing, zoneId, nowSec);
    String sql = "INSERT INTO guild_siege_member_progress(guild_id,character_id,attended_zones) "
        + "VALUES(?,?,?) ON CONFLICT(guild_id,character_id) DO UPDATE SET attended_zones=excluded.attended_zones";
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setInt(1, guildId);
      ps.setInt(2, characterId);
      ps.setString(3, merged);
      ps.executeUpdate();
    }
  }

  static String loadAttendedZones(Connection conn, int guildId, int characterId)
      throws SQLException {
    String sql = "SELECT attended_zones FROM guild_siege_member_progress "
        + "WHERE guild_id=? AND character_id=?";
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setInt(1, guildId);
      ps.setInt(2, characterId);
      try (ResultSet rs = ps.executeQuery()) {
        return rs.next() ? rs.getString(1) : "";
      }
    }
  }

  private static String mergeAttendedZone(String existing, int zoneId, long nowSec) {
    Map<Integer, Long> map = new LinkedHashMap<>();
    if (existing != null && !existing.isBlank()) {
      for (String token : existing.split(",")) {
        String trimmed = token.trim();
        if (trimmed.isEmpty()) {
          continue;
        }
        String[] parts = trimmed.split(":", 2);
        try {
          int z = Integer.parseInt(parts[0].trim());
          long ts = parts.length > 1 ? Long.parseLong(parts[1].trim()) : nowSec;
          if (z > 0) {
            map.put(z, ts);
          }
        } catch (NumberFormatException ignored) {
          // ignore malformed historical token
        }
      }
    }
    map.put(zoneId, nowSec);
    StringBuilder sb = new StringBuilder();
    for (Map.Entry<Integer, Long> e : map.entrySet()) {
      if (sb.length() > 0) {
        sb.append(',');
      }
      sb.append(e.getKey()).append(':').append(e.getValue());
    }
    return sb.toString();
  }

  static boolean isZoneOccupiedByGuild(Connection conn, int zoneId, int guildId)
      throws SQLException {
    String sql = "SELECT 1 FROM guild_siege_zone "
        + "WHERE zone_id=? AND owner_guild_id=? AND state='OCCUPIED' LIMIT 1";
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setInt(1, zoneId);
      ps.setInt(2, guildId);
      try (ResultSet rs = ps.executeQuery()) {
        return rs.next();
      }
    }
  }

  static boolean hasAttendedZone(
      String attendedZones, int zoneId, String expectedCycleKey) {
    if (attendedZones == null || attendedZones.isBlank()
        || zoneId <= 0 || expectedCycleKey == null || expectedCycleKey.isBlank()) {
      return false;
    }
    for (String token : attendedZones.split(",")) {
      if (matchesAttendedZoneToken(token, zoneId, expectedCycleKey)) {
        return true;
      }
    }
    return false;
  }

  private static boolean matchesAttendedZoneToken(
      String token, int zoneId, String expectedCycleKey) {
    String trimmed = token.trim();
    if (trimmed.isEmpty()) {
      return false;
    }
    String[] parts = trimmed.split(":", 2);
    if (parts.length < 2) {
      return false;
    }
    try {
      int parsedZoneId = Integer.parseInt(parts[0].trim());
      long epochSec = Long.parseLong(parts[1].trim());
      if (parsedZoneId != zoneId || epochSec <= 0L) {
        return false;
      }
      long epochMillis = Math.multiplyExact(epochSec, 1000L);
      return expectedCycleKey.equals(GuildExpeditionService.siegeCycleKey(epochMillis));
    } catch (NumberFormatException | ArithmeticException | DateTimeException malformed) {
      return false;
    }
  }

  static int parseZoneId(byte[] body) {
    if (body == null || body.length < 4) {
      return 0;
    }
    if (body.length == 4) {
      int raw = readLeInt(body, 0);
      return raw > 0 ? raw : 0;
    }
    if (body.length < 6) {
      return 0;
    }
    int codeUnits = (body[0] & 0xFF) | ((body[1] & 0xFF) << 8);
    if (codeUnits < 2
        || 2 + codeUnits * 2 != body.length
        || body[body.length - 1] != 0
        || body[body.length - 2] != 0) {
      return 0;
    }
    String text = new String(body, 2, (codeUnits - 1) * 2, StandardCharsets.UTF_16LE).trim();
    return parseTrailingPositiveInt(text);
  }

  private static int parseTrailingPositiveInt(String text) {
    if (text == null || text.isEmpty()) {
      return 0;
    }
    int end = text.length();
    int start = end;
    while (start > 0 && Character.isDigit(text.charAt(start - 1))) {
      start--;
    }
    if (start == end) {
      return 0;
    }
    try {
      int val = Integer.parseInt(text.substring(start, end));
      return val > 0 ? val : 0;
    } catch (NumberFormatException ignored) {
      return 0;
    }
  }

  static List<Integer> parseSkillIds(byte[] body) {
    if (body == null || body.length < 4 || (body.length % 4) != 0) {
      return List.of();
    }
    int offset = resolveSkillIdsOffset(body);
    if (offset < 0 || offset >= body.length) {
      return List.of();
    }
    int count = (body.length - offset) / 4;
    if (count <= 0 || count > MAX_BANNED_SKILLS) {
      return List.of();
    }
    TreeSet<Integer> ids = new TreeSet<>();
    for (int pos = offset; pos < body.length; pos += 4) {
      int skillId = readLeInt(body, pos);
      if (skillId <= 0) {
        return List.of();
      }
      ids.add(skillId);
    }
    return new ArrayList<>(ids);
  }

  private static int resolveSkillIdsOffset(byte[] body) {
    if (body.length >= 8) {
      int secondWord = (body[2] & 0xFF) | ((body[3] & 0xFF) << 8);
      if (secondWord == P12BinaryWireCodec.ARRAY_TYPE_TAG) {
        long declared = Integer.toUnsignedLong(readLeInt(body, 4));
        return declared > 0L && declared <= MAX_BANNED_SKILLS && 8L + declared * 4L == body.length
            ? 8
            : -1;
      }
    }
    int first = readLeInt(body, 0);
    if (first <= 0) {
      return -1;
    }
    if (first <= MAX_BANNED_SKILLS) {
      return 4L + first * 4L == body.length ? 4 : -1;
    }
    return 0;
  }

  static String joinInts(List<Integer> values) {
    StringBuilder sb = new StringBuilder();
    for (int i = 0; i < values.size(); i++) {
      if (i > 0) {
        sb.append(',');
      }
      sb.append(values.get(i));
    }
    return sb.toString();
  }

  static int readLeInt(byte[] body, int offset) {
    return (body[offset] & 0xFF)
        | ((body[offset + 1] & 0xFF) << 8)
        | ((body[offset + 2] & 0xFF) << 16)
        | ((body[offset + 3] & 0xFF) << 24);
  }
}
