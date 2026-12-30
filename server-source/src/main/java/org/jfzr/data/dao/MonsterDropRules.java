// 【模块职责】逐项读取与采样原版类别、必掉、随机及特定奖励定义。
// 【上游入口与下游输出】同一原版业务接口读取原有 SQLite 表；不改变表结构、返回码或客户端协议。
// 【线程模型与不变量】沿用每次调用的数据库连接和事务边界，不能越过角色与账号归属。
// 【安全修改指南（供人类与轻量 AI 阅读）】改结算或查询同时检查成功、拒绝和回滚路径，不使用真实存档。
package org.jfzr.data.dao;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

final class MonsterDropRules {
  private static void addWeights(List<Double> weights, List<QuestRulesDao.Value> rows) {
    for (var row : rows) {
      weights.add(RewardInputs.number(row.value("Probability"), 0.0));
    }
  }

  private static MonsterLootDao.Item specificItem(MonsterLootDao owner, Connection db,
      QuestRulesDao.Value row, String id) throws Exception {
    int pieces = between(owner, row.value("DropCount"), 1);
    var item = MonsterLootEquipment.specific(db, id, pieces);
    return MonsterLootEquipment.enhance(owner, db, item, row.value("RandomEnhanceInfoId"));
  }

  private static void addGold(MonsterLootDao owner, Connection db, QuestRulesDao.Value gold,
      List<MonsterLootDao.Item> drops, int level, QuestRulesDao.Value npc, int fallbackCount) throws Exception {
    int count = between(owner, gold.value("DropCount"), fallbackCount);
    for (int pile = 0; pile < count; pile++) {
      drops.add(MonsterLootEquipment.gold(owner, db, gold, level, npc));
    }
  }

  private static boolean hasPositiveWeight(List<Double> weights) {
    double total = 0.0;
    for (double weight : weights) {
      if (!Double.isFinite(weight) || weight < 0.0) {
        return true;
      }
      total += weight;
    }
    return total > 0.0;
  }

  static void randomDrops(MonsterLootDao owner, Connection db, QuestRulesDao.Value rule,
      List<MonsterLootDao.Item> drops, String stage, int level, String levelRange, QuestRulesDao.Value npc)
      throws Exception {
    var choices = MonsterCategoryDrops.filterMatchingDropInfos(
        rule.child("DropInfos").children(), stage, level);
    var gold = rule.child("Gold");
    var equipment = rule.child("Equipable");
    var weights = new ArrayList<Double>();
    weights.add(RewardInputs.number(rule.value("DropNothingProbability"), 0.0));
    weights.add(RewardInputs.number(gold.value("Probability"), 0.0));
    weights.add(RewardInputs.number(equipment.value("Probability"), 0.0));
    addWeights(weights, choices);
    int rolls = drawCount(owner, RewardInputs.number(rule.value("DropCount"), 0.0));
    if (rolls <= 0 || !hasPositiveWeight(weights)) {
      return;
    }
    for (int roll = 0; roll < rolls; roll++) {
      int index = owner.choose(weights);
      if (index == 0) {
        continue;
      }
      switch (index) {
        case 1 -> addGold(owner, db, gold, drops, level, npc, 1);
        case 2 -> drops.add(MonsterLootEquipment.equipment(owner, db, equipment, levelRange));
        default -> addSpecific(owner, db, choices.get(index - 3), drops, stage, level);
      }
    }
  }

  static void sureDrops(MonsterLootDao owner, Connection db, QuestRulesDao.Value rule,
      List<MonsterLootDao.Item> drops, String stage, int level, String levelRange, QuestRulesDao.Value npc)
      throws Exception {
    addGold(owner, db, rule.child("Gold"), drops, level, npc, 0);
    var equipment = rule.child("Equipable");
    int count = between(owner, equipment.value("DropCount"), 0);
    for (int index = 0; index < count; index++) {
      drops.add(MonsterLootEquipment.equipment(owner, db, equipment, levelRange));
    }
    var specific = rule.child("Specific");
    var choices = MonsterCategoryDrops.filterMatchingDropInfos(
        specific.child("DropInfos").children(), stage, level);
    if (choices.isEmpty()) {
      return;
    }
    int rolls = between(owner, specific.value("DropCount"), 0);
    if (rolls <= 0) {
      return;
    }
    var weights = new ArrayList<Double>();
    addWeights(weights, choices);
    if (!hasPositiveWeight(weights)) {
      return;
    }
    for (int roll = 0; roll < rolls; roll++) {
      addSpecific(owner, db, choices.get(owner.choose(weights)), drops, stage, level);
    }
  }

  static void addSpecific(MonsterLootDao owner, Connection db, QuestRulesDao.Value rule,
      List<MonsterLootDao.Item> drops, String stage, int level) throws Exception {
    if (!MonsterCategoryDrops.matchesDropCondition(rule, stage, level)) {
      return;
    }
    String id = rule.value("Id");
    if (id.isBlank()) {
      id = rule.value("ItemId");
    }
    if (!"DropNothing".equals(id)) {
      drops.add(specificItem(owner, db, rule, id));
    }
  }

  static int drawCount(MonsterLootDao owner, double amount) {
    if (Double.isFinite(amount) && !(amount < 0.0) && !(amount > 1024.0)) {
      return (int) amount + (owner.random.nextDouble() < amount - Math.floor(amount) ? 1 : 0);
    }
    throw new IllegalArgumentException("Invalid loot count");
  }

  static int between(MonsterLootDao owner, String betweenKey, int betweenIndex) {
    if (betweenKey != null && !betweenKey.isBlank()) {
      int[] currentRange = MonsterLootDao.range(betweenKey);
      return owner.random.nextInt(currentRange[0], currentRange[1] + 1);
    }
    return betweenIndex;
  }

  static double required(Map<String, Double> lookup, String requiredKey) {
    Double doubleValue = lookup.get(requiredKey);
    if (doubleValue == null) {
      throw new IllegalArgumentException("Missing NPC Gold scalar: " + requiredKey);
    }
    return doubleValue;
  }

  static QuestRulesDao.Value readConfiguredDropRule(
      Connection connection, String text, String localDeathKey, String localValue)
      throws Exception {
    QuestRulesDao.Value value5;
    try (PreparedStatement findMonsterLootRule =
        connection.prepareStatement(
            "SELECT definition_xml FROM monster_loot_rule WHERE rule_id=? AND difficulty=? AND rank=?")) {
      findMonsterLootRule.setString(1, text);
      findMonsterLootRule.setString(2, localDeathKey);
      findMonsterLootRule.setString(3, localValue);

      try (ResultSet rows2 = findMonsterLootRule.executeQuery()) {
        if (!rows2.next()) {
          throw new IllegalArgumentException(
              "Missing enabled CN loot rule: " + text + "/" + localDeathKey + "/" + localValue);
        }

        value5 = QuestRulesDao.parse(rows2.getString(1));
      }
    }

    return value5;
  }
}
