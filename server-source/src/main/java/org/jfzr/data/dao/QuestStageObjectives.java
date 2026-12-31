// 【模块职责】消费实际副本和强化事件来更新原有任务计数器。
// 【上游入口与下游输出】同一原版业务接口读取原有 SQLite 表；不改变表结构、返回码或客户端协议。
// 【线程模型与不变量】沿用每次调用的数据库连接和事务边界，不能越过角色与账号归属。
// 【安全修改指南（供人类与轻量 AI 阅读）】改结算或查询同时检查成功、拒绝和回滚路径，不使用真实存档。
package org.jfzr.data.dao;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.jfzr.feature.WriteTxn;
import org.jfzr.world.quest.QuestSummonRequirement;

final class QuestStageObjectives {
  static final String CLEAR_ALL_SECTOR = "CLEAR_ALL_SECTOR";
  static final String SUMMON = "SUMMON";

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

  static void counter(Connection connection, long character, String quest, String kind,
      String target, int required) throws SQLException {
    String sql = "INSERT INTO character_quest_counter VALUES(?,?,?,?,?,?)"
        + " ON CONFLICT(character_id,quest_id,kind,target) DO NOTHING";
    try (var insert = connection.prepareStatement(sql)) {
      bindCounter(insert, character, quest, kind, target);
      insert.setInt(5, required);
      insert.setInt(6, required);
      if (insert.executeUpdate() == 1) {
        return;
      }
    }
    if (hasCounter(connection, character, quest, kind, target)) {
      return;
    }
    throw new SQLException("Quest objective counter was not persisted: " + quest + "/" + kind);
  }

  static boolean hasCounter(Connection connection, long character, String quest, String kind,
      String target) throws SQLException {
    try (var query = connection.prepareStatement(
        "SELECT 1 FROM character_quest_counter WHERE character_id=? AND quest_id=? AND kind=? AND target=?")) {
      bindCounter(query, character, quest, kind, target);
      try (var rows = query.executeQuery()) {
        return rows.next();
      }
    }
  }

  private static void bindCounter(PreparedStatement statement, long character, String quest,
      String kind, String target) throws SQLException {
    statement.setLong(1, character);
    statement.setString(2, quest);
    statement.setString(3, kind);
    statement.setString(4, target);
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

    try (var connection = owner.db.open(); var tx = new WriteTxn(connection)) {
      var rule = QuestRulesDao.find(connection, quest);
      if (rule != null && difficulty(connection, rule, wireDifficulty)) {
        reconcileStarterCounts(connection, character, quest, run, stage);
        QuestActionCoordinator.refresh(connection, character, rule);
      }
      tx.commit();
    } catch (Exception failure) {
      throw new IllegalStateException("Could not reconcile real starter tutorial progress", failure);
    }
  }

  private static void reconcileStarterCounts(Connection connection, long character,
      String quest, String run, String stage) throws SQLException {
    String sql =
        "UPDATE character_quest_objective AS o SET"
            + " remaining_count=MIN(remaining_count,MAX(0,required_count-(SELECT COUNT(*)"
            + " FROM monster_exp_death d WHERE d.character_id=o.character_id AND d.run_id=?"
            + " AND d.stage_id=? AND d.npc_id=o.condition_key AND d.reason='GRANTED' AND"
            + " d.amount>0))) WHERE character_id=? AND quest_id=? AND condition_type='ID'"
            + " AND instr('|'||approved_stages||'|','|'||?||'|')>0 AND EXISTS(SELECT 1 FROM"
            + " game_character ch JOIN ClassInfo ci ON CAST(ci.ClassType AS"
            + " INTEGER)=ch.class_id JOIN character_quest cq ON cq.character_id=ch.id AND"
            + " cq.quest_id=ci.DefaultQuest WHERE ch.id=o.character_id AND"
            + " ci.DefaultQuest=o.quest_id AND cq.state IN ('ACCEPTED','COMPLETABLE'))";
    try (var update = connection.prepareStatement(sql)) {
      update.setString(1, run);
      update.setString(2, stage);
      update.setLong(3, character);
      update.setString(4, quest);
      update.setString(5, stage);
      update.executeUpdate();
    }
  }

