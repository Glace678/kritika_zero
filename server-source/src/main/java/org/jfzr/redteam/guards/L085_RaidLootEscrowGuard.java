// 【模块职责】提供多人团本通关结算的独立待领托管守卫与幂等补领入口，消除满包丢奖与周 CD 逃逸。
// 【上游入口与下游输出】可由 RaidInstanceService 单行委托或独立调用；经 L085_RaidLootEscrowStore 读写 SQLite。
// 【线程模型与不变量】所有写路径走 P12WaveStateDao.runAtomic 单事务；仅内层道具 Savepoint 可回滚，只读查询绝不建表。
// 【安全修改指南（供人类与轻量 AI 阅读）】变更结算或补领契约后运行 WorldBossRaidRewardRaceTest 与 L085_RaidLootEscrowGuardTest。
package org.jfzr.redteam.guards;

import java.sql.Connection;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.List;
import org.jfzr.data.dao.P12WaveStateDao;
import org.jfzr.data.dao.P12WaveStateDao.BusinessRejectionException;
import org.jfzr.data.dao.RewardInventory;
import org.jfzr.feature.SoloRaidDirector;
import org.jfzr.pvp.RaidInstanceService;
import org.jfzr.redteam.guards.L085_RaidLootEscrowStore.PendingItemRow;
import org.jfzr.redteam.guards.L085_RaidLootEscrowStore.RaidHeader;

public final class L085_RaidLootEscrowGuard {
  public static final String PENDING_TABLE = L085_RaidLootEscrowStore.PENDING_TABLE;
  public static final String STATUS_PENDING = L085_RaidLootEscrowStore.STATUS_PENDING;
  public static final String STATUS_CLAIMED = L085_RaidLootEscrowStore.STATUS_CLAIMED;
  private static final String ERR_INVENTORY_FULL = "raid_inventory_full";

  public enum SettleMode {
    ESCROW_PENDING_LOOT,
    STRICT_ALL_OR_NOTHING
  }

  public record PendingLootEntry(
      long id, int raidSerial, String regionId, String weekKey, int characterId,
      String bossItemId, int bossItemQty, String status, long createdAt, long claimedAt) {}

  public record GuardedClearOutcome(
      int raidSerial, String regionId, String weekKey, SettleMode mode,
      List<RaidInstanceService.RaidLootGrant> grants,
      List<Integer> lockedOutMembers, List<Integer> escrowedMembers) {
    public RaidInstanceService.RaidClearOutcome toRaidClearOutcome() {
      return new RaidInstanceService.RaidClearOutcome(
          raidSerial, regionId, weekKey, grants, lockedOutMembers, escrowedMembers);
    }
  }

  public record ClaimOutcome(
      int characterId, int raidSerial, int claimedCount, int totalItemQty, List<Long> claimedIds) {}

  private L085_RaidLootEscrowGuard() {}

  public static void ensureSchema(Connection conn) throws SQLException {
    L085_RaidLootEscrowStore.ensureSchema(conn);
  }

  public static GuardedClearOutcome settleRaidClearGuarded(
      P12WaveStateDao dao, int raidSerial, String weekKey,
      long goldPool, long diaPool, String bossItemId, int bossItemQty) {
    return settleRaidClearGuarded(
        dao, raidSerial, weekKey, goldPool, diaPool, bossItemId, bossItemQty,
        SettleMode.ESCROW_PENDING_LOOT);
  }

  public static GuardedClearOutcome settleRaidClearGuarded(
      P12WaveStateDao dao, int raidSerial, String weekKey,
      long goldPool, long diaPool, String bossItemId, int bossItemQty, SettleMode mode) {
    String normalizedWeek = SoloRaidDirector.normalizeWeekKey(weekKey);
    String itemId = (bossItemId == null || bossItemId.isBlank()) ? "" : bossItemId;
    boolean invalidQty = itemId.isEmpty() ? bossItemQty < 0 : bossItemQty <= 0;
    if (dao == null || raidSerial <= 0 || normalizedWeek == null
        || goldPool < 0L || diaPool < 0L || invalidQty) {
      throw new BusinessRejectionException("Invalid raid clear parameters");
    }
    SettleMode effectiveMode = mode == null ? SettleMode.ESCROW_PENDING_LOOT : mode;
    return dao.runAtomic(true, conn -> settleClearAtomic(
        conn, raidSerial, normalizedWeek, goldPool, diaPool, itemId, bossItemQty, effectiveMode));
  }

