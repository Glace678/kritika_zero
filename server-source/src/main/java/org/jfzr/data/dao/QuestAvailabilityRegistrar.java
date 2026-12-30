// 【模块职责】登记符合原定义的候选任务及初始化已有目标。
// 【上游入口与下游输出】同一原版业务接口读取原有 SQLite 表；不改变表结构、返回码或客户端协议。
// 【线程模型与不变量】沿用每次调用的数据库连接和事务边界，不能越过角色与账号归属。
// 【安全修改指南（供人类与轻量 AI 阅读）】改结算或查询同时检查成功、拒绝和回滚路径，不使用真实存档。
package org.jfzr.data.dao;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.SQLException;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import org.jfzr.feature.WriteTxn;
import org.jfzr.world.quest.QuestCompletionSupport;
import org.jfzr.world.quest.QuestNpcScope;
import org.jfzr.world.quest.QuestSummonRequirement;

final class QuestAvailabilityRegistrar {
  private static final String INSERT_AVAILABLE = """
      INSERT INTO character_quest(character_id,quest_id,state,source,on_notice,quest_type)
      VALUES(?,?,'AVAILABLE','quest-runtime',0,(SELECT zh FROM quest_category_zh WHERE category=?))
      """;

  static int registerAvailable(QuestRuntimeDao store, long owner, List<String> candidateIds) {
    try (var db = store.db.open(); var tx = WriteTxn.withFiveSecondWait(db)) {
      int inserted = insertEligible(db, owner, candidateIds);
      tx.commit();
      return inserted;
    } catch (Exception failure) {
      throw new IllegalStateException("Refresh quest eligibility failed", failure);
    }
  }

  private static int insertEligible(Connection db, long owner, List<String> ids) throws Exception {
    int inserted = 0;
    try (var insert = db.prepareStatement(INSERT_AVAILABLE);
        var existing = db.prepareStatement(
            "SELECT 1 FROM character_quest WHERE character_id=? AND quest_id=?")) {
      insert.setLong(1, owner);
      existing.setLong(1, owner);
      for (String id : new LinkedHashSet<>(ids)) {
        var rule = QuestRulesDao.find(db, id);
        if (!QuestEligibilityRules.eligible(db, owner, rule, false) || existingQuest(existing, id)) {
          continue;
        }
        insert.setString(2, id);
        insert.setString(3, rule.category());
        if (insert.executeUpdate() != 1) {
          throw new SQLException("Available quest was not persisted: " + id);
        }
        inserted++;
      }
    }
    return inserted;
  }

  private static boolean existingQuest(PreparedStatement statement, String quest) throws SQLException {
    statement.setString(2, quest);
    try (var rows = statement.executeQuery()) {
      return rows.next();
    }
  }

  static void initialize(Connection db, long owner, QuestRulesDao.Rule rule) throws Exception {
    if (!QuestNpcScope.problem(db, owner, rule).isEmpty()
        || QuestCollectionProgress.hasUnsupportedHitCondition(rule.complete())
        || !QuestCompletionSupport.unsupportedField(rule).isEmpty()) {
      return;
    }
    var complete = rule.complete();
    insertNpcObjectives(db, owner, rule, complete);
    var summon = QuestSummonRequirement.find(rule);
    if (summon.isPresent()) {
      QuestStageObjectives.counter(
          db, owner, rule.id(), QuestStageObjectives.SUMMON,
          summon.get().approvedStage(), summon.get().count());
    }
    for (var stage : complete.child("StageConditions").children()) {
      insertStageObjectives(db, owner, rule.id(), stage);
    }
    QuestStageObjectives.initializeChainCounters(db, owner, rule);
    var enhanceSpecs = QuestEnhancementObjective.read(rule);
    if (enhanceSpecs != null && !enhanceSpecs.isEmpty()) {
      for (int i = 0; i < enhanceSpecs.size(); i++) {
        QuestStageObjectives.counter(db, owner, rule.id(), "ENHANCE",
            QuestEnhancementObjective.targetFor(enhanceSpecs, i), 1);
      }
    }
    long enters = complete.number("StageEnterCount", 0L);
    if (enters > 0) {
      QuestStageObjectives.counter(db, owner, rule.id(), "ENTER", "*", (int) enters);
    }
  }

