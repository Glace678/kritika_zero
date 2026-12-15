/*
 * 【模块职责】复验召唤目标读法、领取拒绝、旧进度保护及同关普通目标；所有意外发奖均报错。
 * 【上游入口与下游输出】zenith_quest_summon.py 准备全新隔离角色；调用真实 QuestDao、QuestRuntimeDao 和只读诊断。
 * 【线程模型与不变量】同一临时库分两次重开；不改等级或任务条件，不制造完成状态，不发奖励。
 * 【安全修改指南（供人类与轻量 AI 阅读）】保留新旧入口、批交、错误归属、普通击杀和同关普通任务对照。
 */
package org.jfzr.world.quest;

import static org.jfzr.world.quest.QuestSummonParity.check;

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.TreeMap;
import org.jfzr.data.Database;
import org.jfzr.data.dao.QuestDao;
import org.jfzr.data.dao.QuestRulesDao;
import org.jfzr.data.dao.QuestRuntimeDao;

public final class QuestSummonRegression {
  private static final long OWNER = 1;
  private static final String UNSUPPORTED = "ACCEPT_CONDITION_UNSUPPORTED|SummonNpcHuntingCount";
  private final QuestRuntimeDao runtime;
  private final QuestDao quests;
  private final QuestRulesDao rules;
  private final TreeMap<String, QuestSummonRequirement> pending = new TreeMap<>();
  private final List<String> named = new ArrayList<>();
  private final List<String> controls = new ArrayList<>();

  private QuestSummonRegression(Database db) {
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

  private void fresh() {
    for (String id : pending.keySet()) {
      reject(id, "AVAILABLE");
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

  private void reject(String id, String state) {
    var definition = quests.definition(id);
    check(state.equals(quests.stateOf(OWNER, id)), "Unexpected initial state");
    check(!quests.accept(OWNER, definition), "Legacy acceptance must not issue an ordinary target");
    check(!quests.submit(OWNER, id), "Legacy submission must not archive a pending target");
    rejected(runtime.accept(OWNER, id), UNSUPPORTED);
    rejected(runtime.complete(OWNER, id, "", false), "NOT_COMPLETABLE");
    rejected(runtime.complete(OWNER, id, "", true), "NOT_COMPLETABLE");
    check(state.equals(quests.stateOf(OWNER, id)), "Request changed stored state");
    System.out.printf("rejected=%s state=%s legacy=2 runtime=3%n", id, state);
  }

  private static void rejected(QuestRuntimeDao.Outcome outcome, String code) {
    check(!outcome.ok() && !outcome.changed() && code.equals(outcome.code()), "Unexpected rejection");
    unchangedReward(outcome);
  }

  private static void unchangedReward(QuestRuntimeDao.Outcome outcome) {
    check(outcome.items().isEmpty() && outcome.removed().isEmpty(), "Inventory changed");
    check(outcome.progression() == null && outcome.promotion() == null, "Character progressed");
    check(outcome.oldGold() == outcome.gold(), "Gold changed");
  }

  private void legacy(Path path) throws Exception {
    QuestSummonParity.wire(quests);
    check(runtime.refresh(OWNER).isEmpty(), "Restoring the old state changed it");
    int probes = 0;
    for (var entry : pending.entrySet()) {
      String id = entry.getKey();
      reject(id, "ACCEPTED");
      quests.initializeObjectives(OWNER, id);
      for (String sameStage : named) {
        var goal = quests.killConditions(quests.definition(sameStage)).getFirst();
        String stage = entry.getValue().approvedStage();
        check(stage.equals(goal.approvedStages()), "Control must use the same stage");
        check(!quests.recordKill(OWNER, id, stage, goal.key()), "Ordinary ID satisfied summon target");
        probes++;
      }
    }
    check(runtime.refresh(OWNER).isEmpty(), "Ordinary kills changed summon state");
    diagnose(path);
    System.out.printf("legacy=%d ordinaryProbes=%d refreshes=2 wrongOwner=1%n", pending.size(), probes);
  }

  private void diagnose(Path path) throws Exception {
    var report = QuestDeadlockDoctor.inspect(path, OWNER, OWNER);
    check(report.history() == 0 && report.inProgress() == pending.size() + 1, "Unexpected progress");
    int seen = 0;
    for (var finding : report.findings()) {
      if (finding.code() == QuestDeadlockDoctor.Code.UNSUPPORTED_SUMMON_OBJECTIVE) {
        var target = pending.get(finding.quest());
        check(target != null, "Wrong active quest flagged");
        String detail = "SummonNpcHuntingCount=" + target.count() + ";ApprovedStages=" + target.approvedStage();
        check(detail.equals(finding.requirement()), "Changed requirement");
        System.out.printf("diagnosed=%s required=%d stage=%s%n",
            finding.quest(), target.count(), target.approvedStage());
        seen++;
      }
    }
    check(seen == pending.size(), "Missing diagnosis");
    try {
      QuestDeadlockDoctor.inspect(path, OWNER + 1, OWNER);
      throw new AssertionError("Accepted another owner");
    } catch (IllegalArgumentException wrongOwner) {
      check(wrongOwner.getMessage().contains("ownership"), "Unexpected ownership error");
    }
  }
}
