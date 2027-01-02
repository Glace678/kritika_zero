// 【模块职责】保留运行时任务动作入口和启动时索引选择。
// 【上游入口与下游输出】同一原版业务接口读取原有 SQLite 表；不改变表结构、返回码或客户端协议。
// 【线程模型与不变量】沿用每次调用的数据库连接和事务边界，不能越过角色与账号归属。
// 【安全修改指南（供人类与轻量 AI 阅读）】改结算或查询同时检查成功、拒绝和回滚路径，不使用真实存档。
package org.jfzr.data.dao;

import java.sql.Connection;
import java.sql.SQLException;
import java.util.List;
import java.util.Set;
import org.jfzr.data.Database;
import org.jfzr.feature.FeatureDb;
import org.jfzr.protocol.SdbSectorReader;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

public final class QuestRuntimeDao {
  static final Logger log = LoggerFactory.getLogger(QuestRuntimeDao.class);

  final Database db;

  final QuestAvailabilityIndex.AvailabilityIndex availability;

  public QuestRuntimeDao(Database db) {
    this(db, false);
  }

  /** Only the long-lived stage service opts into the startup immutable rule snapshot. */
  public QuestRuntimeDao(Database db, boolean prewarm) {
    this.db = db;
    this.availability =
        prewarm && Boolean.parseBoolean(System.getProperty("jfzr.phase4.questIndex", "true"))
        ? QuestAvailabilityIndex.AvailabilityIndex.load(db)
        : null;
  }

  public boolean hasStageIndex() {
    return this.availability != null;
  }

  /** Missing optional bounds mean unrestricted; malformed bounds never grant a quest. */
  static double[] questLevelBounds(String text) {
    if (text == null || text.isBlank()) {
      return null;
    }

    double[] bounds = SdbSectorReader.parseVec(text);
    if (bounds == null || bounds.length != 2 || bounds[0] > bounds[1]) {
      return new double[0];
    }

    return bounds;
  }

  public int registerAvailable(long registerAvailableId, List<String> entries) {
    return QuestAvailabilityRegistrar.registerAvailable(this, registerAvailableId, entries);
  }

  public int registerStageAvailable(long owner, List<String> ids, boolean everywhere) {
    return QuestAvailabilityIndex.registerStageAvailable(this, owner, ids, everywhere);
  }

  static final Set<String> KNOWN_ACCEPT_FIELDS = Set.of("Classes", "Level", "Items",
      "AcceptingItems", "Licenses", "PrecedingQuests", "PrecedingQuestsTypeOr",
      "InacceptableQuests", "InacceptableWhenCompleted", "RepeatCount");

  public static String acceptingItemEligibilityFailure(
      Connection connection, long characterId, QuestRulesDao.Rule rule) throws Exception {
    if (rule == null) {
      return "UNKNOWN_QUEST";
    }
    String unsupportedField =
        org.jfzr.world.quest.QuestCompletionSupport.unsupportedField(rule);
    if (!unsupportedField.isEmpty()) {
      return "ACCEPT_CONDITION_UNSUPPORTED|" + unsupportedField;
    }
    String cycle = QuestEligibilityRules.cycle(connection, characterId, rule);
    return QuestEligibilityRules.eligibilityFailure(
        connection, characterId, rule, false, cycle);
  }

  public static String questRewardCycle(
      Connection connection, long characterId, QuestRulesDao.Rule rule) throws Exception {
    if (rule == null) {
      return "once";
    }
    return QuestEligibilityRules.cycle(connection, characterId, rule);
  }

  public QuestRuntimeDao.Outcome accept(long acceptId, String acceptKey) {
    return QuestActionCoordinator.accept(this, acceptId, acceptKey);
  }

  public QuestRuntimeDao.Outcome complete(
      long completeId, String completeKey, String inputCompleteKey, boolean enabled) {
    return QuestActionCoordinator.complete(this, completeId, completeKey, inputCompleteKey, enabled);
  }

  public List<String> refresh(long refreshId) {
    return QuestActionCoordinator.refresh(this, refreshId);
  }

  public static Set<String> recordSuccessfulEnhancement(Connection connection, long owner, long item,
      int oldLevel, int newLevel, List<String> grades) throws SQLException {
    return QuestStageObjectives.recordSuccessfulEnhancement(
        connection, owner, item, oldLevel, newLevel, grades);
  }

