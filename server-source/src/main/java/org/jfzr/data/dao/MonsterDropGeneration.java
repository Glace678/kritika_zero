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
  static List<MonsterLootDao.Ground> death(MonsterLootDao owner, long character, String run,
      String stage, String difficulty, String sector, int serial, String npc, float x, float y, float z) {
    return death(owner, character, run, stage, difficulty, sector, serial, npc, x, y, z, "");
  }

  static List<MonsterLootDao.Ground> death(MonsterLootDao owner, long character, String run,
      String stage, String difficulty, String sector, int serial, String npc, float x, float y, float z,
      String intrusionDropId) {
    if (character <= 0 || run == null || run.isBlank() || sector == null
        || NpcClassifier.kindOf(npc) != NpcClassifier.Kind.HOSTILE) {
      return List.of();
    }
    try (var connection = owner.db.open();
        var txn = org.jfzr.feature.WriteTxn.withFiveSecondWait(connection)) {
      List<MonsterLootDao.Ground> drops = List.of();
      if (!GroundLootPersistence.alreadyDropped(connection, character, run, sector, serial)) {
        var loot = prepareMonsterLoot(
            owner, connection, character, run, stage, difficulty, sector, serial, npc, intrusionDropId);
        drops = List.copyOf(GroundLootPersistence.persistGroundDrops(
            connection, character, run, sector, serial, x, y, z, loot.nativeRank(), loot.items()));
      }
      txn.commit();
      return drops;
    } catch (Exception failure) {
      throw new IllegalStateException("Generate configured monster loot failed: " + stage + "/" + npc, failure);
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
      Map<String, Double> resolvedStatuses =
          MonsterLootEquipment.resolveIdentifiedTemplateStatuses(
              store, connection, gear.id(), "", gear.grade(), gear.level(), gear.stats());
      if (resolvedStatuses != null) {
        drops.add(new MonsterLootDao.Item(gear.id(), 1, 0, gear.grade(), resolvedStatuses));
      }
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
    var value2 = resolveNpcLootDefinition(connection, deathKey3);
    if (value2.empty()) {
      value2 = currentValue;
    }

    QuestRulesDao.Value value3 = npcItemPolicy(value2, localDeathKey);
    String dropByType = value3.value("DropByType").trim().toUpperCase(Locale.ROOT);
    if (isNoDropPolicy(dropByType)) {
      return;
    }

    LinkedHashSet<String> categories = MonsterCategoryDrops.extractCategoryIds(value2, value3);
    if ("BY_NPC_ITEM_LIST".equals(dropByType)) {
      rollNpcItemListSafe(owner, connection, value3, currentEntries, currentNumber, currentValue);
      MonsterCategoryDrops.rollCategoryDrops(
          owner, connection, categories, currentEntries, inputDeathKey, currentNumber, currentValue);
      return;
    }
    if (isCategoryOnlyPolicy(dropByType)) {
      MonsterCategoryDrops.rollCategoryDrops(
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
    MonsterCategoryDrops.rollCategoryDrops(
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

  static MonsterLootDao.PreparedMonsterLoot prepareMonsterLoot(MonsterLootDao owner, Connection db,
      long character, String run, String stage, String difficulty, String sector, int serial, String npc)
      throws Exception {
    return prepareMonsterLoot(owner, db, character, run, stage, difficulty, sector, serial, npc, "");
  }

  static MonsterLootDao.PreparedMonsterLoot prepareMonsterLoot(MonsterLootDao owner, Connection db,
      long character, String run, String stage, String difficulty, String sector, int serial, String npc,
      String intrusionDropId)
      throws Exception {
    var definition = GroundLootCatalog.npcDefinition(db, npc, new LinkedHashSet<>());
    if (definition.empty()) {
      throw new IllegalArgumentException("Missing NPC drop definition: " + npc);
    }
    var items = new ArrayList<MonsterLootDao.Item>();
    String rank = definition.value("Rank");
    if (rank.isBlank()) {
      rank = "NORMAL";
    }
    var source = GroundLootCatalog.readLootStage(db, definition, stage);
    int nativeRank = GroundLootCatalog.readNativeLootRank(db, rank);
    if (!definition.value("DropItemWhenDie").equalsIgnoreCase("false")) {
      appendNativeLoot(owner, db, items, definition, npc, stage, difficulty,
          source.level(), source.ruleId(), source.levelRange(), rank);
      if (owner.db.solo().enabled()) {
        tuneGround(owner, db, character, source.level(), rank, difficulty, items);
      }
    }
    appendIntrusionDrops(
        owner, db, items, intrusionDropId, stage, difficulty,
        source.level(), source.levelRange(), rank, definition);
    QuestRuntimeDao.appendCollectibles(
        db, character, run, sector, stage, difficulty, npc, rank, items, owner.random);
    GroundLootPersistence.recordDeath(db, character, run, sector, serial, npc);
    return new MonsterLootDao.PreparedMonsterLoot(nativeRank, items);
  }

  private static void appendIntrusionDrops(
      MonsterLootDao owner,
      Connection connection,
      List<MonsterLootDao.Item> items,
      String intrusionDropId,
      String stageId,
      String difficulty,
      int stageLevel,
      String levelRange,
      String rank,
      QuestRulesDao.Value npcDef)
      throws Exception {
    if (intrusionDropId == null || intrusionDropId.isBlank()) {
      return;
    }
    String dropKey = intrusionDropId.trim();
    if (!MonsterCategoryDrops.loadCategoryDefinition(connection, dropKey).empty()) {
      MonsterCategoryDrops.rollCategoryDrops(
          owner, connection, List.of(dropKey), items, stageId, stageLevel, npcDef);
      return;
    }
    if (MonsterCategoryDrops.tableExists(connection, "monster_loot_rule")) {
      QuestRulesDao.Value rule = findDropRule(connection, dropKey, difficulty, rank);
      if (rule != null) {
        LinkedHashSet<String> categories = new LinkedHashSet<>();
        MonsterDropRules.randomDrops(
            owner, connection, rule.child("RandomDropInfo"), items, stageId, stageLevel, levelRange, npcDef);
        MonsterDropRules.sureDrops(
            owner, connection, rule.child("SurelyDropInfo"), items, stageId, stageLevel, levelRange, npcDef);
        categories.addAll(MonsterCategoryDrops.extractCategoryIds(rule));
        MonsterCategoryDrops.rollCategoryDrops(
            owner, connection, categories, items, stageId, stageLevel, npcDef);
        return;
      }
    }
    if (MonsterCategoryDrops.itemExists(connection, dropKey)) {
      items.add(MonsterLootEquipment.specific(connection, dropKey, 1));
      return;
    }
    log.warn("[monster-loot] unmapped intrusionDropId={} stage={}", dropKey, stageId);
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
    double nothingProb = MonsterCategoryDrops.parseLooseNumber(policy.value("DropNothingProbability"), 0.0);
    List<Double> weights = new ArrayList<>();
    weights.add(nothingProb);
    for (QuestRulesDao.Value row : candidates) {
      weights.add(Math.max(0.0, MonsterCategoryDrops.parseLooseNumber(row.value("Probability"), 0.0)));
    }
    double count = MonsterCategoryDrops.parseLooseNumber(policy.value("ItemDropCount"), 1.0);
    int drawCount = MonsterCategoryDrops.rollDrawCount(owner.random, count);
    for (int i = 0; i < drawCount; i++) {
      int pick = MonsterCategoryDrops.chooseWeighted(owner.random, weights);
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
    if (!MonsterCategoryDrops.itemExists(connection, itemId)) {
      log.warn("[monster-loot] skipping missing ItemInfo for NPC item list drop: {}", itemId);
      return;
    }
    int count = MonsterCategoryDrops.betweenRange(owner.random, row.value("DropCount"), 1);
    MonsterLootDao.Item item = MonsterLootEquipment.specific(connection, itemId, count);
    items.add(MonsterCategoryDrops.enhanceIfAvailable(owner, connection, item, row.value("RandomEnhanceInfoId")));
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
    if (!MonsterCategoryDrops.tableExists(connection, "monster_loot_rule") || ruleId == null || ruleId.isBlank()) {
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
    categories.addAll(MonsterCategoryDrops.extractCategoryIds(rule));
  }

  private static QuestRulesDao.Value resolveNpcLootDefinition(Connection connection, String npcId)
      throws Exception {
    if (npcId == null || npcId.isBlank()) {
      return QuestRulesDao.EMPTY;
    }
    QuestRulesDao.Value direct =
        MonsterLootEquipment.definition(connection, "monster_loot_npc", "npc_id", npcId);
    if (!direct.empty() || !MonsterCategoryDrops.tableExists(connection, "NamedNpc")) {
      return direct;
    }
    LinkedHashSet<String> visited = new LinkedHashSet<>();
    visited.add(npcId);
    String currentId = npcId;
    while (visited.size() <= 32) {
      String baseId = findNamedNpcBaseId(connection, currentId);
      if (baseId == null || baseId.isBlank()) {
        return QuestRulesDao.EMPTY;
      }
      if (!visited.add(baseId) || visited.size() > 32) {
        log.warn(
            "[monster-loot] cyclic or excessive NamedNpc loot inheritance: {} -> {}",
            npcId,
            baseId);
        return QuestRulesDao.EMPTY;
      }
      QuestRulesDao.Value inherited =
          MonsterLootEquipment.definition(connection, "monster_loot_npc", "npc_id", baseId);
      if (!inherited.empty()) {
        return inherited;
      }
      currentId = baseId;
    }
    return QuestRulesDao.EMPTY;
  }

  private static String findNamedNpcBaseId(Connection connection, String npcId) throws Exception {
    try (PreparedStatement ps =
        connection.prepareStatement(
            "SELECT BaseNpcId FROM NamedNpc WHERE Id=? ORDER BY row_id LIMIT 1")) {
      ps.setString(1, npcId);
      try (ResultSet rs = ps.executeQuery()) {
        return rs.next() ? rs.getString(1) : null;
      }
    }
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

}
