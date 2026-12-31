// 【模块职责】封装 l008 结算对存量团本表（raid_instance/raid_member/周锁定/战利品日志）的隔离读写。
// 【上游入口与下游输出】仅由 L008RaidSettlementCoordinator 在同一 SQLite 事务连接中调用。
// 【线程模型与不变量】无状态包内辅助类，不自行提交或建存量表，所有写入共享外层 BEGIN IMMEDIATE 事务。
// 【安全修改指南（供人类与轻量 AI 阅读）】SQL 列名须与 RaidInstanceStore 保持一致，改后跑 L008 回归。
package org.jfzr.expansion.l008;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;
import org.jfzr.data.dao.P12WaveStateDao.BusinessRejectionException;

final class L008RaidLockoutBridge {
  private L008RaidLockoutBridge() {}

  record RaidHeader(String regionId, String state, int currentPhase, int maxPhases) {}

  static RaidHeader loadAndValidateRaidHeader(Connection conn, int raidSerial) throws SQLException {
    if (!L008RaidContributionLedger.tableExists(conn, "raid_instance")) {
      throw new BusinessRejectionException("Raid not found: " + raidSerial);
    }
    String sql =
        "SELECT region_id, state, current_phase, max_phases FROM raid_instance WHERE raid_serial = ?";
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setInt(1, raidSerial);
      try (ResultSet rs = ps.executeQuery()) {
        if (!rs.next()) {
          throw new BusinessRejectionException("Raid not found: " + raidSerial);
        }
        String region = rs.getString(1);
        String state = rs.getString(2);
        int currentPhase = rs.getInt(3);
        int maxPhases = rs.getInt(4);
        if (!"IN_PROGRESS".equals(state)) {
          throw new BusinessRejectionException("Raid cannot settle while " + state + ": " + raidSerial);
        }
        if (currentPhase < maxPhases) {
          throw new BusinessRejectionException(
              "Raid phases incomplete (" + currentPhase + "/" + maxPhases + "): " + raidSerial);
        }
        return new RaidHeader(region, state, currentPhase, maxPhases);
      }
    }
  }

  static List<Integer> computeExcludedActiveMembers(
      Connection conn, int raidSerial, List<Integer> contributors) throws SQLException {
    if (!L008RaidContributionLedger.tableExists(conn, "raid_member")) {
      return List.of();
    }
    Set<Integer> eligibleSet = new LinkedHashSet<>(contributors);
    List<Integer> excluded = new ArrayList<>();
    String sql =
        "SELECT character_id FROM raid_member WHERE raid_serial = ? AND member_state = 1 "
            + "ORDER BY character_id ASC";
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setInt(1, raidSerial);
      try (ResultSet rs = ps.executeQuery()) {
        while (rs.next()) {
          int memberId = rs.getInt(1);
          if (!eligibleSet.contains(memberId)) {
            excluded.add(memberId);
          }
        }
      }
    }
    return excluded;
  }

  static boolean isLockedOut(
      Connection conn, int characterId, String regionId, String weekKey) throws SQLException {
    if (hasLockRow(conn, "raid_weekly_lockout", characterId, regionId, weekKey)) {
      return true;
    }
    return hasLockRow(conn, "p9_solo_raid_weekly_lock", characterId, regionId, weekKey);
  }

  private static boolean hasLockRow(
      Connection conn, String tableName, int characterId, String regionId, String weekKey)
      throws SQLException {
    if (!L008RaidContributionLedger.tableExists(conn, tableName)) {
      return false;
    }
    String sql =
        "SELECT clear_count FROM "
            + tableName
            + " WHERE character_id = ? AND region_id = ? AND week_key = ?";
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setInt(1, characterId);
      ps.setString(2, regionId);
      ps.setString(3, weekKey);
      try (ResultSet rs = ps.executeQuery()) {
        return rs.next() && rs.getInt(1) > 0;
      }
    }
  }

  static void upsertLockout(
      Connection conn, int characterId, String regionId, String weekKey, int raidSerial, long now)
      throws SQLException {
    if (!L008RaidContributionLedger.tableExists(conn, "raid_weekly_lockout")) {
      return;
    }
    String sql =
        "INSERT INTO raid_weekly_lockout("
            + "character_id, region_id, week_key, clear_count, last_raid_serial, cleared_at) "
            + "VALUES(?, ?, ?, 1, ?, ?) "
            + "ON CONFLICT(character_id, region_id, week_key) DO UPDATE SET "
            + "clear_count = clear_count + 1, last_raid_serial = excluded.last_raid_serial, "
            + "cleared_at = excluded.cleared_at";
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setInt(1, characterId);
      ps.setString(2, regionId);
      ps.setString(3, weekKey);
      ps.setInt(4, raidSerial);
      ps.setLong(5, now);
      ps.executeUpdate();
    }
  }

  static void insertLootLogIfPresent(
      Connection conn,
      int raidSerial,
      String regionId,
      String weekKey,
      int characterId,
      long gold,
      long dia,
      String itemId,
      long now)
      throws SQLException {
    if (!L008RaidContributionLedger.tableExists(conn, "raid_loot_log")) {
      return;
    }
    String sql =
        "INSERT INTO raid_loot_log("
            + "raid_serial, region_id, week_key, character_id, gold_reward, dia_reward, item_id, granted_at) "
            + "VALUES(?, ?, ?, ?, ?, ?, ?, ?)";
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

  static void markRaidCleared(Connection conn, int raidSerial, long now) throws SQLException {
    String sql =
        "UPDATE raid_instance SET state = 'CLEARED', current_phase = max_phases, updated_at = ? "
            + "WHERE raid_serial = ?";
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setLong(1, now);
      ps.setInt(2, raidSerial);
      ps.executeUpdate();
    }
  }
}
