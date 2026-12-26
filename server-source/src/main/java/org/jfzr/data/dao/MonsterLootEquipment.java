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
    String part = chooseField(owner, inputValue.child("EquipPartProbabilities"), "EquipPart");
    String grade = chooseField(owner, inputValue.child("GradeProbability"), "ItemGrade");
    var createTypes = inputValue.child("CreateTypeProbabilities");
    boolean randomTemplate =
        owner.choose(
                List.of(
                    RewardInputs.number(createTypes.value("RandomType"), 0.0),
                    RewardInputs.number(createTypes.value("UniqueType"), 0.0)))
            == 0;
    int[] levels =
        MonsterLootDao.range(
            inputValue.value("LevelRange").isBlank()
                ? equipmentKey
                : inputValue.value("LevelRange"));
    var candidates = candidateEquipment(connection, part, grade, levels, randomTemplate);
    if (candidates.isEmpty()) {
      throw new IllegalArgumentException(
          "No DB equipment for " + part + "/" + grade + "/" + Arrays.toString(levels));
    }
    String item = candidates.get(owner.random.nextInt(candidates.size()));
    var statuses = new TreeMap<String, Double>();
    if (randomTemplate) {
      mergeSettlementTemplateStatuses(owner, connection, grade, item, statuses);
    }
    var drop = new MonsterLootDao.Item(item, 1, 0L, grade, Map.copyOf(statuses));
    return enhance(owner, connection, drop, inputValue.value("RandomEnhanceInfoId"));
  }

  private static String chooseField(
      MonsterLootDao owner, QuestRulesDao.Value table, String field) {
    var rows = table.children();
    var weights = rows.stream().map(row -> RewardInputs.number(row.value("Probability"), 0.0)).toList();
    return rows.get(owner.choose(weights)).value(field);
  }

  private static List<String> candidateEquipment(
      Connection connection, String part, String grade, int[] levels, boolean randomTemplate)
      throws Exception {
    String sql =
        randomTemplate
            ? "SELECT Id FROM ItemInfo WHERE src_file='Item/Equipment_Random.xml' AND EquipInfo_EquipPart=? AND CAST(ItemLevel AS INTEGER) BETWEEN ? AND ? ORDER BY row_id"
            : "SELECT DISTINCT Id FROM ItemInfo WHERE EquipInfo_EquipPart=? AND CAST(ItemLevel AS INTEGER) BETWEEN ? AND ? AND Grade=? AND COALESCE(lower(NoDropFromNpc),'false') NOT IN ('true','1') AND COALESCE(lower(EquipInfo_IsTemplateItem),'false') NOT IN ('true','1') ORDER BY Id";

    var items = new ArrayList<String>();
    try (var statement = connection.prepareStatement(sql)) {
      statement.setString(1, part);
      statement.setInt(2, levels[0]);
      statement.setInt(3, levels[1]);
      if (!randomTemplate) {
        statement.setString(4, grade);
      }
      try (var rows = statement.executeQuery()) {
        while (rows.next()) {
          items.add(rows.getString(1));
        }
      }
    }
    return items;
  }

  static void mergeSettlementTemplateStatuses(
      MonsterLootDao owner,
      Connection connection,
      String currentText,
      String text2,
      TreeMap<String, Double> sortedLookup)
      throws Exception {
    try (PreparedStatement findStageSettlementTemplateStatus =
        connection.prepareStatement(
            "SELECT t.status_key,t.weight,l.factor FROM stage_settlement_template_status t JOIN ItemInfo i ON i.Id=t.item_id AND i.src_file='Item/Equipment_Random.xml' JOIN ItemGrade g ON g.Id=? AND g.src_file='Item/ItemGrade.xml' LEFT JOIN equipment_level_status l ON l.status_key=t.status_key AND l.level=CAST(i.ItemLevel AS INTEGER)+CAST(g.BonusItemLevel AS INTEGER) WHERE t.item_id=?")) {
      findStageSettlementTemplateStatus.setString(1, currentText);
      findStageSettlementTemplateStatus.setString(2, text2);

      try (ResultSet currentRows = findStageSettlementTemplateStatus.executeQuery()) {
        while (currentRows.next()) {
          addTemplateStatus(currentRows, sortedLookup);
        }
      }
    }
  }

  private static void addTemplateStatus(ResultSet row, Map<String, Double> statuses)
      throws java.sql.SQLException {
    double factor = row.getDouble(3);
    if (row.wasNull()) {
      throw new IllegalArgumentException("Missing template equipment factor");
    }
    statuses.put(row.getString(1), row.getDouble(2) * factor);
  }

  static MonsterLootDao.Item enhance(
      MonsterLootDao owner, Connection connection, MonsterLootDao.Item inputItem, String enhanceKey)
      throws Exception {
    if (enhanceKey == null || enhanceKey.isBlank() || inputItem.id().equals("Gold")) {
      return inputItem;
    }
    var levels = new ArrayList<Integer>();
    var weights = new ArrayList<Double>();

    try (PreparedStatement findRandomEnhanceInfo =
        connection.prepareStatement(
            "SELECT p.EnhanceLevel,p.Probability FROM RandomEnhanceInfo i JOIN EnhanceProbability p ON p._parent_table='RandomEnhanceInfo' AND p._parent_row_id=CAST(i.row_id AS TEXT) WHERE i.Id=? ORDER BY CAST(p._ordinal AS INTEGER),p.row_id")) {
      findRandomEnhanceInfo.setString(1, enhanceKey);

      try (ResultSet rows = findRandomEnhanceInfo.executeQuery()) {
        while (rows.next()) {
          levels.add(rows.getInt(1));
          weights.add(RewardInputs.number(rows.getString(2), 0.0));
        }
      }
    }

    if (levels.isEmpty()) {
      throw new IllegalArgumentException(
          "Missing random enhancement distribution: " + enhanceKey);
    }
    int currentNumber = levels.get(owner.choose(weights));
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
