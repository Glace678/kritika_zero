/*
 * 【模块职责】给不同合成角色构造缺前置和缺收集物的已接任务，测只读诊断，不补任务或发物品。
 * 【上游入口与下游输出】QuestCorpusRegression 传入专用库，读角色、库存和任务原始表，分列完整检查与预载耗时。
 * 【线程模型与不变量】单线程单快照，多角色测试必须逐次核对账户；热读不包括登录和网络。
 * 【安全修改指南（供人类与轻量 AI 阅读）】改诊断后运行 zenith_quest_verify.py，检测率不能当自愈率上报。
 */
package org.jfzr.world.quest;

import static org.jfzr.world.quest.QuestCorpusRegression.require;

import java.nio.file.Path;
import java.sql.Connection;
import java.sql.DriverManager;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashSet;
import java.util.List;
import java.util.TreeMap;
import java.util.TreeSet;
import org.jfzr.data.Database;
import org.jfzr.world.quest.QuestDeadlockDoctor.Code;
import org.jfzr.world.quest.QuestDeadlockDoctor.Finding;

final class QuestDoctorSnapshots {
  private static final int EACH = 50;
  private static final int RUNS = 10;

  private QuestDoctorSnapshots() {}

  private record Case(long account, long owner, Finding finding) {}

  static void verify(Database database, Path scratch, QuestXmlCorpus.Snapshot catalog) throws Exception {
    var cases = select(UniversalQuestUniverse.from(catalog));
    try (var observer = database.open()) {
      seed(observer, cases);
      long version = scalar(observer, "PRAGMA data_version");
      var first = cases.getFirst();
      long started = System.nanoTime();
      var inspection = QuestDeadlockDoctor.inspect(scratch, first.account(), first.owner());
      long fullNanos = System.nanoTime() - started;
      require(inspection.findings().contains(first.finding()), "Full inspector missed a prerequisite");
      runReadOnly(scratch, cases);
      require(version == scalar(observer, "PRAGMA data_version"), "Unexpected concurrent change");
      for (String table : List.of("character_quest_history", "character_quest_reward_event",
          "character_stage_license")) {
        require(scalar(observer, "SELECT COUNT(*) FROM " + table) == 0, "Unexpected insert: " + table);
      }
      System.out.printf("doctorFullInspectNs=%d syntheticRoles=%d extraWrites=0 login=false repairs=0%n",
          fullNanos, cases.size());
    }
  }

  private static List<Case> select(UniversalQuestUniverse graph) {
    var cases = new ArrayList<Case>();
    var used = new HashSet<String>();
    var nodes = new TreeMap<>(graph.nodes());
    for (var node : nodes.values()) {
      var groups = node.prerequisites();
      if (!node.rule().category().equals("MAIN") || groups.all().isEmpty()) {
        continue;
      }
      var parent = new TreeSet<>(groups.all()).first();
      if (!nodes.containsKey(parent)) {
        continue;
      }
      var id = node.rule().id();
      cases.add(sample(cases.size(), new Finding(Code.MISSING_ALL, id, parent, 0)));
      used.add(id);
      if (cases.size() == EACH) {
        break;
      }
    }
    require(cases.size() == EACH, "Missing mainline cases");
    for (var node : nodes.values()) {
      String id = node.rule().id();
      if (used.contains(id)) {
        continue;
      }
      var item = requiredDrop(node);
      if (item == null) {
        continue;
      }
      var gap = new Finding(Code.COLLECTION_PENDING, id, item, node.items().get(item));
      cases.add(sample(cases.size(), gap));
      if (cases.size() == EACH * 2) {
        break;
      }
    }
    require(cases.size() == EACH * 2, "Missing collection cases");
    return List.copyOf(cases);
  }

  private static String requiredDrop(UniversalQuestUniverse.Node node) {
    for (var drop : node.rule().root().child("QuestItemDropInfos").children()) {
      String id = drop.value("ItemId");
      if (node.items().containsKey(id)) {
        return id;
      }
    }
    return null;
  }

  private static Case sample(int index, Finding finding) {
    return new Case(1000L + index, 2000L + index, finding);
  }

  private static void seed(Connection connection, List<Case> cases) throws Exception {
    connection.setAutoCommit(false);
    try (var character = connection.prepareStatement("INSERT INTO game_character VALUES(?,?,1,1,0)");
        var active = connection.prepareStatement("INSERT INTO character_quest VALUES(?,?,'ACCEPTED')")) {
      for (Case example : cases) {
        character.setLong(1, example.owner());
        character.setLong(2, example.account());
        character.addBatch();
        active.setLong(1, example.owner());
        active.setString(2, example.finding().quest());
        active.addBatch();
      }
      character.executeBatch();
      active.executeBatch();
      connection.commit();
    } catch (Exception failure) {
      connection.rollback();
      throw failure;
    }
    connection.setAutoCommit(true);
  }

  private static void runReadOnly(Path file, List<Case> cases) throws Exception {
    String url = "jdbc:sqlite:" + file.toRealPath().toUri().toASCIIString() + "?mode=ro";
    try (var read = DriverManager.getConnection(url); var sql = read.createStatement()) {
      sql.execute("PRAGMA query_only=ON");
      require(scalar(read, "PRAGMA query_only") == 1, "This suite requires read-only SQL");
      read.setAutoCommit(false);
      var graph = UniversalQuestUniverse.read(read);
      for (var example : cases) {
        verifyOwner(read, example);
        diagnose(read, graph, example);
      }
      long[] timings = new long[cases.size() * RUNS];
      for (int index = 0; index < timings.length; index++) {
        var example = cases.get(index % cases.size());
        long started = System.nanoTime();
        diagnose(read, graph, example);
        timings[index] = System.nanoTime() - started;
      }
      read.rollback();
      summarize(timings, cases.size());
    }
  }

  private static void verifyOwner(Connection connection, Case example) throws Exception {
    try {
      QuestDeadlockDoctor.readState(connection, example.account() + 1, example.owner());
      throw new AssertionError("Accepted the adjacent account ID");
    } catch (IllegalArgumentException expected) {
      require(expected.getMessage().contains("ownership"), "Unexpected account error");
    }
  }

  private static void diagnose(Connection read, UniversalQuestUniverse graph, Case example) throws Exception {
    var state = QuestDeadlockDoctor.readState(read, example.account(), example.owner());
    var report = QuestDeadlockDoctor.diagnose(graph, state);
    require(report.inProgress() == 1 && report.history() == 0, "Incorrect active/history filtering");
    require(report.findings().contains(example.finding()), "Missed gap " + example.finding());
  }

  private static void summarize(long[] samples, int cases) {
    System.out.println("doctorWarmSamplesNs=" + Arrays.toString(samples));
    Arrays.sort(samples);
    int count = samples.length;
    require(samples[0] > 0, "Timed sample missing");
    System.out.printf("doctorWarmPid=%d parentCases=%d itemCases=%d foreignRejected=%d"
            + " observations=%d p50ns=%d p95ns=%d p99ns=%d maxns=%d%n",
        ProcessHandle.current().pid(), EACH, EACH, cases, count, samples[(count - 1) / 2],
        samples[(95 * count - 1) / 100], samples[(99 * count - 1) / 100], samples[count - 1]);
  }

  private static long scalar(Connection connection, String query) throws Exception {
    try (var statement = connection.createStatement(); var rows = statement.executeQuery(query)) {
      require(rows.next(), "No scalar result");
      return rows.getLong(1);
    }
  }
}