  public void reconcileStarterTutorial(
      long character, String quest, String run, String stage, int wireDifficulty) {
    QuestStageObjectives.reconcileStarterTutorial(this, character, quest, run, stage, wireDifficulty);
  }

  public void stageEvent(long stageEventId, String stageEventKey, int stageEventIndex,
      boolean enabled, String run, org.jfzr.balance.RunMetrics.QuestEvidence evidence) {
    QuestStageObjectives.stageEvent(
        this, stageEventId, stageEventKey, stageEventIndex, enabled, run, evidence, false);
  }

  public void stageEvent(long stageEventId, String stageEventKey, int stageEventIndex,
      boolean enabled, String run, org.jfzr.balance.RunMetrics.QuestEvidence evidence,
      boolean allSectorsCleared) {
    QuestStageObjectives.stageEvent(
        this, stageEventId, stageEventKey, stageEventIndex, enabled, run, evidence,
        allSectorsCleared);
  }

  public boolean allowsDifficulty(String allowsDifficultyKey, int allowsDifficultyIndex) {
    return QuestStageObjectives.allowsDifficulty(this, allowsDifficultyKey, allowsDifficultyIndex);
  }

  public static boolean allowsDifficulty(Connection inputConnection, String quest, int wire)
      throws Exception {
    return QuestStageObjectives.allowsDifficulty(inputConnection, quest, wire);
  }

  static boolean refresh(Connection inputConnection, long refreshId, QuestRulesDao.Rule inputRule)
      throws Exception {
    return QuestActionCoordinator.refresh(inputConnection, refreshId, inputRule);
  }

  static void appendCollectibles(Connection inputConnection, long owner, String run, String sector,
      String stage, String difficulty, String npc, String rank, List<MonsterLootDao.Item> drops,
      java.util.random.RandomGenerator rng) throws Exception {
    QuestCollectionProgress.appendCollectibles(
        inputConnection, owner, run, sector, stage, difficulty, npc, rank, drops, rng);
  }

  static Set<String> refreshInventoryItem(Connection inputConnection, long owner, String id)
      throws Exception {
    return QuestCollectionProgress.refreshInventoryItem(inputConnection, owner, id);
  }

  public boolean giveUp(long giveUpId, String giveUpKey) {
    return this.giveUpWithOutcome(giveUpId, giveUpKey).changed();
  }

  public GiveUpOutcome giveUpWithOutcome(long giveUpId, String giveUpKey) {
    return QuestProgressStore.giveUpWithOutcome(this, giveUpId, giveUpKey);
  }

  public static record GiveUpOutcome(boolean changed, List<RewardInventory.Removed> removed) {}

  static boolean meaningful(QuestRulesDao.Value inputValue) {
    return org.jfzr.world.quest.QuestCompletionSupport.meaningful(inputValue);
  }

  public static record Outcome(String code, boolean changed, List<FeatureDb.InventoryChange> items,
      List<RewardInventory.Removed> removed, CharacterProgressionDao.Change progression, long oldGold,
      long gold, CharacterPromotionDao.Change promotion, boolean freshCompletionReceipt) {
    public Outcome(String code, boolean changed, List<FeatureDb.InventoryChange> items,
        List<RewardInventory.Removed> removed, CharacterProgressionDao.Change progression,
        long oldGold, long gold, CharacterPromotionDao.Change promotion) {
      this(code, changed, items, removed, progression, oldGold, gold, promotion, false);
    }

    public boolean ok() {
      return this.code.equals("OK");
    }

    static QuestRuntimeDao.Outcome fail(String failKey) {
      return new QuestRuntimeDao.Outcome(failKey, false, List.of(), List.of(), null, 0L, 0L, null);
    }
  }

  static record Role(int level, String classCode, String categories, long gold) {}

  record QuestGrant(CharacterProgressionDao.Change change, CharacterPromotionDao.Change currentChange,
      long currentGold) {}

  record QuestCredit(CharacterProgressionDao.Change change, long currentGold) {}

  record
      QuestDropContext(long owner, String run, String sector, String stage, String npc, String rank) {
  }

  record QuestPreparation(QuestRuntimeDao.Outcome failure, String selection) {}
}
