// 【模块职责】读取 NPC、关卡与原版任务定义和接取条件。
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

final class QuestDefinitionStore {
  static List<String> acceptQuestsOfNpc(QuestDao owner, String acceptQuestsOfNpcKey) {
    ArrayList entries = new ArrayList();
    if (!(acceptQuestsOfNpcKey != null && !acceptQuestsOfNpcKey.isBlank())) {
      return entries;
    }

    try (Connection connection = owner.db.open();
        PreparedStatement findQuest =
            connection.prepareStatement(
                "SELECT DISTINCT Id FROM Quest WHERE AcceptNpc = ? ORDER BY Id"); ) {

      findQuest.setString(1, acceptQuestsOfNpcKey);

      try (ResultSet currentRows = findQuest.executeQuery()) {
        while (currentRows.next()) {
          String text = currentRows.getString(1);
          if (text != null && !text.isBlank()) {
            entries.add(text);
          }
        }
      }

      return entries;
    } catch (Exception failure) {
      throw new IllegalStateException(
          "\u67e5 Quest.AcceptNpc \u5931\u8d25: " + acceptQuestsOfNpcKey, failure);
    }
  }

  static List<String> questsOfStage(QuestDao owner, String questsOfStageKey) {
    ArrayList entries = new ArrayList();
    if (!(questsOfStageKey != null && !questsOfStageKey.isBlank())) {
      return entries;
    }

    try (Connection connection = owner.db.open();
        PreparedStatement findQuest =
            connection.prepareStatement(
                "SELECT DISTINCT Id FROM Quest WHERE StageIds LIKE ? ORDER BY Id"); ) {

      findQuest.setString(1, "%" + questsOfStageKey + "%");

      try (ResultSet currentRows = findQuest.executeQuery()) {
        while (currentRows.next()) {
          String text = currentRows.getString(1);
          if (text != null && !text.isBlank()) {
            entries.add(text);
          }
        }
      }

      return entries;
    } catch (Exception failure) {
      throw new IllegalStateException(
          "\u67e5 Quest.StageIds \u5931\u8d25: " + questsOfStageKey, failure);
    }
  }

  static QuestDao.Def definition(QuestDao owner, String definitionKey) {
    if (definitionKey != null && !definitionKey.isBlank()) {
      try {
        QuestDao.Def def;
        try (Connection connection = owner.db.open();
            PreparedStatement findQuest =
                connection.prepareStatement(
                    "SELECT Id, AcceptNpc, CompleteNpc, StageIds, row_id, Category,"
                        + " CompleteCondition_MinimumDifficulty, AcceptCondition_Classes FROM Quest"
                        + " WHERE Id = ? ORDER BY CASE WHEN src_file='Quest/Quest_CN.xml' THEN 0"
                        + " WHEN src_file='Quest/Quest.xml' THEN 1 ELSE 2 END, row_id LIMIT 1"); ) {
          findQuest.setString(1, definitionKey);

          try (ResultSet currentRows = findQuest.executeQuery()) {
            def =
                currentRows.next()
                    ? new QuestDao.Def(
                        currentRows.getString(1),
                        currentRows.getString(2),
                        currentRows.getString(3),
                        currentRows.getString(4),
                        currentRows.getLong(5),
                        currentRows.getString(6),
                        currentRows.getString(7),
                        currentRows.getString(8))
                    : null;
          }
        }

        return def;
      } catch (Exception failure) {
        throw new IllegalStateException(
            "\u67e5 Quest \u5b9a\u4e49\u5931\u8d25: " + definitionKey, failure);
      }
    } else {
      return null;
    }
  }

  static String firstMainQuestId(QuestDao owner, String firstMainQuestIdKey) {
    String text =
        "SELECT t.Id FROM TutorialInfo t WHERE EXISTS (SELECT 1 FROM Quest q WHERE q.Id=t.Id AND"
            + " q.Category='MAIN')"
            + (firstMainQuestIdKey != null && !firstMainQuestIdKey.isBlank()
                ? " AND IFNULL(t.StageId,'')=?"
                : "")
            + " ORDER BY CAST(IFNULL(t._ordinal,'0') AS INTEGER), t.row_id LIMIT 1";

    try {
      String currentText;
      try (Connection connection = owner.db.open();
          PreparedStatement currentStatement = connection.prepareStatement(text); ) {
        if (firstMainQuestIdKey != null && !firstMainQuestIdKey.isBlank()) {
          currentStatement.setString(1, firstMainQuestIdKey);
        }

        try (ResultSet currentRows = currentStatement.executeQuery()) {
          currentText = currentRows.next() ? currentRows.getString(1) : null;
        }
      }

      return currentText;
    } catch (Exception failure) {
      throw new IllegalStateException(
          "\u67e5\u9996\u4e2a\u4e3b\u7ebf\u4efb\u52a1\u5931\u8d25: " + firstMainQuestIdKey,
          failure);
    }
  }

  static String managedMainQuestId(QuestDao owner, long managedMainQuestIdId) {
    try {
      String text;
      try (Connection connection = owner.db.open();
          PreparedStatement findCharacterQuest =
              connection.prepareStatement(
                  "SELECT cq.quest_id FROM character_quest cq JOIN Quest q ON q.Id=cq.quest_id"
                      + " WHERE cq.character_id=? AND cq.state IN ('ACCEPTED','COMPLETABLE') AND"
                      + " q.Category='MAIN' ORDER BY CASE WHEN q.src_file='Quest/Quest_CN.xml' THEN"
                      + " 0 WHEN q.src_file='Quest/Quest.xml' THEN 1 ELSE 2 END, q.row_id"
                      + " LIMIT 1"); ) {
        findCharacterQuest.setLong(1, managedMainQuestIdId);

        try (ResultSet currentRows = findCharacterQuest.executeQuery()) {
          text = currentRows.next() ? currentRows.getString(1) : null;
        }
      }

      return text;
    } catch (Exception failure) {
      throw new IllegalStateException(
          "\u67e5\u53d7\u7ba1\u63a7\u4e3b\u7ebf\u5931\u8d25: " + managedMainQuestIdId, failure);
    }
  }

