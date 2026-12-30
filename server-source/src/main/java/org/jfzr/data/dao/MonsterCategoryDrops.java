// 【模块职责】从已配置的掉落分类选物品并生成掉落
// 【上游入口与下游输出】MonsterDropGeneration 传入当前连接及随机源，返回本次选择结果。
// 【线程模型与不变量】保留抽样顺序、权重、数量范围和禁止掉落条件。
// 【安全修改指南（供人类与轻量 AI 阅读）】固定随机种子核对普通、无匹配和边界分类。
package org.jfzr.data.dao;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collection;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Objects;
import java.util.random.RandomGenerator;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

final class MonsterCategoryDrops {
  private static final Logger log = LoggerFactory.getLogger(MonsterCategoryDrops.class);

  private MonsterCategoryDrops() {}

  static void rollCategoryDrops(
      MonsterLootDao owner,
      Connection connection,
      Collection<String> categoryIds,
      List<MonsterLootDao.Item> items,
      String stageId,
      int stageLevel,
      QuestRulesDao.Value npcDef)
      throws Exception {
    for (String categoryId : categoryIds) {
      QuestRulesDao.Value category = loadCategoryDefinition(connection, categoryId);
      if (category.empty()) {
        log.warn("[monster-loot] missing category drop definition: {}", categoryId);
        continue;
      }
      rollSingleCategory(
          owner, connection, categoryId, category, items, stageId, stageLevel, npcDef);
    }
  }

  private static void rollSingleCategory(
      MonsterLootDao owner,
      Connection connection,
      String categoryId,
      QuestRulesDao.Value category,
      List<MonsterLootDao.Item> items,
      String stageId,
      int stageLevel,
      QuestRulesDao.Value npcDef)
      throws Exception {
    double dropProb = parseLooseNumber(category.value("DropProbability"), 0.0);
    double dropCount = parseLooseNumber(category.value("DropCount"), 0.0);
    if (!Double.isFinite(dropProb) || dropProb <= 0.0 || dropCount <= 0.0) {
      return;
    }
    if (owner.random.nextDouble() * 100.0 >= dropProb) {
      return;
    }
    List<QuestRulesDao.Value> dropInfos =
        filterMatchingDropInfos(category.child("DropInfos").children(), stageId, stageLevel);
    double goldProb =
        Math.max(0.0, parseLooseNumber(category.child("Gold").value("Probability"), 0.0));
    if (dropInfos.isEmpty() && goldProb <= 0.0) {
      return;
    }
    List<Double> weights = new ArrayList<>();
    weights.add(goldProb);
    for (QuestRulesDao.Value info : dropInfos) {
      weights.add(Math.max(0.0, parseLooseNumber(info.value("Probability"), 0.0)));
    }
    int draws = rollDrawCount(owner.random, dropCount);
    for (int i = 0; i < draws; i++) {
      int pick = chooseWeighted(owner.random, weights);
      if (pick < 0) {
        return;
      }
      applyCategoryPick(
          owner,
          connection,
          categoryId,
          category,
          dropInfos,
          pick,
          items,
          stageId,
          stageLevel,
          npcDef);
    }
  }

  private static void applyCategoryPick(
      MonsterLootDao owner,
      Connection connection,
      String categoryId,
      QuestRulesDao.Value category,
      List<QuestRulesDao.Value> dropInfos,
      int pick,
      List<MonsterLootDao.Item> items,
      String stageId,
      int stageLevel,
      QuestRulesDao.Value npcDef)
      throws Exception {
    if (pick == 0) {
      int goldDrops = betweenRange(owner.random, category.child("Gold").value("DropCount"), 0);
      for (int i = 0; i < goldDrops; i++) {
        items.add(
            MonsterLootEquipment.gold(
                owner, connection, category.child("Gold"), stageLevel, npcDef));
      }
      return;
    }
    QuestRulesDao.Value entry = dropInfos.get(pick - 1);
    if (!matchesDropCondition(entry, stageId, stageLevel)) {
      return;
    }
    String itemId = entry.value("Id").isBlank() ? entry.value("ItemId") : entry.value("Id");
    if (itemId.isBlank() || "DropNothing".equals(itemId)) {
      return;
    }
    if (!itemExists(connection, itemId)) {
      log.warn("[monster-loot] skipping missing ItemInfo {} in category {}", itemId, categoryId);
      return;
    }
    int count = betweenRange(owner.random, entry.value("DropCount"), 1);
    if (count <= 0) {
      return;
    }
    MonsterLootDao.Item item = MonsterLootEquipment.specific(connection, itemId, count);
    String enhanceId = entry.value("RandomEnhanceInfoId");
    if (enhanceId.isBlank()) {
      enhanceId = category.value("RandomEnhanceInfoId");
    }
    items.add(enhanceIfAvailable(owner, connection, item, enhanceId));
  }

