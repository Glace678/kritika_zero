// 【模块职责】在同一事务内确认所有者、选择和奖励，重放不重复授予。
// 【上游入口与下游输出】同一原版业务接口读取原有 SQLite 表；不改变表结构、返回码或客户端协议。
// 【线程模型与不变量】沿用每次调用的数据库连接和事务边界，不能越过角色与账号归属。
// 【安全修改指南（供人类与轻量 AI 阅读）】改结算或查询同时检查成功、拒绝和回滚路径，不使用真实存档。
package org.jfzr.data.dao;

import java.sql.Connection;
import java.sql.SQLException;
import java.sql.PreparedStatement;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.List;
import org.jfzr.balance.SoloBalance;
import org.jfzr.balance.SoloProgressionPolicy;
import org.jfzr.balance.StageLedger;
import org.jfzr.economy.zenith.StageGoldJournal;
import org.jfzr.economy.zenith.UnifiedGameLedgerRepository;
import org.jfzr.feature.FeatureDb;

final class StageSettlementClaims {
  static StageSettlementDao.Claim claim(StageSettlementDao owner, long claimId, String claimKey, int claimIndex) {
    try (Connection connection = owner.db.open();
        Statement statement = connection.createStatement()) {
      statement.execute("PRAGMA busy_timeout=5000");
      statement.execute("BEGIN IMMEDIATE");

      try {
        return settleCardClaim(owner, connection, statement, claimId, claimKey, claimIndex);
      } catch (Exception failure) {
        TransactionRollback.statement(statement, failure);
        throw failure;
      }
    } catch (Exception currentFailure) {
      throw new IllegalStateException("Claim stage settlement failed", currentFailure);
    }
  }

  static SoloBalance.Bonus creditSolo(StageSettlementDao owner, Connection db,
      long role, String run, StageSettlementDao.Run stage) throws Exception {
    SoloProgressionPolicy.clear(db, role, run, stage.stageId(), stage.stageLevel());
    String tier = soloTier(db, role, run, stage.rank());
    boolean first = firstSoloClear(db, role, stage.stageId());
    var bonus = owner.db.solo().bonus(tier, stage.stageLevel(), first);
    recordSoloIncome(db, role, run, stage.stageId(), tier, first, bonus);
    creditSoloWallet(db, role, bonus);
    return bonus;
  }

  private static String soloTier(Connection db, long role, String run, String fallback) throws SQLException {
    String sql = "SELECT tier FROM solo_run_performance WHERE character_id=? AND run_id=?";
    try (var query = db.prepareStatement(sql)) {
      query.setLong(1, role);
      query.setString(2, run);
      try (var result = query.executeQuery()) {
        return result.next() ? result.getString(1) : fallback;
      }
    }
  }

  private static boolean firstSoloClear(Connection db, long role, String stage) throws SQLException {
    String sql = "SELECT 1 FROM solo_clear_income WHERE character_id=? AND stage_id=? LIMIT 1";
    try (var query = db.prepareStatement(sql)) {
      query.setLong(1, role);
      query.setString(2, stage);
      try (var result = query.executeQuery()) {
        return !result.next();
      }
    }
  }

  private static void recordSoloIncome(Connection db, long role, String run, String stage, String tier,
      boolean first, SoloBalance.Bonus bonus) throws SQLException {
    String sql = """
        INSERT INTO solo_clear_income(character_id,run_id,stage_id,tier,first_clear,gold,cash,bound)
        VALUES(?,?,?,?,?,?,?,?)
        """;
    try (var income = db.prepareStatement(sql)) {
      income.setLong(1, role);
      income.setString(2, run);
      income.setString(3, stage);
      income.setString(4, tier);
      income.setInt(5, first ? 1 : 0);
      income.setInt(6, bonus.gold());
      income.setInt(7, bonus.cash());
      income.setInt(8, bonus.bound());
      StageSettlementHistory.requireWrite(income, "solo clear receipt");
    }
  }

  private static void creditSoloWallet(Connection db, long role, SoloBalance.Bonus bonus)
      throws SQLException {
    String sql = """
        UPDATE account SET cash_point=cash_point+?,bound_cash_point=bound_cash_point+?
        WHERE id=(SELECT account_id FROM game_character WHERE id=?)
          AND cash_point<=2147483647-? AND bound_cash_point<=2147483647-?
        """;
    try (var wallet = db.prepareStatement(sql)) {
      wallet.setInt(1, bonus.cash());
      wallet.setInt(2, bonus.bound());
      wallet.setLong(3, role);
      wallet.setInt(4, bonus.cash());
      wallet.setInt(5, bonus.bound());
      if (wallet.executeUpdate() != 1) {
        throw new IllegalStateException("No settlement wallet owner or native balance range exceeded");
      }
    }
  }

