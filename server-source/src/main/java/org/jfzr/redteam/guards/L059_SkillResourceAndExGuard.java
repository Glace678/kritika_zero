// 【模块职责】L059 蓝耗边界、OP_CHANGE_MP_RESULTS 拆分回蓝与 OP_DEADLY_GAUGE 0ms 刷满 EX 防线胶囊。
// 【上游入口与下游输出】可单行接入 SkillCast.openCastWindow、P12CombatReports.applyMpBatch 与 applyDeadlyGauge；输出判定结果。
// 【线程模型与不变量】按角色键在单角色同步锁内维护 1 秒滑动预算与权威命中信用；拒绝路径绝不消耗信用或修改池值。
// 【安全修改指南（供人类与轻量 AI 阅读）】修改后跑 python3 server-source/build.py 与 L059_SkillCooldownCancelFuzzTest。
package org.jfzr.redteam.guards;

import java.util.concurrent.ConcurrentHashMap;

/** Independent defense capsule for MP cost sanity, split-packet MP refill, and 0ms EX gauge farming. */
public final class L059_SkillResourceAndExGuard {
  public static final double MAX_MP_GAIN_RATIO_PER_WINDOW = 0.50;
  public static final long WINDOW_DURATION_MS = 1_000L;
  public static final long MAX_EX_GAUGE = 1_000L;
  public static final long MAX_EX_STEP = 100L;
  public static final long MAX_EX_GAIN_PER_WINDOW = 100L;

  public record Decision(boolean allowed, String reason, double acceptedValue) {
    public static Decision allow(double acceptedValue) {
      return new Decision(true, "OK", acceptedValue);
    }

    public static Decision reject(String reason) {
      return new Decision(false, reason, 0.0);
    }
  }

  private static final class ResourceBudget {
    long mpWindowStartMs = Long.MIN_VALUE;
    double mpGainInWindow;
    long exWindowStartMs = Long.MIN_VALUE;
    long exGainInWindow;
    long authoritativeExCredit;
  }

  public static final L059_SkillResourceAndExGuard DEFAULT = new L059_SkillResourceAndExGuard();

  private final ConcurrentHashMap<Long, ResourceBudget> budgets = new ConcurrentHashMap<>();

  public Decision validateCost(
      double rawCost, double currentPool, double maxPool, String resourceName) {
    if (!Double.isFinite(rawCost) || rawCost < 0.0) {
      return Decision.reject("NEGATIVE_OR_NONFINITE_COST:" + resourceName);
    }
    if (!Double.isFinite(maxPool) || maxPool <= 0.0 || !Double.isFinite(currentPool) || currentPool < 0.0) {
      return Decision.reject("INVALID_RESOURCE_POOL:" + resourceName);
    }
    double effectiveCost = rawCost <= 1.0 ? Math.ceil(rawCost * maxPool) : Math.ceil(rawCost);
    if (!Double.isFinite(effectiveCost) || effectiveCost > maxPool) {
      return Decision.reject("OVERFLOW_COST_EXCEEDS_MAX:" + resourceName);
    }
    if (effectiveCost > currentPool) {
      return Decision.reject("INSUFFICIENT_RESOURCE:" + resourceName);
    }
    return Decision.allow(effectiveCost);
  }

  public Decision validateMpBatch(
      long actorKey,
      int playerSerial,
      int[] serials,
      int[] deltas,
      double maxMp,
      long nowMs) {
    if (actorKey <= 0L || serials == null || deltas == null || serials.length != deltas.length) {
      return Decision.reject("MALFORMED_MP_BATCH");
    }
    if (!Double.isFinite(maxMp) || maxMp <= 0.0) {
      return Decision.reject("INVALID_MAX_MP");
    }
    long batchPositiveSum = 0L;
    long netDelta = 0L;
    for (int i = 0; i < serials.length; i++) {
      if (serials[i] != playerSerial) {
        continue;
      }
      int delta = deltas[i];
      if (delta > 0) {
        if (batchPositiveSum > Long.MAX_VALUE - delta) {
          return Decision.reject("MP_BATCH_POSITIVE_OVERFLOW");
        }
        batchPositiveSum += delta;
      }
      netDelta += delta;
    }
    double windowCap = Math.max(1.0, Math.round(maxMp * MAX_MP_GAIN_RATIO_PER_WINDOW));
    if (batchPositiveSum > windowCap) {
      return Decision.reject("MP_BATCH_SPLIT_REFILL_EXCEEDS_CAP");
    }
    return commitMpWindow(actorKey, batchPositiveSum, netDelta, windowCap, nowMs);
  }

