/*
 * 【模块职责】只读核验全任务的嵌套条件树并通过正式 QuestRuntimeDao 验证难度边界。
 * 【上游入口与下游输出】读取 QuestXmlCorpus 与静态空种子；输出分区摘要、条件计数与难度判定摘要。
 * 【线程模型与不变量】单线程、immutable 和 query_only；不创建角色、任务、库存、许可或完成记录。
 * 【安全修改指南（供人类与轻量 AI 阅读）】用 zenith_quest_predicates.py 交叉复验；解析成功不等于条件可被游戏推进。
 */
package org.jfzr.world.quest;

import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.sql.Connection;
import java.sql.DriverManager;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.NavigableSet;
import java.util.Set;
import java.util.TreeMap;
import java.util.TreeSet;
import org.jfzr.data.dao.QuestRulesDao;
import org.jfzr.data.dao.QuestRuntimeDao;

public final class QuestPredicateRegression {
  private static final List<String> SECTIONS =
      List.of("AcceptCondition", "CompleteCondition", "QuestItemDropInfos");

  private final Map<String, Integer> limits = new TreeMap<>();
  private final NavigableSet<Integer> values = new TreeSet<>();
  private final Map<String, Integer> shapes = new TreeMap<>();
  private final MessageDigest checks;
  private int accepted;
  private int denied;

  private QuestPredicateRegression(Connection db) throws Exception {
    checks = MessageDigest.getInstance("SHA-256");
    try (var query = db.createStatement();
        var rows = query.executeQuery("SELECT name,wire_value FROM stage_difficulty_enum ORDER BY name")) {
      while (rows.next()) {
        int code = rows.getInt(2);
        check(!rows.wasNull() && values.add(code), "Missing or ambiguous difficulty value");
        check(limits.put(rows.getString(1), code) == null, "Repeated difficulty name");
      }
    }
    check(!values.isEmpty() && values.first() == 0, "Missing base difficulty");
  }

  public static void main(String[] args) throws Exception {
    check(args.length == 3, "Expected Resource, static-only.db and surface exclusion IDs");
    Path root = Path.of(args[0]).toRealPath().resolve("Common/Database");
    Path seed = Path.of(args[1]).toRealPath();
    check(seed.getFileName().toString().equals("static-only.db"), "Only an empty seed is allowed");
    var catalog = QuestXmlCorpus.read(root);
    check(catalog.sources().size() == 22, "Unexpected file count");
    try (var db = DriverManager.getConnection("jdbc:sqlite:" + seed.toUri().toASCIIString()
        + "?mode=ro&immutable=1"); var statement = db.createStatement()) {
      statement.execute("PRAGMA query_only=ON");
      try (var query = statement.executeQuery("PRAGMA query_only")) {
        check(query.next() && query.getInt(1) == 1, "Seed is not read only");
      }
      try (var query = statement.executeQuery("SELECT COUNT(*) FROM quest_rule_definition")) {
        check(query.next() && query.getLong(1) == catalog.enabled().size(), "Stored rule count mismatch");
      }
      new QuestPredicateRegression(db).run(db, catalog);
      topology(catalog, Set.of(args[2].split(",", -1)));
      try (var query = statement.executeQuery("SELECT total_changes()")) {
        check(query.next() && query.getLong(1) == 0, "Unexpected changes");
      }
    }
  }

  private void run(Connection db, QuestXmlCorpus.Snapshot catalog) throws Exception {
    var rules = new TreeMap<>(catalog.enabled());
    for (var entry : rules.entrySet()) {
      var stored = QuestRulesDao.find(db, entry.getKey());
      check(entry.getValue().rule().equals(stored), "Stored rule differs from active XML: " + entry.getKey());
      verifyDifficulty(db, stored);
      observe(stored);
    }
    for (String label : SECTIONS) {
      section(label, rules);
    }
    for (var row : shapes.entrySet()) {
      System.out.printf("conditionShape=%s count=%d%n", row.getKey(), row.getValue());
    }
    System.out.printf("conditionRules=%d enumSize=%d accepts=%d denies=%d matrix=%s%n",
        rules.size(), values.size(), accepted, denied, HexFormat.of().formatHex(checks.digest()));
  }

  private static void topology(QuestXmlCorpus.Snapshot catalog, Set<String> surface) throws Exception {
    var graph = UniversalQuestUniverse.from(catalog);
    var gates = new TreeMap<String, UniversalQuestUniverse.Prerequisites>();
    var ignoredCounters = new TreeSet<String>();
    var composite = new TreeSet<String>();
    for (var row : graph.nodes().entrySet()) {
      String id = row.getKey();
      gates.put(id, row.getValue().prerequisites());
      for (var npc : row.getValue().rule().complete().child("NpcConditions").children()) {
        String type = npc.value("Type");
        if ((type.isBlank() || type.equals("NONE"))
            && (npc.number("Value", 0) > 0 || npc.number("SummonNpcHuntingCount", 0) > 0)) {
          ignoredCounters.add(id);
        }
        if (type.equalsIgnoreCase("ID") && npc.value("Key").contains("|") && npc.number("Value", 0) > 0) {
          composite.add(id);
        }
      }
    }
    check(gates.keySet().containsAll(surface), "Unknown surface exclusion");
    measure("topology", gates);
    gates.keySet().removeAll(surface);
    measure("surface", gates);
    gates.keySet().removeAll(ignoredCounters);
    measure("nested", gates);
    gates.keySet().removeAll(composite);
    measure("literal", gates);
  }

