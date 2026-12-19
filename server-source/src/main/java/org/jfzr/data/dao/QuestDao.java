/*
 * 【模块职责】读取任务定义和旧进度；未经确认的召唤、关卡或旧目标类型不发货。
 * 【上游入口与下游输出】QuestSync 调用本类读 Quest、NpcCondition 和 character_quest 系列表。
 * 【线程模型与不变量】使用既有事务边界；普通击杀只更新已核实的 ID 目标，保留受限关卡及旧冲突行。
 * 【安全修改指南（供人类与轻量 AI 阅读）】变更条件时跑 QuestSummonRegression 和同包交付回归，不猜空值。
 */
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
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;
import org.jfzr.data.Database;
import org.jfzr.world.quest.QuestNpcScope;
import org.jfzr.world.quest.QuestSummonRequirement;

public final class QuestDao {
  public static final String AVAILABLE = "AVAILABLE";
  public static final String ACCEPTED = "ACCEPTED";
  public static final String COMPLETABLE = "COMPLETABLE";
  public static final String COMPLETED = "COMPLETED";
  public static final String GIVEN_UP = "GIVEN_UP";
  private final Database db;
  private final Map<String, String> popNpcCache = new ConcurrentHashMap<>();

  /** Rollback is the default on every exceptional exit, including a statement closing early. */
  private static final class Write implements AutoCloseable {
    private final Statement statement;
    private boolean committed;

    Write(Connection connection) throws java.sql.SQLException {
      statement = connection.createStatement();
      try {
        statement.execute("BEGIN IMMEDIATE");
      } catch (java.sql.SQLException sqlFailure) {
        statement.close();
        throw sqlFailure;
      }
    }

    void commit() throws java.sql.SQLException {
      statement.execute("COMMIT");
      committed = true;
    }

    public void close() throws java.sql.SQLException {
      try {
        if (!committed) {
          statement.execute("ROLLBACK");
        }
      } finally {
        statement.close();
      }
    }
  }

  public QuestDao(Database inputDb) {
    this.db = inputDb;
    this.ensureSchema();
  }

