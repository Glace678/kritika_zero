/*
 * 【模块职责】选择无发布人、无接取奖励的引导任务，独立用启用 XML 核验存档、剩余目标和只读诊断。
 * 【上游入口与下游输出】QuestGuideSessionRegression 传入原始目录、实际上下文及合成角色；不向客户端写状态。
 * 【线程模型与不变量】单测试线程，沿用现有 DAO 查询；不构造完成、掉落、物品、NPC 或等级。
 * 【安全修改指南（供人类与轻量 AI 阅读）】按源数据更新目标类型，不能把持有道具条件当作使用道具计数。
 */
package org.jfzr.world.quest;

import java.nio.file.Path;
import java.sql.Connection;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import org.jfzr.data.dao.QuestDao;
import org.jfzr.data.dao.QuestRulesDao;
import org.jfzr.game.GameContext;

final class QuestGuideData {
  static final String NPC_CONTROL = "Information_Mentor_001";
  private static final Set<String> CLEAN = Set.of("character_inventory", "character_stage_license",
      "character_class_change", "character_exp_event", "character_quest_history", "character_quest_title",
      "character_quest_permanent_stat", "character_quest_equip_unlock");

  record Goal(QuestDao.Active active, Map<String, String> items) {}

  private QuestGuideData() {}

  static Map<String, Goal> select(GameContext game, Connection view, Path root, List<String> expected)
      throws Exception {
    var source = QuestXmlCorpus.read(root.resolve("Common/Database"));
    var selected = new TreeMap<String, Goal>();
    for (String id : expected) {
      var rule = source.enabled().get(id).rule();
      check(rule.equals(QuestRulesDao.find(view, id)), "XML does not match stored definition");
      check(rule.category().equals("GUIDE") && rule.accept().children().size() == 1, "Guide selection");
      check(rule.accept().value("Level").equals("(1 , 150)"), "Level window");
      check(rule.root().value("AcceptNpc").isBlank(), "Named issuer in enabled XML");
      var def = game.quests().definition(id);
      check(def != null && (def.acceptNpc() == null || def.acceptNpc().isBlank()), "Named issuer in DAO");
      noAcceptanceAward(rule);
      check(selected.put(id, goal(rule)) == null, "Duplicate guide");
    }
    var control = source.enabled().get(NPC_CONTROL).rule();
    check(control.equals(QuestRulesDao.find(view, NPC_CONTROL)), "Control definition drift");
    check(control.root().value("AcceptNpc").equals("PvpLobby_Board"), "Check the issuer control");
    check(game.quests().definition(NPC_CONTROL).acceptNpc().equals("PvpLobby_Board"), "Issuer lookup drift");
    noAcceptanceAward(control);
    check(selected.size() == 21, "Unexpected sample size");
    return selected;
  }

  private static void noAcceptanceAward(QuestRulesDao.Rule rule) {
    var reward = rule.reward("ACCEPT");
    check(reward.name().equals("AcceptReward") && reward.children().stream().allMatch(
        QuestRulesDao.Value::empty), "Nonempty acceptance reward");
  }

  private static Goal goal(QuestRulesDao.Rule rule) {
    var complete = rule.complete();
    var items = complete.child("Items").pairs();
    var goals = new ArrayList<QuestDao.Objective>();
    for (var npc : complete.child("NpcConditions").children()) {
      String key = npc.value("Key");
      var stages = npc.child("ApprovedStages").strings();
      check(npc.value("Type").equals("ID") && !key.isBlank(), "Unexpected NPC condition");
      check(npc.number("Value", 0) == 1 && stages.size() == 1, "Unexpected NPC count");
      goals.add(new QuestDao.Objective("ID", key, 1, 1, stages.getFirst()));
    }
    goals.sort(Comparator.comparing(QuestDao.Objective::key));
    var counts = new ArrayList<QuestDao.StageObjective>();
    for (var condition : complete.child("StageConditions").children()) {
      var values = condition.child("value");
      check(values.value("ClearAllSector").equals("1") && values.children().size() == 1, "Stage counter");
      counts.add(new QuestDao.StageObjective(condition.value("key"), 1, 0));
    }
    var active = new QuestDao.Active(rule.id(), "ACCEPTED", List.copyOf(goals), List.copyOf(counts));
    return new Goal(active, Map.copyOf(items));
  }

