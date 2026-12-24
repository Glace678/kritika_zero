// 【模块职责】读取物品定义，按照原有属性、强化及金币规则生成掉落。
// 【上游入口与下游输出】同一原版业务接口读取原有 SQLite 表；不改变表结构、返回码或客户端协议。
// 【线程模型与不变量】沿用每次调用的数据库连接和事务边界，不能越过角色与账号归属。
// 【安全修改指南（供人类与轻量 AI 阅读）】改结算或查询同时检查成功、拒绝和回滚路径，不使用真实存档。
package org.jfzr.data.dao;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.TreeMap;

final class MonsterLootEquipment {
  static MonsterLootDao.Item gold(
      MonsterLootDao owner,
      Connection connection,
      QuestRulesDao.Value inputValue,
      int goldIndex,
      QuestRulesDao.Value localValue)
      throws Exception {
    long identifier;
    if (!inputValue.value("AmountRange").isBlank()) {
      identifier = (long) MonsterDropRules.between(owner, inputValue.value("AmountRange"), 0);
    } else {
      HashMap lookup = new HashMap();

      try (Statement statement = connection.createStatement();
          ResultSet rows = statement.executeQuery("SELECT key,value FROM monster_loot_gold"); ) {
        while (rows.next()) {
          lookup.put(rows.getString(1), rows.getDouble(2));
        }
      }

      String currentValue = localValue.value("ClassType");
      String value2 = localValue.value("Rank");
      double amount =
          (MonsterDropRules.required(lookup, "Basis")
                  + MonsterDropRules.required(lookup, "Increment") * (double) (goldIndex - 1))
              * MonsterDropRules.required(lookup, currentValue);

      String text =
          switch (value2) {
            case "ELITE" -> "EliteRate";
            case "CHAMPION" -> "ChampionRate";
            case "NAMED" -> "NamedRate";
            case "BOSS" -> "BossRate";
            default -> null;
          };
      if (text != null) {
        amount *= MonsterDropRules.required(lookup, text);
      }

      String currentGold = localValue.child("AbsoulteStatusValue").pairs().get("Gold");
      if (currentGold != null) {
        amount = RewardInputs.number(currentGold, 0.0);
      }

      amount *=
          RewardInputs.number(localValue.child("IncreaseStatusRate").pairs().get("Gold"), 1.0);
      identifier = (long) amount;
    }

    if (identifier >= 0L && identifier <= 2147483647L) {
      return new MonsterLootDao.Item("Gold", 1, identifier, "LOW", Map.of());
    }
    throw new IllegalArgumentException("Drop gold outside native int32");
  }

  static MonsterLootDao.Item equipment(
      MonsterLootDao owner,
      Connection connection,
      QuestRulesDao.Value inputValue,
      String equipmentKey)
      throws Exception {
    List<QuestRulesDao.Value> valueList = inputValue.child("EquipPartProbabilities").children();
    List<QuestRulesDao.Value> currentValueList = inputValue.child("GradeProbability").children();
    String text =
        ((QuestRulesDao.Value)
                valueList.get(
                    owner.choose(
                        valueList.stream()
                            .map(
                                localValue ->
                                    RewardInputs.number(localValue.value("Probability"), 0.0))
                            .toList())))
            .value("EquipPart");
    String currentText =
        ((QuestRulesDao.Value)
                currentValueList.get(
                    owner.choose(
                        currentValueList.stream()
                            .map(value2 -> RewardInputs.number(value2.value("Probability"), 0.0))
                            .toList())))
            .value("ItemGrade");
    QuestRulesDao.Value currentValue = inputValue.child("CreateTypeProbabilities");
    boolean currentEnabled =
        owner.choose(
                List.of(
                    RewardInputs.number(currentValue.value("RandomType"), 0.0),
                    RewardInputs.number(currentValue.value("UniqueType"), 0.0)))
            == 0;
    int[] currentRange =
        MonsterLootDao.range(
            inputValue.value("LevelRange").isBlank()
                ? equipmentKey
                : inputValue.value("LevelRange"));
    ArrayList entries = new ArrayList();
    String localText =
        currentEnabled
            ? "SELECT Id FROM ItemInfo WHERE src_file='Item/Equipment_Random.xml' AND EquipInfo_EquipPart=? AND CAST(ItemLevel AS INTEGER) BETWEEN ? AND ? ORDER BY row_id"
            : "SELECT DISTINCT Id FROM ItemInfo WHERE EquipInfo_EquipPart=? AND CAST(ItemLevel AS INTEGER) BETWEEN ? AND ? AND Grade=? AND COALESCE(lower(NoDropFromNpc),'false') NOT IN ('true','1') AND COALESCE(lower(EquipInfo_IsTemplateItem),'false') NOT IN ('true','1') ORDER BY Id";

    try (PreparedStatement statement = connection.prepareStatement(localText)) {
      statement.setString(1, text);
      statement.setInt(2, currentRange[0]);
      statement.setInt(3, currentRange[1]);
      if (!currentEnabled) {
        statement.setString(4, currentText);
      }

      try (ResultSet rows = statement.executeQuery()) {
        while (rows.next()) {
          entries.add(rows.getString(1));
        }
      }
    }

    if (entries.isEmpty()) {
      throw new IllegalArgumentException(
          "No DB equipment for " + text + "/" + currentText + "/" + Arrays.toString(currentRange));
    }

    String text2 = (String) entries.get(owner.random.nextInt(entries.size()));
    TreeMap sortedLookup = new TreeMap();
    if (currentEnabled) {
      mergeSettlementTemplateStatuses(owner, connection, currentText, text2, sortedLookup);
    }

    return enhance(
        owner,
        connection,
        new MonsterLootDao.Item(text2, 1, 0L, currentText, Map.copyOf(sortedLookup)),
        inputValue.value("RandomEnhanceInfoId"));
  }

