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
  // The disjoint branches let SQLite seek single authorship IDs and visit only pipe-list rows.
  // An OR here can instead make the planner scan the entire catalog to satisfy its final ordering.
  static final String STAGE_MEMBERS = """
      SELECT DISTINCT Id FROM (
        SELECT Id FROM Quest WHERE instr(StageIds,'|')=0 AND StageIds=? COLLATE NOCASE
        UNION ALL
        SELECT Id FROM Quest WHERE instr(StageIds,'|')>0 AND ('|'||StageIds||'|') LIKE ? ESCAPE '!'
      ) ORDER BY Id
      """;
  static final String PREREQUISITE_MEMBERS = """
      SELECT Id FROM (
        SELECT row_id,Id FROM Quest WHERE instr(AcceptCondition_PrecedingQuests,'|')=0
          AND AcceptCondition_PrecedingQuests=? COLLATE NOCASE
        UNION ALL
        SELECT row_id,Id FROM Quest WHERE instr(AcceptCondition_PrecedingQuests,'|')>0
          AND ('|'||AcceptCondition_PrecedingQuests||'|') LIKE ? ESCAPE '!'
      ) ORDER BY row_id
      """;

  static List<String> acceptQuestsOfNpc(QuestDao owner, String npc) {
    String sql = "SELECT DISTINCT Id FROM Quest WHERE AcceptNpc=? ORDER BY Id";
    return playableIds(readIds(owner, sql, "查 Quest.AcceptNpc 失败: " + npc, npc));
  }

  static List<String> questsOfStage(QuestDao owner, String stage) {
    return playableIds(readMembers(owner, STAGE_MEMBERS, stage, "查 Quest.StageIds 失败: " + stage));
  }

  /** A vertical bar separates authored IDs. Literal punctuation in an ID is not a search pattern. */
  private static String memberPattern(String id) {
    if (id == null || id.isBlank() || id.indexOf('|') >= 0) {
      return null;
    }
    return "%|" + id.replace("!", "!!").replace("%", "!%").replace("_", "!_") + "|%";
  }

  private static List<String> readMembers(QuestDao owner, String sql, String id, String message) {
    String pattern = memberPattern(id);
    return pattern == null ? new ArrayList<>() : readIds(owner, sql, message, id, pattern);
  }

  private static List<String> readIds(QuestDao owner, String sql, String failureMessage, String... keys) {
    var ids = new ArrayList<String>();
    if (keys[0] == null || keys[0].isBlank()) {
      return ids;
    }
    try (var connection = owner.db.open(); var query = connection.prepareStatement(sql)) {
      for (int i = 0; i < keys.length; i++) {
        query.setString(i + 1, keys[i]);
      }
      try (var rows = query.executeQuery()) {
        while (rows.next()) {
          ids.add(rows.getString(1));
        }
      }
      return ids;
    } catch (Exception failure) {
      throw new IllegalStateException(failureMessage, failure);
    }
  }

  private static List<String> playableIds(List<String> ids) {
    ids.removeIf(id -> id == null || id.isBlank());
    return ids;
  }

  static QuestDao.Def definition(QuestDao owner, String questId) {
    if (questId == null || questId.isBlank()) {
      return null;
    }
    try (var connection = owner.db.open()) {
      return definition(connection, questId);
    } catch (Exception failure) {
      throw new IllegalStateException("查 Quest 定义失败: " + questId, failure);
    }
  }

  static QuestDao.Def definition(Connection connection, String questId) throws java.sql.SQLException {
    String sql = """
        SELECT Id, AcceptNpc, CompleteNpc, StageIds, row_id, Category,
               CompleteCondition_MinimumDifficulty, AcceptCondition_Classes
          FROM Quest WHERE Id=?
         ORDER BY CASE WHEN src_file='Quest/Quest_CN.xml' THEN 0
                       WHEN src_file='Quest/Quest.xml' THEN 1 ELSE 2 END, row_id LIMIT 1
        """;
    try (var query = connection.prepareStatement(sql)) {
      query.setString(1, questId);
      try (var row = query.executeQuery()) {
        if (!row.next()) {
          return null;
        }
        return new QuestDao.Def(row.getString(1), row.getString(2), row.getString(3),
            row.getString(4), row.getLong(5), row.getString(6), row.getString(7), row.getString(8));
      }
    }
  }

  static String firstMainQuestId(QuestDao owner, String stageId) {
    boolean byStage = stageId != null && !stageId.isBlank();
    String sql = "SELECT t.Id FROM TutorialInfo t WHERE EXISTS"
        + " (SELECT 1 FROM Quest q WHERE q.Id=t.Id AND q.Category='MAIN')"
        + (byStage ? " AND IFNULL(t.StageId,'')=?" : "")
        + " ORDER BY CAST(IFNULL(t._ordinal,'0') AS INTEGER), t.row_id LIMIT 1";
    try (var connection = owner.db.open(); var query = connection.prepareStatement(sql)) {
      if (byStage) {
        query.setString(1, stageId);
      }
      try (var row = query.executeQuery()) {
        return row.next() ? row.getString(1) : null;
      }
    } catch (Exception failure) {
      throw new IllegalStateException("查首个主线任务失败: " + stageId, failure);
    }
  }

  static String managedMainQuestId(QuestDao owner, long managedMainQuestIdId) {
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
    } catch (Exception failure) {
      throw new IllegalStateException(
          "\u67e5\u53d7\u7ba1\u63a7\u4e3b\u7ebf\u5931\u8d25: " + managedMainQuestIdId, failure);
    }
    return text;
  }

  static List<String> allQuestIds(QuestDao owner) {
    var entries = new ArrayList<String>();

    try (Connection connection = owner.db.open();
        PreparedStatement findQuest =
            connection.prepareStatement("SELECT DISTINCT Id FROM Quest ORDER BY Id");
        ResultSet currentRows = findQuest.executeQuery(); ) {
      while (currentRows.next()) {
        entries.add(currentRows.getString(1));
      }
    } catch (Exception failure) {
      throw new IllegalStateException("\u8bfb Quest \u5168\u8868 id \u5931\u8d25", failure);
    }
    return entries;
  }

  static List<String> questsPrecedingOf(QuestDao owner, String prerequisite) {
    // Historical definition rows keep their source order and duplicates.
    return readMembers(owner, PREREQUISITE_MEMBERS, prerequisite, "读前置关联任务失败: " + prerequisite);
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
      } catch (Exception failure) {
        throw new IllegalStateException(
            "\u8bfb quest_frame_segment \u5931\u8d25: "
                + frameSegmentKey
                + "/"
                + inputFrameSegmentKey,
            failure);
      }
      return segment;
    }
    return null;
  }

  static String questOfferedByAny(QuestDao owner, List<String> npcs) {
    if (npcs == null) {
      return null;
    }
    for (String npc : npcs) {
      var offers = acceptQuestsOfNpc(owner, npc);
      if (!offers.isEmpty()) {
        return offers.get(0);
      }
    }
    return null;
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