  static MonsterLootDao.Item enhanceIfAvailable(
      MonsterLootDao owner, Connection connection, MonsterLootDao.Item item, String enhanceId)
      throws Exception {
    if (enhanceId == null || enhanceId.isBlank() || "Gold".equals(item.id())) {
      return item;
    }
    if (!tableExists(connection, "RandomEnhanceInfo")
        || !tableExists(connection, "EnhanceProbability")) {
      return item;
    }
    return MonsterLootEquipment.enhance(owner, connection, item, enhanceId);
  }

  static QuestRulesDao.Value loadCategoryDefinition(Connection connection, String categoryId)
      throws Exception {
    if (categoryId == null || categoryId.isBlank()) {
      return QuestRulesDao.EMPTY;
    }
    if (tableExists(connection, "monster_loot_category")) {
      QuestRulesDao.Value xml =
          MonsterLootEquipment.definition(
              connection, "monster_loot_category", "category_id", categoryId);
      if (!xml.empty()) {
        return xml;
      }
    }
    return loadCategoryFromSdbTables(connection, categoryId);
  }

  private static QuestRulesDao.Value loadCategoryFromSdbTables(
      Connection connection, String categoryId) throws Exception {
    if (!tableExists(connection, "CategoryDropInfo")) {
      return QuestRulesDao.EMPTY;
    }
    boolean hasGoldAmountRange = hasCategoryDropColumn(connection, "Gold_AmountRange");
    String sql =
        hasGoldAmountRange
            ? "SELECT row_id,RandomEnhanceInfoId,DropCount,DropProbability,"
                + "Gold_DropCount,Gold_Probability,Gold_AmountRange "
                + "FROM CategoryDropInfo WHERE Id=? ORDER BY row_id LIMIT 1"
            : "SELECT row_id,RandomEnhanceInfoId,DropCount,DropProbability,"
                + "Gold_DropCount,Gold_Probability "
                + "FROM CategoryDropInfo WHERE Id=? ORDER BY row_id LIMIT 1";
    try (PreparedStatement ps = connection.prepareStatement(sql)) {
      ps.setString(1, categoryId);
      try (ResultSet rs = ps.executeQuery()) {
        if (!rs.next()) {
          return QuestRulesDao.EMPTY;
        }
        String rowId = Long.toString(rs.getLong(1));
        String goldAmountRange = hasGoldAmountRange ? rs.getString(7) : "";
        List<QuestRulesDao.Value> dropInfos = loadCategoryDropItems(connection, rowId);
        List<QuestRulesDao.Value> children = new ArrayList<>();
        children.add(scalar("Id", categoryId));
        children.add(
            scalar("RandomEnhanceInfoId", Objects.requireNonNullElse(rs.getString(2), "")));
        children.add(scalar("DropCount", Objects.requireNonNullElse(rs.getString(3), "0")));
        children.add(scalar("DropProbability", Objects.requireNonNullElse(rs.getString(4), "0")));
        children.add(
            new QuestRulesDao.Value(
                "Gold",
                "",
                "",
                List.of(
                    scalar("DropCount", Objects.requireNonNullElse(rs.getString(5), "(0,0)")),
                    scalar("Probability", Objects.requireNonNullElse(rs.getString(6), "0")),
                    scalar("AmountRange", Objects.requireNonNullElse(goldAmountRange, "")))));
        children.add(new QuestRulesDao.Value("DropInfos", "Array", "", dropInfos));
        return new QuestRulesDao.Value("item", "Apple::Sdb::CategoryDropInfo", "", children);
      }
    }
  }

