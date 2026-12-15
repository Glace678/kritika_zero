/*
 * 【模块职责】保存原生 StageList 声明的门、扇区、初始对象及成组增援，隔离不同版本之间的同名定义。
 * 【上游入口与下游输出】StageListReader 解码后交 StageReferences 保存；仅作双源校验，禁止替换在线 XML。
 * 【线程模型与不变量】装载期深拷贝集合并保留原有顺序；扇区末尾之后的未解释字节只记录长度和摘要。
 * 【安全修改指南（供人类与轻量 AI 阅读）】新增字段应扩充两份独立读器和语义指纹，不能把区段覆盖率当作整条覆盖率。
 */
package org.jfzr.world.stage;

import java.util.List;
import java.util.Map;

public record StageListGraph(
    String start, List<StageGraph.Link> links, Map<String, Sector> sectors,
    int decodedBytes, int remainingBytes, String sourceSha256) {
  public StageListGraph {
    links = List.copyOf(links);
    sectors = StageGraph.ordered(sectors);
    if (!sectors.containsKey(start) || decodedBytes <= 0 || remainingBytes < 0) {
      throw new IllegalArgumentException("Invalid native stage boundary or starting sector");
    }
  }

  public record Sector(
      String id, String map, boolean boss, Map<String, StageGraph.Gate> gates, List<String> startGates,
      List<Actor> initial, List<Group> groups, Details details) {
    public Sector {
      gates = StageGraph.ordered(gates);
      startGates = List.copyOf(startGates);
      initial = List.copyOf(initial);
      groups = List.copyOf(groups);
    }
  }

  public record Details(
      int fixed, int corpses, int questScenes, int fishing, int events, int specific, String mode) {}

  public record Actor(
      String npc, String action, String location, String team,
      StageGraph.Point position, StageGraph.Vector direction) {}

  public record Group(boolean flag, List<Info> entries) {
    public Group {
      entries = List.copyOf(entries);
    }
  }

  public record Info(
      int repeats, float interval, float delay, String event, boolean notifyDelay, int maxAlive,
      float minimumTime, String destroyed, int threshold, List<String> targets, String comparison,
      boolean notifyKills, String quest, String endDestroyed, List<Pool> pools, String selection, boolean flag) {
    public Info {
      targets = List.copyOf(targets);
      pools = List.copyOf(pools);
      if (repeats == 0 || repeats < -1 || interval < 0 || threshold < 0 || pools.isEmpty()) {
        throw new IllegalArgumentException("Invalid native wave condition or pool count");
      }
    }
  }

  public record Pool(float weight, List<Actor> actors) {
    public Pool {
      actors = List.copyOf(actors);
      if (weight <= 0 || actors.isEmpty()) {
        throw new IllegalArgumentException("Invalid native pool");
      }
    }
  }
}
