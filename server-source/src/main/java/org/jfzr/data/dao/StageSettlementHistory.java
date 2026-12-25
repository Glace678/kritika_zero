// 【模块职责】持久化、读取关卡结算历史、已选奖励、回包和原有表现分。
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
import java.util.HashMap;
import java.util.List;
import java.util.Map;

final class StageSettlementHistory {
  static String defaultRank(StageSettlementDao owner) {
    try (Connection connection = owner.db.open();
        Statement statement = connection.createStatement();
        ResultSet rows =
            statement.executeQuery(
                "SELECT value FROM stage_settlement_policy WHERE key='default_clear_rank'"); ) {
      if (!rows.next()) {
        throw new IllegalStateException("Missing default clear rank policy");
      }

      return rows.getString(1);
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
    try (Connection connection = owner.db.open()) {
      return load(connection, findId, findKey);
    } catch (Exception failure) {
      throw new IllegalStateException("Read stage settlement failed", failure);
    }
  }

  static byte[] receipt(StageSettlementDao owner, long receiptId, String receiptKey, int receiptIndex) {
    try (Connection connection = owner.db.open();
        PreparedStatement findStageSettlementReceipt =
            connection.prepareStatement(
                "SELECT body FROM stage_settlement_receipt WHERE character_id=? AND run_id=? AND card_index=?"); ) {
      findStageSettlementReceipt.setLong(1, receiptId);
      findStageSettlementReceipt.setString(2, receiptKey);
      findStageSettlementReceipt.setInt(3, receiptIndex);

      try (ResultSet rows = findStageSettlementReceipt.executeQuery()) {
        return rows.next() ? rows.getBytes(1) : null;
      }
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

    for (var entry : inputReward.statuses().entrySet()) {
      try (PreparedStatement insertStageSettlementRewardStatus =
          connection.prepareStatement(
              "INSERT INTO stage_settlement_reward_status VALUES(?,?,?,?,?,?)")) {
        insertStageSettlementRewardStatus.setLong(1, saveId);
        insertStageSettlementRewardStatus.setString(2, saveKey);
        insertStageSettlementRewardStatus.setInt(3, saveIndex);
        insertStageSettlementRewardStatus.setInt(4, inputSaveIndex);
        insertStageSettlementRewardStatus.setString(5, entry.getKey());
        insertStageSettlementRewardStatus.setDouble(6, entry.getValue());
        insertStageSettlementRewardStatus.executeUpdate();
      }
    }
  }

  static StageSettlementDao.Run load(Connection db, long character, String runId) throws SQLException {
    String sql = "SELECT * FROM stage_settlement_run WHERE character_id=? AND run_id=?";
    try (var query = db.prepareStatement(sql)) {
      query.setLong(1, character);
      query.setString(2, runId);
      try (var row = query.executeQuery()) {
        if (!row.next()) {
          return null;
        }
        int cardCount = row.getInt("card_count");
        int perCard = row.getInt("reward_count");
        Integer chosen = row.getObject("chosen_index") instanceof Number number ? number.intValue() : null;
        if (cardCount < 1 || cardCount > 16 || perCard < 1 || perCard > 16
            || (chosen != null && (chosen < 0 || chosen >= cardCount))) {
          throw new SQLException("Invalid saved settlement board dimensions or selection");
        }
        var cards = readCards(db, character, runId, cardCount, perCard);
        return new StageSettlementDao.Run(character, runId, row.getString("stage_id"), row.getString("difficulty"),
            row.getString("clear_rank"), row.getString("rule_id"), row.getInt("stage_level"),
            row.getInt("vip_active") != 0, perCard, cards, chosen);
      }
    }
  }

  private static List<StageSettlementDao.Card> readCards(Connection db, long character, String runId,
      int cardCount, int perCard) throws SQLException {
    var statuses = readStatuses(db, character, runId, cardCount, perCard);
    String sql = """
        SELECT * FROM stage_settlement_reward WHERE character_id=? AND run_id=?
        ORDER BY card_index,reward_index
        """;
    try (var query = db.prepareStatement(sql)) {
      query.setLong(1, character);
      query.setString(2, runId);
      try (var row = query.executeQuery()) {
        return assembleCards(row, statuses, cardCount, perCard);
      }
    }
  }

  private static List<StageSettlementDao.Card> assembleCards(ResultSet row,
      Map<Integer, Map<String, Double>> statuses, int cardCount, int perCard) throws SQLException {
    var cards = new ArrayList<StageSettlementDao.Card>(cardCount);
    var rewards = new ArrayList<StageSettlementDao.Reward>(perCard);
    while (row.next()) {
      int card = row.getInt("card_index");
      int slot = row.getInt("reward_index");
      if (card != cards.size() || slot != rewards.size() || card >= cardCount) {
        throw new SQLException("Saved settlement has a missing or unexpected reward slot");
      }
      var fields = statuses.remove(card * perCard + slot);
      rewards.add(readReward(row, fields == null ? Map.of() : Map.copyOf(fields)));
      if (rewards.size() == perCard) {
        cards.add(new StageSettlementDao.Card(card, List.copyOf(rewards)));
        rewards.clear();
      }
    }
    if (cards.size() != cardCount || !rewards.isEmpty() || !statuses.isEmpty()) {
      throw new SQLException("Saved settlement has an incomplete board");
    }
    return List.copyOf(cards);
  }

  private static StageSettlementDao.Reward readReward(ResultSet row, Map<String, Double> statuses)
      throws SQLException {
    Long inventory = row.getObject("inventory_id") instanceof Number number ? number.longValue() : null;
    return new StageSettlementDao.Reward(row.getString("kind"), row.getString("item_id"), row.getInt("quantity"),
        row.getLong("gold"), row.getString("grade"), row.getInt("item_level"), row.getLong("item_row_id"),
        row.getInt("reward_type"), inventory, statuses);
  }

  private static Map<Integer, Map<String, Double>> readStatuses(Connection db, long character, String runId,
      int cardCount, int perCard) throws SQLException {
    String sql = """
        SELECT card_index,reward_index,status_key,value FROM stage_settlement_reward_status
        WHERE character_id=? AND run_id=? ORDER BY card_index,reward_index,status_key
        """;
    try (var query = db.prepareStatement(sql)) {
      query.setLong(1, character);
      query.setString(2, runId);
      try (var row = query.executeQuery()) {
        return readStatusFields(row, cardCount, perCard);
      }
    }
  }

  private static Map<Integer, Map<String, Double>> readStatusFields(ResultSet row, int cardCount, int perCard)
      throws SQLException {
    var statuses = new HashMap<Integer, Map<String, Double>>();
    while (row.next()) {
      int card = row.getInt(1);
      int slot = row.getInt(2);
      if (card < 0 || card >= cardCount || slot < 0 || slot >= perCard) {
        throw new SQLException("Saved settlement status is outside its board");
      }
      var fields = statuses.computeIfAbsent(card * perCard + slot, ignored -> new HashMap<>());
      fields.put(row.getString(3), row.getDouble(4));
    }
    return statuses;
  }
}
