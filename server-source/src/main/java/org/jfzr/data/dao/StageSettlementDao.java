// 【模块职责】保留关卡结算公开入口、选牌记录和原奖励采样规则入口。
// 【上游入口与下游输出】同一原版业务接口读取原有 SQLite 表；不改变表结构、返回码或客户端协议。
// 【线程模型与不变量】沿用每次调用的数据库连接和事务边界，不能越过角色与账号归属。
// 【安全修改指南（供人类与轻量 AI 阅读）】改结算或查询同时检查成功、拒绝和回滚路径，不使用真实存档。
package org.jfzr.data.dao;

import java.security.SecureRandom;
import java.sql.Connection;
import java.util.ArrayList;
import java.util.Collection;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.random.RandomGenerator;
import org.jfzr.data.Database;
import org.jfzr.feature.FeatureDb;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

public final class StageSettlementDao {
  static final Logger log = LoggerFactory.getLogger(StageSettlementDao.class);

  final Database db;

  final org.jfzr.balance.SoloLootPolicy soloLoot = new org.jfzr.balance.SoloLootPolicy();

  final RandomGenerator random;

  public StageSettlementDao(Database inputDb) {
    this(inputDb, new SecureRandom());
  }

  public StageSettlementDao(Database inputDb, RandomGenerator inputRandom) {
    this.db = inputDb;
    this.random = inputRandom;
  }

  public String defaultRank() {
    return StageSettlementHistory.defaultRank(this);
  }

  public org.jfzr.balance.RunMetrics.Snapshot findPerformance(long findPerformanceId, String findPerformanceKey) {
    return StageSettlementHistory.findPerformance(this, findPerformanceId, findPerformanceKey);
  }

  public StageSettlementDao.Run prepare(long prepareId, String prepareKey, String inputPrepareKey, String localPrepareKey, String prepareKey2, int prepareIndex) {
    return StageSettlementPreparation.prepare(this, prepareId, prepareKey, inputPrepareKey, localPrepareKey, prepareKey2, prepareIndex);
  }

  public StageSettlementDao.Run prepare(long prepareId, String prepareKey, String inputPrepareKey, String localPrepareKey, String prepareKey2, int prepareIndex, org.jfzr.balance.RunMetrics.Snapshot stats) {
    return StageSettlementPreparation.prepare(this, prepareId, prepareKey, inputPrepareKey, localPrepareKey, prepareKey2, prepareIndex, stats);
  }

  public StageSettlementDao.Run find(long findId, String findKey) {
    return StageSettlementHistory.find(this, findId, findKey);
  }

  public byte[] receipt(long receiptId, String receiptKey, int receiptIndex) {
    return StageSettlementHistory.receipt(this, receiptId, receiptKey, receiptIndex);
  }

  public byte[] saveReceipt(long saveReceiptId, String saveReceiptKey, int saveReceiptIndex, byte[] payload) {
    return StageSettlementHistory.saveReceipt(this, saveReceiptId, saveReceiptKey, saveReceiptIndex, payload);
  }

  public StageSettlementDao.Claim claim(long claimId, String claimKey, int claimIndex) {
    return StageSettlementClaims.claim(this, claimId, claimKey, claimIndex);
  }

