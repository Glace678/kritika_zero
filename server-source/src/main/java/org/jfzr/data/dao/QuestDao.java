// 【模块职责】保留任务记录、任务定义与原有公共调用入口。
// 【上游入口与下游输出】同一原版业务接口读取原有 SQLite 表；不改变表结构、返回码或客户端协议。
// 【线程模型与不变量】沿用每次调用的数据库连接和事务边界，不能越过角色与账号归属。
// 【安全修改指南（供人类与轻量 AI 阅读）】改结算或查询同时检查成功、拒绝和回滚路径，不使用真实存档。
package org.jfzr.data.dao;

import org.jfzr.feature.WriteTxn;
import java.sql.SQLException;
import java.sql.Statement;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import org.jfzr.data.Database;
import org.jfzr.world.quest.QuestSummonRequirement;

public final class QuestDao {
  public static final String AVAILABLE = "AVAILABLE";

  public static final String ACCEPTED = "ACCEPTED";

  public static final String COMPLETABLE = "COMPLETABLE";

  public static final String COMPLETED = "COMPLETED";

  public static final String GIVEN_UP = "GIVEN_UP";

  final Database db;

  final Map<QuestObjectiveStore.PopLocation, String> popNpcCache = new ConcurrentHashMap<>();

  public QuestDao(Database inputDb) {
    this.db = inputDb;
    this.ensureSchema();
  }

  public List<String> acceptQuestsOfNpc(String acceptQuestsOfNpcKey) {
    return QuestDefinitionStore.acceptQuestsOfNpc(this, acceptQuestsOfNpcKey);
  }

  public List<String> questsOfStage(String questsOfStageKey) {
    return QuestDefinitionStore.questsOfStage(this, questsOfStageKey);
  }

  public QuestDao.Def definition(String definitionKey) {
    return QuestDefinitionStore.definition(this, definitionKey);
  }

  public String stateOf(long stateOfId, String stateOfKey) {
    return QuestProgressStore.stateOf(this, stateOfId, stateOfKey);
  }

  public void upsert(
      long upsertId, String upsertKey, String inputUpsertKey, Integer number, String localUpsertKey) {
    QuestProgressStore.upsert(this, upsertId, upsertKey, inputUpsertKey, number, localUpsertKey);
  }

  public String firstMainQuestId(String firstMainQuestIdKey) {
    return QuestDefinitionStore.firstMainQuestId(this, firstMainQuestIdKey);
  }

  public String managedMainQuestId(long managedMainQuestIdId) {
    return QuestDefinitionStore.managedMainQuestId(this, managedMainQuestIdId);
  }

  public List<String> allQuestIds() {
    return QuestDefinitionStore.allQuestIds(this);
  }

  public List<String> questsPrecedingOf(String questsPrecedingOfKey) {
    return QuestDefinitionStore.questsPrecedingOf(this, questsPrecedingOfKey);
  }

  public int registerAvailable(
      long registerAvailableId, int registerAvailableIndex, List<String> entries) {
    return QuestProgressStore.registerAvailable(
        this, registerAvailableId, registerAvailableIndex, entries);
  }

  public boolean markAvailableIfAbsent(long markAvailableIfAbsentId, String markAvailableIfAbsentKey,
      int markAvailableIfAbsentIndex, String inputMarkAvailableIfAbsentKey) {
    return QuestProgressStore.markAvailableIfAbsent(this, markAvailableIfAbsentId,
        markAvailableIfAbsentKey, markAvailableIfAbsentIndex, inputMarkAvailableIfAbsentKey);
  }

  public boolean giveUp(long giveUpId, String giveUpKey) {
    return QuestProgressStore.giveUp(this, giveUpId, giveUpKey);
  }

  public void archiveCompleted(long archiveCompletedId, String archiveCompletedKey,
      String inputArchiveCompletedKey, String localArchiveCompletedKey) {
    QuestProgressStore.archiveCompleted(this, archiveCompletedId, archiveCompletedKey,
        inputArchiveCompletedKey, localArchiveCompletedKey);
  }

  public List<String> completedHistory(long completedHistoryId) {
    return QuestProgressStore.completedHistory(this, completedHistoryId);
  }

  public List<String> noticeList(long noticeListId) {
    return QuestProgressStore.noticeList(this, noticeListId);
  }

  public void setNotice(long setNoticeId, String setNoticeKey, boolean enabled, Integer number) {
    QuestProgressStore.setNotice(this, setNoticeId, setNoticeKey, enabled, number);
  }

  public String stateOrNull(long stateOrNullId, String stateOrNullKey) {
    return QuestProgressStore.stateOf(this, stateOrNullId, stateOrNullKey);
  }

  public QuestDao.AcceptCondition acceptCondition(String acceptConditionKey) {
    return QuestDefinitionStore.acceptCondition(this, acceptConditionKey);
  }

  public List<QuestDao.State> statesOf(long statesOfId) {
    return QuestProgressStore.statesOf(this, statesOfId);
  }

  public List<String> acceptedQuests(long acceptedQuestsId) {
    return QuestProgressStore.acceptedQuests(this, acceptedQuestsId);
  }

  public QuestDao.Segment frameSegment(String frameSegmentKey, String inputFrameSegmentKey) {
    return QuestDefinitionStore.frameSegment(this, frameSegmentKey, inputFrameSegmentKey);
  }

