// 【模块职责】消费实际副本和强化事件来更新原有任务计数器。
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
import java.util.Map;
import java.util.Set;

final class QuestStageObjectives {
  static Set<String> recordSuccessfulEnhancement(Connection connection, long owner, long item,
      int oldLevel, int newLevel, List<String> grades) throws SQLException {
    try {
      return QuestEnhancementObjective.record(connection, owner, item, oldLevel, newLevel, grades);
    } catch (Exception failure) {
      throw new SQLException("Refresh verified enhancement objective", failure);
    }
  }

  static void initializeChainCounters(
      Connection connection, long owner, QuestRulesDao.Rule rule) throws Exception {
    for (var stage : rule.complete().child("StageConditions").children()) {
      if (!stage.child("value").child("Chains").children().isEmpty()) {
        counter(connection, owner, rule.id(), "CHAINS", stage.value("key"), 1);
      }
    }
  }

  static void counter(
      Connection inputConnection,
      long counterId,
      String counterKey,
      String inputCounterKey,
      String localCounterKey,
      int counterIndex)
      throws Exception {
    try (PreparedStatement insertCharacterQuestCounter =
        inputConnection.prepareStatement(
            "INSERT OR IGNORE INTO character_quest_counter VALUES(?,?,?,?,?,?)")) {
      insertCharacterQuestCounter.setLong(1, counterId);
      insertCharacterQuestCounter.setString(2, counterKey);
      insertCharacterQuestCounter.setString(3, inputCounterKey);
      insertCharacterQuestCounter.setString(4, localCounterKey);
      insertCharacterQuestCounter.setInt(5, counterIndex);
      insertCharacterQuestCounter.setInt(6, counterIndex);
      insertCharacterQuestCounter.executeUpdate();
    }
  }

  /**
   * The starter quest is granted after the native level requirement. Its first objective can be an
   * enemy already defeated in the SAME tutorial. Import only recorded, server-granted, eligible
   * kills in that exact run; never grant a free kill from a client clear or from somebody else's
   * run.
   */
  static void reconcileStarterTutorial(QuestRuntimeDao owner,
      long character, String quest, String run, String stage, int wireDifficulty) {
    if (run == null || stage == null || run.isBlank() || stage.isBlank()) {
      return;
    }

    try (var currentConnection = owner.db.open();
        var tx = currentConnection.createStatement()) {
      tx.execute("BEGIN IMMEDIATE");
      try {
        var rule = QuestRulesDao.find(currentConnection, quest);
        if (rule == null || !difficulty(currentConnection, rule, wireDifficulty)) {
          tx.execute("COMMIT");
          return;
        }
        try (var updateCharacterQuestObjective =
            currentConnection.prepareStatement(
                "UPDATE character_quest_objective AS o SET"
                    + " remaining_count=MIN(remaining_count,MAX(0,required_count-(SELECT COUNT(*)"
                    + " FROM monster_exp_death d WHERE d.character_id=o.character_id AND d.run_id=?"
                    + " AND d.stage_id=? AND d.npc_id=o.condition_key AND d.reason='GRANTED' AND"
                    + " d.amount>0))) WHERE character_id=? AND quest_id=? AND condition_type='ID'"
                    + " AND instr('|'||approved_stages||'|','|'||?||'|')>0 AND EXISTS(SELECT 1 FROM"
                    + " game_character ch JOIN ClassInfo ci ON CAST(ci.ClassType AS"
                    + " INTEGER)=ch.class_id JOIN character_quest cq ON cq.character_id=ch.id AND"
                    + " cq.quest_id=ci.DefaultQuest WHERE ch.id=o.character_id AND"
                    + " ci.DefaultQuest=o.quest_id AND cq.state IN ('ACCEPTED','COMPLETABLE'))")) {
          updateCharacterQuestObjective.setString(1, run);
          updateCharacterQuestObjective.setString(2, stage);
          updateCharacterQuestObjective.setLong(3, character);
          updateCharacterQuestObjective.setString(4, quest);
          updateCharacterQuestObjective.setString(5, stage);
          updateCharacterQuestObjective.executeUpdate();
        }
        QuestActionCoordinator.refresh(currentConnection, character, rule);
        tx.execute("COMMIT");
      } catch (Exception currentFailure) {
        tx.execute("ROLLBACK");
        throw currentFailure;
      }
    } catch (Exception localFailure) {
      throw new IllegalStateException(
          "Could not reconcile real starter tutorial progress", localFailure);
    }
  }

