// 【模块职责】在通关事务中写个人掉落、货币与每周记录。
// 【上游与下游】战斗结算交入真实成员和奖励；按旧规则写库存与战利品日志。
// 【线程与不变量】每位成员的发放使用自己的保存点；失败不能伪写周锁。
// 【修改指南】改奖励/回滚时重跑库存保存点与重复通关场景，不改数值。
package org.jfzr.pvp;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.List;
import org.jfzr.data.dao.P12WaveStateDao.BusinessRejectionException;
import org.jfzr.data.dao.P12WaveStateDao;
import org.jfzr.data.dao.RaidTables;
import org.jfzr.data.dao.RewardInventory;
import org.jfzr.feature.SoloRaidDirector;
import org.jfzr.pvp.RaidInstanceService.RaidClearOutcome;
import org.jfzr.pvp.RaidInstanceService.RaidLootGrant;

final class RaidLootSettlement {
  private RaidLootSettlement() {}

  private static final String MEMBER_LOOT_SAVEPOINT = "raid_member_loot";

  static RaidClearOutcome completeRaidClear(
      P12WaveStateDao dao, int raidSerial, String weekKey,
      long goldPool, long diaPool, String bossItemId) {
    int qty = bossItemId == null || bossItemId.isBlank() ? 0 : 1;
    return completeRaidClear(dao, raidSerial, weekKey, goldPool, diaPool, bossItemId, qty);
  }

  static RaidClearOutcome completeRaidClear(
      P12WaveStateDao dao, int raidSerial, String weekKey,
      long goldPool, long diaPool, String bossItemId, int bossItemQty) {
    String normalizedWeek = SoloRaidDirector.normalizeWeekKey(weekKey);
    String itemId = bossItemId == null || bossItemId.isBlank() ? "" : bossItemId;
    boolean invalidQty = itemId.isEmpty() ? bossItemQty < 0 : bossItemQty <= 0;
    if (dao == null || raidSerial <= 0 || normalizedWeek == null
        || goldPool < 0L || diaPool < 0L || invalidQty) {
      throw new BusinessRejectionException("Invalid raid clear parameters");
    }
    return dao.runAtomic(true,
        conn -> completeClearAtomic(conn, raidSerial, normalizedWeek, goldPool, diaPool, itemId, bossItemQty));
  }

  private static RaidClearOutcome completeClearAtomic(
      Connection conn, int raidSerial, String weekKey,
      long goldPool, long diaPool, String bossItemId, int bossItemQty) throws SQLException {
    RaidTables.install(conn);
    String region = "";
    String state = "";
    int currentPhase = 0;
    int maxPhases = 0;
    try (PreparedStatement ps = conn.prepareStatement(
        "SELECT region_id, state, current_phase, max_phases FROM raid_instance WHERE raid_serial=?")) {
      ps.setInt(1, raidSerial);
      try (ResultSet rs = ps.executeQuery()) {
        if (!rs.next()) {
          throw new BusinessRejectionException("Raid not found: " + raidSerial);
        }
        region = rs.getString(1);
        state = rs.getString(2);
        currentPhase = rs.getInt(3);
        maxPhases = rs.getInt(4);
      }
    }
    String normalizedRegion = SoloRaidDirector.normalizeRegionId(region);
    if (normalizedRegion == null) {
      throw new BusinessRejectionException("Invalid raid clear parameters");
    }
    if (!"IN_PROGRESS".equals(state)) {
      throw new BusinessRejectionException("Raid cannot settle while " + state + ": " + raidSerial);
    }
    if (currentPhase < maxPhases) {
      throw new BusinessRejectionException(
          "Raid phases incomplete (" + currentPhase + "/" + maxPhases + "): " + raidSerial);
    }
    return distributeLootAndLock(
        conn, raidSerial, normalizedRegion, weekKey, goldPool, diaPool, bossItemId, bossItemQty);
  }

