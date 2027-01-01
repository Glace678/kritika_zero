// 【模块职责】将服务端已结算战斗数值与观测上界比较，形成一致性信号。
// 【上游入口与下游输出】接收冷却、消耗和伤害等观测；输出 Signal，不发布战斗回执。
// 【线程模型与不变量】计时和资源余量属于验证器实例；信号不等于命中或处罚证据。
// 【安全修改指南（供人类与轻量 AI 阅读）】改诊断时只用已授权合成样本，不将冷却差异直接转为处分。

package org.jfzr.fairplay;

import java.util.*;
import org.jfzr.combat.DamageFormulaEngine;
import org.jfzr.physics.Vec;
import static org.jfzr.fairplay.Signal.issue;
import static org.jfzr.fairplay.Signal.Kind.*;

/** No client-provided modifiers. Roll both extrema to preserve critical/back/guard semantics. */
public final class CombatConsistencyValidator {
  public static final long DEFAULT_JITTER_GRACE_MS = 120L;
  public static final long DEFAULT_DEBT_LIMIT_MS = 1_000L;
  public static final long DEFAULT_DEBT_WINDOW_MS = 10_000L;
  private static final long DEFAULT_COOLDOWN_JITTER_MS = 80L;
  private static final double MAX_GRACE_COOLDOWN_RATIO = 0.4;

  private record DebtEntry(long at, long debt) {}

  private final Map<Integer, Long> ready = new HashMap<>();
  private final Map<Integer, DebtEntry> activeDebts = new HashMap<>();
  private final long maxJitterGraceMs;
  private final long maxEarlyDebtMs;
  private final long debtWindowMs;
  private long energy;

  public CombatConsistencyValidator(long initial) {
    this(initial, 0L, 0L, 0L);
  }

  public CombatConsistencyValidator(
      long initial, long maxJitterGraceMs, long maxEarlyDebtMs, long debtWindowMs) {
    if (initial < 0 || maxJitterGraceMs < 0 || maxEarlyDebtMs < 0 || debtWindowMs < 0) {
      throw new IllegalArgumentException("energy");
    }
    this.energy = initial;
    this.maxJitterGraceMs = maxJitterGraceMs;
    this.maxEarlyDebtMs = maxEarlyDebtMs;
    this.debtWindowMs = debtWindowMs;
  }

  public static CombatConsistencyValidator withJitterBudget(long initial) {
    return new CombatConsistencyValidator(
        initial, DEFAULT_JITTER_GRACE_MS, DEFAULT_DEBT_LIMIT_MS, DEFAULT_DEBT_WINDOW_MS);
  }

  public long energy() {
    return energy;
  }

  public void replenishEnergy(long amount) {
    if (amount < 0) {
      throw new IllegalArgumentException("energy");
    }
    energy = amount;
  }

  public static double ceiling(
      DamageFormulaEngine engine,
      DamageFormulaEngine.Actor from,
      DamageFormulaEngine.Actor to,
      DamageFormulaEngine.Attack flags,
      double externalMultiplier) {
    if (!Double.isFinite(externalMultiplier) || externalMultiplier < 0) {
      throw new IllegalArgumentException("multiplier");
    }

    long upper = 0;
    for (int s = 0; s < 2; s++) {
      for (int c = 0; c < 2; c++) {
        upper = Math.max(upper, engine.roll(from, to, flags, s, c).amount());
      }
    }

    double output = upper * externalMultiplier;
    if (!Double.isFinite(output)) {
      throw new ArithmeticException("damage outside numeric domain");
    }

    return output;
  }

  public static Signal damage(double settled, double maximum) {
    if (!Double.isFinite(settled) || settled < 0 || !Double.isFinite(maximum) || maximum < 0) {
      return Signal.critical(DAMAGE, -1, 0);
    }

    if (settled > 0 && settled >= maximum * 10) {
      return Signal.critical(DAMAGE, settled, maximum);
    }

    return settled > maximum * 1.15 ? issue(DAMAGE, 65, settled, maximum) : Signal.OK;
  }

  public Signal cast(int skill, long at, long cooldown, long cost) {
    return castInternal(skill, at, cooldown, cost, 0L, false);
  }