  private static void insertNpcObjectives(Connection db, long owner, QuestRulesDao.Rule rule,
      QuestRulesDao.Value complete) throws Exception {
    String sql = "INSERT INTO character_quest_objective VALUES(?,?,?,?,?,?,?)"
        + " ON CONFLICT(character_id,quest_id,condition_type,condition_key) DO NOTHING";
    try (var insert = db.prepareStatement(sql);
        var query = db.prepareStatement("SELECT 1 FROM character_quest_objective "
            + "WHERE character_id=? AND quest_id=? AND condition_type=? AND condition_key=?")) {
      for (var objective : complete.child("NpcConditions").children()) {
        String kind = objective.value("Type");
        if (kind.isBlank() || kind.equalsIgnoreCase("NONE")) {
          continue;
        }
        kind = kind.toUpperCase(Locale.ROOT);
        if (!QuestCompletionSupport.isSupportedNpcType(kind)) {
          throw new SQLException("Unsupported quest NPC condition type: " + rule.id() + "/" + kind);
        }
        String key = objective.value("Key");
        bindNpcObjective(insert, owner, rule.id(), kind, key);
        int amount = (int) objective.number("Value", 0L);
        insert.setInt(5, amount);
        insert.setInt(6, amount);
        String approved = String.join("|", objective.child("ApprovedStages").strings());
        insert.setString(7, QuestNpcScope.stages(rule, objective, approved));
        if (insert.executeUpdate() == 0 && !npcObjectiveExists(query, owner, rule.id(), kind, key)) {
          throw new SQLException("Quest NPC objective was not persisted: " + rule.id() + "/" + key);
        }
      }
    }
  }

  private static boolean npcObjectiveExists(PreparedStatement statement, long owner, String quest,
      String kind, String key) throws SQLException {
    bindNpcObjective(statement, owner, quest, kind, key);
    try (var rows = statement.executeQuery()) {
      return rows.next();
    }
  }

  private static void bindNpcObjective(PreparedStatement statement, long owner, String quest,
      String kind, String key) throws SQLException {
    statement.setLong(1, owner);
    statement.setString(2, quest);
    statement.setString(3, kind);
    statement.setString(4, key);
  }

  private static void insertStageObjectives(Connection db, long owner, String quest,
      QuestRulesDao.Value stage) throws Exception {
    var conditions = stage.child("value");
    String stageId = stage.value("key");
    if (!conditions.child("Multikills").children().isEmpty()
        || !conditions.child("GotHitBySpecificNpcs").children().isEmpty()) {
      QuestStageObjectives.counter(db, owner, quest, "PERFORMANCE", stageId, 1);
    }
    long enters = conditions.number("EnterCount", 0L);
    if (enters > 0) {
      QuestStageObjectives.counter(db, owner, quest, "ENTER", stageId, (int) enters);
    }
    boolean clearAllSector = QuestEligibilityRules.truth(conditions.value("ClearAllSector"));
    long configuredClears = conditions.number("ClearCount", 0L);
    if (clearAllSector) {
      if (!QuestStageObjectives.hasCounter(db, owner, quest, "CLEAR", stageId)) {
        int clears = Math.max(1, (int) conditions.number("ClearCount", 1L));
        QuestStageObjectives.counter(
            db, owner, quest, QuestStageObjectives.CLEAR_ALL_SECTOR, stageId, clears);
      }
    } else if (configuredClears > 0) {
      QuestStageObjectives.counter(db, owner, quest, "CLEAR", stageId, (int) configuredClears);
    }
  }
}