  static void stageEvent(QuestRuntimeDao owner,
      long character, String stage, int wireDifficulty, boolean cleared, String run,
      org.jfzr.balance.RunMetrics.QuestEvidence evidence) {
    stageEvent(owner, character, stage, wireDifficulty, cleared, run, evidence, false);
  }

  static void stageEvent(QuestRuntimeDao owner,
      long character, String stage, int wireDifficulty, boolean cleared, String run,
      org.jfzr.balance.RunMetrics.QuestEvidence evidence, boolean allSectorsCleared) {
    if (run == null || run.isBlank()) {
      QuestRuntimeDao.log.warn(
          "Ignored quest stage event with blank runId: character={} stage={} cleared={}",
          character, stage, cleared);
      return;
    }
    String normalizedRun = run.trim();
    try (var connection = owner.db.open(); var tx = new WriteTxn(connection)) {
      var quests = new ArrayList<String>();
      QuestActionCoordinator.readAcceptedStageQuests(connection, character, quests);
      for (String quest : quests) {
        var rule = QuestRulesDao.find(connection, quest);
        if (rule == null || !difficulty(connection, rule, wireDifficulty)) {
          continue;
        }
        String baseEvent = cleared ? "CLEAR" : "ENTER";
        boolean baseRecorded =
            recordStageEventOnce(connection, character, normalizedRun, quest, baseEvent);
        boolean clearAllRecorded = cleared && allSectorsCleared
            && recordStageEventOnce(connection, character, normalizedRun, quest, CLEAR_ALL_SECTOR);
        if (!baseRecorded && !clearAllRecorded) {
          continue;
        }
        applyVerifiedStageObjectives(connection, character, rule, cleared,
            baseRecorded, clearAllRecorded, evidence, stage, quest);
      }
      tx.commit();
    } catch (Exception failure) {
      throw new IllegalStateException("Record quest stage event failed", failure);
    }
  }

  private static void applyVerifiedStageObjectives(Connection currentConnection,
      long stageEventId,
      QuestRulesDao.Rule currentRule,
      boolean enabled,
      boolean baseRecorded,
      boolean clearAllRecorded,
      org.jfzr.balance.RunMetrics.QuestEvidence evidence,
      String stageEventKey,
      String currentText)
      throws Exception {
    QuestAvailabilityRegistrar.initialize(currentConnection, stageEventId, currentRule);
    if (baseRecorded) {
      if (enabled && evidence != null) {
        applyChainObjectives(currentConnection, stageEventId, currentRule, evidence, stageEventKey);
        applyPerformanceObjectives(currentConnection, stageEventId, currentRule,
            evidence, stageEventKey, currentText);
      }
      decrementCounter(
          currentConnection, stageEventId, currentText, enabled ? "CLEAR" : "ENTER", stageEventKey);
    }
    if (clearAllRecorded) {
      decrementCounter(
          currentConnection, stageEventId, currentText, CLEAR_ALL_SECTOR, stageEventKey);
    }

    QuestActionCoordinator.refresh(currentConnection, stageEventId, currentRule);
  }

  private static void decrementCounter(Connection connection, long character, String quest,
      String kind, String stage) throws SQLException {
    try (PreparedStatement update =
        connection.prepareStatement(
            "UPDATE character_quest_counter SET remaining_count=MAX(0,remaining_count-1)"
                + " WHERE character_id=? AND quest_id=? AND kind=? AND target IN (?,?)")) {
      update.setLong(1, character);
      update.setString(2, quest);
      update.setString(3, kind);
      update.setString(4, stage);
      update.setString(5, "*");
      update.executeUpdate();
    }
  }

