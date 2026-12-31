// 【模块职责】维护按角色隔离的单一权威 EX 能量账本，统一承接非 EX 命中充能、EX 技能扣减、觉醒必杀扣减与客户端上报只读审计，杜绝双池双花与客户端任意清零。
// 【上游入口与下游输出】上游承接 StageProjectileContact 命中充能、SkillCast EX 扣减、SpecialAttackStateService 觉醒扣减及 Phase8GameplayRouter 上报审计；下游输出结构化 ChargeResult / ConsumeResult / AuditResult。
// 【线程模型与不变量】基于 ConcurrentHashMap 按 characterId 原子 compute 更新账本，严格保证 0 <= gauge <= 1000、觉醒期禁止充能、并发扣减无负余额、客户端上报永不改写权威槽位。
// 【安全修改指南（供人类与轻量 AI 阅读）】修改后执行 JAVA_TOOL_OPTIONS=-Xmx2g python3 server-source/build.py 并运行 org.jfzr.redteam.fuzz.L059_ExGaugeDoubleSpendFuzzTest 验证全量用例。

package org.jfzr.redteam.guards;

import java.util.Objects;
import java.util.concurrent.ConcurrentHashMap;

/**
 * L059 security capsule: unified single-authority EX gauge ledger preventing dual-pool double-spend
 * and client-initiated arbitrary gauge zeroing or inflation.
 *
 * <p>Preserves original Kritika rules: +10 EX per non-EX hit, max cap 1000, 100 cost per EX skill
 * or special attack activation, and no gauge charging while awakening mode is active.
 */
public final class L059_UnifiedExGaugeGuard {
  public static final long MIN_GAUGE = 0L;
  public static final long MAX_GAUGE = 1000L;
  public static final long DEFAULT_GAIN_PER_HIT = 10L;
  public static final long DEFAULT_EX_COST = 100L;
  public static final long DEFAULT_SPECIAL_ATTACK_COST = 100L;

  private static final L059_UnifiedExGaugeGuard SHARED_INSTANCE = new L059_UnifiedExGaugeGuard();

  private final ConcurrentHashMap<Integer, LedgerSnapshot> ledgers = new ConcurrentHashMap<>();

  /** Explicit rejection reasons for charge, consumption, and client report audit operations. */
  public enum RejectReason {
    NONE,
    INVALID_CHARACTER_ID,
    INVALID_HIT_COUNT,
    INVALID_COST,
    INSUFFICIENT_EX_GAUGE,
    AWAKENING_ACTIVE_CHARGE_BLOCKED,
    GAUGE_OUT_OF_RANGE,
    INVALID_REPORTED_OLD,
    CLIENT_GAUGE_INCREASE_FORBIDDEN,
    CLIENT_GAUGE_DECREASE_OR_RESET_FORBIDDEN
  }

  /** Consumption channel identifier for observability and auditing. */
  public enum ConsumeChannel {
    EX_SKILL,
    SPECIAL_ATTACK
  }

  /** Immutable per-character authoritative EX gauge ledger snapshot. */
  public record LedgerSnapshot(long gauge, boolean awakeningActive, long awakeningExpiresAtMs) {
    public static final LedgerSnapshot EMPTY = new LedgerSnapshot(0L, false, 0L);

    public boolean isAwakeningActiveAt(long nowMs) {
      if (!awakeningActive) {
        return false;
      }
      return awakeningExpiresAtMs <= 0L || nowMs < awakeningExpiresAtMs;
    }
  }

  /** Structured result for server-authoritative hit charging. */
  public record ChargeResult(
      boolean accepted,
      RejectReason rejectReason,
      long previousGauge,
      long currentGauge,
      long deltaApplied) {
    public static ChargeResult accept(long previousGauge, long currentGauge, long deltaApplied) {
      return new ChargeResult(true, RejectReason.NONE, previousGauge, currentGauge, deltaApplied);
    }

    public static ChargeResult reject(RejectReason reason, long currentGauge) {
      Objects.requireNonNull(reason, "reason");
      return new ChargeResult(false, reason, currentGauge, currentGauge, 0L);
    }
  }

  /** Structured result for atomic EX skill or special attack consumption. */
  public record ConsumeResult(
      boolean accepted,
      RejectReason rejectReason,
      ConsumeChannel channel,
      long costRequested,
      long remainingGauge) {
    public static ConsumeResult accept(
        ConsumeChannel channel, long costRequested, long remainingGauge) {
      Objects.requireNonNull(channel, "channel");
      return new ConsumeResult(true, RejectReason.NONE, channel, costRequested, remainingGauge);
    }

    public static ConsumeResult reject(
        RejectReason reason, ConsumeChannel channel, long costRequested, long remainingGauge) {
      Objects.requireNonNull(reason, "reason");
      Objects.requireNonNull(channel, "channel");
      return new ConsumeResult(false, reason, channel, costRequested, remainingGauge);
    }
  }

