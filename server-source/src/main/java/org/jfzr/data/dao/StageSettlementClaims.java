// 【模块职责】在同一事务内确认所有者、选择和奖励，重放不重复授予。
// 【上游入口与下游输出】同一原版业务接口读取原有 SQLite 表；不改变表结构、返回码或客户端协议。
// 【线程模型与不变量】沿用每次调用的数据库连接和事务边界，不能越过角色与账号归属。
// 【安全修改指南（供人类与轻量 AI 阅读）】改结算或查询同时检查成功、拒绝和回滚路径，不使用真实存档。
package org.jfzr.data.dao;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.List;
import java.util.Map.Entry;
import org.jfzr.balance.StageLedger;
import org.jfzr.economy.zenith.StageGoldJournal;
import org.jfzr.economy.zenith.UnifiedGameLedgerRepository;
import org.jfzr.feature.FeatureDb;

final class StageSettlementClaims {
  static StageSettlementDao.Claim claim(StageSettlementDao owner, long claimId, String claimKey, int claimIndex) {
    try (Connection connection = owner.db.open();
        Statement statement = connection.createStatement(); ) {
      statement.execute("PRAGMA busy_timeout=5000");
      statement.execute("BEGIN IMMEDIATE");

      try {
        return settleCardClaim(owner, connection, statement, claimId, claimKey, claimIndex);
      } catch (Exception failure) {
        statement.execute("ROLLBACK");
        throw failure;
      }

    } catch (Exception currentFailure) {
      throw new IllegalStateException("Claim stage settlement failed", currentFailure);
    }
  }

  static org.jfzr.balance.SoloBalance.Bonus creditSolo(StageSettlementDao owner,
      Connection connection, long character, String run, StageSettlementDao.Run stage) throws Exception {
    org.jfzr.balance.SoloProgressionPolicy.clear(
        connection, character, run, stage.stageId(), stage.stageLevel());
    String tier = stage.rank();
    try (var findSoloRunPerformance =
        connection.prepareStatement(
            "SELECT tier FROM solo_run_performance WHERE character_id=? AND run_id=?")) {
      findSoloRunPerformance.setLong(1, character);
      findSoloRunPerformance.setString(2, run);
      try (var rows = findSoloRunPerformance.executeQuery()) {
        if (rows.next()) {
          tier = rows.getString(1);
        }
      }
    }
    boolean first;
    try (var findSoloClearIncome =
        connection.prepareStatement(
            "SELECT 1 FROM solo_clear_income WHERE character_id=? AND stage_id=? LIMIT 1")) {
      findSoloClearIncome.setLong(1, character);
      findSoloClearIncome.setString(2, stage.stageId());
      try (var currentRows = findSoloClearIncome.executeQuery()) {
        first = !currentRows.next();
      }
    }
    var bonus = owner.db.solo().bonus(tier, stage.stageLevel(), first);
    try (var insertSoloClearIncome =
        connection.prepareStatement(
            "INSERT INTO solo_clear_income(character_id,run_id,stage_id,tier,first_clear,gold,cash,bound) VALUES(?,?,?,?,?,?,?,?)")) {
      insertSoloClearIncome.setLong(1, character);
      insertSoloClearIncome.setString(2, run);
      insertSoloClearIncome.setString(3, stage.stageId());
      insertSoloClearIncome.setString(4, tier);
      insertSoloClearIncome.setInt(5, first ? 1 : 0);
      insertSoloClearIncome.setInt(6, bonus.gold());
      insertSoloClearIncome.setInt(7, bonus.cash());
      insertSoloClearIncome.setInt(8, bonus.bound());
      insertSoloClearIncome.executeUpdate();
    }
    try (var updateAccount =
        connection.prepareStatement(
            "UPDATE account SET cash_point=cash_point+?,bound_cash_point=bound_cash_point+? WHERE id=(SELECT account_id FROM game_character WHERE id=?) AND cash_point<=2147483647-? AND bound_cash_point<=2147483647-?")) {
      updateAccount.setInt(1, bonus.cash());
      updateAccount.setInt(2, bonus.bound());
      updateAccount.setLong(3, character);
      updateAccount.setInt(4, bonus.cash());
      updateAccount.setInt(5, bonus.bound());
      if (updateAccount.executeUpdate() != 1) {
        throw new IllegalStateException(
            "No settlement wallet owner or native balance range exceeded");
      }
    }
    return bonus;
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

    if (claimIndex >= 0 && claimIndex < currentRun.cards().size()) {
      if (currentRun.chosenIndex() != null) {
        statement.execute("COMMIT");
        return new StageSettlementDao.Claim(
            currentRun.chosenIndex() == claimIndex ? "OK" : "ALREADY_CHOSEN",
            currentRun.chosenIndex() == claimIndex,
            currentRun,
            List.of(),
            currentGold,
            currentGold);
      }

      ArrayList entries = new ArrayList();
      long identifier = 0L;
      StageSettlementDao.Card currentCard = currentRun.cards().get(claimIndex);

      try {
        identifier =
            applyCardRewards(owner, connection, claimId, claimKey, claimIndex, currentCard, entries);
      } catch (RewardInventory.Full full) {
        statement.execute("ROLLBACK");
        return new StageSettlementDao.Claim(
            "INVENTORY_FULL", false, currentRun, List.of(), currentGold, currentGold);
      }

      return finishCardClaim(owner,
          connection,
          statement,
          claimId,
          claimKey,
          claimIndex,
          currentRun,
          currentGold,
          entries,
          identifier);
    }

    statement.execute("ROLLBACK");
    return new StageSettlementDao.Claim(
        "INVALID_INDEX", false, currentRun, List.of(), currentGold, currentGold);
  }

