package org.jfzr.fairplay;

import java.util.*;
import org.jfzr.combat.DamageFormulaEngine;
import org.jfzr.physics.Vec;
import static org.jfzr.fairplay.Signal.issue;
import static org.jfzr.fairplay.Signal.Kind.*;

/** No client-provided modifiers. Roll both extrema to preserve critical/back/guard semantics. */
public final class CombatConsistencyValidator {
  private final Map<Integer, Long> ready = new HashMap<>();
  private long energy;

  public CombatConsistencyValidator(long initial) {
    if (initial < 0) {
      throw new IllegalArgumentException("energy");
    }
    energy = initial;
  }

  public long energy() {
    return energy;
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
    if (at < 0 || cooldown < 0 || cost < 0 || cost > energy || at > Long.MAX_VALUE - cooldown) {
      return issue(RESOURCE, 65, cost, energy);
    }

    long expected = ready.getOrDefault(skill, 0L);
    if (at < expected) {
      return issue(COOLDOWN, 60, expected - at, 0);
    }

    ready.values().removeIf(end -> end <= at);
    if (ready.size() >= 256) {
      return issue(RESOURCE, 60, ready.size(), 255);
    }

    ready.put(skill, at + cooldown);
    energy -= cost;
    return Signal.OK;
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
