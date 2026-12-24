// 【模块职责】在一次事务内准备一场真实关卡的结算及原版奖励规则。
// 【上游入口与下游输出】同一原版业务接口读取原有 SQLite 表；不改变表结构、返回码或客户端协议。
// 【线程模型与不变量】沿用每次调用的数据库连接和事务边界，不能越过角色与账号归属。
// 【安全修改指南（供人类与轻量 AI 阅读）】改结算或查询同时检查成功、拒绝和回滚路径，不使用真实存档。
package org.jfzr.data.dao;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.Statement;

final class StageSettlementPreparation {
  static StageSettlementDao.Run prepare(
      StageSettlementDao owner,
      long prepareId,
      String prepareKey,
      String inputPrepareKey,
      String localPrepareKey,
      String prepareKey2,
      int prepareIndex) {
    return prepare(
        owner,
        prepareId,
        prepareKey,
        inputPrepareKey,
        localPrepareKey,
        prepareKey2,
        prepareIndex,
        null);
  }

  static StageSettlementDao.Run prepare(
      StageSettlementDao owner,
      long prepareId,
      String prepareKey,
      String inputPrepareKey,
      String localPrepareKey,
      String prepareKey2,
      int prepareIndex,
      org.jfzr.balance.RunMetrics.Snapshot stats) {
    if (!(prepareKey != null && !prepareKey.isBlank() && prepareIndex >= 1 && prepareIndex <= 16)) {
      throw new IllegalArgumentException("Invalid settlement run/card identity");
    }

    try (Connection connection = owner.db.open();
        Statement statement = connection.createStatement(); ) {
      statement.execute("PRAGMA busy_timeout=5000");
      statement.execute("BEGIN IMMEDIATE");

      try {
        StageSettlementDao.Run currentRun =
            StageSettlementHistory.load(connection, prepareId, prepareKey);
        if (currentRun == null) {
          prepareNewSettlement(
              owner,
              connection,
              prepareId,
              prepareKey,
              inputPrepareKey,
              localPrepareKey,
              prepareKey2,
              prepareIndex,
              stats);
          StageSettlementDao.Run localRun =
              StageSettlementHistory.load(connection, prepareId, prepareKey);
          statement.execute("COMMIT");
          return localRun;

        } else if (!currentRun.stageId().equals(inputPrepareKey)
            || !currentRun.difficulty().equals(localPrepareKey)
            || !currentRun.rank().equals(prepareKey2)
            || currentRun.cards().size() != prepareIndex) {
          throw new IllegalArgumentException("Dungeon run identity reused for another settlement");
        } else {
          statement.execute("COMMIT");
          return currentRun;
        }
      } catch (Exception failure) {
        statement.execute("ROLLBACK");
        throw failure;
      }
    } catch (Exception currentFailure) {
      throw new IllegalStateException("Prepare stage settlement failed", currentFailure);
    }
  }

  static long readSoloXpBridge(Connection connection, long claimId, String claimKey)
      throws Exception {
    long bridge = 0;
    try (var findCharacterExpEvent =
        connection.prepareStatement(
            "SELECT amount FROM character_exp_event WHERE character_id=? AND event_key=? AND source='SOLO_STAGE_BRIDGE'")) {
      findCharacterExpEvent.setLong(1, claimId);
      findCharacterExpEvent.setString(2, "solo:clear:" + claimKey);
      try (var rs = findCharacterExpEvent.executeQuery()) {
        if (rs.next()) {
          bridge = rs.getLong(1);
        }
      }
    }
    return bridge;
  }

  static StageSettlementDao.SettlementStage readSettlementStage(
      Connection connection, String inputPrepareKey) throws java.sql.SQLException {
    try (PreparedStatement findStageInfo =
        connection.prepareStatement(
            "SELECT StageClearRewardRule_Id,StageClearRewardRule_EquipableItemLevelRange,Level,StageClearRewardRule_VipAdditionalRewardId FROM StageInfo WHERE Id=? ORDER BY row_id LIMIT 1")) {
      findStageInfo.setString(1, inputPrepareKey);

      try (ResultSet rows = findStageInfo.executeQuery()) {
        if (!rows.next()) {
          throw new IllegalArgumentException("Unknown settlement stage");
        }

        return new StageSettlementDao.SettlementStage(
            rows.getString(1), rows.getString(2), rows.getInt(3), rows.getString(4));
      }
    }
  }

