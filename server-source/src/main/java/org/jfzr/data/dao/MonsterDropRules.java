// 【模块职责】逐项读取与采样原版类别、必掉、随机及特定奖励定义。
// 【上游入口与下游输出】同一原版业务接口读取原有 SQLite 表；不改变表结构、返回码或客户端协议。
// 【线程模型与不变量】沿用每次调用的数据库连接和事务边界，不能越过角色与账号归属。
// 【安全修改指南（供人类与轻量 AI 阅读）】改结算或查询同时检查成功、拒绝和回滚路径，不使用真实存档。
package org.jfzr.data.dao;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collection;
import java.util.List;
import java.util.Map;

final class MonsterDropRules {
  static void npcList(MonsterLootDao owner,
      Connection connection,
      QuestRulesDao.Value inputValue,
      List<MonsterLootDao.Item> itemList,
      int npcListIndex,
      QuestRulesDao.Value localValue)
      throws Exception {
    List<QuestRulesDao.Value> valueList =
        inputValue.child("Items").children().stream()
            .filter(value2 -> !value2.value("Id").isBlank())
            .toList();
    ArrayList entries = new ArrayList();
    entries.add(RewardInputs.number(inputValue.value("DropNothingProbability"), 0.0));
    valueList.forEach(value3 -> entries.add(RewardInputs.number(value3.value("Probability"), 0.0)));
    int currentDrawCount = drawCount(owner, RewardInputs.number(inputValue.value("ItemDropCount"), 1.0));

    for (int index = 0; index < currentDrawCount; index++) {
      int currentChoose = owner.choose(entries);
      if (currentChoose != 0) {
        QuestRulesDao.Value currentValue = (QuestRulesDao.Value) valueList.get(currentChoose - 1);
        String value4 = currentValue.value("Id");
        if (!value4.equals("DropNothing")) {
          itemList.add(
              value4.equals("Gold")
                  ? MonsterLootEquipment.gold(owner, connection, QuestRulesDao.EMPTY, npcListIndex, localValue)
                  : MonsterLootEquipment.enhance(owner,
                      connection,
                      MonsterLootEquipment.specific(
                          connection, value4, between(owner, currentValue.value("DropCount"), 1)),
                      currentValue.value("RandomEnhanceInfoId")));
        }
      }
    }
  }

  static void categoryDrops(MonsterLootDao owner,
      Connection connection,
      Collection<String> values,
      List<MonsterLootDao.Item> itemList,
      String categoryDropsKey,
      int categoryDropsIndex,
      QuestRulesDao.Value inputValue)
      throws Exception {
    for (String text : values) {
      QuestRulesDao.Value currentValue =
          MonsterLootEquipment.definition(connection, "monster_loot_category", "category_id", text);
      if (currentValue.empty()) {
        throw new IllegalArgumentException("Missing active CN category drop: " + text);
      }

      double currentNumber = RewardInputs.number(currentValue.value("DropProbability"), 0.0);
      double localNumber = RewardInputs.number(currentValue.value("DropCount"), 0.0);
      if (!Double.isFinite(currentNumber) || currentNumber < 0.0) {
        throw new IllegalArgumentException("Invalid category drop percent: " + text);
      }

      if (currentNumber == 0.0
          || localNumber == 0.0
          || owner.random.nextDouble() * 100.0 >= currentNumber) {
        continue;
      }

      List<QuestRulesDao.Value> valueList = currentValue.child("DropInfos").children();
      ArrayList entries = new ArrayList();
      entries.add(RewardInputs.number(currentValue.child("Gold").value("Probability"), 0.0));
      valueList.forEach(localValue -> entries.add(RewardInputs.number(localValue.value("Probability"), 0.0)));
      int index = 0;

      for (int currentDrawCount = drawCount(owner, localNumber); index < currentDrawCount; index++) {
        int currentChoose = owner.choose(entries);
        if (currentChoose == 0) {
          int currentIndex = 0;

          for (int currentBetween = between(owner, currentValue.child("Gold").value("DropCount"), 0);
              currentIndex < currentBetween;
              currentIndex++) {
            itemList.add(
                MonsterLootEquipment.gold(owner, connection, currentValue.child("Gold"), categoryDropsIndex, inputValue));
          }
        } else {
          int number2 = itemList.size();
          QuestRulesDao.Value value2 = (QuestRulesDao.Value) valueList.get(currentChoose - 1);
          addSpecific(owner, connection, value2, itemList, categoryDropsKey, categoryDropsIndex);
          if (itemList.size() > number2 && value2.value("RandomEnhanceInfoId").isBlank()) {
            itemList.set(
                number2,
                MonsterLootEquipment.enhance(owner,
                    connection,
                    (MonsterLootDao.Item) itemList.get(number2),
                    currentValue.value("RandomEnhanceInfoId")));
          }
        }
      }
    }
  }

