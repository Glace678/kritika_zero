/*
 * 【模块职责】把启用任务编成 AND/OR 前置图，分清未解析的引用和真正卡在图外的节点。
 * 【上游入口与下游输出】读 QuestXmlCorpus 或 quest_rule_definition，向任务诊断与演出检索提供不可变节点。
 * 【线程模型与不变量】启动/离线构图；前置可达不等于角色能接取、已通关或可领奖。
 * 【安全修改指南（供人类与轻量 AI 阅读）】改动前置语义后跑 QuestCorpusRegression 的环、混合条件与缺失分支用例。
 */
package org.jfzr.world.quest;

import java.sql.Connection;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;
import org.jfzr.data.dao.QuestRulesDao;
import org.jfzr.protocol.SdbSectorReader;

public final class UniversalQuestUniverse {
  public record Prerequisites(Set<String> all, Set<String> any) {
    public Prerequisites {
      all = Set.copyOf(all);
      any = Set.copyOf(any);
    }

    public boolean satisfiedBy(Set<String> history) {
      return history.containsAll(all) && (any.isEmpty() || any.stream().anyMatch(history::contains));
    }

    Set<String> union() {
      var parents = new LinkedHashSet<>(all);
      parents.addAll(any);
      return parents;
    }
  }

  public record Node(
      QuestRulesDao.Rule rule,
      Prerequisites prerequisites,
      Set<String> classes,
      double minimum,
      double maximum,
      Map<String, Long> items) {
    public Node {
      classes = Set.copyOf(classes);
      items = Map.copyOf(items);
    }

    static Node of(QuestRulesDao.Rule rule) {
      var accept = rule.accept();
      var all = Set.copyOf(accept.child("PrecedingQuests").strings());
      var any = Set.copyOf(accept.child("PrecedingQuestsTypeOr").strings());
      var classes = Set.copyOf(accept.child("Classes").strings());
      double[] limits = {Double.NEGATIVE_INFINITY, Double.POSITIVE_INFINITY};
      if (!accept.value("Level").isBlank()) {
        limits = SdbSectorReader.parseVec(accept.value("Level"));
        if (limits == null || limits.length != 2 || limits[1] < limits[0]) {
          throw new IllegalArgumentException("Invalid acceptance bounds for " + rule.id());
        }
      }
      var items = new LinkedHashMap<String, Long>();
      for (var entry : rule.complete().child("Items").children()) {
        String key = entry.value("key");
        long count = entry.number("value", -1);
        if (key.isBlank() || count <= 0 || items.putIfAbsent(key, count) != null) {
          throw new IllegalArgumentException("Invalid collection requirement for " + rule.id());
        }
      }
      return new Node(rule, new Prerequisites(all, any), classes, limits[0], limits[1], items);
    }
  }

  public record Reachability(Set<String> reached, Set<String> blocked, Set<String> missing) {
    public Reachability {
      reached = Set.copyOf(reached);
      blocked = Set.copyOf(blocked);
      missing = Set.copyOf(missing);
    }
  }

  private final Map<String, Node> nodes;
  private final Reachability analysis;

  private UniversalQuestUniverse(Map<String, Node> nodes) {
    this.nodes = Map.copyOf(nodes);
    var gates = new LinkedHashMap<String, Prerequisites>();
    nodes.forEach((id, node) -> gates.put(id, node.prerequisites()));
    this.analysis = analyze(gates);
  }

  public Map<String, Node> nodes() {
    return nodes;
  }

  public Reachability analysis() {
    return analysis;
  }

  public static UniversalQuestUniverse from(QuestXmlCorpus.Snapshot catalog) {
    var nodes = new LinkedHashMap<String, Node>();
    catalog.enabled().forEach((id, definition) -> nodes.put(id, Node.of(definition.rule())));
    return new UniversalQuestUniverse(nodes);
  }

  public static UniversalQuestUniverse read(Connection connection) throws Exception {
    var nodes = new LinkedHashMap<String, Node>();
    String sql = "SELECT quest_id, category, level, definition_xml FROM quest_rule_definition ORDER BY quest_id";
    try (var query = connection.createStatement(); var rows = query.executeQuery(sql)) {
      while (rows.next()) {
        String id = rows.getString(1);
        String category = rows.getString(2);
        int level = rows.getInt(3);
        var value = QuestRulesDao.parse(rows.getString(4));
        if (!id.equals(value.value("Id")) || !category.equals(value.value("Category"))
            || level != value.number("Level", 1)) {
          throw new IllegalStateException("Quest definition differs from its row: " + id);
        }
        var rule = new QuestRulesDao.Rule(id, category, level, value);
        if (nodes.putIfAbsent(id, Node.of(rule)) != null) {
          throw new IllegalStateException("Repeated quest row: " + id);
        }
      }
    }
    if (nodes.isEmpty()) {
      throw new IllegalStateException("Quest catalog is empty");
    }
    return new UniversalQuestUniverse(nodes);
  }

  // Least fixed point, never optimistic: a cycle cannot supply its own first prerequisite.
  public static Reachability analyze(Map<String, Prerequisites> gates) {
    var dependents = new HashMap<String, List<String>>();
    var missing = new TreeSet<String>();
    var pending = new ArrayDeque<String>();
    var reached = new LinkedHashSet<String>();
    for (var entry : gates.entrySet()) {
      Set<String> parents = entry.getValue().union();
      if (parents.isEmpty()) {
        pending.add(entry.getKey());
      }
      for (String parent : parents) {
        if (!gates.containsKey(parent)) {
          missing.add(parent);
        }
        dependents.computeIfAbsent(parent, ignored -> new ArrayList<>()).add(entry.getKey());
      }
    }
    while (!pending.isEmpty()) {
      String id = pending.remove();
      if (!reached.add(id)) {
        continue;
      }
      for (String dependent : dependents.getOrDefault(id, List.of())) {
        if (!reached.contains(dependent) && gates.get(dependent).satisfiedBy(reached)) {
          pending.add(dependent);
        }
      }
    }
    var blocked = new TreeSet<>(gates.keySet());
    blocked.removeAll(reached);
    return new Reachability(reached, blocked, missing);
  }
}
