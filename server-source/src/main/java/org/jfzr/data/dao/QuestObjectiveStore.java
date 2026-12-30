// 【模块职责】绑定任务目标、读取召唤条件并原子更新实际击杀进度。
// 【上游入口与下游输出】同一原版业务接口读取原有 SQLite 表；不改变表结构、返回码或客户端协议。
// 【线程模型与不变量】沿用每次调用的数据库连接和事务边界，不能越过角色与账号归属。
// 【安全修改指南（供人类与轻量 AI 阅读）】改结算或查询同时检查成功、拒绝和回滚路径，不使用真实存档。
package org.jfzr.data.dao;

import java.sql.Connection;
import java.sql.ResultSet;
import java.sql.SQLException;
import org.jfzr.feature.WriteTxn;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import org.jfzr.world.quest.QuestNpcScope;
import org.jfzr.world.quest.QuestSummonRequirement;

final class QuestObjectiveStore {
  record PopLocation(String stage, String sector, int ordinal) {}

  static String npcForPopInfo(QuestDao owner, String stage, String sector, int ordinal) {
    if (stage == null || sector == null || ordinal < 0) {
      return null;
    }
    var location = new PopLocation(stage, sector, ordinal);
    return owner.popNpcCache.computeIfAbsent(location, key -> readPopNpc(owner, key));
  }

  private static String readPopNpc(QuestDao owner, PopLocation key) {
    String sql = "SELECT p.NpcId FROM PopInfo p JOIN Sector s ON p._parent_table='Sector'"
                            + " AND p._parent_row_id=CAST(s.row_id AS TEXT) JOIN StageInfo t ON"
                            + " s._parent_table='StageInfo' AND s._parent_row_id=CAST(t.row_id AS"
                            + " TEXT) WHERE t.Id=? AND s.Id=? AND CAST(p._ordinal AS INTEGER)=?"
                            + " ORDER BY t.row_id,s.row_id,p.row_id LIMIT 1";
    try (var connection = owner.db.open(); var query = connection.prepareStatement(sql)) {
      query.setString(1, key.stage());
      query.setString(2, key.sector());
      query.setInt(3, key.ordinal());
      try (var result = query.executeQuery()) {
        return result.next() ? result.getString(1) : null;
      }
    } catch (Exception failure) {
      throw new IllegalStateException("Resolve quest NPC failed", failure);
    }
  }

  static Optional<QuestSummonRequirement> summon(
      Connection connection, QuestDao.Def definition, ResultSet row) throws java.sql.SQLException {
    if (row.getString(3) != null || row.getString(1) != null || row.getString(2) != null) {
      return Optional.empty();
    }
    // Older schemas need no extra column to read an ordinary objective.
    String sql = "SELECT SummonNpcHuntingCount FROM NpcCondition WHERE row_id=? "
        + "AND _parent_table='Quest' AND _parent_row_id=? AND Type IS NULL AND Key IS NULL AND Value IS NULL";
    try (var query = connection.prepareStatement(sql)) {
      query.setLong(1, row.getLong(5));
      query.setString(2, Long.toString(definition.rowId()));
      try (var result = query.executeQuery()) {
        if (!result.next()) {
          throw new IllegalStateException("Missing NPC condition row");
        }
        return QuestSummonRequirement.read(result.getString(1), row.getString(4));
      }
    }
  }

  static boolean unresolved(List<QuestDao.Objective> goals) {
    for (var goal : goals) {
      if (goal.summon() != null) {
        return true;
      }
      if ("ID".equals(goal.type()) && (goal.approvedStages() == null || goal.approvedStages().isBlank())) {
        return true;
      }
    }
    return false;
  }

  static boolean unsafeAlias(
      Connection connection, long owner, String quest, List<QuestDao.Objective> goals) throws Exception {
    if (goals.stream().noneMatch(goal -> "Id".equals(goal.type()))) {
      return false;
    }
    var rule = QuestRulesDao.find(connection, quest);
    if (rule == null || !QuestNpcScope.problem(connection, owner, rule).isEmpty()) {
      return true;
    }
    return goals.stream().filter(goal -> "Id".equals(goal.type()))
        .anyMatch(goal -> !QuestNpcScope.matchesAlias(rule, goal.key(), goal.required(), goal.approvedStages()));
  }