  static void stageEvent(QuestRuntimeDao owner,
      long stageEventId, String stageEventKey, int stageEventIndex, boolean enabled) {
    stageEvent(owner, stageEventId, stageEventKey, stageEventIndex, enabled, null, null);
  }

  static void stageEvent(QuestRuntimeDao owner,
      long stageEventId,
      String stageEventKey,
      int stageEventIndex,
      boolean enabled,
      String run,
      org.jfzr.balance.RunMetrics.QuestEvidence evidence) {
    try (Connection currentConnection = owner.db.open();
        Statement currentStatement = currentConnection.createStatement(); ) {
      currentStatement.execute("BEGIN IMMEDIATE");

      try {
        ArrayList entries = new ArrayList();

        QuestActionCoordinator.readAcceptedStageQuests(currentConnection, stageEventId, entries);

        for (String currentText : (java.lang.Iterable<String>) (java.lang.Iterable<?>) (entries)) {
          QuestRulesDao.Rule currentRule = QuestRulesDao.find(currentConnection, currentText);
          if (!(currentRule != null
              && difficulty(currentConnection, currentRule, stageEventIndex))) {
            continue;
          }

          if (run != null
              && !run.isBlank()
              && !recordStageEventOnce(
                  currentConnection, currentStatement, stageEventId, run, currentText, enabled)) {
            continue;
          }
          applyVerifiedStageObjectives(owner,
              currentConnection,
              stageEventId,
              currentRule,
              enabled,
              evidence,
              stageEventKey,
              currentText);
        }

        currentStatement.execute("COMMIT");
      } catch (Exception currentFailure) {
        currentStatement.execute("ROLLBACK");
        throw currentFailure;
      }
    } catch (Exception localFailure) {
      throw new IllegalStateException("Record quest stage event failed", localFailure);
    }
  }

  static void applyVerifiedStageObjectives(QuestRuntimeDao owner,
      Connection currentConnection,
      long stageEventId,
      QuestRulesDao.Rule currentRule,
      boolean enabled,
      org.jfzr.balance.RunMetrics.QuestEvidence evidence,
      String stageEventKey,
      String currentText)
      throws Exception {
    QuestAvailabilityRegistrar.initialize(currentConnection, stageEventId, currentRule);
    if (enabled && evidence != null) {
      applyChainObjectives(currentConnection, stageEventId, currentRule, evidence, stageEventKey);
      for (var spec : currentRule.complete().child("StageConditions").children()) {
        if (!spec.value("key").equals(stageEventKey)) {
          continue;
        }

        var requirement = spec.child("value");
        boolean met = true;
        for (var entry : requirement.child("Multikills").pairs().entrySet()) {
          long size = Long.parseLong(entry.getKey()), count = Long.parseLong(entry.getValue());
          met &= size > 0 && count > 0 && evidence.groupsAtLeast(size) >= count;
        }
        for (var currentValue : requirement.child("GotHitBySpecificNpcs").children()) {
          // Only an all-NPC cap is evidenced by these counters (one such MAIN in CN).
          met &=
              currentValue.value("Type").equalsIgnoreCase("NONE")
                  && currentValue.value("Key").isBlank()
                  && evidence.hits() < currentValue.number("GotHitCount", 0);
        }
        if (met) {
          try (var updateCharacterQuestCounter =
              currentConnection.prepareStatement(
                  "UPDATE character_quest_counter SET remaining_count=0 WHERE"
                      + " character_id=? AND quest_id=? AND kind='PERFORMANCE' AND"
                      + " target=?")) {
            updateCharacterQuestCounter.setLong(1, stageEventId);
            updateCharacterQuestCounter.setString(2, currentText);
            updateCharacterQuestCounter.setString(3, stageEventKey);
            updateCharacterQuestCounter.executeUpdate();
          }
        }
      }
    }

    try (PreparedStatement currentUpdateCharacterQuestCounter =
        currentConnection.prepareStatement(
            "UPDATE character_quest_counter SET remaining_count=MAX(0,remaining_count-1)"
                + " WHERE character_id=? AND quest_id=? AND kind=? AND target IN (?,?)")) {
      currentUpdateCharacterQuestCounter.setLong(1, stageEventId);
      currentUpdateCharacterQuestCounter.setString(2, currentText);
      currentUpdateCharacterQuestCounter.setString(3, enabled ? "CLEAR" : "ENTER");
      currentUpdateCharacterQuestCounter.setString(4, stageEventKey);
      currentUpdateCharacterQuestCounter.setString(5, "*");
      currentUpdateCharacterQuestCounter.executeUpdate();
    }

    QuestActionCoordinator.refresh(currentConnection, stageEventId, currentRule);
  }

