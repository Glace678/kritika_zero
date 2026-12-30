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

  private record Effect(Map<String, Double> values, long end, boolean permanent) {}

  private final Map<String, Effect> effects = new LinkedHashMap<>();

  private void store(String source, Map<String, Double> delta, long until, boolean permanent) {
    if (source == null || source.isBlank() || delta == null || !validDelta(delta)) {
      throw new IllegalArgumentException("invalid status delta");
    }
    if (!effects.containsKey(source) && effects.size() >= MAX_EFFECTS) {
      throw new IllegalArgumentException("too many status effects");
    }

    effects.put(source, new Effect(Map.copyOf(delta), until, permanent));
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

  public synchronized void put(String source, Map<String, Double> delta, long until) {
    store(source, delta, until, until == Long.MAX_VALUE);
  }

  public synchronized void putPermanent(String source, Map<String, Double> delta) {
    store(source, delta, 0L, true);
  }

  public synchronized Map<String, Double> apply(Map<String, Double> original, long now) {
    effects.values().removeIf(effect -> !effect.permanent && (now - effect.end) >= 0L);
    if (effects.isEmpty()) {
      return original;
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
    for (String rateKey : MIN_BOUNDED_RATES) {
      Double value = lookup.get(rateKey);
      if (value != null && value < MIN_DAMAGE_PLUS_RATE) {
        lookup.put(rateKey, MIN_DAMAGE_PLUS_RATE);
      }
    }
    return Map.copyOf(lookup);
  }

  public synchronized void clear() {
    effects.clear();
  }
}