  static List<QuestDao.Objective> killConditions(QuestDao owner, QuestDao.Def def) {
    try (var connection = owner.db.open()) {
      return killConditions(connection, def);
    } catch (Exception failure) {
      throw new IllegalStateException("Read quest objectives: " + def.questId(), failure);
    }
  }

  static List<QuestDao.Objective> killConditions(Connection connection, QuestDao.Def def) throws SQLException {
    var entries = new ArrayList<QuestDao.Objective>();
    String sql = "SELECT Type, Key, Value, ApprovedStages, row_id FROM NpcCondition WHERE"
        + " _parent_table='Quest' AND _parent_row_id=? ORDER BY CAST(_ordinal AS INTEGER), row_id";
    try (var query = connection.prepareStatement(sql)) {
      query.setString(1, Long.toString(def.rowId()));
      try (var rows = query.executeQuery()) {
        while (rows.next()) {
          entries.add(readObjective(connection, def, rows));
        }
      }
    }
    return List.copyOf(entries);
  }

  private static QuestDao.Objective readObjective(Connection connection, QuestDao.Def def,
      ResultSet row) throws SQLException {
    var special = summon(connection, def, row);
    if (special.isPresent()) {
      return new QuestDao.Objective(special.get());
    }
    int number = Integer.parseInt(row.getString(3));
    String stages = row.getString(4);
    return new QuestDao.Objective(row.getString(1), row.getString(2), number, number,
        stages == null ? def.stageIds() : stages);
  }

  static boolean accept(QuestDao owner, long character, QuestDao.Def definition) {
    var objectives = killConditions(owner, definition);
    if (unresolved(objectives)) {
      return false;
    }
    String quest = definition.questId();
    try (var connection = owner.db.open(); var transaction = new WriteTxn(connection)) {
      if (unsafeAlias(connection, character, quest, objectives)) {
        return false;
      }
      boolean accepted = markAccepted(connection, character, quest);
      if (accepted) {
        clearObjectives(connection, character, quest);
        insertObjectives(connection, character, quest, objectives, false);
        addQuestNotice(connection, character, quest);
        if (!"ACCEPTED".equals(QuestProgressStore.readState(connection, character, quest, null))) {
          throw new SQLException("Quest acceptance state was not persisted");
        }
      }
      transaction.commit();
      return accepted;
    } catch (Exception failure) {
      throw new IllegalStateException("Accept quest failed", failure);
    }
  }

  private static boolean markAccepted(Connection connection, long character, String quest) throws SQLException {
    String sql = "UPDATE character_quest SET state='ACCEPTED',state_num=3,"
                    + " accepted_at=CURRENT_TIMESTAMP, completed_at=NULL,"
                    + " source='quest-accept-0x04B2', updated_at=CURRENT_TIMESTAMP,"
                    + " quest_type=(SELECT z.zh FROM Quest d LEFT JOIN quest_category_zh z ON"
                    + " z.category=d.Category WHERE d.Id=quest_id ORDER BY CASE WHEN"
                    + " d.src_file='Quest/Quest_CN.xml' THEN 0 WHEN d.src_file='Quest/Quest.xml'"
                    + " THEN 1 ELSE 2 END, d.row_id LIMIT 1) WHERE character_id=? AND quest_id=?"
                    + " AND state IN ('AVAILABLE','GIVEN_UP') AND NOT EXISTS(SELECT 1 FROM"
                    + " character_quest_history WHERE character_id=? AND quest_id=?)";
    try (var update = connection.prepareStatement(sql)) {
      update.setLong(1, character);
      update.setString(2, quest);
      update.setLong(3, character);
      update.setString(4, quest);
      return update.executeUpdate() != 0;
    }
  }

  private static void clearObjectives(Connection connection, long character, String quest) throws SQLException {
    String sql = "DELETE FROM character_quest_objective WHERE character_id=? AND quest_id=?";
    try (var update = connection.prepareStatement(sql)) {
      update.setLong(1, character);
      update.setString(2, quest);
      update.executeUpdate();
    }
    if (!storedObjectives(connection, character, quest).isEmpty()) {
      throw new SQLException("Previous quest objectives were not cleared");
    }
  }

