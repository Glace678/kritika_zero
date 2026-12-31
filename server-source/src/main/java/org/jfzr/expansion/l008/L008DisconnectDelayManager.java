// 【模块职责】管理团本进行中成员断线延迟保护、伤害贡献快照、0xFA8B 广播与 0x555D 无损重连闭环。
// 【上游入口与下游输出】GameHandler 断线钩子与 0x555D 路由调用；复用 RaidInstanceService.markMemberDelayed 与 P12BinaryWireCodec。
// 【线程模型与不变量】所有写变更走 P12WaveStateDao.runAtomic；空库与非 IN_PROGRESS 只读返回 false 零建表；广播仅在事务外异步派发。
// 【安全修改指南（供人类与轻量 AI 阅读）】调整宽限期或封包字段后运行 L008DisconnectDelayRejoinTest 与 PhaseEPvpRaidRegression。
package org.jfzr.expansion.l008;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import org.jfzr.data.dao.P12WaveStateDao;
import org.jfzr.protocol.Packet;
import org.jfzr.pvp.RaidInstanceService;
import org.jfzr.session.Session;

public final class L008DisconnectDelayManager {
  public static final String ENABLED_PROPERTY = "jfzr.l008.delay.enabled";
  public static final int S2C_NOTIFY_DELAY_RAID_MEMBER_INFO = 64139;
  public static final long DEFAULT_GRACE_MS = RaidInstanceService.DEFAULT_DISCONNECT_GRACE_MS;

  static final String TABLE_DELAY_SESSION = "l008_raid_delay_session";
  private static final String DDL_DELAY_SESSION =
      "CREATE TABLE IF NOT EXISTS l008_raid_delay_session ("
          + "raid_serial INTEGER NOT NULL, "
          + "character_id INTEGER NOT NULL, "
          + "account_id INTEGER NOT NULL, "
          + "player_name TEXT NOT NULL, "
          + "channel_id TEXT NOT NULL DEFAULT '', "
          + "saved_damage_dealt INTEGER NOT NULL DEFAULT 0, "
          + "logout_time_ms INTEGER NOT NULL, "
          + "grace_expires_at_ms INTEGER NOT NULL, "
          + "PRIMARY KEY (raid_serial, character_id))";

  private record DisconnectSnapshot(
      int raidSerial, long accountId, String playerName, String channelId,
      long logoutTimeMs, List<Integer> memberIds) {}

  private record RejoinSnapshot(
      int raidSerial, long leaderAccountId, String title, String state,
      String regionId, boolean isRecruit, int currentPhase, int progressPoint,
      List<Integer> memberIds) {}

  private L008DisconnectDelayManager() {}

  public static boolean isEnabled() {
    return Boolean.parseBoolean(System.getProperty(ENABLED_PROPERTY, "true"));
  }

  public static void registerSession(int characterId, Session session) {
    L008DelayPacketBroadcaster.registerSession(characterId, session);
  }

  public static void unregisterSession(int characterId) {
    L008DelayPacketBroadcaster.unregisterSession(characterId);
  }

  public static void unregisterSession(int characterId, Session session) {
    L008DelayPacketBroadcaster.unregisterSession(characterId, session);
  }

  public static void clearSessions() {
    L008DelayPacketBroadcaster.clearSessions();
  }

  public static boolean onDisconnect(P12WaveStateDao dao, int characterId, String channelId) {
    return onDisconnect(dao, characterId, channelId, System.currentTimeMillis(), DEFAULT_GRACE_MS);
  }

