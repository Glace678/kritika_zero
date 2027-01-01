// 【职责】检查团本准入要求、角色准备状态和每周锁定。
// 【上下游】开团与申请调用本模块，使用调用方连接读取角色和锁定表。
// 【不变量】保留严格与兼容准入策略的差别，不改变等级或战力阈值。
// 【修改指引】同时验证已准备、待准备、正常入队与周锁定。
package org.jfzr.pvp;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.List;

final class RaidEntryStore {
  private RaidEntryStore() {}

  static final int DEFAULT_MIN_LEVEL = 60;
  static final long DEFAULT_MIN_OVERPOWER = 10000L;

  static boolean isLockedOut(Connection conn, int characterId, String regionId, String weekKey)
      throws SQLException {
    if (PvpMatchService.hasTable(conn, "raid_weekly_lockout")) {
      String sql = "SELECT clear_count FROM raid_weekly_lockout "
          + "WHERE character_id=? AND region_id=? AND week_key=?";
      try (PreparedStatement ps = conn.prepareStatement(sql)) {
        ps.setInt(1, characterId);
        ps.setString(2, regionId);
        ps.setString(3, weekKey);
        try (ResultSet rs = ps.executeQuery()) {
          if (rs.next() && rs.getInt(1) > 0) {
            return true;
          }
        }
      }
    }
    if (!PvpMatchService.hasTable(conn, "p9_solo_raid_weekly_lock")) {
      return false;
    }
    String soloSql = "SELECT 1 FROM p9_solo_raid_weekly_lock "
        + "WHERE character_id=? AND region_id=? AND week_key=?";
    try (PreparedStatement ps = conn.prepareStatement(soloSql)) {
      ps.setInt(1, characterId);
      ps.setString(2, regionId);
      ps.setString(3, weekKey);
      try (ResultSet rs = ps.executeQuery()) {
        return rs.next();
      }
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

  static void upsertEntryRequirement(
      Connection conn, String regionId, int minLevel, long minOverPower) throws SQLException {
    String sql = "INSERT INTO raid_entry_rule(region_id, min_level, min_overpower) VALUES(?,?,?) "
        + "ON CONFLICT(region_id) DO UPDATE SET min_level=excluded.min_level, "
        + "min_overpower=excluded.min_overpower";
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setString(1, regionId);
      ps.setInt(2, Math.max(1, minLevel));
      ps.setLong(3, Math.max(0L, minOverPower));
      ps.executeUpdate();
    }
  }

  static RaidInstanceService.RaidEntryRequirement loadEntryRequirement(
      Connection conn, String regionId) throws SQLException {
    if (regionId == null || regionId.isBlank() || !tableExists(conn, "raid_entry_rule")) {
      return new RaidInstanceService.RaidEntryRequirement(DEFAULT_MIN_LEVEL, DEFAULT_MIN_OVERPOWER);
    }
    String sql = "SELECT min_level, min_overpower FROM raid_entry_rule WHERE region_id=? LIMIT 1";
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setString(1, regionId);
      try (ResultSet rs = ps.executeQuery()) {
        if (rs.next()) {
          return new RaidInstanceService.RaidEntryRequirement(
              Math.max(1, rs.getInt(1)), Math.max(0L, rs.getLong(2)));
        }
      }
    }
    return new RaidInstanceService.RaidEntryRequirement(DEFAULT_MIN_LEVEL, DEFAULT_MIN_OVERPOWER);
  }

  static RaidInstanceService.RaidActionResult validateEntryRequirements(
      Connection conn, int characterId, String regionId, RaidInstanceService.EntryPolicy policy)
      throws SQLException {
    if (policy == null || policy == RaidInstanceService.EntryPolicy.LEGACY) {
      return RaidInstanceService.RaidActionResult.ok(0);
    }
    RaidInstanceService.RaidEntryRequirement req = loadEntryRequirement(conn, regionId);
    boolean requireTables = policy == RaidInstanceService.EntryPolicy.STRICT_REQUIRE_PROFILE;
    RaidInstanceService.RaidActionResult levelCheck =
        checkCharacterLevel(conn, characterId, req.minLevel(), requireTables);
    if (!levelCheck.success()) {
      return levelCheck;
    }
    return checkCharacterOverPower(conn, characterId, req.minOverPower(), requireTables);
  }