  StageSettlementDao.Reward sample(
      Connection connection,
      QuestRulesDao.Value inputValue,
      String sampleKey,
      int sampleIndex,
      String inputSampleKey,
      String localSampleKey,
      int inputSampleIndex,
      long character)
      throws Exception {
    LinkedHashSet<String> categoryIds = MonsterDropGeneration.extractCategoryIds(inputValue);
    if (!categoryIds.isEmpty()) {
      List<StageSettlementDao.Reward> catRewards =
          sampleCategoryRewards(
              connection, categoryIds, sampleKey, sampleIndex, inputSampleKey, inputSampleIndex);
      if (!catRewards.isEmpty()) {
        return catRewards.get(this.random.nextInt(catRewards.size()));
      }
    }

    QuestRulesDao.Value currentValue = inputValue.child("RandomDropInfo");
    double currentNumber = MonsterDropGeneration.parseLooseNumber(currentValue.value("DropCount"), 0.0);
    if (currentNumber <= 0.0) {
      return emptyReward(inputSampleIndex);
    }

    double localNumber =
        Math.max(0.0, MonsterDropGeneration.parseLooseNumber(currentValue.value("DropNothingProbability"), 0.0));
    double number2 =
        Math.max(0.0, MonsterDropGeneration.parseLooseNumber(currentValue.child("Gold").value("Probability"), 0.0));
    double number3 =
        Math.max(0.0, MonsterDropGeneration.parseLooseNumber(currentValue.child("Equipable").value("Probability"), 0.0));
    List<QuestRulesDao.Value> entries = currentValue.child("DropInfos").children();
    List<Double> currentEntries = new ArrayList<>(List.of(localNumber, number2, number3));

    for (QuestRulesDao.Value localValue : entries) {
      currentEntries.add(Math.max(0.0, MonsterDropGeneration.parseLooseNumber(localValue.value("Probability"), 0.0)));
    }

    int currentChoose = MonsterDropGeneration.chooseWeighted(this.random, currentEntries);
    if (currentChoose <= 0) {
      return emptyReward(inputSampleIndex);
    }
    if (currentChoose == 1) {
      return StageRewardCardDraws.sampleSettlementGold(this,
          connection, currentValue, sampleIndex, inputSampleKey, inputSampleIndex);
    }
    if (currentChoose > 2) {
      return StageRewardCardDraws.sampleSpecificSettlementReward(this,
          connection, entries, currentChoose, sampleKey, sampleIndex, inputSampleIndex);
    }
    return StageRewardCardDraws.sampleSettlementEquipment(this,
        connection, currentValue, localSampleKey, inputSampleIndex, character);
  }

  List<StageSettlementDao.Reward> sampleCategoryRewards(
      Connection connection,
      Collection<String> categoryIds,
      String stageId,
      int stageLevel,
      String clearRank,
      int rewardType)
      throws Exception {
    List<StageSettlementDao.Reward> results = new ArrayList<>();
    for (String categoryId : categoryIds) {
      QuestRulesDao.Value category =
          MonsterDropGeneration.loadCategoryDefinition(connection, categoryId);
      if (category.empty()) {
        log.warn("[stage-reward] missing category drop definition: {}", categoryId);
        continue;
      }
      sampleSingleCategory(connection, categoryId, category, stageId, stageLevel, clearRank, rewardType, results);
    }
    return results;
  }

  private void sampleSingleCategory(
      Connection connection,
      String categoryId,
      QuestRulesDao.Value category,
      String stageId,
      int stageLevel,
      String clearRank,
      int rewardType,
      List<StageSettlementDao.Reward> out)
      throws Exception {
    double dropProb = MonsterDropGeneration.parseLooseNumber(category.value("DropProbability"), 0.0);
    double dropCount = MonsterDropGeneration.parseLooseNumber(category.value("DropCount"), 0.0);
    if (!Double.isFinite(dropProb) || dropProb <= 0.0 || dropCount <= 0.0) {
      return;
    }
    if (this.random.nextDouble() * 100.0 >= dropProb) {
      return;
    }
    List<QuestRulesDao.Value> dropInfos = category.child("DropInfos").children();
    double goldProb = Math.max(0.0, MonsterDropGeneration.parseLooseNumber(category.child("Gold").value("Probability"), 0.0));
    List<Double> weights = new ArrayList<>();
    weights.add(goldProb);
    for (QuestRulesDao.Value info : dropInfos) {
      weights.add(Math.max(0.0, MonsterDropGeneration.parseLooseNumber(info.value("Probability"), 0.0)));
    }
    int draws = MonsterDropGeneration.rollDrawCount(this.random, dropCount);
    for (int i = 0; i < draws; i++) {
      int pick = MonsterDropGeneration.chooseWeighted(this.random, weights);
      if (pick < 0) {
        return;
      }
      StageSettlementDao.Reward reward =
          resolveCategoryPick(connection, categoryId, category, dropInfos, pick, stageId, stageLevel, clearRank, rewardType);
      if (!"NONE".equals(reward.kind())) {
        out.add(reward);
      }
    }
  }