  private static void applyPerformanceObjectives(Connection connection, long character,
      QuestRulesDao.Rule rule, org.jfzr.balance.RunMetrics.QuestEvidence evidence, String stage, String quest)
      throws SQLException {
    for (var spec : rule.complete().child("StageConditions").children()) {
      if (!spec.value("key").equals(stage) || !matchesPerformance(spec.child("value"), evidence)) {
        continue;
      }
      try (var update = connection.prepareStatement(
            "UPDATE character_quest_counter SET remaining_count=0 WHERE"
                + " character_id=? AND quest_id=? AND kind='PERFORMANCE' AND target=?")) {
        update.setLong(1, character);
        update.setString(2, quest);
        update.setString(3, stage);
        update.executeUpdate();
      }
    }
  }

  private static boolean matchesPerformance(QuestRulesDao.Value requirement,
      org.jfzr.balance.RunMetrics.QuestEvidence evidence) {
    boolean met = true;
    for (var entry : requirement.child("Multikills").pairs().entrySet()) {
      long size = Long.parseLong(entry.getKey()), count = Long.parseLong(entry.getValue());
      met &= size > 0 && count > 0 && evidence.groupsAtLeast(size) >= count;
    }
    for (var condition : requirement.child("GotHitBySpecificNpcs").children()) {
      // Only the all-NPC cap can be proven by these counters.
      met &= condition.value("Type").equalsIgnoreCase("NONE")
          && condition.value("Key").isBlank()
          && evidence.hits() < condition.number("GotHitCount", 0);
    }
    return met;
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

  static boolean summonCounterCompleted(
      Connection connection, long owner, String quest, QuestSummonRequirement target)
      throws Exception {
    String sql = "SELECT COUNT(*) FROM character_quest_counter"
        + " WHERE character_id=? AND quest_id=? AND kind='SUMMON'"
        + " AND target=? AND required_count=? AND remaining_count=0";
    return QuestEligibilityRules.number(
            connection, sql, owner, quest, target.approvedStage(), (long) target.count())
        == 1L;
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
    try (Connection currentConnection = owner.db.open()) {
      return allowsDifficulty(currentConnection, allowsDifficultyKey, allowsDifficultyIndex);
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
    }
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

  private static boolean recordStageEventOnce(Connection connection, long character,
      String run, String quest, String event) throws SQLException {
    try (var schema = connection.createStatement()) {
      schema.execute("CREATE TABLE IF NOT EXISTS p3_quest_stage_event(character_id INTEGER NOT"
          + " NULL,run_id TEXT NOT NULL,quest_id TEXT NOT NULL,event TEXT NOT"
          + " NULL,PRIMARY KEY(character_id,run_id,quest_id,event))");
    }
    if (stageEventExists(connection, character, run, quest, event)) {
      return false;
    }
    try (var insert = connection.prepareStatement("INSERT INTO p3_quest_stage_event VALUES(?,?,?,?)")) {
      bindStageEvent(insert, character, run, quest, event);
      if (insert.executeUpdate() != 1) {
        throw new SQLException("Quest stage receipt was not persisted");
      }
      return true;
    }
  }

  private static boolean stageEventExists(Connection connection, long character,
      String run, String quest, String event) throws SQLException {
    try (var query = connection.prepareStatement(
        "SELECT 1 FROM p3_quest_stage_event WHERE character_id=? AND run_id=? AND quest_id=? AND event=?")) {
      bindStageEvent(query, character, run, quest, event);
      try (var rows = query.executeQuery()) {
        return rows.next();
      }
    }
  }

  private static void bindStageEvent(PreparedStatement statement, long character,
      String run, String quest, String event) throws SQLException {
    statement.setLong(1, character);
    statement.setString(2, run);
    statement.setString(3, quest);
    statement.setString(4, event);
  }
}