  private static void addQuestNotice(Connection connection, long character, String quest) throws SQLException {
    String sql = "UPDATE character_quest SET on_notice=1,notice_order=(SELECT"
                      + " COALESCE(MAX(notice_order),-1)+1 FROM character_quest WHERE"
                      + " character_id=? AND on_notice<>0) WHERE character_id=? AND quest_id=?"
                      + " AND (SELECT COUNT(*) FROM character_quest WHERE character_id=? AND"
                      + " on_notice<>0 AND state IN ('ACCEPTED','COMPLETABLE'))<8";
    try (var update = connection.prepareStatement(sql)) {
      update.setLong(1, character);
      update.setLong(2, character);
      update.setString(3, quest);
      update.setLong(4, character);
      update.executeUpdate();
    }
  }

  private record ObjectiveKey(String type, String key) {}

  private record StoredObjective(int required, int remaining, String stages) {
    StoredObjective afterKill() {
      return new StoredObjective(required, remaining - 1, stages);
    }
  }

  private static final String OBJECTIVE_FIELDS =
      "condition_type,condition_key,required_count,remaining_count,approved_stages";
  private static final String OWNER_QUEST = "character_id=?1 AND quest_id=?2";

  private static Map<ObjectiveKey, StoredObjective> storedObjectives(
      Connection connection, long character, String quest) throws SQLException {
    var stored = new LinkedHashMap<ObjectiveKey, StoredObjective>();
    String sql = "SELECT " + OBJECTIVE_FIELDS + " FROM character_quest_objective WHERE " + OWNER_QUEST;
    try (var read = connection.prepareStatement(sql)) {
      read.setLong(1, character);
      read.setString(2, quest);
      try (var rows = read.executeQuery()) {
        while (rows.next()) {
          stored.put(objectiveKey(rows), objectiveValue(rows));
        }
      }
    }
    return stored;
  }

  private static ObjectiveKey objectiveKey(ResultSet rows) throws SQLException {
    return new ObjectiveKey(rows.getString(1), rows.getString(2));
  }

  private static StoredObjective objectiveValue(ResultSet rows) throws SQLException {
    return new StoredObjective(rows.getInt(3), rows.getInt(4), rows.getString(5));
  }

  private static void verifyObjectives(Connection connection, long character, String quest,
      Map<ObjectiveKey, StoredObjective> expected) throws SQLException {
    if (!expected.equals(storedObjectives(connection, character, quest))) {
      throw new SQLException("Quest objective storage differs from its intended state");
    }
  }

  private static void insertObjectives(Connection connection, long character, String quest,
      List<QuestDao.Objective> objectives, boolean completed) throws SQLException {
    if (objectives.isEmpty()) {
      return;
    }
    var expected = storedObjectives(connection, character, quest);
    String sql = "INSERT INTO character_quest_objective VALUES(?,?,?,?,?,?,?) "
                  + "ON CONFLICT(character_id,quest_id,condition_type,condition_key) DO NOTHING";
    try (var insert = connection.prepareStatement(sql)) {
      for (var objective : objectives) {
        String type = "Id".equals(objective.type()) ? "ID" : objective.type();
        int remaining = completed ? 0 : objective.required();
        insert.setLong(1, character);
        insert.setString(2, quest);
        insert.setString(3, type);
        insert.setString(4, objective.key());
        insert.setInt(5, objective.required());
        insert.setInt(6, remaining);
        insert.setString(7, objective.approvedStages());
        insert.executeUpdate();
        // The legacy ON CONFLICT deliberately keeps the first registered objective and its progress.
        expected.putIfAbsent(new ObjectiveKey(type, objective.key()),
            new StoredObjective(objective.required(), remaining, objective.approvedStages()));
      }
    }
    verifyObjectives(connection, character, quest, expected);
  }

  static void initializeObjectives(QuestDao owner, long character, String quest) {
    var definition = QuestDefinitionStore.definition(owner, quest);
    if (definition == null) {
      return;
    }
    var objectives = killConditions(owner, definition);
    if (unresolved(objectives)) {
      return;
    }
    try (var connection = owner.db.open(); var transaction = new WriteTxn(connection)) {
      initializeGoals(connection, character, quest, objectives);
      transaction.commit();
    } catch (Exception failure) {
      throw new IllegalStateException("Initialize quest objectives failed", failure);
    }
  }

  static void initializeLocked(Connection connection, long character, String quest) throws Exception {
    var definition = QuestDefinitionStore.definition(connection, quest);
    if (definition == null) {
      return;
    }
    var objectives = killConditions(connection, definition);
    if (!unresolved(objectives)) {
      initializeGoals(connection, character, quest, objectives);
    }
  }

