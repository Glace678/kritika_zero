// 【模块职责】封装公会技能续期 3 周期上限、饱和算术与 Apple 微秒时间戳安全夹紧零冲突防线胶囊。
// 【上游入口与下游输出】供 SoloGuildProgress（extendSkillExpiration/toAppleMicros/learnSkill/get）对接，严格复用调用方 Connection。
// 【线程模型与不变量】无状态纯静态工具；保证续期永不超过 MAX_EXTEND_PERIODS、不发生整型/长整型溢出、极端时间戳不抛 ArithmeticException。
// 【安全修改指南（供人类与轻量 AI 阅读）】修改上限周期、时间戳夹紧或批量续期逻辑后运行 L087_GuildSkillExtendCapRaceTest。
package org.jfzr.redteam.guards;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.SQLException;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import org.jfzr.data.dao.GuildDao;
import org.jfzr.protocol.LoginProtocolCodec;

/**
 * Zero-conflict hardening capsule for guild skill expiration caps, saturating arithmetic, and
 * safe Apple microsecond timestamp clamping (recovering L146 invariants lost in merge {@code 7a780b709}).
 */
public final class L087_GuildSkillExtendCapGuard {
  /** Maximum number of duration periods that guild skill expiration may stack ahead of {@code nowMs}. */
  public static final int MAX_EXTEND_PERIODS = 3;

  /** Upper bound epoch milliseconds (9999-12-31T23:59:59.999Z) safe for Apple microsecond encoding. */
  public static final long MAX_SAFE_APPLE_EPOCH_MS = 253_402_300_799_999L;

  /** Maximum allowed single extension cycle duration (365 days in milliseconds). */
  public static final long MAX_SKILL_DURATION_MS = 365L * 24L * 60L * 60L * 1000L;

  /** Non-zero lifecycle result returned when all target skills are already at or above the cap. */
  public static final int RESULT_EXTEND_CAP_REACHED = 5;

  private static final String SQL_UPSERT_SKILL_STATE =
      "INSERT INTO guild_skill_state("
          + "guild_id,skill_id,level,sp_cost,expiration_time_ms,buff_active,updated_at) "
          + "VALUES(?,?,?,?,?,?,?) ON CONFLICT(guild_id,skill_id) DO UPDATE SET "
          + "level=excluded.level, sp_cost=excluded.sp_cost, "
          + "expiration_time_ms=excluded.expiration_time_ms, buff_active=excluded.buff_active, "
          + "updated_at=excluded.updated_at";

  private L087_GuildSkillExtendCapGuard() {}

  /** Single-row extend evaluation result. */
  public record ExtendDecision(boolean updated, long nextExpirationMs) {}

  /** Planned DB update entry for one eligible guild skill row. */
  public record SkillExtendItem(String skillId, int level, int spCost, long nextExpirationMs) {}

  /** Aggregated batch extend plan containing only rows that actually advance toward the cap. */
  public record BatchExtendPlan(
      boolean anyUpdated, int resultCode, long maxEffectiveExpirationMs, List<SkillExtendItem> updates) {}

  /** Clamps epoch milliseconds into {@code [0, MAX_SAFE_APPLE_EPOCH_MS]}. */
  public static long clampSafeEpochMs(long epochMs) {
    if (epochMs <= 0L) {
      return 0L;
    }
    return Math.min(epochMs, MAX_SAFE_APPLE_EPOCH_MS);
  }

  /** Clamps a single skill extension cycle duration into {@code [0, MAX_SKILL_DURATION_MS]}. */
  public static long clampExtendDurationMs(long rawDurationMs) {
    if (rawDurationMs <= 0L) {
      return 0L;
    }
    return Math.min(rawDurationMs, MAX_SKILL_DURATION_MS);
  }