  public static ClaimOutcome claimPendingLoot(
      P12WaveStateDao dao, int characterId, int raidSerial) throws RewardInventory.Full {
    if (dao == null || characterId <= 0 || raidSerial <= 0) {
      throw new BusinessRejectionException("Invalid pending loot claim parameters");
    }
    try {
      return dao.runAtomic(true, conn -> claimPendingAtomic(conn, characterId, raidSerial));
    } catch (BusinessRejectionException rejected) {
      if (ERR_INVENTORY_FULL.equals(rejected.getMessage())) {
        throw new RewardInventory.Full();
      }
      throw rejected;
    }
  }

  public static List<PendingLootEntry> listPendingLoot(P12WaveStateDao dao, int characterId) {
    if (dao == null || characterId <= 0) {
      return List.of();
    }
    return dao.runRead(conn -> L085_RaidLootEscrowStore.queryPendingEntries(conn, characterId));
  }

  private static GuardedClearOutcome settleClearAtomic(
      Connection conn, int raidSerial, String weekKey, long goldPool, long diaPool,
      String bossItemId, int bossItemQty, SettleMode mode) throws SQLException {
    L085_RaidLootEscrowStore.ensureSchema(conn);
    RaidHeader header = loadAndValidateRaidHeader(conn, raidSerial);
    List<Integer> contributors = L085_RaidLootEscrowStore.loadContributingMemberIds(conn, raidSerial);
    List<Integer> eligible = new ArrayList<>();
    List<Integer> locked = new ArrayList<>();
    for (int id : contributors) {
      if (L085_RaidLootEscrowStore.isLockedOut(conn, id, header.regionId(), weekKey)) {
        locked.add(id);
      } else {
        eligible.add(id);
      }
    }
    if (eligible.isEmpty()) {
      throw new BusinessRejectionException("No eligible contributing members for raid: " + raidSerial);
    }
    return distributeMembersAndClear(
        conn, raidSerial, header.regionId(), weekKey,
        goldPool, diaPool, bossItemId, bossItemQty, mode, eligible, locked);
  }

  private static RaidHeader loadAndValidateRaidHeader(Connection conn, int raidSerial)
      throws SQLException {
    if (!L085_RaidLootEscrowStore.tableExists(conn, "raid_instance")) {
      throw new BusinessRejectionException("Raid not found: " + raidSerial);
    }
    RaidHeader header = L085_RaidLootEscrowStore.queryRaidHeader(conn, raidSerial);
    if (header == null) {
      throw new BusinessRejectionException("Raid not found: " + raidSerial);
    }
    String normalizedRegion = SoloRaidDirector.normalizeRegionId(header.regionId());
    if (normalizedRegion == null) {
      throw new BusinessRejectionException("Invalid raid clear parameters");
    }
    if (!"IN_PROGRESS".equals(header.state())) {
      throw new BusinessRejectionException(
          "Raid cannot settle while " + header.state() + ": " + raidSerial);
    }
    if (header.currentPhase() < header.maxPhases()) {
      throw new BusinessRejectionException(
          "Raid phases incomplete (" + header.currentPhase() + "/" + header.maxPhases() + "): "
              + raidSerial);
    }
    return new RaidHeader(normalizedRegion, header.state(), header.currentPhase(), header.maxPhases());
  }

  private static GuardedClearOutcome distributeMembersAndClear(
      Connection conn, int raidSerial, String regionId, String weekKey,
      long goldPool, long diaPool, String bossItemId, int bossItemQty,
      SettleMode mode, List<Integer> eligible, List<Integer> locked) throws SQLException {
    long now = System.currentTimeMillis();
    List<RaidInstanceService.RaidLootGrant> grants = new ArrayList<>();
    List<Integer> escrowedMembers = new ArrayList<>();
    int count = eligible.size();
    for (int i = 0; i < count; i++) {
      int memberId = eligible.get(i);
      long gold = (goldPool / count) + (i < (goldPool % count) ? 1L : 0L);
      long dia = (diaPool / count) + (i < (diaPool % count) ? 1L : 0L);
      boolean escrowed = settleSingleMember(
          conn, raidSerial, regionId, weekKey, memberId, gold, dia, bossItemId, bossItemQty, mode, now);
      grants.add(new RaidInstanceService.RaidLootGrant(memberId, gold, dia, bossItemId));
      if (escrowed) {
        escrowedMembers.add(memberId);
      }
    }
    L085_RaidLootEscrowStore.markRaidCleared(conn, raidSerial, now);
    return new GuardedClearOutcome(
        raidSerial, regionId, weekKey, mode,
        List.copyOf(grants), List.copyOf(locked), List.copyOf(escrowedMembers));
  }

