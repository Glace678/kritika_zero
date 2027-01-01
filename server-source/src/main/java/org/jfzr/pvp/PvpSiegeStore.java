// 【职责】攻城战区的入场、退出、资格状态及结果写入。
// 【上下游】攻城业务在既有事务内更新团队与战区名册。
// 【不变量】保留原有公会资格、队伍和结算规则。
// 【修改指引】核对入场、离开、结果写入及角色权限边界。
package org.jfzr.pvp;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import org.jfzr.pvp.PvpMatchStore.ActiveRoomInfo;
import org.jfzr.pvp.PvpMatchStore.SiegeJoinOutcome;
import org.jfzr.pvp.PvpMatchStore.SiegeKickOutcome;

final class PvpSiegeStore {
  private PvpSiegeStore() {}

  private record SiegeEntryRow(int zoneIndex, long guildId, int characterId, String playerName,
      String state, int roomSerial) {}

  static SiegeJoinOutcome joinSiegeEntry(
      Connection conn, int zoneIndex, long guildId, int characterId, String playerName,
      boolean isWatch, long now) throws SQLException {
    if (zoneIndex < 0 || guildId <= 0L || characterId <= 0) {
      return new SiegeJoinOutcome(false, 0, 0, 0.0f);
    }
    GuildExpeditionService.GuildMemberContext member =
        GuildExpeditionService.findSiegeMember(conn, characterId);
    if (member == null || member.guildId() != guildId
        || !verifySiegeGuildMembership(conn, guildId, characterId)) {
      return new SiegeJoinOutcome(false, 0, 0, 0.0f);
    }
    int roomSerial = findOrCreateSiegeRoom(conn, zoneIndex, characterId, now);
    if (roomSerial <= 0) {
      return new SiegeJoinOutcome(false, 0, 0, 0.0f);
    }
    String safeName = playerName == null ? "" : playerName;
    if (isWatch) {
      PvpRoomControlStore.upsertWatcher(conn, roomSerial, characterId, safeName, now);
    } else if (!joinSiegeRoomMember(conn, roomSerial, zoneIndex, guildId, characterId, safeName)) {
      return new SiegeJoinOutcome(false, 0, 0, 0.0f);
    }
    String entryState = isWatch ? "WATCHING" : "JOINED";
    int watchFlag = isWatch ? 1 : 0;
    upsertSiegeEntryRow(conn, zoneIndex, guildId, characterId, safeName, entryState,
        roomSerial, watchFlag, now);
    if (!isWatch) {
      ensureSiegeResultRow(conn, zoneIndex, guildId, now);
    }
    long[] stepInfo = loadSiegeStep(conn, zoneIndex, guildId);
    float elapsed = stepInfo[1] > 0L ? Math.max(0.0f, (now - stepInfo[1]) / 1000.0f) : 0.0f;
    return new SiegeJoinOutcome(true, roomSerial, (int) stepInfo[0], elapsed);
  }

  private static int findOrCreateSiegeRoom(
      Connection conn, int zoneIndex, int hostId, long now) throws SQLException {
    String battleType = "SIEGE_Z" + zoneIndex;
    String findSql = "SELECT room_serial FROM pvp_room WHERE mode='GUILD_SIEGE' AND battle_type=? "
        + "AND state NOT IN ('SETTLED','DISBANDED') ORDER BY room_serial DESC LIMIT 1";
    try (PreparedStatement ps = conn.prepareStatement(findSql)) {
      ps.setString(1, battleType);
      try (ResultSet rs = ps.executeQuery()) {
        if (rs.next()) {
          return rs.getInt(1);
        }
      }
    }
    return PvpRoomJoinStore.insertRoom(conn, "GuildSiege-" + zoneIndex, hostId, "GUILD_SIEGE",
        battleType, "SiegeZone" + zoneIndex, 8, 3, false, false, now);
  }

  private static boolean joinSiegeRoomMember(
      Connection conn, int roomSerial, int zoneIndex, long guildId,
      int characterId, String playerName) throws SQLException {
    int team = resolveSiegeTeam(conn, roomSerial, zoneIndex, guildId);
    return PvpRoomJoinStore.joinRoom(conn, roomSerial, characterId, playerName, team);
  }

