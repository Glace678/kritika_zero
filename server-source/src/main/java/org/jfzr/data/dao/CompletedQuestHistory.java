// 【职责】读取指定角色的已完成任务，归档记录优先于尚存的活动投影。
// 【入口】普通任务快照使用 read，已选角色的 PvP 面板使用 pvpMissions。
// 【边界】仅用角色所有者和正式分类查询；不会领取、授予或修改任何任务。
// 【复核】Phase19PvpHistoryProof 覆盖归档优先、过滤、所有者和原生包回读。
package org.jfzr.data.dao;

import java.sql.Connection;
import java.sql.SQLException;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;

public final class CompletedQuestHistory {
  private static final String COMPLETED = """
      WITH completed(id,stamp) AS (
        SELECT h.quest_id,COALESCE(h.completed_at,h.submitted_at,h.archived_at)
        FROM character_quest_history h WHERE h.character_id=?
        UNION ALL
        SELECT a.quest_id,a.completed_at FROM character_quest a
        WHERE a.character_id=? AND a.state='COMPLETED' AND NOT EXISTS (
          SELECT 1 FROM character_quest_history h
          WHERE h.character_id=a.character_id AND h.quest_id=a.quest_id))
      SELECT id,stamp FROM completed
      """;
  private static final String PVP = """
       JOIN quest_rule_definition q ON q.quest_id=completed.id
       WHERE q.category='PVP_MISSION'
      """;

  private CompletedQuestHistory() {}

  static List<QuestDao.Completed> read(Connection connection, long owner) throws SQLException {
    return select(connection, owner, COMPLETED + " ORDER BY id");
  }

  public static List<QuestDao.Completed> pvpMissions(Connection connection, long owner)
      throws SQLException {
    return select(connection, owner, COMPLETED + PVP + " ORDER BY id");
  }

  private static List<QuestDao.Completed> select(Connection connection, long owner, String sql)
      throws SQLException {
    var completed = new ArrayList<QuestDao.Completed>();
    try (var find = connection.prepareStatement(sql)) {
      find.setLong(1, owner);
      find.setLong(2, owner);
      try (var rows = find.executeQuery()) {
        while (rows.next()) {
          completed.add(new QuestDao.Completed(rows.getString(1), timestamp(rows.getString(2))));
        }
      }
    }
    return completed;
  }

  private static Instant timestamp(String raw) {
    if (raw == null) {
      return Instant.EPOCH;
    }
    return LocalDateTime.parse(raw.replace(' ', 'T')).toInstant(ZoneOffset.UTC);
  }
}
