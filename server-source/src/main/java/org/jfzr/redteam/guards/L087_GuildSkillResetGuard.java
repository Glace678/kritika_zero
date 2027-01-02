// 【模块职责】封装公会技能重置前置已学技能校验与条件更新防线胶囊，杜绝并发重复扣金与空洗扣费。
// 【上游入口与下游输出】供 SoloGuildProgress.resetGuildSkills 在调用方写事务内复用 Connection 单行委派调用，返回 GuildDao.SkillLifecycleResult。
// 【线程模型与不变量】无状态纯静态工具；在事务内先判存在(level>0 OR sp_cost>0)、再扣金、后条件更新并核验影响行数>0，空洗恒返回Result=2且不扣金，余额不足返回Result=5且不改技能表。
// 【安全修改指南（供人类与轻量 AI 阅读）】调整重置校验或扣款顺序后，编译服务端并独立运行 L087_GuildSkillResetRaceTest 回归验证。
package org.jfzr.redteam.guards;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.Objects;
import org.jfzr.data.dao.GuildDao;

/**
 * Pre-check and conditional-update guard capsule for guild skill reset ({@code 0x78E9}).
 *
 * <p>Callers must invoke {@link #resetGuildSkills(Connection, long, String, long)} inside an active
 * write transaction (e.g. {@code P12WaveStateDao.runAtomic(true, conn -> ...)}). The guard mirrors
 * {@code SoloGuildProgress.extendSkillExpiration} by verifying that at least one resettable row
 * ({@code level > 0 OR sp_cost > 0}) exists in {@code guild_skill_state} before debiting gold, then
 * debits gold before mutating {@code guild_skill_state} so insufficient-gold rejections never alter
 * learned skills, and finally executes a conditional {@code UPDATE ... WHERE guild_id=? AND
 * (level>0 OR sp_cost>0)} checking {@code executeUpdate() > 0}.
 */
public final class L087_GuildSkillResetGuard {
  public static final int RESULT_OK = 0;
  public static final int RESULT_UNAUTHORIZED = 1;
  public static final int RESULT_NO_LEARNED_SKILLS = 2;
  public static final int RESULT_INSUFFICIENT_GOLD = 5;

  private static final String SQL_HAS_RESETTABLE_SKILL =
      "SELECT 1 FROM guild_skill_state WHERE guild_id=? AND (level>0 OR sp_cost>0) LIMIT 1";
  private static final String SQL_RESET_LEARNED_SKILLS =
      "UPDATE guild_skill_state SET level=0, sp_cost=0, expiration_time_ms=0, "
          + "buff_active=0, updated_at=? WHERE guild_id=? AND (level>0 OR sp_cost>0)";
  private static final String SQL_REFUND_GOLD =
      "UPDATE game_character SET gold=gold+? WHERE id=?";

  private L087_GuildSkillResetGuard() {}

  /**
   * Checks whether {@code guild_skill_state} exists and contains at least one skill row for {@code
   * guildOid} with {@code level > 0 OR sp_cost > 0}.
   */
  public static boolean hasResettableSkills(Connection conn, long guildOid) throws SQLException {
    Objects.requireNonNull(conn, "conn");
    if (guildOid <= 0L || !GuildDao.hasTable(conn, "guild_skill_state")) {
      return false;
    }
    try (PreparedStatement ps = conn.prepareStatement(SQL_HAS_RESETTABLE_SKILL)) {
      ps.setLong(1, guildOid);
      try (ResultSet rs = ps.executeQuery()) {
        return rs.next();
      }
    }
  }

  /**
   * Executes guild skill reset with pre-check, atomic gold debit, and conditional state update.
   *
   * <p>Matches {@code SoloGuildProgress.resetGuildSkills} signature for 1-line next-day wiring.
   */
  public static GuildDao.SkillLifecycleResult resetGuildSkills(
      Connection conn, long characterId, String requestedGuildId, long nowMs) throws SQLException {
    Objects.requireNonNull(conn, "conn");
    GuildDao.ActorGuild actor = GuildDao.loadOfficerGuild(conn, characterId, requestedGuildId);
    if (actor == null) {
      return new GuildDao.SkillLifecycleResult(RESULT_UNAUTHORIZED, "", "", 0L);
    }
    if (!hasResettableSkills(conn, actor.oid())) {
      return new GuildDao.SkillLifecycleResult(
          RESULT_NO_LEARNED_SKILLS, actor.id(), actor.playerName(), 0L);
    }
    long resetCost = GuildDao.skillResetGoldCost(conn);
    if (resetCost > 0L && !GuildDao.debitCharacterGold(conn, characterId, resetCost)) {
      return new GuildDao.SkillLifecycleResult(
          RESULT_INSUFFICIENT_GOLD, actor.id(), actor.playerName(), 0L);
    }
    int updated = executeConditionalReset(conn, actor.oid(), nowMs);
    if (updated <= 0) {
      if (resetCost > 0L) {
        refundCharacterGold(conn, characterId, resetCost);
      }
      return new GuildDao.SkillLifecycleResult(
          RESULT_NO_LEARNED_SKILLS, actor.id(), actor.playerName(), 0L);
    }
    return new GuildDao.SkillLifecycleResult(RESULT_OK, actor.id(), actor.playerName(), 0L);
  }

  private static int executeConditionalReset(Connection conn, long guildOid, long nowMs)
      throws SQLException {
    try (PreparedStatement ps = conn.prepareStatement(SQL_RESET_LEARNED_SKILLS)) {
      ps.setLong(1, nowMs);
      ps.setLong(2, guildOid);
      return ps.executeUpdate();
    }
  }

  private static void refundCharacterGold(Connection conn, long characterId, long amount)
      throws SQLException {
    try (PreparedStatement ps = conn.prepareStatement(SQL_REFUND_GOLD)) {
      ps.setLong(1, amount);
      ps.setLong(2, characterId);
      ps.executeUpdate();
    }
  }
}
