// 【模块职责】按照原有排序装配角色任务、完成历史及追踪列表。
// 【上游入口与下游输出】同一原版业务接口读取原有 SQLite 表；不改变表结构、返回码或客户端协议。
// 【线程模型与不变量】沿用每次调用的数据库连接和事务边界，不能越过角色与账号归属。
// 【安全修改指南（供人类与轻量 AI 阅读）】改结算或查询同时检查成功、拒绝和回滚路径，不使用真实存档。
package org.jfzr.data.dao;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;

final class QuestHistorySnapshot {
  static QuestDao.Snapshot snapshot(QuestDao owner, long snapshotId) {
    var entries = new ArrayList<QuestDao.Active>();
    var notices = new ArrayList<String>();
    var localEntries = new ArrayList<QuestDao.Completed>();
    String text = "";

    try (Connection connection = owner.db.open();
        Statement read = connection.createStatement()) {
      read.execute("BEGIN"); // read-only snapshot: no write reservation

      text = readActiveQuestSnapshot(connection, snapshotId, entries, notices, text);

      readCompletedQuestSnapshot(connection, snapshotId, localEntries);

      if (text.isEmpty()) {
        text = latestCompletedMainQuest(connection, snapshotId, text);
      }

      if (text.isEmpty()) {
        text = defaultOutstandingMainQuest(connection, snapshotId, text);
      }

      read.execute("COMMIT");
      return new QuestDao.Snapshot(
          List.copyOf(entries), List.copyOf(notices), List.copyOf(localEntries), text);
    } catch (Exception failure) {
      throw new IllegalStateException("Read quest snapshot failed", failure);
    }
  }

  static void replaceNoticeList(QuestDao owner, long replaceNoticeListId, List<String> entries) {
    if (entries.size() > 8 || new HashSet<>(entries).size() != entries.size()) {
      throw new IllegalArgumentException("Invalid quest notice list");
    }

    try (Connection connection = owner.db.open();
        Statement tx = connection.createStatement()) {
      tx.execute("BEGIN IMMEDIATE");

      try {
        clearNotices(connection, replaceNoticeListId);
        markNoticedQuests(entries, connection, replaceNoticeListId);
        tx.execute("COMMIT");
      } catch (Exception failure) {
        TransactionRollback.statement(tx, failure);
        throw failure;
      }
    } catch (IllegalArgumentException illegalArgumentException) {
      throw illegalArgumentException;
    } catch (Exception currentFailure) {
      throw new IllegalStateException("Save quest notices failed", currentFailure);
    }
  }

  private static void clearNotices(Connection db, long owner) throws SQLException {
    String affected = "character_id=? AND (on_notice<>0 OR notice_order IS NOT NULL)";
    try (var clear = db.prepareStatement("UPDATE character_quest SET on_notice=0,notice_order=NULL WHERE " + affected);
        var pending = db.prepareStatement("SELECT 1 FROM character_quest WHERE " + affected + " LIMIT 1")) {
      clear.setLong(1, owner);
      clear.executeUpdate();
      pending.setLong(1, owner);
      try (var rows = pending.executeQuery()) {
        if (rows.next()) {
          throw new SQLException("Quest notice reset did not persist");
        }
      }
    }
  }

  private static void markNoticedQuests(List<String> entries, Connection db, long character)
      throws SQLException {
    String sql = "UPDATE character_quest SET on_notice=1,notice_order=? WHERE character_id=?"
        + " AND quest_id=? AND state IN ('ACCEPTED','COMPLETABLE')";
    try (var mark = db.prepareStatement(sql)) {
      for (int index = 0; index < entries.size(); index++) {
        String id = entries.get(index);
        mark.setInt(1, index);
        mark.setLong(2, character);
        mark.setString(3, id);
        if (mark.executeUpdate() != 1) {
          throw new IllegalArgumentException("Inactive notice quest: " + id);
        }
      }
    }
  }

  private record Tracked(String id, String state, boolean noticed, String category, boolean hasMain) {}

  static String readActiveQuestSnapshot(Connection db, long character, List<QuestDao.Active> active,
      List<String> notices, String main) throws SQLException {
    var tracked = trackedQuests(db, character);
    if (tracked.isEmpty()) {
      return main;
    }
    var objectives = objectivesByQuest(db, character);
    var counters = countersByQuest(db, character);
    for (var quest : tracked) {
      String id = quest.id();
      active.add(new QuestDao.Active(id, quest.state(), List.copyOf(objectives.getOrDefault(id, List.of())),
          List.copyOf(counters.getOrDefault(id, List.of()))));
      if (quest.noticed() && !"MAIN".equals(quest.category()) && notices.size() < 8) {
        notices.add(id);
      }
      if (main.isEmpty() && quest.hasMain()) {
        main = id;
      }
    }
    return main;
  }

  private static List<Tracked> trackedQuests(Connection db, long character) throws SQLException {
    // Notice eligibility uses the preferred definition. Main-quest ordering deliberately sees any version.
    String sql = """
        SELECT q.quest_id,q.state,q.on_notice,
               (SELECT d.Category FROM Quest d WHERE d.Id=(q.quest_id||'')
                 ORDER BY CASE WHEN d.src_file='Quest/Quest_CN.xml' THEN 0
                               WHEN d.src_file='Quest/Quest.xml' THEN 1 ELSE 2 END,d.row_id LIMIT 1),
               EXISTS(SELECT 1 FROM Quest d WHERE d.Id=q.quest_id AND d.Category='MAIN') AS has_main
          FROM character_quest q WHERE q.character_id=? AND q.state IN ('ACCEPTED','COMPLETABLE')
         ORDER BY has_main DESC,COALESCE(q.notice_order,2147483647),q.quest_id
        """;
    var tracked = new ArrayList<Tracked>();
    try (var read = db.prepareStatement(sql)) {
      read.setLong(1, character);
      try (var rows = read.executeQuery()) {
        while (rows.next()) {
          tracked.add(new Tracked(rows.getString(1), rows.getString(2), rows.getInt(3) != 0,
              rows.getString(4), rows.getBoolean(5)));
        }
      }
    }
    return tracked;
  }

