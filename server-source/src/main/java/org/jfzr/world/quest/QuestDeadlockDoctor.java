/* 【模块职责】账号归属明确的只读任务诊断；在线仅校正已验证且未推进的旧目标类型。
 * 【上游入口与下游输出】离线 CLI 读 game_character、ClassInfo、character_quest/history、目标、背包与规则，输出诊断。
 * 【线程模型与不变量】离线诊断一次只读快照；在线跟随归属明确的写事务。两条路径均不发放道具、经验或许可。
 * 【安全修改指南（供人类与轻量 AI 阅读）】改条件后跑 QuestCorpusRegression，覆盖跨账号拒绝、背包过滤和零写入。
 */

package org.jfzr.world.quest;

import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.TreeSet;
import org.jfzr.data.dao.QuestRulesDao.Rule;

public final class QuestDeadlockDoctor {
  private static final Set<String> CYCLIC = Set.of("DAILY", "LIMIT_DAILY", "WEEKLY", "REPEAT");
  private static final Set<String> IN_PROGRESS = Set.of("ACCEPTED", "COMPLETABLE");

  public enum Code {
    UNKNOWN_RULE, UNKNOWN_HISTORY, BLOCKED_DEFINITION, MISSING_ALL, MISSING_ANY,
    EXCLUSIVE_HISTORY, EXCLUSIVE_ACTIVE, COMPLETED_ONCE, CLASS_CHANGED, LEVEL_OUTSIDE_ACCEPTANCE,
    COLLECTION_PENDING, COMPLETABLE_ITEM_SHORTFALL, UNSUPPORTED_SUMMON_OBJECTIVE,
    UNSUPPORTED_NPC_STAGE, UNVERIFIED_NPC_TYPE, LEGACY_EMPTY_NPC_STAGE,
    UNSPAWNED_CREATE_NPC_OBJECTIVE
  }

  public record Finding(Code code, String quest, String requirement, long shortage) {}

  public record Report(int inProgress, int history, List<Finding> findings) {
    public Report {
      findings = List.copyOf(findings);
    }
  }

  record State(int level, String classCode, Map<String, String> active,
      Set<String> history, Map<String, Long> inventory) {
    State {
      active = Map.copyOf(active);
      history = Set.copyOf(history);
      inventory = Map.copyOf(inventory);
    }
  }

  private QuestDeadlockDoctor() {}

  public static Report inspect(Path file, long account, long character) throws Exception {
    if (account <= 0 || character <= 0 || !Files.isRegularFile(file)) {
      throw new IllegalArgumentException("Expected an existing database and positive identifiers");
    }
    String url = "jdbc:sqlite:" + file.toRealPath().toUri().toASCIIString() + "?mode=ro";
    try (var connection = DriverManager.getConnection(url); var query = connection.createStatement()) {
      query.execute("PRAGMA query_only=ON");
      connection.setAutoCommit(false);
      State state = readState(connection, account, character);
      var graph = UniversalQuestUniverse.read(connection);
      var findings = new ArrayList<>(diagnose(graph, state).findings());
      inspectNpcScope(connection, character, graph, state, findings);
      inspectCreateNpcSpawns(connection, graph, state, findings);
      var result = new Report(state.active().size(), state.history().size(), findings);
      connection.rollback();
      return result;
    }
  }

  /** Derived metadata only, called in the owner transaction; the offline inspector stays read-only. */
  public static int repairVerifiedObjectiveType(Connection db, long owner, Rule rule) throws SQLException {
    int correctedTypes = QuestNpcScope.repairUntouchedAliases(db, owner, rule);
    return correctedTypes + QuestNpcScope.repairUntouchedStages(db, owner, rule);
  }