  private Decision commitMpWindow(
      long actorKey, long batchPositiveSum, long netDelta, double windowCap, long nowMs) {
    ResourceBudget budget = budgets.computeIfAbsent(actorKey, ignored -> new ResourceBudget());
    synchronized (budget) {
      if (budget.mpWindowStartMs == Long.MIN_VALUE || nowMs - budget.mpWindowStartMs >= WINDOW_DURATION_MS) {
        budget.mpWindowStartMs = nowMs;
        budget.mpGainInWindow = 0.0;
      }
      if (budget.mpGainInWindow + batchPositiveSum > windowCap) {
        return Decision.reject("MP_SLIDING_WINDOW_REFILL_EXCEEDS_CAP");
      }
      budget.mpGainInWindow += batchPositiveSum;
      return Decision.allow(netDelta);
    }
  }

  public void recordAuthoritativeExCredit(long actorKey, long credit) {
    if (actorKey <= 0L || credit <= 0L) {
      return;
    }
    ResourceBudget budget = budgets.computeIfAbsent(actorKey, ignored -> new ResourceBudget());
    synchronized (budget) {
      long room = MAX_EX_GAUGE - budget.authoritativeExCredit;
      budget.authoritativeExCredit += Math.min(credit, Math.max(0L, room));
    }
  }

  public Decision validateDeadlyGaugeReport(
      long actorKey,
      long serverCurrent,
      long reportedOld,
      long reportedNew,
      long nowMs) {
    if (actorKey <= 0L || serverCurrent < 0L || serverCurrent > MAX_EX_GAUGE) {
      return Decision.reject("INVALID_GAUGE_ACTOR_STATE");
    }
    if (reportedNew < 0L || reportedNew > MAX_EX_GAUGE) {
      return Decision.reject("EX_GAUGE_OUT_OF_RANGE");
    }
    if (reportedOld != serverCurrent) {
      return Decision.reject("EX_GAUGE_OLD_VALUE_DESYNC");
    }
    long delta = reportedNew - serverCurrent;
    if (delta <= 0L) {
      return Decision.allow(reportedNew);
    }
    if (delta > MAX_EX_STEP) {
      return Decision.reject("EX_GAUGE_STEP_TOO_LARGE");
    }
    return commitExWindow(actorKey, delta, reportedNew, nowMs);
  }

  private Decision commitExWindow(long actorKey, long delta, long reportedNew, long nowMs) {
    ResourceBudget budget = budgets.computeIfAbsent(actorKey, ignored -> new ResourceBudget());
    synchronized (budget) {
      if (budget.authoritativeExCredit < delta) {
        return Decision.reject("EX_GAUGE_UNCREDITED_GAIN");
      }
      if (budget.exWindowStartMs == Long.MIN_VALUE || nowMs - budget.exWindowStartMs >= WINDOW_DURATION_MS) {
        budget.exWindowStartMs = nowMs;
        budget.exGainInWindow = 0L;
      }
      if (budget.exGainInWindow + delta > MAX_EX_GAIN_PER_WINDOW) {
        return Decision.reject("EX_GAUGE_RATE_LIMIT_0MS_FARMING");
      }
      budget.authoritativeExCredit -= delta;
      budget.exGainInWindow += delta;
      return Decision.allow(reportedNew);
    }
  }

  public void resetActor(long actorKey) {
    budgets.remove(actorKey);
  }
}
