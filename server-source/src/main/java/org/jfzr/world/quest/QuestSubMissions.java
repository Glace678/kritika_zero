/*
 * 【模块职责】核对副本突发挑战的数值、职业、NPC、技能、道具条件及每张图的候选池。
 * 【上游入口与下游输出】只读 SubMissionInfo.db/.xml 与 SubMissionStageInfo.xml，输出条件记录与关卡绑定。
 * 【线程模型与不变量】离线构建；任务表不是角色战斗事实，候选池不能直接决定通关、抽取或奖励。
 * 【安全修改指南（供人类与轻量 AI 阅读）】字段增减后跑 QuestSdbRegression，逐行比较双源及固定/随机表类别。
 */
package org.jfzr.world.quest;

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.jfzr.data.dao.QuestRulesDao;
import org.jfzr.data.dao.QuestRulesDao.Value;
import org.jfzr.protocol.SdbSectorReader;

public final class QuestSubMissions {
  public record Counter(String id, int count) {}

  public record Skill(String id, int level, int bossHits, int uses) {}

  public record Range(int minimum, int maximum) {}

  public record Mission(String category, String description, int value, Range party,
      List<String> requiredClasses, List<String> excludedClasses, List<Counter> npcs, List<Counter> statuses,
      Counter action, String finalClass, List<String> lastSkills, Skill skill, List<Counter> requiredItems,
      List<Counter> limitedItems, int rewardPoints) {}

  public record Slot(String category, List<String> choices) {}

  public record Stage(List<Slot> random, List<Slot> fixed, int randomCount, Range fixedCount) {}

  private QuestSubMissions() {}

  public static Map<String, Mission> binary(Path directory) throws Exception {
    return QuestSdbReader.read(directory, QuestSdbReader.Table.SubMissionInfo, QuestSubMissions::mission);
  }

  static Mission mission(QuestSdbReader reader) {
    var row = new Mission(
        reader.text(), reader.text(), reader.integer(), new Range(reader.integer(), reader.integer()),
        reader.array(reader::text), reader.array(reader::text), reader.array(() -> counter(reader)),
        reader.array(() -> counter(reader)), counter(reader), reader.text(), reader.array(reader::text),
        new Skill(reader.text(), reader.integer(), reader.integer(), reader.integer()),
        reader.array(() -> counter(reader)), reader.array(() -> counter(reader)), reader.integer());
    reader.endWithPadding();
    return row;
  }

  private static Counter counter(QuestSdbReader reader) {
    return new Counter(reader.text(), reader.integer());
  }

  public static Map<String, Mission> xml(Path root) throws Exception {
    var document = QuestRulesDao.document(root.resolve("SubMissionInfo.xml"));
    var container = QuestRulesDao.read(document.getDocumentElement()).child("SubMissionInfo");
    var result = new LinkedHashMap<String, Mission>();
    for (Value row : container.children()) {
      String id = row.value("Id");
      if (id.isBlank() || result.putIfAbsent(id, mission(row)) != null) {
        throw new IllegalArgumentException("Invalid sub-mission ID: " + id);
      }
    }
    return Map.copyOf(result);
  }

  private static Mission mission(Value row) {
    var condition = row.child("CompleteCondition");
    var action = condition.child("NpcActionCondition");
    var skill = condition.child("SkillCondition");
    String finalHit = condition.value("FinalHitClass");
    return new Mission(row.value("SubMissionCategory"), row.value("Desc"),
        integer(condition, "Value"), range(condition.value("PartyMemberCount")),
        condition.child("IncludeClassType").strings(), condition.child("ExceptedClassType").strings(),
        counters(condition.child("NpcConditions"), "NpcId", "KillCount"),
        counters(condition.child("StatusConditions"), "StatusId", "Value"),
        new Counter(action.value("ActionId"), integer(action, "ActionCount")),
        finalHit.isBlank() ? "UNKNOWN" : finalHit,
        condition.child("LastAttackedSkills").strings(),
        new Skill(skill.value("SkillId"), integer(skill, "SkillLevel"),
            integer(skill, "BossAttackCount"), integer(skill, "UseSkillCount")),
        counters(condition.child("MustUseItems"), "ItemId", "ItemCount"),
        counters(condition.child("LimitItems"), "ItemId", "ItemCount"),
        integer(row, "RewardPoint"));
  }

  private static int integer(Value row, String name) {
    return Math.toIntExact(row.number(name, 0));
  }

  private static Range range(String text) {
    if (text.isBlank()) {
      return new Range(0, 0);
    }
    double[] pair = SdbSectorReader.parseVec(text);
    if (pair == null || pair.length != 2 || (int) pair[0] != pair[0] || (int) pair[1] != pair[1]
        || pair[0] > pair[1]) {
      throw new IllegalArgumentException("Invalid sub-mission range: " + text);
    }
    return new Range((int) pair[0], (int) pair[1]);
  }

  private static List<Counter> counters(Value group, String field, String count) {
    var result = new ArrayList<Counter>();
    for (Value row : group.children()) {
      result.add(new Counter(row.value(field), integer(row, count)));
    }
    return List.copyOf(result);
  }

  public static Map<String, Stage> stages(Path root, Map<String, Mission> missions) throws Exception {
    var document = QuestRulesDao.document(root.resolve("SubMissionStageInfo.xml"));
    var container = QuestRulesDao.read(document.getDocumentElement()).child("SubMissionStageInfo");
    var result = new LinkedHashMap<String, Stage>();
    for (Value row : container.child("SubMissionTables").children()) {
      String id = row.value("StageId");
      var stage = new Stage(slots(row.child("RandomMissionTable"), missions),
          slots(row.child("FixedMissionTable"), missions), integer(row, "RandomMissionCount"),
          range(row.value("FixedMissionCountRange")));
      if (id.isBlank() || result.putIfAbsent(id, stage) != null) {
        throw new IllegalArgumentException("Invalid sub-mission stage: " + id);
      }
    }
    return Map.copyOf(result);
  }

  private static List<Slot> slots(Value table, Map<String, Mission> missions) {
    var result = new ArrayList<Slot>();
    for (Value group : table.children()) {
      String category = group.value("key");
      List<String> choices = group.child("value").strings();
      if (category.isBlank() || choices.isEmpty()) {
        throw new IllegalArgumentException("Empty sub-mission category or group");
      }
      for (String id : choices) {
        var mission = missions.get(id);
        if (mission == null || !category.equals(mission.category())) {
          throw new IllegalArgumentException("Unknown or mismatched sub-mission: " + id);
        }
      }
      result.add(new Slot(category, choices));
    }
    return List.copyOf(result);
  }
}
