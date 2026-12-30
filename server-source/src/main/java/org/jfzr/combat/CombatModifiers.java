// 【模块职责】计算房间内限时、按来源记录的属性增量。
// 【上游入口与下游输出】ChaosTower 经 TowerBuffs 写入，StageCombatState 将仍有效的增量叠加到基础属性。
// 【线程模型与不变量】房间实例持有并通过对象级同步保护；同源替换不累加，容量受限，非有限溢出安全回退，已过期增量不参与计算。
// 【安全修改指南（供人类与轻量 AI 阅读）】增量键从 StatusDeltaInfo 对照；核验同源重复、过期、容量上限、溢出回退与重置情况。

package org.jfzr.combat;

import java.util.*;

/** Room-owned expiring deltas; reapplying the same source replaces, not stacks, its snapshot. */
public final class CombatModifiers {
  static final int MAX_EFFECTS = 128;

  private record Effect(Map<String, Double> values, long end, boolean permanent) {}

  private final Map<String, Effect> effects = new HashMap<>();

  private void pruneExpired(long now) {
    effects.values().removeIf(effect -> !effect.permanent && (now - effect.end) >= 0L);
  }

  private void store(
      String source, Map<String, Double> delta, long until, boolean permanent, long now, boolean prune) {
    if (source == null || source.isBlank() || delta == null || !validDelta(delta)) {
      throw new IllegalArgumentException("invalid status delta");
    }
    if (!effects.containsKey(source) && effects.size() >= MAX_EFFECTS) {
      if (prune) {
        pruneExpired(now);
      }
      if (effects.size() >= MAX_EFFECTS) {
        throw new IllegalArgumentException("too many status effects");
      }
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

  public synchronized void put(String source, Map<String, Double> delta, long until) {
    long now = System.nanoTime();
    store(source, delta, until, false, now, (until - now) > 0L);
  }

  public synchronized void put(String source, Map<String, Double> delta, long until, long now) {
    store(source, delta, until, false, now, true);
  }

  public synchronized void putPermanent(String source, Map<String, Double> delta) {
    store(source, delta, 0L, true, System.nanoTime(), true);
  }

  public synchronized void putPermanent(String source, Map<String, Double> delta, long now) {
    store(source, delta, 0L, true, now, true);
  }

  public synchronized Map<String, Double> apply(Map<String, Double> original, long now) {
    pruneExpired(now);
    if (effects.isEmpty()) {
      return original;
    }

    Map<String, Double> lookup = new HashMap<>(original);
    for (var currentEffect : effects.values()) {
      for (var entry : currentEffect.values.entrySet()) {
        double merged = lookup.getOrDefault(entry.getKey(), 0.0) + entry.getValue();
        if (!Double.isFinite(merged)) {
          return original;
        }
        lookup.put(entry.getKey(), merged);
      }
    }
    return Map.copyOf(lookup);
  }

  public synchronized void clear() {
    effects.clear();
  }
}
