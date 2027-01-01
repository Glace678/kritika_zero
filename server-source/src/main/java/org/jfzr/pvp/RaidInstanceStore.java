// 【职责】团本目录、状态摘要与完整快照的 SQLite 投影。
// 【上下游】目录、申请与协议回包从这里读取团本；成员与阶段由各自的存储模块读取。
// 【不变量】快照的成员顺序固定，目录只读请求不建表。
// 【修改指引】核对目录筛选、快照排序和数据库持久化；表定义在 RaidTables。
package org.jfzr.pvp;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.List;
import org.jfzr.pvp.RaidRosterStore.MemberRow;
import org.jfzr.pvp.RaidStageStore.StageStateRecord;

final class RaidInstanceStore {
  private RaidInstanceStore() {}

  static int findActiveRaid(Connection conn, int characterId) throws SQLException {
    String sql = "SELECT r.raid_serial FROM raid_instance r "
        + "JOIN raid_member m ON m.raid_serial=r.raid_serial "
        + "WHERE m.character_id=? AND r.state NOT IN ('CLEARED','DISBANDED') "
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
        + "WHERE m.character_id=? AND r.state IN ('RECRUITING','IN_PROGRESS','FAILED') "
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

  static String loadRecruitingRegion(Connection conn, int raidSerial) throws SQLException {
    try (PreparedStatement ps = conn.prepareStatement(
        "SELECT region_id FROM raid_instance WHERE raid_serial=? AND state='RECRUITING'")) {
      ps.setInt(1, raidSerial);
      try (ResultSet rs = ps.executeQuery()) {
        return rs.next() ? rs.getString(1) : "";
      }
    }
  }

  record RaidSnapshot(
      int raidSerial, String title, String regionId, int leaderId, long leaderAccountId,
      String state, int currentPhase, int maxPhases, boolean isRecruit, int progressPoint,
      List<Integer> memberIds, List<MemberRow> members, List<StageStateRecord> stageStates,
      long createdAt) {}

  static RaidSnapshot loadRaidSnapshot(Connection conn, int raidSerial) throws SQLException {
    String sql = "SELECT title, region_id, leader_id, leader_account_id, state, "
        + "current_phase, max_phases, is_recruit, progress_point, created_at "
        + "FROM raid_instance WHERE raid_serial=?";
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setInt(1, raidSerial);
      try (ResultSet rs = ps.executeQuery()) {
        if (!rs.next()) {
          return null;
        }
        List<MemberRow> members = RaidRosterStore.loadMembers(conn, raidSerial);
        List<Integer> memberIds = members.stream().map(MemberRow::characterId).toList();
        List<StageStateRecord> stageStates = RaidStageStore.loadStageStates(conn, raidSerial);
        return new RaidSnapshot(
            raidSerial, rs.getString(1), rs.getString(2), rs.getInt(3), rs.getLong(4),
            rs.getString(5), rs.getInt(6), rs.getInt(7), rs.getInt(8) != 0, rs.getInt(9),
            memberIds, List.copyOf(members), List.copyOf(stageStates), rs.getLong(10));
      }
    }
  }

  record RaidDetail(
      int raidSerial,
      String title,
      String regionId,
      int leaderId,
      long leaderAccountId,
      String state,
      int currentPhase,
      int maxPhases,
      boolean isRecruit,
      int progressPoint,
      long createdAt,
      long updatedAt,
      int memberCount) {}

  static RaidDetail loadRaidDetail(Connection conn, int raidSerial) throws SQLException {
    String sql = "SELECT r.raid_serial, r.title, r.region_id, r.leader_id, r.leader_account_id, "
        + "r.state, r.current_phase, r.max_phases, r.is_recruit, r.progress_point, "
        + "r.created_at, r.updated_at, "
        + "(SELECT COUNT(*) FROM raid_member m WHERE m.raid_serial=r.raid_serial) "
        + "FROM raid_instance r WHERE r.raid_serial=?";
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setInt(1, raidSerial);
      try (ResultSet rs = ps.executeQuery()) {
        return rs.next() ? readRaidDetail(rs) : null;
      }
    }
  }

  static int countRaidsReadOnly(Connection conn, String regionId) throws SQLException {
    boolean hasRegion = regionId != null && !regionId.isBlank();
    String sql = hasRegion
        ? "SELECT COUNT(*) FROM raid_instance WHERE state NOT IN ('DISBANDED') AND region_id=?"
        : "SELECT COUNT(*) FROM raid_instance WHERE state NOT IN ('DISBANDED')";
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      if (hasRegion) {
        ps.setString(1, regionId);
      }
      try (ResultSet rs = ps.executeQuery()) {
        return rs.next() ? rs.getInt(1) : 0;
      }
    }
  }

  static List<RaidDetail> listRaidDetailsReadOnly(
      Connection conn, String regionId, int offset, int limit) throws SQLException {
    if (limit <= 0) {
      return List.of();
    }
    boolean hasRegion = regionId != null && !regionId.isBlank();
    String sql = "SELECT r.raid_serial, r.title, r.region_id, r.leader_id, r.leader_account_id, "
        + "r.state, r.current_phase, r.max_phases, r.is_recruit, r.progress_point, "
        + "r.created_at, r.updated_at, "
        + "(SELECT COUNT(*) FROM raid_member m WHERE m.raid_serial=r.raid_serial) "
        + "FROM raid_instance r WHERE r.state NOT IN ('DISBANDED')"
        + (hasRegion ? " AND r.region_id=?" : "")
        + " ORDER BY r.raid_serial DESC LIMIT ? OFFSET ?";
    List<RaidDetail> rows = new ArrayList<>();
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      int idx = 1;
      if (hasRegion) {
        ps.setString(idx++, regionId);
      }
      ps.setInt(idx++, Math.min(100, limit));
      ps.setInt(idx, Math.max(0, offset));
      try (ResultSet rs = ps.executeQuery()) {
        while (rs.next()) {
          rows.add(readRaidDetail(rs));
        }
      }
    }
    return rows;
  }

  private static RaidDetail readRaidDetail(ResultSet rs) throws SQLException {
    return new RaidDetail(
        rs.getInt(1), rs.getString(2), rs.getString(3), rs.getInt(4), rs.getLong(5),
        rs.getString(6), rs.getInt(7), rs.getInt(8), rs.getInt(9) != 0, rs.getInt(10),
        rs.getLong(11), rs.getLong(12), rs.getInt(13));
  }

  static boolean updateRaidMeta(
      Connection conn, int raidSerial, int leaderId, String title, boolean isRecruit, long now)
      throws SQLException {
    String stateFilter = isRecruit ? "state='RECRUITING'" : "state IN ('RECRUITING','IN_PROGRESS')";
    String sql = "UPDATE raid_instance SET title=?, is_recruit=?, updated_at=? "
        + "WHERE raid_serial=? AND leader_id=? AND " + stateFilter;
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setString(1, title);
      ps.setInt(2, isRecruit ? 1 : 0);
      ps.setLong(3, now);
      ps.setInt(4, raidSerial);
      ps.setInt(5, leaderId);
      return ps.executeUpdate() == 1;
    }
  }
}
