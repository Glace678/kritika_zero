// 【模块职责】在任务事务内登记、减少并回读召唤击杀计数。
// 【输入与输出】按已接受的任务、实际副本、难度和召唤条件返回变更的任务 ID。
// 【事务边界】不在循环中另开连接；不能把部分更新或旧角色的状态报告为成功。
// 【维护提示】出现断写时须保留死亡队列，重试只计一次。
package org.jfzr.data.dao;

import java.sql.Connection;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.List;
import org.jfzr.world.quest.QuestSummonRequirement;

final class QuestSummonProgress {
  private QuestSummonProgress() {}

  static List<String> record(Connection connection, long character, String stage, int wireDifficulty)
      throws Exception {
    var changed = new ArrayList<String>();
    var accepted = new ArrayList<String>();
    QuestActionCoordinator.readAcceptedStageQuests(connection, character, accepted);
    for (String quest : accepted) {
      var rule = QuestRulesDao.find(connection, quest);
      if (rule == null || !matchesSummonKill(connection, rule, stage, wireDifficulty)) {
        continue;
      }
      QuestAvailabilityRegistrar.initialize(connection, character, rule);
      if (decrementSummon(connection, character, quest, stage) > 0) {
        QuestRuntimeDao.refresh(connection, character, rule);
        changed.add(quest);
      }
    }
    return List.copyOf(changed);
  }

  private static boolean matchesSummonKill(
      Connection connection, QuestRulesDao.Rule rule, String stage, int wireDifficulty)
      throws Exception {
    var summon = QuestSummonRequirement.find(rule);
    if (summon.isEmpty() || !stage.equals(summon.get().approvedStage())) {
      return false;
    }
    return wireDifficulty < 0 || QuestStageObjectives.difficulty(connection, rule, wireDifficulty);
  }

  private record Count(int required, int remaining) {}

  private static Count read(Connection connection, long owner, String quest, String stage) throws SQLException {
    String sql = "SELECT required_count,remaining_count FROM character_quest_counter"
        + " WHERE character_id=? AND quest_id=? AND kind='SUMMON' AND target=?";
    try (var query = connection.prepareStatement(sql)) {
      query.setLong(1, owner);
      query.setString(2, quest);
      query.setString(3, stage);
      try (var row = query.executeQuery()) {
        return row.next() ? new Count(row.getInt(1), row.getInt(2)) : null;
      }
    }
  }

  static void clear(Connection connection, long character, String quest) throws SQLException {
    String where = " WHERE character_id=? AND quest_id=? AND kind='SUMMON'";
    try (var delete = connection.prepareStatement("DELETE FROM character_quest_counter" + where)) {
      delete.setLong(1, character);
      delete.setString(2, quest);
      delete.executeUpdate();
    }
    try (var query = connection.prepareStatement("SELECT 1 FROM character_quest_counter" + where)) {
      query.setLong(1, character);
      query.setString(2, quest);
      try (var row = query.executeQuery()) {
        if (row.next()) throw new SQLException("Previous summon objective was not cleared");
      }
    }
  }

  static void initialize(
      Connection connection, long character, String quest,
      QuestSummonRequirement target, boolean completed) throws SQLException {
    String stage = target.approvedStage();
    Count prior = read(connection, character, quest, stage);
    if (prior != null) return; // A repeated registration preserves existing progress.
    int remaining = completed ? 0 : target.count();
    String sql = "INSERT INTO character_quest_counter VALUES(?,?,?,?,?,?)"
        + " ON CONFLICT(character_id,quest_id,kind,target) DO NOTHING";
    try (var insert = connection.prepareStatement(sql)) {
      insert.setLong(1, character);
      insert.setString(2, quest);
      insert.setString(3, QuestStageObjectives.SUMMON);
      insert.setString(4, target.approvedStage());
      insert.setInt(5, target.count());
      insert.setInt(6, remaining);
      if (insert.executeUpdate() != 1) throw new SQLException("Summon objective was not inserted");
    }
    if (!new Count(target.count(), remaining).equals(read(connection, character, quest, stage))) {
      throw new SQLException("Summon objective differs from the requested goal");
    }
  }

  private static int decrementSummon(
      Connection connection, long owner, String quest, String stage) throws SQLException {
    Count prior = read(connection, owner, quest, stage);
    if (prior == null || prior.remaining() <= 0) return 0;
    String sql = """
        UPDATE character_quest_counter SET remaining_count=remaining_count-1
        WHERE character_id=? AND quest_id=? AND kind='SUMMON' AND target=? AND remaining_count>0
          AND EXISTS(SELECT 1 FROM character_quest q
              WHERE q.character_id=? AND q.quest_id=? AND q.state='ACCEPTED')
        """;
    try (var update = connection.prepareStatement(sql)) {
      update.setLong(1, owner);
      update.setString(2, quest);
      update.setString(3, stage);
      update.setLong(4, owner);
      update.setString(5, quest);
      if (update.executeUpdate() != 1) throw new SQLException("Summon kill did not decrement its objective");
    }
    if (!new Count(prior.required(), prior.remaining() - 1).equals(read(connection, owner, quest, stage))) {
      throw new SQLException("Summon kill differs from saved progress");
    }
    return 1;
  }
}
