// 【模块职责】沿用原版随机源、卡牌、金币及装备定义采样每张卡的内容。
// 【上游入口与下游输出】同一原版业务接口读取原有 SQLite 表；不改变表结构、返回码或客户端协议。
// 【线程模型与不变量】沿用每次调用的数据库连接和事务边界，不能越过角色与账号归属。
// 【安全修改指南（供人类与轻量 AI 阅读）】改结算或查询同时检查成功、拒绝和回滚路径，不使用真实存档。
package org.jfzr.data.dao;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;

final class StageRewardCardDraws {
  static void drawSettlementCards(StageSettlementDao owner,
      Connection connection,
      long prepareId,
      String prepareKey,
      String inputPrepareKey,
      String localPrepareKey,
      String prepareKey2,
      int prepareIndex,
      org.jfzr.balance.RunMetrics.Snapshot stats,
      QuestRulesDao.Value currentValue,
      QuestRulesDao.Value localValue,
      int currentNumber,
      int localNumber,
      String text)
      throws Exception {
    for (int currentIndex = 0; currentIndex < prepareIndex; currentIndex++) {
      for (int localIndex = 0; localIndex < localNumber; localIndex++) {
        StageSettlementDao.Reward currentReward =
            owner.sample(
                connection,
                localIndex == 0 ? currentValue : localValue,
                inputPrepareKey,
                currentNumber,
                prepareKey2,
                text,
                localIndex == 0 ? 0 : 2,
                prepareId);
        if (owner.db.solo().enabled()) {
          currentReward =
              adjustSoloSettlementReward(owner,
                  connection,
                  prepareId,
                  inputPrepareKey,
                  localPrepareKey,
                  prepareKey2,
                  stats,
                  currentNumber,
                  text,
                  localIndex,
                  currentReward);
        }
        StageSettlementHistory.save(owner, connection, prepareId, prepareKey, currentIndex, localIndex, currentReward);
      }
    }
  }

  static StageSettlementDao.Reward adjustSoloSettlementReward(StageSettlementDao owner,
      Connection connection,
      long prepareId,
      String inputPrepareKey,
      String localPrepareKey,
      String prepareKey2,
      org.jfzr.balance.RunMetrics.Snapshot stats,
      int currentNumber,
      String text,
      int localIndex,
      StageSettlementDao.Reward currentReward)
      throws Exception {
    int d = org.jfzr.balance.SoloLootPolicy.difficulty(localPrepareKey);
    int rating = org.jfzr.balance.SoloLootPolicy.rank(stats != null ? stats.tier() : prepareKey2);
    boolean template =
        currentReward.kind().equals("ITEM")
            && owner.soloLoot.template(connection, currentReward.itemId());
    boolean empty = currentReward.kind().equals("NONE");
    var setGear =
        (template || empty)
                && inputPrepareKey.matches("Ep0[456]Stage[0-9A-F]{2}")
                && text != null
                && !text.isBlank()
            ? owner.soloLoot.clearSet(
                connection, prepareId, inputPrepareKey, StageSettlementRules.range(text)[0], StageSettlementRules.range(text)[1], d, owner.random)
            : null;
    if (setGear != null) {
      currentReward = fromSoloGear(setGear, localIndex);
    } else if (template || (empty && owner.random.nextInt(100) < 30 + 7 * d + 6 * rating)) {
      var gear =
          owner.soloLoot.pick(
              connection,
              org.jfzr.balance.SoloLootPolicy.owner(connection, prepareId),
              currentNumber,
              org.jfzr.balance.SoloLootPolicy.ticket(
                  owner.random, owner.db.solo().world(), d, rating, 0, false),
              owner.random);
      if (gear != null) {
        currentReward = fromSoloGear(gear, localIndex);
      }

    } else if (empty && owner.random.nextInt(100) < 20 + d * 4 + rating * 3) {
      currentReward =
          StageSettlementRules.specific(owner,
              connection, org.jfzr.balance.EnhanceService.MATERIAL, 1, localIndex == 0 ? 0 : 2);
    }
    return currentReward;
  }

