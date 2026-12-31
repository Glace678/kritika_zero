// 【模块职责】统一团本翻牌前置贡献门禁与团本通关结算，满包时原子转入 L008PendingLootVault 兜底仓。
// 【上游入口与下游输出】CombatActionRouter 委派翻牌前置校验；结算读写 raid_instance/周锁定与 l008 待领仓。
// 【线程模型与不变量】raidSerial<=0 透传普通副本；结算与满包落盘处于同一 BEGIN IMMEDIATE 事务，零丢奖。
// 【安全修改指南（供人类与轻量 AI 阅读）】勿改存量 StageSettlementSync/RaidInstanceService；跑 L008 测试回归。
package org.jfzr.expansion.l008;

import java.sql.Connection;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.List;
import java.util.function.BiConsumer;
import org.jfzr.data.dao.P12WaveStateDao;
import org.jfzr.data.dao.P12WaveStateDao.BusinessRejectionException;
import org.jfzr.data.dao.RewardInventory;
import org.jfzr.feature.SoloRaidDirector;
import org.jfzr.game.GameContext;
import org.jfzr.game.StageSettlementSync;
import org.jfzr.protocol.Packet;
import org.jfzr.protocol.RoleListBuilder;
import org.jfzr.pvp.RaidInstanceService;
import org.jfzr.pvp.RaidInstanceService.RaidClearOutcome;
import org.jfzr.pvp.RaidInstanceService.RaidEvent;
import org.jfzr.pvp.RaidInstanceService.RaidEventListener;
import org.jfzr.pvp.RaidInstanceService.RaidEventType;
import org.jfzr.pvp.RaidInstanceService.RaidLootGrant;
import org.jfzr.session.Session;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

public final class L008RaidSettlementCoordinator {
  private static final Logger log = LoggerFactory.getLogger(L008RaidSettlementCoordinator.class);
  public static final int OP_SYSTEM_NOTICE = 3695;
  private static final String MEMBER_LOOT_SAVEPOINT = "l008_member_loot";

  private final P12WaveStateDao dao;
  private final L008ContributionPolicy policy;
  private final BiConsumer<Session, Packet> packetSender;

  public L008RaidSettlementCoordinator(P12WaveStateDao dao) {
    this(dao, L008ContributionPolicy.DEFAULT, (session, packet) -> {});
  }

  public L008RaidSettlementCoordinator(P12WaveStateDao dao, GameContext context) {
    this(
        dao,
        L008ContributionPolicy.DEFAULT,
        context == null ? (session, packet) -> {} : context::sendPacket);
  }

  public L008RaidSettlementCoordinator(
      P12WaveStateDao dao,
      L008ContributionPolicy policy,
      BiConsumer<Session, Packet> packetSender) {
    this.dao = dao;
    this.policy = policy == null ? L008ContributionPolicy.DEFAULT : policy;
    this.packetSender = packetSender == null ? (session, packet) -> {} : packetSender;
  }

  public record SettlementOutcome(
      int raidSerial,
      String regionId,
      String weekKey,
      List<RaidLootGrant> directGrants,
      List<Integer> lockedOutMembers,
      List<Integer> inventoryFullMembers,
      List<L008PendingLootVault.PendingLootEntry> pendingLootEntries,
      List<Integer> excludedNonContributors) {}

  public boolean guardStageSettlementOpen(
      StageSettlementSync sync, Session session, int raidSerial) {
    if (session == null) {
      return false;
    }
    if (raidSerial <= 0) {
      if (sync != null) {
        sync.open(session);
      }
      return true;
    }
    if (!L008AliveStateGate.isSessionAlive(session)) {
      sendNotice(session, "角色已阵亡，请复活后再开启翻牌结算");
      return false;
    }
    var evaluation =
        L008RaidContributionLedger.evaluateMember(dao, raidSerial, session.characterId(), policy);
    if (!evaluation.eligible()) {
      sendNotice(session, "团本有效贡献不足，无法开启翻牌结算");
      return false;
    }
    if (sync != null) {
      sync.open(session);
    }
    return true;
  }

  public boolean guardStageSettlementClaim(
      StageSettlementSync sync, Session session, byte[] payload, int raidSerial) {
    if (session == null) {
      return false;
    }
    if (raidSerial <= 0) {
      if (sync != null) {
        sync.claim(session, payload);
      }
      return true;
    }
    if (!L008AliveStateGate.isSessionAlive(session)) {
      sendNotice(session, "角色已阵亡，请复活后再领取翻牌奖励");
      return false;
    }
    var evaluation =
        L008RaidContributionLedger.evaluateMember(dao, raidSerial, session.characterId(), policy);
    if (!evaluation.eligible()) {
      sendNotice(session, "团本有效贡献不足，无法领取翻牌奖励");
      return false;
    }
    if (sync != null) {
      sync.claim(session, payload);
    }
    return true;
  }

