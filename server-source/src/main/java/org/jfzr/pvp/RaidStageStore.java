// 【职责】开团、失败重试、阶段可见性与结算持久化。
// 【上下游】开团、战斗事件和结算使用同一事务内的阶段更新。
// 【不变量】不改变首领、队员、周锁定的状态迁移或奖励。
// 【修改指引】用真实 SQLite 重放开团、失败重试、阶段读取与结算。
package org.jfzr.pvp;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.List;
import org.jfzr.feature.SoloRaidDirector;

final class RaidStageStore {
  private RaidStageStore() {}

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
    return startRaidWithPolicy(
        conn, raidSerial, actorId, weekKey, now, RaidInstanceService.StartRaidPolicy.LEGACY).success();
  }

  static RaidInstanceService.RaidActionResult startRaidWithPolicy(
      Connection conn, int raidSerial, int actorId, String weekKey, long now,
      RaidInstanceService.StartRaidPolicy policy) throws SQLException {
    String sql = "SELECT leader_id, region_id, state FROM raid_instance WHERE raid_serial=?";
    int leaderId;
    String region;
    String state;
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setInt(1, raidSerial);
      try (ResultSet rs = ps.executeQuery()) {
        if (!rs.next()) {
          return RaidInstanceService.RaidActionResult.fail(
              raidSerial, RaidInstanceService.COND_INVALID_STATE, "Raid not found");
        }
        leaderId = rs.getInt(1);
        region = rs.getString(2);
        state = rs.getString(3);
      }
    }
    String normalizedRegion = SoloRaidDirector.normalizeRegionId(region);
    if (leaderId != actorId || !"RECRUITING".equals(state) || normalizedRegion == null) {
      return RaidInstanceService.RaidActionResult.fail(
          raidSerial, RaidInstanceService.COND_INVALID_STATE,
          "Only leader can start a RECRUITING raid");
    }
    RaidInstanceService.RaidActionResult check = RaidEntryStore.validateStartMembers(
        conn, raidSerial, leaderId, normalizedRegion, weekKey, policy);
    if (!check.success()) {
      return check;
    }
    try (PreparedStatement up = conn.prepareStatement(
        "UPDATE raid_instance SET state='IN_PROGRESS', current_phase=1, is_recruit=0, updated_at=? "
            + "WHERE raid_serial=?")) {
      up.setLong(1, now);
      up.setInt(2, raidSerial);
      if (up.executeUpdate() != 1) {
        return RaidInstanceService.RaidActionResult.fail(
            raidSerial, RaidInstanceService.COND_INVALID_STATE, "Failed to start raid");
      }
    }
    clearTransientRaidState(conn, raidSerial);
    upsertStageState(conn, raidSerial, 1, "", 1, 0, now);
    return RaidInstanceService.RaidActionResult.ok(raidSerial);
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

  static boolean failRaid(Connection conn, int raidSerial, long now) throws SQLException {
    String sql = "UPDATE raid_instance SET state='FAILED', is_recruit=0, updated_at=? "
        + "WHERE raid_serial=? AND state IN ('RECRUITING','IN_PROGRESS')";
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setLong(1, now);
      ps.setInt(2, raidSerial);
      if (ps.executeUpdate() != 1) {
        return false;
      }
    }
    resetMembersAfterFail(conn, raidSerial);
    return true;
  }

  static boolean failRaidByLeader(Connection conn, int raidSerial, int actorId, long now)
      throws SQLException {
    String sql = "UPDATE raid_instance SET state='FAILED', is_recruit=0, updated_at=? "
        + "WHERE raid_serial=? AND leader_id=? AND state IN ('RECRUITING','IN_PROGRESS')";
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setLong(1, now);
      ps.setInt(2, raidSerial);
      ps.setInt(3, actorId);
      if (ps.executeUpdate() != 1) {
        return false;
      }
    }
    resetMembersAfterFail(conn, raidSerial);
    return true;
  }

  static void resetMembersAfterFail(Connection conn, int raidSerial) throws SQLException {
    String sql = "UPDATE raid_member SET is_ready=0, in_waiting_village=0, member_state=1 "
        + "WHERE raid_serial=?";
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setInt(1, raidSerial);
      ps.executeUpdate();
    }
    if (PvpMatchService.hasTable(conn, "raid_kick_vote")) {
      RaidVoteStore.deleteKickVote(conn, raidSerial);
    }
  }

  static boolean retryFailedRaid(Connection conn, int raidSerial, int leaderId, long now)
      throws SQLException {
    String sql = "UPDATE raid_instance SET state='RECRUITING', current_phase=0, progress_point=0, "
        + "is_recruit=1, updated_at=? WHERE raid_serial=? AND leader_id=? AND state='FAILED'";
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setLong(1, now);
      ps.setInt(2, raidSerial);
      ps.setInt(3, leaderId);
      if (ps.executeUpdate() != 1) {
        return false;
      }
    }
    String resetSql = "UPDATE raid_member SET damage_dealt=0, is_ready=0, in_waiting_village=0, "
        + "member_state=1, is_delayed=0, logout_time_ms=0 WHERE raid_serial=?";
    try (PreparedStatement ps = conn.prepareStatement(resetSql)) {
      ps.setInt(1, raidSerial);
      ps.executeUpdate();
    }
    if (PvpMatchService.hasTable(conn, "raid_stage_state")) {
      try (PreparedStatement ps = conn.prepareStatement(
          "DELETE FROM raid_stage_state WHERE raid_serial=?")) {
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
    return true;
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

  record StageStateRecord(
      int phaseNumber, String stageId, int stageState, int progressPoint, long updatedAt) {}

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

  static boolean isStageReadableByMember(Connection conn, int raidSerial, int characterId)
      throws SQLException {
    if (raidSerial <= 0 || characterId <= 0) {
      return false;
    }
    String sql = "SELECT 1 FROM raid_instance r JOIN raid_member m ON m.raid_serial=r.raid_serial "
        + "WHERE r.raid_serial=? AND m.character_id=? "
        + "AND r.state IN ('IN_PROGRESS','FAILED','CLEARED') LIMIT 1";
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setInt(1, raidSerial);
      ps.setInt(2, characterId);
      try (ResultSet rs = ps.executeQuery()) {
        return rs.next();
      }
    }
  }

  static int findLatestStageReadableRaid(Connection conn, int characterId) throws SQLException {
    if (characterId <= 0) {
      return 0;
    }
    String sql = "SELECT r.raid_serial FROM raid_instance r "
        + "JOIN raid_member m ON m.raid_serial=r.raid_serial "
        + "WHERE m.character_id=? AND r.state IN ('IN_PROGRESS','FAILED','CLEARED') "
        + "ORDER BY r.raid_serial DESC LIMIT 1";
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setInt(1, characterId);
      try (ResultSet rs = ps.executeQuery()) {
        return rs.next() ? rs.getInt(1) : 0;
      }
    }
  }
}
