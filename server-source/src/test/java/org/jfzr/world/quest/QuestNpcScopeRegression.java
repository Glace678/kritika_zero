/* 【模块职责】对照两种任务初始化顺序、原始空关卡异常与持久化错行，核对拒绝、只读诊断和真实 SQL 匹配。
 * 【上游入口与下游输出】仅由隔离核验器调用正式 QuestDao 和 QuestRuntimeDao，输出业务分支和失败行号。
 * 【线程模型与不变量】单 JVM 单步运行；杀敌尝试仅允许测试库见证触发器中止，不允许完成或发奖。
 * 【安全修改指南（供人类与轻量 AI 阅读）】故障保留原异常；不得把零关卡猜作全体关卡或将失败用例计为已修复。
 */

package org.jfzr.world.quest;

import static org.jfzr.testing.GameAssertions.require;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Proxy;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import org.jfzr.data.Database;
import org.jfzr.data.dao.QuestDao;
import org.jfzr.data.dao.QuestRulesDao;
import org.jfzr.data.dao.QuestRulesDao.Rule;
import org.jfzr.data.dao.QuestRulesDao.Value;
import org.jfzr.data.dao.QuestRuntimeDao;

public final class QuestNpcScopeRegression {
  private static final String DENY = "qa-probe-before-decrement";
  private static final String CONSTRAINT = "NOT NULL constraint failed: character_quest_objective.approved_stages";
  private final Database database;
  private final QuestDao old;
  private final QuestRuntimeDao runtime;
  private final QuestRulesDao rules;

  private QuestNpcScopeRegression(Database db) {
    database = db;
    old = new QuestDao(db);
    runtime = new QuestRuntimeDao(db);
    rules = new QuestRulesDao(db);
  }

  public static void main(String[] args) throws Exception {
    if (args.length == 1 && args[0].equals("--owned-statement-reuse")) {
      statementReuse();
      return;
    }
    require(args.length == 2, "Expected fixture and phase");
    Path file = Path.of(args[0]).toRealPath();
    Path home = Path.of(System.getProperty("java.io.tmpdir")).toRealPath();
    require(file.getParent().getParent().equals(home) && file.getFileName().toString().equals("goals.db"),
        "Outside projection");
    require(file.getParent().getFileName().toString().startsWith("only-goals-"), "Unexpected test directory");
    require(Files.size(file) < 3 * 1024 * 1024, "Unexpected projection size");
    try (var db = new Database(file.toString())) {
      fixture(db, args[1]);
      new QuestNpcScopeRegression(db).run(file, args[1]);
    }
  }

  private static void statementReuse() throws Exception {
    try (var db = DriverManager.getConnection("jdbc:sqlite::memory:"); var sql = db.createStatement()) {
      int[] preparations = {0};
      Connection counted = countingConnection(db, preparations);
      Rule noStage = ordinaryNpcRule(false);
      Rule rule = ordinaryNpcRule(true);
      expectBlank(counted, noStage, preparations, "no-stage", false);
      sql.execute("""
          CREATE TABLE character_quest_objective(
            character_id INTEGER,quest_id TEXT,condition_type TEXT,condition_key TEXT,approved_stages TEXT)
          """);
      sql.execute("""
          INSERT INTO character_quest_objective VALUES
            (2,'OwnedQuest','ID','A',''),(1,'Other','ID','A',''),
            (1,'OwnedQuest','OTHER','B',''),(1,'OwnedQuest','ID','A','Stage_A'),
            (1,'OwnedQuest','ID','C','')
          """);
      expectBlank(counted, rule, preparations, "last-match", true);
      sql.execute("DELETE FROM character_quest_objective WHERE character_id=1 AND condition_key='C'");
      expectBlank(counted, rule, preparations, "no-match", false);
      sql.execute("INSERT INTO character_quest_objective VALUES(1,'OwnedQuest','ID','A','')");
      expectBlank(counted, rule, preparations, "first-match", true);
      sql.execute("DROP TABLE character_quest_objective");
      expectMissingTable(counted, rule, preparations);
    }
  }

