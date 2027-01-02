/* 【模块职责】以原生组号、子序号重建增援依赖，按真实字段比对 XML 的条件、权重、变换和行动。
 * 【上游入口与下游输出】StageReferences 收录原生扇区并暴露查询；判定只说明双源语义一致，不替代在线 XML。
 * 【线程模型与不变量】启动构建，只读快照；相同名称、空集或仅 NPC 顺序相同均不能替代单项字段比对。
 * 【安全修改指南（供人类与轻量 AI 阅读）】新增模式先证实枚举和默认值，保留未知差异；跑 StageListRegression。
 */

package org.jfzr.world.stage;

import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;

public record StageListWaves(
    Map<StageGraph.Key, StageListGraph.Info> infos,
    List<Boolean> ignoreSafety,
    WaveDependencies dependencies) {
  private static final StageListWaves NO_GROUPS =
      new StageListWaves(Map.of(), List.of(), WaveDependencies.EMPTY);

  public StageListWaves {
    infos = StageGraph.ordered(infos);
    ignoreSafety = List.copyOf(ignoreSafety);
    Objects.requireNonNull(dependencies, "dependencies");
    for (var key : infos.keySet()) {
      if (key == null || key.group() < 0 || key.group() >= ignoreSafety.size()) {
        throw new IllegalArgumentException(
            "StageListWaves group out of bounds for ignoreSafety: " + key);
      }
    }
  }

  static StageListWaves compile(StageListGraph.Sector area) {
    var groups = area.groups();
    if (groups.isEmpty()) {
      return NO_GROUPS;
    }
    // 有组但组内为空时仍要保留每个组的安全标记。
    var rows = new LinkedHashMap<StageGraph.Key, StageListGraph.Info>();
    for (int group = 0; group < groups.size(); group++) {
      var entries = groups.get(group).entries();
      for (int index = 0; index < entries.size(); index++) {
        rows.put(new StageGraph.Key(group, index), entries.get(index));
      }
    }
    var flags = groups.stream().map(StageListGraph.Group::flag).toList();
    return new StageListWaves(rows, flags, WaveDependencies.nativeRows(area.initial(), rows));
  }

  public boolean matches(StageGraph.Trigger xml) {
    return matchesProjection(xml) && xml.pools().stream()
        .flatMap(pool -> pool.population().stream()).noneMatch(StageGraph.Population::repeatedTransform);
  }

  boolean matchesProjection(StageGraph.Trigger xml) {
    if (xml == null) {
      return false;
    }
    var row = infos.get(xml.key());
    if (row == null || row.repeats() != xml.repeats() || !seconds(row.interval(), xml.intervalNanos())
        || ignoreSafety.get(xml.key().group()) != xml.ignoreCountSafetyLock()
        || row.flag() != xml.ignoreSectorLimit()
        || !row.selection().equals(xml.withoutReplacement() ? "RANDOM_NOT_DUPLICATION" : "")
        || !condition(row, xml.condition()) || row.pools().size() != xml.pools().size()) {
      return false;
    }
    for (int i = 0; i < row.pools().size(); i++) {
      if (!matches(row.pools().get(i), xml.pools().get(i))) {
        return false;
      }
    }
    return true;
  }

  private static boolean condition(StageListGraph.Info row, StageGraph.Condition rule) {
    return row.maxAlive() == rule.maximumAlive() && row.threshold() == rule.killCount()
        && row.comparison().equals(rule.killCount() > 0 ? "MULTIPLE" : "GREATER_EQUAL")
        && row.targets().size() == rule.killTargets().size()
        && new HashSet<>(row.targets()).equals(rule.killTargets())
        && row.destroyed().equals(rule.destroyed()) && row.endDestroyed().equals(rule.endDestroyed())
        && row.notifyDelay() == rule.notifyDelay() && row.notifyKills() == rule.notifyKills()
        && row.quest().equals(rule.quest())
        && row.event().equals(rule.startEvent().isEmpty() ? "NONE" : rule.startEvent())
        && seconds(row.delay(), rule.delayNanos()) && seconds(row.minimumTime(), rule.minimumNanos());
  }

  private static boolean seconds(float original, long nanos) {
    return (original == -1 && nanos == 0)
        || (original >= 0 && original == (float) (nanos / 1_000_000_000d));
  }

  private static boolean matches(StageListGraph.Pool pool, StageGraph.Pool xml) {
    if (pool.weight() != (float) xml.weight() || pool.actors().size() != xml.population().size()) {
      return false;
    }
    for (int i = 0; i < pool.actors().size(); i++) {
      if (!actor(pool.actors().get(i), xml.population().get(i))) {
        return false;
      }
    }
    return true;
  }

  private static boolean actor(StageListGraph.Actor row, StageGraph.Population xml) {
    if (xml.position() == null) {
      return false;
    }
    return row.npc().equals(xml.npc()) && row.action().equals(xml.action())
        && row.team().equals(xml.team()) && row.location().equals(xml.location())
        && row.position().x() == (float) xml.position().x()
        && row.position().z() == (float) xml.position().z()
        && row.direction().x() == (float) xml.direction().x()
        && row.direction().y() == (float) xml.direction().y()
        && row.direction().z() == (float) xml.direction().z();
  }
}
