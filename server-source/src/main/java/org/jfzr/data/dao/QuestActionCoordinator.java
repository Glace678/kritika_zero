// 【模块职责】接取、提交协议动作及构造角色当前任务视图。
// 【上游入口与下游输出】同一原版业务接口读取原有 SQLite 表；不改变表结构、返回码或客户端协议。
// 【线程模型与不变量】沿用每次调用的数据库连接和事务边界，不能越过角色与账号归属。
// 【安全修改指南（供人类与轻量 AI 阅读）】改结算或查询同时检查成功、拒绝和回滚路径，不使用真实存档。
package org.jfzr.data.dao;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.List;
import org.jfzr.world.quest.QuestDeadlockDoctor;
import org.jfzr.world.quest.QuestNpcScope;
import org.jfzr.world.quest.QuestSummonRequirement;

final class QuestActionCoordinator {
  static QuestRuntimeDao.Outcome accept(QuestRuntimeDao owner, long acceptId, String acceptKey) {
    return mutate(owner, acceptId, acceptKey, "", false, true);
  }

  static QuestRuntimeDao.Outcome complete(QuestRuntimeDao owner,
      long completeId, String completeKey, String inputCompleteKey, boolean enabled) {
    return mutate(owner, completeId, completeKey, inputCompleteKey, enabled, false);
  }

  static QuestRuntimeDao.Outcome mutate(QuestRuntimeDao owner,
      long mutateId,
      String mutateKey,
      String inputMutateKey,
      boolean enabled,
      boolean inputEnabled) {
    try (Connection currentConnection = owner.db.open();
        Statement currentStatement = currentConnection.createStatement(); ) {

      currentStatement.execute("PRAGMA busy_timeout=5000");
      currentStatement.execute("BEGIN IMMEDIATE");

      return mutateInTransaction(owner,
          currentConnection,
          currentStatement,
          mutateId,
          mutateKey,
          inputMutateKey,
          enabled,
          inputEnabled);

    } catch (Exception localFailure) {
      throw new IllegalStateException("Quest transaction failed: " + mutateKey, localFailure);
    }
  }

  static void setAccepted(
      Connection inputConnection, long setAcceptedId, QuestRulesDao.Rule inputRule)
      throws Exception {
    try (PreparedStatement insertCharacterQuest =
        inputConnection.prepareStatement(
            "INSERT INTO"
                + " character_quest(character_id,quest_id,state,state_num,accepted_at,source,on_notice,quest_type)"
                + " VALUES(?,?,'ACCEPTED',3,CURRENT_TIMESTAMP,'quest-runtime',0,(SELECT zh FROM"
                + " quest_category_zh WHERE category=?)) ON CONFLICT(character_id,quest_id) DO"
                + " UPDATE SET"
                + (" state='ACCEPTED',state_num=3,accepted_at=CURRENT_TIMESTAMP,completed_a"
                    + "t=NULL,source='quest-runtime'"))) {
      insertCharacterQuest.setLong(1, setAcceptedId);
      insertCharacterQuest.setString(2, inputRule.id());
      insertCharacterQuest.setString(3, inputRule.category());
      insertCharacterQuest.executeUpdate();
    }

    if (!inputRule.category().equals("MAIN")
        && QuestEligibilityRules.number(
                inputConnection,
                "SELECT COUNT(*) FROM character_quest WHERE character_id=? AND on_notice<>0 AND"
                    + " state IN ('ACCEPTED','COMPLETABLE')",
                setAcceptedId)
            < 8L) {
      try (PreparedStatement updateCharacterQuest =
          inputConnection.prepareStatement(
              "UPDATE character_quest SET on_notice=1,notice_order=(SELECT"
                  + " COALESCE(MAX(notice_order),-1)+1 FROM character_quest WHERE character_id=?)"
                  + " WHERE character_id=? AND quest_id=?")) {
        updateCharacterQuest.setLong(1, setAcceptedId);
        updateCharacterQuest.setLong(2, setAcceptedId);
        updateCharacterQuest.setString(3, inputRule.id());
        updateCharacterQuest.executeUpdate();
      }
    }
  }