  /** Structured read-only audit result for client OP_DEADLY_GAUGE reports. */
  public record AuditResult(
      boolean accepted,
      RejectReason rejectReason,
      long authoritativeGauge,
      long reportedOld,
      long reportedNew,
      boolean mutated) {
    public static AuditResult accept(long authoritativeGauge, long reportedOld, long reportedNew) {
      return new AuditResult(
          true, RejectReason.NONE, authoritativeGauge, reportedOld, reportedNew, false);
    }

    public static AuditResult reject(
        RejectReason reason, long authoritativeGauge, long reportedOld, long reportedNew) {
      Objects.requireNonNull(reason, "reason");
      return new AuditResult(
          false, reason, authoritativeGauge, reportedOld, reportedNew, false);
    }
  }

  public L059_UnifiedExGaugeGuard() {}

  public static L059_UnifiedExGaugeGuard shared() {
    return SHARED_INSTANCE;
  }

  /** Records server-verified non-EX hits using default +10 gain per hit and wall clock time. */
  public ChargeResult recordAuthoritativeHit(int characterId, long nonExHitCount) {
    return recordAuthoritativeHit(
        characterId, nonExHitCount, DEFAULT_GAIN_PER_HIT, System.currentTimeMillis());
  }

  /** Records server-verified non-EX hits with explicit per-hit gain and wall clock time. */
  public ChargeResult recordAuthoritativeHit(
      int characterId, long nonExHitCount, long gainPerHit) {
    return recordAuthoritativeHit(
        characterId, nonExHitCount, gainPerHit, System.currentTimeMillis());
  }

  /** Records server-verified non-EX hits with explicit gain and timestamp for deterministic tests. */
  public ChargeResult recordAuthoritativeHit(
      int characterId, long nonExHitCount, long gainPerHit, long nowMs) {
    if (characterId <= 0) {
      return ChargeResult.reject(RejectReason.INVALID_CHARACTER_ID, 0L);
    }
    if (nonExHitCount <= 0L || gainPerHit <= 0L) {
      return ChargeResult.reject(RejectReason.INVALID_HIT_COUNT, currentGauge(characterId));
    }
    ChargeResult[] outcome = new ChargeResult[1];
    ledgers.compute(
        characterId,
        (id, prev) -> applyAuthoritativeCharge(prev, nonExHitCount, gainPerHit, nowMs, outcome));
    return outcome[0];
  }

  /** Atomically consumes default 100 EX gauge for an EX skill cast. */
  public ConsumeResult consumeForExSkill(int characterId) {
    return consumeForExSkill(characterId, DEFAULT_EX_COST);
  }

  /** Atomically consumes EX gauge for an EX skill cast using SkillCast's double cost contract. */
  public ConsumeResult consumeForExSkill(int characterId, double exCost) {
    if (characterId <= 0) {
      return ConsumeResult.reject(
          RejectReason.INVALID_CHARACTER_ID, ConsumeChannel.EX_SKILL, 0L, 0L);
    }
    if (!Double.isFinite(exCost) || exCost <= 0.0 || exCost > MAX_GAUGE) {
      return ConsumeResult.reject(
          RejectReason.INVALID_COST, ConsumeChannel.EX_SKILL, 0L, currentGauge(characterId));
    }
    long normalizedCost = (long) Math.ceil(exCost);
    return consumeInternal(characterId, normalizedCost, ConsumeChannel.EX_SKILL);
  }

  /** Atomically consumes integer EX gauge for an EX skill cast. */
  public ConsumeResult consumeForExSkill(int characterId, long cost) {
    return consumeInternal(characterId, cost, ConsumeChannel.EX_SKILL);
  }

  /** Atomically consumes default 100 EX gauge for a special attack (awakening ultimate) start. */
  public ConsumeResult consumeForSpecialAttack(int characterId) {
    return consumeForSpecialAttack(characterId, DEFAULT_SPECIAL_ATTACK_COST);
  }

  /** Atomically consumes integer EX gauge for a special attack start from the same ledger. */
  public ConsumeResult consumeForSpecialAttack(int characterId, long cost) {
    return consumeInternal(characterId, cost, ConsumeChannel.SPECIAL_ATTACK);
  }

  /**
   * Read-only audit for client OP_DEADLY_GAUGE reports.
   *
   * <p>Never mutates the authoritative ledger. Rejects any {@code reportedNew != serverGauge}
   * (including both inflation attempts and downward/zeroing attempts) as well as out-of-range values.
   */
  public AuditResult auditClientDeadlyGaugeReport(
      int characterId, long reportedOld, long reportedNew) {
    if (characterId <= 0) {
      return AuditResult.reject(
          RejectReason.INVALID_CHARACTER_ID, 0L, reportedOld, reportedNew);
    }
    long serverGauge = currentGauge(characterId);
    if (reportedNew < MIN_GAUGE || reportedNew > MAX_GAUGE) {
      return AuditResult.reject(
          RejectReason.GAUGE_OUT_OF_RANGE, serverGauge, reportedOld, reportedNew);
    }
    if (reportedOld < MIN_GAUGE || reportedOld > MAX_GAUGE) {
      return AuditResult.reject(
          RejectReason.INVALID_REPORTED_OLD, serverGauge, reportedOld, reportedNew);
    }
    if (reportedNew > serverGauge) {
      return AuditResult.reject(
          RejectReason.CLIENT_GAUGE_INCREASE_FORBIDDEN, serverGauge, reportedOld, reportedNew);
    }
    if (reportedNew < serverGauge) {
      return AuditResult.reject(
          RejectReason.CLIENT_GAUGE_DECREASE_OR_RESET_FORBIDDEN,
          serverGauge,
          reportedOld,
          reportedNew);
    }
    return AuditResult.accept(serverGauge, reportedOld, reportedNew);
  }

