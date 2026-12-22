// 【模块职责】处理已确认死亡、原版掉落以及已启用的单人掉落规则。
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
import java.util.Collection;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.random.RandomGenerator;
import org.jfzr.balance.SoloLootPolicy;
import org.jfzr.protocol.NpcClassifier;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

final class MonsterDropGeneration {
  private static final Logger log = LoggerFactory.getLogger(MonsterDropGeneration.class);
  static List<MonsterLootDao.Ground> death(MonsterLootDao owner,
      long deathId,
      String deathKey,
      String inputDeathKey,
      String localDeathKey,
      String deathKey2,
      int deathIndex,
      String deathKey3,
      float amount,
      float inputAmount,
      float localAmount) {
    if (!(deathId > 0L
        && deathKey != null
        && !deathKey.isBlank()
        && deathKey2 != null
        && NpcClassifier.kindOf(deathKey3) == NpcClassifier.Kind.HOSTILE)) {
      return List.of();
    }

    try (Connection connection = owner.db.open();
        Statement statement = connection.createStatement(); ) {
      List entries;

      statement.execute("PRAGMA busy_timeout=5000");
      statement.execute("BEGIN IMMEDIATE");

      try {
        if (GroundLootPersistence.commitLootReplay(connection, statement, deathId, deathKey, deathKey2, deathIndex)) {
          return List.of();
        }

        MonsterLootDao.PreparedMonsterLoot loot =
            prepareMonsterLoot(owner,
                connection,
                deathId,
                deathKey,
                inputDeathKey,
                localDeathKey,
                deathKey2,
                deathIndex,
                deathKey3);
        int localNumber = loot.nativeRank();
        ArrayList currentEntries = loot.items();
        List<MonsterLootDao.Ground> localEntries =
            GroundLootPersistence.persistGroundDrops(
                connection,
                deathId,
                deathKey,
                deathKey2,
                deathIndex,
                amount,
                inputAmount,
                localAmount,
                localNumber,
                currentEntries);
        statement.execute("COMMIT");
        entries = List.copyOf(localEntries);
      } catch (Exception failure) {
        statement.execute("ROLLBACK");
        throw failure;
      }

      return entries;
    } catch (Exception currentFailure) {
      throw new IllegalStateException(
          "Generate configured monster loot failed: " + inputDeathKey + "/" + deathKey3,
          currentFailure);
    }
  }

  static void tuneGround(MonsterLootDao store,
      Connection connection, long role, int stage, String rank, String difficulty, List<MonsterLootDao.Item> drops)
      throws Exception {
    boolean boss = "BOSS".equalsIgnoreCase(rank);
    int d = SoloLootPolicy.difficulty(difficulty);
    // Only trim ordinary generated low-grade clutter. Keep every native fixed/quest/gold drop.
    for (var it = drops.iterator(); it.hasNext(); ) {
      MonsterLootDao.Item item = it.next();
      if (("LOW".equals(item.grade()) || "MIDDLE".equals(item.grade()))
          && store.random.nextInt(100) < 65
          && store.soloLoot.template(connection, item.id())) {
        it.remove();
      }
    }
    if (!boss) {
      return;
    }

    var tuning = store.db.solo().world();
    int misses = SoloLootPolicy.misses(connection, role);
    var owner = SoloLootPolicy.owner(connection, role);
    boolean natural = false;
    for (var item : drops) {
      if (SoloLootPolicy.premium(item.grade())
          && store.soloLoot.nativeWearable(connection, owner, item.id())) {
        natural = true;
        break;
      }
    }

    var gear =
        store.soloLoot.pick(
            connection,
            owner,
            stage,
            SoloLootPolicy.ticket(store.random, tuning, d, 0, natural ? 0 : misses, true),
            store.random);
    if (gear != null) {
      drops.add(new MonsterLootDao.Item(gear.id(), 1, 0, gear.grade(), gear.stats()));
    }

    SoloLootPolicy.record(
        connection,
        role,
        misses,
        natural || (gear != null && gear.wearable() && SoloLootPolicy.premium(gear.grade())),
        tuning.pityLimit());
    if (store.random.nextInt(100) < 20 + d * 8) {
      drops.add(MonsterLootEquipment.specific(connection, org.jfzr.balance.EnhanceService.MATERIAL, 1));
    }

    if (store.random.nextInt(100) < 18 + d * 5) {
      drops.add(MonsterLootEquipment.specific(connection, "ep_1_manapotion_1", 1));
    }
  }

