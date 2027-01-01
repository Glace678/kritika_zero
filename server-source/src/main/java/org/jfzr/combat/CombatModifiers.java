// 【模块职责】计算房间内限时、按来源记录的属性增量。
// 【上游入口与下游输出】ChaosTower 经 TowerBuffs 写入，StageCombatState 将仍有效的增量叠加到基础属性。
// 【线程模型与不变量】房间实例持有并通过对象级同步保护；同源替换不累加，容量受限，非有限溢出安全回退，已过期增量不参与计算。
// 【安全修改指南（供人类与轻量 AI 阅读）】增量键从 StatusDeltaInfo 对照；核验同源重复、过期、容量上限、溢出回退与重置情况。

package org.jfzr.combat;

import java.util.*;

/** Room-owned expiring deltas; reapplying the same source replaces, not stacks, its snapshot. */
public final class CombatModifiers {
  static final int MAX_EFFECTS = 128;
  private static final double OVERFLOW_CLAMP = 1e12;
  private static final double MIN_DAMAGE_PLUS_RATE = -0.99;
  private static final Set<String> MIN_BOUNDED_RATES = Set.of(
      "DamagePlusRate",
      "DamagePlusRateToBossMonster",
      "DamagePlusRateToSuperiorMonster",
      "DamagePlusRateToSuperArmor",
      "DamagePlusRateForCounter");
  private static final long MIN_NANO_CLOCK_MAGNITUDE = 1_000_000_000L;
  private static final long MAX_NANO_CLOCK_SKEW = 7L * 86_400_000_000_000L;

  private record Effect(Map<String, Double> values, long end, boolean permanent) {}

  private final Map<String, Effect> effects = new LinkedHashMap<>();
  private long lastObservedNow;
  private boolean hasObservedNow;

  private void observeNow(long now) {
    if (!hasObservedNow || (now - lastObservedNow) > 0L) {
      lastObservedNow = now;
      hasObservedNow = true;
    }
  }

  private void pruneExpired(long now) {
    effects.values().removeIf(effect -> !effect.permanent && (now - effect.end) >= 0L);
  }

  private static boolean isNanoTimeLike(long timestamp, long nanoNow) {
    if (timestamp > -MIN_NANO_CLOCK_MAGNITUDE && timestamp < MIN_NANO_CLOCK_MAGNITUDE) {
      return false;
    }
    long diff = timestamp - nanoNow;
    return diff >= -MAX_NANO_CLOCK_SKEW && diff <= MAX_NANO_CLOCK_SKEW;
  }

  private boolean hasNanoTimeLikeTimedEffects(long nanoNow) {
    boolean foundTimed = false;
    for (var effect : effects.values()) {
      if (effect.permanent) {
        continue;
      }
      foundTimed = true;
      if (!isNanoTimeLike(effect.end, nanoNow)) {
        return false;
      }
    }
    return foundTimed;
  }

  private void pruneBeforeCapacityCheck(long until, boolean permanent) {
    if (hasObservedNow) {
      pruneExpired(lastObservedNow);
      if (effects.size() < MAX_EFFECTS) {
        return;
      }
    }
    long nanoNow = System.nanoTime();
    if (hasObservedNow && !isNanoTimeLike(lastObservedNow, nanoNow)) {
      return;
    }
    boolean nanoScale =
        permanent ? hasNanoTimeLikeTimedEffects(nanoNow) : isNanoTimeLike(until, nanoNow);
    if (nanoScale) {
      observeNow(nanoNow);
      pruneExpired(nanoNow);
    }
  }

  private void store(String source, Map<String, Double> delta, long until, boolean permanent) {
    validateEntry(source, delta);
    if (!effects.containsKey(source) && effects.size() >= MAX_EFFECTS) {
      pruneBeforeCapacityCheck(until, permanent);
      if (effects.size() >= MAX_EFFECTS) {
        throw new IllegalArgumentException("too many status effects");
      }
    }

    effects.put(source, new Effect(Map.copyOf(delta), until, permanent));
  }

  private static void validateEntry(String source, Map<String, Double> delta) {
    if (source == null || source.isBlank() || delta == null || !validDelta(delta)) {
      throw new IllegalArgumentException("invalid status delta");
    }
  }

  private static boolean validDelta(Map<String, Double> delta) {
    for (var entry : delta.entrySet()) {
      String key = entry.getKey();
      Double value = entry.getValue();
      if (key == null || key.isBlank() || value == null || !Double.isFinite(value)) {
        return false;
      }
    }
    return true;
  }

  private static double clampNonFinite(double merged, Map<String, Double> original, String key) {
    if (merged == Double.POSITIVE_INFINITY) {
      return OVERFLOW_CLAMP;
    }
    if (merged == Double.NEGATIVE_INFINITY) {
      return -OVERFLOW_CLAMP;
    }
    double fallback = original.getOrDefault(key, 0.0);
    return Double.isFinite(fallback) ? fallback : 0.0;
  }

  private static boolean needsRateFloorClamp(Map<String, Double> values) {
    for (String rateKey : MIN_BOUNDED_RATES) {
      Double value = values.get(rateKey);
      if (value != null && value < MIN_DAMAGE_PLUS_RATE) {
        return true;
      }
    }
    return false;
  }

  private static void clampRateFloors(Map<String, Double> lookup) {
    for (String rateKey : MIN_BOUNDED_RATES) {
      Double value = lookup.get(rateKey);
      if (value != null && value < MIN_DAMAGE_PLUS_RATE) {
        lookup.put(rateKey, MIN_DAMAGE_PLUS_RATE);
      }
    }
  }

  public synchronized void put(String source, Map<String, Double> delta, long until) {
    store(source, delta, until, until == Long.MAX_VALUE);
  }

  public synchronized void put(String source, Map<String, Double> delta, long until, long now) {
    validateEntry(source, delta);
    observeNow(now);
    pruneExpired(now);
    store(source, delta, until, until == Long.MAX_VALUE);
  }

  public synchronized void putPermanent(String source, Map<String, Double> delta) {
    store(source, delta, 0L, true);
  }

  public synchronized void putPermanent(String source, Map<String, Double> delta, long now) {
    validateEntry(source, delta);
    observeNow(now);
    pruneExpired(now);
    store(source, delta, 0L, true);
  }

  public synchronized Map<String, Double> apply(Map<String, Double> original, long now) {
    observeNow(now);
    pruneExpired(now);
    if (effects.isEmpty()) {
      if (original.isEmpty() || !needsRateFloorClamp(original)) {
        return original;
      }
      Map<String, Double> clamped = new LinkedHashMap<>(original);
      clampRateFloors(clamped);
      return Map.copyOf(clamped);
    }

    Map<String, Double> lookup = new LinkedHashMap<>(original);
    for (var currentEffect : effects.values()) {
      for (var entry : currentEffect.values.entrySet()) {
        String key = entry.getKey();
        double merged = lookup.getOrDefault(key, 0.0) + entry.getValue();
        if (!Double.isFinite(merged)) {
          merged = clampNonFinite(merged, original, key);
        }
        lookup.put(key, merged);
      }
    }
    clampRateFloors(lookup);
    return Map.copyOf(lookup);
  }

  public synchronized void clear() {
    effects.clear();
    lastObservedNow = 0L;
    hasObservedNow = false;
  }
}