  public List<String> acceptQuestsOfNpc(String acceptQuestsOfNpcKey) {
    ArrayList entries = new ArrayList();
    if (!(acceptQuestsOfNpcKey != null && !acceptQuestsOfNpcKey.isBlank())) {
      return entries;
    }

    try (Connection connection = this.db.open();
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

  public List<String> questsOfStage(String questsOfStageKey) {
    ArrayList entries = new ArrayList();
    if (!(questsOfStageKey != null && !questsOfStageKey.isBlank())) {
      return entries;
    }

    try (Connection connection = this.db.open();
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

  public QuestDao.Def definition(String definitionKey) {
    if (definitionKey != null && !definitionKey.isBlank()) {
      try {
        QuestDao.Def def;
        try (Connection connection = this.db.open();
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

  public String stateOf(long stateOfId, String stateOfKey) {
    try {
      String text;
      try (Connection connection = this.db.open();
          PreparedStatement findCharacterQuest =
              connection.prepareStatement(
                  "SELECT state FROM character_quest WHERE character_id = ? AND quest_id = ?"); ) {
        findCharacterQuest.setLong(1, stateOfId);
        findCharacterQuest.setString(2, stateOfKey);

        try (ResultSet currentRows = findCharacterQuest.executeQuery()) {
          text = currentRows.next() ? currentRows.getString(1) : null;
        }
      }

      return text;
    } catch (Exception failure) {
      throw new IllegalStateException(
          "\u8bfb character_quest \u5931\u8d25: " + stateOfId + "/" + stateOfKey, failure);
    }
  }

  public void upsert(
      long upsertId,
      String upsertKey,
      String inputUpsertKey,
      Integer number,
      String localUpsertKey) {
    try (Connection connection = this.db.open();
        Write tx = new Write(connection);
        PreparedStatement insertCharacterQuest =
            connection.prepareStatement(
                "INSERT INTO character_quest(character_id, quest_id, state, state_num, source,"
                    + " accepted_at, completed_at, updated_at) VALUES(?,?,?,?,?,  CASE WHEN ? ="
                    + " 'ACCEPTED' THEN CURRENT_TIMESTAMP ELSE NULL END,  CASE WHEN ? = 'COMPLETED'"
                    + " THEN CURRENT_TIMESTAMP ELSE NULL END,  CURRENT_TIMESTAMP) ON"
                    + " CONFLICT(character_id, quest_id) DO UPDATE SET state = excluded.state,"
                    + " state_num = excluded.state_num, source = excluded.source, accepted_at ="
                    + " COALESCE(character_quest.accepted_at, excluded.accepted_at), completed_at ="
                    + " COALESCE(character_quest.completed_at, excluded.completed_at), updated_at ="
                    + " CURRENT_TIMESTAMP"); ) {
      insertCharacterQuest.setLong(1, upsertId);
      insertCharacterQuest.setString(2, upsertKey);
      insertCharacterQuest.setString(3, inputUpsertKey);
      if (number == null) {
        insertCharacterQuest.setNull(4, 4);
      } else {
        insertCharacterQuest.setInt(4, number);
      }

      insertCharacterQuest.setString(5, localUpsertKey);
      insertCharacterQuest.setString(6, inputUpsertKey);
      insertCharacterQuest.setString(7, inputUpsertKey);
      insertCharacterQuest.executeUpdate();
      tx.commit();
    } catch (Exception failure) {
      throw new IllegalStateException(
          "\u5199 character_quest \u5931\u8d25: " + upsertId + "/" + upsertKey, failure);
    }
  }

  public String firstMainQuestId(String firstMainQuestIdKey) {
    String text =
        "SELECT t.Id FROM TutorialInfo t WHERE EXISTS (SELECT 1 FROM Quest q WHERE q.Id=t.Id AND"
            + " q.Category='MAIN')"
            + (firstMainQuestIdKey != null && !firstMainQuestIdKey.isBlank()
                ? " AND IFNULL(t.StageId,'')=?"
                : "")
            + " ORDER BY CAST(IFNULL(t._ordinal,'0') AS INTEGER), t.row_id LIMIT 1";

    try {
      String currentText;
      try (Connection connection = this.db.open();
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

  public String managedMainQuestId(long managedMainQuestIdId) {
    try {
      String text;
      try (Connection connection = this.db.open();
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

  public List<String> allQuestIds() {
    ArrayList entries = new ArrayList();

    try {
      try (Connection connection = this.db.open();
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

  public List<String> questsPrecedingOf(String questsPrecedingOfKey) {
    ArrayList entries = new ArrayList();
    if (!(questsPrecedingOfKey != null && !questsPrecedingOfKey.isBlank())) {
      return entries;
    }

    try {
      try (Connection connection = this.db.open();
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

  public int registerAvailable(
      long registerAvailableId, int registerAvailableIndex, List<String> entries) {
    return entries != null && !entries.isEmpty()
        ? new QuestRuntimeDao(this.db).registerAvailable(registerAvailableId, entries)
        : 0;
  }

  private static List<String> tokens(String tokensKey) {
    ArrayList entries = new ArrayList();
    if (tokensKey != null && !tokensKey.isBlank()) {
      for (String text : tokensKey.split("[|,]")) {
        String currentText = text.trim();
        if (!currentText.isEmpty()) {
          entries.add(currentText);
        }
      }

      return entries;
    } else {
      return entries;
    }
  }

  public boolean markAvailableIfAbsent(
      long markAvailableIfAbsentId,
      String markAvailableIfAbsentKey,
      int markAvailableIfAbsentIndex,
      String inputMarkAvailableIfAbsentKey) {
    try {
      boolean enabled;
      try (Connection connection = this.db.open();
          Write tx = new Write(connection);
          PreparedStatement insertCharacterQuest =
              connection.prepareStatement(
                  "INSERT OR IGNORE INTO character_quest(character_id, quest_id, state, state_num,"
                      + " progress, source, on_notice) VALUES(?,?,?,?,'',?,0)"); ) {
        insertCharacterQuest.setLong(1, markAvailableIfAbsentId);
        insertCharacterQuest.setString(2, markAvailableIfAbsentKey);
        insertCharacterQuest.setString(3, "AVAILABLE");
        insertCharacterQuest.setInt(4, markAvailableIfAbsentIndex);
        insertCharacterQuest.setString(5, inputMarkAvailableIfAbsentKey);
        enabled = insertCharacterQuest.executeUpdate() > 0;
        tx.commit();
      }

      return enabled;
    } catch (Exception failure) {
      throw new IllegalStateException(
          "\u767b\u8bb0 AVAILABLE \u5931\u8d25: "
              + markAvailableIfAbsentId
              + "/"
              + markAvailableIfAbsentKey,
          failure);
    }
  }

  public boolean giveUp(long giveUpId, String giveUpKey) {
    try {
      boolean enabled;
      try (Connection connection = this.db.open();
          Write tx = new Write(connection);
          PreparedStatement updateCharacterQuest =
              connection.prepareStatement(
                  "UPDATE character_quest SET state=?, on_notice=0, notice_order=NULL,"
                      + " updated_at=CURRENT_TIMESTAMP WHERE character_id=? AND quest_id=? AND"
                      + " state IN ('ACCEPTED','COMPLETABLE')"); ) {
        updateCharacterQuest.setString(1, "AVAILABLE");
        updateCharacterQuest.setLong(2, giveUpId);
        updateCharacterQuest.setString(3, giveUpKey);
        boolean currentEnabled = updateCharacterQuest.executeUpdate() > 0;
        if (currentEnabled) {
          try (PreparedStatement deleteCharacterQuestObjective =
              connection.prepareStatement(
                  "DELETE FROM character_quest_objective WHERE character_id=? AND quest_id=?")) {
            deleteCharacterQuestObjective.setLong(1, giveUpId);
            deleteCharacterQuestObjective.setString(2, giveUpKey);
            deleteCharacterQuestObjective.executeUpdate();
          }
        }

        enabled = currentEnabled;
        tx.commit();
      }

      return enabled;
    } catch (Exception failure) {
      throw new IllegalStateException(
          "\u653e\u5f03\u4efb\u52a1\u5931\u8d25: " + giveUpId + "/" + giveUpKey, failure);
    }
  }

  public void archiveCompleted(
      long archiveCompletedId,
      String archiveCompletedKey,
      String inputArchiveCompletedKey,
      String localArchiveCompletedKey) {
    try (Connection connection = this.db.open();
        Statement tx = connection.createStatement()) {
      tx.execute("BEGIN IMMEDIATE");

      try {
        try (PreparedStatement insertCharacterQuestHistory =
            connection.prepareStatement(
                "INSERT OR REPLACE INTO character_quest_history(character_id, quest_id, state,"
                    + " reward, accepted_at, completed_at, submitted_at, source, archived_at)"
                    + " VALUES(?,?,'COMPLETED',?,  (SELECT accepted_at FROM character_quest WHERE"
                    + " character_id=? AND quest_id=?),  COALESCE((SELECT completed_at FROM"
                    + " character_quest WHERE character_id=? AND quest_id=?), CURRENT_TIMESTAMP), "
                    + " CURRENT_TIMESTAMP, ?, CURRENT_TIMESTAMP)")) {
          insertCharacterQuestHistory.setLong(1, archiveCompletedId);
          insertCharacterQuestHistory.setString(2, archiveCompletedKey);
          insertCharacterQuestHistory.setString(3, inputArchiveCompletedKey);
          insertCharacterQuestHistory.setLong(4, archiveCompletedId);
          insertCharacterQuestHistory.setString(5, archiveCompletedKey);
          insertCharacterQuestHistory.setLong(6, archiveCompletedId);
          insertCharacterQuestHistory.setString(7, archiveCompletedKey);
          insertCharacterQuestHistory.setString(8, localArchiveCompletedKey);
          insertCharacterQuestHistory.executeUpdate();
        }

        try (PreparedStatement deleteCharacterQuest =
            connection.prepareStatement(
                "DELETE FROM character_quest WHERE character_id=? AND quest_id=?")) {
          deleteCharacterQuest.setLong(1, archiveCompletedId);
          deleteCharacterQuest.setString(2, archiveCompletedKey);
          deleteCharacterQuest.executeUpdate();
        }

        tx.execute("COMMIT");
      } catch (Exception failure) {
        TransactionRollback.statement(tx, failure);
        throw failure;
      }
    } catch (Exception currentFailure) {
      throw new IllegalStateException(
          "\u5f52\u6863\u4efb\u52a1\u5931\u8d25: " + archiveCompletedId + "/" + archiveCompletedKey,
          currentFailure);
    }
  }

  public List<String> completedHistory(long completedHistoryId) {
    ArrayList entries = new ArrayList();

    try {
      try (Connection connection = this.db.open();
          PreparedStatement findCharacterQuestHistory =
              connection.prepareStatement(
                  "SELECT quest_id FROM character_quest_history WHERE character_id=? ORDER BY"
                      + " quest_id"); ) {
        findCharacterQuestHistory.setLong(1, completedHistoryId);

        try (ResultSet currentRows = findCharacterQuestHistory.executeQuery()) {
          while (currentRows.next()) {
            entries.add(currentRows.getString(1));
          }
        }
      }

      return entries;
    } catch (Exception failure) {
      throw new IllegalStateException(
          "\u8bfb\u5b8c\u6210\u5386\u53f2\u5931\u8d25: " + completedHistoryId, failure);
    }
  }

  public List<String> noticeList(long noticeListId) {
    ArrayList entries = new ArrayList();

    try {
      try (Connection connection = this.db.open();
          PreparedStatement findCharacterQuest =
              connection.prepareStatement(
                  "SELECT quest_id FROM character_quest WHERE character_id=? AND on_notice<>0 AND"
                      + " state IN ('ACCEPTED','COMPLETABLE') ORDER BY COALESCE(notice_order, 0),"
                      + " quest_id"); ) {
        findCharacterQuest.setLong(1, noticeListId);

        try (ResultSet currentRows = findCharacterQuest.executeQuery()) {
          while (currentRows.next()) {
            entries.add(currentRows.getString(1));
          }
        }
      }

      return entries;
    } catch (Exception failure) {
      throw new IllegalStateException(
          "\u8bfb\u8ffd\u8e2a\u5217\u8868\u5931\u8d25: " + noticeListId, failure);
    }
  }

  public void setNotice(long setNoticeId, String setNoticeKey, boolean enabled, Integer number) {
    try (Connection connection = this.db.open();
        Write tx = new Write(connection);
        PreparedStatement updateCharacterQuest =
            connection.prepareStatement(
                "UPDATE character_quest SET on_notice=?, notice_order=?,"
                    + " updated_at=CURRENT_TIMESTAMP WHERE character_id=? AND quest_id=?"); ) {
      updateCharacterQuest.setInt(1, enabled ? 1 : 0);
      if (number == null) {
        updateCharacterQuest.setNull(2, 4);
      } else {
        updateCharacterQuest.setInt(2, number);
      }

      updateCharacterQuest.setLong(3, setNoticeId);
      updateCharacterQuest.setString(4, setNoticeKey);
      updateCharacterQuest.executeUpdate();
      tx.commit();
    } catch (Exception failure) {
      throw new IllegalStateException(
          "\u8bbe\u7f6e\u8ffd\u8e2a\u5931\u8d25: " + setNoticeId + "/" + setNoticeKey, failure);
    }
  }

  public String stateOrNull(long stateOrNullId, String stateOrNullKey) {
    return this.stateOf(stateOrNullId, stateOrNullKey);
  }

  public QuestDao.AcceptCondition acceptCondition(String acceptConditionKey) {
    try (Connection connection = this.db.open();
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

  public List<QuestDao.State> statesOf(long statesOfId) {
    ArrayList entries = new ArrayList();

    try {
      try (Connection connection = this.db.open();
          PreparedStatement findCharacterQuest =
              connection.prepareStatement(
                  "SELECT quest_id, state FROM character_quest WHERE character_id = ? AND state IN"
                      + " ('ACCEPTED','COMPLETABLE') ORDER BY quest_id"); ) {
        findCharacterQuest.setLong(1, statesOfId);

        try (ResultSet currentRows = findCharacterQuest.executeQuery()) {
          while (currentRows.next()) {
            entries.add(new QuestDao.State(currentRows.getString(1), currentRows.getString(2)));
          }
        }
      }

      return entries;
    } catch (Exception failure) {
      throw new IllegalStateException(
          "\u8bfb character_quest \u5931\u8d25: " + statesOfId, failure);
    }
  }

  public List<String> acceptedQuests(long acceptedQuestsId) {
    ArrayList entries = new ArrayList();

    try {
      try (Connection connection = this.db.open();
          PreparedStatement findCharacterQuest =
              connection.prepareStatement(
                  "SELECT quest_id FROM character_quest WHERE character_id = ? AND state IN"
                      + " ('ACCEPTED','COMPLETABLE') ORDER BY quest_id"); ) {
        findCharacterQuest.setLong(1, acceptedQuestsId);

        try (ResultSet currentRows = findCharacterQuest.executeQuery()) {
          while (currentRows.next()) {
            entries.add(currentRows.getString(1));
          }
        }
      }

      return entries;
    } catch (Exception failure) {
      throw new IllegalStateException(
          "\u8bfb\u5df2\u63a5\u53d6\u4efb\u52a1\u5931\u8d25: " + acceptedQuestsId, failure);
    }
  }

  public QuestDao.Segment frameSegment(String frameSegmentKey, String inputFrameSegmentKey) {
    if (frameSegmentKey != null && !frameSegmentKey.isBlank() && inputFrameSegmentKey != null) {
      try {
        QuestDao.Segment segment;
        try (Connection connection = this.db.open();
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

  public String questOfferedByAny(List<String> entries) {
    if (entries != null && !entries.isEmpty()) {
      for (String text : entries) {
        List currentEntries = this.acceptQuestsOfNpc(text);
        if (!currentEntries.isEmpty()) {
          return (String) currentEntries.get(0);
        }
      }

      return null;
    } else {
      return null;
    }
  }

  private void ensureSchema() {
    try (var connection = db.open();
        var currentStatement = connection.createStatement()) {
      var fields = questColumns(currentStatement);
      if (fields.contains("on_notice") && fields.contains("notice_order")) {
        return;
      }

      try (Write tx = new Write(connection)) {
        fields = questColumns(currentStatement); // recheck after acquiring the write lock
        if (!fields.contains("on_notice")) {
          currentStatement.executeUpdate(
              "ALTER TABLE character_quest ADD COLUMN on_notice INTEGER NOT NULL DEFAULT 0");
        }

        if (!fields.contains("notice_order")) {
          currentStatement.executeUpdate(
              "ALTER TABLE character_quest ADD COLUMN notice_order INTEGER");
        }

        tx.commit();
      }
    } catch (Exception failure) {
      throw new IllegalStateException("Quest schema migration failed", failure);
    }
  }

  private static java.util.Set<String> questColumns(Statement inputStatement)
      throws java.sql.SQLException {
    java.util.Set<String> fields = new java.util.HashSet<>();
    try (var rows = inputStatement.executeQuery("PRAGMA table_info(character_quest)")) {
      while (rows.next()) {
        fields.add(rows.getString("name"));
      }
    }
    return fields;
  }

  public String npcForPopInfo(
      String npcForPopInfoKey, String inputNpcForPopInfoKey, int npcForPopInfoIndex) {
    if (npcForPopInfoKey != null && inputNpcForPopInfoKey != null && npcForPopInfoIndex >= 0) {
      return this.popNpcCache.computeIfAbsent(
          npcForPopInfoKey + ":" + inputNpcForPopInfoKey + ":" + npcForPopInfoIndex,
          localNpcForPopInfoKey -> {
            try {
              String text;
              try (Connection connection = this.db.open();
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

  private static Optional<QuestSummonRequirement> summon(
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

  private static boolean unresolved(List<QuestDao.Objective> goals) {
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

  private static boolean unsafeAlias(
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

  public List<QuestDao.Objective> killConditions(QuestDao.Def def) {
    var entries = new ArrayList<QuestDao.Objective>();

    try (Connection connection = this.db.open();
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

  public boolean accept(long acceptId, QuestDao.Def def) {
    var entries = this.killConditions(def);
    if (unresolved(entries)) {
      return false;
    }

    try (Connection connection = this.db.open();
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

          this.insertObjectives(connection, acceptId, def.questId(), entries, false);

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

  private void insertObjectives(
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

  public void initializeObjectives(long initializeObjectivesId, String initializeObjectivesKey) {
    QuestDao.Def def = this.definition(initializeObjectivesKey);
    if (def != null) {
      var entries = this.killConditions(def);
      if (unresolved(entries)) {
        return;
      }

      try (Connection connection = this.db.open();
          Statement tx = connection.createStatement()) {
        tx.execute("BEGIN IMMEDIATE");

        try {
          String text =
              readStoredQuestState(connection, initializeObjectivesId, initializeObjectivesKey);

          boolean active = "ACCEPTED".equals(text) || "COMPLETABLE".equals(text);
          if (active && !unsafeAlias(connection, initializeObjectivesId, initializeObjectivesKey, entries)) {
            this.insertObjectives(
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

  private String readStoredQuestState(
      Connection connection, long initializeObjectivesId, String initializeObjectivesKey)
      throws Exception {
    String text = null;

    try (PreparedStatement findCharacterQuest =
        connection.prepareStatement(
            "SELECT state FROM character_quest WHERE character_id=? AND quest_id=?")) {
      findCharacterQuest.setLong(1, initializeObjectivesId);
      findCharacterQuest.setString(2, initializeObjectivesKey);

      try (ResultSet currentRows = findCharacterQuest.executeQuery()) {
        if (currentRows.next()) {
          text = currentRows.getString(1);
        }
      }
    }
    return text;
  }

  public QuestDao.Snapshot snapshot(long snapshotId) {
    ArrayList entries = new ArrayList();
    ArrayList currentEntries = new ArrayList();
    ArrayList localEntries = new ArrayList();
    String text = "";

    try (Connection connection = this.db.open();
        Statement read = connection.createStatement()) {
      QuestDao.Snapshot currentSnapshot;

      read.execute("BEGIN"); // read-only snapshot: no write reservation

      text = readActiveQuestSnapshot(connection, snapshotId, entries, currentEntries, text);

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

  public void replaceNoticeList(long replaceNoticeListId, List<String> entries) {
    if (!(entries.size() <= 8 && new HashSet(entries).size() == entries.size())) {
      throw new IllegalArgumentException("Invalid quest notice list");
    }

    try (Connection connection = this.db.open();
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

  private void markNoticedQuests(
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

  public boolean recordKill(
      long recordKillId,
      String recordKillKey,
      String inputRecordKillKey,
      String localRecordKillKey) {
    try (Connection connection = this.db.open();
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

  private static int decrementKill(Connection connection, long owner, String quest, String stage,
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

  public boolean submit(long submitId, String submitKey) {
    var definition = this.definition(submitKey);
    var objectives = definition == null ? List.<QuestDao.Objective>of() : killConditions(definition);
    if (unresolved(objectives)) {
      return false;
    }
    try (Connection connection = this.db.open();
        Statement tx = connection.createStatement()) {
      boolean enabled;

      tx.execute("BEGIN IMMEDIATE");

      try {
        if (unsafeAlias(connection, submitId, submitKey, objectives)) {
          tx.execute("ROLLBACK");
          return false;
        }
        int number;
        try (PreparedStatement insertCharacterQuestHistory =
            connection.prepareStatement(
                "INSERT OR IGNORE INTO"
                    + (" character_quest_history(character_id,quest_id,state,accepted_at,comple"
                        + "ted_at,submitted_at,source,quest_type)")
                    + " SELECT"
                    + " character_id,quest_id,'COMPLETED',accepted_at,CURRENT_TIMESTAMP,"
                    + "CURRENT_TIMESTAMP,'quest-submit-0x0138',(SELECT"
                    + " z.zh FROM Quest d LEFT JOIN quest_category_zh z ON z.category=d.Category"
                    + " WHERE d.Id=quest_id ORDER BY CASE WHEN d.src_file='Quest/Quest_CN.xml'"
                    + " THEN 0 WHEN d.src_file='Quest/Quest.xml' THEN 1 ELSE 2 END, d.row_id"
                    + " LIMIT 1) FROM character_quest WHERE character_id=? AND quest_id=? AND"
                    + " state='COMPLETABLE' AND EXISTS(SELECT 1 FROM character_quest_objective o"
                    + " WHERE o.character_id=? AND o.quest_id=?) AND NOT EXISTS(SELECT 1 FROM"
                    + " character_quest_objective o WHERE o.character_id=? AND o.quest_id=? AND"
                    + " o.remaining_count<>0)")) {
          insertCharacterQuestHistory.setLong(1, submitId);
          insertCharacterQuestHistory.setString(2, submitKey);
          insertCharacterQuestHistory.setLong(3, submitId);
          insertCharacterQuestHistory.setString(4, submitKey);
          insertCharacterQuestHistory.setLong(5, submitId);
          insertCharacterQuestHistory.setString(6, submitKey);
          number = insertCharacterQuestHistory.executeUpdate();
        }

        if (number > 0) {
          try (PreparedStatement deleteCharacterQuestObjective =
              connection.prepareStatement(
                  "DELETE FROM character_quest_objective WHERE character_id=? AND quest_id=?")) {
            deleteCharacterQuestObjective.setLong(1, submitId);
            deleteCharacterQuestObjective.setString(2, submitKey);
            deleteCharacterQuestObjective.executeUpdate();
          }

          try (PreparedStatement deleteCharacterQuest =
              connection.prepareStatement(
                  "DELETE FROM character_quest WHERE character_id=? AND quest_id=? AND"
                      + " state='COMPLETABLE'")) {
            deleteCharacterQuest.setLong(1, submitId);
            deleteCharacterQuest.setString(2, submitKey);
            deleteCharacterQuest.executeUpdate();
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
      throw new IllegalStateException("Submit quest failed", currentFailure);
    }
  }

  public static record AcceptCondition(Integer minLevel, Integer maxLevel, String preceding) {}

  public static record Active(
      String questId,
      String state,
      List<QuestDao.Objective> objectives,
      List<QuestDao.StageObjective> stages) {
    public Active(String text, String inputText, List<QuestDao.Objective> objectiveList) {
      this(text, inputText, objectiveList, List.of());
    }
  }

  public static record Completed(String questId, Instant completedAt) {}

  public static record Def(
      String questId,
      String acceptNpc,
      String completeNpc,
      String stageIds,
      long rowId,
      String category,
      String minimumDifficulty,
      String classes) {}

  public static record Objective(
      String type, String key, int required, int remaining, String approvedStages,
      QuestSummonRequirement summon) {
    public Objective(String type, String key, int required, int remaining, String approvedStages) {
      this(type, key, required, remaining, approvedStages, null);
    }

    private Objective(QuestSummonRequirement target) {
      this(null, null, target.count(), target.count(), target.approvedStage(), target);
    }
  }

  public static record Segment(int lo, int hi) {}

  public static record Snapshot(
      List<QuestDao.Active> active,
      List<String> notices,
      List<QuestDao.Completed> completed,
      String mainQuestId) {
    public List<QuestDao.State> states() {
      return this.active.stream()
          .map(inputActive -> new QuestDao.State(inputActive.questId(), inputActive.state()))
          .toList();
    }
  }

  public static record StageObjective(String stage, int clear, int enter) {}

  public static record State(String questId, String state) {}

  private static List<QuestDao.Objective> readSnapshotObjectives(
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

  private static List<QuestDao.StageObjective> readSnapshotStageObjectives(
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

  private static boolean isSnapshotMainQuest(Connection connection, String currentText)
      throws Exception {
    try (PreparedStatement findQuest =
        connection.prepareStatement("SELECT 1 FROM Quest WHERE Id=? AND Category='MAIN' LIMIT 1")) {
      findQuest.setString(1, currentText);
      try (ResultSet rows3 = findQuest.executeQuery()) {
        return rows3.next();
      }
    }
  }

  private static Integer optionalLevelBound(String text) {
    try {
      return Integer.valueOf(text.trim());
    } catch (NumberFormatException malformed) {
      return null;
    }
  }

  private static QuestDao.AcceptCondition decodeAcceptCondition(ResultSet currentRows)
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

  private String readActiveQuestSnapshot(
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
          QuestDao.Def def = this.definition(currentText);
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

  private static void readCompletedQuestSnapshot(
      Connection connection, long snapshotId, ArrayList localEntries) throws java.sql.SQLException {
    try (PreparedStatement findCharacterQuestHistory =
        connection.prepareStatement(
            "SELECT quest_id,COALESCE(completed_at,submitted_at,archived_at) FROM"
                + " character_quest_history WHERE character_id=? UNION SELECT"
                + " quest_id,completed_at FROM character_quest WHERE character_id=? AND"
                + " state='COMPLETED' ORDER BY quest_id")) {
      findCharacterQuestHistory.setLong(1, snapshotId);
      findCharacterQuestHistory.setLong(2, snapshotId);

      try (ResultSet rows4 = findCharacterQuestHistory.executeQuery()) {
        while (rows4.next()) {
          String localText = rows4.getString(2);
          Instant instant =
              localText == null
                  ? Instant.EPOCH
                  : LocalDateTime.parse(localText.replace(' ', 'T')).toInstant(ZoneOffset.UTC);
          localEntries.add(new QuestDao.Completed(rows4.getString(1), instant));
        }
      }
    }
  }

  private static String latestCompletedMainQuest(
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

  private static String defaultOutstandingMainQuest(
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