  static List<String> allQuestIds(QuestDao owner) {
    ArrayList entries = new ArrayList();

    try {
      try (Connection connection = owner.db.open();
          PreparedStatement findQuest =
              connection.prepareStatement("SELECT DISTINCT Id FROM Quest ORDER BY Id");
          ResultSet currentRows = findQuest.executeQuery(); ) {
        while (currentRows.next()) {
          entries.add(currentRows.getString(1));
        }
      }

      return entries;
    } catch (Exception failure) {
      throw new IllegalStateException("\u8bfb Quest \u5168\u8868 id \u5931\u8d25", failure);
    }
  }

  static List<String> questsPrecedingOf(QuestDao owner, String questsPrecedingOfKey) {
    ArrayList entries = new ArrayList();
    if (!(questsPrecedingOfKey != null && !questsPrecedingOfKey.isBlank())) {
      return entries;
    }

    try {
      try (Connection connection = owner.db.open();
          PreparedStatement findQuest =
              connection.prepareStatement(
                  "SELECT Id FROM Quest WHERE IFNULL(AcceptCondition_PrecedingQuests,'') LIKE ?"
                      + " ORDER BY row_id"); ) {
        findQuest.setString(1, "%" + questsPrecedingOfKey + "%");

        try (ResultSet currentRows = findQuest.executeQuery()) {
          while (currentRows.next()) {
            entries.add(currentRows.getString(1));
          }
        }
      }

      return entries;
    } catch (Exception failure) {
      throw new IllegalStateException(
          "\u8bfb\u524d\u7f6e\u5173\u8054\u4efb\u52a1\u5931\u8d25: " + questsPrecedingOfKey,
          failure);
    }
  }

  static QuestDao.AcceptCondition acceptCondition(QuestDao owner, String acceptConditionKey) {
    try (Connection connection = owner.db.open();
        PreparedStatement findQuest =
            connection.prepareStatement(
                "SELECT AcceptCondition_Level, AcceptCondition_PrecedingQuests FROM Quest WHERE"
                    + " Id = ? ORDER BY CASE WHEN src_file='Quest/Quest_CN.xml' THEN 0 WHEN"
                    + " src_file='Quest/Quest.xml' THEN 1 ELSE 2 END, row_id LIMIT 1"); ) {
      QuestDao.AcceptCondition currentAcceptCondition;

      findQuest.setString(1, acceptConditionKey);

      try (ResultSet currentRows = findQuest.executeQuery()) {
        if (!currentRows.next()) {
          return null;
        }

        currentAcceptCondition = decodeAcceptCondition(currentRows);
      }

      return currentAcceptCondition;
    } catch (Exception localFailure) {
      throw new IllegalStateException(
          "\u8bfb Quest \u53ef\u63a5\u6761\u4ef6\u5931\u8d25: " + acceptConditionKey, localFailure);
    }
  }

  static QuestDao.Segment frameSegment(QuestDao owner, String frameSegmentKey, String inputFrameSegmentKey) {
    if (frameSegmentKey != null && !frameSegmentKey.isBlank() && inputFrameSegmentKey != null) {
      try {
        QuestDao.Segment segment;
        try (Connection connection = owner.db.open();
            PreparedStatement findQuestFrameSegment =
                connection.prepareStatement(
                    "SELECT frame_lo, frame_hi FROM quest_frame_segment WHERE quest_id = ? AND kind"
                        + " = ?"); ) {
          findQuestFrameSegment.setString(1, frameSegmentKey);
          findQuestFrameSegment.setString(2, inputFrameSegmentKey);

          try (ResultSet currentRows = findQuestFrameSegment.executeQuery()) {
            segment =
                currentRows.next()
                    ? new QuestDao.Segment(currentRows.getInt(1), currentRows.getInt(2))
                    : null;
          }
        }

        return segment;
      } catch (Exception failure) {
        throw new IllegalStateException(
            "\u8bfb quest_frame_segment \u5931\u8d25: "
                + frameSegmentKey
                + "/"
                + inputFrameSegmentKey,
            failure);
      }
    } else {
      return null;
    }
  }

  static String questOfferedByAny(QuestDao owner, List<String> entries) {
    if (entries != null && !entries.isEmpty()) {
      for (String text : entries) {
        List currentEntries = acceptQuestsOfNpc(owner, text);
        if (!currentEntries.isEmpty()) {
          return (String) currentEntries.get(0);
        }
      }

      return null;
    } else {
      return null;
    }
  }

  static Integer optionalLevelBound(String text) {
    try {
      return Integer.valueOf(text.trim());
    } catch (NumberFormatException malformed) {
      return null;
    }
  }

  static QuestDao.AcceptCondition decodeAcceptCondition(ResultSet currentRows)
      throws java.sql.SQLException {
    Integer number = null;
    Integer currentNumber = null;
    String text = currentRows.getString(1);
    if (text != null && text.indexOf(40) >= 0) {
      String currentText = text.substring(text.indexOf(40) + 1, text.lastIndexOf(41));
      String[] split = currentText.split(",");
      if (split.length >= 2) {
        number = optionalLevelBound(split[0]);
        currentNumber = optionalLevelBound(split[1]);
      }
    }

    return new QuestDao.AcceptCondition(
        number, currentNumber, currentRows.getString(2) == null ? "" : currentRows.getString(2));
  }
}
