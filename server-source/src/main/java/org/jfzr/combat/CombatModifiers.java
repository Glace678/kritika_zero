// 【模块职责】计算房间内限时、按来源记录的属性增量。
// 【上游入口与下游输出】ChaosTower 经 TowerBuffs 写入，StageCombatState 将仍有效的增量叠加到基础属性。
// 【线程模型与不变量】房间实例持有；同源替换不累加，已过期增量不参与计算。
// 【安全修改指南（供人类与轻量 AI 阅读）】增量键从 StatusDeltaInfo 对照；核验同源重复、过期以及重置三种情况。

package org.jfzr.combat;

import java.util.*;

/** Room-owned expiring deltas; reapplying the same source replaces, not stacks, its snapshot. */
public final class CombatModifiers {
  private record Effect(Map<String, Double> values, long end, boolean permanent) {}

  private final Map<String, Effect> effects = new HashMap<>();

  private void store(String source, Map<String, Double> delta, long until, boolean permanent) {
    if (source == null
        || source.isBlank()
        || delta == null
        || delta.values().stream().anyMatch(v -> v == null || !Double.isFinite(v))) {
      throw new IllegalArgumentException("invalid status delta");
    }

    effects.put(source, new Effect(Map.copyOf(delta), until, permanent));
  }

  public void put(String source, Map<String, Double> delta, long until) {
    store(source, delta, until, false);
  }

  public void putPermanent(String source, Map<String, Double> delta) {
    store(source, delta, 0L, true);
  }

  public Map<String, Double> apply(Map<String, Double> original, long now) {
    effects.values().removeIf(effect -> !effect.permanent && (now - effect.end) >= 0L);
    if (effects.isEmpty()) {
      return original;
    }

    Map<String, Double> lookup = new HashMap<>(original);
    for (var currentEffect : effects.values()) {
      currentEffect.values.forEach((applyKey, d) -> lookup.merge(applyKey, d, Double::sum));
    }
    return Map.copyOf(lookup);
  }

  public void clear() {
    effects.clear();
  }
}