  static void mergeSettlementTemplateStatuses(
      MonsterLootDao owner,
      Connection connection,
      String currentText,
      String text2,
      TreeMap sortedLookup)
      throws Exception {
    try (PreparedStatement findStageSettlementTemplateStatus =
        connection.prepareStatement(
            "SELECT t.status_key,t.weight,l.factor FROM stage_settlement_template_status t JOIN ItemInfo i ON i.Id=t.item_id AND i.src_file='Item/Equipment_Random.xml' JOIN ItemGrade g ON g.Id=? AND g.src_file='Item/ItemGrade.xml' LEFT JOIN equipment_level_status l ON l.status_key=t.status_key AND l.level=CAST(i.ItemLevel AS INTEGER)+CAST(g.BonusItemLevel AS INTEGER) WHERE t.item_id=?")) {
      findStageSettlementTemplateStatus.setString(1, currentText);
      findStageSettlementTemplateStatus.setString(2, text2);

      try (ResultSet currentRows = findStageSettlementTemplateStatus.executeQuery()) {
        while (currentRows.next()) {
          double amount = currentRows.getDouble(3);
          if (currentRows.wasNull()) {
            throw new IllegalArgumentException("Missing template equipment factor");
          }

          sortedLookup.put(currentRows.getString(1), currentRows.getDouble(2) * amount);
        }
      }
    }
  }

  static MonsterLootDao.Item enhance(
      MonsterLootDao owner, Connection connection, MonsterLootDao.Item inputItem, String enhanceKey)
      throws Exception {
    if (enhanceKey != null && !enhanceKey.isBlank() && !inputItem.id().equals("Gold")) {
      ArrayList entries = new ArrayList();
      ArrayList currentEntries = new ArrayList();

      try (PreparedStatement findRandomEnhanceInfo =
          connection.prepareStatement(
              "SELECT p.EnhanceLevel,p.Probability FROM RandomEnhanceInfo i JOIN EnhanceProbability p ON p._parent_table='RandomEnhanceInfo' AND p._parent_row_id=CAST(i.row_id AS TEXT) WHERE i.Id=? ORDER BY CAST(p._ordinal AS INTEGER),p.row_id")) {
        findRandomEnhanceInfo.setString(1, enhanceKey);

        try (ResultSet rows = findRandomEnhanceInfo.executeQuery()) {
          while (rows.next()) {
            entries.add(rows.getInt(1));
            currentEntries.add(RewardInputs.number(rows.getString(2), 0.0));
          }
        }
      }

      if (entries.isEmpty()) {
        throw new IllegalArgumentException(
            "Missing random enhancement distribution: " + enhanceKey);
      }
      int currentNumber = (Integer) entries.get(owner.choose(currentEntries));
      if (currentNumber < 0) {
        throw new IllegalArgumentException("Negative random enhancement level");
      }
      return new MonsterLootDao.Item(
          inputItem.id(),
          inputItem.count(),
          inputItem.gold(),
          inputItem.grade(),
          inputItem.status(),
          currentNumber);
    }
    return inputItem;
  }

  static MonsterLootDao.Item specific(Connection connection, String specificKey, int specificIndex)
      throws Exception {
    MonsterLootDao.Item currentItem;
    try (PreparedStatement findItemInfo =
        connection.prepareStatement(
            "SELECT Grade FROM ItemInfo WHERE Id=? ORDER BY row_id LIMIT 1")) {
      findItemInfo.setString(1, specificKey);

      try (ResultSet rows = findItemInfo.executeQuery()) {
        if (!rows.next()) {
          throw new IllegalArgumentException("Unknown loot item: " + specificKey);
        }

        currentItem =
            new MonsterLootDao.Item(
                specificKey,
                specificIndex,
                0L,
                Objects.requireNonNullElse(rows.getString(1), ""),
                Map.of());
      }
    }

    return currentItem;
  }

  static QuestRulesDao.Value definition(
      Connection connection,
      String definitionKey,
      String inputDefinitionKey,
      String localDefinitionKey)
      throws Exception {
    QuestRulesDao.Value currentValue;
    try (PreparedStatement statement =
        connection.prepareStatement(
            "SELECT definition_xml FROM "
                + definitionKey
                + " WHERE "
                + inputDefinitionKey
                + "=?")) {
      statement.setString(1, localDefinitionKey);

      try (ResultSet rows = statement.executeQuery()) {
        currentValue = rows.next() ? QuestRulesDao.parse(rows.getString(1)) : QuestRulesDao.EMPTY;
      }
    }

    return currentValue;
  }
}