  private static void measure(String name, Map<String, UniversalQuestUniverse.Prerequisites> gates)
      throws Exception {
    var analysis = UniversalQuestUniverse.analyze(gates);
    var reached = new TreeSet<>(analysis.reached());
    byte[] ids = String.join("\n", reached).getBytes(StandardCharsets.UTF_8);
    String digest = HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(ids));
    System.out.printf("conditionGraph=%s reached=%d blocked=%d digest=%s%n",
        name, reached.size(), analysis.blocked().size(), digest);
  }

  private void verifyDifficulty(Connection db, QuestRulesDao.Rule rule) throws Exception {
    String name = rule.complete().value("MinimumDifficulty");
    var probes = new TreeSet<Integer>();
    int threshold = values.first();
    if (name.isBlank()) {
      probes.add(values.first());
      probes.add(values.last());
    } else {
      check(limits.containsKey(name), "Unknown difficulty");
      threshold = limits.get(name);
      probes.add(threshold);
      if (values.lower(threshold) != null) {
        probes.add(values.lower(threshold));
      }
      if (values.higher(threshold) != null) {
        probes.add(values.higher(threshold));
      }
    }
    for (int wire : probes) {
      boolean allowed = QuestRuntimeDao.allowsDifficulty(db, rule.id(), wire);
      check(allowed == (wire >= threshold), "Unexpected difficulty result");
      feed(checks, rule.id());
      feed(checks, name);
      number(checks, wire);
      number(checks, allowed ? 1 : 0);
      if (allowed) {
        accepted++;
      } else {
        denied++;
      }
    }
  }

  private void observe(QuestRulesDao.Rule rule) {
    var exclusive = rule.accept().child("InacceptableWhenCompleted");
    if (!exclusive.text().isBlank()) {
      check(exclusive.type().equals("bool") && exclusive.strings().isEmpty(), "Unexpected exclusion shape");
      add("exclusionScalar");
    }
    var expiry = rule.complete().child("IsAllowExpirableItems");
    if (!expiry.text().isBlank()) {
      check(expiry.type().equals("bool") && expiry.text().equalsIgnoreCase("false"), "New expiry shape");
      add("expiryFalse");
    }
    for (var target : rule.complete().child("NpcConditions").children()) {
      String type = target.value("Type");
      add("npc");
      if (type.isBlank() || type.equals("NONE")) {
        add("npcWithoutType");
      }
      if (target.number("SummonNpcHuntingCount", 0) > 0) {
        add("summoned");
      }
      if (target.value("Key").contains("|")) {
        add("npcComposite");
      }
    }
    for (var drop : rule.root().child("QuestItemDropInfos").children()) {
      if (drop.value("Key").contains("|")) {
        add("dropComposite");
      }
      add("drop");
    }
    for (var stage : rule.complete().child("StageConditions").children()) {
      var requirement = stage.child("value");
      add("stage");
      if (!requirement.child("Multikills").pairs().isEmpty()) {
        add("multikill");
      }
      if (!requirement.child("GotHitBySpecificNpcs").children().isEmpty()) {
        add("hit");
      }
    }
  }

  private void add(String key) {
    shapes.merge(key, 1, Math::addExact);
  }

  private static void section(String name, Map<String, QuestXmlCorpus.Definition> rules) throws Exception {
    var digest = MessageDigest.getInstance("SHA-256");
    int seen = 0;
    int nodes = 0;
    for (var entry : rules.entrySet()) {
      var root = entry.getValue().rule().root();
      var matches = root.children().stream().filter(child -> child.name().equals(name)).toList();
      check(matches.size() <= 1, "Duplicate condition section");
      feed(digest, entry.getKey());
      feed(digest, entry.getValue().source());
      number(digest, matches.size());
      if (!matches.isEmpty()) {
        seen++;
        nodes = Math.addExact(nodes, visit(digest, matches.getFirst()));
      }
    }
    System.out.printf("conditionSection=%s entries=%d nodes=%d digest=%s%n", name, seen, nodes,
        HexFormat.of().formatHex(digest.digest()));
  }

  private static int visit(MessageDigest digest, QuestRulesDao.Value node) {
    feed(digest, node.name());
    feed(digest, node.type());
    feed(digest, node.text());
    number(digest, node.children().size());
    int count = 1;
    for (var child : node.children()) {
      count = Math.addExact(count, visit(digest, child));
    }
    return count;
  }

  private static void number(MessageDigest digest, int value) {
    digest.update(ByteBuffer.allocate(Integer.BYTES).putInt(value).array());
  }

  private static void feed(MessageDigest digest, String text) {
    byte[] bytes = text.getBytes(StandardCharsets.UTF_8);
    number(digest, bytes.length);
    digest.update(bytes);
  }

  private static void check(boolean condition, String message) {
    if (!condition) {
      throw new AssertionError(message);
    }
  }
}
