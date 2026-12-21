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
import java.util.HashSet;
import java.util.List;

final class QuestHistorySnapshot {
  static QuestDao.Snapshot snapshot(QuestDao owner, long snapshotId) {
    ArrayList entries = new ArrayList();
    ArrayList currentEntries = new ArrayList();
    ArrayList localEntries = new ArrayList();
    String text = "";

    try (Connection connection = owner.db.open();
        Statement read = connection.createStatement()) {
      QuestDao.Snapshot currentSnapshot;

      read.execute("BEGIN"); // read-only snapshot: no write reservation

      text = readActiveQuestSnapshot(owner, connection, snapshotId, entries, currentEntries, text);

      readCompletedQuestSnapshot(connection, snapshotId, localEntries);

      if (text.isEmpty()) {
        text = latestCompletedMainQuest(connection, snapshotId, text);
      }

      if (text.isEmpty()) {
        text = defaultOutstandingMainQuest(connection, snapshotId, text);
      }

      read.execute("COMMIT");
      currentSnapshot =
          new QuestDao.Snapshot(
              List.copyOf(entries), List.copyOf(currentEntries), List.copyOf(localEntries), text);

      return currentSnapshot;
    } catch (Exception failure) {
      throw new IllegalStateException("Read quest snapshot failed", failure);
    }
  }