  private static Connection countingConnection(Connection db, int[] preparations) {
    return (Connection) Proxy.newProxyInstance(Connection.class.getClassLoader(),
        new Class<?>[] {Connection.class}, (proxy, method, args) -> {
          if (method.getName().equals("prepareStatement")) {
            preparations[0]++;
          }
          try {
            return method.invoke(db, args);
          } catch (InvocationTargetException failure) {
            throw failure.getCause();
          }
        });
  }

  private static void expectBlank(Connection db, Rule rule, int[] counts, String name, boolean expected)
      throws SQLException {
    counts[0] = 0;
    boolean actual = QuestNpcScope.hasBlankLegacyStage(db, 1, rule);
    require(actual == expected, name + ": incorrect result");
    System.out.printf("OWNED_SCOPE %s %s %d%n", name, actual, counts[0]);
  }

  private static void expectMissingTable(Connection db, Rule rule, int[] counts) throws SQLException {
    counts[0] = 0;
    try {
      QuestNpcScope.hasBlankLegacyStage(db, 1, rule);
      throw new AssertionError("Failed query was swallowed");
    } catch (SQLException failure) {
      require(failure.getMessage().contains("no such table"), "Changed primary database failure");
    }
    System.out.printf("OWNED_SCOPE missing-table preserved %d%n", counts[0]);
  }

  private static Rule ordinaryNpcRule(boolean inherits) {
    var goals = List.of(ordinaryNpcGoal("A"), ordinaryNpcGoal("B"), ordinaryNpcGoal("C"));
    Value stageIds = new Value("StageIds", "array", "",
        inherits ? List.of(leaf("item", "wstring", "Stage_A")) : List.of());
    Value npcs = new Value("NpcConditions", "array", "", goals);
    Value complete = new Value("CompleteCondition", "owned", "", List.of(npcs));
    return new Rule("OwnedQuest", "owned", 1, new Value("Quest", "owned", "", List.of(stageIds, complete)));
  }

  private static Value ordinaryNpcGoal(String key) {
    return new Value("item", "Apple::StaticDatabase::Quest::Condition::NpcCondition", "", List.of(
        leaf("Type", "NpcConditionType", "ID"), leaf("Key", "wstring", key),
        leaf("Value", "uint32", "1")));
  }

  private static Value leaf(String name, String type, String value) {
    return new Value(name, type, value, List.of());
  }

  private static void fixture(Database db, String phase) throws Exception {
    try (var connection = db.open(); var query = connection.createStatement()) {
      query.execute("PRAGMA query_only=ON");
      try (var rows = query.executeQuery("SELECT login FROM account")) {
        require(rows.next() && "QuestSummonFixture".equals(rows.getString(1)) && !rows.next(), "Wrong QA source");
      }
      try (var rows = query.executeQuery("SELECT id,account_id,level,class_id,exp,gold FROM game_character")) {
        require(rows.next() && rows.getInt(1) == 1 && rows.getInt(2) == 1, "Expected one QA owner");
        require(rows.getInt(3) == 1 && rows.getInt(4) == 27, "Unexpected starting role");
        require(rows.getLong(5) == 0 && rows.getLong(6) == 0 && !rows.next(), "Unexpected balance");
      }
      try (var rows = query.executeQuery("SELECT name,sql FROM sqlite_schema WHERE type='trigger'")) {
        if (phase.equals("probe")) {
          require(rows.next() && rows.getString(1).equals("qa_before") && rows.getString(2).contains(DENY),
              "No witness on projected objectives");
        }
        require(!rows.next(), "Unexpected trigger");
      }
    }
  }

  private void run(Path file, String phase) throws Exception {
    List<String> ids = rules.ids().stream().sorted().toList();
    require(!ids.isEmpty(), "No fixture");
    if (phase.equals("available")) {
      available(ids);
      return;
    }
    if (phase.equals("conflict")) {
      conflict(file, ids);
      return;
    }
    pending(ids);
    switch (phase) {
      case "inspect" -> inspect(file, ids);
      case "legacy" -> legacy(ids);
      case "runtime" -> {
        require(runtime.refresh(1).isEmpty(), "Unexpected state transition");
        require(runtime.refresh(1).isEmpty(), "Repeat changed state");
      }
      case "probe" -> probe(ids);
      case "reopen" -> {
        for (String id : ids) {
          require(old.definition(id) != null && rules.find(id) != null, "Lost definition");
        }
      }
      default -> throw new IllegalArgumentException("Invalid phase");
    }
    pending(ids);
    QuestSummonParity.wire(old);
    System.out.printf("phase=%s active=%d%n", phase, ids.size());
  }