  public static SettlementOutcome settleRaidClearWithFallback(
      P12WaveStateDao dao,
      int raidSerial,
      String weekKey,
      long goldPool,
      long diaPool,
      String bossItemId,
      int bossItemQty) {
    return settleRaidClearWithFallback(
        dao,
        raidSerial,
        weekKey,
        goldPool,
        diaPool,
        bossItemId,
        bossItemQty,
        L008ContributionPolicy.DEFAULT);
  }

  public static SettlementOutcome settleRaidClearWithFallback(
      P12WaveStateDao dao,
      int raidSerial,
      String weekKey,
      long goldPool,
      long diaPool,
      String bossItemId,
      int bossItemQty,
      L008ContributionPolicy policy) {
    String normalizedWeek = SoloRaidDirector.normalizeWeekKey(weekKey);
    String itemId = bossItemId == null || bossItemId.isBlank() ? "" : bossItemId.trim();
    boolean invalidQty = itemId.isEmpty() ? bossItemQty < 0 : bossItemQty <= 0;
    if (dao == null
        || raidSerial <= 0
        || normalizedWeek == null
        || goldPool < 0L
        || diaPool < 0L
        || invalidQty) {
      throw new BusinessRejectionException("Invalid raid clear parameters");
    }
    L008ContributionPolicy effectivePolicy = policy == null ? L008ContributionPolicy.DEFAULT : policy;
    SettlementOutcome outcome =
        dao.runAtomic(
            true,
            conn ->
                settleAtomic(
                    conn,
                    raidSerial,
                    normalizedWeek,
                    goldPool,
                    diaPool,
                    itemId,
                    bossItemQty,
                    effectivePolicy));
    notifyRaidCleared(outcome);
    return outcome;
  }

  public static List<L008PendingLootVault.PendingLootEntry> fallbackInventoryFullMembers(
      P12WaveStateDao dao,
      RaidClearOutcome outcome,
      long goldPool,
      long diaPool,
      String bossItemId,
      int bossItemQty) {
    if (dao == null || outcome == null || outcome.inventoryFullMembers().isEmpty()) {
      return List.of();
    }
    int totalEligible = outcome.grants().size() + outcome.inventoryFullMembers().size();
    if (totalEligible <= 0) {
      return List.of();
    }
    long perGold = Math.max(0L, goldPool) / totalEligible;
    long perDia = Math.max(0L, diaPool) / totalEligible;
    String itemId = bossItemId == null ? "" : bossItemId.trim();
    long now = System.currentTimeMillis();
    return dao.runAtomic(
        true,
        conn -> {
          List<L008PendingLootVault.PendingLootEntry> entries = new ArrayList<>();
          for (int memberId : outcome.inventoryFullMembers()) {
            entries.add(
                L008PendingLootVault.depositPendingLoot(
                    conn,
                    outcome.raidSerial(),
                    outcome.regionId(),
                    outcome.weekKey(),
                    memberId,
                    perGold,
                    perDia,
                    itemId,
                    bossItemQty,
                    now,
                    L008PendingLootVault.DEFAULT_TTL_MS));
          }
          return List.copyOf(entries);
        });
  }

  private static SettlementOutcome settleAtomic(
      Connection conn,
      int raidSerial,
      String weekKey,
      long goldPool,
      long diaPool,
      String bossItemId,
      int bossItemQty,
      L008ContributionPolicy policy)
      throws SQLException {
    L008RaidContributionLedger.ensureSchema(conn);
    L008PendingLootVault.ensureSchema(conn);
    var header = L008RaidLockoutBridge.loadAndValidateRaidHeader(conn, raidSerial);
    String region = SoloRaidDirector.normalizeRegionId(header.regionId());
    if (region == null) {
      throw new BusinessRejectionException("Invalid raid clear parameters");
    }
    List<Integer> contributors =
        L008RaidContributionLedger.loadEligibleMemberIds(conn, raidSerial, policy);
    List<Integer> excluded =
        L008RaidLockoutBridge.computeExcludedActiveMembers(conn, raidSerial, contributors);
    List<Integer> eligible = new ArrayList<>();
    List<Integer> locked = new ArrayList<>();
    for (int id : contributors) {
      if (L008RaidLockoutBridge.isLockedOut(conn, id, region, weekKey)) {
        locked.add(id);
      } else {
        eligible.add(id);
      }
    }
    if (eligible.isEmpty()) {
      throw new BusinessRejectionException("No eligible contributing members for raid: " + raidSerial);
    }
    return distributeAndMarkCleared(
        conn, raidSerial, region, weekKey, goldPool, diaPool, bossItemId, bossItemQty, eligible,
        locked, excluded);
  }

