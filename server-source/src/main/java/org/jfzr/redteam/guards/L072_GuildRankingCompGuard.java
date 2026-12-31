// 【模块职责】提供 L072 公会榜历史归属仲裁、公会竞赛开局边界校验与公会技能续期防溢出/门控静态守卫。
// 【上游入口与下游输出】供 RankingPersistenceService、GuildCompetitionStore/Service 与 SoloGuildProgress 次日单行接入，无持久化副作用。
// 【线程模型与不变量】无状态纯静态方法，线程安全；历史归属优先于当前成员表，竞赛开局默认失败关闭，技能续期严格封顶且不回绕。
// 【安全修改指南（供人类与轻量 AI 阅读）】调整表达式或校验边界后执行 python3 server-source/build.py 与 GuildWarBankFuzzTest。
package org.jfzr.redteam.guards;

import java.util.Set;

public final class L072_GuildRankingCompGuard {
  public static final int DEFAULT_MAX_STAGE_ATTEMPTS = 3;
  public static final int DEFAULT_MIN_ROUND = 1;
  public static final int DEFAULT_MAX_ROUND = 16;
  public static final int MAX_STAGE_ID_LENGTH = 128;
  public static final long DEFAULT_MAX_SKILL_HORIZON_MS = 30L * 24L * 60L * 60L * 1000L;

  private static final String WB_HISTORICAL_WITH_FALLBACK =
      "(CASE WHEN d.guild_id > 0 THEN d.guild_id ELSE COALESCE(gm.guild_id, 0) END)";
  private static final String WB_HISTORICAL_ONLY =
      "(CASE WHEN d.guild_id > 0 THEN d.guild_id ELSE 0 END)";
  private static final String COMP_HISTORICAL_WITH_FALLBACK =
      "(CASE WHEN c.guild_id > 0 THEN c.guild_id ELSE COALESCE(gm.guild_id, 0) END)";
  private static final String COMP_LEGACY_MEMBER_FALLBACK = "gm.guild_id";

  private L072_GuildRankingCompGuard() {}

  /**
   * Resolves the guild attribution SQL expression for World Boss guild rankings.
   * Prefers historical {@code d.guild_id} (> 0) recorded at damage time so guild transfers
   * cannot migrate past damage, falling back to {@code gm.guild_id} only for legacy rows (<= 0).
   */
  public static String resolveHistoricalWbGuildExpr(boolean hasMembers) {
    if (hasMembers) {
      return WB_HISTORICAL_WITH_FALLBACK;
    }
    return WB_HISTORICAL_ONLY;
  }

  /**
   * Resolves the guild grouping SQL expression for guild competition and war-point queries.
   * Uses historical {@code c.guild_id} (> 0) when the column exists, falling back to
   * {@code gm.guild_id} on legacy schemas without {@code p12_guild_competition.guild_id}.
   */
  public static String resolveCompGuildGroupExpr(boolean hasGuildIdColumn) {
    if (hasGuildIdColumn) {
      return COMP_HISTORICAL_WITH_FALLBACK;
    }
    return COMP_LEGACY_MEMBER_FALLBACK;
  }

  /**
   * Fail-closed guard for guild competition stage start requests.
   * Enforces attempt count limit, round bounds, and strict stage whitelist membership.
   */
  public static boolean validateCompetitionAttempt(
      int existingAttempts,
      int maxAttempts,
      int roundNo,
      int minRound,
      int maxRound,
      String stageId,
      Set<String> allowedStages) {
    if (maxAttempts <= 0 || existingAttempts < 0 || existingAttempts >= maxAttempts) {
      return false;
    }
    if (minRound <= 0 || maxRound < minRound || roundNo < minRound || roundNo > maxRound) {
      return false;
    }
    if (!isValidStageId(stageId)) {
      return false;
    }
    if (allowedStages == null || allowedStages.isEmpty()) {
      return false;
    }
    return allowedStages.contains(stageId);
  }

  /**
   * Convenience overload using default competition limits ({@link #DEFAULT_MAX_STAGE_ATTEMPTS},
   * {@link #DEFAULT_MIN_ROUND}..{@link #DEFAULT_MAX_ROUND}).
   */
  public static boolean validateCompetitionAttempt(
      int existingAttempts, int roundNo, String stageId, Set<String> allowedStages) {
    return validateCompetitionAttempt(
        existingAttempts,
        DEFAULT_MAX_STAGE_ATTEMPTS,
        roundNo,
        DEFAULT_MIN_ROUND,
        DEFAULT_MAX_ROUND,
        stageId,
        allowedStages);
  }

  /**
   * Computes a bounded, overflow-safe skill expiration timestamp.
   * Validates {@code nowMs >= 0}, {@code extendMs > 0}, and {@code maxHorizonMs > 0},
   * prevents {@code long} wraparound via saturating addition, and caps at {@code nowMs + maxHorizonMs}.
   */
  public static long computeBoundedSkillExtension(
      long nowMs, long currentExpirationMs, long extendMs, long maxHorizonMs) {
    if (nowMs < 0L) {
      throw new IllegalArgumentException("nowMs must be non-negative: " + nowMs);
    }
    if (extendMs <= 0L) {
      throw new IllegalArgumentException("extendMs must be positive: " + extendMs);
    }
    if (maxHorizonMs <= 0L) {
      throw new IllegalArgumentException("maxHorizonMs must be positive: " + maxHorizonMs);
    }
    long horizonCap = saturatingAdd(nowMs, maxHorizonMs);
    long baseExpiration = Math.max(nowMs, currentExpirationMs);
    long extended = saturatingAdd(baseExpiration, extendMs);
    return Math.min(extended, horizonCap);
  }

  /**
   * Gates guild skill extension or reset operations by available resource cost and cooldown window.
   */
  public static boolean canAffordSkillOperation(
      long availableResource, long requiredCost, long nowMs, long lastOpMs, long cooldownMs) {
    if (availableResource < 0L || requiredCost < 0L || nowMs < 0L || lastOpMs < 0L || cooldownMs < 0L) {
      return false;
    }
    if (availableResource < requiredCost) {
      return false;
    }
    if (lastOpMs == 0L) {
      return true;
    }
    if (lastOpMs > nowMs) {
      return false;
    }
    return (nowMs - lastOpMs) >= cooldownMs;
  }

  private static boolean isValidStageId(String stageId) {
    if (stageId == null || stageId.isBlank() || stageId.length() > MAX_STAGE_ID_LENGTH) {
      return false;
    }
    return stageId.equals(stageId.trim());
  }

  private static long saturatingAdd(long a, long b) {
    if (a > Long.MAX_VALUE - b) {
      return Long.MAX_VALUE;
    }
    return Math.addExact(a, b);
  }
}
