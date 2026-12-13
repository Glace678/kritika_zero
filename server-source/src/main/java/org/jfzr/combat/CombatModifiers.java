package org.jfzr.combat;

import java.util.*;

/** Room-owned expiring deltas; reapplying the same source replaces, not stacks, its snapshot. */
public final class CombatModifiers {
  private record Effect(Map<String, Double> values, long end) {}

  private final Map<String, Effect> effects = new HashMap<>();

  public void put(String source, Map<String, Double> delta, long until) {
    if (source == null
        || source.isBlank()
        || delta.values().stream().anyMatch(v -> v == null || !Double.isFinite(v))) {
      throw new IllegalArgumentException("invalid status delta");
    }

    effects.put(source, new Effect(Map.copyOf(delta), until));
  }

  public Map<String, Double> apply(Map<String, Double> original, long now) {
    effects.values().removeIf(effect -> now >= effect.end);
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