  static void replaceNoticeList(QuestDao owner, long replaceNoticeListId, List<String> entries) {
    if (!(entries.size() <= 8 && new HashSet(entries).size() == entries.size())) {
      throw new IllegalArgumentException("Invalid quest notice list");
    }

    try (Connection connection = owner.db.open();
        Statement tx = connection.createStatement()) {
      tx.execute("BEGIN IMMEDIATE");

      try {
        try (PreparedStatement updateCharacterQuest =
            connection.prepareStatement(
                "UPDATE character_quest SET on_notice=0,notice_order=NULL WHERE"
                    + " character_id=?")) {
          updateCharacterQuest.setLong(1, replaceNoticeListId);
          updateCharacterQuest.executeUpdate();
        }

        markNoticedQuests(owner, entries, connection, replaceNoticeListId);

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

  static void markNoticedQuests(QuestDao owner,
      List<String> entries, Connection connection, long replaceNoticeListId) throws Exception {
    for (int index = 0; index < entries.size(); index++) {
      try (PreparedStatement currentUpdateCharacterQuest =
          connection.prepareStatement(
              "UPDATE character_quest SET on_notice=1,notice_order=? WHERE character_id=? AND"
                  + " quest_id=? AND state IN ('ACCEPTED','COMPLETABLE')")) {
        currentUpdateCharacterQuest.setInt(1, index);
        currentUpdateCharacterQuest.setLong(2, replaceNoticeListId);
        currentUpdateCharacterQuest.setString(3, (String) entries.get(index));
        if (currentUpdateCharacterQuest.executeUpdate() != 1) {
          throw new IllegalArgumentException(
              "Inactive notice quest: " + (String) entries.get(index));
        }
      }
    }
  }

  static List<QuestDao.Objective> readSnapshotObjectives(
      Connection connection, long snapshotId, String currentText) throws Exception {
    ArrayList entries2 = new ArrayList();

    try (PreparedStatement findCharacterQuestObjective =
        connection.prepareStatement(
            "SELECT"
                + " condition_type,condition_key,required_count,remaining_count,approved_stages"
                + " FROM character_quest_objective WHERE character_id=? AND quest_id=?"
                + " ORDER BY condition_type,condition_key")) {
      findCharacterQuestObjective.setLong(1, snapshotId);
      findCharacterQuestObjective.setString(2, currentText);

      try (ResultSet localRows = findCharacterQuestObjective.executeQuery()) {
        while (localRows.next()) {
          entries2.add(
              new QuestDao.Objective(
                  localRows.getString(1),
                  localRows.getString(2),
                  localRows.getInt(3),
                  localRows.getInt(4),
                  localRows.getString(5)));
        }
      }
    }

    return entries2;
  }

  static List<QuestDao.StageObjective> readSnapshotStageObjectives(
      Connection connection, long snapshotId, String currentText) throws Exception {
    ArrayList entries3 = new ArrayList();

    try (PreparedStatement findCharacterQuestCounter =
        connection.prepareStatement(
            "SELECT target,MAX(CASE WHEN kind='CLEAR' THEN remaining_count ELSE 0"
                + " END),MAX(CASE WHEN kind='ENTER' THEN remaining_count ELSE 0 END) FROM"
                + " character_quest_counter WHERE character_id=? AND quest_id=? AND"
                + " remaining_count>0 AND kind<>'CHAINS' AND target<>'*' GROUP BY target ORDER BY target")) {
      findCharacterQuestCounter.setLong(1, snapshotId);
      findCharacterQuestCounter.setString(2, currentText);

      try (ResultSet rows2 = findCharacterQuestCounter.executeQuery()) {
        while (rows2.next()) {
          entries3.add(
              new QuestDao.StageObjective(rows2.getString(1), rows2.getInt(2), rows2.getInt(3)));
        }
      }
    }

    return entries3;
  }

  static boolean isSnapshotMainQuest(Connection connection, String currentText)
      throws Exception {
    try (PreparedStatement findQuest =
        connection.prepareStatement("SELECT 1 FROM Quest WHERE Id=? AND Category='MAIN' LIMIT 1")) {
      findQuest.setString(1, currentText);
      try (ResultSet rows3 = findQuest.executeQuery()) {
        return rows3.next();
      }
    }
  }

  static String readActiveQuestSnapshot(QuestDao owner,
      Connection connection,
      long snapshotId,
      ArrayList entries,
      ArrayList currentEntries,
      String text)
      throws Exception {
    try (PreparedStatement findCharacterQuest =
        connection.prepareStatement(
            "SELECT quest_id,state,on_notice FROM character_quest WHERE character_id=? AND"
                + " state IN ('ACCEPTED','COMPLETABLE') ORDER BY CASE WHEN EXISTS (SELECT 1"
                + " FROM Quest d WHERE d.Id=quest_id AND d.Category='MAIN') THEN 0 ELSE 1 END,"
                + " COALESCE(notice_order,2147483647),quest_id")) {
      findCharacterQuest.setLong(1, snapshotId);

      try (ResultSet currentRows = findCharacterQuest.executeQuery()) {
        while (currentRows.next()) {
          String currentText = currentRows.getString(1);
          var entries2 = readSnapshotObjectives(connection, snapshotId, currentText);
          var entries3 = readSnapshotStageObjectives(connection, snapshotId, currentText);
          entries.add(
              new QuestDao.Active(
                  currentText,
                  currentRows.getString(2),
                  List.copyOf(entries2),
                  List.copyOf(entries3)));
          QuestDao.Def def = QuestDefinitionStore.definition(owner, currentText);
          boolean enabled = def != null && "MAIN".equals(def.category());
          if (currentRows.getInt(3) != 0 && !enabled && currentEntries.size() < 8) {
            currentEntries.add(currentText);
          }

          if (text.isEmpty() && isSnapshotMainQuest(connection, currentText)) {
            text = currentText;
          }
        }
      }
    }
    return text;
  }

  static void readCompletedQuestSnapshot(
      Connection connection, long owner, List<QuestDao.Completed> completed) throws SQLException {
    // A historical snapshot and a stale COMPLETED projection can have different timestamps.
    // Prefer the archived row by quest identity, not UNION over the (id, time) pair.
    String sql = """
        SELECT h.quest_id, COALESCE(h.completed_at,h.submitted_at,h.archived_at)
          FROM character_quest_history h WHERE h.character_id=?
        UNION ALL
        SELECT a.quest_id, a.completed_at FROM character_quest a
         WHERE a.character_id=? AND a.state='COMPLETED' AND NOT EXISTS (
           SELECT 1 FROM character_quest_history h
            WHERE h.character_id=a.character_id AND h.quest_id=a.quest_id)
        ORDER BY 1
        """;
    try (var find = connection.prepareStatement(sql)) {
      find.setLong(1, owner);
      find.setLong(2, owner);
      try (var rows = find.executeQuery()) {
        while (rows.next()) {
          String raw = rows.getString(2);
          Instant stamp = raw == null ? Instant.EPOCH
              : LocalDateTime.parse(raw.replace(' ', 'T')).toInstant(ZoneOffset.UTC);
          completed.add(new QuestDao.Completed(rows.getString(1), stamp));
        }
      }
    }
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
