// 【模块职责】从明文配置读取混沌塔层级、候选房间、奖励和增益。
// 【上游入口与下游输出】ChaosTower.plan 在按资源目录缓存前调用，接收不可变 Plan。
// 【线程模型与不变量】不持有玩家、副本或随机源；解析失败不发布半成品。
// 【安全修改指南（供人类与轻量 AI 阅读）】逐层比对倍率、奖励与候选池顺序；不改原塔的玩法数值。

package org.jfzr.combat;

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Collection;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import org.jfzr.combat.ChaosTower.Floor;
import org.jfzr.combat.ChaosTower.Plan;
import org.jfzr.combat.ChaosTower.Source;
import org.w3c.dom.Element;
import static org.jfzr.combat.ChaosTower.ID;

final class ChaosTowerPlanFiles {
  private ChaosTowerPlanFiles() {}

  static Plan readPlan(Path path) {
    try {
      Element cfg =
          CombatXml.child(
              CombatXml.load(path.resolve("Common/Database/ChaosTowerInfo_CN.xml")),
              "ChaosTowerInfo");
      if (!ID.equals(CombatXml.val(cfg, "StageId"))
          || !Boolean.parseBoolean(CombatXml.val(cfg, "Enable"))) {
        throw new IllegalArgumentException("disabled tower");
      }

      int level = Integer.parseInt(CombatXml.val(cfg, "NpcLevel"));
      var pool = new ArrayList<Source>();
      for (var it : CombatXml.children(CombatXml.child(cfg, "CandidateStageInfos"), "item")) {
        pool.add(new Source(CombatXml.val(it, "key"), CombatXml.val(it, "value")));
      }

      Map<Integer, List<Floor>> routes = readRoutes(cfg);
      Map<String, List<TowerSettlement.Reward>> rewards = readRewards(cfg);
      if (pool.isEmpty()
          || level < 1
          || routes.values().stream()
              .flatMap(Collection::stream)
              .anyMatch(inputFloor -> !rewards.containsKey(inputFloor.reward()))) {
        throw new IllegalArgumentException("Incomplete CN tower reward or geometry data");
      }

      return new Plan(
          level,
          List.copyOf(pool),
          Map.copyOf(routes),
          new TowerBuffs(path, cfg),
          Map.copyOf(rewards));
    } catch (Exception failure) {
      throw new IllegalStateException("Invalid ChaosTowerInfo_CN.xml", failure);
    }
  }

  private static Map<Integer, List<Floor>> readRoutes(Element cfg) {
    Map<Integer, List<Floor>> routes = new HashMap<>();
    for (var tier : CombatXml.children(CombatXml.child(cfg, "FloorInfos"), "item")) {
      List<Floor> levels = parseFloors(tier);
      routes.put(Integer.valueOf(CombatXml.val(tier, "key")), List.copyOf(levels));
    }
    return routes;
  }

  private static List<Floor> parseFloors(Element tier) {
    List<Floor> levels = new ArrayList<>();
    for (var it : CombatXml.children(CombatXml.child(tier, "value"), "item")) {
      if (Integer.parseInt(CombatXml.val(it, "key")) != levels.size() + 1) {
        throw new IllegalArgumentException("nonconsecutive floor");
      }

      var currentFloor = parseFloor(CombatXml.child(it, "value"));
      levels.add(currentFloor);
    }
    if (levels.size() != 20) {
      throw new IllegalArgumentException("incomplete tower");
    }
    return levels;
  }

  private static Floor parseFloor(Element element) {
    Map<String, Double> mods = new HashMap<>();
    for (var mod : CombatXml.children(CombatXml.child(element, "NpcStatusBonus"), "item")) {
      mods.put(CombatXml.val(mod, "key"), Double.valueOf(CombatXml.val(mod, "value")));
    }

    var currentFloor =
        new Floor(
            mods.getOrDefault("AttackPower", 1d),
            mods.getOrDefault("MaxHp", 1d),
            mods.getOrDefault("DamageMinusRate", 0d),
            CombatXml.val(element, "RewardId"));
    if (!Double.isFinite(currentFloor.hp())
        || !Double.isFinite(currentFloor.attack())
        || !Double.isFinite(currentFloor.reduction())
        || currentFloor.hp() <= 0
        || currentFloor.attack() <= 0
        || currentFloor.reduction() < 0.0
        || currentFloor.reduction() > 1.0
        || currentFloor.reward().isBlank()) {
      throw new IllegalArgumentException("invalid tower floor");
    }
    return currentFloor;
  }

  private static Map<String, List<TowerSettlement.Reward>> readRewards(Element cfg) {
    Map<String, List<TowerSettlement.Reward>> rewards = new HashMap<>();
    for (var definition : CombatXml.children(CombatXml.child(cfg, "RewardTable"), "item")) {
      var rs = new ArrayList<TowerSettlement.Reward>();
      for (var item : CombatXml.children(CombatXml.child(definition, "value"), "item")) {
        String id = CombatXml.val(item, "key");
        int count = Integer.parseInt(CombatXml.val(item, "value"));
        if (id.isBlank() || count < 1) {
          throw new IllegalArgumentException("Invalid tower reward");
        }

        rs.add(new TowerSettlement.Reward(id, count));
      }
      if (!rs.isEmpty()) {
        rewards.put(CombatXml.val(definition, "key"), List.copyOf(rs));
      }
    }
    return rewards;
  }
}