  static void insertSettlementRun(
      Connection connection,
      long prepareId,
      String prepareKey,
      String inputPrepareKey,
      String localPrepareKey,
      String prepareKey2,
      String localText,
      int currentNumber,
      boolean currentMember,
      int localNumber,
      int prepareIndex)
      throws java.sql.SQLException {
    try (PreparedStatement insertStageSettlementRun =
        connection.prepareStatement(
            "INSERT INTO stage_settlement_run(character_id,run_id,stage_id,difficulty,clear_rank,rule_id,stage_level,vip_active,reward_count,card_count) VALUES(?,?,?,?,?,?,?,?,?,?)")) {
      insertStageSettlementRun.setLong(1, prepareId);
      insertStageSettlementRun.setString(2, prepareKey);
      insertStageSettlementRun.setString(3, inputPrepareKey);
      insertStageSettlementRun.setString(4, localPrepareKey);
      insertStageSettlementRun.setString(5, prepareKey2);
      insertStageSettlementRun.setString(6, localText);
      insertStageSettlementRun.setInt(7, currentNumber);
      insertStageSettlementRun.setInt(8, currentMember ? 1 : 0);
      insertStageSettlementRun.setInt(9, localNumber);
      insertStageSettlementRun.setInt(10, prepareIndex);
      insertStageSettlementRun.executeUpdate();
    }
  }

  static void saveSoloRunPerformance(
      StageSettlementDao owner,
      Connection connection,
      long prepareId,
      String prepareKey,
      org.jfzr.balance.RunMetrics.Snapshot stats)
      throws java.sql.SQLException {
    if (owner.db.solo().enabled() && stats != null) {
      try (var insertSoloRunPerformance =
          connection.prepareStatement(
              "INSERT INTO solo_run_performance(character_id,run_id,kills,hits,deaths,score,tier) VALUES(?,?,?,?,?,?,?)")) {
        insertSoloRunPerformance.setLong(1, prepareId);
        insertSoloRunPerformance.setString(2, prepareKey);
        insertSoloRunPerformance.setLong(3, stats.kills());
        insertSoloRunPerformance.setLong(4, stats.hitsTaken());
        insertSoloRunPerformance.setLong(5, stats.deaths());
        insertSoloRunPerformance.setLong(6, stats.score());
        insertSoloRunPerformance.setString(7, stats.tier());
        insertSoloRunPerformance.executeUpdate();
      }
    }
  }

  static void prepareNewSettlement(
      StageSettlementDao owner,
      Connection connection,
      long prepareId,
      String prepareKey,
      String inputPrepareKey,
      String localPrepareKey,
      String prepareKey2,
      int prepareIndex,
      org.jfzr.balance.RunMetrics.Snapshot stats)
      throws Exception {
    String text;
    String currentText;
    int currentNumber;
    String localText;
    StageSettlementDao.SettlementStage stage = readSettlementStage(connection, inputPrepareKey);
    localText = stage.rule();
    text = stage.levelRange();
    currentNumber = stage.level();
    currentText = stage.vipRule();

    StageSettlementDao.SettlementRules rules =
        chooseSettlementRules(
            owner,
            connection,
            prepareId,
            inputPrepareKey,
            localPrepareKey,
            prepareKey2,
            localText,
            currentText);
    QuestRulesDao.Value currentValue = rules.base();
    QuestRulesDao.Value localValue = rules.vip();
    boolean currentMember = rules.member();
    int localNumber = rules.count();
    insertSettlementRun(
        connection,
        prepareId,
        prepareKey,
        inputPrepareKey,
        localPrepareKey,
        prepareKey2,
        localText,
        currentNumber,
        currentMember,
        localNumber,
        prepareIndex);

    saveSoloRunPerformance(owner, connection, prepareId, prepareKey, stats);
    StageRewardCardDraws.drawSettlementCards(
        owner,
        connection,
        prepareId,
        prepareKey,
        inputPrepareKey,
        localPrepareKey,
        prepareKey2,
        prepareIndex,
        stats,
        currentValue,
        localValue,
        currentNumber,
        localNumber,
        text);
  }

  static StageSettlementDao.SettlementRules chooseSettlementRules(
      StageSettlementDao owner,
      Connection connection,
      long prepareId,
      String inputPrepareKey,
      String localPrepareKey,
      String prepareKey2,
      String localText,
      String currentText)
      throws Exception {
    QuestRulesDao.Value currentValue =
        StageSettlementRules.rule(connection, localText, localPrepareKey, prepareKey2);
    QuestRulesDao.Value localValue = currentValue;
    boolean currentMember = StageSettlementRules.member(owner, connection, prepareId);
    int localNumber =
        Integer.parseInt(
            StageSettlementRules.policy(
                connection, currentMember ? "membership_reward_count" : "normal_reward_count"));
    if (!(localNumber >= 1 && localNumber <= 16)) {
      throw new IllegalArgumentException("Invalid settlement reward count policy");
    }

    if (currentMember && currentText != null && !currentText.isBlank()) {
      localValue =
          StageSettlementRules.selectVipSettlementRule(
              connection,
              currentText,
              localPrepareKey,
              prepareKey2,
              localValue,
              inputPrepareKey,
              localText);
    }

    return new StageSettlementDao.SettlementRules(
        currentValue, localValue, currentMember, localNumber);
  }
}
