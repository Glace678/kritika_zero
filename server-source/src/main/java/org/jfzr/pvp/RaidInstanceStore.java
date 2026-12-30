// 【模块职责】管理团本实例、成员、申请者、周锁定与战利品日志的 SQLite DDL 与基础读写。
// 【上游入口与下游输出】仅由 RaidInstanceService 调用，共享调用方连接与事务。
// 【线程模型与不变量】无状态辅助类；读列表绝不创建表或伪造团本记录。
// 【安全修改指南（供人类与轻量 AI 阅读）】改动列名或约束需与 RaidInstanceService 同步。
package org.jfzr.pvp;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.List;
import org.jfzr.data.dao.P12WaveStateDao;

final class RaidInstanceStore {
  static final String[] SCHEMA_DDL = {
    "CREATE TABLE IF NOT EXISTS raid_instance ("
        + "raid_serial INTEGER PRIMARY KEY AUTOINCREMENT, title TEXT NOT NULL, "
        + "region_id TEXT NOT NULL, leader_id INTEGER NOT NULL, leader_account_id INTEGER NOT NULL, "
        + "state TEXT NOT NULL, current_phase INTEGER NOT NULL DEFAULT 0, "
        + "max_phases INTEGER NOT NULL DEFAULT 3, is_recruit INTEGER NOT NULL DEFAULT 1, "
        + "progress_point INTEGER NOT NULL DEFAULT 0, created_at INTEGER NOT NULL, "
        + "updated_at INTEGER NOT NULL)",
    "CREATE TABLE IF NOT EXISTS raid_member ("
        + "raid_serial INTEGER NOT NULL, character_id INTEGER NOT NULL, "
        + "account_id INTEGER NOT NULL, player_name TEXT NOT NULL, "
        + "class_type INTEGER NOT NULL, level INTEGER NOT NULL, "
        + "party_index INTEGER NOT NULL DEFAULT 0, is_ready INTEGER NOT NULL DEFAULT 0, "
        + "in_waiting_village INTEGER NOT NULL DEFAULT 0, member_state INTEGER NOT NULL DEFAULT 1, "
        + "damage_dealt INTEGER NOT NULL DEFAULT 0, joined_at INTEGER NOT NULL, "
        + "PRIMARY KEY (raid_serial, character_id))",
    "CREATE TABLE IF NOT EXISTS raid_join_requester ("
        + "raid_serial INTEGER NOT NULL, character_id INTEGER NOT NULL, "
        + "account_id INTEGER NOT NULL, player_name TEXT NOT NULL, "
        + "region_id TEXT NOT NULL, level INTEGER NOT NULL, class_type INTEGER NOT NULL, "
        + "requested_at INTEGER NOT NULL, PRIMARY KEY (raid_serial, character_id))",
    "CREATE TABLE IF NOT EXISTS raid_weekly_lockout ("
        + "character_id INTEGER NOT NULL, region_id TEXT NOT NULL, week_key TEXT NOT NULL, "
        + "clear_count INTEGER NOT NULL DEFAULT 0, last_raid_serial INTEGER NOT NULL DEFAULT 0, "
        + "cleared_at INTEGER NOT NULL, PRIMARY KEY (character_id, region_id, week_key))",
    "CREATE TABLE IF NOT EXISTS raid_loot_log ("
        + "loot_id INTEGER PRIMARY KEY AUTOINCREMENT, raid_serial INTEGER NOT NULL, "
        + "region_id TEXT NOT NULL, week_key TEXT NOT NULL, character_id INTEGER NOT NULL, "
        + "gold_reward INTEGER NOT NULL, dia_reward INTEGER NOT NULL, item_id TEXT NOT NULL, "
        + "granted_at INTEGER NOT NULL, UNIQUE(raid_serial, character_id))"
  };

  private RaidInstanceStore() {}

  static void ensureSchema(Connection conn) throws SQLException {
    try (Statement stmt = conn.createStatement()) {
      for (String ddl : SCHEMA_DDL) {
        stmt.execute(ddl);
      }
    }
  }