  static List<String> refresh(QuestRuntimeDao owner, long refreshId) {
    try (Connection currentConnection = owner.db.open();
        Statement currentStatement = currentConnection.createStatement(); ) {
      ArrayList entries;

      currentStatement.execute("BEGIN IMMEDIATE");
      ArrayList currentEntries = new ArrayList();

      try {
        ArrayList localEntries = readTrackedQuestIds(owner, currentConnection, refreshId);

        for (String currentText :
            (java.lang.Iterable<String>) (java.lang.Iterable<?>) (localEntries)) {
          QuestRulesDao.Rule currentRule = QuestRulesDao.find(currentConnection, currentText);
          if (!(currentRule != null)) {
            continue;
          }

          int repaired =
              QuestDeadlockDoctor.repairVerifiedObjectiveType(currentConnection, refreshId, currentRule);
          QuestAvailabilityRegistrar.initialize(currentConnection, refreshId, currentRule);
          boolean changed = refresh(currentConnection, refreshId, currentRule);
          if (changed || repaired > 0) {
            currentEntries.add(currentText);
          }
        }

        currentStatement.execute("COMMIT");
        entries = currentEntries;
      } catch (Exception currentFailure) {
        currentStatement.execute("ROLLBACK");
        throw currentFailure;
      }

      return entries;
    } catch (Exception localFailure) {
      throw new IllegalStateException("Refresh quest conditions failed", localFailure);
    }
  }

  static ArrayList readTrackedQuestIds(QuestRuntimeDao owner, Connection currentConnection, long refreshId)
      throws Exception {
    ArrayList localEntries = new ArrayList();

    try (PreparedStatement findCharacterQuest =
        currentConnection.prepareStatement(
            "SELECT quest_id FROM character_quest WHERE character_id=? AND state IN"
                + " ('ACCEPTED','COMPLETABLE')")) {
      findCharacterQuest.setLong(1, refreshId);

      try (ResultSet currentRows = findCharacterQuest.executeQuery()) {
        while (currentRows.next()) {
          localEntries.add(currentRows.getString(1));
        }
      }
    }
    return localEntries;
  }

  static boolean refresh(Connection inputConnection, long refreshId, QuestRulesDao.Rule inputRule)
      throws Exception {
    if (QuestSummonRequirement.unresolved(inputRule)
        || !QuestNpcScope.problem(inputConnection, refreshId, inputRule).isEmpty()) {
      return false;
    }
    boolean currentReady = QuestCollectionProgress.ready(inputConnection, refreshId, inputRule);

    boolean enabled;
    try (PreparedStatement updateCharacterQuest =
        inputConnection.prepareStatement(
            "UPDATE character_quest SET state=?,state_num=?,updated_at=CURRENT_TIMESTAMP WHERE"
                + " character_id=? AND quest_id=? AND state IN ('ACCEPTED','COMPLETABLE') AND"
                + " state<>?")) {
      String currentText = currentReady ? "COMPLETABLE" : "ACCEPTED";
      updateCharacterQuest.setString(1, currentText);
      updateCharacterQuest.setInt(2, currentReady ? 1 : 3);
      updateCharacterQuest.setLong(3, refreshId);
      updateCharacterQuest.setString(4, inputRule.id());
      updateCharacterQuest.setString(5, currentText);
      enabled = updateCharacterQuest.executeUpdate() > 0;
    }

    return enabled;
  }

  static QuestRuntimeDao.QuestPreparation prepareCurrentQuestAction(
      Connection currentConnection,
      Statement currentStatement,
      long mutateId,
      QuestRulesDao.Rule currentRule,
      QuestRuntimeDao.Role currentRole,
      String currentState,
      String currentText,
      boolean enabled,
      boolean inputEnabled,
      String inputMutateKey)
      throws Exception {
    String obstacle = QuestSummonRequirement.unresolved(currentRule)
        ? QuestSummonRequirement.FIELD : QuestNpcScope.problem(currentConnection, mutateId, currentRule);
    if (!obstacle.isEmpty()) {
      currentStatement.execute("ROLLBACK");
      String refusal = inputEnabled ? "ACCEPT_CONDITION_UNSUPPORTED|" + obstacle : "NOT_COMPLETABLE";
      return new QuestRuntimeDao.QuestPreparation(QuestRuntimeDao.Outcome.fail(refusal), inputMutateKey);
    }

    QuestRuntimeDao.Outcome preparationFailure;
    if (inputEnabled) {
      preparationFailure =
          QuestAcceptanceRules.prepareQuestAcceptance(
              currentConnection,
              currentStatement,
              mutateId,
              currentRule,
              currentRole,
              currentState);
    } else if (enabled) {
      preparationFailure =
          QuestAcceptanceRules.prepareBatchCompletion(
              currentConnection,
              currentStatement,
              mutateId,
              currentRule,
              currentRole,
              currentState);
      if (preparationFailure == null && (inputMutateKey == null || inputMutateKey.isBlank())) {
        inputMutateKey =
            QuestRewardGrantor.selectReward(currentConnection, currentRule.reward(currentText), currentRole);
      }
    } else {
      preparationFailure =
          QuestAcceptanceRules.prepareNormalCompletion(
              currentConnection, currentStatement, mutateId, currentRule, currentState);
    }
    return new QuestRuntimeDao.QuestPreparation(preparationFailure, inputMutateKey);
  }

