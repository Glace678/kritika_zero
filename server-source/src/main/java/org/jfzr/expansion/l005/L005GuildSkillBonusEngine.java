// 【模块职责】基于 guild_skill_state 计算角色当前生效的公会技能属性加成，消除与 skillSnapshot 的数据源脑裂。
// 【上游入口与下游输出】供 PlayerStatusCalculator 与测试读取；只读查询 guild_member/guild_skill_state/Skill/IncreaseStatus。
// 【线程模型与不变量】无状态纯只读查询；仅累加 level>0、buff_active=1 且未过期（expiration_time_ms>nowMs）的技能。
// 【安全修改指南（供人类与轻量 AI 阅读）】修改过滤口径或 SQL 后运行 L005GuildSkillBonusAndExpiryTest 与 GuildSkillAndRenameRegression。
package org.jfzr.expansion.l005;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import org.jfzr.data.Database;
import org.jfzr.data.dao.GuildDao;

/**
 * Computes active guild skill status bonuses directly from {@code guild_skill_state},
 * aligned with {@code SoloGuildProgress.skillSnapshot} expiration filtering.
 */
public final class L005GuildSkillBonusEngine {
  private static final String SKILL_BONUS_SQL =
      "SELECT t.SkillLevelRange, v.Id, v.IncreaseType, v.Value "
          + "FROM Skill k "
          + "JOIN IncreaseStatusInfo t "
          + "  ON t._parent_table='Skill' AND t._parent_row_id=CAST(k.row_id AS TEXT) "
          + "JOIN IncreaseStatus v "
          + "  ON v._parent_table='IncreaseStatusInfo' AND v._parent_row_id=CAST(t.row_id AS TEXT) "
          + "WHERE k.src_file='Skill/Guild.xml' AND k.Id=?";

  private L005GuildSkillBonusEngine() {}

  /**
   * Computes aggregated active guild skill bonuses for character {@code cid} at {@code nowMs}.
   *
   * <p>Only rows in {@code guild_skill_state} satisfying {@code level > 0 && buff_active == 1 &&
   * expiration_time_ms > nowMs} are included, matching {@code SoloGuildProgress.buildSkillSnapshot}.
   */
  public static Map<String, Double> computeActiveBonuses(Database db, long cid, long nowMs) {
    if (db == null || cid <= 0L) {
      return Map.of();
    }
    try (Connection conn = db.open()) {
      return computeActiveBonuses(conn, cid, nowMs);
    } catch (SQLException ex) {
      throw new IllegalStateException("Failed to compute L005 guild skill bonuses", ex);
    }
  }

  /**
   * Connection-scoped overload for callers already holding a read connection.
   */
  public static Map<String, Double> computeActiveBonuses(Connection conn, long cid, long nowMs)
      throws SQLException {
    if (conn == null || cid <= 0L || !hasRequiredTables(conn)) {
      return Map.of();
    }
    long guildId = resolveEligibleGuildId(conn, cid);
    if (guildId <= 0L) {
      return Map.of();
    }
    List<GuildDao.SkillStateRow> states = GuildDao.readSkillStates(conn, guildId);
    if (states == null || states.isEmpty()) {
      return Map.of();
    }
    return aggregateActiveSkillBonuses(conn, states, nowMs);
  }

  private static boolean hasRequiredTables(Connection conn) throws SQLException {
    return GuildDao.hasTable(conn, "guild_member")
        && GuildDao.hasTable(conn, "guild_skill_state")
        && GuildDao.hasTable(conn, "Skill")
        && GuildDao.hasTable(conn, "IncreaseStatusInfo")
        && GuildDao.hasTable(conn, "IncreaseStatus");
  }

  private static long resolveEligibleGuildId(Connection conn, long cid) throws SQLException {
    if (!GuildDao.hasTable(conn, "game_guild") || !GuildDao.hasTable(conn, "game_character")) {
      return 0L;
    }
    String sql =
        "SELECT m.guild_id FROM guild_member m "
            + "JOIN game_guild g ON g.id=m.guild_id "
            + "JOIN game_character ch ON ch.id=m.character_id "
            + "WHERE m.character_id=? AND g.novice=0 AND "
            + L005GuildAuthorityGuard.aliveCharacterPredicate(conn, "ch")
            + " LIMIT 1";
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setLong(1, cid);
      try (ResultSet rs = ps.executeQuery()) {
        return rs.next() ? rs.getLong(1) : 0L;
      }
    }
  }

  private static Map<String, Double> aggregateActiveSkillBonuses(
      Connection conn, List<GuildDao.SkillStateRow> states, long nowMs) throws SQLException {
    Map<String, Double> totals = new TreeMap<>();
    try (PreparedStatement ps = conn.prepareStatement(SKILL_BONUS_SQL)) {
      for (GuildDao.SkillStateRow row : states) {
        if (!isActiveSkill(row, nowMs)) {
          continue;
        }
        accumulateSkillRow(ps, row, totals);
      }
    }
    return totals.isEmpty() ? Map.of() : Map.copyOf(totals);
  }

  static boolean isActiveSkill(GuildDao.SkillStateRow row, long nowMs) {
    return row != null && row.level() > 0 && row.buffActive() && row.expirationTimeMs() > nowMs;
  }

  private static void accumulateSkillRow(
      PreparedStatement ps, GuildDao.SkillStateRow skill, Map<String, Double> totals)
      throws SQLException {
    ps.setString(1, skill.skillId());
    try (ResultSet rs = ps.executeQuery()) {
      while (rs.next()) {
        mergeBonusRow(rs, skill.level(), totals);
      }
    }
  }

  private static void mergeBonusRow(ResultSet rs, int level, Map<String, Double> totals)
      throws SQLException {
    if (!"ADD".equals(rs.getString(3))) {
      return;
    }
    if (!matchesLevelRange(rs.getString(1), level)) {
      return;
    }
    String statId = rs.getString(2);
    double value = rs.getDouble(4);
    if (statId == null || statId.isBlank() || !Double.isFinite(value) || value == 0.0) {
      return;
    }
    totals.merge(statId, value, Double::sum);
  }

  private static boolean matchesLevelRange(String rangeSpec, int level) {
    if (rangeSpec == null || rangeSpec.isBlank()) {
      return false;
    }
    String cleaned = rangeSpec.replace("(", "").replace(")", "");
    String[] bounds = cleaned.split(",");
    if (bounds.length != 2) {
      return false;
    }
    try {
      int minLv = Integer.parseInt(bounds[0].trim());
      int maxLv = Integer.parseInt(bounds[1].trim());
      return level >= minLv && level <= maxLv;
    } catch (NumberFormatException ex) {
      return false;
    }
  }
}
