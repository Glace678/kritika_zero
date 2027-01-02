// 【模块职责】按等级控制练习怪观察、反应、原表选招和预警坐标。
// 【上下游】真实 NPC 形体、距离概率与已提交的角色运动输入；输出道场意图。
// 【线程模型与不变量】不看未完成按键；低级不预测，预警锁定后不再跟踪逃开者。
// 【修改指南】这里的前摇、采样速度与教学伤害不属于原版；原动作帧另行核实。
package org.jfzr.feature.dojo;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import org.jfzr.feature.dojo.DojoSpace.Point;

final class TieredMonsterBrain {
  enum Role {
    FRONT,
    REAR
  }

  record Choice(String id, double weight) {}

  record Band(double distance, List<Choice> options) {}

  record Perception(int level, int reaction, int windup, int recovery, int tokens, double lead) {
    static Perception at(int level, int serial) {
      if (level < 1 || level > 120) {
        throw new IllegalArgumentException("level 1..120");
      }
      if (level <= 25) {
        return new Perception(level, 10 + serial % 4, 15, 22, 2, 0);
      }
      if (level <= 55) {
        return new Perception(level, 5 + serial % 3, 11, 14, 3, .55);
      }
      return new Perception(level, 1, 8, 9, 4, .65);
    }

    Point aim(Point player, Point velocity, double historicalBias) {
      if (level <= 25) {
        return player;
      }
      var leadStep = velocity.times(lead * windup * .05).limited(.95);
      double bias = 0;
      if (level >= 56) {
        bias = historicalBias;
      }
      return player.add(leadStep).add(new Point(bias, 0, 0));
    }
  }

  record Profile(
      String id, String source, double sight, double radius, double height, List<Band> bands) {
    static Profile from(StockNpcDecisionBook.Actor actor) {
      var grouped = new LinkedHashMap<Integer, List<Choice>>();
      var distances = new LinkedHashMap<Integer, Double>();
      for (var opt : actor.options()) {
        if (opt.probability() == null) {
          throw new IllegalArgumentException("missing registered NPC probability field");
        }
        double weight = Double.parseDouble(opt.probability());
        if (!Double.isFinite(weight) || weight < 0) {
          throw new IllegalArgumentException("unusable original probability");
        }
        if (opt.action() == null || opt.action().isBlank()) {
          throw new IllegalArgumentException("missing registered NPC action field");
        }
        grouped
            .computeIfAbsent(opt.band(), key -> new ArrayList<>())
            .add(new Choice(opt.action(), weight));
        distances.put(opt.band(), positive(opt.distance()));
      }
      var bands = new ArrayList<Band>();
      for (var entry : grouped.entrySet()) {
        bands.add(new Band(distances.get(entry.getKey()), List.copyOf(entry.getValue())));
      }
      bands.sort(Comparator.comparingDouble(Band::distance));
      return new Profile(
          actor.id(),
          actor.source(),
          positive(actor.sight()),
          positive(actor.radius()),
          positive(actor.height()),
          List.copyOf(bands));
    }

    private static double positive(String raw) {
      if (raw == null) {
        throw new IllegalArgumentException("missing registered NPC observation field");
      }
      double v = Double.parseDouble(raw);
      if (!Double.isFinite(v) || v <= 0) {
        throw new IllegalArgumentException("unknown or non-positive stock field");
      }
      return v;
    }

    String choose(double distance, int serial, long tick) {
      for (var band : bands) {
        if (distance <= band.distance()) {
          return selected(band.options(), serial, tick);
        }
      }
      return null;
    }

    private static String selected(List<Choice> options, int serial, long tick) {
      double maxWeight = 0;
      for (var o : options) {
        if (o.weight() > maxWeight) {
          maxWeight = o.weight();
        }
      }
      if (maxWeight <= 0) {
        return null;
      }
      double total = 0;
      String lastPositive = null;
      for (var o : options) {
        double normalized = o.weight() / maxWeight;
        if (normalized <= 0) {
          continue;
        }
        total += normalized;
        lastPositive = o.id();
      }
      long sample = Math.floorMod(tick * 73 + serial * 313L, 997L);
      double value = total * (sample + .5) / 997.;
      for (var o : options) {
        double normalized = o.weight() / maxWeight;
        if (normalized <= 0) {
          continue;
        }
        value -= normalized;
        if (value < 0) {
          return o.id();
        }
      }
      return lastPositive;
    }
  }

  record Plan(long begin, long due, String originalChoice, Point aim) {}
  java.util.Map<String, org.jfzr.combat.NativeNpcActionClock.Cue> nativeCues = java.util.Map.of();

  final int serial;
  final Profile profile;
  final Role role;
  final Perception policy;
  Point at, lastVisible;
  Plan plan;
  long firstSeen = -1, lastSeenTick = -1, readyAt, staggerUntil;
  int health = 60;

  TieredMonsterBrain(int number, int level, Profile p, Role r, Point pos) {
    serial = number;
    profile = p;
    role = r;
    at = pos;
    policy = Perception.at(level, serial);
  }

  void observe(boolean visible, Point publicPosition, long tick) {
    if (!visible) {
      firstSeen = -1;
      return;
    }
    lastVisible = publicPosition;
    lastSeenTick = tick;
    if (firstSeen < 0) {
      firstSeen = tick;
    }
  }

  boolean ready(long tick) {
    return health > 0
        && plan == null
        && firstSeen >= 0
        && tick - firstSeen >= policy.reaction()
        && tick >= readyAt
        && tick >= staggerUntil;
  }

  double authoredRange() {
    return role == Role.REAR ? 9.0 : 1.80;
  }

  double speed() {
    return policy.level() <= 25 ? 1.5 : 2.4;
  }
}
