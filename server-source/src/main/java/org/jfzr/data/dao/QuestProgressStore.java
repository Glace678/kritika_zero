// 【模块职责】在旧角色任务表记录接取状态、放弃、通知及已完成历史。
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
import java.util.Locale;
import org.jfzr.data.Database;
import org.jfzr.feature.WriteTxn;

final class QuestProgressStore {
  static String stateOf(QuestDao owner, long characterId, String questId) {
    try (Connection connection = owner.db.open()) {
      return readState(connection, characterId, questId, null);
    } catch (Exception failure) {
      throw new IllegalStateException("读 character_quest 失败: " + characterId + "/" + questId, failure);
    }
  }

  static void upsert(QuestDao owner,
      long upsertId,
      String upsertKey,
      String inputUpsertKey,
      Integer number,
      String localUpsertKey) {
    try (Connection connection = owner.db.open();
        WriteTxn tx = new WriteTxn(connection);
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

  static int registerAvailable(QuestDao owner,
      long registerAvailableId, int registerAvailableIndex, List<String> entries) {
    return entries != null && !entries.isEmpty()
        ? new QuestRuntimeDao(owner.db).registerAvailable(registerAvailableId, entries)
        : 0;
  }

  static boolean markAvailableIfAbsent(QuestDao owner,
      long markAvailableIfAbsentId,
      String markAvailableIfAbsentKey,
      int markAvailableIfAbsentIndex,
      String inputMarkAvailableIfAbsentKey) {
    boolean enabled;
    try (Connection connection = owner.db.open();
        WriteTxn tx = new WriteTxn(connection);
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
    } catch (Exception failure) {
      throw new IllegalStateException(
          "\u767b\u8bb0 AVAILABLE \u5931\u8d25: "
              + markAvailableIfAbsentId
              + "/"
              + markAvailableIfAbsentKey,
          failure);
    }
    return enabled;
  }

  static boolean giveUp(QuestDao owner, long character, String quest) {
    return giveUpWithOutcome(owner.db, character, quest).changed();
  }

  static void archiveCompleted(QuestDao owner,
      long archiveCompletedId,
      String archiveCompletedKey,
      String inputArchiveCompletedKey,
      String localArchiveCompletedKey) {
    try (Connection connection = owner.db.open();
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

  static List<String> completedHistory(QuestDao owner, long completedHistoryId) {
    ArrayList entries = new ArrayList();

    try (Connection connection = owner.db.open();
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
    } catch (Exception failure) {
      throw new IllegalStateException(
          "\u8bfb\u5b8c\u6210\u5386\u53f2\u5931\u8d25: " + completedHistoryId, failure);
    }
    return entries;
  }

  static List<String> noticeList(QuestDao owner, long noticeListId) {
    ArrayList entries = new ArrayList();

    try (Connection connection = owner.db.open();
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
    } catch (Exception failure) {
      throw new IllegalStateException(
          "\u8bfb\u8ffd\u8e2a\u5217\u8868\u5931\u8d25: " + noticeListId, failure);
    }
    return entries;
  }

  static void setNotice(QuestDao owner, long setNoticeId, String setNoticeKey, boolean enabled, Integer number) {
    try (Connection connection = owner.db.open();
        WriteTxn tx = new WriteTxn(connection);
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

  static List<QuestDao.State> statesOf(QuestDao owner, long statesOfId) {
    ArrayList entries = new ArrayList();

    try (Connection connection = owner.db.open();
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
    } catch (Exception failure) {
      throw new IllegalStateException(
          "\u8bfb character_quest \u5931\u8d25: " + statesOfId, failure);
    }
    return entries;
  }

  static List<String> acceptedQuests(QuestDao owner, long acceptedQuestsId) {
    ArrayList entries = new ArrayList();

    try (Connection connection = owner.db.open();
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
    } catch (Exception failure) {
      throw new IllegalStateException(
          "\u8bfb\u5df2\u63a5\u53d6\u4efb\u52a1\u5931\u8d25: " + acceptedQuestsId, failure);
    }
    return entries;
  }

  static boolean giveUp(QuestRuntimeDao owner, long character, String quest) {
    return giveUpWithOutcome(owner.db, character, quest).changed();
  }

  static QuestRuntimeDao.GiveUpOutcome giveUpWithOutcome(
      QuestRuntimeDao owner, long character, String quest) {
    return giveUpWithOutcome(owner.db, character, quest);
  }

  private static QuestRuntimeDao.GiveUpOutcome giveUpWithOutcome(
      Database db, long character, String quest) {
    try (var connection = db.open(); var tx = new WriteTxn(connection)) {
      QuestRulesDao.Rule rule = QuestRulesDao.find(connection, quest);
      if (isGiveUpBlocked(connection, character, rule)) {
        return new QuestRuntimeDao.GiveUpOutcome(false, List.of());
      }
      boolean changed = QuestActionCoordinator.resetAbandonedQuest(connection, character, quest) > 0;
      List<RewardInventory.Removed> removed = List.of();
      if (changed) {
        if (shouldClearAcceptRewardEvent(rule)
            && canReclaimAcceptRewardItems(connection, character, rule)) {
          removed = reclaimAcceptRewardItems(connection, character, rule);
          clearAcceptRewardEvent(connection, character, rule);
        }
        clearQuestProgressForAbandon(connection, character, quest);
      }
      tx.commit();
      return new QuestRuntimeDao.GiveUpOutcome(changed, removed);
    } catch (Exception failure) {
      throw new IllegalStateException("Give up quest failed", failure);
    }
  }

  private static boolean shouldClearAcceptRewardEvent(QuestRulesDao.Rule rule) {
    if (rule == null) {
      return false;
    }
    QuestRulesDao.Value acceptReward = rule.reward("ACCEPT");
    if (acceptReward.child("ItemsToGive").pairs().isEmpty()) {
      return false;
    }
    for (QuestRulesDao.Value child : acceptReward.children()) {
      String name = child.name();
      if ("ItemsToGive".equals(name) || "LicensesToGive".equals(name)) {
        continue;
      }
      if (QuestRuntimeDao.meaningful(child)) {
        return false;
      }
    }
    return true;
  }

  private static boolean canReclaimAcceptRewardItems(
      Connection connection, long character, QuestRulesDao.Rule rule) throws Exception {
    var items = rule.reward("ACCEPT").child("ItemsToGive").pairs();
    for (var entry : items.entrySet()) {
      int qty = Integer.parseInt(entry.getValue());
      if (qty <= 0) {
        continue;
      }
      String itemId = entry.getKey();
      long held = RewardInventory.count(connection, character, itemId, true);
      if (held >= qty) {
        continue;
      }
      if (!isQuestTabItem(connection, itemId)
          || RewardInventory.totalCount(connection, character, itemId) != held) {
        return false;
      }
    }
    return true;
  }

  private static boolean isQuestTabItem(Connection connection, String itemId) throws SQLException {
    if (!tableExists(connection, "ItemInfo")) {
      return false;
    }
    try (var find = connection.prepareStatement(
        "SELECT InventoryTab FROM ItemInfo WHERE Id=? ORDER BY row_id LIMIT 1")) {
      find.setString(1, itemId);
      try (var rows = find.executeQuery()) {
        if (!rows.next()) {
          return false;
        }
        String tab = rows.getString(1);
        return tab != null && "QUEST_TAB".equals(tab.trim().toUpperCase(Locale.ROOT));
      }
    }
  }

  private static List<RewardInventory.Removed> reclaimAcceptRewardItems(
      Connection connection, long character, QuestRulesDao.Rule rule) throws Exception {
    var items = rule.reward("ACCEPT").child("ItemsToGive").pairs();
    if (items.isEmpty()) {
      return List.of();
    }
    var removed = new ArrayList<RewardInventory.Removed>();
    for (var entry : items.entrySet()) {
      int qty = Integer.parseInt(entry.getValue());
      if (qty <= 0) {
        continue;
      }
      long held = RewardInventory.count(connection, character, entry.getKey(), true);
      int reclaim = (int) Math.min(qty, held);
      if (reclaim > 0) {
        removed.addAll(
            RewardInventory.remove(connection, character, entry.getKey(), reclaim, true));
      }
    }
    return List.copyOf(removed);
  }

  private static void clearAcceptRewardEvent(
      Connection connection, long character, QuestRulesDao.Rule rule) throws Exception {
    String cycle = QuestEligibilityRules.cycle(connection, character, rule);
    try (var delete = connection.prepareStatement(
        "DELETE FROM character_quest_reward_event"
            + " WHERE character_id=? AND quest_id=? AND event='ACCEPT' AND cycle=?")) {
      delete.setLong(1, character);
      delete.setString(2, rule.id());
      delete.setString(3, cycle);
      delete.executeUpdate();
    }
  }

  private static boolean isGiveUpBlocked(
      Connection connection, long character, QuestRulesDao.Rule rule) throws Exception {
    if (rule == null || "MAIN".equals(rule.category())
        || QuestEligibilityRules.truth(rule.root().value("CannotGiveUp"))
        || QuestEligibilityRules.truth(rule.root().value("UnableToGiveUp"))) {
      return true;
    }
    return !QuestEligibilityRules.roleConditionFailure(connection, character, rule, false).isEmpty();
  }

  /** A missing row and SQL NULL remain distinct when a legacy caller expects an empty sentinel. */
  static String readState(Connection connection, long characterId, String questId, String absent)
      throws SQLException {
    try (var select = connection.prepareStatement(
        "SELECT state FROM character_quest WHERE character_id=? AND quest_id=?")) {
      select.setLong(1, characterId);
      select.setString(2, questId);
      try (var row = select.executeQuery()) {
        return row.next() ? row.getString(1) : absent;
      }
    }
  }

  static void clearQuestProgressForAbandon(Connection connection, long character, String quest)
      throws SQLException {
    for (String table : List.of("character_quest_objective", "character_quest_counter")) {
      clearAbandonedRows(connection, table, character, quest);
    }
    if (tableExists(connection, "p3_quest_stage_event")) {
      clearAbandonedRows(connection, "p3_quest_stage_event", character, quest);
    }
    revokeQuestLicenses(connection, character, quest);
  }

  private static boolean tableExists(Connection connection, String tableName) throws SQLException {
    try (var find = connection.prepareStatement(
        "SELECT 1 FROM sqlite_master WHERE type='table' AND name=? LIMIT 1")) {
      find.setString(1, tableName);
      try (var rows = find.executeQuery()) {
        return rows.next();
      }
    }
  }

  private static void revokeQuestLicenses(Connection connection, long character, String quest)
      throws SQLException {
    String source = "quest:" + quest;
    String scope = " WHERE character_id=? AND source=?";
    try (var delete = connection.prepareStatement("DELETE FROM character_stage_license" + scope)) {
      delete.setLong(1, character);
      delete.setString(2, source);
      delete.executeUpdate();
    }
    try (var check = connection.prepareStatement(
        "SELECT 1 FROM character_stage_license" + scope + " LIMIT 1")) {
      check.setLong(1, character);
      check.setString(2, source);
      try (var rows = check.executeQuery()) {
        if (rows.next()) {
          throw new SQLException("Abandoned quest license was not cleared: " + source);
        }
      }
    }
  }

  private static void clearAbandonedRows(Connection connection, String table, long character, String quest)
      throws SQLException {
    String scope = " WHERE character_id=? AND quest_id=?";
    try (var delete = connection.prepareStatement("DELETE FROM " + table + scope)) {
      delete.setLong(1, character);
      delete.setString(2, quest);
      delete.executeUpdate();
    }
    try (var check = connection.prepareStatement("SELECT 1 FROM " + table + scope + " LIMIT 1")) {
      check.setLong(1, character);
      check.setString(2, quest);
      try (var rows = check.executeQuery()) {
        if (rows.next()) {
          throw new SQLException("Abandoned quest progress was not cleared: " + table);
        }
      }
    }
  }
}