  private static int resolveSiegeTeam(
      Connection conn, int roomSerial, int zoneIndex, long guildId) throws SQLException {
    String sameGuildSql = "SELECT m.team FROM pvp_room_member m "
        + "JOIN pvp_guild_siege_entry e ON e.character_id=m.character_id "
        + "WHERE m.room_serial=? AND e.zone_index=? AND e.guild_id=? AND e.state='JOINED' LIMIT 1";
    try (PreparedStatement ps = conn.prepareStatement(sameGuildSql)) {
      ps.setInt(1, roomSerial);
      ps.setInt(2, zoneIndex);
      ps.setLong(3, guildId);
      try (ResultSet rs = ps.executeQuery()) {
        if (rs.next()) {
          return rs.getInt(1) == 2 ? 2 : 1;
        }
      }
    }
    String countSql = "SELECT COUNT(*) FROM pvp_room_member WHERE room_serial=? AND team=1";
    try (PreparedStatement ps = conn.prepareStatement(countSql)) {
      ps.setInt(1, roomSerial);
      try (ResultSet rs = ps.executeQuery()) {
        return rs.next() && rs.getInt(1) > 0 ? 2 : 1;
      }
    }
  }

  private static void upsertSiegeEntryRow(
      Connection conn, int zoneIndex, long guildId, int characterId, String name,
      String state, int roomSerial, int isWatch, long now) throws SQLException {
    String sql = "INSERT INTO pvp_guild_siege_entry("
        + "zone_index,guild_id,character_id,player_name,state,room_serial,is_watch,updated_at) "
        + "VALUES(?,?,?,?,?,?,?,?) ON CONFLICT(zone_index,character_id) DO UPDATE SET "
        + "guild_id=excluded.guild_id, player_name=excluded.player_name, state=excluded.state, "
        + "room_serial=excluded.room_serial, is_watch=excluded.is_watch, updated_at=excluded.updated_at";
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setInt(1, zoneIndex);
      ps.setLong(2, guildId);
      ps.setInt(3, characterId);
      ps.setString(4, name);
      ps.setString(5, state);
      ps.setInt(6, roomSerial);
      ps.setInt(7, isWatch);
      ps.setLong(8, now);
      ps.executeUpdate();
    }
  }

  private static void ensureSiegeResultRow(
      Connection conn, int zoneIndex, long guildId, long now) throws SQLException {
    String sql = "INSERT OR IGNORE INTO pvp_guild_siege_result("
        + "zone_index,guild_id,score,is_winner,state,step,step_started_at,updated_at) "
        + "VALUES(?,?,0,0,'ACTIVE',1,?,?)";
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setInt(1, zoneIndex);
      ps.setLong(2, guildId);
      ps.setLong(3, now);
      ps.setLong(4, now);
      ps.executeUpdate();
    }
  }

  private static long[] loadSiegeStep(Connection conn, int zoneIndex, long guildId)
      throws SQLException {
    String sql = "SELECT step, step_started_at FROM pvp_guild_siege_result "
        + "WHERE zone_index=? AND guild_id=?";
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setInt(1, zoneIndex);
      ps.setLong(2, guildId);
      try (ResultSet rs = ps.executeQuery()) {
        return rs.next() ? new long[] {rs.getInt(1), rs.getLong(2)} : new long[] {1L, 0L};
      }
    }
  }

  static SiegeKickOutcome kickSiegeEntry(
      Connection conn, int zoneIndex, long guildId, int actorId, String targetPlayerId, long now)
      throws SQLException {
    String safeTarget = targetPlayerId == null ? "" : targetPlayerId.trim();
    if (zoneIndex < 0 || guildId <= 0L || actorId <= 0 || safeTarget.isEmpty()) {
      return new SiegeKickOutcome(false, guildId, safeTarget);
    }
    GuildExpeditionService.GuildMemberContext actor =
        GuildExpeditionService.findSiegeOfficer(conn, actorId);
    if (actor == null || actor.guildId() != guildId) {
      return new SiegeKickOutcome(false, guildId, safeTarget);
    }
    if (!isJoinedSiegeMember(conn, zoneIndex, guildId, actorId)) {
      return new SiegeKickOutcome(false, guildId, safeTarget);
    }
    if (!hasSiegeKickAuthority(conn, guildId, actorId)) {
      return new SiegeKickOutcome(false, guildId, safeTarget);
    }
    SiegeEntryRow target = findSiegeEntryTarget(conn, zoneIndex, guildId, safeTarget);
    if (target == null || target.characterId() == actorId || !"JOINED".equals(target.state())) {
      return new SiegeKickOutcome(false, guildId, safeTarget);
    }
    if (!canKickTargetByGrade(conn, actor, target.characterId())) {
      return new SiegeKickOutcome(false, guildId, safeTarget);
    }
    String sql = "UPDATE pvp_guild_siege_entry SET state='KICKED', updated_at=? "
        + "WHERE zone_index=? AND guild_id=? AND character_id=? AND state='JOINED' AND is_watch=0";
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setLong(1, now);
      ps.setInt(2, zoneIndex);
      ps.setLong(3, guildId);
      ps.setInt(4, target.characterId());
      if (ps.executeUpdate() <= 0) {
        return new SiegeKickOutcome(false, guildId, safeTarget);
      }
    }
    releaseSiegeRoomSeat(conn, target.roomSerial(), target.characterId(), now);
    String kickedName = target.playerName().isEmpty() ? safeTarget : target.playerName();
    return new SiegeKickOutcome(true, guildId, kickedName);
  }

  private static boolean canKickTargetByGrade(
      Connection conn, GuildExpeditionService.GuildMemberContext actor, int targetCharacterId)
      throws SQLException {
    if ("MASTER".equalsIgnoreCase(actor.grade())) {
      return true;
    }
    GuildExpeditionService.GuildMemberContext target =
        GuildExpeditionService.loadGuildMemberContext(conn, targetCharacterId);
    return target == null || !"MASTER".equalsIgnoreCase(target.grade());
  }

  private static boolean isJoinedSiegeMember(
      Connection conn, int zoneIndex, long guildId, int characterId) throws SQLException {
    String sql = "SELECT 1 FROM pvp_guild_siege_entry "
        + "WHERE zone_index=? AND guild_id=? AND character_id=? AND state='JOINED' AND is_watch=0 LIMIT 1";
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setInt(1, zoneIndex);
      ps.setLong(2, guildId);
      ps.setInt(3, characterId);
      try (ResultSet rs = ps.executeQuery()) {
        return rs.next();
      }
    }
  }

  private static SiegeEntryRow findSiegeEntryTarget(
      Connection conn, int zoneIndex, long guildId, String targetPlayerId) throws SQLException {
    String sql = "SELECT zone_index, guild_id, character_id, player_name, state, room_serial "
        + "FROM pvp_guild_siege_entry WHERE zone_index=? AND guild_id=? "
        + "AND (player_name=? OR CAST(character_id AS TEXT)=?) LIMIT 1";
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setInt(1, zoneIndex);
      ps.setLong(2, guildId);
      ps.setString(3, targetPlayerId);
      ps.setString(4, targetPlayerId);
      try (ResultSet rs = ps.executeQuery()) {
        if (!rs.next()) {
          return null;
        }
        return new SiegeEntryRow(rs.getInt(1), rs.getLong(2), rs.getInt(3),
            rs.getString(4), rs.getString(5), rs.getInt(6));
      }
    }
  }

  static boolean leaveSiegeEntry(
      Connection conn, int zoneIndexOrNegative, int characterId, long now) throws SQLException {
    if (characterId <= 0) {
      return false;
    }
    SiegeEntryRow entry = findActiveSiegeEntry(conn, zoneIndexOrNegative, characterId);
    if (entry == null) {
      return false;
    }
    String sql = "UPDATE pvp_guild_siege_entry SET state='LEFT', updated_at=? "
        + "WHERE zone_index=? AND character_id=?";
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setLong(1, now);
      ps.setInt(2, entry.zoneIndex());
      ps.setInt(3, characterId);
      ps.executeUpdate();
    }
    releaseSiegeRoomSeat(conn, entry.roomSerial(), characterId, now);
    return true;
  }

  private static SiegeEntryRow findActiveSiegeEntry(
      Connection conn, int zoneIndexOrNegative, int characterId) throws SQLException {
    return findActiveSiegeEntry(conn, zoneIndexOrNegative, characterId, false);
  }

  private static SiegeEntryRow findActiveSiegeEntry(
      Connection conn, int zoneIndexOrNegative, int characterId, boolean excludeWatchers)
      throws SQLException {
    String watchClause =
        excludeWatchers && PvpSchemaStore.hasColumn(conn, "pvp_guild_siege_entry", "is_watch")
            ? " AND is_watch=0"
            : "";
    String sql = zoneIndexOrNegative >= 0
        ? "SELECT zone_index, guild_id, character_id, player_name, state, room_serial "
            + "FROM pvp_guild_siege_entry WHERE zone_index=? AND character_id=? "
            + (excludeWatchers ? "AND state='JOINED'" + watchClause : "AND state IN ('JOINED','WATCHING')")
            + " LIMIT 1"
        : "SELECT zone_index, guild_id, character_id, player_name, state, room_serial "
            + "FROM pvp_guild_siege_entry WHERE character_id=? "
            + (excludeWatchers ? "AND state='JOINED'" + watchClause : "AND state IN ('JOINED','WATCHING')")
            + " ORDER BY updated_at DESC LIMIT 1";
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      if (zoneIndexOrNegative >= 0) {
        ps.setInt(1, zoneIndexOrNegative);
        ps.setInt(2, characterId);
      } else {
        ps.setInt(1, characterId);
      }
      try (ResultSet rs = ps.executeQuery()) {
        if (!rs.next()) {
          return null;
        }
        return new SiegeEntryRow(rs.getInt(1), rs.getLong(2), rs.getInt(3),
            rs.getString(4), rs.getString(5), rs.getInt(6));
      }
    }
  }

  private static void releaseSiegeRoomSeat(
      Connection conn, int roomSerial, int characterId, long now) throws SQLException {
    if (roomSerial <= 0) {
      return;
    }
    PvpRoomControlStore.removeWatcher(conn, roomSerial, characterId);
    PvpRoomJoinStore.removeRoomMember(conn, roomSerial, characterId);
    ActiveRoomInfo room = PvpRoomJoinStore.loadActiveRoomInfo(conn, roomSerial);
    if (room == null || "SETTLED".equals(room.state()) || "DISBANDED".equals(room.state())) {
      return;
    }
    int nextHost = PvpRoomJoinStore.findNextHostInRoom(conn, roomSerial);
    if (nextHost <= 0) {
      PvpSeasonStore.markRoomSettled(conn, roomSerial, now);
    } else if (room.hostId() == characterId) {
      PvpRoomJoinStore.updateRoomHost(conn, roomSerial, nextHost, now);
    }
  }

  static void upsertSiegeResult(
      Connection conn, int zoneIndex, long guildId, int score, boolean winner,
      String state, int step, long now) throws SQLException {
    String safeState = state == null || state.isBlank() ? "ACTIVE" : state;
    int safeStep = Math.max(1, step);
    String sql = "INSERT INTO pvp_guild_siege_result("
        + "zone_index,guild_id,score,is_winner,state,step,step_started_at,updated_at) "
        + "VALUES(?,?,?,?,?,?,?,?) ON CONFLICT(zone_index,guild_id) DO UPDATE SET "
        + "score=excluded.score, is_winner=excluded.is_winner, state=excluded.state, "
        + "step=excluded.step, updated_at=excluded.updated_at";
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setInt(1, zoneIndex);
      ps.setLong(2, guildId);
      ps.setInt(3, Math.max(0, score));
      ps.setInt(4, winner ? 1 : 0);
      ps.setString(5, safeState);
      ps.setInt(6, safeStep);
      ps.setLong(7, now);
      ps.setLong(8, now);
      ps.executeUpdate();
    }
  }

  static boolean refreshSiegeState(
      Connection conn, int zoneIndexOrNeg, int characterId) throws SQLException {
    if (conn == null || characterId <= 0
        || !PvpMatchService.hasTable(conn, "pvp_guild_siege_entry")) {
      return false;
    }
    SiegeEntryRow active = findActiveSiegeEntry(conn, zoneIndexOrNeg, characterId, true);
    if (active == null) {
      return false;
    }
    return zoneIndexOrNeg < 0 || active.zoneIndex() == zoneIndexOrNeg;
  }

  private static boolean verifySiegeGuildMembership(
      Connection conn, long guildId, int characterId) throws SQLException {
    if (PvpMatchService.hasTable(conn, "guild_member")) {
      String sql = "SELECT 1 FROM guild_member WHERE character_id=? AND guild_id=? LIMIT 1";
      try (PreparedStatement ps = conn.prepareStatement(sql)) {
        ps.setInt(1, characterId);
        ps.setLong(2, guildId);
        try (ResultSet rs = ps.executeQuery()) {
          return rs.next();
        }
      }
    }
    String conflictSql = "SELECT 1 FROM pvp_guild_siege_entry "
        + "WHERE character_id=? AND state='JOINED' AND guild_id<>? LIMIT 1";
    try (PreparedStatement ps = conn.prepareStatement(conflictSql)) {
      ps.setInt(1, characterId);
      ps.setLong(2, guildId);
      try (ResultSet rs = ps.executeQuery()) {
        return !rs.next();
      }
    }
  }

  private static boolean hasSiegeKickAuthority(
      Connection conn, long guildId, int actorId) throws SQLException {
    if (!PvpMatchService.hasTable(conn, "guild_member")) {
      return true;
    }
    if (!PvpSchemaStore.hasColumn(conn, "guild_member", "grade")) {
      return false;
    }
    String sql = "SELECT grade FROM guild_member WHERE character_id=? AND guild_id=? LIMIT 1";
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setInt(1, actorId);
      ps.setLong(2, guildId);
      try (ResultSet rs = ps.executeQuery()) {
        if (!rs.next()) {
          return false;
        }
        String grade = rs.getString(1);
        return "MASTER".equalsIgnoreCase(grade) || "MANAGER".equalsIgnoreCase(grade);
      }
    }
  }

  static boolean refreshSiegeState(
      Connection conn, int zoneIndexOrNeg, long guildIdOrZero, int characterId, long now)
      throws SQLException {
    if (characterId <= 0) {
      return false;
    }
    SiegeEntryRow active = findActiveSiegeEntry(conn, zoneIndexOrNeg, characterId);
    if (active == null) {
      return false;
    }
    if (guildIdOrZero > 0L && active.guildId() != guildIdOrZero) {
      return false;
    }
    if (!verifySiegeGuildMembership(conn, active.guildId(), characterId)) {
      return false;
    }
    String sql = "UPDATE pvp_guild_siege_result SET updated_at=? WHERE zone_index=? AND guild_id=?";
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setLong(1, now);
      ps.setInt(2, active.zoneIndex());
      ps.setLong(3, active.guildId());
      return ps.executeUpdate() > 0;
    }
  }

  static boolean applySiegeSettlementDelta(
      Connection conn, int zoneIndex, long guildId, int scoreDelta, int stepOverride, long now)
      throws SQLException {
    if (zoneIndex < 0 || guildId <= 0L) {
      return false;
    }
    ensureSiegeResultRow(conn, zoneIndex, guildId, now);
    int nextStep = stepOverride > 0 ? stepOverride : (int) loadSiegeStep(conn, zoneIndex, guildId)[0];
    String sql = "UPDATE pvp_guild_siege_result SET score=MAX(0, score + ?), step=?, updated_at=? "
        + "WHERE zone_index=? AND guild_id=?";
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setInt(1, scoreDelta);
      ps.setInt(2, nextStep);
      ps.setLong(3, now);
      ps.setInt(4, zoneIndex);
      ps.setLong(5, guildId);
      return ps.executeUpdate() > 0;
    }
  }
}
