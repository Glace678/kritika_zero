// 【模块职责】保留关卡结算公开入口、选牌记录和原奖励采样规则入口。
// 【上游入口与下游输出】同一原版业务接口读取原有 SQLite 表；不改变表结构、返回码或客户端协议。
// 【线程模型与不变量】沿用每次调用的数据库连接和事务边界，不能越过角色与账号归属。
// 【安全修改指南（供人类与轻量 AI 阅读）】改结算或查询同时检查成功、拒绝和回滚路径，不使用真实存档。
package org.jfzr.data.dao;

import java.security.SecureRandom;
import java.sql.Connection;
import java.util.ArrayList;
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
    if (!inputValue.child("CategoryDropInfoIds").strings().isEmpty()) {
      throw new UnsupportedOperationException(
          "CategoryDropInfo clear rewards require a verified category adapter for " + sampleKey);
    }

    QuestRulesDao.Value currentValue = inputValue.child("RandomDropInfo");
    double currentNumber = RewardInputs.number(currentValue.value("DropCount"), 0.0);
    if (currentNumber == 0.0) {
      return new StageSettlementDao.Reward(
          "NONE", "", 0, 0L, "", 0, 0L, inputSampleIndex, null, Map.of());
    }

    double localNumber = RewardInputs.number(currentValue.value("DropNothingProbability"), 0.0);
    double number2 = RewardInputs.number(currentValue.child("Gold").value("Probability"), 0.0);
    double number3 = RewardInputs.number(currentValue.child("Equipable").value("Probability"), 0.0);
    List entries = currentValue.child("DropInfos").children();
    ArrayList currentEntries = new ArrayList<>(List.of(localNumber, number2, number3));

    for (QuestRulesDao.Value localValue :
        (java.lang.Iterable<QuestRulesDao.Value>) (java.lang.Iterable<?>) (entries)) {
      currentEntries.add(RewardInputs.number(localValue.value("Probability"), 0.0));
    }

    int currentChoose = StageSettlementRules.choose(this, currentEntries);
    if (currentChoose == 0) {
      return new StageSettlementDao.Reward(
          "NONE", "", 0, 0L, "", 0, 0L, inputSampleIndex, null, Map.of());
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
