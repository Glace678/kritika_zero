// 【模块职责】处理已确认死亡、原版掉落以及已启用的单人掉落规则。
// 【上游入口与下游输出】同一原版业务接口读取原有 SQLite 表；不改变表结构、返回码或客户端协议。
// 【线程模型与不变量】沿用每次调用的数据库连接和事务边界，不能越过角色与账号归属。
// 【安全修改指南（供人类与轻量 AI 阅读）】改结算或查询同时检查成功、拒绝和回滚路径，不使用真实存档。
package org.jfzr.data.dao;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashSet;
import java.util.List;
import org.jfzr.balance.SoloLootPolicy;
import org.jfzr.protocol.NpcClassifier;

final class MonsterDropGeneration {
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

    if (value3.value("DropByType").equals("BY_NPC_ITEM_LIST")) {
      MonsterDropRules.npcList(owner, connection, value3, currentEntries, currentNumber, currentValue);
      MonsterDropRules.categoryDrops(owner,
          connection,
          value2.child("CategoryDropInfoIds").strings(),
          currentEntries,
          inputDeathKey,
          currentNumber,
          currentValue);
    } else {
      if (!value3.value("DropByType").isBlank()) {
        throw new UnsupportedOperationException(
            "Unverified NPC drop policy: " + value3.value("DropByType"));
      }

      QuestRulesDao.Value value5 =
          MonsterDropRules.readConfiguredDropRule(connection, text, localDeathKey, localValue);
      MonsterDropRules.randomDrops(owner,
          connection,
          value5.child("RandomDropInfo"),
          currentEntries,
          inputDeathKey,
          currentNumber,
          currentText,
          currentValue);
      MonsterDropRules.sureDrops(owner,
          connection,
          value5.child("SurelyDropInfo"),
          currentEntries,
          inputDeathKey,
          currentNumber,
          currentText,
          currentValue);
      LinkedHashSet members = new LinkedHashSet<>(value5.child("CategoryDropInfoIds").strings());
      members.addAll(value2.child("CategoryDropInfoIds").strings());
      MonsterDropRules.categoryDrops(owner,
          connection, members, currentEntries, inputDeathKey, currentNumber, currentValue);
    }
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
}