  static long applyCardRewards(StageSettlementDao owner,
      Connection connection,
      long claimId,
      String claimKey,
      int claimIndex,
      StageSettlementDao.Card currentCard,
      List entries)
      throws Exception {
    long identifier = 0L;
    for (int currentIndex = 0; currentIndex < currentCard.rewards().size(); currentIndex++) {
      StageSettlementDao.Reward currentReward = currentCard.rewards().get(currentIndex);
      if (currentReward.kind().equals("GOLD")) {
        identifier = Math.addExact(identifier, currentReward.gold());
      } else if (!currentReward.kind().equals("NONE")) {
        // Older saves may already contain an item card with a sampled quantity of zero.
        if ("ITEM".equals(currentReward.kind()) && currentReward.count() == 0) {
          continue;
        }

        List currentEntries =
            RewardInventory.give(
                connection, claimId, currentReward.itemId(), currentReward.count());
        entries.addAll(currentEntries);

        applyCardRewardMetadata(connection, claimId, currentReward, currentEntries);

        markCardRewardItem(connection, claimId, claimKey, claimIndex, currentIndex, currentEntries);
      }
    }
    if (owner.db.solo().enabled()) {
      entries.addAll(
          RewardInventory.give(connection, claimId, org.jfzr.balance.EnhanceService.MATERIAL, 2));
    }

    return identifier;
  }

  static void applyCardRewardMetadata(
      Connection connection,
      long claimId,
      StageSettlementDao.Reward currentReward,
      List currentEntries)
      throws Exception {
    for (FeatureDb.InventoryChange inventoryChange :
        (java.lang.Iterable<FeatureDb.InventoryChange>) (java.lang.Iterable<?>) (currentEntries)) {
      if (!currentReward.grade().isBlank()) {
        try (PreparedStatement updateCharacterInventory =
            connection.prepareStatement(
                "UPDATE character_inventory SET grade=? WHERE id=? AND character_id=?")) {
          updateCharacterInventory.setString(1, currentReward.grade());
          updateCharacterInventory.setLong(2, inventoryChange.item().id());
          updateCharacterInventory.setLong(3, claimId);
          updateCharacterInventory.executeUpdate();
        }
      }

      for (Entry entry : currentReward.statuses().entrySet()) {
        try (PreparedStatement insertEquipmentInstanceStatus =
            connection.prepareStatement(
                ("INSERT OR REPLACE INTO equipment_instance_status(instance_id,kind,statu"
                    + "s_key,value,source) VALUES(?,'STATUS',?,?,'stage-settlement')"))) {
          insertEquipmentInstanceStatus.setLong(1, inventoryChange.item().id());
          insertEquipmentInstanceStatus.setString(2, (String) entry.getKey());
          insertEquipmentInstanceStatus.setDouble(3, (Double) entry.getValue());
          insertEquipmentInstanceStatus.executeUpdate();
        }
      }
    }
  }

