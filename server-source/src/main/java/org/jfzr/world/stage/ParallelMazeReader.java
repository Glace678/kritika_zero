/*
 * 【模块职责】读取两类迷宫层级、入场要求、随机品质、特殊效果与固定积分道具的真实引用链。
 * 【上游入口与下游输出】StageReferences 提供原始 ParallelMazeInfo、道具表和安全 XML 解析器；输出只读规则。
 * 【线程模型与不变量】装载期一次建立索引；保留重复权重项，不用刷怪预算或字符串尾数代替积分。
 * 【安全修改指南（供人类与轻量 AI 阅读）】更换资源版本需复查三个 XML；未证实的道具不能成为积分来源。
 */
package org.jfzr.world.stage;

import static org.jfzr.world.stage.ParallelMazeRules.*;
import static org.jfzr.world.stage.StageXml.*;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.LinkedHashMap;
import java.util.Map;
import org.w3c.dom.Element;

final class ParallelMazeReader {
  private ParallelMazeReader() {}

  static ParallelMazeRules read(Element root, Path database, StageXml xml) throws Exception {
    var ability = child(root, "AbilityInfo");
    var buffs = rows(root, "SpecialBuffIds").stream().map(row -> row.getAttribute("value")).toList();
    var points = readPoints(database, xml);
    return new ParallelMazeRules(steps(root), kinds(root), ranks(root, points),
        range(root, "NpcPopValueRange"), range(root, "NpcPopCountPerSector"),
        decimal(required(root, "NpcPopCombineRadius")), buffs, decimal(required(root, "TimeOverRewardRate")),
        integer(root, "DefaultClearStep"), integer(root, "BonusStepCount"),
        integer(ability, "WithinTimeLimitClearPoint"), integer(ability, "TimeoutClearPoint"),
        integer(ability, "MaxPointLimit"));
  }

  private static Map<Integer, Step> steps(Element root) {
    var result = new LinkedHashMap<Integer, Step>();
    for (var entry : rows(root, "StepInfos")) {
      int key = integer(entry, "key");
      var row = child(entry, "value");
      var costs = new LinkedHashMap<String, Integer>();
      for (var fee : rows(row, "RequireItems")) {
        insert(costs, required(fee, "key"), integer(fee, "value"));
      }
      insert(result, key, new Step(integer(row, "NpcLevel"), integer(row, "StageClearExp"),
          field(row, "BossItemBundleId"), Long.parseLong(required(row, "RequiredDPS")),
          Long.parseLong(required(row, "EntranceFee")), costs, bonuses(row)));
    }
    return result;
  }

  private static Map<Integer, Kind> kinds(Element root) {
    var result = new LinkedHashMap<Integer, Kind>();
    for (var entry : rows(root, "MazeTypeInfos")) {
      var row = child(entry, "value");
      insert(result, integer(entry, "key"), new Kind(range(row, "StepRange"),
          integer(row, "UpgradableAbilitySetIndex")));
    }
    return result;
  }

  private static Map<String, Rank> ranks(Element root, Map<String, Points> points) {
    var result = new LinkedHashMap<String, Rank>();
    for (var row : rows(root, "NpcRankInfos")) {
      String id = required(row, "Rank");
      String bundle = required(row, "ItemBundleId");
      insert(result, id, new Rank(id, integer(row, "PopCost"), integer(row, "PopProbability"),
          range(row, "SpecialBuffCount"), decimal(required(row, "SpecialBuffProbability")),
          bundle, points.get(bundle), bonuses(row)));
    }
    return result;
  }

  private static Map<String, Double> bonuses(Element row) {
    var result = new LinkedHashMap<String, Double>();
    for (var entry : rows(row, "NpcStatusBonus")) {
      insert(result, required(entry, "key"), decimal(required(entry, "value")));
    }
    return result;
  }

  private static Range range(Element element, String name) {
    var parts = components(required(element, name));
    if (parts.length != 2 || parts[0] != (int) parts[0] || parts[1] != (int) parts[1]) {
      throw new IllegalArgumentException("Invalid maze integer pair: " + name);
    }
    return new Range((int) parts[0], (int) parts[1]);
  }

  private static int integer(Element element, String name) {
    return Integer.parseInt(required(element, name));
  }

  private static <K, V> void insert(Map<K, V> map, K key, V value) {
    if (map.putIfAbsent(key, value) != null) {
      throw new IllegalArgumentException("Duplicate maze entry: " + key);
    }
  }

  private static Map<String, Points> readPoints(Path database, StageXml parser) throws Exception {
    var bundles = database.resolve("Item/ItemBundleDropInfo.xml");
    var items = database.resolve("Item/Consume_CN.xml");
    if (!Files.isRegularFile(bundles) || !Files.isRegularFile(items)) {
      return Map.of();
    }
    var itemPoints = verifiedPoints(parser.parse(items).root());
    var result = new LinkedHashMap<String, Points>();
    for (var row : children(parser.parse(bundles).root(), "item")) {
      var drop = child(row, "ItemDrop");
      var guaranteed = rows(drop, "SurelyDropItems");
      if (guaranteed.size() != 1) {
        continue;
      }
      String item = field(guaranteed.getFirst(), "ItemId");
      if (!itemPoints.containsKey(item)) {
        continue;
      }
      if (integer(drop, "DropCount") == 1 && decimal(required(drop, "DropNothingProbability")) == 0
          && rows(drop, "RandomlyDropItemTable").isEmpty()) {
        String id = required(row, "Id");
        insert(result, id, new Points(id, item, itemPoints.get(item)));
      }
    }
    return result;
  }

  private static Map<String, Integer> verifiedPoints(Element root) {
    var result = new LinkedHashMap<String, Integer>();
    for (var row : children(root, "item")) {
      var use = child(row, "UsableInfo");
      if (!"PARALLEL_MAZE_POINT".equals(field(use, "UseEffect"))
          || !flag(row, "AutoPickUp") || !flag(row, "AutoUseWhenPickUp")) {
        continue;
      }
      for (var entry : rows(use, "Params")) {
        if ("Value".equals(field(entry, "key"))) {
          insert(result, required(row, "Id"), integer(entry, "value"));
        }
      }
    }
    return result;
  }
}