  static StageSettlementDao.Claim settleCardClaim(StageSettlementDao owner,
      Connection connection, Statement statement, long claimId, String claimKey, int claimIndex)
      throws Exception {
    StageSettlementDao.Run currentRun = StageSettlementHistory.load(connection, claimId, claimKey);
    long currentGold = RewardInputs.gold(connection, claimId, "Unknown settlement character");
    if (currentRun == null) {
      statement.execute("ROLLBACK");
      return new StageSettlementDao.Claim(
          "NOT_PREPARED", false, null, List.of(), currentGold, currentGold);
    }

    if (claimIndex < 0 || claimIndex >= currentRun.cards().size()) {
      statement.execute("ROLLBACK");
      return new StageSettlementDao.Claim(
          "INVALID_INDEX", false, currentRun, List.of(), currentGold, currentGold);
    }
    if (currentRun.chosenIndex() != null) {
      statement.execute("COMMIT");
      boolean sameCard = currentRun.chosenIndex() == claimIndex;
      return new StageSettlementDao.Claim(
          sameCard ? "OK" : "ALREADY_CHOSEN", sameCard, currentRun, List.of(), currentGold, currentGold);
    }

    var entries = new ArrayList<FeatureDb.InventoryChange>();
    long cardGold;
    try {
      var card = currentRun.cards().get(claimIndex);
      cardGold = applyCardRewards(owner, connection, claimId, claimKey, claimIndex, card, entries);
    } catch (RewardInventory.Full full) {
      statement.execute("ROLLBACK");
      return new StageSettlementDao.Claim(
          "INVENTORY_FULL", false, currentRun, List.of(), currentGold, currentGold);
    }
    return finishCardClaim(
        owner, connection, statement, claimId, claimKey, claimIndex,
        currentRun, currentGold, entries, cardGold);
  }

  static long applyCardRewards(StageSettlementDao owner, Connection db, long role, String run,
      int selected, StageSettlementDao.Card card, List<FeatureDb.InventoryChange> entries) throws Exception {
    long gold = 0;
    for (int index = 0; index < card.rewards().size(); index++) {
      var reward = card.rewards().get(index);
      if (reward.kind().equals("GOLD")) {
        gold = Math.addExact(gold, reward.gold());
        continue;
      }
      // Old saved boards can contain an item card with a sampled quantity of zero.
      if (reward.kind().equals("NONE") || (reward.kind().equals("ITEM") && reward.count() == 0)) {
        continue;
      }
      var outcome = RewardInventory.giveWithOutcome(
          db, role, reward.itemId(), reward.count(), reward.grade(), 0, reward.statuses().isEmpty());
      entries.addAll(outcome.all());
      for (var item : outcome.created()) {
        applyRewardMetadata(db, role, item.item().id(), reward);
      }
      markCardRewardItem(db, role, run, selected, index, outcome.all().getFirst().item().id());
    }
    if (owner.db.solo().enabled()) {
      entries.addAll(RewardInventory.give(db, role, org.jfzr.balance.EnhanceService.MATERIAL, 2));
    }
    return gold;
  }

  private static void applyRewardMetadata(
      Connection db, long role, long item, StageSettlementDao.Reward reward) throws SQLException {
    if (reward.grade() != null && !reward.grade().isBlank()) {
      String sql = "UPDATE character_inventory SET grade=? WHERE id=? AND character_id=?";
      try (var grade = db.prepareStatement(sql)) {
        grade.setString(1, reward.grade());
        grade.setLong(2, item);
        grade.setLong(3, role);
        StageSettlementHistory.requireWrite(grade, "item grade");
      }
    }
    if (reward.statuses().isEmpty()) {
      return;
    }
    String sql = "INSERT OR REPLACE INTO equipment_instance_status(instance_id,kind,status_key,value,source)"
        + " VALUES(?,'STATUS',?,?,?)";
    try (var status = db.prepareStatement(sql)) {
      status.setLong(1, item);
      status.setString(4, MonsterLootDao.Item.DEFAULT_STATUS_SOURCE);
      for (var entry : reward.statuses().entrySet()) {
        status.setString(2, entry.getKey());
        status.setDouble(3, entry.getValue());
        StageSettlementHistory.requireWrite(status, "item status");
      }
    }
  }

  private static void markCardRewardItem(
      Connection db, long role, String run, int card, int reward, long item) throws SQLException {
    String sql = "UPDATE stage_settlement_reward SET inventory_id=?"
        + " WHERE character_id=? AND run_id=? AND card_index=? AND reward_index=?";
    try (var link = db.prepareStatement(sql)) {
      link.setLong(1, item);
      link.setLong(2, role);
      link.setString(3, run);
      link.setInt(4, card);
      link.setInt(5, reward);
      StageSettlementHistory.requireWrite(link, "card inventory link");
    }
  }