  static void appendNativeLoot(MonsterLootDao owner,
      Connection connection,
      List<MonsterLootDao.Item> currentEntries,
      QuestRulesDao.Value currentValue,
      String deathKey3,
      String inputDeathKey,
      String localDeathKey,
      int currentNumber,
      String text,
      String currentText,
      String localValue)
      throws Exception {
    QuestRulesDao.Value value2 = MonsterLootEquipment.definition(connection, "monster_loot_npc", "npc_id", deathKey3);
    if (value2.empty()) {
      value2 = currentValue;
    }

    QuestRulesDao.Value value3 = npcItemPolicy(value2, localDeathKey);
    String dropByType = value3.value("DropByType").trim().toUpperCase(Locale.ROOT);
    if (isNoDropPolicy(dropByType)) {
      return;
    }

    LinkedHashSet<String> categories = extractCategoryIds(value2, value3);
    if ("BY_NPC_ITEM_LIST".equals(dropByType)) {
      rollNpcItemListSafe(owner, connection, value3, currentEntries, currentNumber, currentValue);
      rollCategoryDrops(
          owner, connection, categories, currentEntries, inputDeathKey, currentNumber, currentValue);
      return;
    }
    if (isCategoryOnlyPolicy(dropByType)) {
      rollCategoryDrops(
          owner, connection, categories, currentEntries, inputDeathKey, currentNumber, currentValue);
      return;
    }
    if (!dropByType.isEmpty() && !isRuleBasedPolicy(dropByType) && !isCombinedPolicy(dropByType)) {
      log.warn("[monster-loot] unmapped DropByType={} for npc={}, using rule+category fallback",
          dropByType, deathKey3);
    }
    if (isCombinedPolicy(dropByType) || !value3.child("Items").children().isEmpty()) {
      rollNpcItemListSafe(owner, connection, value3, currentEntries, currentNumber, currentValue);
    }
    rollRuleDropsIfPresent(
        owner, connection, text, localDeathKey, localValue, currentEntries,
        inputDeathKey, currentNumber, currentText, currentValue, categories);
    rollCategoryDrops(
        owner, connection, categories, currentEntries, inputDeathKey, currentNumber, currentValue);
  }

  static QuestRulesDao.Value npcItemPolicy(QuestRulesDao.Value source, String difficulty) {
    QuestRulesDao.Value selected = source.child("ItemDropInfo");
    for (QuestRulesDao.Value variant : source.child("ItemDropInfoByStageDifficulty").children()) {
      if (Arrays.asList(variant.value("DifficultyRange").split("[|, ]+")).contains(difficulty)) {
        selected = variant;
      }
    }
    return selected;
  }

  static boolean hasDirectNpcItem(QuestRulesDao.Value policy, String item) {
    return policy.value("DropByType").equals("BY_NPC_ITEM_LIST")
        && RewardInputs.number(policy.value("ItemDropCount"), 1.0) > 0.0
        && policy.child("Items").children().stream().anyMatch(row -> item.equals(row.value("Id"))
            && RewardInputs.number(row.value("Probability"), 0.0) > 0.0);
  }

  static MonsterLootDao.PreparedMonsterLoot prepareMonsterLoot(MonsterLootDao owner,
      Connection connection,
      long deathId,
      String deathKey,
      String inputDeathKey,
      String localDeathKey,
      String deathKey2,
      int deathIndex,
      String deathKey3)
      throws Exception {
    QuestRulesDao.Value currentValue = GroundLootCatalog.npcDefinition(connection, deathKey3, new LinkedHashSet<>());
    if (currentValue.empty()) {
      throw new IllegalArgumentException("Missing NPC drop definition: " + deathKey3);
    }

    ArrayList currentEntries = new ArrayList();
    String localValue = currentValue.value("Rank");
    if (localValue.isBlank()) {
      localValue = "NORMAL";
    }

    MonsterLootDao.LootStageContext lootStage = GroundLootCatalog.readLootStage(connection, currentValue, inputDeathKey);
    int currentNumber = lootStage.level();
    String text = lootStage.ruleId();
    String currentText = lootStage.levelRange();

    int localNumber = GroundLootCatalog.readNativeLootRank(connection, localValue);
    if (!currentValue.value("DropItemWhenDie").equalsIgnoreCase("false")) {
      appendNativeLoot(owner,
          connection,
          currentEntries,
          currentValue,
          deathKey3,
          inputDeathKey,
          localDeathKey,
          currentNumber,
          text,
          currentText,
          localValue);
    }

    if (owner.db.solo().enabled() && !currentValue.value("DropItemWhenDie").equalsIgnoreCase("false")) {
      tuneGround(owner, connection, deathId, currentNumber, localValue, localDeathKey, currentEntries);
    }

    QuestRuntimeDao.appendCollectibles(
        connection,
        deathId,
        deathKey,
        deathKey2,
        inputDeathKey,
        localDeathKey,
        deathKey3,
        localValue,
        currentEntries,
        owner.random);

    try (PreparedStatement insertMonsterLootDeath =
        connection.prepareStatement("INSERT INTO monster_loot_death VALUES(?,?,?,?,?)")) {
      GroundLootCatalog.identity(insertMonsterLootDeath, deathId, deathKey, deathKey2, deathIndex);
      insertMonsterLootDeath.setString(5, deathKey3);
      insertMonsterLootDeath.executeUpdate();
    }

    return new MonsterLootDao.PreparedMonsterLoot(localNumber, currentEntries);
  }