  public static boolean onDisconnect(
      P12WaveStateDao dao, int characterId, String channelId, long nowMs, long graceMs) {
    if (!isEnabled() || dao == null || characterId <= 0) {
      return false;
    }
    L008DelayPacketBroadcaster.unregisterSession(characterId);
    int inProgressRaid = findInProgressRaidReadOnly(dao, characterId);
    if (inProgressRaid <= 0) {
      return false;
    }
    long effectiveNow = nowMs > 0L ? nowMs : System.currentTimeMillis();
    long effectiveGrace = graceMs > 0L ? graceMs : DEFAULT_GRACE_MS;
    String normalizedChannel = channelId == null ? "" : channelId;

    DisconnectSnapshot snapshot = dao.runAtomic(true, conn ->
        recordDelaySessionAtomic(conn, inProgressRaid, characterId, normalizedChannel,
            effectiveNow, effectiveNow + effectiveGrace));
    if (snapshot == null) {
      return false;
    }

    boolean marked = RaidInstanceService.markMemberDelayed(
        dao, snapshot.raidSerial(), characterId, effectiveNow);
    if (!marked) {
      deleteDelaySessionSafe(dao, snapshot.raidSerial(), characterId);
      return false;
    }

    Packet notifyPacket = L008DelayPacketBroadcaster.encodeNotifyDelayMember(
        snapshot.raidSerial(), snapshot.accountId(), characterId,
        snapshot.logoutTimeMs(), snapshot.channelId(), snapshot.playerName());
    L008DelayPacketBroadcaster.broadcastToMembers(snapshot.memberIds(), characterId, notifyPacket);
    return true;
  }

  public static boolean handleAutoJoinDelay(
      P12WaveStateDao dao, int characterId, Session session, Map<String, Object> overrides) {
    return handleAutoJoinDelay(dao, characterId, session, 0, System.currentTimeMillis(), overrides);
  }

  public static boolean handleAutoJoinDelay(
      P12WaveStateDao dao, int characterId, Session session,
      int requestedRaidSerial, long nowMs, Map<String, Object> overrides) {
    if (dao == null || characterId <= 0) {
      fillRejoinFailure(overrides);
      return false;
    }
    if (session != null) {
      L008DelayPacketBroadcaster.registerSession(characterId, session);
    }
    long effectiveNow = nowMs > 0L ? nowMs : System.currentTimeMillis();
    RejoinSnapshot snap = dao.runAtomic(true, conn ->
        rejoinDelayedMemberAtomic(conn, characterId, requestedRaidSerial, effectiveNow));
    if (snap == null) {
      fillRejoinFailure(overrides);
      return false;
    }
    if (overrides != null) {
      overrides.put("Result", 0);
      overrides.put("RaidSerial", snap.raidSerial());
      overrides.put("OidPlayer", (long) characterId);
    }
    Packet setRaidInfo = L008DelayPacketBroadcaster.encodeSetRaidInfo(
        snap.raidSerial(), snap.leaderAccountId(), snap.title(), snap.state(),
        snap.regionId(), snap.isRecruit(), snap.currentPhase(), snap.progressPoint());
    L008DelayPacketBroadcaster.broadcastToMembers(snap.memberIds(), 0, setRaidInfo);
    return true;
  }

  static void ensureSchema(Connection conn) throws SQLException {
    try (Statement stmt = conn.createStatement()) {
      stmt.execute(DDL_DELAY_SESSION);
    }
  }