  private static RaidInstanceService.RaidActionResult checkCharacterLevel(
      Connection conn, int characterId, int minLevel, boolean requireTable) throws SQLException {
    if (minLevel <= 1) {
      return RaidInstanceService.RaidActionResult.ok(0);
    }
    boolean hasLevelTable = tableExists(conn, "game_character")
        && org.jfzr.economy.TradeModels.columnExists(conn, "game_character", "level");
    if (!hasLevelTable) {
      return requireTable
          ? RaidInstanceService.RaidActionResult.fail(
              0, RaidInstanceService.COND_LEVEL_TOO_LOW,
              "Missing game_character.level for minLevel=" + minLevel)
          : RaidInstanceService.RaidActionResult.ok(0);
    }
    int actual = queryCharacterLevel(conn, characterId);
    if (actual < minLevel) {
      return RaidInstanceService.RaidActionResult.fail(
          0, RaidInstanceService.COND_LEVEL_TOO_LOW,
          "Character level " + actual + " below raid minLevel " + minLevel);
    }
    return RaidInstanceService.RaidActionResult.ok(0);
  }

  private static RaidInstanceService.RaidActionResult checkCharacterOverPower(
      Connection conn, int characterId, long minOverPower, boolean requireTable) throws SQLException {
    if (minOverPower <= 0L) {
      return RaidInstanceService.RaidActionResult.ok(0);
    }
    boolean hasPowerTable = tableExists(conn, "rank_combat_power")
        && org.jfzr.economy.TradeModels.columnExists(conn, "rank_combat_power", "combat_power");
    if (!hasPowerTable) {
      return requireTable
          ? RaidInstanceService.RaidActionResult.fail(
              0, RaidInstanceService.COND_OVERPOWER_TOO_LOW,
              "Missing rank_combat_power.combat_power for minOverPower=" + minOverPower)
          : RaidInstanceService.RaidActionResult.ok(0);
    }
    long actual = queryCharacterOverPower(conn, characterId);
    if (actual < minOverPower) {
      return RaidInstanceService.RaidActionResult.fail(
          0, RaidInstanceService.COND_OVERPOWER_TOO_LOW,
          "Character OverPower " + actual + " below raid minOverPower " + minOverPower);
    }
    return RaidInstanceService.RaidActionResult.ok(0);
  }

  private static int queryCharacterLevel(Connection conn, int characterId) throws SQLException {
    try (PreparedStatement ps = conn.prepareStatement(
        "SELECT level FROM game_character WHERE id=? LIMIT 1")) {
      ps.setInt(1, characterId);
      try (ResultSet rs = ps.executeQuery()) {
        return rs.next() ? rs.getInt(1) : 0;
      }
    }
  }

  private static long queryCharacterOverPower(Connection conn, int characterId) throws SQLException {
    try (PreparedStatement ps = conn.prepareStatement(
        "SELECT combat_power FROM rank_combat_power WHERE character_id=? LIMIT 1")) {
      ps.setInt(1, characterId);
      try (ResultSet rs = ps.executeQuery()) {
        return rs.next() ? rs.getLong(1) : 0L;
      }
    }
  }

  private record MemberReadiness(
      int characterId, boolean ready, boolean inWaitingVillage, boolean delayed) {}