  private static boolean hasCategoryDropColumn(Connection connection, String columnName)
      throws Exception {
    try (PreparedStatement ps = connection.prepareStatement("PRAGMA table_info(CategoryDropInfo)");
        ResultSet rs = ps.executeQuery()) {
      while (rs.next()) {
        if (columnName.equalsIgnoreCase(rs.getString("name"))) {
          return true;
        }
      }
      return false;
    }
  }

  private static List<QuestRulesDao.Value> loadCategoryDropItems(
      Connection connection, String parentRowId) throws Exception {
    if (!tableExists(connection, "DropItemInfo")) {
      return List.of();
    }
    List<QuestRulesDao.Value> items = new ArrayList<>();
    String sql =
        "SELECT Id,Probability,DropCondition_StageIds,DropCondition_StageLevelRange,DropCount,RandomEnhanceInfoId "
            + "FROM DropItemInfo WHERE _parent_table='CategoryDropInfo' AND _parent_row_id=? "
            + "ORDER BY CAST(COALESCE(_ordinal,'0') AS INTEGER), row_id";
    try (PreparedStatement ps = connection.prepareStatement(sql)) {
      ps.setString(1, parentRowId);
      try (ResultSet rs = ps.executeQuery()) {
        while (rs.next()) {
          items.add(buildDropItemNode(rs));
        }
      }
    }
    return items;
  }

  private static QuestRulesDao.Value buildDropItemNode(ResultSet rs) throws Exception {
    List<QuestRulesDao.Value> cond =
        List.of(
            scalar("StageIds", Objects.requireNonNullElse(rs.getString(3), "")),
            scalar("StageLevelRange", Objects.requireNonNullElse(rs.getString(4), "")));
    return new QuestRulesDao.Value(
        "item",
        "Apple::Sdb::ItemDropRuleInfo::DropItemInfo",
        "",
        List.of(
            scalar("Id", Objects.requireNonNullElse(rs.getString(1), "")),
            scalar("Probability", Objects.requireNonNullElse(rs.getString(2), "0")),
            new QuestRulesDao.Value("DropCondition", "", "", cond),
            scalar("DropCount", Objects.requireNonNullElse(rs.getString(5), "")),
            scalar("RandomEnhanceInfoId", Objects.requireNonNullElse(rs.getString(6), ""))));
  }

  private static QuestRulesDao.Value scalar(String name, String text) {
    return new QuestRulesDao.Value(name, "", text == null ? "" : text, List.of());
  }

  static LinkedHashSet<String> extractCategoryIds(QuestRulesDao.Value... sources) {
    LinkedHashSet<String> ids = new LinkedHashSet<>();
    for (QuestRulesDao.Value source : sources) {
      if (source == null || source.empty()) {
        continue;
      }
      QuestRulesDao.Value node = source.child("CategoryDropInfoIds");
      for (String entry : node.strings()) {
        addSplitCategories(ids, entry);
      }
      addSplitCategories(ids, node.text());
    }
    return ids;
  }

  private static void addSplitCategories(LinkedHashSet<String> ids, String raw) {
    if (raw == null || raw.isBlank()) {
      return;
    }
    for (String part : raw.split("[|,]")) {
      String trimmed = part.trim();
      if (!trimmed.isEmpty()) {
        ids.add(trimmed);
      }
    }
  }

  static boolean tableExists(Connection connection, String tableName) throws Exception {
    try (PreparedStatement ps =
        connection.prepareStatement(
            "SELECT 1 FROM sqlite_master WHERE type IN ('table','view') AND name=? LIMIT 1")) {
      ps.setString(1, tableName);
      try (ResultSet rs = ps.executeQuery()) {
        return rs.next();
      }
    }
  }

  static boolean itemExists(Connection connection, String itemId) throws Exception {
    if (itemId == null || itemId.isBlank()) {
      return false;
    }
    try (PreparedStatement ps =
        connection.prepareStatement("SELECT 1 FROM ItemInfo WHERE Id=? LIMIT 1")) {
      ps.setString(1, itemId);
      try (ResultSet rs = ps.executeQuery()) {
        return rs.next();
      }
    }
  }

