/* 【模块职责】复验召唤目标读法、领取入库、普通击杀隔离、服务端召唤计数推进、完结与诊断清空。
 * 【上游入口与下游输出】准备隔离角色库；调用真实 QuestDao、QuestRuntimeDao 和只读诊断。
 * 【线程模型与不变量】同一临时库分 fresh/legacy 两阶段验证；普通击杀与错关召唤击杀不得推进召唤目标。
 * 【安全修改指南（供人类与轻量 AI 阅读）】保留新旧入口、错误归属、普通击杀隔离与同关普通任务对照。
 */

package org.jfzr.world.quest;

import static org.jfzr.world.quest.QuestSummonParity.check;

import java.nio.file.Path;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.util.ArrayList;
import java.util.List;
import java.util.TreeMap;
import org.jfzr.data.Database;
import org.jfzr.data.dao.QuestDao;
import org.jfzr.data.dao.QuestRulesDao;
import org.jfzr.data.dao.QuestRuntimeDao;

public final class QuestSummonRegression {
  private static final long OWNER = 1;
  private final Database db;
  private final QuestRuntimeDao runtime;
  private final QuestDao quests;
  private final QuestRulesDao rules;
  private final TreeMap<String, QuestSummonRequirement> pending = new TreeMap<>();
  private final List<String> named = new ArrayList<>();
  private final List<String> controls = new ArrayList<>();

  private QuestSummonRegression(Database db) {
    this.db = db;
    runtime = new QuestRuntimeDao(db);
    quests = new QuestDao(db);
    rules = new QuestRulesDao(db);
  }

  public static void main(String[] args) throws Exception {
    check(args.length == 2 && List.of("fresh", "legacy").contains(args[1]), "Expected fixture and phase");
    Path path = QuestSummonParity.checkedFile(args[0]);
    try (var db = new Database(path.toString())) {
      verifySynthetic(db);
      var test = new QuestSummonRegression(db);
      test.collect();
      if (args[1].equals("fresh")) {
        test.fresh();
      } else {
        test.legacy(path);
      }
    }
  }

  private static void verifySynthetic(Database db) throws Exception {
    try (var connection = db.open(); var query = connection.createStatement()) {
      query.execute("PRAGMA query_only=ON");
      try (var rows = query.executeQuery("SELECT id,account_id,level,class_id,exp,gold FROM game_character")) {
        check(rows.next() && rows.getLong(1) == OWNER && rows.getLong(2) == OWNER, "Expected only QA owner");
        check(rows.getInt(3) == 1 && rows.getInt(4) == 27, "Not a default QA role");
        check(rows.getLong(5) == 0 && rows.getLong(6) == 0 && !rows.next(), "Unexpected balance or role");
      }
      try (var rows = query.executeQuery("SELECT login FROM account")) {
        check(rows.next() && "QuestSummonFixture".equals(rows.getString(1)) && !rows.next(), "Wrong fixture");
      }
    }
  }

  private void collect() {
    for (String id : rules.ids()) {
      var rule = rules.find(id);
      var definition = quests.definition(id);
      var rows = quests.killConditions(definition);
      check(rows.size() == 1, "Expected one NPC goal per selected quest");
      var goal = rows.getFirst();
      var parsed = QuestSummonRequirement.find(rule);
      if (parsed.isPresent()) {
        var target = parsed.get();
        check(target.equals(goal.summon()), "SQL and XML disagree");
        check(target.count() == goal.required() && target.count() == goal.remaining(), "Lost count");
        check(target.approvedStage().equals(goal.approvedStages()), "Lost approved stage");
        check(goal.type() == null && goal.key() == null, "Invented ordinary type or NPC ID");
        check(pending.put(id, target) == null, "Duplicate quest");
      } else {
        check(goal.summon() == null && "ID".equals(goal.type()) && !goal.key().isBlank(), "Ordinary goal lost");
        boolean guide = "GUIDE".equals(definition.category()) && rule.level() == 1;
        boolean noGrant = rule.reward("ACCEPT").children().stream().allMatch(QuestRulesDao.Value::empty);
        if (guide && noGrant) {
          controls.add(id);
        } else {
          named.add(id);
        }
      }
    }
    check(!pending.isEmpty() && controls.size() == 1, "Expected one separate empty-reward control");
  }

  private void fresh() throws Exception {
    for (var entry : pending.entrySet()) {
      String id = entry.getKey();
      var target = entry.getValue();
      check("AVAILABLE".equals(quests.stateOf(OWNER, id)), "Unexpected initial state");
      var accepted = runtime.accept(OWNER, id);
      check(accepted.ok() && accepted.changed(), "Summon quest must be acceptable");
      check("ACCEPTED".equals(quests.stateOf(OWNER, id)), "Summon quest must stay ACCEPTED");
      var repeated = runtime.accept(OWNER, id);
      check(repeated.ok() && !repeated.changed(), "Repeat accept must be idempotent");
      verifySummonCounter(id, target.approvedStage(), target.count(), target.count());
      verifyNotPrematurelyCompletable(id);
    }
    String control = controls.getFirst();
    var accepted = runtime.accept(OWNER, control);
    check(accepted.ok() && accepted.changed(), "Ordinary empty-reward control not accepted");
    unchangedReward(accepted);
    check("ACCEPTED".equals(quests.stateOf(OWNER, control)), "Control did not stay pending");
    var repeated = runtime.accept(OWNER, control);
    check(repeated.ok() && !repeated.changed(), "Repeat accepted twice");
    unchangedReward(repeated);
    System.out.printf("fresh=%d sameStageNamed=%d acceptedControl=%s repeats=1%n",
        pending.size(), named.size(), control);
  }