  static void applyChainObjectives(
      Connection connection, long owner, QuestRulesDao.Rule rule,
      org.jfzr.balance.RunMetrics.QuestEvidence evidence, String stageKey) throws SQLException {
    for (var stage : rule.complete().child("StageConditions").children()) {
      if (!stageKey.equals(stage.value("key"))) {
        continue;
      }
      var chains = stage.child("value").child("Chains").pairs();
      if (!matchesChains(chains, evidence)) {
        continue;
      }
      try (var update = connection.prepareStatement(
          "UPDATE character_quest_counter SET remaining_count=0"
              + " WHERE character_id=? AND quest_id=? AND kind='CHAINS' AND target=?")) {
        update.setLong(1, owner);
        update.setString(2, rule.id());
        update.setString(3, stageKey);
        update.executeUpdate();
      }
    }
  }

  static boolean chainCounterCompleted(
      Connection connection, long owner, String quest, QuestRulesDao.Value stage) throws Exception {
    if (stage.child("value").child("Chains").children().isEmpty()) {
      return true;
    }
    String sql = "SELECT COUNT(*) FROM character_quest_counter"
        + " WHERE character_id=? AND quest_id=? AND kind='CHAINS'"
        + " AND target=? AND required_count=1 AND remaining_count=0";
    return QuestEligibilityRules.number(connection, sql, owner, quest, stage.value("key")) == 1L;
  }

  static boolean matchesChains(
      Map<String, String> chains, org.jfzr.balance.RunMetrics.QuestEvidence evidence) {
    if (chains.isEmpty()) {
      return false;
    }
    for (var entry : chains.entrySet()) {
      long size = Long.parseLong(entry.getKey());
      long count = Long.parseLong(entry.getValue());
      if (size <= 0 || count <= 0 || evidence.chainsAtLeast(size) < count) {
        return false;
      }
    }
    return true;
  }

  static boolean allowsDifficulty(QuestRuntimeDao owner, String allowsDifficultyKey, int allowsDifficultyIndex) {
    try {
      boolean enabled;
      try (Connection currentConnection = owner.db.open()) {
        enabled = allowsDifficulty(currentConnection, allowsDifficultyKey, allowsDifficultyIndex);
      }

      return enabled;
    } catch (Exception currentFailure) {
      throw new IllegalStateException("Read quest minimum difficulty failed", currentFailure);
    }
  }

  static boolean allowsDifficulty(Connection inputConnection, String quest, int wire)
      throws Exception {
    var rule = QuestRulesDao.find(inputConnection, quest);
    return rule != null && difficulty(inputConnection, rule, wire);
  }

  static boolean difficulty(
      Connection inputConnection, QuestRulesDao.Rule inputRule, int difficultyIndex)
      throws Exception {
    String currentValue = inputRule.complete().value("MinimumDifficulty");
    if (currentValue.isBlank()) {
      return true;
    } else {
      boolean enabled;
      try (PreparedStatement findStageDifficultyEnum =
          inputConnection.prepareStatement(
              "SELECT wire_value FROM stage_difficulty_enum WHERE name=?")) {
        findStageDifficultyEnum.setString(1, currentValue);

        try (ResultSet currentRows = findStageDifficultyEnum.executeQuery()) {
          enabled = currentRows.next() && difficultyIndex >= currentRows.getInt(1);
        }
      }

      return enabled;
    }
  }

  static boolean recordStageEventOnce(
      Connection currentConnection,
      Statement currentStatement,
      long stageEventId,
      String run,
      String currentText,
      boolean enabled)
      throws Exception {
    currentStatement.execute(
        "CREATE TABLE IF NOT EXISTS p3_quest_stage_event(character_id INTEGER NOT"
            + " NULL,run_id TEXT NOT NULL,quest_id TEXT NOT NULL,event TEXT NOT"
            + " NULL,PRIMARY KEY(character_id,run_id,quest_id,event))");
    try (var insertP =
        currentConnection.prepareStatement(
            "INSERT OR IGNORE INTO p3_quest_stage_event VALUES(?,?,?,?)")) {
      insertP.setLong(1, stageEventId);
      insertP.setString(2, run);
      insertP.setString(3, currentText);
      insertP.setString(4, enabled ? "CLEAR" : "ENTER");
      return insertP.executeUpdate() != 0;
    }
  }
}