  public Signal cast(int skill, long at, long cooldown, long cost, long jitterToleranceMs) {
    return castInternal(skill, at, cooldown, cost, jitterToleranceMs, true);
  }

  private Signal castInternal(
      int skill,
      long at,
      long cooldown,
      long cost,
      long jitterToleranceMs,
      boolean explicitJitter) {
    if (at < 0
        || cooldown < 0
        || cost < 0
        || jitterToleranceMs < 0
        || cost > energy
        || at > Long.MAX_VALUE - cooldown) {
      return issue(RESOURCE, 65, cost, energy);
    }

    long expected = ready.getOrDefault(skill, 0L);
    long early = expected > at ? expected - at : 0L;
    if (early > 0L) {
      long effectiveGrace;
      if (explicitJitter) {
        effectiveGrace = Math.min(jitterToleranceMs, (long) (cooldown * MAX_GRACE_COOLDOWN_RATIO));
      } else {
        effectiveGrace =
            maxJitterGraceMs > 0L
                ? Math.min(maxJitterGraceMs, (long) (cooldown * MAX_GRACE_COOLDOWN_RATIO))
                : Math.min(DEFAULT_COOLDOWN_JITTER_MS, cooldown / 10L);
      }
      if (early > effectiveGrace || (maxEarlyDebtMs > 0L && exceedsDebtBudget(skill, at, early))) {
        return issue(COOLDOWN, 60, early, effectiveGrace);
      }
    }

    long anchor = Math.max(at, expected);
    if (anchor > Long.MAX_VALUE - cooldown) {
      return issue(RESOURCE, 65, cost, energy);
    }

    ready.values().removeIf(end -> end <= at);
    if (ready.size() >= 256) {
      return issue(RESOURCE, 60, ready.size(), 255);
    }

    ready.put(skill, anchor + cooldown);
    recordDebt(skill, at, early);
    energy -= cost;
    return Signal.OK;
  }

  private boolean exceedsDebtBudget(int skill, long at, long early) {
    if (maxEarlyDebtMs <= 0L) {
      return false;
    }
    pruneExpiredDebts(at);
    long total = early;
    for (Map.Entry<Integer, DebtEntry> entry : activeDebts.entrySet()) {
      if (entry.getKey() != skill) {
        total += entry.getValue().debt();
      }
    }
    return total > maxEarlyDebtMs;
  }

  private void recordDebt(int skill, long at, long early) {
    if (maxEarlyDebtMs <= 0L) {
      return;
    }
    pruneExpiredDebts(at);
    if (early > 0L) {
      activeDebts.put(skill, new DebtEntry(at, early));
    } else {
      activeDebts.remove(skill);
    }
  }

  private void pruneExpiredDebts(long at) {
    if (debtWindowMs <= 0L) {
      activeDebts.clear();
      return;
    }
    activeDebts.values().removeIf(entry -> at - entry.at() > debtWindowMs);
  }

  public static Signal range(
      Vec origin, Vec target, int map, int other, double radius, double movement, long latencyMs) {
    if (!Double.isFinite(radius + movement) || radius < 0 || movement < 0 || latencyMs < 0) {
      throw new IllegalArgumentException("range");
    }

    double distance = target.minus(origin).length(),
        max = radius + movement * Math.min(latencyMs, 300) * .001;
    return map != other || distance > max ? issue(RANGE, 60, distance, max) : Signal.OK;
  }

  public static Signal health(
      long before,
      long after,
      long incoming,
      long shield,
      long invincibleUntil,
      long at,
      long longest) {
    if (before < 0
        || after < 0
        || incoming < 0
        || shield < 0
        || longest < 0
        || at < 0
        || invincibleUntil < 0) {
      return issue(HP, 85, -1, 0);
    }

    long remain = invincibleUntil - at;
    if (remain > longest) {
      return issue(HP, 85, remain, longest);
    }

    long due = remain > 0 ? 0 : Math.max(0, incoming - shield);
    long expected = Math.max(0, before - due);
    return after == expected ? Signal.OK : issue(HP, 85, after, expected);
  }
}
