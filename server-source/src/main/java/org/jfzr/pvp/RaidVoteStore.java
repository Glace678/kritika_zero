// 【职责】团队副本投票存储及离队票数修正。
// 【上下游】团队管理和成员离队复用同一投票行。
// 【不变量】投票成员离开时按原规则清票，不改赞成或反对的阈值。
// 【修改指引】投票者及目标分别离队后检查保存的票据。
package org.jfzr.pvp;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;

final class RaidVoteStore {
  private RaidVoteStore() {}

  record KickVoteRecord(
      int raidSerial, int initiatorId, int targetId, String yesVoters,
      String noVoters, long startedAt, long expiresAt) {}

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

  static void pruneKickVoteOnMemberExit(Connection conn, int raidSerial, int characterId)
      throws SQLException {
    if (raidSerial <= 0 || characterId <= 0 || !PvpMatchService.hasTable(conn, "raid_kick_vote")) {
      return;
    }
    KickVoteRecord vote = loadKickVote(conn, raidSerial);
    if (vote == null) {
      return;
    }
    if (vote.targetId() == characterId) {
      deleteKickVote(conn, raidSerial);
      return;
    }
    String nextYes = removeVoterId(vote.yesVoters(), characterId);
    String nextNo = removeVoterId(vote.noVoters(), characterId);
    if (!nextYes.equals(vote.yesVoters()) || !nextNo.equals(vote.noVoters())) {
      upsertKickVote(
          conn, raidSerial, vote.initiatorId(), vote.targetId(),
          nextYes, nextNo, vote.startedAt(), vote.expiresAt());
    }
  }

  private static String removeVoterId(String raw, int characterId) {
    if (raw == null || raw.isBlank()) {
      return "";
    }
    String target = String.valueOf(characterId);
    StringBuilder sb = new StringBuilder();
    for (String part : raw.split(",")) {
      String trimmed = part.trim();
      if (trimmed.isEmpty() || target.equals(trimmed)) {
        continue;
      }
      if (sb.length() > 0) {
        sb.append(',');
      }
      sb.append(trimmed);
    }
    return sb.toString();
  }
}