  private static void inspectNpcScope(Connection db, long owner, UniversalQuestUniverse graph,
      State state, List<Finding> findings) throws Exception {
    for (String id : new TreeSet<>(state.active().keySet())) {
      var node = graph.nodes().get(id);
      if (node == null) {
        continue;
      }
      String obstacle = QuestNpcScope.problem(db, owner, node.rule());
      if (!obstacle.isEmpty()) {
        Code code = obstacle.equals(QuestNpcScope.STAGE) ? Code.UNSUPPORTED_NPC_STAGE : Code.UNVERIFIED_NPC_TYPE;
        findings.add(new Finding(code, id, obstacle, 0));
      } else if (QuestNpcScope.hasBlankLegacyStage(db, owner, node.rule())) {
        String root = node.rule().root().child("StageIds").strings().getFirst();
        findings.add(new Finding(Code.LEGACY_EMPTY_NPC_STAGE, id, root, 0));
      }
    }
  }

  private static void inspectCreateNpcSpawns(
      Connection db, UniversalQuestUniverse graph, State state, List<Finding> findings)
      throws Exception {
    if (QuestCreateNpcGuard.spawnerEnabled()) {
      return;
    }
    for (String id : new TreeSet<>(state.active().keySet())) {
      var node = graph.nodes().get(id);
      if (node == null) {
        continue;
      }
      for (var unspawned : QuestCreateNpcGuard.findUnspawned(db, node.rule())) {
        findings.add(new Finding(Code.UNSPAWNED_CREATE_NPC_OBJECTIVE, id, unspawned.detail(), 0));
      }
    }
  }

  static State readState(Connection connection, long account, long character) throws Exception {
    String sql = """
        SELECT ch.level, ci.Id FROM game_character ch
        JOIN ClassInfo ci ON CAST(ci.ClassType AS INTEGER)=ch.class_id
        WHERE ch.id=? AND ch.account_id=?
        """;
    int level;
    String classCode;
    try (var query = connection.prepareStatement(sql)) {
      query.setLong(1, character);
      query.setLong(2, account);
      try (var rows = query.executeQuery()) {
        if (!rows.next()) {
          throw new IllegalArgumentException("Cannot verify character ownership and class");
        }
        level = rows.getInt(1);
        classCode = rows.getString(2);
        if (level <= 0 || classCode == null || classCode.isBlank() || rows.next()) {
          throw new IllegalStateException("Invalid or ambiguous quest character");
        }
      }
    }
    return new State(level, classCode, active(connection, character),
        history(connection, character), inventory(connection, character));
  }

  private static Map<String, String> active(Connection connection, long character) throws Exception {
    var active = new TreeMap<String, String>();
    String sql = "SELECT quest_id,state FROM character_quest WHERE character_id=?";
    try (var query = connection.prepareStatement(sql)) {
      query.setLong(1, character);
      try (var rows = query.executeQuery()) {
        while (rows.next()) {
          if (IN_PROGRESS.contains(rows.getString(2))) {
            active.put(rows.getString(1), rows.getString(2));
          }
        }
      }
    }
    return active;
  }

  private static Set<String> history(Connection connection, long character) throws Exception {
    var completed = new HashSet<String>();
    String sql = "SELECT quest_id FROM character_quest_history WHERE character_id=?";
    try (var query = connection.prepareStatement(sql)) {
      query.setLong(1, character);
      try (var rows = query.executeQuery()) {
        while (rows.next()) {
          completed.add(rows.getString(1));
        }
      }
    }
    return completed;
  }

  private static Map<String, Long> inventory(Connection connection, long character) throws Exception {
    var inventory = new HashMap<String, Long>();
    String sql = """
        SELECT item_id, SUM(stack_count) FROM character_inventory
        WHERE character_id=? AND equipped=0 AND slot_index>=0 GROUP BY item_id
        """;
    try (var query = connection.prepareStatement(sql)) {
      query.setLong(1, character);
      try (var rows = query.executeQuery()) {
        while (rows.next()) {
          inventory.put(rows.getString(1), rows.getLong(2));
        }
      }
    }
    return inventory;
  }