  private void verifyNotPrematurelyCompletable(String id) {
    check(!quests.submit(OWNER, id), "Legacy submission must not archive a pending summon quest");
    rejected(runtime.complete(OWNER, id, "", false), "NOT_COMPLETABLE");
    var batch = runtime.complete(OWNER, id, "", true);
    check(!batch.ok() && !batch.changed()
        && List.of("NOT_COMPLETABLE", "LEVEL_REQUIRED").contains(batch.code()),
        "Unexpected batch rejection: " + batch.code());
    unchangedReward(batch);
    check("ACCEPTED".equals(quests.stateOf(OWNER, id)), "Premature completion changed stored state");
  }

  private void verifySummonCounter(String questId, String stage, int required, int remaining) throws Exception {
    try (var connection = db.open()) {
      try (PreparedStatement obj = connection.prepareStatement(
          "SELECT COUNT(*) FROM character_quest_objective WHERE character_id=? AND quest_id=?")) {
        obj.setLong(1, OWNER);
        obj.setString(2, questId);
        try (ResultSet rs = obj.executeQuery()) {
          check(rs.next() && rs.getInt(1) == 0, "Summon quest must not write character_quest_objective");
        }
      }
      try (PreparedStatement cnt = connection.prepareStatement(
          "SELECT target, required_count, remaining_count FROM character_quest_counter"
              + " WHERE character_id=? AND quest_id=? AND kind='SUMMON'")) {
        cnt.setLong(1, OWNER);
        cnt.setString(2, questId);
        try (ResultSet rs = cnt.executeQuery()) {
          check(rs.next(), "Missing SUMMON row in character_quest_counter");
          check(stage.equals(rs.getString(1)), "Wrong SUMMON target");
          check(rs.getInt(2) == required && rs.getInt(3) == remaining, "Wrong SUMMON counter values");
          check(!rs.next(), "Duplicate SUMMON counter row");
        }
      }
    }
  }

  private static void rejected(QuestRuntimeDao.Outcome outcome, String code) {
    check(!outcome.ok() && !outcome.changed() && code.equals(outcome.code()),
        "Unexpected rejection: ok=" + outcome.ok() + " changed=" + outcome.changed() + " code=" + outcome.code());
    unchangedReward(outcome);
  }

  private static void unchangedReward(QuestRuntimeDao.Outcome outcome) {
    check(outcome.items().isEmpty() && outcome.removed().isEmpty(), "Inventory changed");
    check(outcome.progression() == null && outcome.promotion() == null, "Character progressed");
    check(outcome.oldGold() == outcome.gold(), "Gold changed");
  }

  private void legacy(Path path) throws Exception {
    QuestSummonParity.wire(quests);
    check(runtime.refresh(OWNER).isEmpty(), "Restoring uninitialized legacy summon quest changed state");
    int probes = 0;
    for (var entry : pending.entrySet()) {
      String id = entry.getKey();
      var target = entry.getValue();
      verifyNotPrematurelyCompletable(id);
      quests.initializeObjectives(OWNER, id);
      verifySummonCounter(id, target.approvedStage(), target.count(), target.count());
      for (String sameStage : named) {
        var goal = quests.killConditions(quests.definition(sameStage)).getFirst();
        String stage = target.approvedStage();
        check(stage.equals(goal.approvedStages()), "Control must use the same stage");
        check(!quests.recordKill(OWNER, id, stage, goal.key()), "Ordinary ID satisfied summon target");
        probes++;
      }
      check(quests.recordSummonKill(OWNER, target.approvedStage() + "_WrongStage").isEmpty(),
          "Wrong stage summon kill advanced summon target");
    }
    check(runtime.refresh(OWNER).isEmpty(), "Ordinary or wrong-stage kills changed summon state");
    diagnose(path);
    completeViaSummonKills();
    System.out.printf("legacy=%d ordinaryProbes=%d refreshes=2 wrongOwner=1%n", pending.size(), probes);
  }

  private void completeViaSummonKills() throws Exception {
    for (var entry : pending.entrySet()) {
      String id = entry.getKey();
      var target = entry.getValue();
      for (int kill = 1; kill <= target.count(); kill++) {
        List<String> updated = quests.recordSummonKill(OWNER, target.approvedStage());
        check(updated.contains(id), "Matching summon kill did not update summon quest");
        verifySummonCounter(id, target.approvedStage(), target.count(), target.count() - kill);
      }
      runtime.refresh(OWNER);
      check("COMPLETABLE".equals(quests.stateOf(OWNER, id)), "Summon quest did not become COMPLETABLE");
      var completed = runtime.complete(OWNER, id, "", false);
      check(completed.ok() && completed.changed(), "Completed summon quest failed to turn in");
      check(quests.snapshot(OWNER).completed().stream().anyMatch(c -> id.equals(c.questId())),
          "Summon quest not archived after completion");
    }
  }

  private void diagnose(Path path) throws Exception {
    var report = QuestDeadlockDoctor.inspect(path, OWNER, OWNER);
    check(report.history() == 0 && report.inProgress() == pending.size() + 1, "Unexpected progress");
    for (var finding : report.findings()) {
      check(finding.code() != QuestDeadlockDoctor.Code.UNSUPPORTED_SUMMON_OBJECTIVE,
          "Unexpected UNSUPPORTED_SUMMON_OBJECTIVE finding for " + finding.quest());
    }
    try {
      QuestDeadlockDoctor.inspect(path, OWNER + 1, OWNER);
      throw new AssertionError("Accepted another owner");
    } catch (IllegalArgumentException wrongOwner) {
      check(wrongOwner.getMessage().contains("ownership"), "Unexpected ownership error");
    }
  }
}
