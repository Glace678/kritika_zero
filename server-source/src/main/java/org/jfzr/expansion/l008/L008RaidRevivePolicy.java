// 【模块职责】定义团本与普通副本复活配额上限、死亡最小冷却与瞬活约束策略。
// 【上游入口与下游输出】L008RaidReviveCoordinator 与 L008RaidReviveStore 读取本策略约束校验。
// 【线程模型与不变量】不可变值对象，所有冷却与配额参数非负，瞬活不允许绕过最小非零冷却。
// 【安全修改指南（供人类与轻量 AI 阅读）】调整默认配额或冷却后运行 L008ReviveQuotaTest 核验边界。

package org.jfzr.expansion.l008;

/**
 * Immutable server-authoritative policy for raid/phase revive quotas and cooldown windows.
 */
public record L008RaidRevivePolicy(
    int defaultRaidLimit,
    int defaultPhaseLimit,
    long normalMinDelayMs,
    long instantMinDelayMs,
    long reviveCooldownMs,
    boolean instantReviveEnabled,
    long nonRaidCooldownMs) {

  public static final int DEFAULT_RAID_LIMIT = 6;
  public static final int DEFAULT_PHASE_LIMIT = 2;
  public static final long DEFAULT_NORMAL_MIN_DELAY_MS = 3_000L;
  public static final long DEFAULT_INSTANT_MIN_DELAY_MS = 1_500L;
  public static final long DEFAULT_REVIVE_COOLDOWN_MS = 10_000L;
  public static final long DEFAULT_NON_RAID_COOLDOWN_MS = 3_000L;

  public L008RaidRevivePolicy {
    if (defaultRaidLimit < 0 || defaultPhaseLimit < 0) {
      throw new IllegalArgumentException("Quota limits must be non-negative");
    }
    if (normalMinDelayMs <= 0L || instantMinDelayMs <= 0L) {
      throw new IllegalArgumentException("Revive minimum delays must be strictly positive");
    }
    if (reviveCooldownMs <= 0L || nonRaidCooldownMs < 0L) {
      throw new IllegalArgumentException("Revive cooldown must be positive");
    }
    if (instantMinDelayMs > normalMinDelayMs) {
      throw new IllegalArgumentException("Instant delay cannot exceed normal delay");
    }
  }

  public static L008RaidRevivePolicy defaults() {
    return new L008RaidRevivePolicy(
        DEFAULT_RAID_LIMIT,
        DEFAULT_PHASE_LIMIT,
        DEFAULT_NORMAL_MIN_DELAY_MS,
        DEFAULT_INSTANT_MIN_DELAY_MS,
        DEFAULT_REVIVE_COOLDOWN_MS,
        true,
        DEFAULT_NON_RAID_COOLDOWN_MS);
  }

  /**
   * Returns the authoritative minimum delay after death. Setting {@code instant=true} can never
   * reduce the delay to zero, and falls back to {@code normalMinDelayMs} when instant revive is
   * disabled.
   */
  public long minReviveDelayMs(boolean instant) {
    if (instant && instantReviveEnabled) {
      return instantMinDelayMs;
    }
    return normalMinDelayMs;
  }
}
