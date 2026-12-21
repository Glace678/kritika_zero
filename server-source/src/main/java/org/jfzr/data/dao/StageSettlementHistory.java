// 【模块职责】持久化、读取关卡结算历史、已选奖励、回包和原有表现分。
// 【上游入口与下游输出】同一原版业务接口读取原有 SQLite 表；不改变表结构、返回码或客户端协议。
// 【线程模型与不变量】沿用每次调用的数据库连接和事务边界，不能越过角色与账号归属。
// 【安全修改指南（供人类与轻量 AI 阅读）】改结算或查询同时检查成功、拒绝和回滚路径，不使用真实存档。
package org.jfzr.data.dao;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Map.Entry;
import java.util.TreeMap;

final class StageSettlementHistory {
  static String defaultRank(StageSettlementDao owner) {
    try {
      String text;
      try (Connection connection = owner.db.open();
          Statement statement = connection.createStatement();
          ResultSet rows =
              statement.executeQuery(
                  "SELECT value FROM stage_settlement_policy WHERE key='default_clear_rank'"); ) {
        if (!rows.next()) {
          throw new IllegalStateException("Missing default clear rank policy");
        }

        text = rows.getString(1);
      }

      return text;
    } catch (Exception failure) {
      throw new IllegalStateException("Read clear rank policy failed", failure);
    }
  }

  static org.jfzr.balance.RunMetrics.Snapshot findPerformance(StageSettlementDao owner,
      long findPerformanceId, String findPerformanceKey) {
    if (!owner.db.solo().enabled() || findPerformanceKey == null || findPerformanceKey.isBlank()) {
      return null;
    }
    try (Connection connection = owner.db.open();
        PreparedStatement findSoloRunPerformance =
            connection.prepareStatement(
                "SELECT kills,hits,deaths,score,tier FROM solo_run_performance WHERE character_id=? AND run_id=?"); ) {
      findSoloRunPerformance.setLong(1, findPerformanceId);
      findSoloRunPerformance.setString(2, findPerformanceKey);
      try (ResultSet rows = findSoloRunPerformance.executeQuery()) {
        if (!rows.next()) {
          return null;
        }
        String text = rows.getString(5);
        return new org.jfzr.balance.RunMetrics.Snapshot(
            rows.getLong(1),
            rows.getLong(2),
            rows.getLong(3),
            rows.getLong(4),
            text,
            "SSS".equals(text) ? "SS" : text);
      }
    } catch (Exception failure) {
      throw new IllegalStateException("Read persisted run performance failed", failure);
    }
  }

  static StageSettlementDao.Run find(StageSettlementDao owner, long findId, String findKey) {
    try {
      StageSettlementDao.Run currentRun;
      try (Connection connection = owner.db.open()) {
        currentRun = load(connection, findId, findKey);
      }

      return currentRun;
    } catch (Exception failure) {
      throw new IllegalStateException("Read stage settlement failed", failure);
    }
  }

  static byte[] receipt(StageSettlementDao owner, long receiptId, String receiptKey, int receiptIndex) {
    try {
      byte[] payload;
      try (Connection connection = owner.db.open();
          PreparedStatement findStageSettlementReceipt =
              connection.prepareStatement(
                  "SELECT body FROM stage_settlement_receipt WHERE character_id=? AND run_id=? AND card_index=?"); ) {
        findStageSettlementReceipt.setLong(1, receiptId);
        findStageSettlementReceipt.setString(2, receiptKey);
        findStageSettlementReceipt.setInt(3, receiptIndex);

        try (ResultSet rows = findStageSettlementReceipt.executeQuery()) {
          payload = rows.next() ? rows.getBytes(1) : null;
        }
      }

      return payload;
    } catch (Exception failure) {
      throw new IllegalStateException("Read settlement receipt failed", failure);
    }
  }

  static byte[] saveReceipt(StageSettlementDao owner,
      long saveReceiptId, String saveReceiptKey, int saveReceiptIndex, byte[] payload) {
    try (Connection connection = owner.db.open();
        PreparedStatement insertStageSettlementReceipt =
            connection.prepareStatement(
                "INSERT OR IGNORE INTO stage_settlement_receipt(character_id,run_id,card_index,body) SELECT character_id,run_id,chosen_index,? FROM stage_settlement_run WHERE character_id=? AND run_id=? AND chosen_index=?"); ) {
      insertStageSettlementReceipt.setBytes(1, payload);
      insertStageSettlementReceipt.setLong(2, saveReceiptId);
      insertStageSettlementReceipt.setString(3, saveReceiptKey);
      insertStageSettlementReceipt.setInt(4, saveReceiptIndex);
      insertStageSettlementReceipt.executeUpdate();
    } catch (Exception failure) {
      throw new IllegalStateException("Persist settlement receipt failed", failure);
    }

    byte[] currentReceipt = receipt(owner, saveReceiptId, saveReceiptKey, saveReceiptIndex);
    if (currentReceipt == null) {
      throw new IllegalStateException("Receipt has no committed selection");
    } else {
      return currentReceipt;
    }
  }

