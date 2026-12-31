// 【模块职责】按源表检查道具、合成与可交付任务的目标。
// 【上游入口与下游输出】同一原版业务接口读取原有 SQLite 表；不改变表结构、返回码或客户端协议。
// 【线程模型与不变量】沿用每次调用的数据库连接和事务边界，不能越过角色与账号归属。
// 【安全修改指南（供人类与轻量 AI 阅读）】改结算或查询同时检查成功、拒绝和回滚路径，不使用真实存档。
package org.jfzr.data.dao;

import java.sql.Connection;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.jfzr.world.quest.QuestCompletionSupport;
import org.jfzr.world.quest.QuestNpcScope;
import org.jfzr.world.quest.QuestSummonRequirement;

final class QuestCollectionProgress {
  private static final String PENDING_OBJECTIVE = "SELECT EXISTS(SELECT 1 FROM character_quest_objective"
      + " WHERE character_id=? AND quest_id=? AND remaining_count>0)";
  private static final String PENDING_COUNTER = "SELECT EXISTS(SELECT 1 FROM character_quest_counter"
      + " WHERE character_id=? AND quest_id=? AND remaining_count>0)";

  static boolean ready(Connection db, long role, QuestRulesDao.Rule rule) throws Exception {
    if (!QuestNpcScope.problem(db, role, rule).isEmpty()
        || hasUnsupportedHitCondition(rule.complete())
        || !QuestCompletionSupport.unsupportedField(rule).isEmpty()) {
      return false;
    }
    var complete = rule.complete();
    if (!complete.child("Classes").strings().isEmpty()
        && !matchesCompleteClasses(rule, QuestEligibilityRules.role(db, role).classCode())) {
      return false;
    }
    // Keep the objective-before-counter short circuit; an unfinished objective settles this question.
    if (QuestEligibilityRules.number(db, PENDING_OBJECTIVE, role, rule.id()) != 0
        || QuestEligibilityRules.number(db, PENDING_COUNTER, role, rule.id()) != 0) {
      return false;
    }
    var summon = QuestSummonRequirement.find(rule);
    if (summon.isPresent()
        && !QuestStageObjectives.summonCounterCompleted(db, role, rule.id(), summon.get())) {
      return false;
    }
    return ownsCollectedItems(db, role, complete)
        && completionFieldsSupported(db, role, rule, complete)
        && stageConditionsReady(db, role, rule);
  }

  static boolean matchesCompleteClasses(QuestRulesDao.Rule rule, String classCode) {
    var classes = rule.complete().child("Classes").strings();
    return classes.isEmpty() || (classCode != null && classes.contains(classCode));
  }

  static boolean hasUnsupportedHitCondition(QuestRulesDao.Value complete) {
    for (var stage : complete.child("StageConditions").children()) {
      if (hasUnsupportedStageHit(stage.child("value"))) {
        return true;
      }
    }
    return false;
  }

  private static boolean hasUnsupportedStageHit(QuestRulesDao.Value stageValue) {
    for (var condition : stageValue.child("GotHitBySpecificNpcs").children()) {
      if (!condition.value("Type").equalsIgnoreCase("NONE") || !condition.value("Key").isBlank()) {
        return true;
      }
    }
    return false;
  }

  static boolean allowsExpirableItems(QuestRulesDao.Rule rule) {
    return allowsExpirableItems(rule.complete());
  }

  private static boolean allowsExpirableItems(QuestRulesDao.Value complete) {
    String raw = complete.child("IsAllowExpirableItems").text().trim();
    return raw.isEmpty() || (!raw.equalsIgnoreCase("false") && !raw.equals("0"));
  }

  private static boolean ownsCollectedItems(Connection db, long role, QuestRulesDao.Value complete)
      throws Exception {
    boolean allowExpirable = allowsExpirableItems(complete);
    for (var item : complete.child("Items").pairs().entrySet()) {
      if (RewardInventory.count(db, role, item.getKey(), allowExpirable)
          < Long.parseLong(item.getValue())) {
        return false;
      }
    }
    return true;
  }

  private static boolean completionFieldsSupported(Connection db, long role, QuestRulesDao.Rule rule,
      QuestRulesDao.Value complete) throws Exception {
    for (var field : complete.children()) {
      if (field.name().equals("EnhanceItems")) {
        if (QuestCompletionSupport.meaningful(field)
            && !QuestEnhancementObjective.recorded(db, role, rule)) {
          return false;
        }
        continue;
      }
      if (!QuestCompletionSupport.COMPLETION_FIELDS.contains(field.name())
          && QuestCompletionSupport.meaningful(field)) {
        return false;
      }
    }
    return true;
  }

  private static boolean stageConditionsReady(Connection db, long role, QuestRulesDao.Rule rule)
      throws Exception {
    for (var stage : rule.complete().child("StageConditions").children()) {
      if (!QuestStageObjectives.chainCounterCompleted(db, role, rule.id(), stage)) {
        return false;
      }
      for (var field : stage.child("value").children()) {
        if (!QuestCompletionSupport.STAGE_FIELDS.contains(field.name())
            && QuestCompletionSupport.meaningful(field)) {
          return false;
        }
      }
    }
    return true;
  }