  static void untouched(Connection view, int roles, int accepted) throws Exception {
    check(number(view, "SELECT COUNT(*) FROM account") == roles, "Unexpected account count");
    check(number(view, "SELECT COUNT(*) FROM game_character") == roles, "Unexpected character count");
    String unmodified = """
        SELECT COUNT(*) FROM game_character WHERE level=1 AND class_id=27 AND exp=0 AND gold=0 AND dia=0
        """;
    check(number(view, unmodified) == roles, "Starting level, class or wallet changed");
    for (String table : CLEAN) {
      check(number(view, "SELECT COUNT(*) FROM " + table) == 0, "Unexpected mutation: " + table);
    }
    check(number(view, "SELECT COUNT(*) FROM character_quest_reward_event") == accepted, "Event count");
    if (accepted == 0) {
      for (String table : List.of("character_quest", "character_quest_counter", "character_quest_objective")) {
        check(number(view, "SELECT COUNT(*) FROM " + table) == 0, "Not an empty fixture: " + table);
      }
    }
  }

  static void persisted(GameContext game, Connection view, long role, Map<String, Goal> expected)
      throws Exception {
    untouched(view, 1, expected.size());
    var snapshot = game.quests().snapshot(role);
    var observed = new TreeMap<String, QuestDao.Active>();
    for (var active : snapshot.active()) {
      check(observed.put(active.questId(), active) == null, "Duplicate active quest");
    }
    check(snapshot.completed().isEmpty() && observed.keySet().equals(expected.keySet()), "Wrong active IDs");
    for (var entry : expected.entrySet()) {
      check(entry.getValue().active().equals(observed.get(entry.getKey())), "Persisted goal mismatch");
    }
    verifyAcceptRows(view, role, expected.keySet());
    String stage = """
        SELECT COUNT(*) FROM character_quest_counter WHERE kind='CLEAR' AND required_count=1
        AND remaining_count=1
        """;
    check(number(view, stage) == 10 && number(view, "SELECT COUNT(*) FROM character_quest_counter") == 10,
        "Wrong stage counter total");
    check(number(view, "SELECT COUNT(*) FROM character_quest_objective") == 6, "Wrong NPC counter total");
  }

  private static void verifyAcceptRows(Connection view, long role, Set<String> ids) throws Exception {
    String sql = """
        SELECT q.quest_id FROM character_quest q JOIN character_quest_reward_event e
        ON q.character_id=e.character_id AND q.quest_id=e.quest_id
        WHERE q.character_id=? AND q.state='ACCEPTED' AND q.state_num=3 AND q.source='quest-runtime'
        AND q.completed_at IS NULL AND q.accepted_at IS NOT NULL AND e.event='ACCEPT' AND e.selected_item=''
        """;
    var seen = new java.util.TreeSet<String>();
    try (var statement = view.prepareStatement(sql)) {
      statement.setLong(1, role);
      try (var rows = statement.executeQuery()) {
        while (rows.next()) {
          check(seen.add(rows.getString(1)), "Repeated acceptance");
        }
      }
    }
    check(seen.equals(ids), "Acceptance rows diverged");
    check(number(view, "SELECT COUNT(*) FROM character_quest WHERE state<>'AVAILABLE'") == ids.size(),
        "Unexpected quest rows");
    String control = "SELECT COUNT(*) FROM character_quest WHERE quest_id='Information_Mentor_001'"
        + " AND state='AVAILABLE' AND accepted_at IS NULL";
    check(number(view, control) == 1, "Issuer control accepted");
  }

  static void inspect(Path file, Connection view, long owner, long role, Map<String, Goal> expected)
      throws Exception {
    long before = number(view, "PRAGMA data_version");
    var report = QuestDeadlockDoctor.inspect(file, owner, role);
    check(report.inProgress() == expected.size() && report.history() == 0, "Wrong diagnosis history");
    var findings = new ArrayList<QuestDeadlockDoctor.Finding>();
    for (var entry : expected.entrySet()) {
      for (var item : entry.getValue().items().entrySet()) {
        findings.add(new QuestDeadlockDoctor.Finding(QuestDeadlockDoctor.Code.COLLECTION_PENDING,
            entry.getKey(), item.getKey(), Long.parseLong(item.getValue())));
      }
    }
    check(findings.size() == 6 && findings.equals(report.findings()), "Wrong collection deficits");
    try {
      QuestDeadlockDoctor.inspect(file, owner + 1, role);
      throw new AssertionError("Foreign owner not refused");
    } catch (IllegalArgumentException expectedOwnerFailure) {
      check(expectedOwnerFailure.getMessage().contains("owner"), "Unexpected refusal cause");
    }
    check(number(view, "PRAGMA data_version") == before, "Doctor changed persistence");
  }

  static long number(Connection view, String sql) throws Exception {
    try (var statement = view.createStatement(); var row = statement.executeQuery(sql)) {
      check(row.next(), "Missing scalar");
      return row.getLong(1);
    }
  }

  static void check(boolean passed, String message) {
    if (!passed) {
      throw new AssertionError(message);
    }
  }
}