  private static void initializeGoals(Connection connection, long character, String quest,
      List<QuestDao.Objective> objectives) throws Exception {
    String state = QuestProgressStore.readState(connection, character, quest, null);
    boolean completed = "COMPLETABLE".equals(state);
    if ((completed || "ACCEPTED".equals(state)) && !unsafeAlias(connection, character, quest, objectives)) {
      insertObjectives(connection, character, quest, objectives, completed);
    }
  }


  static boolean recordKill(QuestDao owner, long character, String quest, String stage, String target) {
    try (var connection = owner.db.open(); var tx = new WriteTxn(connection)) {
      var rule = QuestRulesDao.find(connection, quest);
      if (rule != null && !QuestNpcScope.permits(connection, character, rule, stage, target)) {
        return false;
      }
      int number = decrementForRule(connection, character, quest, stage, target, rule);
      if (number > 0 && rule != null) {
        // Publish completability only when the simultaneous objectives agree.
        if (QuestSummonRequirement.unresolved(rule)) {
          return false;
        }
        QuestRuntimeDao.refresh(connection, character, rule);
      }
      tx.commit();
      return number > 0;
    } catch (Exception failure) {
      throw new IllegalStateException("Record quest kill failed", failure);
    }
  }

  static int decrementForRule(Connection connection, long character, String quest, String stage,
      String target, QuestRulesDao.Rule rule) throws SQLException {
    return decrementKill(connection, character, quest, stage, target,
        QuestNpcScope.alternative(rule, stage, target));
  }

  private static final String MATCH_KILL = OWNER_QUEST + """
       AND condition_type='ID' AND remaining_count>0
       AND ((condition_key=?3 AND (COALESCE(approved_stages,'')=''
                  OR instr('|' || approved_stages || '|','|' || ?4 || '|')>0))
            OR (condition_key=?5 AND required_count=1 AND approved_stages=?6))
       AND EXISTS(SELECT 1 FROM character_quest q
           WHERE q.character_id=?1 AND q.quest_id=?2 AND q.state='ACCEPTED')
      """;

  private record KillPlan(Map<ObjectiveKey, StoredObjective> expected, int due) {}

  private static void bindKill(java.sql.PreparedStatement query, long owner, String quest, String stage,
      String target, QuestNpcScope.Alternative alternative) throws SQLException {
    query.setLong(1, owner);
    query.setString(2, quest);
    query.setString(3, target);
    query.setString(4, stage);
    query.setString(5, alternative.key());
    query.setString(6, alternative.stages());
  }

  private static KillPlan planKill(Connection connection, long owner, String quest, String stage,
      String target, QuestNpcScope.Alternative alternative) throws SQLException {
    String sql = "SELECT " + OBJECTIVE_FIELDS + ",(" + MATCH_KILL + ")"
        + " FROM character_quest_objective WHERE " + OWNER_QUEST;
    try (var read = connection.prepareStatement(sql)) {
      bindKill(read, owner, quest, stage, target, alternative);
      try (var rows = read.executeQuery()) {
        return plannedRows(rows);
      }
    }
  }

  private static KillPlan plannedRows(ResultSet rows) throws SQLException {
    var expected = new LinkedHashMap<ObjectiveKey, StoredObjective>();
    int due = 0;
    while (rows.next()) {
      var value = objectiveValue(rows);
      if (rows.getBoolean(6)) {
        value = value.afterKill();
        due++;
      }
      expected.put(objectiveKey(rows), value);
    }
    return new KillPlan(expected, due);
  }

  static int decrementKill(Connection connection, long owner, String quest, String stage,
      String target, QuestNpcScope.Alternative alternative) throws SQLException {
    var plan = planKill(connection, owner, quest, stage, target, alternative);
    if (plan.due() == 0) {
      return 0;
    }
    String sql = "UPDATE character_quest_objective SET remaining_count=remaining_count-1 WHERE " + MATCH_KILL;
    try (var update = connection.prepareStatement(sql)) {
      bindKill(update, owner, quest, stage, target, alternative);
      if (update.executeUpdate() != plan.due()) {
        throw new SQLException("Quest kill did not decrement every matching objective");
      }
    }
    verifyObjectives(connection, owner, quest, plan.expected());
    return plan.due();
  }
}