  static void markCardRewardItem(
      Connection connection,
      long claimId,
      String claimKey,
      int claimIndex,
      int currentIndex,
      List currentEntries)
      throws Exception {
    try (PreparedStatement updateStageSettlementReward =
        connection.prepareStatement(
            "UPDATE stage_settlement_reward SET inventory_id=? WHERE character_id=? AND run_id=? AND card_index=? AND reward_index=?")) {
      updateStageSettlementReward.setLong(
          1, ((FeatureDb.InventoryChange) currentEntries.getFirst()).item().id());
      updateStageSettlementReward.setLong(2, claimId);
      updateStageSettlementReward.setString(3, claimKey);
      updateStageSettlementReward.setInt(4, claimIndex);
      updateStageSettlementReward.setInt(5, currentIndex);
      updateStageSettlementReward.executeUpdate();
    }
  }

  static StageSettlementDao.Claim finishCardClaim(StageSettlementDao owner,
      Connection connection,
      Statement statement,
      long claimId,
      String claimKey,
      int claimIndex,
      StageSettlementDao.Run currentRun,
      long currentGold,
      List entries,
      long identifier)
      throws Exception {
    long cardGold = identifier;
    var walletBefore = StageLedger.wallet(connection, claimId);
    var xpBefore = CharacterProgressionDao.state(connection, claimId);
    var spec = StageLedger.read(connection, currentRun.stageId(), currentRun.difficulty());
    if (spec.netXp() > 0) {
      CharacterProgressionDao.grant(
          connection, claimId, "stage:clear:" + claimKey, spec.netXp(), "STAGE_CLEAR");
    }

    var extra =
        owner.db.solo().enabled()
            ? creditSolo(owner, connection, claimId, claimKey, currentRun)
            : new org.jfzr.balance.SoloBalance.Bonus(0, 0, 0);
    identifier = Math.addExact(identifier, Math.addExact(spec.netGold(), extra.gold()));
    long addExact = Math.addExact(currentGold, identifier);
    if (addExact > Integer.MAX_VALUE) {
      throw new IllegalStateException("Settlement exceeds native gold range");
    }

    persistCardGoldAndSelection(connection, claimId, claimKey, claimIndex, addExact);
    StageSettlementDao.Run localRun = StageSettlementHistory.load(connection, claimId, claimKey);
    long localGold = RewardInputs.gold(connection, claimId, "Unknown settlement character");
    long bridge = StageSettlementPreparation.readSoloXpBridge(connection, claimId, claimKey);
    var walletAfter = StageLedger.wallet(connection, claimId);
    StageLedger.write(
        connection,
        claimId,
        claimKey,
        walletBefore,
        walletAfter,
        spec,
        cardGold,
        extra.gold(),
        extra.cash(),
        extra.bound(),
        bridge);
    if (owner.db.solo().enabled() && UnifiedGameLedgerRepository.enabled() && identifier > 0) {
      StageGoldJournal.record(
          connection, claimId, claimKey, walletBefore.gold(), walletAfter.gold(), identifier);
    }
    var xpAfter = CharacterProgressionDao.state(connection, claimId);
    var xp =
        new CharacterProgressionDao.Change(
            true, xpBefore, xpAfter, walletAfter.xp() - walletBefore.xp());
    statement.execute("COMMIT");
    return new StageSettlementDao.Claim(
        "OK", false, localRun, List.copyOf(entries), currentGold, localGold, xp);
  }

  static void persistCardGoldAndSelection(
      Connection connection, long claimId, String claimKey, int claimIndex, long addExact)
      throws Exception {
    try (PreparedStatement updateGameCharacter =
        connection.prepareStatement("UPDATE game_character SET gold=? WHERE id=?")) {
      updateGameCharacter.setLong(1, addExact);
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