  public String questOfferedByAny(List<String> entries) {
    return QuestDefinitionStore.questOfferedByAny(this, entries);
  }

  private void ensureSchema() {
    try (var connection = db.open(); var currentStatement = connection.createStatement()) {
      var fields = questColumns(currentStatement);
      if (fields.contains("on_notice") && fields.contains("notice_order")) {
        return;
      }

      try (WriteTxn tx = new WriteTxn(connection)) {
        fields = questColumns(currentStatement); // recheck after acquiring the write lock
        if (!fields.contains("on_notice")) {
          currentStatement.executeUpdate(
              "ALTER TABLE character_quest ADD COLUMN on_notice INTEGER NOT NULL DEFAULT 0");
        }

        if (!fields.contains("notice_order")) {
          currentStatement.executeUpdate(
              "ALTER TABLE character_quest ADD COLUMN notice_order INTEGER");
        }

        tx.commit();
      }
    } catch (Exception failure) {
      throw new IllegalStateException("Quest schema migration failed", failure);
    }
  }

  private static java.util.Set<String> questColumns(Statement inputStatement)
      throws java.sql.SQLException {
    java.util.Set<String> fields = new java.util.HashSet<>();
    try (var rows = inputStatement.executeQuery("PRAGMA table_info(character_quest)")) {
      while (rows.next()) {
        fields.add(rows.getString("name"));
      }
    }
    return fields;
  }

  public String npcForPopInfo(
      String npcForPopInfoKey, String inputNpcForPopInfoKey, int npcForPopInfoIndex) {
    return QuestObjectiveStore.npcForPopInfo(
        this, npcForPopInfoKey, inputNpcForPopInfoKey, npcForPopInfoIndex);
  }

  public List<QuestDao.Objective> killConditions(QuestDao.Def def) {
    return QuestObjectiveStore.killConditions(this, def);
  }

  public boolean accept(long acceptId, QuestDao.Def def) {
    return QuestObjectiveStore.accept(this, acceptId, def);
  }

  public void initializeObjectives(long initializeObjectivesId, String initializeObjectivesKey) {
    QuestObjectiveStore.initializeObjectives(this, initializeObjectivesId, initializeObjectivesKey);
  }

  public QuestDao.Snapshot snapshot(long snapshotId) {
    return QuestHistorySnapshot.snapshot(this, snapshotId);
  }

  public void replaceNoticeList(long replaceNoticeListId, List<String> entries) {
    QuestHistorySnapshot.replaceNoticeList(this, replaceNoticeListId, entries);
  }

  public boolean recordKill(
      long recordKillId, String recordKillKey, String inputRecordKillKey, String localRecordKillKey) {
    return QuestObjectiveStore.recordKill(
        this, recordKillId, recordKillKey, inputRecordKillKey, localRecordKillKey);
  }

  public List<String> recordSummonKill(long characterId, String stageId) {
    return QuestObjectiveStore.recordSummonKill(this, characterId, stageId, -1);
  }

  public List<String> recordSummonKill(long characterId, String stageId, int wireDifficulty) {
    return QuestObjectiveStore.recordSummonKill(this, characterId, stageId, wireDifficulty);
  }

  public Set<String> recordDeathBatch(
      long character, List<String> quests, String stage, List<String> deaths) {
    return recordDeathBatch(character, quests, stage, deaths, List.of(), -1);
  }

  public Set<String> recordDeathBatch(long character, List<String> quests, String stage,
      List<String> deaths, List<String> summons, int difficulty) {
    return QuestDeathBatch.record(this, character, quests, stage, deaths, summons, difficulty);
  }

  public boolean submit(long submitId, String submitKey) {
    return QuestRewardGrantor.submit(this, submitId, submitKey);
  }

  public static record AcceptCondition(Integer minLevel, Integer maxLevel, String preceding) {}

  public static record Active(String questId, String state, List<QuestDao.Objective> objectives,
      List<QuestDao.StageObjective> stages) {
    public Active(String text, String inputText, List<QuestDao.Objective> objectiveList) {
      this(text, inputText, objectiveList, List.of());
    }
  }

  public static record Completed(String questId, Instant completedAt) {}

  public static record Def(String questId, String acceptNpc, String completeNpc, String stageIds,
      long rowId, String category, String minimumDifficulty, String classes) {}

  public static record Objective(String type, String key, int required, int remaining,
      String approvedStages, QuestSummonRequirement summon) {
    public Objective(String type, String key, int required, int remaining, String approvedStages) {
      this(type, key, required, remaining, approvedStages, null);
    }

    Objective(QuestSummonRequirement target) {
      this(null, null, target.count(), target.count(), target.approvedStage(), target);
    }
  }

  public static record Segment(int lo, int hi) {}

  public static record Snapshot(List<QuestDao.Active> active, List<String> notices,
      List<QuestDao.Completed> completed, String mainQuestId) {
    public List<QuestDao.State> states() {
      return this.active.stream()
          .map(inputActive -> new QuestDao.State(inputActive.questId(), inputActive.state()))
          .toList();
    }
  }

  public static record StageObjective(String stage, int clear, int enter) {}

  public static record State(String questId, String state) {}
}