  static StageSettlementDao.Reward sampleSettlementGold(StageSettlementDao owner,
      Connection connection,
      QuestRulesDao.Value currentValue,
      int sampleIndex,
      String inputSampleKey,
      int inputSampleIndex)
      throws Exception {
    String value2 = currentValue.child("Gold").value("AmountRange");
    if (value2.isBlank()) {
      try (PreparedStatement findStageRewardGoldElement =
          connection.prepareStatement(
              "SELECT GoldRange FROM StageRewardGoldElement WHERE CAST(StageLevel AS INTEGER)=? AND ClearRank=? ORDER BY row_id LIMIT 1")) {
        findStageRewardGoldElement.setInt(1, sampleIndex);
        findStageRewardGoldElement.setString(2, inputSampleKey);

        try (ResultSet rows = findStageRewardGoldElement.executeQuery()) {
          if (!rows.next()) {
            throw new IllegalStateException("Missing stage reward gold range");
          }

          value2 = rows.getString(1);
        }
      }
    }

    return new StageSettlementDao.Reward(
        "GOLD", "", 0, StageSettlementRules.between(owner, value2), "", 0, 0L, inputSampleIndex, null, Map.of());
  }

  static StageSettlementDao.Reward sampleSpecificSettlementReward(StageSettlementDao owner,
      Connection connection,
      List entries,
      int currentChoose,
      String sampleKey,
      int sampleIndex,
      int inputSampleIndex)
      throws Exception {
    QuestRulesDao.Value value3 = (QuestRulesDao.Value) entries.get(currentChoose - 3);
    QuestRulesDao.Value value4 = value3.child("DropCondition");
    List localEntries = value4.child("StageIds").strings();
    String value5 = value4.value("StageIds");
    if ((localEntries.isEmpty() || localEntries.contains(sampleKey))
        && (value5.isBlank() || Arrays.asList(value5.split("\\|")).contains(sampleKey))) {
      if (!value4.value("StageLevelRange").isBlank()) {
        int[] currentRange = StageSettlementRules.range(value4.value("StageLevelRange"));
        if (sampleIndex < currentRange[0] || sampleIndex > currentRange[1]) {
          return new StageSettlementDao.Reward(
              "NONE", "", 0, 0L, "", 0, 0L, inputSampleIndex, null, Map.of());
        }
      }

      String value6 = value3.value("Id");
      if (value6.isBlank()) {
        value6 = value3.value("ItemId");
      }

      int currentBetween =
          (int)
              StageSettlementRules.between(owner,
                  value3.value("DropCount").isBlank() ? "(1,1)" : value3.value("DropCount"));
      if (currentBetween == 0) {
        return new StageSettlementDao.Reward(
            "NONE", "", 0, 0L, "", 0, 0L, inputSampleIndex, null, Map.of());
      }

      return StageSettlementRules.specific(owner, connection, value6, currentBetween, inputSampleIndex);
    } else {
      return new StageSettlementDao.Reward(
          "NONE", "", 0, 0L, "", 0, 0L, inputSampleIndex, null, Map.of());
    }
  }

  static StageSettlementDao.Reward sampleSettlementEquipment(StageSettlementDao owner,
      Connection connection,
      QuestRulesDao.Value currentValue,
      String localSampleKey,
      int inputSampleIndex,
      long character)
      throws Exception {
    QuestRulesDao.Value value7 = currentValue.child("Equipable");
    List<QuestRulesDao.Value> valueList = value7.child("EquipPartProbabilities").children();
    List<QuestRulesDao.Value> currentValueList = value7.child("GradeProbability").children();
    String text =
        ((QuestRulesDao.Value)
                valueList.get(
                    StageSettlementRules.choose(owner,
                        valueList.stream()
                            .map(value8 -> RewardInputs.number(value8.value("Probability"), 0.0))
                            .toList())))
            .value("EquipPart");
    String currentText =
        ((QuestRulesDao.Value)
                currentValueList.get(
                    StageSettlementRules.choose(owner,
                        currentValueList.stream()
                            .map(value9 -> RewardInputs.number(value9.value("Probability"), 0.0))
                            .toList())))
            .value("ItemGrade");
    double number4 = RewardInputs.number(value7.child("CreateTypeProbabilities").value("UniqueType"), 0.0);
    double number5 = RewardInputs.number(value7.child("CreateTypeProbabilities").value("RandomType"), 0.0);
    boolean enabled = StageSettlementRules.choose(owner, List.of(number5, number4)) == 0;
    int[] localRange = StageSettlementRules.range(localSampleKey);
    ArrayList entries2 = new ArrayList();
    String localText =
        enabled
            ? "SELECT row_id FROM ItemInfo WHERE src_file='Item/Equipment_Random.xml' AND EquipInfo_EquipPart=? AND CAST(ItemLevel AS INTEGER) BETWEEN ? AND ? ORDER BY row_id"
            : "SELECT row_id FROM ItemInfo WHERE EquipInfo_EquipPart=? AND CAST(ItemLevel AS INTEGER) BETWEEN ? AND ? AND Grade=? AND COALESCE(lower(NoDropFromStageClear),'false') NOT IN ('true','1') AND COALESCE(lower(EquipInfo_IsTemplateItem),'false') NOT IN ('true','1') ORDER BY row_id";

    if (owner.db.solo().enabled()) {
      localText =
          localText.replace(
              " ORDER BY row_id",
              " AND (COALESCE(EquipInfo_EquipCategory,'')='' OR EXISTS(SELECT 1 FROM game_character ch JOIN class_equip_category ce ON ce.class_type=ch.class_id WHERE ch.id=? AND ce.category=ItemInfo.EquipInfo_EquipCategory)) ORDER BY row_id");
    }
    try (PreparedStatement statement = connection.prepareStatement(localText)) {
      statement.setString(1, text);
      statement.setInt(2, localRange[0]);
      statement.setInt(3, localRange[1]);
      if (!enabled) {
        statement.setString(4, currentText);
      }

      if (owner.db.solo().enabled()) {
        statement.setLong(enabled ? 4 : 5, character);
      }

      try (ResultSet currentRows = statement.executeQuery()) {
        while (currentRows.next()) {
          entries2.add(currentRows.getLong(1));
        }
      }
    }

    if (entries2.isEmpty()) {
      if (owner.db.solo().enabled()) {
        return StageSettlementRules.specific(owner,
            connection, org.jfzr.balance.EnhanceService.MATERIAL, 2, inputSampleIndex);
      }

      throw new IllegalStateException(
          "No configured settlement equipment: " + text + "/" + currentText + "/" + localSampleKey);
    }
    return materializeSettlementEquipment(owner,
        connection, entries2, enabled, currentText, inputSampleIndex);
  }