  /**
   * Add only quest items named by the active CN definition, for this NPC/rank, stage and
   * difficulty. The caller already owns the same IMMEDIATE transaction as the death record. Count
   * only unclaimed drops in this reachable sector: abandoning an old run must not stall a quest.
   */
  static void appendCollectibles(
      Connection inputConnection,
      long owner,
      String run,
      String sector,
      String stage,
      String difficulty,
      String npc,
      String rank,
      List<MonsterLootDao.Item> drops,
      java.util.random.RandomGenerator rng)
      throws Exception {
    var active = activeItemRules(inputConnection, owner);
    if (active.isEmpty()) {
      return;
    }

    int wire =
        (int)
            QuestEligibilityRules.number(
                inputConnection,
                "SELECT wire_value FROM stage_difficulty_enum WHERE name=?",
                difficulty);
    if (wire <= 0) {
      return;
    }

    var planned = new HashMap<String, Integer>();
    for (var currentItem : drops) {
      planned.merge(currentItem.id(), currentItem.count(), Integer::sum);
    }

    var awarded = new HashSet<String>();
    for (var rule : active) {
      if (!QuestStageObjectives.difficulty(inputConnection, rule, wire)) {
        continue;
      }

      var needed = rule.complete().child("Items").pairs();
      appendRuleCollectibles(
          inputConnection,
          new QuestRuntimeDao.QuestDropContext(owner, run, sector, stage, npc, rank),
          drops,
          rng,
          planned,
          awarded,
          rule,
          needed);
    }
  }

  static List<QuestRulesDao.Rule> activeItemRules(Connection inputConnection, long owner)
      throws Exception {
    try (var findCharacterQuest =
        inputConnection.prepareStatement(
            """
            SELECT d.quest_id,d.category,d.level,d.definition_xml FROM character_quest a
            JOIN quest_rule_definition d ON d.quest_id=a.quest_id
            WHERE a.character_id=? AND a.state IN ('ACCEPTED','COMPLETABLE')
            AND instr(d.definition_xml,'<Items type=')>0 ORDER BY d.quest_id
            """)) {
      findCharacterQuest.setLong(1, owner);
      try (var rows = findCharacterQuest.executeQuery()) {
        return readItemRules(rows);
      }
    }
  }

  private static List<QuestRulesDao.Rule> readItemRules(ResultSet rows) throws Exception {
    var result = new ArrayList<QuestRulesDao.Rule>();
    while (rows.next()) {
      var currentRule = new QuestRulesDao.Rule(rows.getString(1), rows.getString(2), rows.getInt(3),
          QuestRulesDao.parse(rows.getString(4)));
      if (!currentRule.complete().child("Items").children().isEmpty()) {
        result.add(currentRule);
      }
    }
    return result;
  }

  static Set<String> refreshInventoryItem(Connection inputConnection, long owner, String id)
      throws Exception {
    Set<String> changed = new HashSet<>();
    for (var rule : activeItemRules(inputConnection, owner)) {
      if (rule.complete().child("Items").pairs().containsKey(id)
          && QuestActionCoordinator.refresh(inputConnection, owner, rule)) {
        changed.add(rule.id());
      }
    }
    return Set.copyOf(changed);
  }

  static void appendRuleCollectibles(
      Connection inputConnection,
      QuestRuntimeDao.QuestDropContext context,
      List<MonsterLootDao.Item> drops,
      java.util.random.RandomGenerator rng,
      Map<String, Integer> planned,
      Set<String> awarded,
      QuestRulesDao.Rule rule,
      Map<String, String> needed)
      throws Exception {
    long owner = context.owner();
    String run = context.run(), sector = context.sector(), stage = context.stage();
    String npc = context.npc(), rank = context.rank();
    boolean allowExpirable = allowsExpirableItems(rule);

    for (var drop : rule.root().child("QuestItemDropInfos").children()) {
      var id = drop.value("ItemId");
      var stages = drop.child("Stages").strings();
      String kind = drop.value("Type"), key = drop.value("Key");
      if (!needed.containsKey(id)
          || awarded.contains(id)
          || (!stages.isEmpty() && !stages.contains(stage))) {
        continue;
      }

      if (!(("ID".equalsIgnoreCase(kind) && npc.equals(key))
          || ("RANK".equalsIgnoreCase(kind) && rank.equalsIgnoreCase(key)))) {
        continue;
      }

      long deficit =
          Long.parseLong(needed.get(id))
              - RewardInventory.count(inputConnection, owner, id, allowExpirable)
              - planned.getOrDefault(id, 0)
              - QuestEligibilityRules.number(
                  inputConnection,
                  "SELECT COALESCE(sum(quantity),0) FROM monster_ground_loot WHERE character_id=?"
                      + " AND run_id=? AND sector_id=? AND item_id=? AND state='GROUND'",
                  owner,
                  run,
                  sector,
                  id);
      double probability = Double.parseDouble(drop.value("Probability"));
      if (deficit <= 0
          || !Double.isFinite(probability)
          || probability <= 0
          || probability > 1
          || probability < 1 && rng.nextDouble() >= probability) {
        continue;
      }

      appendDefinedCollectible(inputConnection, id, drops, awarded);
    }
  }

  static void appendDefinedCollectible(
      Connection inputConnection, String id, List<MonsterLootDao.Item> drops, Set<String> awarded)
      throws SQLException {
    try (var findItemInfo =
        inputConnection.prepareStatement(
            "SELECT grade FROM ItemInfo i JOIN inventory_tab_map t ON t.code=i.InventoryTab AND"
                + " t.code<>'PENDING' WHERE i.Id=? ORDER BY i.row_id LIMIT 1")) {
      findItemInfo.setString(1, id);
      try (var rows = findItemInfo.executeQuery()) {
        if (!rows.next()) {
          return;
        }
        // missing original item is not a licence to invent an ID
        drops.add(
            new MonsterLootDao.Item(
                id, 1, 0, java.util.Objects.toString(rows.getString(1), ""), Map.of()));
        awarded.add(id);
      }
    }
  }
}