  private static boolean isNoDropPolicy(String policy) {
    return "NONE".equals(policy) || "NO_DROP".equals(policy)
        || "DISABLE".equals(policy) || "DISABLED".equals(policy);
  }

  private static boolean isCategoryOnlyPolicy(String policy) {
    return "BY_CATEGORY".equals(policy) || "BY_CATEGORY_LIST".equals(policy)
        || "BY_CATEGORY_DROP".equals(policy) || "BY_CATEGORY_DROP_INFO".equals(policy);
  }

  private static boolean isRuleBasedPolicy(String policy) {
    return "BY_RULE".equals(policy) || "BY_DROP_RULE".equals(policy)
        || "BY_ITEM_DROP_RULE".equals(policy) || "BY_STAGE_RULE".equals(policy)
        || "BY_STAGE_DROP_RULE".equals(policy) || "DEFAULT".equals(policy);
  }

  private static boolean isCombinedPolicy(String policy) {
    return "BY_BOTH".equals(policy) || "ALL".equals(policy)
        || "COMBINED".equals(policy) || "BY_NPC_ITEM_LIST_AND_RULE".equals(policy);
  }

  private static void rollNpcItemListSafe(
      MonsterLootDao owner,
      Connection connection,
      QuestRulesDao.Value policy,
      List<MonsterLootDao.Item> items,
      int stageLevel,
      QuestRulesDao.Value npcDef)
      throws Exception {
    List<QuestRulesDao.Value> candidates =
        policy.child("Items").children().stream()
            .filter(row -> !row.value("Id").isBlank())
            .toList();
    if (candidates.isEmpty()) {
      return;
    }
    double nothingProb = parseLooseNumber(policy.value("DropNothingProbability"), 0.0);
    List<Double> weights = new ArrayList<>();
    weights.add(nothingProb);
    for (QuestRulesDao.Value row : candidates) {
      weights.add(Math.max(0.0, parseLooseNumber(row.value("Probability"), 0.0)));
    }
    int drawCount = rollDrawCount(owner.random, parseLooseNumber(policy.value("ItemDropCount"), 1.0));
    for (int i = 0; i < drawCount; i++) {
      int pick = chooseWeighted(owner.random, weights);
      if (pick <= 0) {
        continue;
      }
      QuestRulesDao.Value row = candidates.get(pick - 1);
      addNpcListCandidate(owner, connection, row, items, stageLevel, npcDef);
    }
  }

  private static void addNpcListCandidate(
      MonsterLootDao owner,
      Connection connection,
      QuestRulesDao.Value row,
      List<MonsterLootDao.Item> items,
      int stageLevel,
      QuestRulesDao.Value npcDef)
      throws Exception {
    String itemId = row.value("Id");
    if ("DropNothing".equals(itemId)) {
      return;
    }
    if ("Gold".equals(itemId)) {
      items.add(MonsterLootEquipment.gold(owner, connection, QuestRulesDao.EMPTY, stageLevel, npcDef));
      return;
    }
    if (!itemExists(connection, itemId)) {
      log.warn("[monster-loot] skipping missing ItemInfo for NPC item list drop: {}", itemId);
      return;
    }
    int count = betweenRange(owner.random, row.value("DropCount"), 1);
    MonsterLootDao.Item item = MonsterLootEquipment.specific(connection, itemId, count);
    items.add(enhanceIfAvailable(owner, connection, item, row.value("RandomEnhanceInfoId")));
  }

  private static void rollRuleDropsIfPresent(
      MonsterLootDao owner,
      Connection connection,
      String ruleId,
      String difficulty,
      String rank,
      List<MonsterLootDao.Item> items,
      String stageId,
      int stageLevel,
      String levelRange,
      QuestRulesDao.Value npcDef,
      LinkedHashSet<String> categories)
      throws Exception {
    if (!tableExists(connection, "monster_loot_rule") || ruleId == null || ruleId.isBlank()) {
      return;
    }
    QuestRulesDao.Value rule = findDropRule(connection, ruleId, difficulty, rank);
    if (rule == null) {
      log.warn("[monster-loot] missing loot rule {}/{}/{}, skipping rule roll", ruleId, difficulty, rank);
      return;
    }
    MonsterDropRules.randomDrops(
        owner, connection, rule.child("RandomDropInfo"), items, stageId, stageLevel, levelRange, npcDef);
    MonsterDropRules.sureDrops(
        owner, connection, rule.child("SurelyDropInfo"), items, stageId, stageLevel, levelRange, npcDef);
    categories.addAll(extractCategoryIds(rule));
  }

