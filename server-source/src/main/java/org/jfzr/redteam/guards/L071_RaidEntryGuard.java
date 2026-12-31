// 【模块职责】提供 L071 团本准入前置、招募板区域一致性与开团全员复核的 fail-closed 独立防线胶囊。
// 【上游入口与下游输出】供 RaidInstanceService、RaidInstanceStore 与红队回归套件调用，读取 SQLite 角色等级、战力与申请表并返回 RaidActionResult。
// 【线程模型与不变量】无状态纯函数工具类，复用调用方连接/事务；缺表、缺列、缺行或参数非法一律 fail-closed 拒绝，绝不写库。
// 【安全修改指南（供人类与轻量 AI 阅读）】变更门槛或表结构后运行 python3 server-source/build.py 与 org.jfzr.redteam.PartyRaidDungeonFuzzTest。
package org.jfzr.redteam.guards;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.List;
import org.jfzr.economy.TradeModels;
import org.jfzr.feature.SoloRaidDirector;
import org.jfzr.pvp.RaidInstanceService;
import org.jfzr.pvp.RaidInstanceService.RaidActionResult;
import org.jfzr.pvp.RaidInstanceService.RaidEntryRequirement;

public final class L071_RaidEntryGuard {
  public static final int DEFAULT_MIN_LEVEL = 60;
  public static final long DEFAULT_MIN_OVERPOWER = 10000L;

  private L071_RaidEntryGuard() {}

  public static RaidActionResult verifyMemberRequirementFailClosed(
      Connection conn, String regionId, int charId) throws SQLException {
    String normalizedRegion = SoloRaidDirector.normalizeRegionId(regionId);
    if (conn == null || charId <= 0 || normalizedRegion == null) {
      return fail(0, RaidInstanceService.COND_INVALID_STATE,
          "Invalid raid entry guard parameters");
    }
    RaidEntryRequirement req = loadEntryRequirement(conn, normalizedRegion);
    RaidActionResult levelResult = checkLevelFailClosed(conn, charId, req.minLevel());
    if (!levelResult.success()) {
      return levelResult;
    }
    return checkOverPowerFailClosed(conn, charId, req.minOverPower());
  }

  public static RaidActionResult verifySeekerRegionMatch(
      Connection conn, int raidSerial, String raidRegionId, int targetCharId) throws SQLException {
    String normalizedRaidRegion = SoloRaidDirector.normalizeRegionId(raidRegionId);
    if (conn == null || raidSerial <= 0 || targetCharId <= 0 || normalizedRaidRegion == null) {
      return fail(Math.max(0, raidSerial), RaidInstanceService.COND_INVALID_STATE,
          "Invalid seeker region match parameters");
    }
    if (!tableExists(conn, "raid_join_requester")) {
      return fail(raidSerial, RaidInstanceService.COND_INVALID_STATE,
          "Missing raid_join_requester table");
    }
    String seekerRegion = queryRequesterRegion(conn, raidSerial, targetCharId);
    if (seekerRegion == null) {
      return fail(raidSerial, RaidInstanceService.COND_INVALID_STATE,
          "No raid_join_requester record for character " + targetCharId);
    }
    String normalizedSeekerRegion = SoloRaidDirector.normalizeRegionId(seekerRegion);
    if (!normalizedRaidRegion.equals(normalizedSeekerRegion)) {
      return fail(raidSerial, RaidInstanceService.COND_INVALID_STATE,
          "Seeker " + targetCharId + " region " + seekerRegion
              + " does not match raid region " + normalizedRaidRegion);
    }
    return ok(raidSerial);
  }

  public static RaidActionResult verifyAllMembersBeforeStart(
      Connection conn, int raidSerial, String regionId) throws SQLException {
    String normalizedRegion = SoloRaidDirector.normalizeRegionId(regionId);
    if (conn == null || raidSerial <= 0 || normalizedRegion == null) {
      return fail(Math.max(0, raidSerial), RaidInstanceService.COND_INVALID_STATE,
          "Invalid start raid guard parameters");
    }
    if (!tableExists(conn, "raid_member")) {
      return fail(raidSerial, RaidInstanceService.COND_INVALID_STATE,
          "Missing raid_member table");
    }
    List<Integer> memberIds = loadRaidMemberIds(conn, raidSerial);
    if (memberIds.isEmpty()) {
      return fail(raidSerial, RaidInstanceService.COND_INVALID_STATE,
          "Raid " + raidSerial + " has no members");
    }
    for (int memberId : memberIds) {
      RaidActionResult check = verifyMemberRequirementFailClosed(conn, normalizedRegion, memberId);
      if (!check.success()) {
        return fail(raidSerial, check.conditionResult(), check.message());
      }
    }
    return ok(raidSerial);
  }

