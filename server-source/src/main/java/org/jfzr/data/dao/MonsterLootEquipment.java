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
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

final class MonsterLootEquipment {
  private static final Logger log = LoggerFactory.getLogger(MonsterLootEquipment.class);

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
    if (part == null || part.isBlank() || grade == null || grade.isBlank()) {
      log.warn("[monster-loot] skipping equipment drop with empty part/grade distribution");
      return null;
    }
    var createTypes = inputValue.child("CreateTypeProbabilities");
    double randomWeight =
        Math.max(0.0, MonsterCategoryDrops.parseLooseNumber(createTypes.value("RandomType"), 0.0));
    double uniqueWeight =
        Math.max(0.0, MonsterCategoryDrops.parseLooseNumber(createTypes.value("UniqueType"), 0.0));
    int modeIndex = MonsterCategoryDrops.chooseWeighted(owner.random, List.of(randomWeight, uniqueWeight));
    if (modeIndex < 0) {
      log.warn("[monster-loot] skipping equipment drop with zero CreateTypeProbabilities for {}/{}",
          part, grade);
      return null;
    }
    boolean randomTemplate = modeIndex == 0;
    String rawLevels =
        inputValue.value("LevelRange").isBlank() ? equipmentKey : inputValue.value("LevelRange");
    if (rawLevels == null || rawLevels.isBlank()) {
      log.warn("[monster-loot] skipping equipment drop with missing level range for {}/{}", part, grade);
      return null;
    }
    int[] levels = MonsterLootDao.range(rawLevels);
    var candidates = candidateEquipment(connection, part, grade, levels, randomTemplate);
    if (candidates.isEmpty() && (randomTemplate ? uniqueWeight : randomWeight) > 0.0) {
      randomTemplate = !randomTemplate;
      candidates = candidateEquipment(connection, part, grade, levels, randomTemplate);
    }
    if (candidates.isEmpty()) {
      log.warn("[monster-loot] empty equipment pool for {}/{}/{}, skipping drop",
          part, grade, Arrays.toString(levels));
      return null;
    }
    String item = candidates.get(owner.random.nextInt(candidates.size()));
    var statuses = new TreeMap<String, Double>();
    if (randomTemplate && !mergeSettlementTemplateStatuses(connection, grade, item, statuses)) {
      log.warn("[monster-loot] skipping template equipment {} ({}) due to missing SDB status factors",
          item, grade);
      return null;
    }
    var drop = new MonsterLootDao.Item(item, 1, 0L, grade, Map.copyOf(statuses));
    return enhance(owner, connection, drop, inputValue.value("RandomEnhanceInfoId"));
  }

  private static String chooseField(
      MonsterLootDao owner, QuestRulesDao.Value table, String field) {
    var rows = table.children();
    if (rows.isEmpty()) {
      return null;
    }
    var weights = new ArrayList<Double>(rows.size());
    for (var row : rows) {
      weights.add(Math.max(0.0, MonsterCategoryDrops.parseLooseNumber(row.value("Probability"), 0.0)));
    }
    int index = MonsterCategoryDrops.chooseWeighted(owner.random, weights);
    return index < 0 ? null : rows.get(index).value(field);
  }

  private static List<String> candidateEquipment(
      Connection connection, String part, String grade, int[] levels, boolean randomTemplate)
      throws Exception {
    if (randomTemplate
        && !MonsterCategoryDrops.tableExists(connection, "stage_settlement_template_status")) {
      return List.of();
    }
    String sql = buildCandidateSql(connection, randomTemplate);
    var items = new ArrayList<String>();
    try (var statement = connection.prepareStatement(sql)) {
      statement.setString(1, part);
      statement.setInt(2, levels[0]);
      statement.setInt(3, levels[1]);
      if (!randomTemplate) {
        statement.setString(4, grade);
      }
      readStringColumn(statement, items);
    }
    return items;
  }

  private static void readStringColumn(PreparedStatement statement, List<String> target)
      throws Exception {
    try (var rows = statement.executeQuery()) {
      while (rows.next()) {
        target.add(rows.getString(1));
      }
    }
  }

  private static String buildCandidateSql(Connection connection, boolean randomTemplate)
      throws Exception {
    if (randomTemplate) {
      String statusCond = hasItemInfoColumn(connection, "StatusCondition_key")
          ? " AND COALESCE(trim(StatusCondition_key),'')=''"
          : "";
      return "SELECT Id FROM ItemInfo WHERE src_file='Item/Equipment_Random.xml'"
          + " AND EquipInfo_EquipPart=? AND CAST(ItemLevel AS INTEGER) BETWEEN ? AND ?"
          + statusCond
          + " AND EXISTS(SELECT 1 FROM stage_settlement_template_status st"
          + " WHERE st.item_id=ItemInfo.Id) ORDER BY row_id";
    }
    String tabFilter = hasItemInfoColumn(connection, "InventoryTab")
        ? " AND InventoryTab='EQUIPMENT_TAB'"
        : "";
    return "SELECT DISTINCT Id FROM ItemInfo WHERE EquipInfo_EquipPart=?"
        + " AND CAST(ItemLevel AS INTEGER) BETWEEN ? AND ? AND Grade=?"
        + tabFilter
        + " AND COALESCE(lower(NoDropFromNpc),'false') NOT IN ('true','1')"
        + " AND COALESCE(lower(EquipInfo_IsTemplateItem),'false') NOT IN ('true','1') ORDER BY Id";
  }

  private static boolean hasItemInfoColumn(Connection connection, String columnName)
      throws Exception {
    try (Statement statement = connection.createStatement();
        ResultSet rows = statement.executeQuery("PRAGMA table_info(ItemInfo)")) {
      while (rows.next()) {
        if (columnName.equalsIgnoreCase(rows.getString(2))) {
          return true;
        }
      }
    }
    return false;
  }

  static boolean mergeSettlementTemplateStatuses(
      Connection connection,
      String grade,
      String itemId,
      TreeMap<String, Double> sortedLookup)
      throws Exception {
    String sql = "SELECT t.status_key,t.weight,l.factor,"
        + "CAST(i.ItemLevel AS INTEGER)+CAST(g.BonusItemLevel AS INTEGER)"
        + " FROM stage_settlement_template_status t"
        + " JOIN ItemInfo i ON i.Id=t.item_id AND i.src_file='Item/Equipment_Random.xml'"
        + " JOIN ItemGrade g ON g.Id=? AND g.src_file='Item/ItemGrade.xml'"
        + " LEFT JOIN equipment_level_status l ON l.status_key=t.status_key"
        + " AND l.level=CAST(i.ItemLevel AS INTEGER)+CAST(g.BonusItemLevel AS INTEGER)"
        + " WHERE t.item_id=?";
    try (PreparedStatement query = connection.prepareStatement(sql)) {
      query.setString(1, grade);
      query.setString(2, itemId);
      return readTemplateStatusRows(connection, query, sortedLookup);
    }
  }

  private static boolean readTemplateStatusRows(
      Connection connection, PreparedStatement query, Map<String, Double> sortedLookup)
      throws Exception {
    try (ResultSet rows = query.executeQuery()) {
      while (rows.next()) {
        if (!addTemplateStatus(connection, rows, sortedLookup)) {
          sortedLookup.clear();
          return false;
        }
      }
    }
    return !sortedLookup.isEmpty();
  }

  private static boolean addTemplateStatus(
      Connection connection, ResultSet row, Map<String, Double> statuses) throws Exception {
    String statusKey = row.getString(1);
    double weight = row.getDouble(2);
    double factor = row.getDouble(3);
    if (row.wasNull()) {
      Double fallback = resolveTemplateFactor(connection, statusKey, row.getInt(4));
      if (fallback == null) {
        return false;
      }
      factor = fallback;
    }
    double resolved = weight * factor;
    if (!Double.isFinite(resolved)) {
      return false;
    }
    statuses.put(statusKey, resolved);
    return true;
  }

  private static Double resolveTemplateFactor(
      Connection connection, String statusKey, int effectiveLevel) throws Exception {
    if ("AttackPower".equals(statusKey)) {
      Double attackPower = queryAttackPowerFallback(connection, effectiveLevel);
      if (attackPower != null) {
        return attackPower;
      }
    }
    return queryMaxLevelFactor(connection, statusKey, effectiveLevel);
  }

  private static Double queryAttackPowerFallback(Connection connection, int effectiveLevel)
      throws Exception {
    if (!MonsterCategoryDrops.tableExists(connection, "item_status_by_level")) {
      return null;
    }
    String sql = "SELECT attack_power FROM item_status_by_level"
        + " WHERE level<=? ORDER BY level DESC LIMIT 1";
    try (PreparedStatement query = connection.prepareStatement(sql)) {
      query.setInt(1, effectiveLevel);
      return readSingleFiniteDouble(query);
    }
  }

  private static Double queryMaxLevelFactor(
      Connection connection, String statusKey, int effectiveLevel) throws Exception {
    String sql = "SELECT factor FROM equipment_level_status"
        + " WHERE status_key=? AND level<=? ORDER BY level DESC LIMIT 1";
    try (PreparedStatement query = connection.prepareStatement(sql)) {
      query.setString(1, statusKey);
      query.setInt(2, effectiveLevel);
      return readSingleFiniteDouble(query);
    }
  }

  private static Double readSingleFiniteDouble(PreparedStatement query) throws Exception {
    try (ResultSet rows = query.executeQuery()) {
      if (!rows.next()) {
        return null;
      }
      double value = rows.getDouble(1);
      return !rows.wasNull() && Double.isFinite(value) ? value : null;
    }
  }

  static MonsterLootDao.Item enhance(
      MonsterLootDao owner, Connection connection, MonsterLootDao.Item inputItem, String enhanceKey)
      throws Exception {
    if (enhanceKey == null || enhanceKey.isBlank() || inputItem.id().equals("Gold")) {
      return inputItem;
    }
    if (!MonsterCategoryDrops.tableExists(connection, "RandomEnhanceInfo")
        || !MonsterCategoryDrops.tableExists(connection, "EnhanceProbability")) {
      log.warn("[monster-loot] missing enhancement tables for {}, keeping unenhanced item {}",
          enhanceKey, inputItem.id());
      return inputItem;
    }
    var levels = new ArrayList<Integer>();
    var weights = new ArrayList<Double>();
    loadEnhanceDistribution(connection, enhanceKey, levels, weights);
    if (levels.isEmpty()) {
      log.warn("[monster-loot] missing random enhancement distribution {}, keeping unenhanced item {}",
          enhanceKey, inputItem.id());
      return inputItem;
    }
    int pick = MonsterCategoryDrops.chooseWeighted(owner.random, weights);
    if (pick < 0) {
      log.warn("[monster-loot] zero-weight enhancement distribution {}, keeping unenhanced item {}",
          enhanceKey, inputItem.id());
      return inputItem;
    }
    int currentNumber = levels.get(pick);
    if (currentNumber < 0) {
      log.warn("[monster-loot] negative enhancement level {} for {}, keeping unenhanced item {}",
          currentNumber, enhanceKey, inputItem.id());
      return inputItem;
    }
    return new MonsterLootDao.Item(
        inputItem.id(),
        inputItem.count(),
        inputItem.gold(),
        inputItem.grade(),
        inputItem.status(),
        currentNumber);
  }

  private static void loadEnhanceDistribution(
      Connection connection, String enhanceKey, List<Integer> levels, List<Double> weights)
      throws Exception {
    String sql = "SELECT p.EnhanceLevel,p.Probability FROM RandomEnhanceInfo i"
        + " JOIN EnhanceProbability p ON p._parent_table='RandomEnhanceInfo'"
        + " AND p._parent_row_id=CAST(i.row_id AS TEXT)"
        + " WHERE i.Id=? ORDER BY CAST(p._ordinal AS INTEGER),p.row_id";
    try (PreparedStatement query = connection.prepareStatement(sql)) {
      query.setString(1, enhanceKey);
      try (ResultSet rows = query.executeQuery()) {
        while (rows.next()) {
          levels.add(rows.getInt(1));
          weights.add(Math.max(0.0, MonsterCategoryDrops.parseLooseNumber(rows.getString(2), 0.0)));
        }
      }
    }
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