  private static SettlementOutcome distributeAndMarkCleared(
      Connection conn,
      int raidSerial,
      String region,
      String weekKey,
      long goldPool,
      long diaPool,
      String bossItemId,
      int bossItemQty,
      List<Integer> eligible,
      List<Integer> locked,
      List<Integer> excluded)
      throws SQLException {
    long now = System.currentTimeMillis();
    List<RaidLootGrant> grants = new ArrayList<>();
    List<Integer> inventoryFull = new ArrayList<>();
    List<L008PendingLootVault.PendingLootEntry> pendingEntries = new ArrayList<>();
    L008RaidGuardStore.LootCapQuote cap =
        L008RaidGuardStore.computeAntiArbitrageLootCapInTx(
            conn,
            raidSerial,
            goldPool,
            diaPool,
            L008RaidGuardStore.configuredMinContribDamage());
    int count = eligible.size();
    int effectiveDenom = Math.max(count, cap.effectiveDenominator());
    for (int i = 0; i < count; i++) {
      int memberId = eligible.get(i);
      long gold = L008RaidGuardStore.cappedMemberShare(goldPool, effectiveDenom, i);
      long dia = L008RaidGuardStore.cappedMemberShare(diaPool, effectiveDenom, i);
      if (grantDirectWithSavepoint(
          conn, raidSerial, region, weekKey, memberId, gold, dia, bossItemId, bossItemQty, now)) {
        grants.add(new RaidLootGrant(memberId, gold, dia, bossItemId));
      } else {
        L008RaidLockoutBridge.upsertLockout(conn, memberId, region, weekKey, raidSerial, now);
        var entry =
            L008PendingLootVault.depositPendingLoot(
                conn, raidSerial, region, weekKey, memberId, gold, dia, bossItemId, bossItemQty,
                now, L008PendingLootVault.DEFAULT_TTL_MS);
        inventoryFull.add(memberId);
        pendingEntries.add(entry);
      }
    }
    L008RaidLockoutBridge.markRaidCleared(conn, raidSerial, now);
    return new SettlementOutcome(
        raidSerial,
        region,
        weekKey,
        List.copyOf(grants),
        List.copyOf(locked),
        List.copyOf(inventoryFull),
        List.copyOf(pendingEntries),
        List.copyOf(excluded));
  }

  private static boolean grantDirectWithSavepoint(
      Connection conn,
      int raidSerial,
      String region,
      String weekKey,
      int characterId,
      long gold,
      long dia,
      String bossItemId,
      int bossItemQty,
      long now)
      throws SQLException {
    execSql(conn, "SAVEPOINT " + MEMBER_LOOT_SAVEPOINT);
    try {
      L008RaidLockoutBridge.upsertLockout(conn, characterId, region, weekKey, raidSerial, now);
      L008RaidLockoutBridge.insertLootLogIfPresent(
          conn, raidSerial, region, weekKey, characterId, gold, dia, bossItemId, now);
      L008PendingLootVault.creditWalletIfPresent(conn, characterId, gold, dia);
      if (!bossItemId.isEmpty() && bossItemQty > 0) {
        RewardInventory.give(conn, characterId, bossItemId, bossItemQty);
      }
      execSql(conn, "RELEASE SAVEPOINT " + MEMBER_LOOT_SAVEPOINT);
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

  private static void notifyRaidCleared(SettlementOutcome outcome) {
    if (outcome == null) {
      return;
    }
    RaidEventListener listener = RaidInstanceService.eventListener();
    if (listener == null) {
      return;
    }
    try {
      listener.onEvent(
          new RaidEvent(
              RaidEventType.CLEARED,
              outcome.raidSerial(),
              0,
              0,
              outcome.regionId() == null ? "" : outcome.regionId(),
              System.currentTimeMillis()));
    } catch (RuntimeException failure) {
      log.warn("[l008] CLEARED event listener failed for raid={}", outcome.raidSerial(), failure);
    }
  }

  private void sendNotice(Session session, String message) {
    packetSender.accept(session, new Packet(OP_SYSTEM_NOTICE, RoleListBuilder.wstr(message)));
  }

  private static void execSql(Connection conn, String sql) throws SQLException {
    try (Statement stmt = conn.createStatement()) {
      stmt.execute(sql);
    }
  }

  private static void rollbackAndReleaseSavepoint(Connection conn) throws SQLException {
    execSql(conn, "ROLLBACK TO SAVEPOINT " + MEMBER_LOOT_SAVEPOINT);
    execSql(conn, "RELEASE SAVEPOINT " + MEMBER_LOOT_SAVEPOINT);
  }

  private static void cleanupSavepointOnError(Connection conn, Throwable failure) {
    try {
      rollbackAndReleaseSavepoint(conn);
    } catch (SQLException rollbackError) {
      failure.addSuppressed(rollbackError);
    }
  }
}