  /** Marks awakening mode active or inactive to enforce the original no-charge-during-awakening rule. */
  public LedgerSnapshot setAwakeningActive(
      int characterId, boolean active, long nowMs, long durationMs) {
    if (characterId <= 0) {
      return LedgerSnapshot.EMPTY;
    }
    long expiresAtMs = computeAwakeningExpiry(active, nowMs, durationMs);
    return ledgers.compute(
        characterId,
        (id, prev) -> {
          LedgerSnapshot base = prev == null ? LedgerSnapshot.EMPTY : prev;
          return new LedgerSnapshot(base.gauge(), active, expiresAtMs);
        });
  }

  /** Settles EX gauge consistently across stage/scene transitions per server policy. */
  public void onStageTransition(int characterId, boolean resetGauge) {
    if (characterId <= 0) {
      return;
    }
    if (resetGauge) {
      ledgers.remove(characterId);
      return;
    }
    ledgers.computeIfPresent(
        characterId, (id, prev) -> new LedgerSnapshot(prev.gauge(), false, 0L));
  }

  /** Clears all EX ledger state for a character (e.g. logout or full stage reset). */
  public void clearCharacter(int characterId) {
    if (characterId > 0) {
      ledgers.remove(characterId);
    }
  }

  /** Returns the current authoritative EX gauge in [0, 1000] for a character. */
  public long currentGauge(int characterId) {
    return snapshot(characterId).gauge();
  }

  /** Returns an immutable snapshot of the character's authoritative EX ledger. */
  public LedgerSnapshot snapshot(int characterId) {
    if (characterId <= 0) {
      return LedgerSnapshot.EMPTY;
    }
    return ledgers.getOrDefault(characterId, LedgerSnapshot.EMPTY);
  }

  private LedgerSnapshot applyAuthoritativeCharge(
      LedgerSnapshot prev,
      long nonExHitCount,
      long gainPerHit,
      long nowMs,
      ChargeResult[] outcome) {
    LedgerSnapshot base = prev == null ? LedgerSnapshot.EMPTY : prev;
    if (base.isAwakeningActiveAt(nowMs)) {
      outcome[0] = ChargeResult.reject(RejectReason.AWAKENING_ACTIVE_CHARGE_BLOCKED, base.gauge());
      return prev;
    }
    long remainingCapacity = MAX_GAUGE - base.gauge();
    long delta = computeClampedGain(nonExHitCount, gainPerHit, remainingCapacity);
    long nextGauge = base.gauge() + delta;
    outcome[0] = ChargeResult.accept(base.gauge(), nextGauge, delta);
    return new LedgerSnapshot(nextGauge, false, 0L);
  }

  private ConsumeResult consumeInternal(int characterId, long cost, ConsumeChannel channel) {
    if (characterId <= 0) {
      return ConsumeResult.reject(RejectReason.INVALID_CHARACTER_ID, channel, cost, 0L);
    }
    if (cost <= 0L || cost > MAX_GAUGE) {
      return ConsumeResult.reject(
          RejectReason.INVALID_COST, channel, cost, currentGauge(characterId));
    }
    ConsumeResult[] outcome = new ConsumeResult[1];
    ledgers.compute(
        characterId,
        (id, prev) -> applyAtomicConsume(prev, cost, channel, outcome));
    return outcome[0];
  }

  private static LedgerSnapshot applyAtomicConsume(
      LedgerSnapshot prev, long cost, ConsumeChannel channel, ConsumeResult[] outcome) {
    LedgerSnapshot base = prev == null ? LedgerSnapshot.EMPTY : prev;
    if (base.gauge() < cost) {
      outcome[0] =
          ConsumeResult.reject(RejectReason.INSUFFICIENT_EX_GAUGE, channel, cost, base.gauge());
      return prev;
    }
    long remaining = base.gauge() - cost;
    outcome[0] = ConsumeResult.accept(channel, cost, remaining);
    return new LedgerSnapshot(remaining, base.awakeningActive(), base.awakeningExpiresAtMs());
  }

  private static long computeClampedGain(long hitCount, long gainPerHit, long remainingCapacity) {
    if (remainingCapacity <= 0L) {
      return 0L;
    }
    if (hitCount > remainingCapacity / gainPerHit) {
      return remainingCapacity;
    }
    return hitCount * gainPerHit;
  }

  private static long computeAwakeningExpiry(boolean active, long nowMs, long durationMs) {
    if (!active || durationMs <= 0L) {
      return 0L;
    }
    if (nowMs > Long.MAX_VALUE - durationMs) {
      return Long.MAX_VALUE;
    }
    return nowMs + durationMs;
  }
}
