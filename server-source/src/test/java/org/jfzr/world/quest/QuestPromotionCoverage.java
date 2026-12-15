/*
 * 【模块职责】逐条核实 XML 与 QuestList 中显式转职边、职业模板及本地导师关联，不推断实机可达。
 * 【上游入口与下游输出】QuestCorpusRegression 提供静态只读连接、任务目录与 Sdb；仅输出计数和缺失键。
 * 【线程模型与不变量】单线程离线；不创建角色、不执行转职、不发奖励，不把模板别名当作精确匹配。
 * 【安全修改指南（供人类与轻量 AI 阅读）】若变动转职条件，请复查 CharacterPromotionDao 和三个静态表。
 */
package org.jfzr.world.quest;

import static org.jfzr.world.quest.QuestCorpusRegression.require;

import java.nio.file.Path;
import java.sql.Connection;
import java.sql.SQLException;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.TreeSet;
import org.jfzr.data.dao.QuestRulesDao.Rule;

final class QuestPromotionCoverage {
  private record Profession(int type, String family, boolean creatable) {}

  private record Edge(String source, String target, List<String> stages, String teacher) {}

  private QuestPromotionCoverage() {}

  static void verify(Connection seed, QuestXmlCorpus.Snapshot xml, Path sdb) throws Exception {
    var classes = classes(seed);
    var templates = templates(seed, classes);
    var promotions = edges(xml, QuestSdbRules.read(sdb));
    var targets = new TreeSet<String>();
    var mismatches = new TreeSet<String>();
    for (var edge : promotions.values()) {
      var before = classes.get(edge.source());
      var after = classes.get(edge.target());
      require(before != null && before.creatable() && after != null, "Missing promotion class");
      require(before.family().equals(after.family()) && before.type() != after.type(), "Family");
      require(targets.add(edge.target()), "Duplicate promotion target");
      require(templates.containsKey(edge.source()), "No base template");
      if (!templates.get(edge.source()).contains(edge.target())) {
        mismatches.add(edge.target());
      }
    }
    var missing = new TreeSet<>(classes.keySet());
    missing.removeAll(templates.keySet());
    missing.removeAll(targets);
    require(templates.get("F_SCYTHE_00").contains("F_SCYTHE_02"), "Template list changed");
    require(missing.equals(Set.of("F_SCYTHE_02")), "Review explicit class coverage");
    require(mismatches.equals(Set.of("DARKSTALKER", "ICEMAGICIAN")), "Unmatched template spellings");
    var unmapped = mentors(seed, promotions);
    System.out.printf("promotionClasses=%d templates=%d promotionEdges=%d missingExplicitTarget=%s",
        classes.size(), templates.size(), promotions.size(), String.join(",", missing));
    System.out.printf(" templateTargetSpellingMismatch=%s missingLocalNpc=%s sourceOnly=true%n",
        String.join(",", mismatches), String.join(",", unmapped));
  }

  private static Map<String, Profession> classes(Connection seed) throws SQLException {
    var result = new TreeMap<String, Profession>();
    var numbers = new TreeSet<Integer>();
    String sql = "SELECT Id,ClassType,ActionListId,IsCreateableClass FROM ClassInfo";
    try (var statement = seed.createStatement(); var rows = statement.executeQuery(sql)) {
      while (rows.next()) {
        int type = rows.getInt(2);
        var item = new Profession(type, rows.getString(3), Boolean.parseBoolean(rows.getString(4)));
        require(type >= 1 && type <= 32 && numbers.add(type), "ClassType");
        require(result.put(rows.getString(1), item) == null, "Duplicate ClassInfo");
      }
    }
    require(result.size() == 32, "ClassInfo coverage");
    return result;
  }

  private static Map<String, Set<String>> templates(Connection seed, Map<String, Profession> classes)
      throws SQLException {
    var result = new TreeMap<String, Set<String>>();
    String sql = "SELECT class_code,class_type,promotions FROM class_template";
    try (var statement = seed.createStatement(); var rows = statement.executeQuery(sql)) {
      while (rows.next()) {
        String key = rows.getString(1);
        var entry = classes.get(key);
        require(entry != null && entry.type() == rows.getInt(2) && entry.creatable(), "Base class");
        String list = rows.getString(3);
        Set<String> targets = list.isEmpty() ? Set.of() : Set.of(list.split(";", -1));
        require(result.put(key, targets) == null, "Duplicate template");
      }
    }
    require(result.size() == 12, "Class template coverage");
    require(result.get("MAGICGUNNER").equals(Set.of("DARK_STALKER", "ARCHITECT", "ICE_MAGICIAN")),
        "Review template spellings");
    return result;
  }

  private static Map<String, Edge> edges(QuestXmlCorpus.Snapshot xml, Map<String, QuestSdbRules.Entry> binary) {
    var result = new TreeMap<String, Edge>();
    var found = new TreeSet<String>();
    binary.forEach((id, row) -> {
      require(row.body().acceptance().changeClass().isBlank(), "Sdb accept transition " + id);
      if (!row.body().submission().changeClass().isBlank()) {
        found.add(id);
      }
    });
    for (var definition : xml.enabled().values()) {
      Rule rule = definition.rule();
      require(rule.reward("ACCEPT").value("ChangeClass").isBlank(), "XML accept transition " + rule.id());
      String target = rule.reward("COMPLETE").value("ChangeClass");
      if (!target.isBlank()) {
        result.put(rule.id(), compare(rule, target, binary.get(rule.id())));
      }
    }
    require(result.size() == 19 && found.equals(result.keySet()), "XML/Sdb promotion identity set");
    return result;
  }

  private static Edge compare(Rule rule, String target, QuestSdbRules.Entry row) {
    var source = rule.accept().child("Classes").strings();
    var stages = rule.root().child("StageIds").strings();
    String teacher = rule.root().value("CompleteNpc");
    require(row != null && target.equals(row.body().submission().changeClass()), "Promotion " + rule.id());
    require(source.size() == 1 && source.equals(rule.complete().child("Classes").strings()), "XML classes");
    require(source.equals(row.acceptance().classes()), "Sdb acceptance classes");
    require(source.equals(row.body().completion().classes()), "Sdb completion classes");
    require(!stages.isEmpty() && stages.equals(row.header().stages()), "Promotion stages");
    require(!teacher.isBlank() && teacher.equals(rule.root().value("AcceptNpc")), "XML teacher");
    require(teacher.equals(row.header().completeNpc()) && teacher.equals(row.header().acceptNpc()), "Teacher");
    return new Edge(source.getFirst(), target, stages, teacher);
  }

  private static Set<String> mentors(Connection seed, Map<String, Edge> promotions) throws SQLException {
    var missing = new TreeSet<>(promotions.keySet());
    String sql = "SELECT quest_id,stage_id,npc_id FROM promotion_local_npc";
    try (var statement = seed.createStatement(); var rows = statement.executeQuery(sql)) {
      while (rows.next()) {
        String id = rows.getString(1);
        var edge = promotions.get(id);
        require(missing.remove(id), "Unexpected mentor association " + id);
        require(edge.stages().contains(rows.getString(2)) && edge.teacher().equals(rows.getString(3)), id);
      }
    }
    require(missing.size() == 3 && missing.stream().allMatch(id -> promotions.get(id).source().equals("MONK")),
        "Review local mentor mappings");
    return missing;
  }
}
