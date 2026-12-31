// 【模块职责】封装团本结算协调器所需的团本实例校验、周锁定读写与战利品日志持久化 SQL。
// 【上游入口与下游输出】仅由 L008RaidSettlementCoordinator_PR1007 在同一 SQLite 事务连接上调用。
// 【线程模型与不变量】无状态包级辅助类；读写前检查表存在性，不修改任何存量表结构。
// 【安全修改指南（供人类与轻量 AI 阅读）】变动团本表字段访问后运行 L008ContributionAndPendingLootTest_PR1007。
package org.jfzr.expansion.l008;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.List;
import org.jfzr.data.dao.P12WaveStateDao.BusinessRejectionException;
import org.jfzr.feature.SoloRaidDirector;

final class L008RaidSettlementStore {
  record RaidHeader(String regionId, String state, int currentPhase, int maxPhases) {}

  private L008RaidSettlementStore() {}

  static RaidHeader loadAndValidateRaidHeader(Connection conn, int raidSerial) throws SQLException {
    if (!L008RaidContributionLedger_PR1007.tableExists(conn, "raid_instance")) {
      throw new BusinessRejectionException("Raid not found: " + raidSerial);
    }
    String sql =
        "SELECT region_id, state, current_phase, max_phases FROM raid_instance WHERE raid_serial=?";
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setInt(1, raidSerial);
      try (ResultSet rs = ps.executeQuery()) {
        if (!rs.next()) {
          throw new BusinessRejectionException("Raid not found: " + raidSerial);
        }
        String region = SoloRaidDirector.normalizeRegionId(rs.getString(1));
        String state = rs.getString(2);
        int currentPhase = rs.getInt(3);
        int maxPhases = rs.getInt(4);
        validateRaidState(raidSerial, region, state, currentPhase, maxPhases);
        return new RaidHeader(region, state, currentPhase, maxPhases);
      }
    }
  }

  private static void validateRaidState(
      int raidSerial, String region, String state, int currentPhase, int maxPhases) {
    if (region == null) {
      throw new BusinessRejectionException("Invalid raid region: " + raidSerial);
    }
    if (!"IN_PROGRESS".equals(state)) {
      throw new BusinessRejectionException("Raid cannot settle while " + state + ": " + raidSerial);
    }
    if (currentPhase < maxPhases) {
      throw new BusinessRejectionException(
          "Raid phases incomplete (" + currentPhase + "/" + maxPhases + "): " + raidSerial);
    }
  }

  static void execSql(Connection conn, String sql) throws SQLException {
    try (Statement stmt = conn.createStatement()) {
      stmt.execute(sql);
    }
  }

  static void markRaidCleared(Connection conn, int raidSerial, long now) throws SQLException {
    String sql =
        "UPDATE raid_instance SET state='CLEARED', current_phase=max_phases, updated_at=? "
            + "WHERE raid_serial=?";
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setLong(1, now);
      ps.setInt(2, raidSerial);
      ps.executeUpdate();
    }
  }

  static List<Integer> findExcludedMembers(
      Connection conn, int raidSerial, List<Integer> eligible) throws SQLException {
    if (!L008RaidContributionLedger_PR1007.tableExists(conn, "raid_member")) {
      return List.of();
    }
    List<Integer> excluded = new ArrayList<>();
    String sql =
        "SELECT character_id FROM raid_member WHERE raid_serial=? AND member_state=1 "
            + "ORDER BY character_id ASC";
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setInt(1, raidSerial);
      try (ResultSet rs = ps.executeQuery()) {
        while (rs.next()) {
          int memberId = rs.getInt(1);
          if (!eligible.contains(memberId)) {
            excluded.add(memberId);
          }
        }
      }
    }
    return excluded;
  }

  static boolean isWeeklyLockedOut(
      Connection conn, int characterId, String regionId, String weekKey) throws SQLException {
    if (L008RaidContributionLedger_PR1007.tableExists(conn, "raid_weekly_lockout")
        && queryExists(
            conn,
            "SELECT 1 FROM raid_weekly_lockout WHERE character_id=? AND region_id=? "
                + "AND week_key=? AND clear_count > 0 LIMIT 1",
            characterId,
            regionId,
            weekKey)) {
      return true;
    }
    return L008RaidContributionLedger_PR1007.tableExists(conn, "p9_solo_raid_weekly_lock")
        && queryExists(
            conn,
            "SELECT 1 FROM p9_solo_raid_weekly_lock WHERE character_id=? AND region_id=? "
                + "AND week_key=? LIMIT 1",
            characterId,
            regionId,
            weekKey);
  }

  private static boolean queryExists(
      Connection conn, String sql, int characterId, String regionId, String weekKey)
      throws SQLException {
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setInt(1, characterId);
      ps.setString(2, regionId);
      ps.setString(3, weekKey);
      try (ResultSet rs = ps.executeQuery()) {
        return rs.next();
      }
    }
  }

  static void upsertWeeklyLockoutIfPresent(
      Connection conn, int characterId, String region, String weekKey, int raidSerial, long now)
      throws SQLException {
    if (!L008RaidContributionLedger_PR1007.tableExists(conn, "raid_weekly_lockout")) {
      return;
    }
    String sql =
        "INSERT INTO raid_weekly_lockout(character_id, region_id, week_key, clear_count, "
            + "last_raid_serial, cleared_at) VALUES(?,?,?,1,?,?) "
            + "ON CONFLICT(character_id, region_id, week_key) DO UPDATE SET "
            + "clear_count=clear_count+1, last_raid_serial=excluded.last_raid_serial, "
            + "cleared_at=excluded.cleared_at";
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setInt(1, characterId);
      ps.setString(2, region);
      ps.setString(3, weekKey);
      ps.setInt(4, raidSerial);
      ps.setLong(5, now);
      ps.executeUpdate();
    }
  }

  static void insertLootLogIfPresent(
      Connection conn,
      int raidSerial,
      String region,
      String weekKey,
      int characterId,
      long gold,
      long dia,
      String bossItemId,
      long now)
      throws SQLException {
    if (!L008RaidContributionLedger_PR1007.tableExists(conn, "raid_loot_log")) {
      return;
    }
    String sql =
        "INSERT OR IGNORE INTO raid_loot_log(raid_serial, region_id, week_key, character_id, "
            + "gold_reward, dia_reward, item_id, granted_at) VALUES(?,?,?,?,?,?,?,?)";
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setInt(1, raidSerial);
      ps.setString(2, region);
      ps.setString(3, weekKey);
      ps.setInt(4, characterId);
      ps.setLong(5, gold);
      ps.setLong(6, dia);
      ps.setString(7, bossItemId);
      ps.setLong(8, now);
      ps.executeUpdate();
    }
  }
}
