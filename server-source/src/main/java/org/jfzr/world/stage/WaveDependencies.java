/* 【模块职责】把扇区内初始怪和每个抽选池的生产者编译成分层触发图；分开标识潜在外部来源和纯环。
 * 【上游入口与下游输出】StageGraphReader 输入原始生成表；给运行态与审计提供依赖顺序、缺失 ID 和环内节点。
 * 【线程模型与不变量】启动时构图；上一层生产的 ID 才可支撑下一层，不把同一波的产物作为自己的前提。
 * 【安全修改指南（供人类与轻量 AI 阅读）】依赖可达仅代表存在候选，运行中仍须核对真实死亡；跑 StageWaveRegression。
 */

package org.jfzr.world.stage;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.jfzr.world.stage.StageGraph.Key;
import org.jfzr.world.stage.StageGraph.Population;
import org.jfzr.world.stage.StageGraph.Trigger;

public record WaveDependencies(
    List<List<Key>> layers,
    List<Edge> edges,
    Set<Key> blocked,
    Set<String> missingDestroyedIds,
    Set<String> missingKillIds) {
  static final WaveDependencies EMPTY =
      new WaveDependencies(List.of(), List.of(), Set.of(), Set.of(), Set.of());

  public enum Source { INITIAL, LOCATION, WAVE, SEQUENCE, EXTERNAL }

  private record Rule(Key key, String destroyed, int killCount, Set<String> killTargets, List<String> actors) {}

  public record Edge(Source source, Key producer, Key consumer, String npc, boolean killCounter) {}

  public WaveDependencies {
    layers = layers.stream().map(List::copyOf).toList();
    edges = List.copyOf(edges);
    blocked = Set.copyOf(blocked);
    missingDestroyedIds = Set.copyOf(missingDestroyedIds);
    missingKillIds = Set.copyOf(missingKillIds);
  }

  static WaveDependencies build(List<Population> initial, Map<Key, Trigger> triggers) {
    return build(initial, triggers, List.of());
  }

  static WaveDependencies build(
      List<Population> initial, Map<Key, Trigger> triggers, List<StageGraph.LocationEffect> locations) {
    if (triggers.isEmpty()) {
      return EMPTY;
    }
    var known = new LinkedHashMap<String, Key>();
    initial.forEach(pop -> known.put(pop.npc(), null));
    var conditional = new LinkedHashSet<String>();
    for (var location : locations) {
      for (var actor : location.actors()) {
        if (!known.containsKey(actor.npc())) {
          conditional.add(actor.npc());
          known.put(actor.npc(), null);
        }
      }
    }
    var rules = new LinkedHashMap<Key, Rule>();
    for (var trigger : triggers.values()) {
      var actors = trigger.pools().stream().flatMap(pool -> pool.population().stream())
          .map(Population::npc).toList();
      var value = trigger.condition();
      rules.put(trigger.key(), new Rule(trigger.key(), value.destroyed(), value.killCount(),
          value.killTargets(), actors));
    }
    return compose(known, conditional, rules);
  }

  static WaveDependencies nativeRows(
      List<StageListGraph.Actor> initial, Map<Key, StageListGraph.Info> infos) {
    if (infos.isEmpty()) {
      return EMPTY;
    }
    var known = new LinkedHashMap<String, Key>();
    initial.forEach(actor -> known.put(actor.npc(), null));
    var rules = new LinkedHashMap<Key, Rule>();
    for (var item : infos.entrySet()) {
      var info = item.getValue();
      var actors = info.pools().stream().flatMap(pool -> pool.actors().stream())
          .map(StageListGraph.Actor::npc).toList();
      rules.put(item.getKey(), new Rule(item.getKey(), info.destroyed(), info.threshold(),
          Set.copyOf(info.targets()), actors));
    }
    return compose(known, Set.of(), rules);
  }

  private static WaveDependencies compose(
      Map<String, Key> known, Set<String> conditional, Map<Key, Rule> triggers) {
    var all = new LinkedHashSet<>(known.keySet());
    triggers.values().forEach(trigger -> all.addAll(trigger.actors()));
    var missing = new LinkedHashSet<String>();
    var killMissing = new LinkedHashSet<String>();
    for (var condition : triggers.values()) {
      if (!condition.destroyed().isEmpty() && !all.contains(condition.destroyed())) {
        missing.add(condition.destroyed());
      }
      for (String id : condition.killTargets()) {
        if (!all.contains(id)) {
          killMissing.add(id);
        }
      }
    }
    var pending = new LinkedHashMap<>(triggers);
    var layers = new ArrayList<List<Key>>();
    var edges = new ArrayList<Edge>();
    while (!pending.isEmpty()) {
      var layer = readyLayer(pending, triggers, known);
      if (layer.isEmpty()) {
        break;
      }
      layers.add(linkLayer(layer, known, conditional, edges));
      // All edges refer to the previous layer's known actors, before publishing this layer.
      for (var trigger : layer) {
        publishActors(known, trigger);
        pending.remove(trigger.key());
      }
    }
    pending.values().forEach(trigger -> link(known, conditional, edges, trigger));
    return new WaveDependencies(layers, edges, pending.keySet(), missing, killMissing);
  }

  private static List<Rule> readyLayer(
      Map<Key, Rule> pending, Map<Key, Rule> triggers, Map<String, Key> known) {
    var layer = new ArrayList<Rule>();
    for (var rule : pending.values()) {
      if (ordered(rule.key(), pending, triggers) && reachable(rule, known)) {
        layer.add(rule);
      }
    }
    return layer;
  }

  private static List<Key> linkLayer(
      List<Rule> layer, Map<String, Key> known, Set<String> conditional, List<Edge> edges) {
    var keys = new ArrayList<Key>(layer.size());
    for (var trigger : layer) {
      keys.add(trigger.key());
      link(known, conditional, edges, trigger);
    }
    return keys;
  }

  private static void publishActors(Map<String, Key> known, Rule trigger) {
    for (String id : trigger.actors()) {
      // An initial or conditional actor is deliberately recorded with a null producer.
      if (!known.containsKey(id)) {
        known.put(id, trigger.key());
      }
    }
  }

  private static boolean ordered(Key key, Map<Key, Rule> pending, Map<Key, Rule> complete) {
    if (key.info() == 0) {
      return true;
    }
    Key previous = new Key(key.group(), key.info() - 1);
    return complete.containsKey(previous) && !pending.containsKey(previous);
  }

  private static boolean reachable(Rule condition, Map<String, Key> known) {
    if (!condition.destroyed().isEmpty() && !known.containsKey(condition.destroyed())) {
      return false;
    }
    return condition.killCount() <= 0 || condition.killTargets().stream().anyMatch(known::containsKey);
  }

  private static void link(
      Map<String, Key> known, Set<String> conditional, List<Edge> edges, Rule trigger) {
    var key = trigger.key();
    if (key.info() > 0) {
      var previous = new Key(key.group(), key.info() - 1);
      edges.add(new Edge(Source.SEQUENCE, previous, key, "", false));
    }
    if (!trigger.destroyed().isEmpty()) {
      edges.add(edge(known, conditional, trigger.key(), trigger.destroyed(), false));
    }
    for (var id : trigger.killTargets()) {
      edges.add(edge(known, conditional, trigger.key(), id, true));
    }
  }

  private static Edge edge(
      Map<String, Key> known, Set<String> conditional, Key target, String npc, boolean kill) {
    if (conditional.contains(npc)) {
      return new Edge(Source.LOCATION, null, target, npc, kill);
    }
    if (!known.containsKey(npc)) {
      return new Edge(Source.EXTERNAL, null, target, npc, kill);
    }
    Key producer = known.get(npc);
    return new Edge(producer == null ? Source.INITIAL : Source.WAVE, producer, target, npc, kill);
  }
}