  private StageSettlementDao.Reward resolveCategoryPick(
      Connection connection,
      String categoryId,
      QuestRulesDao.Value category,
      List<QuestRulesDao.Value> dropInfos,
      int pick,
      String stageId,
      int stageLevel,
      String clearRank,
      int rewardType)
      throws Exception {
    if (pick == 0) {
      return sampleCategoryGold(connection, category, stageLevel, clearRank, rewardType);
    }
    QuestRulesDao.Value entry = dropInfos.get(pick - 1);
    if (!MonsterDropGeneration.matchesDropCondition(entry, stageId, stageLevel)) {
      return emptyReward(rewardType);
    }
    String itemId = entry.value("Id").isBlank() ? entry.value("ItemId") : entry.value("Id");
    if (itemId.isBlank() || "DropNothing".equals(itemId)) {
      return emptyReward(rewardType);
    }
    if (!MonsterDropGeneration.itemExists(connection, itemId)) {
      log.warn("[stage-reward] skipping missing ItemInfo {} in category {}", itemId, categoryId);
      return emptyReward(rewardType);
    }
    int count = MonsterDropGeneration.betweenRange(this.random, entry.value("DropCount"), 1);
    if (count <= 0) {
      return emptyReward(rewardType);
    }
    return StageSettlementRules.specific(this, connection, itemId, count, rewardType);
  }

  private StageSettlementDao.Reward sampleCategoryGold(
      Connection connection,
      QuestRulesDao.Value category,
      int stageLevel,
      String clearRank,
      int rewardType)
      throws Exception {
    String goldRange = category.child("Gold").value("AmountRange");
    if (!goldRange.isBlank()) {
      long gold = StageSettlementRules.between(this, goldRange);
      return new StageSettlementDao.Reward("GOLD", "", 0, gold, "", 0, 0L, rewardType, null, Map.of());
    }
    if (!MonsterDropGeneration.tableExists(connection, "StageRewardGoldElement")) {
      return emptyReward(rewardType);
    }
    String sql =
        "SELECT GoldRange FROM StageRewardGoldElement "
            + "WHERE CAST(StageLevel AS INTEGER)=? AND ClearRank=? ORDER BY row_id LIMIT 1";
    try (var ps = connection.prepareStatement(sql)) {
      ps.setInt(1, stageLevel);
      ps.setString(2, clearRank);
      try (var rs = ps.executeQuery()) {
        if (!rs.next()) {
          return emptyReward(rewardType);
        }
        long gold = StageSettlementRules.between(this, rs.getString(1));
        return new StageSettlementDao.Reward("GOLD", "", 0, gold, "", 0, 0L, rewardType, null, Map.of());
      }
    }
  }

  private static StageSettlementDao.Reward emptyReward(int rewardType) {
    return new StageSettlementDao.Reward("NONE", "", 0, 0L, "", 0, 0L, rewardType, null, Map.of());
  }

  public static record Card(int index, List<StageSettlementDao.Reward> rewards) {}

  public static record Claim(
      String code,
      boolean replay,
      StageSettlementDao.Run run,
      List<FeatureDb.InventoryChange> changes,
      long goldBefore,
      long goldAfter,
      CharacterProgressionDao.Change progression) {
    public Claim(
        String code,
        boolean replay,
        Run run,
        List<FeatureDb.InventoryChange> changes,
        long goldBefore,
        long goldAfter) {
      this(code, replay, run, changes, goldBefore, goldAfter, null);
    }

    public boolean ok() {
      return this.code.equals("OK");
    }
  }

  public static record Reward(
      String kind,
      String itemId,
      int count,
      long gold,
      String grade,
      int itemLevel,
      long itemRowId,
      int rewardType,
      Long inventoryId,
      Map<String, Double> statuses) {}

  public static record Run(
      long characterId,
      String runId,
      String stageId,
      String difficulty,
      String rank,
      String ruleId,
      int stageLevel,
      boolean vip,
      int rewardCount,
      List<StageSettlementDao.Card> cards,
      Integer chosenIndex) {}

  record SettlementStage(String rule, String levelRange, int level, String vipRule) {}

  record SettlementRules(
      QuestRulesDao.Value base, QuestRulesDao.Value vip, boolean member, int count) {}
}
