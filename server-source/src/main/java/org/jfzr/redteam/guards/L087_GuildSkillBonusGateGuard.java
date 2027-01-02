// 【模块职责】提供公会技能属性加成的正式公会与严格过期口径防线胶囊，阻断新手公会、已解散孤儿公会与 expiration_time_ms=0 永久生效旁路。
// 【上游入口与下游输出】供 SoloGuildProgress.bonuses 次日接线及 L087 回归测试调用；仅只读查询既有 SQLite 表，零修改表结构。
// 【线程模型与不变量】无状态纯静态工具类；仅当角色归属 game_guild(novice=0) 且技能行满足 level>0 && buffActive && expirationTimeMs>nowMs 时汇总 ADD 加成。
// 【安全修改指南（供人类与轻量 AI 阅读）】修改过滤条件或属性聚合后必须运行 L087_GuildSkillBonusGateTest 与 GuildSkillBonusCostSyncRegression。
package org.jfzr.redteam.guards;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import org.jfzr.data.Database;
import org.jfzr.data.dao.GuildDao;

public final class L087_GuildSkillBonusGateGuard {
  private static final String FORMAL_GUILD_SQL =
      "SELECT m.guild_id FROM guild_member m"
          + " INNER JOIN game_guild g ON g.id = m.guild_id"
          + " WHERE m.character_id = ? AND g.novice = 0 LIMIT 1";

  private static final String GUILD_SKILL_BONUS_SQL =
      "SELECT t.SkillLevelRange, v.Id, v.IncreaseType, v.Value FROM Skill k"
          + " JOIN IncreaseStatusInfo t ON t._parent_table = 'Skill'"
          + " AND t._parent_row_id = CAST(k.row_id AS TEXT)"
          + " JOIN IncreaseStatus v ON v._parent_table = 'IncreaseStatusInfo'"
          + " AND v._parent_row_id = CAST(t.row_id AS TEXT)"
          + " WHERE k.src_file = 'Skill/Guild.xml' AND k.Id = ?";

  private L087_GuildSkillBonusGateGuard() {}

  public static long findFormalGuildId(Connection connection, long characterId)
      throws SQLException {
    if (connection == null || characterId <= 0L) {
      return 0L;
    }
    if (!GuildDao.hasTable(connection, "guild_member")
        || !GuildDao.hasTable(connection, "game_guild")) {
      return 0L;
    }
    try (PreparedStatement ps = connection.prepareStatement(FORMAL_GUILD_SQL)) {
      ps.setLong(1, characterId);
      try (ResultSet rs = ps.executeQuery()) {
        return rs.next() ? rs.getLong(1) : 0L;
      }
    }
  }

  public static boolean isSkillRowActive(GuildDao.SkillStateRow row, long nowMs) {
    if (row == null) {
      return false;
    }
    return row.level() > 0
        && row.buffActive()
        && row.expirationTimeMs() > 0L
        && row.expirationTimeMs() > nowMs;
  }

  public static Map<String, Double> activeSkillBonuses(
      Connection connection, List<GuildDao.SkillStateRow> rows, long nowMs)
      throws SQLException {
    if (connection == null || rows == null || rows.isEmpty()) {
      return Map.of();
    }
    List<GuildDao.SkillStateRow> active = filterActiveRows(rows, nowMs);
    if (active.isEmpty() || !hasBonusTables(connection)) {
      return Map.of();
    }
    Map<String, Double> result = new TreeMap<>();
    try (PreparedStatement ps = connection.prepareStatement(GUILD_SKILL_BONUS_SQL)) {
      for (GuildDao.SkillStateRow row : active) {
        appendSkillBonuses(ps, row.skillId(), row.level(), result);
      }
    }
    return Map.copyOf(result);
  }

  public static Map<String, Double> computeBonuses(Database database, long characterId) {
    return computeBonuses(database, characterId, System.currentTimeMillis());
  }

  public static Map<String, Double> computeBonuses(
      Database database, long characterId, long nowMs) {
    if (database == null || characterId <= 0L) {
      return Map.of();
    }
    try (Connection connection = database.open()) {
      return computeBonuses(connection, characterId, nowMs);
    } catch (SQLException failure) {
      throw new IllegalStateException("Guild skill bonus gate query failed", failure);
    }
  }

  public static Map<String, Double> computeBonuses(
      Connection connection, long characterId, long nowMs) throws SQLException {
    long formalGuildId = findFormalGuildId(connection, characterId);
    if (formalGuildId <= 0L) {
      return Map.of();
    }
    List<GuildDao.SkillStateRow> rows = GuildDao.readSkillStates(connection, formalGuildId);
    if (rows == null || rows.isEmpty()) {
      return Map.of();
    }
    return activeSkillBonuses(connection, rows, nowMs);
  }

  private static List<GuildDao.SkillStateRow> filterActiveRows(
      List<GuildDao.SkillStateRow> rows, long nowMs) {
    List<GuildDao.SkillStateRow> active = new ArrayList<>();
    for (GuildDao.SkillStateRow row : rows) {
      if (isSkillRowActive(row, nowMs)) {
        active.add(row);
      }
    }
    return active;
  }

  private static boolean hasBonusTables(Connection connection) throws SQLException {
    return GuildDao.hasTable(connection, "Skill")
        && GuildDao.hasTable(connection, "IncreaseStatusInfo")
        && GuildDao.hasTable(connection, "IncreaseStatus");
  }

  private static void appendSkillBonuses(
      PreparedStatement findSkill, String skillId, int level, Map<String, Double> result)
      throws SQLException {
    findSkill.setString(1, skillId);
    try (ResultSet rs = findSkill.executeQuery()) {
      while (rs.next()) {
        mergeGuildBonus(rs, level, result);
      }
    }
  }

  private static void mergeGuildBonus(ResultSet row, int level, Map<String, Double> result)
      throws SQLException {
    if (!"ADD".equals(row.getString(3)) || !matchesSkillLevelRange(row.getString(1), level)) {
      return;
    }
    String statId = row.getString(2);
    if (statId != null && !statId.isBlank()) {
      result.merge(statId, row.getDouble(4), Double::sum);
    }
  }

  private static boolean matchesSkillLevelRange(String range, int level) {
    if (range == null || range.isBlank()) {
      return false;
    }
    String[] bounds = range.replace("(", "").replace(")", "").split(",");
    if (bounds.length != 2) {
      return false;
    }
    Integer min = parseIntStrict(bounds[0].trim());
    Integer max = parseIntStrict(bounds[1].trim());
    return min != null && max != null && level >= min && level <= max;
  }

  private static Integer parseIntStrict(String text) {
    if (text.isEmpty() || text.length() > 11 || !text.matches("-?\\d+")) {
      return null;
    }
    long parsed = Long.parseLong(text);
    if (parsed < Integer.MIN_VALUE || parsed > Integer.MAX_VALUE) {
      return null;
    }
    return (int) parsed;
  }
}
