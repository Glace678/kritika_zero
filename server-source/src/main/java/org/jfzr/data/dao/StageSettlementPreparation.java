// 【模块职责】在一次事务内准备一场真实关卡的结算及原版奖励规则。
// 【上游入口与下游输出】同一原版业务接口读取原有 SQLite 表；不改变表结构、返回码或客户端协议。
// 【线程模型与不变量】沿用每次调用的数据库连接和事务边界，不能越过角色与账号归属。
// 【安全修改指南（供人类与轻量 AI 阅读）】改结算或查询同时检查成功、拒绝和回滚路径，不使用真实存档。
package org.jfzr.data.dao;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import org.jfzr.combat.ChaosTower;
import org.jfzr.feature.DailyMissionRules;
import org.jfzr.feature.DailyMissionService;

final class StageSettlementPreparation {
  static StageSettlementDao.Run prepare(StageSettlementDao owner, long role, String run, String stage,
      String difficulty, String rank, int cards) {
    return prepare(owner, role, run, stage, difficulty, rank, cards, null);
  }

  static StageSettlementDao.Run prepare(StageSettlementDao owner, long role, String run, String stage,
      String difficulty, String rank, int cards, org.jfzr.balance.RunMetrics.Snapshot stats) {
    validateRunIdentity(run, cards);
    try (var db = owner.db.open(); var tx = db.createStatement()) {
      tx.execute("PRAGMA busy_timeout=5000");
      tx.execute("BEGIN IMMEDIATE");
      try {
        var board = loadOrCreateBoard(owner, db, role, run, stage, difficulty, rank, cards, stats, false);
        tx.execute("COMMIT");
        return board;
      } catch (Exception failure) {
        TransactionRollback.statement(tx, failure);
        throw failure;
      }
    } catch (Exception failure) {
      throw new IllegalStateException("Prepare stage settlement failed", failure);
    }
  }

  static StageSettlementDao.PreparedOpen prepareOpen(StageSettlementDao owner, long role, String run,
      String stage, String difficulty, String rank, int cards,
      org.jfzr.balance.RunMetrics.Snapshot stats, DailyMissionService daily) {
    validateRunIdentity(run, cards);
    try (var db = owner.db.open(); var tx = db.createStatement()) {
      tx.execute("PRAGMA busy_timeout=5000");
      tx.execute("BEGIN IMMEDIATE");
      try {
        var board = loadOrCreateBoard(owner, db, role, run, stage, difficulty, rank, cards, stats, true);
        boolean licenseRecorded = recordStageLicenseClear(db, role, run, stage, difficulty);
        if (daily != null) {
          daily.record(db, role, "clear:" + run, DailyMissionRules.Event.STAGE_CLEAR, stage);
        }
        tx.execute("COMMIT");
        return new StageSettlementDao.PreparedOpen(board, licenseRecorded);
      } catch (Exception failure) {
        TransactionRollback.statement(tx, failure);
        throw failure;
      }
    } catch (StageSettlementDao.RewardConfigurationException configFailure) {
      throw configFailure;
    } catch (Exception failure) {
      throw new IllegalStateException("Prepare stage settlement failed", failure);
    }
  }

  private static boolean recordStageLicenseClear(
      Connection db, long role, String run, String stage, String difficulty) throws Exception {
    if (ChaosTower.ID.equals(stage)) {
      return false;
    }
    var outcome = StageLicenseClear.record(db, role, run, stage, difficulty);
    if (outcome == StageLicenseClear.Result.UNCONFIGURED) {
      throw new IllegalArgumentException("Unconfigured cleared difficulty: " + stage + "/" + difficulty);
    }
    return outcome == StageLicenseClear.Result.RECORDED;
  }

  private static void validateRunIdentity(String run, int cards) {
    if (run == null || run.isBlank() || cards < 1 || cards > 16) {
      throw new IllegalArgumentException("Invalid settlement run/card identity");
    }
  }