  private static QuestRulesDao.Value findDropRule(
      Connection connection, String ruleId, String difficulty, String rank) throws Exception {
    try (PreparedStatement ps =
        connection.prepareStatement(
            "SELECT definition_xml FROM monster_loot_rule WHERE rule_id=? AND difficulty=? AND rank=?")) {
      ps.setString(1, ruleId);
      ps.setString(2, difficulty);
      ps.setString(3, rank);
      try (ResultSet rs = ps.executeQuery()) {
        if (!rs.next()) {
          return null;
        }
        return QuestRulesDao.parse(rs.getString(1));
      }
    }
  }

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
      rollSingleCategory(owner, connection, categoryId, category, items, stageId, stageLevel, npcDef);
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
    List<QuestRulesDao.Value> dropInfos = category.child("DropInfos").children();
    double goldProb = Math.max(0.0, parseLooseNumber(category.child("Gold").value("Probability"), 0.0));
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
      applyCategoryPick(owner, connection, categoryId, category, dropInfos, pick, items, stageId, stageLevel, npcDef);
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
        items.add(MonsterLootEquipment.gold(owner, connection, category.child("Gold"), stageLevel, npcDef));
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

  private static MonsterLootDao.Item enhanceIfAvailable(
      MonsterLootDao owner, Connection connection, MonsterLootDao.Item item, String enhanceId)
      throws Exception {
    if (enhanceId == null || enhanceId.isBlank() || "Gold".equals(item.id())) {
      return item;
    }
    if (!tableExists(connection, "RandomEnhanceInfo") || !tableExists(connection, "EnhanceProbability")) {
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
          MonsterLootEquipment.definition(connection, "monster_loot_category", "category_id", categoryId);
      if (!xml.empty()) {
        return xml;
      }
    }
    return loadCategoryFromSdbTables(connection, categoryId);
  }

  private static QuestRulesDao.Value loadCategoryFromSdbTables(Connection connection, String categoryId)
      throws Exception {
    if (!tableExists(connection, "CategoryDropInfo")) {
      return QuestRulesDao.EMPTY;
    }
    String sql =
        "SELECT row_id,RandomEnhanceInfoId,DropCount,DropProbability,Gold_DropCount,Gold_Probability "
            + "FROM CategoryDropInfo WHERE Id=? ORDER BY row_id LIMIT 1";
    try (PreparedStatement ps = connection.prepareStatement(sql)) {
      ps.setString(1, categoryId);
      try (ResultSet rs = ps.executeQuery()) {
        if (!rs.next()) {
          return QuestRulesDao.EMPTY;
        }
        String rowId = Long.toString(rs.getLong(1));
        List<QuestRulesDao.Value> dropInfos = loadCategoryDropItems(connection, rowId);
        List<QuestRulesDao.Value> children = new ArrayList<>();
        children.add(scalar("Id", categoryId));
        children.add(scalar("RandomEnhanceInfoId", Objects.requireNonNullElse(rs.getString(2), "")));
        children.add(scalar("DropCount", Objects.requireNonNullElse(rs.getString(3), "0")));
        children.add(scalar("DropProbability", Objects.requireNonNullElse(rs.getString(4), "0")));
        children.add(new QuestRulesDao.Value("Gold", "", "", List.of(
            scalar("DropCount", Objects.requireNonNullElse(rs.getString(5), "(0,0)")),
            scalar("Probability", Objects.requireNonNullElse(rs.getString(6), "0")))));
        children.add(new QuestRulesDao.Value("DropInfos", "Array", "", dropInfos));
        return new QuestRulesDao.Value("item", "Apple::Sdb::CategoryDropInfo", "", children);
      }
    }
  }

  private static List<QuestRulesDao.Value> loadCategoryDropItems(Connection connection, String parentRowId)
      throws Exception {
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
    List<QuestRulesDao.Value> cond = List.of(
        scalar("StageIds", Objects.requireNonNullElse(rs.getString(3), "")),
        scalar("StageLevelRange", Objects.requireNonNullElse(rs.getString(4), "")));
    return new QuestRulesDao.Value("item", "Apple::Sdb::ItemDropRuleInfo::DropItemInfo", "", List.of(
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

  static boolean matchesDropCondition(QuestRulesDao.Value entry, String stageId, int stageLevel) {
    QuestRulesDao.Value cond = entry.child("DropCondition");
    List<String> stageList = cond.child("StageIds").strings();
    if (!stageList.isEmpty() && !stageList.contains(stageId)) {
      return false;
    }
    String stageText = cond.value("StageIds");
    if (!stageText.isBlank() && !Arrays.asList(stageText.split("[|,]")).contains(stageId)) {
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