  static boolean isLockedOut(Connection conn, int characterId, String regionId, String weekKey)
      throws SQLException {
    String sql = "SELECT clear_count FROM raid_weekly_lockout "
        + "WHERE character_id=? AND region_id=? AND week_key=?";
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setInt(1, characterId);
      ps.setString(2, regionId);
      ps.setString(3, weekKey);
      try (ResultSet rs = ps.executeQuery()) {
        return rs.next() && rs.getInt(1) > 0;
      }
    }
  }

  static int findActiveRaid(Connection conn, int characterId) throws SQLException {
    String sql = "SELECT r.raid_serial FROM raid_instance r "
        + "JOIN raid_member m ON m.raid_serial=r.raid_serial "
        + "WHERE m.character_id=? AND r.state NOT IN ('CLEARED','FAILED','DISBANDED') "
        + "ORDER BY r.raid_serial DESC LIMIT 1";
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setInt(1, characterId);
      try (ResultSet rs = ps.executeQuery()) {
        return rs.next() ? rs.getInt(1) : 0;
      }
    }
  }

  static List<Integer> findActiveRaids(Connection conn, int characterId) throws SQLException {
    List<Integer> raids = new ArrayList<>();
    String sql = "SELECT r.raid_serial FROM raid_instance r "
        + "JOIN raid_member m ON m.raid_serial=r.raid_serial "
        + "WHERE m.character_id=? AND r.state IN ('RECRUITING','IN_PROGRESS') "
        + "ORDER BY r.raid_serial ASC";
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setInt(1, characterId);
      try (ResultSet rs = ps.executeQuery()) {
        while (rs.next()) {
          raids.add(rs.getInt(1));
        }
      }
    }
    return raids;
  }

  static List<Integer> loadContributingMemberIds(Connection conn, int raidSerial) throws SQLException {
    List<Integer> ids = new ArrayList<>();
    String sql = "SELECT character_id FROM raid_member "
        + "WHERE raid_serial=? AND damage_dealt > 0 AND member_state = 1 "
        + "ORDER BY character_id ASC";
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setInt(1, raidSerial);
      try (ResultSet rs = ps.executeQuery()) {
        while (rs.next()) {
          ids.add(rs.getInt(1));
        }
      }
    }
    return ids;
  }

  static boolean isMember(Connection conn, int raidSerial, int characterId) throws SQLException {
    String sql = "SELECT 1 FROM raid_member WHERE raid_serial=? AND character_id=?";
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setInt(1, raidSerial);
      ps.setInt(2, characterId);
      try (ResultSet rs = ps.executeQuery()) {
        return rs.next();
      }
    }
  }

  static int countMembers(Connection conn, int raidSerial) throws SQLException {
    String sql = "SELECT COUNT(*) FROM raid_member WHERE raid_serial=?";
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setInt(1, raidSerial);
      try (ResultSet rs = ps.executeQuery()) {
        return rs.next() ? rs.getInt(1) : 0;
      }
    }
  }

  static boolean addMemberDamage(Connection conn, int raidSerial, int characterId, long damage)
      throws SQLException {
    String sql = "UPDATE raid_member SET damage_dealt = damage_dealt + ? "
        + "WHERE raid_serial=? AND character_id=? "
        + "AND EXISTS (SELECT 1 FROM raid_instance WHERE raid_serial=? AND state='IN_PROGRESS')";
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setLong(1, damage);
      ps.setInt(2, raidSerial);
      ps.setInt(3, characterId);
      ps.setInt(4, raidSerial);
      return ps.executeUpdate() == 1;
    }
  }

  static boolean startRaid(
      Connection conn, int raidSerial, int actorId, String weekKey, long now) throws SQLException {
    String sql = "SELECT leader_id, region_id, state FROM raid_instance WHERE raid_serial=?";
    int leaderId;
    String region;
    String state;
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setInt(1, raidSerial);
      try (ResultSet rs = ps.executeQuery()) {
        if (!rs.next()) {
          return false;
        }
        leaderId = rs.getInt(1);
        region = rs.getString(2);
        state = rs.getString(3);
      }
    }
    if (leaderId != actorId || !"RECRUITING".equals(state)
        || isLockedOut(conn, actorId, region, weekKey)) {
      return false;
    }
    try (PreparedStatement up = conn.prepareStatement(
        "UPDATE raid_instance SET state='IN_PROGRESS', current_phase=1, updated_at=? "
            + "WHERE raid_serial=?")) {
      up.setLong(1, now);
      up.setInt(2, raidSerial);
      return up.executeUpdate() == 1;
    }
  }

  static boolean failRaid(Connection conn, int raidSerial, long now) throws SQLException {
    String sql = "UPDATE raid_instance SET state='FAILED', updated_at=? "
        + "WHERE raid_serial=? AND state IN ('RECRUITING','IN_PROGRESS')";
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setLong(1, now);
      ps.setInt(2, raidSerial);
      return ps.executeUpdate() == 1;
    }
  }

  static boolean failRaidByLeader(Connection conn, int raidSerial, int actorId, long now)
      throws SQLException {
    String sql = "UPDATE raid_instance SET state='FAILED', updated_at=? "
        + "WHERE raid_serial=? AND leader_id=? AND state IN ('RECRUITING','IN_PROGRESS')";
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setLong(1, now);
      ps.setInt(2, raidSerial);
      ps.setInt(3, actorId);
      return ps.executeUpdate() == 1;
    }
  }

  static boolean isLeaderStageCompleted(Connection conn, int raidSerial, int actorId)
      throws SQLException {
    String sql = "SELECT 1 FROM raid_instance WHERE raid_serial=? AND leader_id=? "
        + "AND state='IN_PROGRESS' AND current_phase >= max_phases AND progress_point > 0";
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setInt(1, raidSerial);
      ps.setInt(2, actorId);
      try (ResultSet rs = ps.executeQuery()) {
        return rs.next();
      }
    }
  }

  static int loadMemberLevel(Connection conn, int characterId) throws SQLException {
    if (!PvpMatchService.hasTable(conn, "game_character")
        || !org.jfzr.economy.TradeModels.columnExists(conn, "game_character", "level")) {
      return 1;
    }
    try (PreparedStatement ps = conn.prepareStatement("SELECT level FROM game_character WHERE id=?")) {
      ps.setInt(1, characterId);
      try (ResultSet rs = ps.executeQuery()) {
        return rs.next() ? Math.max(1, rs.getInt(1)) : 1;
      }
    }
  }

  static void upsertLockout(
      Connection conn, int characterId, String regionId, String weekKey, int raidSerial, long now)
      throws SQLException {
    String sql = "INSERT INTO raid_weekly_lockout(character_id,region_id,week_key,clear_count,"
        + "last_raid_serial,cleared_at) "
        + "VALUES(?,?,?,1,?,?) ON CONFLICT(character_id,region_id,week_key) DO UPDATE SET "
        + "clear_count=clear_count+1, last_raid_serial=excluded.last_raid_serial, cleared_at=excluded.cleared_at";
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setInt(1, characterId);
      ps.setString(2, regionId);
      ps.setString(3, weekKey);
      ps.setInt(4, raidSerial);
      ps.setLong(5, now);
      ps.executeUpdate();
    }
  }

  static void insertLoot(
      Connection conn, int raidSerial, String regionId, String weekKey,
      int characterId, long gold, long dia, String itemId, long now) throws SQLException {
    String sql = "INSERT INTO raid_loot_log(raid_serial,region_id,week_key,character_id,"
        + "gold_reward,dia_reward,item_id,granted_at) VALUES(?,?,?,?,?,?,?,?)";
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setInt(1, raidSerial);
      ps.setString(2, regionId);
      ps.setString(3, weekKey);
      ps.setInt(4, characterId);
      ps.setLong(5, gold);
      ps.setLong(6, dia);
      ps.setString(7, itemId == null ? "" : itemId);
      ps.setLong(8, now);
      ps.executeUpdate();
    }
  }

  static void insertMember(
      Connection conn, int serial, int characterId, long accountId,
      String name, int classType, int level, long now) throws SQLException {
    // A retransmitted join is an acknowledgement, not a new seat or a reset of ready and waiting.
    String sql = "INSERT INTO raid_member(raid_serial,character_id,account_id,"
        + "player_name,class_type,level,party_index,is_ready,in_waiting_village,"
        + "member_state,damage_dealt,joined_at) "
        + "VALUES(?,?,?,?,?,?,0,0,0,1,0,?) ON CONFLICT(raid_serial,character_id) DO NOTHING";
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setInt(1, serial);
      ps.setInt(2, characterId);
      ps.setLong(3, accountId);
      ps.setString(4, name == null ? "" : name);
      ps.setInt(5, classType);
      ps.setInt(6, Math.max(1, level));
      ps.setLong(7, now);
      ps.executeUpdate();
    }
  }

  static String loadRecruitingRegion(Connection conn, int raidSerial) throws SQLException {
    try (PreparedStatement ps = conn.prepareStatement(
        "SELECT region_id FROM raid_instance WHERE raid_serial=? AND state='RECRUITING'")) {
      ps.setInt(1, raidSerial);
      try (ResultSet rs = ps.executeQuery()) {
        return rs.next() ? rs.getString(1) : "";
      }
    }
  }

  static long leaveRaidAndSyncLeader(Connection conn, int raidSerial, int characterId, long now)
      throws SQLException {
    int removed;
    try (PreparedStatement ps = conn.prepareStatement(
        "DELETE FROM raid_member WHERE raid_serial=? AND character_id=?")) {
      ps.setInt(1, raidSerial);
      ps.setInt(2, characterId);
      removed = ps.executeUpdate();
    }
    if (removed == 0 || !isLeader(conn, raidSerial, characterId)) {
      return 0L;
    }
    return transferLeaderOrDisband(conn, raidSerial, now);
  }

  private static boolean isLeader(Connection conn, int raidSerial, int characterId)
      throws SQLException {
    try (PreparedStatement ps = conn.prepareStatement(
        "SELECT 1 FROM raid_instance WHERE raid_serial=? AND leader_id=?")) {
      ps.setInt(1, raidSerial);
      ps.setInt(2, characterId);
      try (ResultSet rs = ps.executeQuery()) {
        return rs.next();
      }
    }
  }

  private static long transferLeaderOrDisband(Connection conn, int raidSerial, long now)
      throws SQLException {
    String nextSql = "SELECT character_id, account_id FROM raid_member "
        + "WHERE raid_serial=? ORDER BY joined_at ASC, character_id ASC LIMIT 1";
    int nextLeaderId = 0;
    long nextLeaderAccountId = 0L;
    try (PreparedStatement ps = conn.prepareStatement(nextSql)) {
      ps.setInt(1, raidSerial);
      try (ResultSet rs = ps.executeQuery()) {
        if (rs.next()) {
          nextLeaderId = rs.getInt(1);
          nextLeaderAccountId = rs.getLong(2);
        }
      }
    }
    if (nextLeaderId > 0) {
      try (PreparedStatement up = conn.prepareStatement(
          "UPDATE raid_instance SET leader_id=?, leader_account_id=?, updated_at=? "
              + "WHERE raid_serial=?")) {
        up.setInt(1, nextLeaderId);
        up.setLong(2, nextLeaderAccountId);
        up.setLong(3, now);
        up.setInt(4, raidSerial);
        up.executeUpdate();
      }
      return nextLeaderAccountId;
    }
    try (PreparedStatement up = conn.prepareStatement(
        "UPDATE raid_instance SET state='DISBANDED', is_recruit=0, updated_at=? "
            + "WHERE raid_serial=?")) {
      up.setLong(1, now);
      up.setInt(2, raidSerial);
      up.executeUpdate();
    }
    return 0L;
  }

  record RaidStateInfo(String state, int leaderId) {}

  record NextLeader(int characterId, long accountId) {}

  record RaidSnapshot(
      int raidSerial, String title, String regionId, int leaderId, long leaderAccountId,
      String state, int currentPhase, int maxPhases, boolean isRecruit, int progressPoint,
      List<Integer> memberIds) {}

  record MemberProfile(
      int characterId, long accountId, String playerName, int classType, int level) {}

  static List<Integer> loadMemberIds(Connection conn, int raidSerial) throws SQLException {
    List<Integer> ids = new ArrayList<>();
    String sql = "SELECT character_id FROM raid_member WHERE raid_serial=? "
        + "ORDER BY joined_at ASC, character_id ASC";
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setInt(1, raidSerial);
      try (ResultSet rs = ps.executeQuery()) {
        while (rs.next()) {
          ids.add(rs.getInt(1));
        }
      }
    }
    return List.copyOf(ids);
  }

  static RaidSnapshot loadRaidSnapshot(Connection conn, int raidSerial) throws SQLException {
    String sql = "SELECT title, region_id, leader_id, leader_account_id, state, "
        + "current_phase, max_phases, is_recruit, progress_point "
        + "FROM raid_instance WHERE raid_serial=?";
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setInt(1, raidSerial);
      try (ResultSet rs = ps.executeQuery()) {
        if (!rs.next()) {
          return null;
        }
        List<Integer> members = loadMemberIds(conn, raidSerial);
        return new RaidSnapshot(
            raidSerial,
            rs.getString(1),
            rs.getString(2),
            rs.getInt(3),
            rs.getLong(4),
            rs.getString(5),
            rs.getInt(6),
            rs.getInt(7),
            rs.getInt(8) != 0,
            rs.getInt(9),
            members);
      }
    }
  }

  static RaidSnapshot loadRaidSnapshotReadOnly(P12WaveStateDao dao, int raidSerial) {
    if (dao == null || raidSerial <= 0) {
      return null;
    }
    try (Connection conn = dao.database().open()) {
      if (!PvpMatchService.hasTable(conn, "raid_instance")
          || !PvpMatchService.hasTable(conn, "raid_member")) {
        return null;
      }
      return loadRaidSnapshot(conn, raidSerial);
    } catch (SQLException failure) {
      throw new IllegalStateException("Failed to load raid snapshot", failure);
    }
  }

  static MemberProfile loadMemberProfile(Connection conn, int raidSerial, int characterId)
      throws SQLException {
    String sql = "SELECT account_id, player_name, class_type, level "
        + "FROM raid_member WHERE raid_serial=? AND character_id=?";
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setInt(1, raidSerial);
      ps.setInt(2, characterId);
      try (ResultSet rs = ps.executeQuery()) {
        if (!rs.next()) {
          return null;
        }
        return new MemberProfile(
            characterId, rs.getLong(1), rs.getString(2), rs.getInt(3), rs.getInt(4));
      }
    }
  }

  static void deleteJoinRequester(Connection conn, int characterId) throws SQLException {
    try (PreparedStatement ps = conn.prepareStatement("DELETE FROM raid_join_requester WHERE character_id=?")) {
      ps.setInt(1, characterId);
      ps.executeUpdate();
    }
  }

  static RaidStateInfo loadRaidStateInfo(Connection conn, int raidSerial) throws SQLException {
    String sql = "SELECT state, leader_id FROM raid_instance WHERE raid_serial=?";
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setInt(1, raidSerial);
      try (ResultSet rs = ps.executeQuery()) {
        return rs.next() ? new RaidStateInfo(rs.getString(1), rs.getInt(2)) : null;
      }
    }
  }

  static NextLeader findNextMember(Connection conn, int raidSerial) throws SQLException {
    String sql = "SELECT character_id, account_id FROM raid_member "
        + "WHERE raid_serial=? ORDER BY joined_at ASC, character_id ASC LIMIT 1";
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setInt(1, raidSerial);
      try (ResultSet rs = ps.executeQuery()) {
        return rs.next() ? new NextLeader(rs.getInt(1), rs.getLong(2)) : null;
      }
    }
  }

  static void transferLeader(Connection conn, int raidSerial, NextLeader next, long now) throws SQLException {
    try (PreparedStatement ps = conn.prepareStatement(
        "UPDATE raid_instance SET leader_id=?, leader_account_id=?, updated_at=? WHERE raid_serial=?")) {
      ps.setInt(1, next.characterId());
      ps.setLong(2, next.accountId());
      ps.setLong(3, now);
      ps.setInt(4, raidSerial);
      ps.executeUpdate();
    }
  }

  static void disbandRaid(Connection conn, int raidSerial, long now) throws SQLException {
    try (PreparedStatement ps = conn.prepareStatement(
        "UPDATE raid_instance SET state='DISBANDED', is_recruit=0, updated_at=? WHERE raid_serial=?")) {
      ps.setLong(1, now);
      ps.setInt(2, raidSerial);
      ps.executeUpdate();
    }
  }

  static void failRaidInTx(Connection conn, int raidSerial, long now) throws SQLException {
    try (PreparedStatement ps = conn.prepareStatement(
        "UPDATE raid_instance SET state='FAILED', updated_at=? WHERE raid_serial=?")) {
      ps.setLong(1, now);
      ps.setInt(2, raidSerial);
      ps.executeUpdate();
    }
  }

  static void updateMemberFlag(Connection conn, String col, int raidSerial, int characterId, boolean val)
      throws SQLException {
    String sql = "is_ready".equals(col)
        ? "UPDATE raid_member SET is_ready=? WHERE raid_serial=? AND character_id=?"
        : "UPDATE raid_member SET in_waiting_village=? WHERE raid_serial=? AND character_id=?";
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setInt(1, val ? 1 : 0);
      ps.setInt(2, raidSerial);
      ps.setInt(3, characterId);
      ps.executeUpdate();
    }
  }

  static void removeMember(Connection conn, int raidSerial, int characterId) throws SQLException {
    try (PreparedStatement ps = conn.prepareStatement(
        "DELETE FROM raid_member WHERE raid_serial=? AND character_id=?")) {
      ps.setInt(1, raidSerial);
      ps.setInt(2, characterId);
      ps.executeUpdate();
    }
  }
}