  static Report diagnose(UniversalQuestUniverse graph, State state) {
    var findings = new ArrayList<Finding>();
    for (String id : new TreeSet<>(state.history())) {
      if (!graph.nodes().containsKey(id)) {
        findings.add(new Finding(Code.UNKNOWN_HISTORY, id, "", 0));
      }
    }
    for (String id : new TreeSet<>(state.active().keySet())) {
      var node = graph.nodes().get(id);
      if (node == null) {
        findings.add(new Finding(Code.UNKNOWN_RULE, id, "", 0));
        continue;
      }
      if (graph.analysis().blocked().contains(id)) {
        findings.add(new Finding(Code.BLOCKED_DEFINITION, id, "", 0));
      }
      inspectPrerequisites(node, state, findings);
      inspectRole(node, state, findings);
      inspectInventory(node, state, findings);
      QuestSummonRequirement.find(node.rule()).ifPresent(target -> {
        String detail = QuestSummonRequirement.FIELD + "=" + target.count()
            + ";ApprovedStages=" + target.approvedStage();
        findings.add(new Finding(Code.UNSUPPORTED_SUMMON_OBJECTIVE, id, detail, 0));
      });
    }
    return new Report(state.active().size(), state.history().size(), findings);
  }

  private static void inspectPrerequisites(
      UniversalQuestUniverse.Node node, State state, List<Finding> findings) {
    String id = node.rule().id();
    var gate = node.prerequisites();
    for (String required : new TreeSet<>(gate.all())) {
      if (!state.history().contains(required)) {
        findings.add(new Finding(Code.MISSING_ALL, id, required, 0));
      }
    }
    if (!gate.any().isEmpty() && gate.any().stream().noneMatch(state.history()::contains)) {
      findings.add(new Finding(Code.MISSING_ANY, id, String.join(",", new TreeSet<>(gate.any())), 0));
    }
    var accept = node.rule().accept();
    for (String other : accept.child("InacceptableQuests").strings()) {
      if (state.history().contains(other)) {
        findings.add(new Finding(Code.EXCLUSIVE_HISTORY, id, other, 0));
      }
      if (state.active().containsKey(other)) {
        findings.add(new Finding(Code.EXCLUSIVE_ACTIVE, id, other, 0));
      }
    }
  }

  private static void inspectRole(UniversalQuestUniverse.Node node, State state, List<Finding> findings) {
    String id = node.rule().id();
    String inacceptable = node.rule().accept().value("InacceptableWhenCompleted");
    boolean singleCompletion = !CYCLIC.contains(node.rule().category())
        || inacceptable.equalsIgnoreCase("true")
        || inacceptable.equals("1");
    if (singleCompletion && state.history().contains(id)) {
      findings.add(new Finding(Code.COMPLETED_ONCE, id, "", 0));
    }
    // Promotion or leveling after acceptance can be legitimate. These are observations, not revocation rules.
    if (!node.classes().isEmpty() && !node.classes().contains(state.classCode())) {
      findings.add(new Finding(Code.CLASS_CHANGED, id, state.classCode(), 0));
    }
    if (state.level() < node.minimum() || state.level() > node.maximum()) {
      findings.add(new Finding(Code.LEVEL_OUTSIDE_ACCEPTANCE, id, node.rule().accept().value("Level"), 0));
    }
  }

  private static void inspectInventory(
      UniversalQuestUniverse.Node node, State state, List<Finding> findings) {
    String id = node.rule().id();
    boolean ready = "COMPLETABLE".equals(state.active().get(id));
    for (var entry : new TreeMap<>(node.items()).entrySet()) {
      long held = state.inventory().getOrDefault(entry.getKey(), 0L);
      if (held < entry.getValue()) {
        var code = ready ? Code.COMPLETABLE_ITEM_SHORTFALL : Code.COLLECTION_PENDING;
        findings.add(new Finding(code, id, entry.getKey(), Math.subtractExact(entry.getValue(), held)));
      }
    }
  }

  public static void main(String[] arguments) throws Exception {
    if (arguments.length != 3) {
      throw new IllegalArgumentException("QuestDeadlockDoctor <read-only-db> <account-id> <character-id>");
    }
    var report = inspect(Path.of(arguments[0]), Long.parseLong(arguments[1]), Long.parseLong(arguments[2]));
    System.out.printf("readOnly=true active=%d history=%d findings=%d%n",
        report.inProgress(), report.history(), report.findings().size());
    for (Finding finding : report.findings()) {
      System.out.printf("%s\t%s\t%s\t%d%n",
          finding.code(), finding.quest(), finding.requirement(), finding.shortage());
    }
  }
}
