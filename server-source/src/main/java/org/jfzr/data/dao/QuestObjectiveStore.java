// 【模块职责】绑定任务目标、读取召唤条件并原子更新实际击杀进度。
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
import java.util.Optional;
import org.jfzr.world.quest.QuestNpcScope;
import org.jfzr.world.quest.QuestSummonRequirement;

final class QuestObjectiveStore {
  static String npcForPopInfo(QuestDao owner,
      String npcForPopInfoKey, String inputNpcForPopInfoKey, int npcForPopInfoIndex) {
    if (npcForPopInfoKey != null && inputNpcForPopInfoKey != null && npcForPopInfoIndex >= 0) {
      return owner.popNpcCache.computeIfAbsent(
          npcForPopInfoKey + ":" + inputNpcForPopInfoKey + ":" + npcForPopInfoIndex,
          localNpcForPopInfoKey -> {
            try {
              String text;
              try (Connection connection = owner.db.open();
                  PreparedStatement findPopInfo =
                      connection.prepareStatement(
                          "SELECT p.NpcId FROM PopInfo p JOIN Sector s ON p._parent_table='Sector'"
                              + " AND p._parent_row_id=CAST(s.row_id AS TEXT) JOIN StageInfo t ON"
                              + " s._parent_table='StageInfo' AND s._parent_row_id=CAST(t.row_id AS"
                              + " TEXT) WHERE t.Id=? AND s.Id=? AND CAST(p._ordinal AS INTEGER)=?"
                              + " ORDER BY t.row_id,s.row_id,p.row_id LIMIT 1"); ) {
                findPopInfo.setString(1, npcForPopInfoKey);
                findPopInfo.setString(2, inputNpcForPopInfoKey);
                findPopInfo.setInt(3, npcForPopInfoIndex);

                try (ResultSet currentRows = findPopInfo.executeQuery()) {
                  text = currentRows.next() ? currentRows.getString(1) : null;
                }
              }

              return text;
            } catch (Exception failure) {
              throw new IllegalStateException("Resolve quest NPC failed", failure);
            }
          });
    } else {
      return null;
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
    var entries = new ArrayList<QuestDao.Objective>();

    try (Connection connection = owner.db.open();
        PreparedStatement findNpcCondition =
            connection.prepareStatement(
                "SELECT Type, Key, Value, ApprovedStages, row_id FROM NpcCondition WHERE"
                    + " _parent_table='Quest' AND _parent_row_id=? ORDER BY CAST(_ordinal AS"
                    + " INTEGER), row_id")) {
      findNpcCondition.setString(1, Long.toString(def.rowId()));

      try (ResultSet currentRows = findNpcCondition.executeQuery()) {
        while (currentRows.next()) {
          var special = summon(connection, def, currentRows);
          if (special.isPresent()) {
            entries.add(new QuestDao.Objective(special.get()));
            continue;
          }
          int number = Integer.parseInt(currentRows.getString(3));
          entries.add(
              new QuestDao.Objective(
                  currentRows.getString(1),
                  currentRows.getString(2),
                  number,
                  number,
                  currentRows.getString(4) == null ? def.stageIds() : currentRows.getString(4)));
        }
      }

      return List.copyOf(entries);
    } catch (Exception failure) {
      throw new IllegalStateException("Read quest objectives: " + def.questId(), failure);
    }
  }

  static boolean accept(QuestDao owner, long acceptId, QuestDao.Def def) {
    var entries = killConditions(owner, def);
    if (unresolved(entries)) {
      return false;
    }

    try (Connection connection = owner.db.open();
        Statement tx = connection.createStatement()) {
      boolean enabled;

      tx.execute("BEGIN IMMEDIATE");

      try {
        if (unsafeAlias(connection, acceptId, def.questId(), entries)) {
          tx.execute("ROLLBACK");
          return false;
        }
        int number;
        try (PreparedStatement updateCharacterQuest =
            connection.prepareStatement(
                "UPDATE character_quest SET state='ACCEPTED',state_num=3,"
                    + " accepted_at=CURRENT_TIMESTAMP, completed_at=NULL,"
                    + " source='quest-accept-0x04B2', updated_at=CURRENT_TIMESTAMP,"
                    + " quest_type=(SELECT z.zh FROM Quest d LEFT JOIN quest_category_zh z ON"
                    + " z.category=d.Category WHERE d.Id=quest_id ORDER BY CASE WHEN"
                    + " d.src_file='Quest/Quest_CN.xml' THEN 0 WHEN d.src_file='Quest/Quest.xml'"
                    + " THEN 1 ELSE 2 END, d.row_id LIMIT 1) WHERE character_id=? AND quest_id=?"
                    + " AND state IN ('AVAILABLE','GIVEN_UP') AND NOT EXISTS(SELECT 1 FROM"
                    + " character_quest_history WHERE character_id=? AND quest_id=?)")) {
          updateCharacterQuest.setLong(1, acceptId);
          updateCharacterQuest.setString(2, def.questId());
          updateCharacterQuest.setLong(3, acceptId);
          updateCharacterQuest.setString(4, def.questId());
          number = updateCharacterQuest.executeUpdate();
        }

        if (number != 0) {
          try (PreparedStatement deleteCharacterQuestObjective =
              connection.prepareStatement(
                  "DELETE FROM character_quest_objective WHERE character_id=? AND quest_id=?")) {
            deleteCharacterQuestObjective.setLong(1, acceptId);
            deleteCharacterQuestObjective.setString(2, def.questId());
            deleteCharacterQuestObjective.executeUpdate();
          }

          insertObjectives(owner, connection, acceptId, def.questId(), entries, false);

          try (PreparedStatement currentUpdateCharacterQuest =
              connection.prepareStatement(
                  "UPDATE character_quest SET on_notice=1,notice_order=(SELECT"
                      + " COALESCE(MAX(notice_order),-1)+1 FROM character_quest WHERE"
                      + " character_id=? AND on_notice<>0) WHERE character_id=? AND quest_id=?"
                      + " AND (SELECT COUNT(*) FROM character_quest WHERE character_id=? AND"
                      + " on_notice<>0 AND state IN ('ACCEPTED','COMPLETABLE'))<8")) {
            currentUpdateCharacterQuest.setLong(1, acceptId);
            currentUpdateCharacterQuest.setLong(2, acceptId);
            currentUpdateCharacterQuest.setString(3, def.questId());
            currentUpdateCharacterQuest.setLong(4, acceptId);
            currentUpdateCharacterQuest.executeUpdate();
          }
        }

        tx.execute("COMMIT");
        enabled = number != 0;
      } catch (Exception failure) {
        TransactionRollback.statement(tx, failure);
        throw failure;
      }

      return enabled;
    } catch (Exception currentFailure) {
      throw new IllegalStateException("Accept quest failed", currentFailure);
    }
  }

  static void insertObjectives(QuestDao owner,
      Connection connection,
      long insertObjectivesId,
      String insertObjectivesKey,
      List<QuestDao.Objective> objectiveList,
      boolean enabled)
      throws Exception {
    for (QuestDao.Objective objective : objectiveList) {
      try (PreparedStatement insertCharacterQuestObjective =
          connection.prepareStatement(
              "INSERT INTO character_quest_objective VALUES(?,?,?,?,?,?,?) "
                  + "ON CONFLICT(character_id,quest_id,condition_type,condition_key) DO NOTHING")) {
        insertCharacterQuestObjective.setLong(1, insertObjectivesId);
        insertCharacterQuestObjective.setString(2, insertObjectivesKey);
        String kind = "Id".equals(objective.type()) ? "ID" : objective.type();
        insertCharacterQuestObjective.setString(3, kind);
        insertCharacterQuestObjective.setString(4, objective.key());
        insertCharacterQuestObjective.setInt(5, objective.required());
        insertCharacterQuestObjective.setInt(6, enabled ? 0 : objective.required());
        insertCharacterQuestObjective.setString(7, objective.approvedStages());
        insertCharacterQuestObjective.executeUpdate();
      }
    }
  }

  static void initializeObjectives(QuestDao owner, long initializeObjectivesId, String initializeObjectivesKey) {
    QuestDao.Def def = QuestDefinitionStore.definition(owner, initializeObjectivesKey);
    if (def != null) {
      var entries = killConditions(owner, def);
      if (unresolved(entries)) {
        return;
      }

      try (Connection connection = owner.db.open();
          Statement tx = connection.createStatement()) {
        tx.execute("BEGIN IMMEDIATE");

        try {
          String text =
              QuestProgressStore.readState(connection, initializeObjectivesId, initializeObjectivesKey, null);

          boolean active = "ACCEPTED".equals(text) || "COMPLETABLE".equals(text);
          if (active && !unsafeAlias(connection, initializeObjectivesId, initializeObjectivesKey, entries)) {
            insertObjectives(owner,
                connection,
                initializeObjectivesId,
                initializeObjectivesKey,
                entries,
                "COMPLETABLE".equals(text));
          }

          tx.execute("COMMIT");
        } catch (Exception failure) {
          TransactionRollback.statement(tx, failure);
          throw failure;
        }
      } catch (Exception currentFailure) {
        throw new IllegalStateException("Initialize quest objectives failed", currentFailure);
      }
    }
  }


  static boolean recordKill(QuestDao owner,
      long recordKillId,
      String recordKillKey,
      String inputRecordKillKey,
      String localRecordKillKey) {
    try (Connection connection = owner.db.open();
        Statement tx = connection.createStatement()) {
      boolean enabled;

      tx.execute("BEGIN IMMEDIATE");

      try {
        var rule = QuestRulesDao.find(connection, recordKillKey);
        if (rule != null
            && !QuestNpcScope.permits(connection, recordKillId, rule, inputRecordKillKey, localRecordKillKey)) {
          tx.execute("ROLLBACK");
          return false;
        }
        var alternative = QuestNpcScope.alternative(rule, inputRecordKillKey, localRecordKillKey);
        int number = decrementKill(connection, recordKillId, recordKillKey,
            inputRecordKillKey, localRecordKillKey, alternative);

        if (number > 0) {
          // A kill can be only one of several simultaneous objectives. Never publish a
          // COMPLETABLE state before the inventory, difficulty and stage predicates agree.
          if (rule != null && QuestSummonRequirement.unresolved(rule)) {
            tx.execute("ROLLBACK");
            return false;
          }
          if (rule != null) {
            QuestRuntimeDao.refresh(connection, recordKillId, rule);
          }
        }

        tx.execute("COMMIT");
        enabled = number > 0;
      } catch (Exception failure) {
        TransactionRollback.statement(tx, failure);
        throw failure;
      }

      return enabled;
    } catch (Exception currentFailure) {
      throw new IllegalStateException("Record quest kill failed", currentFailure);
    }
  }

  static int decrementKill(Connection connection, long owner, String quest, String stage,
      String target, QuestNpcScope.Alternative alternative) throws SQLException {
    String sql = """
        UPDATE character_quest_objective SET remaining_count=remaining_count-1
        WHERE character_id=? AND quest_id=? AND condition_type='ID' AND remaining_count>0
          AND ((condition_key=? AND (COALESCE(approved_stages,'')=''
                    OR instr('|' || approved_stages || '|','|' || ? || '|')>0))
               OR (condition_key=? AND required_count=1 AND approved_stages=?))
          AND EXISTS(SELECT 1 FROM character_quest q
              WHERE q.character_id=? AND q.quest_id=? AND q.state='ACCEPTED')
        """;
    try (var update = connection.prepareStatement(sql)) {
      update.setLong(1, owner);
      update.setString(2, quest);
      update.setString(3, target);
      update.setString(4, stage);
      update.setString(5, alternative.key());
      update.setString(6, alternative.stages());
      update.setLong(7, owner);
      update.setString(8, quest);
      return update.executeUpdate();
    }
  }
}
