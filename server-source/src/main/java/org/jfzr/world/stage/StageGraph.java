/* 【模块职责】定义不可变关卡、扇区、传送门、初始对象、波次池与触发依赖，保留原始组和子项下标。
 * 【上游入口与下游输出】StageGraphReader 构造；StageInfoDao 与 StageWaveRuntime 查询，供 0xF704 和 0x6D54 生成。
 * 【线程模型与不变量】启动线程构图后共享；不保存房间计数或随机状态，依赖与下标须指向同一扇区。
 * 【安全修改指南（供人类与轻量 AI 阅读）】变更原生字段时同步调整解析器，运行 tools/zenith_stages_verify.py。
 */

package org.jfzr.world.stage;

import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

public record StageGraph(
    String source,
    String id,
    String type,
    String category,
    int level,
    String start,
    int randomLimit,
    int maxActive,
    int timeAttackSeconds,
    double overtimeDropDecrease,
    int fatalPlayerDeaths,
    Set<String> stageObjects,
    Map<String, Integer> defendedObjects,
    Map<String, Long> sectorDeadlines,
    Set<String> difficulties,
    Map<String, Sector> sectors,
    List<Link> links) {
  public StageGraph {
    if (timeAttackSeconds < 0) {
      throw new IllegalArgumentException("Negative timeAttackSeconds: " + timeAttackSeconds);
    }
    if (fatalPlayerDeaths < 0) {
      throw new IllegalArgumentException("Negative fatalPlayerDeaths: " + fatalPlayerDeaths);
    }
    stageObjects = Set.copyOf(stageObjects);
    defendedObjects = Map.copyOf(defendedObjects);
    sectorDeadlines = Map.copyOf(sectorDeadlines);
    difficulties = Set.copyOf(difficulties);
    sectors = ordered(sectors);
    links = List.copyOf(links);
    if (!sectors.isEmpty() && start != null && !start.isBlank() && !sectors.containsKey(start)) {
      throw new IllegalArgumentException("Starting sector not found in stage sectors: " + start);
    }
  }

  static <K, V> Map<K, V> ordered(Map<K, V> values) {
    return Collections.unmodifiableMap(new LinkedHashMap<>(values));
  }

  public record Point(double x, double z) {}

  public record Vector(double x, double y, double z) {}

  public record Gate(String id, Point position, Vector direction, Double radius) {}

  public record Endpoint(String stage, String sector, String gate) {}

  public record Link(List<Endpoint> endpoints) {
    public Link {
      endpoints = List.copyOf(endpoints);
      if (endpoints.size() != 2) {
        throw new IllegalArgumentException(
            "Invalid warp gate link endpoints: expected 2 distinct endpoints, got " + endpoints.size());
      }
      if (endpoints.get(0).equals(endpoints.get(1))) {
        throw new IllegalArgumentException(
            "Invalid warp gate link endpoints: self-loop on " + endpoints.get(0));
      }
    }
  }

  public record LocationEffect(
      String id, Point center, Point range, int users, int monsters, List<Population> actors) {
    public LocationEffect {
      actors = List.copyOf(actors);
      if (id.isBlank() || users < 1 || monsters < 0 || range.x() <= 0 || range.z() <= 0 || actors.isEmpty()) {
        throw new IllegalArgumentException("Invalid sector location effect");
      }
    }

    /** 与 QuestSceneDao 一致，仅采用半幅内矩形；不能把一个位置判定当作多人同时到达。 */
    public boolean contains(double x, double z) {
      return users == 1 && Double.isFinite(x) && Double.isFinite(z)
          && Math.abs(x - center.x()) <= range.x() / 2 && Math.abs(z - center.z()) <= range.z() / 2;
    }
  }

  public record Sector(
      String id,
      String map,
      boolean boss,
      Double centerY,
      Vector escort,
      Map<String, Gate> gates,
      List<Population> initial,
      Map<Key, Trigger> triggers,
      List<LocationEffect> locations,
      WaveDependencies dependencies) {
    public Sector(
        String id, String map, boolean boss, Double centerY, Vector escort,
        Map<String, Gate> gates, List<Population> initial, Map<Key, Trigger> triggers,
        WaveDependencies dependencies) {
      this(id, map, boss, centerY, escort, gates, initial, triggers, List.of(), dependencies);
    }

    public Sector {
      gates = ordered(gates);
      initial = List.copyOf(initial);
      triggers = ordered(triggers);
      locations = List.copyOf(locations);
    }

    public Trigger trigger(int group, int info) {
      return triggers.get(new Key(group, info));
    }

    public boolean canStartWithWaves() {
      return canStartWithWaves(Integer.MAX_VALUE);
    }

    public boolean canStartWithWaves(int maximum) {
      for (var trigger : triggers.values()) {
        if (trigger.key().info() == 0 && trigger.condition().canStartEmpty()
            && trigger.hasCapacity(0, maximum)) {
          return true;
        }
      }
      return false;
    }
  }

  /** 原生初始帧只传序号。幂等保留异常原文本，不把无法确定的坐标灌进显式坐标帧。 */
  public record Population(
      int ordinal,
      String npc,
      String action,
      String team,
      String location,
      String sourcePosition,
      String sourceDirection,
      Point position,
      Vector direction,
      boolean repeatedTransform) {}

  public record Key(int group, int info) {}

  public record Condition(
      long delayNanos,
      long minimumNanos,
      int maximumAlive,
      String quest,
      String destroyed,
      String endDestroyed,
      String startEvent,
      int killCount,
      Set<String> killTargets,
      boolean notifyKills,
      boolean notifyDelay) {
    public Condition {
      killTargets = Set.copyOf(killTargets);
      if (killCount > 0 && killTargets.isEmpty()) {
        throw new IllegalArgumentException("Kill threshold has no authored targets");
      }
    }

    public boolean canStartEmpty() {
      return destroyed.isEmpty() && killCount == 0 && quest.isEmpty() && startEvent.isEmpty();
    }
  }

  public record Pool(double weight, List<Population> population) {
    public Pool {
      population = List.copyOf(population);
      if (!Double.isFinite(weight) || weight <= 0 || population.isEmpty()) {
        throw new IllegalArgumentException("Wave pool must have positive weight and population");
      }
    }
  }

  public record Trigger(
      Key key,
      int repeats,
      long intervalNanos,
      boolean ignoreSectorLimit,
      boolean ignoreCountSafetyLock,
      boolean withoutReplacement,
      Condition condition,
      List<Pool> pools) {
    public Trigger {
      pools = List.copyOf(pools);
      if (pools.isEmpty() || repeats < -1 || repeats == 0 || intervalNanos < 0) {
        throw new IllegalArgumentException("Invalid wave repeat/pool layout");
      }
      if (repeats < 0 && intervalNanos == 0 && condition.killCount() <= 0) {
        throw new IllegalArgumentException("Unbounded wave has no pacing condition");
      }
    }

    public boolean hasCapacity(int active, int limit) {
      if (ignoreSectorLimit || limit < 0) {
        return true;
      }
      for (Pool pool : pools) {
        if (pool.population().size() <= limit - active) {
          return true;
        }
      }
      return false;
    }
  }
}