  private void pending(List<String> ids) {
    for (String id : ids) {
      require("ACCEPTED".equals(old.stateOf(1, id)), "Not an unfinished role");
    }
  }

  private void legacy(List<String> ids) {
    for (String id : ids) {
      var rule = rules.find(id);
      var goals = old.killConditions(old.definition(id));
      var xml = rule.complete().child("NpcConditions").children();
      require(goals.size() == xml.size(), "Different legacy target count");
      boolean noStage = goals.stream().anyMatch(value -> value.approvedStages() == null);
      if (noStage) {
        require(xml.size() == 1 && xml.getFirst().child("ApprovedStages").type().equals("array"),
            "Unexpected null shape");
        require(xml.getFirst().child("ApprovedStages").children().isEmpty(), "Not an explicit empty array");
        require(rule.root().child("StageIds").strings().isEmpty(), "Stage fallback present");
      }
      for (int attempt = 1; attempt <= 2; attempt++) {
        oldInit(id, attempt, noStage);
      }
    }
  }

  private void oldInit(String id, int attempt, boolean noStage) {
    try {
      old.initializeObjectives(1, id);
    } catch (IllegalStateException failure) {
      if (!noStage || !"Initialize quest objectives failed".equals(failure.getMessage())
          || !(failure.getCause() instanceof SQLException cause)
          || !cause.getMessage().contains(CONSTRAINT) || (cause.getErrorCode() & 255) != 19) {
        throw failure;
      }
      int line = Arrays.stream(cause.getStackTrace())
          .filter(frame -> frame.getClassName().equals(QuestDao.class.getName()))
          .filter(frame -> frame.getMethodName().equals("insertObjectives"))
          .findFirst().orElseThrow().getLineNumber();
      require(line > 0, "No insert stack frame");
      System.out.printf("failure=%s attempt=%d sql=%d insert=%d%n", id, attempt, cause.getErrorCode(), line);
      failure.printStackTrace(System.out);
    }
  }

  private void reject(String id, String state, String field) {
    var definition = old.definition(id);
    require(definition != null && state.equals(old.stateOf(1, id)), "Wrong initial state");
    require(!old.accept(1, definition) && !old.submit(1, id), "Legacy mutation");
    refused(runtime.accept(1, id), "ACCEPT_CONDITION_UNSUPPORTED|" + field);
    refused(runtime.complete(1, id, "", false), "NOT_COMPLETABLE");
    refused(runtime.complete(1, id, "", true), "NOT_COMPLETABLE");
    require(state.equals(old.stateOf(1, id)), "Stored state changed");
    System.out.printf("rejected=%s state=%s field=%s decisions=5%n", id, state, field);
  }

  private static void refused(QuestRuntimeDao.Outcome result, String code) {
    require(!result.ok() && !result.changed() && code.equals(result.code()), "Wrong refusal");
    require(result.items().isEmpty() && result.removed().isEmpty(), "Inventory changed");
    require(result.progression() == null && result.promotion() == null, "Progression changed");
    require(result.oldGold() == result.gold(), "Balance changed");
  }

  private void available(List<String> ids) {
    for (String id : ids) {
      require("AVAILABLE".equals(old.stateOf(1, id)), "Unexpected available state");
      for (var entry : old.killConditions(old.definition(id))) {
        if ("ID".equals(entry.type()) && entry.approvedStages() == null) {
          reject(id, "AVAILABLE", "ApprovedStages");
        }
      }
    }
    System.out.printf("phase=available active=0%n");
  }