  static RaidInstanceService.RaidActionResult validateStartMembers(
      Connection conn, int raidSerial, int leaderId, String region, String weekKey,
      RaidInstanceService.StartRaidPolicy policy) throws SQLException {
    if (policy == null || policy == RaidInstanceService.StartRaidPolicy.LEGACY) {
      return isLockedOut(conn, leaderId, region, weekKey)
          ? RaidInstanceService.RaidActionResult.fail(
              raidSerial, RaidInstanceService.COND_MEMBER_LOCKED_OUT,
              "Leader already locked out for week " + weekKey)
          : RaidInstanceService.RaidActionResult.ok(raidSerial);
    }
    List<MemberReadiness> members = loadMemberReadiness(conn, raidSerial);
    if (members.isEmpty()) {
      return RaidInstanceService.RaidActionResult.fail(
          raidSerial, RaidInstanceService.COND_INVALID_STATE, "Raid has no members");
    }
    boolean checkNonLeaderReady = members.size() > 1;
    for (MemberReadiness member : members) {
      if (member.delayed()) {
        return RaidInstanceService.RaidActionResult.fail(
            raidSerial, RaidInstanceService.COND_INVALID_STATE,
            "Member " + member.characterId() + " is delayed");
      }
      RaidInstanceService.RaidActionResult entryCheck = validateEntryRequirements(
          conn, member.characterId(), region, RaidInstanceService.EntryPolicy.STRICT);
      if (!entryCheck.success()) {
        return RaidInstanceService.RaidActionResult.fail(
            raidSerial, entryCheck.conditionResult(), entryCheck.message());
      }
      if (isLockedOut(conn, member.characterId(), region, weekKey)) {
        return RaidInstanceService.RaidActionResult.fail(
            raidSerial, RaidInstanceService.COND_MEMBER_LOCKED_OUT,
            "Member " + member.characterId() + " already locked out for week " + weekKey);
      }
      if (!checkNonLeaderReady || member.characterId() == leaderId) {
        continue;
      }
      if (!member.ready()) {
        return RaidInstanceService.RaidActionResult.fail(
            raidSerial, RaidInstanceService.COND_MEMBER_NOT_READY,
            "Member " + member.characterId() + " is not ready");
      }
      if (!member.inWaitingVillage()) {
        return RaidInstanceService.RaidActionResult.fail(
            raidSerial, RaidInstanceService.COND_MEMBER_NOT_IN_WAITING,
            "Member " + member.characterId() + " is not in waiting village");
      }
    }
    return RaidInstanceService.RaidActionResult.ok(raidSerial);
  }

  private static List<MemberReadiness> loadMemberReadiness(Connection conn, int raidSerial)
      throws SQLException {
    List<MemberReadiness> members = new ArrayList<>();
    String sql = "SELECT character_id, is_ready, in_waiting_village, is_delayed FROM raid_member "
        + "WHERE raid_serial=? ORDER BY joined_at ASC, character_id ASC";
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setInt(1, raidSerial);
      try (ResultSet rs = ps.executeQuery()) {
        while (rs.next()) {
          members.add(new MemberReadiness(
              rs.getInt(1), rs.getInt(2) != 0, rs.getInt(3) != 0, rs.getInt(4) != 0));
        }
      }
    }
    return members;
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
    try (Statement stmt = conn.createStatement()) {
      stmt.execute(
          "CREATE TABLE IF NOT EXISTS p9_solo_raid_weekly_lock ("
              + "character_id INTEGER NOT NULL, region_id TEXT NOT NULL, week_key TEXT NOT NULL, "
              + "cleared_at INTEGER NOT NULL, PRIMARY KEY (character_id, region_id, week_key))");
    }
    String soloSql = "INSERT OR IGNORE INTO p9_solo_raid_weekly_lock("
        + "character_id,region_id,week_key,cleared_at) VALUES(?,?,?,?)";
    try (PreparedStatement ps = conn.prepareStatement(soloSql)) {
      ps.setInt(1, characterId);
      ps.setString(2, regionId);
      ps.setString(3, weekKey);
      ps.setLong(4, now / 1000L);
      ps.executeUpdate();
    }
  }
}