  // Note: preserves existing wallet ledger; authoritative RewardInventory migration belongs to a separate cross-boundary wave.
  private static RaidClearOutcome distributeLootAndLock(
      Connection conn, int raidSerial, String region, String weekKey,
      long goldPool, long diaPool, String bossItemId, int bossItemQty) throws SQLException {
    long now = System.currentTimeMillis();
    List<Integer> contributors = RaidInstanceStore.loadContributingMemberIds(conn, raidSerial);
    List<Integer> eligible = new ArrayList<>();
    List<Integer> locked = new ArrayList<>();
    for (int id : contributors) {
      if (RaidInstanceStore.isLockedOut(conn, id, region, weekKey)) {
        locked.add(id);
      } else {
        eligible.add(id);
      }
    }
    if (eligible.isEmpty()) {
      throw new BusinessRejectionException("No eligible contributing members for raid: " + raidSerial);
    }
    List<RaidLootGrant> grants = new ArrayList<>();
    List<Integer> inventoryFullMembers = new ArrayList<>();
    int count = eligible.size();
    for (int i = 0; i < count; i++) {
      int id = eligible.get(i);
      long gold = (goldPool / count) + (i < (goldPool % count) ? 1L : 0L);
      long dia = (diaPool / count) + (i < (diaPool % count) ? 1L : 0L);
      if (grantMemberLootWithSavepoint(
          conn, raidSerial, region, weekKey, id, gold, dia, bossItemId, bossItemQty, now)) {
        grants.add(new RaidLootGrant(id, gold, dia, bossItemId));
      } else {
        inventoryFullMembers.add(id);
      }
    }
    if (!inventoryFullMembers.isEmpty()) {
      RaidInstanceService.log.warn("[raid] clear rolled back due to full inventory: raidSerial={} region={} fullMembers={}",
          raidSerial, region, inventoryFullMembers);
      throw new BusinessRejectionException("raid_inventory_full");
    }
    try (PreparedStatement up = conn.prepareStatement(
        "UPDATE raid_instance SET state='CLEARED', current_phase=max_phases, updated_at=? "
            + "WHERE raid_serial=?")) {
      up.setLong(1, now);
      up.setInt(2, raidSerial);
      up.executeUpdate();
    }
    return new RaidClearOutcome(raidSerial, region, weekKey, grants, locked, inventoryFullMembers);
  }

  private static boolean grantMemberLootWithSavepoint(
      Connection conn, int raidSerial, String region, String weekKey,
      int characterId, long gold, long dia, String bossItemId, int bossItemQty, long now)
      throws SQLException {
    execSavepointSql(conn, "SAVEPOINT " + MEMBER_LOOT_SAVEPOINT);
    try {
      RaidInstanceStore.upsertLockout(conn, characterId, region, weekKey, raidSerial, now);
      RaidInstanceStore.insertLoot(conn, raidSerial, region, weekKey, characterId, gold, dia, bossItemId, now);
      PvpMatchStore.creditWalletIfPresent(conn, characterId, gold, dia);
      if (!bossItemId.isEmpty()) {
        RewardInventory.give(conn, characterId, bossItemId, bossItemQty);
      }
      execSavepointSql(conn, "RELEASE SAVEPOINT " + MEMBER_LOOT_SAVEPOINT);
      return true;
    } catch (RewardInventory.Full full) {
      rollbackAndReleaseSavepoint(conn);
      return false;
    } catch (SQLException | RuntimeException failure) {
      cleanupSavepointOnError(conn, failure);
      throw failure;
    } catch (Exception failure) {
      cleanupSavepointOnError(conn, failure);
      throw new SQLException("Raid reward inventory grant failed", failure);
    }
  }

  private static void execSavepointSql(Connection conn, String sql) throws SQLException {
    try (Statement stmt = conn.createStatement()) {
      stmt.execute(sql);
    }
  }

  private static void rollbackAndReleaseSavepoint(Connection conn) throws SQLException {
    execSavepointSql(conn, "ROLLBACK TO SAVEPOINT " + MEMBER_LOOT_SAVEPOINT);
    execSavepointSql(conn, "RELEASE SAVEPOINT " + MEMBER_LOOT_SAVEPOINT);
  }

  private static void cleanupSavepointOnError(Connection conn, Throwable failure) {
    try {
      rollbackAndReleaseSavepoint(conn);
    } catch (SQLException cleanupFailure) {
      failure.addSuppressed(cleanupFailure);
    }
  }
}