  static StageSettlementDao.Claim finishCardClaim(StageSettlementDao owner, Connection db,
      Statement transaction, long role, String run, int selectedCard, StageSettlementDao.Run board,
      long oldGold, List<FeatureDb.InventoryChange> items, long cardGold) throws Exception {
    var walletBefore = StageLedger.wallet(db, role);
    var xpBefore = CharacterProgressionDao.state(db, role);
    var stage = StageLedger.read(db, board.stageId(), board.difficulty());
    var effectiveStage = alreadySettledByClearCommit(db, role, run)
        ? new StageLedger.Native(0L, 0L, 0L, 0L)
        : stage;
    if (effectiveStage.netXp() > 0) {
      CharacterProgressionDao.grant(
          db, role, "stage:clear:" + run, effectiveStage.netXp(), "STAGE_CLEAR");
    }
    var solo = owner.db.solo().enabled()
        ? creditSolo(owner, db, role, run, board) : new SoloBalance.Bonus(0, 0, 0);
    long credited = Math.addExact(cardGold, Math.addExact(effectiveStage.netGold(), solo.gold()));
    long newGold = Math.addExact(oldGold, credited);
    if (newGold > Integer.MAX_VALUE) {
      throw new IllegalStateException("Settlement exceeds native gold range");
    }

    persistCardGoldAndSelection(db, role, run, selectedCard, newGold);
    var savedBoard = StageSettlementHistory.load(db, role, run);
    long savedGold = RewardInputs.gold(db, role, "Unknown settlement character");
    long bridge = StageSettlementPreparation.readSoloXpBridge(db, role, run);
    var walletAfter = StageLedger.wallet(db, role);
    StageLedger.write(db, role, run, walletBefore, walletAfter, effectiveStage, cardGold,
        solo.gold(), solo.cash(), solo.bound(), bridge);
    if (UnifiedGameLedgerRepository.enabled()) {
      recordUnifiedSettlementLedger(db, role, run, walletBefore, walletAfter, credited, solo);
    }
    var xpAfter = CharacterProgressionDao.state(db, role);
    var xp = new CharacterProgressionDao.Change(
        true, xpBefore, xpAfter, walletAfter.xp() - walletBefore.xp());
    transaction.execute("COMMIT");
    return new StageSettlementDao.Claim("OK", false, savedBoard, List.copyOf(items), oldGold, savedGold, xp);
  }

  private static void recordUnifiedSettlementLedger(
      Connection db,
      long role,
      String run,
      StageLedger.Wallet walletBefore,
      StageLedger.Wallet walletAfter,
      long creditedGold,
      SoloBalance.Bonus solo)
      throws SQLException {
    if (creditedGold > 0) {
      StageGoldJournal.record(db, role, run, walletBefore.gold(), walletAfter.gold(), creditedGold);
    }
    if (solo.cash() <= 0 && solo.bound() <= 0) {
      return;
    }
    long accountId = accountId(db, role);
    if (solo.cash() > 0) {
      StageGoldJournal.recordSoloCash(
          db, accountId, role, run, walletBefore.cash(), walletAfter.cash(), solo.cash());
    }
    if (solo.bound() > 0) {
      StageGoldJournal.recordSoloBoundCash(
          db, accountId, role, run, walletBefore.bound(), walletAfter.bound(), solo.bound());
    }
  }

  private static long accountId(Connection db, long role) throws SQLException {
    try (var query = db.prepareStatement("SELECT account_id FROM game_character WHERE id=?")) {
      query.setLong(1, role);
      try (var rows = query.executeQuery()) {
        if (!rows.next()) {
          throw new SQLException("Unknown settlement character");
        }
        return rows.getLong(1);
      }
    }
  }

  private static boolean alreadySettledByClearCommit(Connection db, long role, String run)
      throws SQLException {
    try (var check = db.prepareStatement(
        "SELECT 1 FROM sqlite_master WHERE type='table' AND name='stage_clear_commit' LIMIT 1");
        var tables = check.executeQuery()) {
      if (!tables.next()) {
        return false;
      }
    }
    try (var query = db.prepareStatement(
        "SELECT 1 FROM stage_clear_commit WHERE character_id=? AND run_id=? LIMIT 1")) {
      query.setLong(1, role);
      query.setString(2, run);
      try (var rows = query.executeQuery()) {
        return rows.next();
      }
    }
  }

  static void persistCardGoldAndSelection(
      Connection connection, long claimId, String claimKey, int claimIndex, long newGold)
      throws Exception {
    try (PreparedStatement updateGameCharacter =
        connection.prepareStatement("UPDATE game_character SET gold=? WHERE id=?")) {
      updateGameCharacter.setLong(1, newGold);
      updateGameCharacter.setLong(2, claimId);
      if (updateGameCharacter.executeUpdate() != 1) {
        throw new IllegalStateException("Settlement character disappeared");
      }
    }

    try (PreparedStatement updateStageSettlementRun =
        connection.prepareStatement(
            "UPDATE stage_settlement_run SET chosen_index=?,claimed_at=CURRENT_TIMESTAMP WHERE character_id=? AND run_id=? AND chosen_index IS NULL")) {
      updateStageSettlementRun.setInt(1, claimIndex);
      updateStageSettlementRun.setLong(2, claimId);
      updateStageSettlementRun.setString(3, claimKey);
      if (updateStageSettlementRun.executeUpdate() != 1) {
        throw new IllegalStateException("Settlement claimed concurrently");
      }
    }
  }
}