  private void conflict(Path file, List<String> ids) throws Exception {
    require(ids.size() == 1, "Expected an isolated alias");
    String id = ids.getFirst();
    var goals = rules.find(id).complete().child("NpcConditions").children();
    require(goals.stream().filter(goal -> "Id".equals(goal.value("Type"))).count() == 1,
        "Expected one XML alias");
    String state = old.stateOf(1, id);
    require(state.equals("AVAILABLE") || state.equals("ACCEPTED"), "Unexpected conflict state");
    reject(id, state, "NpcConditionType");
    if (state.equals("ACCEPTED")) {
      old.initializeObjectives(1, id);
      require(runtime.refresh(1).isEmpty(), "Activated unresolved alias");
      old.initializeObjectives(1, id);
      var report = QuestDeadlockDoctor.inspect(file, 1, 1);
      require(report.inProgress() == 1 && report.history() == 0, "Unexpected alias state");
      long warnings = report.findings().stream()
          .filter(row -> id.equals(row.quest()) && "UNVERIFIED_NPC_TYPE".equals(row.code().name()))
          .filter(row -> "NpcConditionType".equals(row.requirement())).count();
      require(warnings == 1, "Missing alias diagnosis");
    }
    System.out.printf("conflict=%s state=%s%n", id, state);
  }

  private void inspect(Path file, List<String> ids) throws Exception {
    var report = QuestDeadlockDoctor.inspect(file, 1, 1);
    require(report.inProgress() == ids.size() && report.history() == 0, "Unexpected active state");
    for (var row : report.findings()) {
      String code = row.code().name();
      switch (code) {
        case "UNSUPPORTED_NPC_STAGE", "UNVERIFIED_NPC_TYPE" -> reject(row.quest(), "ACCEPTED", row.requirement());
        case "LEGACY_EMPTY_NPC_STAGE" -> require(!row.requirement().isBlank(), "Missing inherited root");
        default -> {
          continue;
        }
      }
      System.out.printf("finding=%s code=%s field=%s%n", row.quest(), code, row.requirement());
    }
    try {
      QuestDeadlockDoctor.inspect(file, 2, 1);
      throw new AssertionError("Foreign owner not rejected");
    } catch (IllegalArgumentException denied) {
      require(denied.getMessage().contains("ownership"), "Different owner error");
      System.out.println("foreign=refused");
    }
  }

  private void probe(List<String> ids) throws Exception {
    var stages = new ArrayList<String>();
    for (String id : ids) {
      for (var goal : old.killConditions(old.definition(id))) {
        if (goal.approvedStages() != null) {
          stages.add(goal.approvedStages());
        }
      }
    }
    List<String> choices = stages.stream().distinct().sorted().toList();
    for (String id : ids) {
      int wire = minimum(id);
      require(runtime.allowsDifficulty(id, wire), "Original difficulty rejected");
      require(!runtime.allowsDifficulty(id, wire - 1), "Below difficulty accepted");
      int index = 0;
      for (var goal : old.killConditions(old.definition(id))) {
        String stage = goal.approvedStages() == null ? choices.getFirst() : goal.approvedStages();
        String different = choices.stream().filter(value -> !value.equals(stage)).findFirst().orElseThrow();
        require(!stage.contains("|") && !goal.key().isEmpty(), "Scope changed");
        boolean primary = match(id, stage, goal.key());
        boolean other = match(id, different, goal.key());
        boolean wrong = match(id, stage, goal.key() + "_OUTSIDE");
        require(!wrong, "Unexpected NPC matched");
        System.out.printf("probe=%s ordinal=%d wire=%d primary=%b other=%b wrong=%b%n",
            id, index++, wire, primary, other, wrong);
      }
    }
  }

  private int minimum(String id) throws Exception {
    String difficulty = rules.find(id).complete().value("MinimumDifficulty");
    try (var connection = database.open();
        var query = connection.prepareStatement("SELECT wire_value FROM stage_difficulty_enum WHERE name=?")) {
      query.setString(1, difficulty);
      try (var rows = query.executeQuery()) {
        require(rows.next(), "No corresponding difficulty");
        int value = rows.getInt(1);
        require(value > 0 && !rows.next(), "Expected one positive enum");
        return value;
      }
    }
  }

  private boolean match(String id, String stage, String key) {
    try {
      require(!old.recordKill(1, id, stage, key), "No test decrement may commit");
      return false;
    } catch (IllegalStateException failure) {
      if (!"Record quest kill failed".equals(failure.getMessage())
          || !(failure.getCause() instanceof SQLException cause)
          || (cause.getErrorCode() & 255) != 19 || !cause.getMessage().contains(DENY)) {
        throw failure;
      }
      return true;
    }
  }

}