  static void readSettlementStatusFactors(
      Connection connection, int itemLevel, String text2, TreeMap sortedLookup)
      throws java.sql.SQLException {
    try (PreparedStatement findStageSettlementTemplateStatus =
        connection.prepareStatement(
            "SELECT t.status_key,t.weight,l.factor FROM stage_settlement_template_status t LEFT JOIN equipment_level_status l ON l.status_key=t.status_key AND l.level=? WHERE t.item_id=?")) {
      findStageSettlementTemplateStatus.setInt(1, itemLevel);
      findStageSettlementTemplateStatus.setString(2, text2);

      try (ResultSet rows3 = findStageSettlementTemplateStatus.executeQuery()) {
        while (rows3.next()) {
          double currentAmount = rows3.getDouble(2);
          double localAmount = rows3.getDouble(3);
          if (rows3.wasNull()) {
            throw new IllegalStateException("Missing equipment level/grade status factor");
          }

          sortedLookup.put(rows3.getString(1), currentAmount * localAmount);
        }
      }
    }
  }

  static StageSettlementDao.Reward materializeSettlementEquipment(StageSettlementDao owner,
      Connection connection,
      ArrayList entries2,
      boolean enabled,
      String currentText,
      int inputSampleIndex)
      throws Exception {
    long identifier = (Long) entries2.get(owner.random.nextInt(entries2.size()));

    String text2;
    int number6;
    try (PreparedStatement findItemInfo =
        connection.prepareStatement("SELECT Id,ItemLevel FROM ItemInfo WHERE row_id=?")) {
      findItemInfo.setLong(1, identifier);

      try (ResultSet localRows = findItemInfo.executeQuery()) {
        localRows.next();
        text2 = localRows.getString(1);
        number6 = localRows.getInt(2);
      }
    }

    TreeMap sortedLookup = new TreeMap();
    if (enabled) {
      int number7 = 0;

      try (PreparedStatement findItemGrade =
          connection.prepareStatement(
              "SELECT BonusItemLevel FROM ItemGrade WHERE src_file='Item/ItemGrade.xml' AND Id=? ORDER BY row_id LIMIT 1")) {
        findItemGrade.setString(1, currentText);

        try (ResultSet rows2 = findItemGrade.executeQuery()) {
          if (rows2.next()) {
            number7 = rows2.getInt(1);
          }
        }
      }

      readSettlementStatusFactors(connection, number6 + number7, text2, sortedLookup);
    }

    return new StageSettlementDao.Reward(
        "ITEM",
        text2,
        1,
        0L,
        currentText,
        number6,
        identifier,
        inputSampleIndex,
        null,
        Map.copyOf(sortedLookup));
  }

  static StageSettlementDao.Reward fromSoloGear(org.jfzr.balance.SoloLootPolicy.Gear gear, int localIndex) {
    return new StageSettlementDao.Reward(
        "ITEM",
        gear.id(),
        1,
        0,
        gear.grade(),
        gear.level(),
        gear.row(),
        localIndex == 0 ? 0 : 2,
        null,
        gear.stats());
  }
}