  static double parseLooseNumber(String raw, double fallback) {
    if (raw == null || raw.isBlank()) {
      return fallback;
    }
    String cleaned = raw.trim().replace("(", "").replace(")", "").replaceAll("[fFdD]$", "").trim();
    if (cleaned.isEmpty()) {
      return fallback;
    }
    try {
      double value = Double.parseDouble(cleaned);
      return Double.isFinite(value) ? value : fallback;
    } catch (NumberFormatException ignored) {
      return fallback;
    }
  }

  static int[] parseIntRange(String raw, int fallback) {
    if (raw == null || raw.isBlank()) {
      return new int[] {fallback, fallback};
    }
    String[] parts = raw.replace("(", "").replace(")", "").split(",", -1);
    if (parts.length == 1) {
      int single = Math.max(0, (int) parseLooseNumber(parts[0], fallback));
      return new int[] {single, single};
    }
    if (parts.length != 2) {
      return new int[] {fallback, fallback};
    }
    int low = Math.max(0, (int) parseLooseNumber(parts[0], fallback));
    int high = Math.max(low, (int) parseLooseNumber(parts[1], low));
    return new int[] {low, high};
  }

  static int betweenRange(RandomGenerator random, String raw, int fallback) {
    int[] bounds = parseIntRange(raw, fallback);
    if (bounds[0] >= bounds[1]) {
      return bounds[0];
    }
    return random.nextInt(bounds[0], bounds[1] + 1);
  }

  static int rollDrawCount(RandomGenerator random, double count) {
    if (!Double.isFinite(count) || count <= 0.0) {
      return 0;
    }
    double capped = Math.min(count, 1024.0);
    int whole = (int) capped;
    double frac = capped - whole;
    if (random.nextDouble() < frac) {
      return whole + 1;
    }
    return whole;
  }

  static int chooseWeighted(RandomGenerator random, List<Double> weights) {
    double total = 0.0;
    int lastPositive = -1;
    for (int i = 0; i < weights.size(); i++) {
      double w = weights.get(i);
      if (Double.isFinite(w) && w > 0.0) {
        total += w;
        lastPositive = i;
      }
    }
    if (total <= 0.0 || lastPositive < 0) {
      return -1;
    }
    double roll = random.nextDouble() * total;
    for (int i = 0; i < weights.size(); i++) {
      double w = weights.get(i);
      if (!Double.isFinite(w) || w <= 0.0) {
        continue;
      }
      roll -= w;
      if (roll < 0.0) {
        return i;
      }
    }
    return lastPositive;
  }

  static List<QuestRulesDao.Value> filterMatchingDropInfos(
      List<QuestRulesDao.Value> dropInfos, String stageId, int stageLevel) {
    List<QuestRulesDao.Value> matched = new ArrayList<>(dropInfos.size());
    for (QuestRulesDao.Value info : dropInfos) {
      if (matchesDropCondition(info, stageId, stageLevel)) {
        matched.add(info);
      }
    }
    return matched;
  }

  private static boolean matchesStageTokens(Iterable<String> tokens, String normalizedStage) {
    boolean hasConstraint = false;
    for (String raw : tokens) {
      if (raw == null) {
        continue;
      }
      String token = raw.trim();
      if (token.isEmpty()) {
        continue;
      }
      hasConstraint = true;
      if (token.equals(normalizedStage)) {
        return true;
      }
    }
    return !hasConstraint;
  }

  static boolean matchesDropCondition(QuestRulesDao.Value entry, String stageId, int stageLevel) {
    QuestRulesDao.Value cond = entry.child("DropCondition");
    String normalizedStage = stageId == null ? "" : stageId.trim();
    List<String> stageList = cond.child("StageIds").strings();
    if (!matchesStageTokens(stageList, normalizedStage)) {
      return false;
    }
    String stageText = cond.value("StageIds");
    if (!stageText.isBlank()
        && !matchesStageTokens(Arrays.asList(stageText.split("[|,]")), normalizedStage)) {
      return false;
    }
    String levelRange = cond.value("StageLevelRange");
    if (!levelRange.isBlank()) {
      int[] bounds = parseIntRange(levelRange, stageLevel);
      if (stageLevel < bounds[0] || stageLevel > bounds[1]) {
        return false;
      }
    }
    return true;
  }
}
