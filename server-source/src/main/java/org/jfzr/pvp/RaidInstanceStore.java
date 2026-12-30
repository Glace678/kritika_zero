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
        + "is_leader INTEGER NOT NULL DEFAULT 0, is_delayed INTEGER NOT NULL DEFAULT 0, "
        + "logout_time_ms INTEGER NOT NULL DEFAULT 0, village_dps INTEGER NOT NULL DEFAULT 0, "
        + "over_power INTEGER NOT NULL DEFAULT 0, "
        + "PRIMARY KEY (raid_serial, character_id))",
    "CREATE TABLE IF NOT EXISTS raid_join_requester ("
        + "raid_serial INTEGER NOT NULL, character_id INTEGER NOT NULL, "
        + "account_id INTEGER NOT NULL, player_name TEXT NOT NULL, "
        + "region_id TEXT NOT NULL, level INTEGER NOT NULL, class_type INTEGER NOT NULL, "
        + "requested_at INTEGER NOT NULL, PRIMARY KEY (raid_serial, character_id))",
    "CREATE TABLE IF NOT EXISTS raid_join_invite ("
        + "raid_serial INTEGER NOT NULL, target_character_id INTEGER NOT NULL, "
        + "inviter_id INTEGER NOT NULL, inviter_account_id INTEGER NOT NULL, "
        + "inviter_name TEXT NOT NULL, region_id TEXT NOT NULL, "
        + "status TEXT NOT NULL DEFAULT 'PENDING', created_at INTEGER NOT NULL, "
        + "expires_at INTEGER NOT NULL, PRIMARY KEY (raid_serial, target_character_id))",
    "CREATE TABLE IF NOT EXISTS raid_kick_vote ("
        + "raid_serial INTEGER PRIMARY KEY, initiator_id INTEGER NOT NULL, "
        + "target_id INTEGER NOT NULL, yes_voters TEXT NOT NULL DEFAULT '', "
        + "no_voters TEXT NOT NULL DEFAULT '', started_at INTEGER NOT NULL, "
        + "expires_at INTEGER NOT NULL)",
    "CREATE TABLE IF NOT EXISTS raid_stage_state ("
        + "raid_serial INTEGER NOT NULL, phase_number INTEGER NOT NULL, "
        + "stage_id TEXT NOT NULL DEFAULT '', stage_state INTEGER NOT NULL DEFAULT 0, "
        + "progress_point INTEGER NOT NULL DEFAULT 0, updated_at INTEGER NOT NULL, "
        + "PRIMARY KEY (raid_serial, phase_number))",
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
    ensureMemberColumn(conn, "is_leader", "INTEGER NOT NULL DEFAULT 0");
    ensureMemberColumn(conn, "is_delayed", "INTEGER NOT NULL DEFAULT 0");
    ensureMemberColumn(conn, "logout_time_ms", "INTEGER NOT NULL DEFAULT 0");
    ensureMemberColumn(conn, "village_dps", "INTEGER NOT NULL DEFAULT 0");
    ensureMemberColumn(conn, "over_power", "INTEGER NOT NULL DEFAULT 0");
  }

  private static void ensureMemberColumn(Connection conn, String colName, String colDef)
      throws SQLException {
    if (org.jfzr.economy.TradeModels.columnExists(conn, "raid_member", colName)) {
      return;
    }
    try (Statement stmt = conn.createStatement()) {
      stmt.execute("ALTER TABLE raid_member ADD COLUMN " + colName + " " + colDef);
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
        "UPDATE raid_instance SET state='IN_PROGRESS', current_phase=1, is_recruit=0, updated_at=? "
            + "WHERE raid_serial=?")) {
      up.setLong(1, now);
      up.setInt(2, raidSerial);
      if (up.executeUpdate() != 1) {
        return false;
      }
    }
    clearTransientRaidState(conn, raidSerial);
    upsertStageState(conn, raidSerial, 1, "", 1, 0, now);
    return true;
  }

  static void clearTransientRaidState(Connection conn, int raidSerial) throws SQLException {
    if (PvpMatchService.hasTable(conn, "raid_join_requester")) {
      try (PreparedStatement ps = conn.prepareStatement(
          "DELETE FROM raid_join_requester WHERE raid_serial=?")) {
        ps.setInt(1, raidSerial);
        ps.executeUpdate();
      }
    }
    if (PvpMatchService.hasTable(conn, "raid_join_invite")) {
      try (PreparedStatement ps = conn.prepareStatement(
          "DELETE FROM raid_join_invite WHERE raid_serial=?")) {
        ps.setInt(1, raidSerial);
        ps.executeUpdate();
      }
    }
    if (PvpMatchService.hasTable(conn, "raid_kick_vote")) {
      try (PreparedStatement ps = conn.prepareStatement(
          "DELETE FROM raid_kick_vote WHERE raid_serial=?")) {
        ps.setInt(1, raidSerial);
        ps.executeUpdate();
      }
    }
  }

  static boolean hasAnyLockedMember(
      Connection conn, int raidSerial, String regionId, String weekKey) throws SQLException {
    String sql = "SELECT 1 FROM raid_member m JOIN raid_weekly_lockout l "
        + "ON l.character_id=m.character_id AND l.region_id=? AND l.week_key=? "
        + "WHERE m.raid_serial=? AND l.clear_count > 0 LIMIT 1";
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setString(1, regionId);
      ps.setString(2, weekKey);
      ps.setInt(3, raidSerial);
      try (ResultSet rs = ps.executeQuery()) {
        return rs.next();
      }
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
    insertMember(conn, serial, characterId, accountId, name, classType, level, now, false);
  }

  static void insertMember(
      Connection conn, int serial, int characterId, long accountId,
      String name, int classType, int level, long now, boolean isLeader) throws SQLException {
    // A retransmitted join is an acknowledgement, not a new seat or a reset of ready and waiting.
    String sql = "INSERT INTO raid_member(raid_serial,character_id,account_id,"
        + "player_name,class_type,level,party_index,is_ready,in_waiting_village,"
        + "member_state,damage_dealt,joined_at,is_leader,is_delayed,logout_time_ms,"
        + "village_dps,over_power) "
        + "VALUES(?,?,?,?,?,?,0,0,0,1,0,?,?,0,0,0,0) ON CONFLICT(raid_serial,character_id) DO NOTHING";
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setInt(1, serial);
      ps.setInt(2, characterId);
      ps.setLong(3, accountId);
      ps.setString(4, name == null ? "" : name);
      ps.setInt(5, classType);
      ps.setInt(6, Math.max(1, level));
      ps.setLong(7, now);
      ps.setInt(8, isLeader ? 1 : 0);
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

  static void leaveRaidAndSyncLeader(Connection conn, int raidSerial, int characterId, long now)
      throws SQLException {
    int removed;
    try (PreparedStatement ps = conn.prepareStatement(
        "DELETE FROM raid_member WHERE raid_serial=? AND character_id=?")) {
      ps.setInt(1, raidSerial);
      ps.setInt(2, characterId);
      removed = ps.executeUpdate();
    }
    if (removed == 0 || !isLeader(conn, raidSerial, characterId)) {
      return;
    }
    transferLeaderOrDisband(conn, raidSerial, now);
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

  private static void transferLeaderOrDisband(Connection conn, int raidSerial, long now)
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
      transferLeader(conn, raidSerial, new NextLeader(nextLeaderId, nextLeaderAccountId), now);
      return;
    }
    disbandRaid(conn, raidSerial, now);
  }

  record RaidStateInfo(String state, int leaderId) {}

  record NextLeader(int characterId, long accountId) {}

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
    syncMemberLeaderFlag(conn, raidSerial, next.characterId());
  }

  static void syncMemberLeaderFlag(Connection conn, int raidSerial, int leaderId)
      throws SQLException {
    if (!org.jfzr.economy.TradeModels.columnExists(conn, "raid_member", "is_leader")) {
      return;
    }
    try (PreparedStatement ps = conn.prepareStatement(
        "UPDATE raid_member SET is_leader = CASE WHEN character_id=? THEN 1 ELSE 0 END "
            + "WHERE raid_serial=?")) {
      ps.setInt(1, leaderId);
      ps.setInt(2, raidSerial);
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

  record RaidDetail(
      int raidSerial, String title, String regionId, int leaderId, long leaderAccountId,
      String state, int currentPhase, int maxPhases, boolean isRecruit,
      int progressPoint, long updatedAt) {}

  record MemberDetail(
      int raidSerial, int characterId, long accountId, String playerName, int classType,
      int level, int partyIndex, boolean isReady, boolean inWaitingVillage, int memberState,
      boolean isLeader, boolean isDelayed, long logoutTimeMs, long villageDps,
      int overPower, long damageDealt) {}

  record RequesterRecord(
      int raidSerial, int characterId, long accountId, String playerName,
      String regionId, int level, int classType, long requestedAt) {}

  record InviteRecord(
      int raidSerial, int targetCharacterId, int inviterId, long inviterAccountId,
      String inviterName, String regionId, String status, long createdAt, long expiresAt) {}

  record KickVoteRecord(
      int raidSerial, int initiatorId, int targetId, String yesVoters,
      String noVoters, long startedAt, long expiresAt) {}

  record StageStateRecord(
      int phaseNumber, String stageId, int stageState, int progressPoint, long updatedAt) {}

  static RaidDetail loadRaidDetail(Connection conn, int raidSerial) throws SQLException {
    String sql = "SELECT raid_serial,title,region_id,leader_id,leader_account_id,state,"
        + "current_phase,max_phases,is_recruit,progress_point,updated_at "
        + "FROM raid_instance WHERE raid_serial=?";
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setInt(1, raidSerial);
      try (ResultSet rs = ps.executeQuery()) {
        if (!rs.next()) {
          return null;
        }
        return new RaidDetail(
            rs.getInt(1), rs.getString(2), rs.getString(3), rs.getInt(4), rs.getLong(5),
            rs.getString(6), rs.getInt(7), rs.getInt(8), rs.getInt(9) != 0,
            rs.getInt(10), rs.getLong(11));
      }
    }
  }

  static MemberDetail loadMemberDetail(Connection conn, int raidSerial, int characterId)
      throws SQLException {
    String sql = "SELECT raid_serial,character_id,account_id,player_name,class_type,level,"
        + "party_index,is_ready,in_waiting_village,member_state,is_leader,is_delayed,"
        + "logout_time_ms,village_dps,over_power,damage_dealt "
        + "FROM raid_member WHERE raid_serial=? AND character_id=?";
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setInt(1, raidSerial);
      ps.setInt(2, characterId);
      try (ResultSet rs = ps.executeQuery()) {
        return rs.next() ? readMemberRow(rs) : null;
      }
    }
  }

  static List<MemberDetail> loadMembers(Connection conn, int raidSerial) throws SQLException {
    String sql = "SELECT raid_serial,character_id,account_id,player_name,class_type,level,"
        + "party_index,is_ready,in_waiting_village,member_state,is_leader,is_delayed,"
        + "logout_time_ms,village_dps,over_power,damage_dealt "
        + "FROM raid_member WHERE raid_serial=? ORDER BY joined_at ASC, character_id ASC";
    List<MemberDetail> list = new ArrayList<>();
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setInt(1, raidSerial);
      try (ResultSet rs = ps.executeQuery()) {
        while (rs.next()) {
          list.add(readMemberRow(rs));
        }
      }
    }
    return list;
  }

  private static MemberDetail readMemberRow(ResultSet rs) throws SQLException {
    return new MemberDetail(
        rs.getInt(1), rs.getInt(2), rs.getLong(3), rs.getString(4), rs.getInt(5),
        rs.getInt(6), rs.getInt(7), rs.getInt(8) != 0, rs.getInt(9) != 0, rs.getInt(10),
        rs.getInt(11) != 0, rs.getInt(12) != 0, rs.getLong(13), rs.getLong(14),
        rs.getInt(15), rs.getLong(16));
  }

  static void upsertJoinRequester(
      Connection conn, int raidSerial, int characterId, long accountId, String playerName,
      String regionId, int level, int classType, long now) throws SQLException {
    String sql = "INSERT INTO raid_join_requester(raid_serial,character_id,account_id,"
        + "player_name,region_id,level,class_type,requested_at) VALUES(?,?,?,?,?,?,?,?) "
        + "ON CONFLICT(raid_serial,character_id) DO UPDATE SET account_id=excluded.account_id,"
        + "player_name=excluded.player_name,region_id=excluded.region_id,level=excluded.level,"
        + "class_type=excluded.class_type,requested_at=excluded.requested_at";
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setInt(1, raidSerial);
      ps.setInt(2, characterId);
      ps.setLong(3, accountId);
      ps.setString(4, playerName == null ? "" : playerName);
      ps.setString(5, regionId);
      ps.setInt(6, Math.max(1, level));
      ps.setInt(7, Math.max(0, classType));
      ps.setLong(8, now);
      ps.executeUpdate();
    }
  }

  static RequesterRecord loadJoinRequester(Connection conn, int raidSerial, int characterId)
      throws SQLException {
    String sql = "SELECT raid_serial,character_id,account_id,player_name,region_id,level,"
        + "class_type,requested_at FROM raid_join_requester WHERE raid_serial=? AND character_id=?";
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setInt(1, raidSerial);
      ps.setInt(2, characterId);
      try (ResultSet rs = ps.executeQuery()) {
        if (!rs.next()) {
          return null;
        }
        return new RequesterRecord(
            rs.getInt(1), rs.getInt(2), rs.getLong(3), rs.getString(4),
            rs.getString(5), rs.getInt(6), rs.getInt(7), rs.getLong(8));
      }
    }
  }

  static int deleteJoinRequesterCount(Connection conn, int characterId, int raidSerial)
      throws SQLException {
    String sql = raidSerial >= 0
        ? "DELETE FROM raid_join_requester WHERE character_id=? AND raid_serial=?"
        : "DELETE FROM raid_join_requester WHERE character_id=?";
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setInt(1, characterId);
      if (raidSerial >= 0) {
        ps.setInt(2, raidSerial);
      }
      return ps.executeUpdate();
    }
  }

  static void upsertJoinInvite(
      Connection conn, int raidSerial, int targetId, int inviterId, long inviterAccountId,
      String inviterName, String regionId, long now, long expiresAt) throws SQLException {
    String sql = "INSERT INTO raid_join_invite(raid_serial,target_character_id,inviter_id,"
        + "inviter_account_id,inviter_name,region_id,status,created_at,expires_at) "
        + "VALUES(?,?,?,?,?,?,'PENDING',?,?) ON CONFLICT(raid_serial,target_character_id) "
        + "DO UPDATE SET inviter_id=excluded.inviter_id,inviter_account_id=excluded.inviter_account_id,"
        + "inviter_name=excluded.inviter_name,region_id=excluded.region_id,status='PENDING',"
        + "created_at=excluded.created_at,expires_at=excluded.expires_at";
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setInt(1, raidSerial);
      ps.setInt(2, targetId);
      ps.setInt(3, inviterId);
      ps.setLong(4, inviterAccountId);
      ps.setString(5, inviterName == null ? "" : inviterName);
      ps.setString(6, regionId);
      ps.setLong(7, now);
      ps.setLong(8, expiresAt);
      ps.executeUpdate();
    }
  }

  static InviteRecord loadJoinInvite(Connection conn, int raidSerial, int targetId)
      throws SQLException {
    String sql = "SELECT raid_serial,target_character_id,inviter_id,inviter_account_id,"
        + "inviter_name,region_id,status,created_at,expires_at "
        + "FROM raid_join_invite WHERE raid_serial=? AND target_character_id=?";
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setInt(1, raidSerial);
      ps.setInt(2, targetId);
      try (ResultSet rs = ps.executeQuery()) {
        if (!rs.next()) {
          return null;
        }
        return new InviteRecord(
            rs.getInt(1), rs.getInt(2), rs.getInt(3), rs.getLong(4), rs.getString(5),
            rs.getString(6), rs.getString(7), rs.getLong(8), rs.getLong(9));
      }
    }
  }

  static void deleteJoinInvite(Connection conn, int raidSerial, int targetId) throws SQLException {
    try (PreparedStatement ps = conn.prepareStatement(
        "DELETE FROM raid_join_invite WHERE raid_serial=? AND target_character_id=?")) {
      ps.setInt(1, raidSerial);
      ps.setInt(2, targetId);
      ps.executeUpdate();
    }
  }

  static void deleteAllInvitesForCharacter(Connection conn, int targetId) throws SQLException {
    if (!PvpMatchService.hasTable(conn, "raid_join_invite")) {
      return;
    }
    try (PreparedStatement ps = conn.prepareStatement(
        "DELETE FROM raid_join_invite WHERE target_character_id=?")) {
      ps.setInt(1, targetId);
      ps.executeUpdate();
    }
  }

  static boolean editRaid(
      Connection conn, int raidSerial, int leaderId, String title, boolean isRecruit, long now)
      throws SQLException {
    String sql = "UPDATE raid_instance SET title=?, is_recruit=?, updated_at=? "
        + "WHERE raid_serial=? AND leader_id=? AND state IN ('RECRUITING','IN_PROGRESS')";
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setString(1, title);
      ps.setInt(2, isRecruit ? 1 : 0);
      ps.setLong(3, now);
      ps.setInt(4, raidSerial);
      ps.setInt(5, leaderId);
      return ps.executeUpdate() == 1;
    }
  }

  static boolean setMemberParty(Connection conn, int raidSerial, int targetId, int partyIndex)
      throws SQLException {
    String sql = "UPDATE raid_member SET party_index=? WHERE raid_serial=? AND character_id=?";
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setInt(1, partyIndex);
      ps.setInt(2, raidSerial);
      ps.setInt(3, targetId);
      return ps.executeUpdate() == 1;
    }
  }

  static KickVoteRecord loadKickVote(Connection conn, int raidSerial) throws SQLException {
    String sql = "SELECT raid_serial,initiator_id,target_id,yes_voters,no_voters,"
        + "started_at,expires_at FROM raid_kick_vote WHERE raid_serial=?";
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setInt(1, raidSerial);
      try (ResultSet rs = ps.executeQuery()) {
        if (!rs.next()) {
          return null;
        }
        return new KickVoteRecord(
            rs.getInt(1), rs.getInt(2), rs.getInt(3), rs.getString(4),
            rs.getString(5), rs.getLong(6), rs.getLong(7));
      }
    }
  }

  static void upsertKickVote(
      Connection conn, int raidSerial, int initiatorId, int targetId,
      String yesVoters, String noVoters, long startedAt, long expiresAt) throws SQLException {
    String sql = "INSERT INTO raid_kick_vote(raid_serial,initiator_id,target_id,yes_voters,"
        + "no_voters,started_at,expires_at) VALUES(?,?,?,?,?,?,?) "
        + "ON CONFLICT(raid_serial) DO UPDATE SET initiator_id=excluded.initiator_id,"
        + "target_id=excluded.target_id,yes_voters=excluded.yes_voters,no_voters=excluded.no_voters,"
        + "started_at=excluded.started_at,expires_at=excluded.expires_at";
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setInt(1, raidSerial);
      ps.setInt(2, initiatorId);
      ps.setInt(3, targetId);
      ps.setString(4, yesVoters);
      ps.setString(5, noVoters);
      ps.setLong(6, startedAt);
      ps.setLong(7, expiresAt);
      ps.executeUpdate();
    }
  }

  static void deleteKickVote(Connection conn, int raidSerial) throws SQLException {
    try (PreparedStatement ps = conn.prepareStatement(
        "DELETE FROM raid_kick_vote WHERE raid_serial=?")) {
      ps.setInt(1, raidSerial);
      ps.executeUpdate();
    }
  }

  static boolean markMemberDelayed(
      Connection conn, int raidSerial, int characterId, long logoutTimeMs) throws SQLException {
    String sql = "UPDATE raid_member SET is_delayed=1, logout_time_ms=?, member_state=2 "
        + "WHERE raid_serial=? AND character_id=?";
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setLong(1, logoutTimeMs);
      ps.setInt(2, raidSerial);
      ps.setInt(3, characterId);
      return ps.executeUpdate() == 1;
    }
  }

  static int findDelayedActiveRaid(Connection conn, int characterId, int requestedRaidSerial)
      throws SQLException {
    String sql = requestedRaidSerial > 0
        ? "SELECT r.raid_serial FROM raid_instance r JOIN raid_member m "
            + "ON m.raid_serial=r.raid_serial WHERE r.raid_serial=? AND m.character_id=? "
            + "AND m.is_delayed=1 AND r.state IN ('RECRUITING','IN_PROGRESS') LIMIT 1"
        : "SELECT r.raid_serial FROM raid_instance r JOIN raid_member m "
            + "ON m.raid_serial=r.raid_serial WHERE m.character_id=? "
            + "AND m.is_delayed=1 AND r.state IN ('RECRUITING','IN_PROGRESS') "
            + "ORDER BY r.raid_serial DESC LIMIT 1";
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      if (requestedRaidSerial > 0) {
        ps.setInt(1, requestedRaidSerial);
        ps.setInt(2, characterId);
      } else {
        ps.setInt(1, characterId);
      }
      try (ResultSet rs = ps.executeQuery()) {
        return rs.next() ? rs.getInt(1) : 0;
      }
    }
  }

  static boolean restoreDelayedMember(Connection conn, int raidSerial, int characterId)
      throws SQLException {
    String sql = "UPDATE raid_member SET is_delayed=0, logout_time_ms=0, member_state=1 "
        + "WHERE raid_serial=? AND character_id=? AND is_delayed=1";
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setInt(1, raidSerial);
      ps.setInt(2, characterId);
      return ps.executeUpdate() == 1;
    }
  }

  static List<Integer> loadTimedOutMemberIds(Connection conn, int raidSerial, long cutoffMs)
      throws SQLException {
    String sql = "SELECT character_id FROM raid_member "
        + "WHERE raid_serial=? AND is_delayed=1 AND logout_time_ms > 0 AND logout_time_ms <= ? "
        + "ORDER BY logout_time_ms ASC, character_id ASC";
    List<Integer> ids = new ArrayList<>();
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setInt(1, raidSerial);
      ps.setLong(2, cutoffMs);
      try (ResultSet rs = ps.executeQuery()) {
        while (rs.next()) {
          ids.add(rs.getInt(1));
        }
      }
    }
    return ids;
  }

  static boolean updateMemberProfile(
      Connection conn, int raidSerial, int characterId, int level,
      long villageDps, int overPower, Boolean isReady, Boolean inWaitingVillage)
      throws SQLException {
    MemberDetail current = loadMemberDetail(conn, raidSerial, characterId);
    if (current == null) {
      return false;
    }
    int nextLevel = level > 0 ? level : current.level();
    long nextDps = villageDps >= 0L ? villageDps : current.villageDps();
    int nextOverPower = overPower >= 0 ? overPower : current.overPower();
    boolean readyFlag = isReady != null ? isReady : current.isReady();
    boolean waitingFlag = inWaitingVillage != null ? inWaitingVillage : current.inWaitingVillage();
    String sql = "UPDATE raid_member SET level=?, village_dps=?, over_power=?, "
        + "is_ready=?, in_waiting_village=? WHERE raid_serial=? AND character_id=?";
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setInt(1, nextLevel);
      ps.setLong(2, nextDps);
      ps.setInt(3, nextOverPower);
      ps.setInt(4, readyFlag ? 1 : 0);
      ps.setInt(5, waitingFlag ? 1 : 0);
      ps.setInt(6, raidSerial);
      ps.setInt(7, characterId);
      return ps.executeUpdate() == 1;
    }
  }

  static void upsertStageState(
      Connection conn, int raidSerial, int phaseNumber, String stageId,
      int stageState, int progressPoint, long now) throws SQLException {
    String sql = "INSERT INTO raid_stage_state(raid_serial,phase_number,stage_id,stage_state,"
        + "progress_point,updated_at) VALUES(?,?,?,?,?,?) "
        + "ON CONFLICT(raid_serial,phase_number) DO UPDATE SET stage_id=excluded.stage_id,"
        + "stage_state=excluded.stage_state,progress_point=excluded.progress_point,"
        + "updated_at=excluded.updated_at";
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setInt(1, raidSerial);
      ps.setInt(2, phaseNumber);
      ps.setString(3, stageId == null ? "" : stageId);
      ps.setInt(4, stageState);
      ps.setInt(5, Math.max(0, progressPoint));
      ps.setLong(6, now);
      ps.executeUpdate();
    }
  }

  static List<StageStateRecord> loadStageStates(Connection conn, int raidSerial)
      throws SQLException {
    if (!PvpMatchService.hasTable(conn, "raid_stage_state")) {
      return List.of();
    }
    String sql = "SELECT phase_number,stage_id,stage_state,progress_point,updated_at "
        + "FROM raid_stage_state WHERE raid_serial=? ORDER BY phase_number ASC";
    List<StageStateRecord> stages = new ArrayList<>();
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setInt(1, raidSerial);
      try (ResultSet rs = ps.executeQuery()) {
        while (rs.next()) {
          stages.add(new StageStateRecord(
              rs.getInt(1), rs.getString(2), rs.getInt(3), rs.getInt(4), rs.getLong(5)));
        }
      }
    }
    return stages;
  }

  static boolean hasLeaderStageProgress(Connection conn, int raidSerial, int actorId)
      throws SQLException {
    String sql = "SELECT 1 FROM raid_instance WHERE raid_serial=? AND leader_id=? "
        + "AND state IN ('IN_PROGRESS','CLEARED') AND progress_point > 0";
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setInt(1, raidSerial);
      ps.setInt(2, actorId);
      try (ResultSet rs = ps.executeQuery()) {
        return rs.next();
      }
    }
  }
}