  static int resetAbandonedQuest(
      Connection currentConnection, long giveUpId, String giveUpKey) throws SQLException {
    try (PreparedStatement updateCharacterQuest =
        currentConnection.prepareStatement(
            "UPDATE character_quest SET"
                + (" state='AVAILABLE',state_num=NULL,on_notice=0,notice_order=NULL,updated"
                    + "_at=CURRENT_TIMESTAMP")
                + " WHERE character_id=? AND quest_id=? AND state IN"
                + " ('ACCEPTED','COMPLETABLE')")) {
      updateCharacterQuest.setLong(1, giveUpId);
      updateCharacterQuest.setString(2, giveUpKey);
      return updateCharacterQuest.executeUpdate();
    }
  }

  static void readAcceptedStageQuests(
      Connection currentConnection, long stageEventId, ArrayList entries) throws SQLException {
    try (PreparedStatement findCharacterQuest =
        currentConnection.prepareStatement(
            "SELECT quest_id FROM character_quest WHERE character_id=? AND state='ACCEPTED'")) {
      findCharacterQuest.setLong(1, stageEventId);

      try (ResultSet currentRows = findCharacterQuest.executeQuery()) {
        while (currentRows.next()) {
          entries.add(currentRows.getString(1));
        }
      }
    }
  }

  static QuestRuntimeDao.Outcome mutateInTransaction(QuestRuntimeDao owner,
      Connection currentConnection,
      Statement currentStatement,
      long mutateId,
      String mutateKey,
      String inputMutateKey,
      boolean enabled,
      boolean inputEnabled)
      throws Exception {
    try {
      QuestRulesDao.Rule currentRule = QuestRulesDao.find(currentConnection, mutateKey);
      if (currentRule == null) {
        currentStatement.execute("ROLLBACK");
        return QuestRuntimeDao.Outcome.fail("UNKNOWN_QUEST");
      }

      String currentState = QuestProgressStore.readState(currentConnection, mutateId, mutateKey, "");
      QuestRuntimeDao.Role currentRole = QuestEligibilityRules.role(currentConnection, mutateId);
      String currentText = inputEnabled ? "ACCEPT" : "COMPLETE";
      String currentCycle = QuestEligibilityRules.cycle(currentConnection, mutateId, currentRule);
      QuestRuntimeDao.QuestPreparation preparation =
          prepareCurrentQuestAction(
              currentConnection,
              currentStatement,
              mutateId,
              currentRule,
              currentRole,
              currentState,
              currentText,
              enabled,
              inputEnabled,
              inputMutateKey);
      QuestRuntimeDao.Outcome preparationFailure = preparation.failure();
      inputMutateKey = preparation.selection();
      if (preparationFailure != null) {
        return preparationFailure;
      }

      return QuestRewardCommit.commitSelectedQuestReward(owner,
          currentConnection,
          currentStatement,
          mutateId,
          mutateKey,
          inputMutateKey,
          enabled,
          inputEnabled,
          currentRule,
          currentRole,
          currentText,
          currentCycle);
    } catch (RewardInventory.Full full) {
      currentStatement.execute("ROLLBACK");
      return QuestRuntimeDao.Outcome.fail("INVENTORY_FULL");
    } catch (Exception currentFailure) {
      currentStatement.execute("ROLLBACK");
      throw currentFailure;
    }
  }
}