  static void randomDrops(MonsterLootDao owner,
      Connection connection,
      QuestRulesDao.Value inputValue,
      List<MonsterLootDao.Item> itemList,
      String randomDropsKey,
      int randomDropsIndex,
      String inputRandomDropsKey,
      QuestRulesDao.Value localValue)
      throws Exception {
    List<QuestRulesDao.Value> valueList = inputValue.child("DropInfos").children();
    ArrayList entries = new ArrayList();
    entries.add(RewardInputs.number(inputValue.value("DropNothingProbability"), 0.0));
    entries.add(RewardInputs.number(inputValue.child("Gold").value("Probability"), 0.0));
    entries.add(RewardInputs.number(inputValue.child("Equipable").value("Probability"), 0.0));
    valueList.forEach(value2 -> entries.add(RewardInputs.number(value2.value("Probability"), 0.0)));
    int currentDrawCount = drawCount(owner, RewardInputs.number(inputValue.value("DropCount"), 0.0));

    for (int index = 0; index < currentDrawCount; index++) {
      int currentChoose = owner.choose(entries);
      if (currentChoose != 0) {
        if (currentChoose == 1) {
          int currentIndex = 0;

          for (int currentBetween = between(owner, inputValue.child("Gold").value("DropCount"), 1);
              currentIndex < currentBetween;
              currentIndex++) {
            itemList.add(
                MonsterLootEquipment.gold(owner, connection, inputValue.child("Gold"), randomDropsIndex, localValue));
          }
        } else if (currentChoose == 2) {
          itemList.add(
              MonsterLootEquipment.equipment(owner, connection, inputValue.child("Equipable"), inputRandomDropsKey));
        } else {
          addSpecific(owner,
              connection,
              (QuestRulesDao.Value) valueList.get(currentChoose - 3),
              itemList,
              randomDropsKey,
              randomDropsIndex);
        }
      }
    }
  }

  static void sureDrops(MonsterLootDao owner,
      Connection connection,
      QuestRulesDao.Value inputValue,
      List<MonsterLootDao.Item> itemList,
      String sureDropsKey,
      int sureDropsIndex,
      String inputSureDropsKey,
      QuestRulesDao.Value localValue)
      throws Exception {
    int index = 0;

    for (int currentBetween = between(owner, inputValue.child("Gold").value("DropCount"), 0);
        index < currentBetween;
        index++) {
      itemList.add(MonsterLootEquipment.gold(owner, connection, inputValue.child("Gold"), sureDropsIndex, localValue));
    }

    index = 0;

    for (int localBetween = between(owner, inputValue.child("Equipable").value("DropCount"), 0);
        index < localBetween;
        index++) {
      itemList.add(MonsterLootEquipment.equipment(owner, connection, inputValue.child("Equipable"), inputSureDropsKey));
    }

    QuestRulesDao.Value currentValue = inputValue.child("Specific");
    List<QuestRulesDao.Value> valueList = currentValue.child("DropInfos").children();
    int isEmpty = valueList.isEmpty() ? 0 : between(owner, currentValue.value("DropCount"), 0);

    for (int currentIndex = 0; currentIndex < isEmpty; currentIndex++) {
      addSpecific(owner,
          connection,
          (QuestRulesDao.Value)
              valueList.get(
                  owner.choose(
                      valueList.stream()
                          .map(value2 -> RewardInputs.number(value2.value("Probability"), 0.0))
                          .toList())),
          itemList,
          sureDropsKey,
          sureDropsIndex);
    }
  }

  static void addSpecific(MonsterLootDao owner,
      Connection connection,
      QuestRulesDao.Value inputValue,
      List<MonsterLootDao.Item> itemList,
      String addSpecificKey,
      int addSpecificIndex)
      throws Exception {
    QuestRulesDao.Value currentValue = inputValue.child("DropCondition");
    List entries = currentValue.child("StageIds").strings();
    String localValue = currentValue.value("StageIds");
    if ((entries.isEmpty() || entries.contains(addSpecificKey))
        && (localValue.isBlank()
            || Arrays.asList(localValue.split("[|,]")).contains(addSpecificKey))) {
      String value2 = currentValue.value("StageLevelRange");
      if (!value2.isBlank()) {
        int[] currentRange = MonsterLootDao.range(value2);
        if (addSpecificIndex < currentRange[0] || addSpecificIndex > currentRange[1]) {
          return;
        }
      }

      String value3 = inputValue.value("Id");
      if (value3.isBlank()) {
        value3 = inputValue.value("ItemId");
      }

      if (!value3.equals("DropNothing")) {
        itemList.add(
            MonsterLootEquipment.enhance(owner,
                connection,
                MonsterLootEquipment.specific(connection, value3, between(owner, inputValue.value("DropCount"), 1)),
                inputValue.value("RandomEnhanceInfoId")));
      }
    }
  }

  static int drawCount(MonsterLootDao owner, double amount) {
    if (Double.isFinite(amount) && !(amount < 0.0) && !(amount > 1024.0)) {
      return (int) amount + (owner.random.nextDouble() < amount - Math.floor(amount) ? 1 : 0);
    } else {
      throw new IllegalArgumentException("Invalid loot count");
    }
  }

  static int between(MonsterLootDao owner, String betweenKey, int betweenIndex) {
    if (betweenKey != null && !betweenKey.isBlank()) {
      int[] currentRange = MonsterLootDao.range(betweenKey);
      return owner.random.nextInt(currentRange[0], currentRange[1] + 1);
    } else {
      return betweenIndex;
    }
  }

  static double required(Map<String, Double> lookup, String requiredKey) {
    Double doubleValue = (Double) lookup.get(requiredKey);
    if (doubleValue == null) {
      throw new IllegalArgumentException("Missing NPC Gold scalar: " + requiredKey);
    } else {
      return doubleValue;
    }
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