  private static RaidEntryRequirement loadEntryRequirement(
      Connection conn, String regionId) throws SQLException {
    if (!tableExists(conn, "raid_entry_rule")) {
      return new RaidEntryRequirement(DEFAULT_MIN_LEVEL, DEFAULT_MIN_OVERPOWER);
    }
    String sql = "SELECT min_level, min_overpower FROM raid_entry_rule WHERE region_id=? LIMIT 1";
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setString(1, regionId);
      try (ResultSet rs = ps.executeQuery()) {
        if (rs.next()) {
          return new RaidEntryRequirement(
              Math.max(1, rs.getInt(1)), Math.max(0L, rs.getLong(2)));
        }
      }
    }
    return new RaidEntryRequirement(DEFAULT_MIN_LEVEL, DEFAULT_MIN_OVERPOWER);
  }

  private static RaidActionResult checkLevelFailClosed(
      Connection conn, int charId, int minLevel) throws SQLException {
    if (minLevel <= 1) {
      return ok(0);
    }
    if (!tableExists(conn, "game_character")
        || !TradeModels.columnExists(conn, "game_character", "level")) {
      return fail(0, RaidInstanceService.COND_LEVEL_TOO_LOW,
          "Missing game_character.level for minLevel=" + minLevel);
    }
    Integer actualLevel = queryCharacterLevel(conn, charId);
    if (actualLevel == null) {
      return fail(0, RaidInstanceService.COND_LEVEL_TOO_LOW,
          "Character " + charId + " missing in game_character for minLevel=" + minLevel);
    }
    if (actualLevel < minLevel) {
      return fail(0, RaidInstanceService.COND_LEVEL_TOO_LOW,
          "Character " + charId + " level " + actualLevel + " below raid minLevel " + minLevel);
    }
    return ok(0);
  }

  private static RaidActionResult checkOverPowerFailClosed(
      Connection conn, int charId, long minOverPower) throws SQLException {
    if (minOverPower <= 0L) {
      return ok(0);
    }
    if (!tableExists(conn, "rank_combat_power")
        || !TradeModels.columnExists(conn, "rank_combat_power", "combat_power")) {
      return fail(0, RaidInstanceService.COND_OVERPOWER_TOO_LOW,
          "Missing rank_combat_power.combat_power for minOverPower=" + minOverPower);
    }
    Long actualPower = queryCharacterOverPower(conn, charId);
    if (actualPower == null) {
      return fail(0, RaidInstanceService.COND_OVERPOWER_TOO_LOW,
          "Character " + charId + " missing in rank_combat_power for minOverPower=" + minOverPower);
    }
    if (actualPower < minOverPower) {
      return fail(0, RaidInstanceService.COND_OVERPOWER_TOO_LOW,
          "Character " + charId + " OverPower " + actualPower
              + " below raid minOverPower " + minOverPower);
    }
    return ok(0);
  }

  private static Integer queryCharacterLevel(Connection conn, int charId) throws SQLException {
    String sql = "SELECT level FROM game_character WHERE id=? LIMIT 1";
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setInt(1, charId);
      try (ResultSet rs = ps.executeQuery()) {
        if (!rs.next()) {
          return null;
        }
        int level = rs.getInt(1);
        return rs.wasNull() ? null : level;
      }
    }
  }

  private static Long queryCharacterOverPower(Connection conn, int charId) throws SQLException {
    String sql = "SELECT combat_power FROM rank_combat_power WHERE character_id=? LIMIT 1";
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setInt(1, charId);
      try (ResultSet rs = ps.executeQuery()) {
        if (!rs.next()) {
          return null;
        }
        long power = rs.getLong(1);
        return rs.wasNull() ? null : power;
      }
    }
  }

  private static String queryRequesterRegion(
      Connection conn, int raidSerial, int targetCharId) throws SQLException {
    String sql = "SELECT region_id FROM raid_join_requester "
        + "WHERE character_id=? AND (raid_serial=? OR raid_serial=0) "
        + "ORDER BY raid_serial DESC LIMIT 1";
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setInt(1, targetCharId);
      ps.setInt(2, raidSerial);
      try (ResultSet rs = ps.executeQuery()) {
        return rs.next() ? rs.getString(1) : null;
      }
    }
  }

  private static List<Integer> loadRaidMemberIds(
      Connection conn, int raidSerial) throws SQLException {
    List<Integer> members = new ArrayList<>();
    String sql = "SELECT character_id FROM raid_member WHERE raid_serial=? "
        + "ORDER BY joined_at ASC, character_id ASC";
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setInt(1, raidSerial);
      try (ResultSet rs = ps.executeQuery()) {
        while (rs.next()) {
          members.add(rs.getInt(1));
        }
      }
    }
    return members;
  }

  private static boolean tableExists(Connection conn, String tableName) throws SQLException {
    String sql = "SELECT 1 FROM sqlite_master WHERE type='table' AND name=? LIMIT 1";
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setString(1, tableName);
      try (ResultSet rs = ps.executeQuery()) {
        return rs.next();
      }
    }
  }

  private static RaidActionResult ok(int raidSerial) {
    return new RaidActionResult(true, raidSerial, RaidInstanceService.COND_OK, "");
  }

  private static RaidActionResult fail(int raidSerial, int conditionResult, String message) {
    return new RaidActionResult(false, raidSerial, conditionResult, message == null ? "" : message);
  }
}
