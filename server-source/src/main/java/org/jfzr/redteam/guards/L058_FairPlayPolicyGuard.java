// 【模块职责】提供 L058 反作弊安全默认（fail-closed）开关解析与基于真实上限/自然回复的技能能量校验胶囊。
// 【上游入口与下游输出】供 FairPlayReportBridge 与 StageProjectileContact 接线调用；输出布尔策略与 EnergyDecision/Signal。
// 【线程模型与不变量】纯无状态静态方法与不可变记录，天然线程安全；绝不自动补充 1_000_000_000L 虚拟能量，能量始终受 [0, maxEnergy] 约束。
// 【安全修改指南（供人类与轻量 AI 阅读）】修改默认语义或回复算法后运行 python3 server-source/build.py 与 L058_CombatHitSpoofFuzzTest。

package org.jfzr.redteam.guards;

import org.jfzr.fairplay.Signal;

/**
 * Fail-closed FairPlay enforcement policy and authoritative skill-energy validation capsule
 * addressing L058 VULN-4 (default-off switches and 1e9 virtual energy auto-replenishment).
 */
public final class L058_FairPlayPolicyGuard {
  public static final String FAIRPLAY_ENFORCE_PROP = "jfzr.p9.fairplayEnforce";
  public static final String ENFORCE_REPORTS_PROP = "jfzr.p9.enforceReports";
  private static final int RESOURCE_VIOLATION_WEIGHT = 65;

  public record EnergyDecision(
      boolean allowed, long availableEnergy, long remainingEnergy, Signal signal) {
    public EnergyDecision {
      if (signal == null) {
        throw new IllegalArgumentException("signal must not be null");
      }
      if (availableEnergy < 0L || remainingEnergy < 0L) {
        throw new IllegalArgumentException("energy values must be non-negative");
      }
    }
  }

  private L058_FairPlayPolicyGuard() {}

  /**
   * Resolves whether FairPlay enforcement is active using fail-closed semantics.
   *
   * <p>When {@code propValue} is null or blank, {@code tuningDefault} (e.g. {@code
   * ServerTuning.factor(db, "enforce") >= 0.5}) governs the result. Only an explicit {@code
   * "false"} (case-insensitive, trimmed) disables enforcement via JVM property override.
   */
  public static boolean isEnforcementEnabled(String propValue, boolean tuningDefault) {
    if (isExplicitlyDisabled(propValue)) {
      return false;
    }
    return tuningDefault;
  }

  /** Convenience overload reading {@value #FAIRPLAY_ENFORCE_PROP} from JVM system properties. */
  public static boolean isEnforcementEnabled(boolean tuningDefault) {
    return isEnforcementEnabled(System.getProperty(FAIRPLAY_ENFORCE_PROP), tuningDefault);
  }

  /**
   * Resolves whether report-level interception (e.g. skill cooldown/resource rejection) is active.
   *
   * <p>Fail-closed: null, blank, or any non-{@code "false"} value returns {@code true}. Only an
   * explicit {@code "false"} (case-insensitive, trimmed) disables report enforcement.
   */
  public static boolean isReportEnforceEnabled(String propValue) {
    return !isExplicitlyDisabled(propValue);
  }

  /** Convenience overload reading {@value #ENFORCE_REPORTS_PROP} from JVM system properties. */
  public static boolean isReportEnforceEnabled() {
    return isReportEnforceEnabled(System.getProperty(ENFORCE_REPORTS_PROP));
  }

  /**
   * Evaluates a skill cast against real character energy, maximum energy cap, and natural
   * regeneration without ever auto-replenishing virtual energy.
   */
  public static EnergyDecision evaluateSkillEnergy(
      long currentEnergy, long maxEnergy, long cost, long elapsedMs, long regenPerSec) {
    if (currentEnergy < 0L || maxEnergy < 0L || cost < 0L || elapsedMs < 0L || regenPerSec < 0L) {
      long safeEnergy = Math.max(0L, currentEnergy);
      Signal invalid =
          new Signal(Signal.Kind.RESOURCE, RESOURCE_VIOLATION_WEIGHT, cost, safeEnergy, false);
      return new EnergyDecision(false, safeEnergy, safeEnergy, invalid);
    }

    long clampedCurrent = Math.min(currentEnergy, maxEnergy);
    long headroom = maxEnergy - clampedCurrent;
    long regen = computeNaturalRegen(headroom, elapsedMs, regenPerSec);
    long available = clampedCurrent + regen;

    if (cost > available) {
      Signal violation =
          new Signal(Signal.Kind.RESOURCE, RESOURCE_VIOLATION_WEIGHT, cost, available, false);
      return new EnergyDecision(false, available, available, violation);
    }

    return new EnergyDecision(true, available, available - cost, Signal.OK);
  }

  private static boolean isExplicitlyDisabled(String propValue) {
    return propValue != null && "false".equalsIgnoreCase(propValue.trim());
  }

  private static long computeNaturalRegen(long headroom, long elapsedMs, long regenPerSec) {
    if (headroom <= 0L || elapsedMs <= 0L || regenPerSec <= 0L) {
      return 0L;
    }
    long wholeSeconds = elapsedMs / 1000L;
    if (wholeSeconds > 0L && regenPerSec > headroom / wholeSeconds) {
      return headroom;
    }
    long wholeGain = wholeSeconds * regenPerSec;
    long remHeadroom = headroom - wholeGain;
    long remMs = elapsedMs % 1000L;
    if (remMs == 0L || remHeadroom <= 0L) {
      return wholeGain;
    }
    long remGain = (regenPerSec / 1000L) * remMs + ((regenPerSec % 1000L) * remMs) / 1000L;
    return wholeGain + Math.min(remHeadroom, remGain);
  }
}
