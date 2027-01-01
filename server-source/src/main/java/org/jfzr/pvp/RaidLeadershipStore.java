// 【职责】成员离队、队长交接、掉线与重连。
// 【上下游】掉线与主动离队从这里更新成员和团本状态。
// 【不变量】选取新队长的排序、队长标记与原事务保持一致。
// 【修改指引】验证有在线接班人、无接班人和重连三种情况。
package org.jfzr.pvp;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.List;

final class RaidLeadershipStore {
  private RaidLeadershipStore() {}

  record RaidStateInfo(String state, int leaderId) {}

  record NextLeader(int characterId, long accountId) {}

  record LeaveOutcome(boolean removed, long newLeaderAccountId) {}

  static LeaveOutcome leaveRaidWithOutcome(
      Connection conn, int raidSerial, int characterId, long now) throws SQLException {
    RaidStateInfo stateInfo = loadRaidStateInfo(conn, raidSerial);
    if (stateInfo == null
        || "CLEARED".equals(stateInfo.state())
        || "DISBANDED".equals(stateInfo.state())) {
      return new LeaveOutcome(false, 0L);
    }
    boolean wasLeader = stateInfo.leaderId() == characterId;
    int removed;
    try (PreparedStatement ps = conn.prepareStatement(
        "DELETE FROM raid_member WHERE raid_serial=? AND character_id=?")) {
      ps.setInt(1, raidSerial);
      ps.setInt(2, characterId);
      removed = ps.executeUpdate();
    }
    if (removed == 0) {
      return new LeaveOutcome(false, 0L);
    }
    RaidVoteStore.pruneKickVoteOnMemberExit(conn, raidSerial, characterId);
    NextLeader next = findNextOnlineMember(conn, raidSerial);
    if (next != null) {
      if (wasLeader) {
        transferLeader(conn, raidSerial, next, now);
        return new LeaveOutcome(true, next.accountId());
      }
      return new LeaveOutcome(true, 0L);
    }
    if (stateInfo != null && "IN_PROGRESS".equals(stateInfo.state())) {
      failRaidInTx(conn, raidSerial, now);
    } else {
      disbandRaid(conn, raidSerial, now);
    }
    return new LeaveOutcome(true, 0L);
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

  static NextLeader findNextOnlineMember(Connection conn, int raidSerial) throws SQLException {
    String sql = "SELECT character_id, account_id FROM raid_member "
        + "WHERE raid_serial=? ORDER BY is_delayed ASC, joined_at ASC, character_id ASC LIMIT 1";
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
    RaidStageStore.clearTransientRaidState(conn, raidSerial);
  }

  static void failRaidInTx(Connection conn, int raidSerial, long now) throws SQLException {
    try (PreparedStatement ps = conn.prepareStatement(
        "UPDATE raid_instance SET state='FAILED', is_recruit=0, updated_at=? WHERE raid_serial=?")) {
      ps.setLong(1, now);
      ps.setInt(2, raidSerial);
      ps.executeUpdate();
    }
    RaidStageStore.resetMembersAfterFail(conn, raidSerial);
  }

  static boolean markMemberDelayed(
      Connection conn, int raidSerial, int characterId, long logoutTimeMs) throws SQLException {
    String sql = "UPDATE raid_member SET is_delayed=1, logout_time_ms=?, member_state=0 "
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
}