  /** Saturating 64-bit signed addition without throwing {@link ArithmeticException}. */
  public static long saturatingAdd(long a, long b) {
    if (a > 0L && b > Long.MAX_VALUE - a) {
      return Long.MAX_VALUE;
    }
    if (a < 0L && b < Long.MIN_VALUE - a) {
      return Long.MIN_VALUE;
    }
    return a + b;
  }

  /** Saturating non-negative 64-bit multiplication without throwing {@link ArithmeticException}. */
  public static long saturatingMultiply(long a, long b) {
    if (a <= 0L || b <= 0L) {
      return 0L;
    }
    if (a > Long.MAX_VALUE / b) {
      return Long.MAX_VALUE;
    }
    return a * b;
  }

  /** Clamps a 64-bit value into {@code [0, Integer.MAX_VALUE]}. */
  public static int clampPositiveInt(long value) {
    if (value <= 0L) {
      return 0;
    }
    return value >= Integer.MAX_VALUE ? Integer.MAX_VALUE : (int) value;
  }

  /** Saturating non-negative 32-bit addition. */
  public static int saturatingAddInt(int a, int b) {
    return clampPositiveInt((long) a + (long) b);
  }

  /** Saturating non-negative 32-bit multiplication. */
  public static int saturatingMultiplyInt(int a, int b) {
    if (a <= 0 || b <= 0) {
      return 0;
    }
    return clampPositiveInt((long) a * (long) b);
  }

  /**
   * Safely converts epoch milliseconds to Apple epoch microseconds, clamping extreme values to
   * {@link #MAX_SAFE_APPLE_EPOCH_MS} so {@code ChronoUnit.MICROS.between} never overflows.
   */
  public static long toAppleMicros(long epochMs) {
    if (epochMs <= 0L) {
      return 0L;
    }
    long safeEpochMs = clampSafeEpochMs(epochMs);
    LocalDateTime utc = LocalDateTime.ofInstant(Instant.ofEpochMilli(safeEpochMs), ZoneOffset.UTC);
    return LoginProtocolCodec.appleMicroseconds(utc);
  }

  /** Computes the maximum allowed expiration timestamp ({@code nowMs + MAX_EXTEND_PERIODS * extendMs}), clamped. */
  public static long maxExtendExpirationMs(long nowMs, long rawExtendMs) {
    long safeNow = clampSafeEpochMs(nowMs);
    long durationMs = clampExtendDurationMs(rawExtendMs);
    if (safeNow <= 0L || durationMs <= 0L) {
      return 0L;
    }
    long horizonMs = saturatingMultiply(durationMs, MAX_EXTEND_PERIODS);
    return clampSafeEpochMs(saturatingAdd(safeNow, horizonMs));
  }

  /** Computes a safe, overflow-free expiration timestamp for {@code SoloGuildProgress.learnSkill}. */
  public static long computeSafeLearnExpirationMs(
      long currentExpirationMs, long nowMs, long rawDurationMs) {
    if (currentExpirationMs > nowMs) {
      return clampSafeEpochMs(currentExpirationMs);
    }
    long safeNow = clampSafeEpochMs(nowMs);
    long durationMs = clampExtendDurationMs(rawDurationMs);
    return clampSafeEpochMs(saturatingAdd(safeNow, durationMs));
  }

  /**
   * Evaluates a single skill row extension against {@link #MAX_EXTEND_PERIODS}.
   * Rejects mutation when the buff is already active at or above the cap, and truncates partial
   * extensions that would cross the cap.
   */
  public static ExtendDecision computeSingleExtend(
      long currentExpirationMs, boolean buffActive, long nowMs, long rawExtendMs) {
    long extendMs = clampExtendDurationMs(rawExtendMs);
    if (nowMs <= 0L || extendMs <= 0L) {
      return new ExtendDecision(false, 0L);
    }
    long safeNow = clampSafeEpochMs(nowMs);
    long maxExpMs = maxExtendExpirationMs(safeNow, extendMs);
    long baseExp = Math.max(safeNow, currentExpirationMs);
    if (buffActive && baseExp >= maxExpMs) {
      return new ExtendDecision(false, clampSafeEpochMs(baseExp));
    }
    long nextExp = Math.min(maxExpMs, saturatingAdd(baseExp, extendMs));
    return new ExtendDecision(true, clampSafeEpochMs(nextExp));
  }