  static void save(StageSettlementDao owner,
      Connection connection,
      long saveId,
      String saveKey,
      int saveIndex,
      int inputSaveIndex,
      StageSettlementDao.Reward inputReward)
      throws Exception {
    try (PreparedStatement insertStageSettlementReward =
        connection.prepareStatement(
            "INSERT INTO stage_settlement_reward(character_id,run_id,card_index,reward_index,reward_type,kind,item_id,item_row_id,quantity,gold,grade,item_level) VALUES(?,?,?,?,?,?,?,?,?,?,?,?)")) {
      insertStageSettlementReward.setLong(1, saveId);
      insertStageSettlementReward.setString(2, saveKey);
      insertStageSettlementReward.setInt(3, saveIndex);
      insertStageSettlementReward.setInt(4, inputSaveIndex);
      insertStageSettlementReward.setInt(5, inputReward.rewardType());
      insertStageSettlementReward.setString(6, inputReward.kind());
      insertStageSettlementReward.setString(7, inputReward.itemId());
      insertStageSettlementReward.setLong(8, inputReward.itemRowId());
      insertStageSettlementReward.setInt(9, inputReward.count());
      insertStageSettlementReward.setLong(10, inputReward.gold());
      insertStageSettlementReward.setString(11, inputReward.grade());
      insertStageSettlementReward.setInt(12, inputReward.itemLevel());
      insertStageSettlementReward.executeUpdate();
    }

    for (Entry entry : inputReward.statuses().entrySet()) {
      try (PreparedStatement insertStageSettlementRewardStatus =
          connection.prepareStatement(
              "INSERT INTO stage_settlement_reward_status VALUES(?,?,?,?,?,?)")) {
        insertStageSettlementRewardStatus.setLong(1, saveId);
        insertStageSettlementRewardStatus.setString(2, saveKey);
        insertStageSettlementRewardStatus.setInt(3, saveIndex);
        insertStageSettlementRewardStatus.setInt(4, inputSaveIndex);
        insertStageSettlementRewardStatus.setString(5, (String) entry.getKey());
        insertStageSettlementRewardStatus.setDouble(6, (Double) entry.getValue());
        insertStageSettlementRewardStatus.executeUpdate();
      }
    }
  }

  static StageSettlementDao.Run load(Connection connection, long loadId, String loadKey)
      throws Exception {
    StageSettlementDao.Run currentRun;
    try (PreparedStatement findStageSettlementRun =
        connection.prepareStatement(
            "SELECT * FROM stage_settlement_run WHERE character_id=? AND run_id=?")) {
      findStageSettlementRun.setLong(1, loadId);
      findStageSettlementRun.setString(2, loadKey);

      try (ResultSet rows = findStageSettlementRun.executeQuery()) {
        if (!rows.next()) {
          return null;
        }

        ArrayList entries = readPersistedSettlementCards(rows, connection, loadId, loadKey);

        Integer currentChosenIndex =
            rows.getObject("chosen_index") instanceof Number localNumber
                ? localNumber.intValue()
                : null;
        currentRun =
            new StageSettlementDao.Run(
                loadId,
                loadKey,
                rows.getString("stage_id"),
                rows.getString("difficulty"),
                rows.getString("clear_rank"),
                rows.getString("rule_id"),
                rows.getInt("stage_level"),
                rows.getInt("vip_active") != 0,
                rows.getInt("reward_count"),
                List.copyOf(entries),
                currentChosenIndex);
      }
    }

    return currentRun;
  }

  static ArrayList readPersistedSettlementCards(
      ResultSet rows, Connection connection, long loadId, String loadKey) throws Exception {
    ArrayList entries = new ArrayList();

    for (int currentIndex = 0; currentIndex < rows.getInt("card_count"); currentIndex++) {
      ArrayList currentEntries = new ArrayList();

      try (PreparedStatement findStageSettlementReward =
          connection.prepareStatement(
              "SELECT * FROM stage_settlement_reward WHERE character_id=? AND run_id=? AND card_index=? ORDER BY reward_index")) {
        findStageSettlementReward.setLong(1, loadId);
        findStageSettlementReward.setString(2, loadKey);
        findStageSettlementReward.setInt(3, currentIndex);

        try (ResultSet currentRows = findStageSettlementReward.executeQuery()) {
          while (currentRows.next()) {
            TreeMap sortedLookup =
                readPersistedRewardStatuses(connection, loadId, loadKey, currentIndex, currentRows);

            Long currentInventoryId =
                currentRows.getObject("inventory_id") instanceof Number currentNumber
                    ? currentNumber.longValue()
                    : null;
            currentEntries.add(
                new StageSettlementDao.Reward(
                    currentRows.getString("kind"),
                    currentRows.getString("item_id"),
                    currentRows.getInt("quantity"),
                    currentRows.getLong("gold"),
                    currentRows.getString("grade"),
                    currentRows.getInt("item_level"),
                    currentRows.getLong("item_row_id"),
                    currentRows.getInt("reward_type"),
                    currentInventoryId,
                    Map.copyOf(sortedLookup)));
          }
        }
      }

      entries.add(new StageSettlementDao.Card(currentIndex, List.copyOf(currentEntries)));
    }
    return entries;
  }

  static TreeMap readPersistedRewardStatuses(
      Connection connection, long loadId, String loadKey, int currentIndex, ResultSet currentRows)
      throws Exception {
    TreeMap sortedLookup = new TreeMap();

    try (PreparedStatement findStageSettlementRewardStatus =
        connection.prepareStatement(
            "SELECT status_key,value FROM stage_settlement_reward_status WHERE character_id=? AND run_id=? AND card_index=? AND reward_index=?")) {
      findStageSettlementRewardStatus.setLong(1, loadId);
      findStageSettlementRewardStatus.setString(2, loadKey);
      findStageSettlementRewardStatus.setInt(3, currentIndex);
      findStageSettlementRewardStatus.setInt(4, currentRows.getInt("reward_index"));

      try (ResultSet localRows = findStageSettlementRewardStatus.executeQuery()) {
        while (localRows.next()) {
          sortedLookup.put(localRows.getString(1), localRows.getDouble(2));
        }
      }
    }
    return sortedLookup;
  }
}
