// 【模块职责】提供公会限时技能的幂等过期清理与普通成员安全的 0x5CBC 触发入口。
// 【上游入口与下游输出】供定时清理任务与 0x5CBC 处理器调用；仅更新 guild_skill_state.buff_active 与 updated_at。
// 【线程模型与不变量】严格要求 expiration_time_ms>0 且 expiration_time_ms<=nowMs 才置 0，绝不提前关闭未到期或永久技能。
// 【安全修改指南（供人类与轻量 AI 阅读）】调整 SQL 条件或权限校验后运行 L005GuildSkillBonusAndExpiryTest 与 GuildSkillAndRenameRegression。
package org.jfzr.expansion.l005;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import org.jfzr.data.dao.GuildDao;

/**
 * Idempotent expiry sweeper for timed guild skills in {@code guild_skill_state}.
 * Safe to invoke from periodic timers as well as any member of the guild via {@code 0x5CBC}.
 */
public final class L005GuildSkillExpirySweeper {
  private static final String SWEEP_GUILD_SQL =
      "UPDATE guild_skill_state SET buff_active=0, updated_at=? "
          + "WHERE guild_id=? AND buff_active=1 AND expiration_time_ms>0 AND expiration_time_ms<=?";
  private static final String SWEEP_GUILD_SKILL_SQL =
      "UPDATE guild_skill_state SET buff_active=0, updated_at=? "
          + "WHERE guild_id=? AND skill_id=? AND buff_active=1 "
          + "AND expiration_time_ms>0 AND expiration_time_ms<=?";
  private static final String SWEEP_ALL_SQL =
      "UPDATE guild_skill_state SET buff_active=0, updated_at=? "
          + "WHERE buff_active=1 AND expiration_time_ms>0 AND expiration_time_ms<=?";
  private static final String MAX_ACTIVE_EXP_SQL =
      "SELECT COALESCE(MAX(expiration_time_ms),0) FROM guild_skill_state "
          + "WHERE guild_id=? AND level>0 AND buff_active=1 AND expiration_time_ms>?";

  private L005GuildSkillExpirySweeper() {}

  /**
   * Idempotently marks expired timed skills of {@code guildId} inactive ({@code buff_active=0}).
   *
   * @return number of rows transitioned from {@code buff_active=1} to {@code 0}
   */
  public static int sweepExpiredSkills(Connection conn, long guildId, long nowMs)
      throws SQLException {
    if (conn == null || guildId <= 0L || !GuildDao.hasTable(conn, "guild_skill_state")) {
      return 0;
    }
    try (PreparedStatement ps = conn.prepareStatement(SWEEP_GUILD_SQL)) {
      ps.setLong(1, nowMs);
      ps.setLong(2, guildId);
      ps.setLong(3, nowMs);
      return ps.executeUpdate();
    }
  }

  /**
   * Idempotently marks expired timed skill(s) of {@code guildId} inactive; if {@code skillId} is
   * blank, sweeps all expired skills of that guild.
   */
  public static int sweepExpiredSkills(Connection conn, long guildId, String skillId, long nowMs)
      throws SQLException {
    if (skillId == null || skillId.isBlank()) {
      return sweepExpiredSkills(conn, guildId, nowMs);
    }
    if (conn == null || guildId <= 0L || !GuildDao.hasTable(conn, "guild_skill_state")) {
      return 0;
    }
    try (PreparedStatement ps = conn.prepareStatement(SWEEP_GUILD_SKILL_SQL)) {
      ps.setLong(1, nowMs);
      ps.setLong(2, guildId);
      ps.setString(3, skillId);
      ps.setLong(4, nowMs);
      return ps.executeUpdate();
    }
  }

  /**
   * Sweeps all expired timed skills across all guilds; intended for periodic background timers.
   */
  public static int sweepAllExpiredSkills(Connection conn, long nowMs) throws SQLException {
    if (conn == null || !GuildDao.hasTable(conn, "guild_skill_state")) {
      return 0;
    }
    try (PreparedStatement ps = conn.prepareStatement(SWEEP_ALL_SQL)) {
      ps.setLong(1, nowMs);
      ps.setLong(2, nowMs);
      return ps.executeUpdate();
    }
  }

  /**
   * Member-safe {@code 0x5CBC} expiry trigger: allows any non-novice member of the guild
   * (including NORMAL members) to sweep strictly expired skills without affecting unexpired buffs.
   */
  public static GuildDao.SkillLifecycleResult expireGuildSkillsForMember(
      Connection conn, long characterId, String requestedGuildId, String skillId, long nowMs)
      throws SQLException {
    if (conn == null || characterId <= 0L || !isAliveCharacter(conn, characterId)) {
      return new GuildDao.SkillLifecycleResult(1, "", "", 0L);
    }
    GuildDao.ActorGuild actor = GuildDao.loadActorGuild(conn, characterId);
    if (actor == null || actor.novice()) {
      return new GuildDao.SkillLifecycleResult(1, "", "", 0L);
    }
    if (requestedGuildId != null
        && !requestedGuildId.isBlank()
        && !actor.id().equals(requestedGuildId)) {
      return new GuildDao.SkillLifecycleResult(1, actor.id(), actor.playerName(), 0L);
    }
    String targetSkill = resolveTargetSkill(actor.id(), requestedGuildId, skillId);
    sweepExpiredSkills(conn, actor.oid(), targetSkill, nowMs);
    long maxExp = maxActiveExpiration(conn, actor.oid(), nowMs);
    return new GuildDao.SkillLifecycleResult(0, actor.id(), actor.playerName(), maxExp);
  }

  private static boolean isAliveCharacter(Connection conn, long characterId) throws SQLException {
    if (!GuildDao.hasTable(conn, "game_character")) {
      return false;
    }
    String sql =
        "SELECT 1 FROM game_character ch WHERE ch.id=? AND "
            + L005GuildAuthorityGuard.aliveCharacterPredicate(conn, "ch")
            + " LIMIT 1";
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setLong(1, characterId);
      try (ResultSet rs = ps.executeQuery()) {
        return rs.next();
      }
    }
  }

  private static String resolveTargetSkill(
      String guildId, String requestedGuildId, String skillId) {
    if ((requestedGuildId == null || requestedGuildId.isBlank()) && guildId.equals(skillId)) {
      return "";
    }
    return skillId == null ? "" : skillId;
  }

  private static long maxActiveExpiration(Connection conn, long guildId, long nowMs)
      throws SQLException {
    if (!GuildDao.hasTable(conn, "guild_skill_state")) {
      return 0L;
    }
    try (PreparedStatement ps = conn.prepareStatement(MAX_ACTIVE_EXP_SQL)) {
      ps.setLong(1, guildId);
      ps.setLong(2, nowMs);
      try (ResultSet rs = ps.executeQuery()) {
        return rs.next() ? rs.getLong(1) : 0L;
      }
    }
  }
}