  /** Plans a batch extension across target guild skills, skipping rows already at the 3-period cap. */
  public static BatchExtendPlan planBatchExtend(
      List<GuildDao.SkillStateRow> targets, long nowMs, long rawExtendMs) {
    Objects.requireNonNull(targets, "targets");
    List<SkillExtendItem> updates = new ArrayList<>();
    long maxEffectiveExp = 0L;
    for (GuildDao.SkillStateRow row : targets) {
      ExtendDecision decision = computeSingleExtend(
          row.expirationTimeMs(), row.buffActive(), nowMs, rawExtendMs);
      maxEffectiveExp = Math.max(maxEffectiveExp, decision.nextExpirationMs());
      if (decision.updated()) {
        updates.add(new SkillExtendItem(
            row.skillId(), row.level(), row.spCost(), decision.nextExpirationMs()));
      }
    }
    boolean anyUpdated = !updates.isEmpty();
    int resultCode = anyUpdated ? 0 : RESULT_EXTEND_CAP_REACHED;
    return new BatchExtendPlan(anyUpdated, resultCode, maxEffectiveExp, List.copyOf(updates));
  }

  /**
   * Executes guarded guild skill extension inside the caller's existing write transaction.
   * Only eligible (non-capped) skills are charged gold and written to {@code guild_skill_state}.
   */
  public static GuildDao.SkillLifecycleResult executeGuardedExtend(
      Connection conn, long guildOid, String guildId, String playerName, long characterId,
      List<GuildDao.SkillStateRow> targets, long nowMs, long rawExtendMs, long unitGoldCost)
      throws SQLException {
    Objects.requireNonNull(conn, "conn");
    if (nowMs <= 0L || rawExtendMs <= 0L) {
      return new GuildDao.SkillLifecycleResult(1, guildId, playerName, 0L);
    }
    if (targets == null || targets.isEmpty()) {
      return new GuildDao.SkillLifecycleResult(2, guildId, playerName, 0L);
    }
    BatchExtendPlan plan = planBatchExtend(targets, nowMs, rawExtendMs);
    if (!plan.anyUpdated()) {
      return new GuildDao.SkillLifecycleResult(
          RESULT_EXTEND_CAP_REACHED, guildId, playerName, plan.maxEffectiveExpirationMs());
    }
    if (unitGoldCost > 0L) {
      long totalCost = saturatingMultiply(unitGoldCost, plan.updates().size());
      if (!GuildDao.debitCharacterGold(conn, characterId, totalCost)) {
        return new GuildDao.SkillLifecycleResult(5, guildId, playerName, plan.maxEffectiveExpirationMs());
      }
    }
    long safeUpdatedAt = clampSafeEpochMs(nowMs);
    for (SkillExtendItem item : plan.updates()) {
      upsertSkillState(conn, guildOid, item, safeUpdatedAt);
    }
    return new GuildDao.SkillLifecycleResult(0, guildId, playerName, plan.maxEffectiveExpirationMs());
  }

  private static void upsertSkillState(
      Connection conn, long guildOid, SkillExtendItem item, long updatedAt) throws SQLException {
    try (PreparedStatement ps = conn.prepareStatement(SQL_UPSERT_SKILL_STATE)) {
      ps.setLong(1, guildOid);
      ps.setString(2, item.skillId());
      ps.setInt(3, item.level());
      ps.setInt(4, item.spCost());
      ps.setLong(5, item.nextExpirationMs());
      ps.setInt(6, 1);
      ps.setLong(7, updatedAt);
      ps.executeUpdate();
    }
  }
}