  static boolean tableExists(Connection conn, String tableName) throws SQLException {
    String sql = "SELECT 1 FROM sqlite_master WHERE type='table' AND name=? LIMIT 1";
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setString(1, tableName);
      try (ResultSet rs = ps.executeQuery()) {
        return rs.next();
      }
    }
  }

  private static int findInProgressRaidReadOnly(P12WaveStateDao dao, int characterId) {
    try (Connection conn = dao.database().open()) {
      if (!tableExists(conn, "raid_instance") || !tableExists(conn, "raid_member")) {
        return 0;
      }
      String sql = "SELECT m.raid_serial FROM raid_member m "
          + "JOIN raid_instance r ON r.raid_serial = m.raid_serial "
          + "WHERE m.character_id = ? AND r.state = 'IN_PROGRESS' "
          + "ORDER BY m.raid_serial DESC LIMIT 1";
      try (PreparedStatement ps = conn.prepareStatement(sql)) {
        ps.setInt(1, characterId);
        try (ResultSet rs = ps.executeQuery()) {
          return rs.next() ? rs.getInt(1) : 0;
        }
      }
    } catch (SQLException failure) {
      throw new IllegalStateException("Failed to inspect in-progress raid on disconnect", failure);
    }
  }

  private static DisconnectSnapshot recordDelaySessionAtomic(
      Connection conn, int raidSerial, int characterId, String channelId,
      long logoutTimeMs, long graceExpiresAtMs) throws SQLException {
    if (!tableExists(conn, "raid_instance") || !tableExists(conn, "raid_member")) {
      return null;
    }
    ensureSchema(conn);
    String loadSql = "SELECT m.account_id, m.player_name, m.damage_dealt "
        + "FROM raid_member m "
        + "JOIN raid_instance r ON r.raid_serial = m.raid_serial "
        + "WHERE m.raid_serial = ? AND m.character_id = ? AND r.state = 'IN_PROGRESS' LIMIT 1";
    long accountId;
    String playerName;
    long damageDealt;
    try (PreparedStatement ps = conn.prepareStatement(loadSql)) {
      ps.setInt(1, raidSerial);
      ps.setInt(2, characterId);
      try (ResultSet rs = ps.executeQuery()) {
        if (!rs.next()) {
          return null;
        }
        accountId = rs.getLong(1);
        playerName = rs.getString(2);
        damageDealt = rs.getLong(3);
      }
    }
    String safeName = playerName == null ? "" : playerName;
    upsertDelaySession(
        conn, raidSerial, characterId, accountId, safeName,
        channelId, damageDealt, logoutTimeMs, graceExpiresAtMs);
    List<Integer> memberIds = loadRaidMemberIds(conn, raidSerial);
    return new DisconnectSnapshot(
        raidSerial, accountId, safeName, channelId, logoutTimeMs, memberIds);
  }

  private static void upsertDelaySession(
      Connection conn, int raidSerial, int characterId, long accountId, String playerName,
      String channelId, long savedDamage, long logoutTimeMs, long graceExpiresAtMs)
      throws SQLException {
    String sql = "INSERT INTO l008_raid_delay_session("
        + "raid_serial, character_id, account_id, player_name, channel_id, "
        + "saved_damage_dealt, logout_time_ms, grace_expires_at_ms) "
        + "VALUES(?,?,?,?,?,?,?,?) "
        + "ON CONFLICT(raid_serial, character_id) DO UPDATE SET "
        + "account_id=excluded.account_id, player_name=excluded.player_name, "
        + "channel_id=excluded.channel_id, "
        + "saved_damage_dealt=MAX(l008_raid_delay_session.saved_damage_dealt, excluded.saved_damage_dealt), "
        + "logout_time_ms=excluded.logout_time_ms, "
        + "grace_expires_at_ms=excluded.grace_expires_at_ms";
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setInt(1, raidSerial);
      ps.setInt(2, characterId);
      ps.setLong(3, accountId);
      ps.setString(4, playerName);
      ps.setString(5, channelId);
      ps.setLong(6, Math.max(0L, savedDamage));
      ps.setLong(7, logoutTimeMs);
      ps.setLong(8, graceExpiresAtMs);
      ps.executeUpdate();
    }
  }

  private static void deleteDelaySessionSafe(
      P12WaveStateDao dao, int raidSerial, int characterId) {
    dao.runAtomic(true, conn -> {
      if (!tableExists(conn, TABLE_DELAY_SESSION)) {
        return 0;
      }
      try (PreparedStatement ps = conn.prepareStatement(
          "DELETE FROM l008_raid_delay_session WHERE raid_serial=? AND character_id=?")) {
        ps.setInt(1, raidSerial);
        ps.setInt(2, characterId);
        return ps.executeUpdate();
      }
    });
  }

  private static RejoinSnapshot rejoinDelayedMemberAtomic(
      Connection conn, int characterId, int requestedRaidSerial, long nowMs) throws SQLException {
    if (!tableExists(conn, "raid_instance")
        || !tableExists(conn, "raid_member")
        || !tableExists(conn, TABLE_DELAY_SESSION)) {
      return null;
    }
    String sql = buildRejoinLookupSql(requestedRaidSerial > 0);
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setInt(1, characterId);
      if (requestedRaidSerial > 0) {
        ps.setInt(2, requestedRaidSerial);
      }
      try (ResultSet rs = ps.executeQuery()) {
        if (!rs.next() || nowMs > rs.getLong("grace_expires_at_ms")) {
          return null;
        }
        return finishRejoinFromRow(conn, characterId, rs);
      }
    }
  }

  private static RejoinSnapshot finishRejoinFromRow(
      Connection conn, int characterId, ResultSet rs) throws SQLException {
    int raidSerial = rs.getInt("raid_serial");
    long leaderAccountId = rs.getLong("leader_account_id");
    String title = rs.getString("title");
    String state = rs.getString("state");
    String regionId = rs.getString("region_id");
    boolean isRecruit = rs.getInt("is_recruit") != 0;
    int currentPhase = rs.getInt("current_phase");
    int progressPoint = rs.getInt("progress_point");
    long restoredDamage = Math.max(rs.getLong("damage_dealt"), rs.getLong("saved_damage_dealt"));
    if (!restoreMemberAndClearSession(conn, raidSerial, characterId, restoredDamage)) {
      return null;
    }
    List<Integer> memberIds = loadRaidMemberIds(conn, raidSerial);
    return new RejoinSnapshot(
        raidSerial, leaderAccountId, title == null ? "" : title,
        state == null ? "IN_PROGRESS" : state, regionId == null ? "" : regionId,
        isRecruit, currentPhase, progressPoint, memberIds);
  }

  private static String buildRejoinLookupSql(boolean filterSerial) {
    String serialClause = filterSerial ? "AND r.raid_serial = ? " : "";
    return "SELECT r.raid_serial, r.leader_account_id, r.title, r.state, r.region_id, "
        + "r.is_recruit, r.current_phase, r.progress_point, "
        + "m.damage_dealt, d.saved_damage_dealt, d.grace_expires_at_ms "
        + "FROM raid_member m "
        + "JOIN raid_instance r ON r.raid_serial = m.raid_serial "
        + "JOIN l008_raid_delay_session d "
        + "ON d.raid_serial = m.raid_serial AND d.character_id = m.character_id "
        + "WHERE m.character_id = ? AND m.is_delayed = 1 AND r.state = 'IN_PROGRESS' "
        + serialClause
        + "ORDER BY r.raid_serial DESC LIMIT 1";
  }

  private static boolean restoreMemberAndClearSession(
      Connection conn, int raidSerial, int characterId, long restoredDamage) throws SQLException {
    String updateSql = "UPDATE raid_member "
        + "SET is_delayed = 0, logout_time_ms = 0, member_state = 1, "
        + "damage_dealt = CASE WHEN damage_dealt > ? THEN damage_dealt ELSE ? END "
        + "WHERE raid_serial = ? AND character_id = ? AND is_delayed = 1";
    int updated;
    try (PreparedStatement ps = conn.prepareStatement(updateSql)) {
      ps.setLong(1, restoredDamage);
      ps.setLong(2, restoredDamage);
      ps.setInt(3, raidSerial);
      ps.setInt(4, characterId);
      updated = ps.executeUpdate();
    }
    if (updated != 1) {
      return false;
    }
    try (PreparedStatement del = conn.prepareStatement(
        "DELETE FROM l008_raid_delay_session WHERE raid_serial = ? AND character_id = ?")) {
      del.setInt(1, raidSerial);
      del.setInt(2, characterId);
      del.executeUpdate();
    }
    return true;
  }

  private static List<Integer> loadRaidMemberIds(Connection conn, int raidSerial)
      throws SQLException {
    List<Integer> memberIds = new ArrayList<>();
    String sql = "SELECT character_id FROM raid_member WHERE raid_serial = ? "
        + "ORDER BY joined_at ASC, character_id ASC";
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setInt(1, raidSerial);
      try (ResultSet rs = ps.executeQuery()) {
        while (rs.next()) {
          memberIds.add(rs.getInt(1));
        }
      }
    }
    return memberIds;
  }

  private static void fillRejoinFailure(Map<String, Object> overrides) {
    if (overrides == null) {
      return;
    }
    overrides.put("Result", 1);
    overrides.put("RaidSerial", 0);
    overrides.put("OidPlayer", 0L);
  }
}