  private static boolean settleSingleMember(
      Connection conn, int raidSerial, String regionId, String weekKey,
      int characterId, long gold, long dia, String bossItemId, int bossItemQty,
      SettleMode mode, long now) throws SQLException {
    L085_RaidLootEscrowStore.upsertLockout(conn, characterId, regionId, weekKey, raidSerial, now);
    L085_RaidLootEscrowStore.insertLootLog(
        conn, raidSerial, regionId, weekKey, characterId, gold, dia, bossItemId, now);
    L085_RaidLootEscrowStore.creditWalletIfPresent(conn, characterId, gold, dia);
    if (bossItemId.isEmpty()) {
      return false;
    }
    if (mode == SettleMode.STRICT_ALL_OR_NOTHING) {
      grantItemStrict(conn, characterId, bossItemId, bossItemQty);
      return false;
    }
    return grantItemOrEscrow(
        conn, raidSerial, regionId, weekKey, characterId, bossItemId, bossItemQty, now);
  }

  private static void grantItemStrict(
      Connection conn, int characterId, String bossItemId, int bossItemQty) throws SQLException {
    try {
      RewardInventory.give(conn, characterId, bossItemId, bossItemQty);
    } catch (RewardInventory.Full full) {
      throw new BusinessRejectionException(ERR_INVENTORY_FULL);
    } catch (SQLException | RuntimeException failure) {
      throw failure;
    } catch (Exception failure) {
      throw new SQLException("Raid reward inventory grant failed", failure);
    }
  }

  private static boolean grantItemOrEscrow(
      Connection conn, int raidSerial, String regionId, String weekKey,
      int characterId, String bossItemId, int bossItemQty, long now) throws SQLException {
    L085_RaidLootEscrowStore.execSql(conn, "SAVEPOINT " + L085_RaidLootEscrowStore.ITEM_GRANT_SAVEPOINT);
    try {
      RewardInventory.give(conn, characterId, bossItemId, bossItemQty);
      L085_RaidLootEscrowStore.execSql(
          conn, "RELEASE SAVEPOINT " + L085_RaidLootEscrowStore.ITEM_GRANT_SAVEPOINT);
      return false;
    } catch (RewardInventory.Full full) {
      L085_RaidLootEscrowStore.rollbackAndReleaseSavepoint(conn);
      L085_RaidLootEscrowStore.insertPendingLoot(
          conn, raidSerial, regionId, weekKey, characterId, bossItemId, bossItemQty, now);
      return true;
    } catch (SQLException | RuntimeException failure) {
      L085_RaidLootEscrowStore.cleanupSavepointOnError(conn, failure);
      throw failure;
    } catch (Exception failure) {
      L085_RaidLootEscrowStore.cleanupSavepointOnError(conn, failure);
      throw new SQLException("Raid reward inventory grant failed", failure);
    }
  }

  private static ClaimOutcome claimPendingAtomic(Connection conn, int characterId, int raidSerial)
      throws SQLException {
    L085_RaidLootEscrowStore.ensureSchema(conn);
    List<PendingItemRow> rows =
        L085_RaidLootEscrowStore.queryPendingItemsForClaim(conn, characterId, raidSerial);
    if (rows.isEmpty()) {
      return new ClaimOutcome(characterId, raidSerial, 0, 0, List.of());
    }
    long now = System.currentTimeMillis();
    List<Long> claimedIds = new ArrayList<>();
    int totalQty = 0;
    for (PendingItemRow row : rows) {
      if (!L085_RaidLootEscrowStore.markPendingClaimed(conn, row.id(), now)) {
        continue;
      }
      grantItemStrict(conn, characterId, row.bossItemId(), row.bossItemQty());
      claimedIds.add(row.id());
      totalQty += row.bossItemQty();
    }
    return new ClaimOutcome(characterId, raidSerial, claimedIds.size(), totalQty, List.copyOf(claimedIds));
  }
}