  // Group by the original active ID, not a stored detail's spelling. A legacy detail key can compare NOCASE.
  private static Map<String, List<QuestDao.Objective>> objectivesByQuest(Connection db, long character)
      throws SQLException {
    String sql = """
        SELECT q.quest_id,d.condition_type,d.condition_key,d.required_count,d.remaining_count,d.approved_stages
          FROM character_quest q JOIN character_quest_objective d
            ON d.character_id=q.character_id AND d.quest_id=(q.quest_id||'')
         WHERE q.character_id=? AND q.state IN ('ACCEPTED','COMPLETABLE')
         ORDER BY q.quest_id COLLATE BINARY,d.condition_type,d.condition_key
        """;
    var result = new HashMap<String, List<QuestDao.Objective>>();
    try (var read = db.prepareStatement(sql)) {
      read.setLong(1, character);
      try (var rows = read.executeQuery()) {
        while (rows.next()) {
          var value = new QuestDao.Objective(rows.getString(2), rows.getString(3),
              rows.getInt(4), rows.getInt(5), rows.getString(6));
          result.computeIfAbsent(rows.getString(1), id -> new ArrayList<>()).add(value);
        }
      }
    }
    return result;
  }

  private static Map<String, List<QuestDao.StageObjective>> countersByQuest(Connection db, long character)
      throws SQLException {
    String sql = """
        SELECT q.quest_id,d.target,MAX(CASE WHEN d.kind IN ('CLEAR','CLEAR_ALL_SECTOR') THEN d.remaining_count ELSE 0 END),
               MAX(CASE WHEN d.kind='ENTER' THEN d.remaining_count ELSE 0 END)
          FROM character_quest q JOIN character_quest_counter d
            ON d.character_id=q.character_id AND d.quest_id=(q.quest_id||'')
         WHERE q.character_id=? AND q.state IN ('ACCEPTED','COMPLETABLE')
           AND d.remaining_count>0 AND d.kind NOT IN ('CHAINS','SUMMON') AND d.target<>'*'
         GROUP BY q.quest_id COLLATE BINARY,d.target
         ORDER BY q.quest_id COLLATE BINARY,d.target
        """;
    var result = new HashMap<String, List<QuestDao.StageObjective>>();
    try (var read = db.prepareStatement(sql)) {
      read.setLong(1, character);
      try (var rows = read.executeQuery()) {
        while (rows.next()) {
          var count = new QuestDao.StageObjective(rows.getString(2), rows.getInt(3), rows.getInt(4));
          result.computeIfAbsent(rows.getString(1), id -> new ArrayList<>()).add(count);
        }
      }
    }
    return result;
  }

  static void readCompletedQuestSnapshot(
      Connection connection, long owner, List<QuestDao.Completed> completed) throws SQLException {
    completed.addAll(CompletedQuestHistory.read(connection, owner));
  }

  static String latestCompletedMainQuest(
      Connection connection, long snapshotId, String fallback) throws java.sql.SQLException {
    try (PreparedStatement currentFindCharacterQuestHistory =
        connection.prepareStatement(
            "SELECT h.quest_id FROM character_quest_history h JOIN quest_rule_definition d ON"
                + " d.quest_id=h.quest_id WHERE h.character_id=? AND d.category='MAIN' ORDER"
                + " BY COALESCE(h.completed_at,h.submitted_at,h.archived_at) DESC,h.rowid"
                + " DESC LIMIT 1")) {
      currentFindCharacterQuestHistory.setLong(1, snapshotId);

      try (ResultSet rows5 = currentFindCharacterQuestHistory.executeQuery()) {
        if (rows5.next()) {
          return rows5.getString(1);
        }
      }
    }
    return fallback;
  }

  static String defaultOutstandingMainQuest(
      Connection connection, long snapshotId, String fallback) throws java.sql.SQLException {
    try (PreparedStatement findGameCharacter =
        connection.prepareStatement(
            "SELECT ci.DefaultQuest FROM game_character ch JOIN ClassInfo ci ON"
                + " CAST(ci.ClassType AS INTEGER)=ch.class_id WHERE ch.id=? AND"
                + " ci.DefaultQuest IS NOT NULL AND ci.DefaultQuest<>'' AND NOT EXISTS(SELECT"
                + " 1 FROM character_quest_history h WHERE h.character_id=ch.id AND"
                + " h.quest_id=ci.DefaultQuest) AND NOT EXISTS(SELECT 1 FROM character_quest"
                + " q WHERE q.character_id=ch.id AND q.quest_id=ci.DefaultQuest AND"
                + " q.state='COMPLETED') LIMIT 1")) {
      findGameCharacter.setLong(1, snapshotId);

      try (ResultSet rows6 = findGameCharacter.executeQuery()) {
        if (rows6.next()) {
          return rows6.getString(1);
        }
      }
    }
    return fallback;
  }
}