  private static StageSettlementDao.Run loadOrCreateBoard(StageSettlementDao owner, Connection db,
      long role, String run, String stage, String difficulty, String rank, int cards,
      org.jfzr.balance.RunMetrics.Snapshot stats, boolean classifyConfigErrors) throws Exception {
    var board = StageSettlementHistory.load(db, role, run);
    if (board == null) {
      createBoard(owner, db, role, run, stage, difficulty, rank, cards, stats, classifyConfigErrors);
      board = StageSettlementHistory.load(db, role, run);
    } else if (!board.stageId().equals(stage) || !board.difficulty().equals(difficulty)
        || !board.rank().equals(rank) || board.cards().size() != cards) {
      throw new IllegalArgumentException("Dungeon run identity reused for another settlement");
    }
    if (board == null) {
      throw new SQLException("Missing settlement board after preparation");
    }
    return board;
  }

  private static void createBoard(StageSettlementDao owner, Connection db, long role, String run,
      String stage, String difficulty, String rank, int cards,
      org.jfzr.balance.RunMetrics.Snapshot stats, boolean classifyConfigErrors) throws Exception {
    if (!classifyConfigErrors) {
      prepareNewSettlement(owner, db, role, run, stage, difficulty, rank, cards, stats);
      return;
    }
    try {
      prepareNewSettlement(owner, db, role, run, stage, difficulty, rank, cards, stats);
    } catch (IllegalArgumentException | IllegalStateException configFailure) {
      throw new StageSettlementDao.RewardConfigurationException(
          configFailure.getMessage(), configFailure);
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

  static void insertSettlementRun(Connection db, long role, String run, String stage,
      String difficulty, String rank, String rule, int level, boolean member, int rewards, int cards)
      throws SQLException {
    String sql = """
        INSERT INTO stage_settlement_run(character_id,run_id,stage_id,difficulty,clear_rank,
          rule_id,stage_level,vip_active,reward_count,card_count) VALUES(?,?,?,?,?,?,?,?,?,?)
        """;
    try (var row = db.prepareStatement(sql)) {
      row.setLong(1, role);
      row.setString(2, run);
      row.setString(3, stage);
      row.setString(4, difficulty);
      row.setString(5, rank);
      row.setString(6, rule);
      row.setInt(7, level);
      row.setInt(8, member ? 1 : 0);
      row.setInt(9, rewards);
      row.setInt(10, cards);
      StageSettlementHistory.requireWrite(row, "board");
    }
  }

  static void saveSoloRunPerformance(StageSettlementDao owner, Connection db, long role, String run,
      org.jfzr.balance.RunMetrics.Snapshot stats) throws SQLException {
    if (!owner.db.solo().enabled() || stats == null) {
      return;
    }
    String sql = """
        INSERT INTO solo_run_performance(character_id,run_id,kills,hits,deaths,score,tier)
        VALUES(?,?,?,?,?,?,?)
        """;
    try (var row = db.prepareStatement(sql)) {
      row.setLong(1, role);
      row.setString(2, run);
      row.setLong(3, stats.kills());
      row.setLong(4, stats.hitsTaken());
      row.setLong(5, stats.deaths());
      row.setLong(6, stats.score());
      row.setString(7, stats.tier());
      StageSettlementHistory.requireWrite(row, "run performance");
    }
  }

  static void prepareNewSettlement(
      StageSettlementDao owner,
      Connection connection,
      long character,
      String runId,
      String stageId,
      String difficulty,
      String rank,
      int cardCount,
      org.jfzr.balance.RunMetrics.Snapshot stats)
      throws Exception {
    var stage = readSettlementStage(connection, stageId);
    var rules = chooseSettlementRules(owner, connection, character, stageId, difficulty,
        rank, stage.rule(), stage.vipRule());
    insertSettlementRun(connection, character, runId, stageId, difficulty,
        rank, stage.rule(), stage.level(), rules.member(), rules.count(), cardCount);
    saveSoloRunPerformance(owner, connection, character, runId, stats);
    StageRewardCardDraws.drawSettlementCards(owner, connection, character, runId, stageId,
        difficulty, rank, cardCount, stats, stage, rules);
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
