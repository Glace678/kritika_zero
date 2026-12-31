// 【模块职责】提供团本翻牌前置贡献门禁与带满包待领兜底的原子团本结算协调器。
// 【上游入口与下游输出】CombatActionRouter 翻牌入口与团本通关调用本类，读写贡献账本、待领仓与团本表。
// 【线程模型与不变量】raidSerial<=0 直接透传原翻牌逻辑；单成员满包回滚 savepoint 后同事务转存待领仓。
// 【安全修改指南（供人类与轻量 AI 阅读）】修改赏金分配或满包转存后运行 L008ContributionAndPendingLootTest_PR1007。
package org.jfzr.expansion.l008;

import java.sql.Connection;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.function.BiConsumer;
import org.jfzr.data.dao.P12WaveStateDao;
import org.jfzr.data.dao.P12WaveStateDao.BusinessRejectionException;
import org.jfzr.data.dao.RewardInventory;
import org.jfzr.feature.SoloRaidDirector;
import org.jfzr.game.StageSettlementSync;
import org.jfzr.protocol.Packet;
import org.jfzr.protocol.RoleListBuilder;
import org.jfzr.pvp.RaidInstanceService;
import org.jfzr.session.Session;

/**
 * 团本结算与通用翻牌统一门禁：阻断 0/1 伤蹭奖，保障纯辅助/机制位资格，并对满包奖励做原子待领兜底。
 */
public final class L008RaidSettlementCoordinator_PR1007 {
  public static final int SYSTEM_NOTICE_OPCODE = 3695;
  private static final String MEMBER_SAVEPOINT = "l008_member_loot";

  private final P12WaveStateDao dao;
  private final L008ContributionPolicy_PR1007 policy;
  private final BiConsumer<Session, Packet> packetSender;

  public record StashedLootEntry(
      long pendingId,
      int characterId,
      long goldReward,
      long diaReward,
      String itemId,
      int itemQty) {}

  public record SettlementOutcome(
      int raidSerial,
      String regionId,
      String weekKey,
      List<RaidInstanceService.RaidLootGrant> grants,
      List<Integer> lockedOutMembers,
      List<StashedLootEntry> stashedMembers,
      List<Integer> excludedMembers) {}

  public L008RaidSettlementCoordinator_PR1007(P12WaveStateDao dao) {
    this(dao, L008ContributionPolicy_PR1007.DEFAULT, null);
  }

  public L008RaidSettlementCoordinator_PR1007(
      P12WaveStateDao dao,
      L008ContributionPolicy_PR1007 policy,
      BiConsumer<Session, Packet> packetSender) {
    this.dao = Objects.requireNonNull(dao, "dao");
    this.policy = policy == null ? L008ContributionPolicy_PR1007.DEFAULT : policy;
    this.packetSender = packetSender;
  }

  public boolean guardStageSettlementOpen(
      StageSettlementSync sync, Session session, int raidSerial) {
    if (raidSerial <= 0) {
      if (sync != null) {
        sync.open(session);
      }
      return true;
    }
    if (!checkRaidEligibility(session, raidSerial, "团本有效贡献不足，无法开启翻牌结算")) {
      return false;
    }
    if (sync != null) {
      sync.open(session);
    }
    return true;
  }

  public boolean guardStageSettlementClaim(
      StageSettlementSync sync, Session session, byte[] payload, int raidSerial) {
    if (raidSerial <= 0) {
      if (sync != null) {
        sync.claim(session, payload);
      }
      return true;
    }
    if (!checkRaidEligibility(session, raidSerial, "团本有效贡献不足，无法领取翻牌奖励")) {
      return false;
    }
    if (sync != null) {
      sync.claim(session, payload);
    }
    return true;
  }

  public static boolean guardStageSettlementOpen(
      P12WaveStateDao dao, StageSettlementSync sync, Session session, int raidSerial) {
    return new L008RaidSettlementCoordinator_PR1007(dao).guardStageSettlementOpen(sync, session, raidSerial);
  }

  public static boolean guardStageSettlementClaim(
      P12WaveStateDao dao,
      StageSettlementSync sync,
      Session session,
      byte[] payload,
      int raidSerial) {
    return new L008RaidSettlementCoordinator_PR1007(dao)
        .guardStageSettlementClaim(sync, session, payload, raidSerial);
  }

  public SettlementOutcome settleRaidClearWithFallback(
      int raidSerial,
      String weekKey,
      long goldPool,
      long diaPool,
      String bossItemId,
      int bossItemQty) {
    return settleRaidClearWithFallback(
        dao, raidSerial, weekKey, goldPool, diaPool, bossItemId, bossItemQty, policy);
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
        L008ContributionPolicy_PR1007.DEFAULT);
  }

  public static SettlementOutcome settleRaidClearWithFallback(
      P12WaveStateDao dao,
      int raidSerial,
      String weekKey,
      long goldPool,
      long diaPool,
      String bossItemId,
      int bossItemQty,
      L008ContributionPolicy_PR1007 policy) {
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
    L008ContributionPolicy_PR1007 effectivePolicy =
        policy == null ? L008ContributionPolicy_PR1007.DEFAULT : policy;
    L008RaidContributionLedger_PR1007.ensureSchema(dao);
    L008PendingLootVault_PR1007.ensureSchema(dao);
    return dao.runAtomic(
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
  }

  public static List<StashedLootEntry> stashFromRaidClearOutcome(
      P12WaveStateDao dao,
      RaidInstanceService.RaidClearOutcome outcome,
      long goldPool,
      long diaPool,
      String bossItemId,
      int bossItemQty) {
    if (dao == null || outcome == null || outcome.inventoryFullMembers().isEmpty()) {
      return List.of();
    }
    L008PendingLootVault_PR1007.ensureSchema(dao);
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
          List<StashedLootEntry> entries = new ArrayList<>();
          for (int memberId : outcome.inventoryFullMembers()) {
            long pendingId =
                L008PendingLootVault_PR1007.stashPendingLoot(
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
                    L008PendingLootVault_PR1007.DEFAULT_TTL_MILLIS);
            entries.add(
                new StashedLootEntry(pendingId, memberId, perGold, perDia, itemId, bossItemQty));
          }
          return List.copyOf(entries);
        });
  }

  private boolean checkRaidEligibility(Session session, int raidSerial, String rejectMessage) {
    if (session == null || session.characterId() <= 0) {
      return false;
    }
    if (L008RaidContributionLedger_PR1007.isEligibleContributor(
        dao, raidSerial, session.characterId(), policy)) {
      return true;
    }
    sendNotice(session, rejectMessage);
    return false;
  }

  private void sendNotice(Session session, String message) {
    Packet notice = new Packet(SYSTEM_NOTICE_OPCODE, RoleListBuilder.wstr(message));
    if (packetSender != null) {
      packetSender.accept(session, notice);
    }
  }

  private static SettlementOutcome settleAtomic(
      Connection conn,
      int raidSerial,
      String weekKey,
      long goldPool,
      long diaPool,
      String bossItemId,
      int bossItemQty,
      L008ContributionPolicy_PR1007 policy)
      throws SQLException {
    L008RaidSettlementStore.RaidHeader header =
        L008RaidSettlementStore.loadAndValidateRaidHeader(conn, raidSerial);
    List<Integer> contributors =
        L008RaidContributionLedger_PR1007.loadEligibleContributorIds(conn, raidSerial, policy);
    List<Integer> excluded =
        L008RaidSettlementStore.findExcludedMembers(conn, raidSerial, contributors);
    List<Integer> eligible = new ArrayList<>();
    List<Integer> locked = new ArrayList<>();
    for (int id : contributors) {
      if (L008RaidSettlementStore.isWeeklyLockedOut(conn, id, header.regionId(), weekKey)) {
        locked.add(id);
      } else {
        eligible.add(id);
      }
    }
    if (eligible.isEmpty()) {
      throw new BusinessRejectionException("No eligible contributing members for raid: " + raidSerial);
    }
    long now = System.currentTimeMillis();
    List<RaidInstanceService.RaidLootGrant> grants = new ArrayList<>();
    List<StashedLootEntry> stashed = new ArrayList<>();
    distributeRewards(
        conn, raidSerial, header.regionId(), weekKey, goldPool, diaPool, bossItemId, bossItemQty,
        now, eligible, grants, stashed);
    L008RaidSettlementStore.markRaidCleared(conn, raidSerial, now);
    return new SettlementOutcome(
        raidSerial,
        header.regionId(),
        weekKey,
        List.copyOf(grants),
        List.copyOf(locked),
        List.copyOf(stashed),
        List.copyOf(excluded));
  }

  private static void distributeRewards(
      Connection conn,
      int raidSerial,
      String region,
      String weekKey,
      long goldPool,
      long diaPool,
      String bossItemId,
      int bossItemQty,
      long now,
      List<Integer> eligible,
      List<RaidInstanceService.RaidLootGrant> grants,
      List<StashedLootEntry> stashed)
      throws SQLException {
    int count = eligible.size();
    for (int i = 0; i < count; i++) {
      int memberId = eligible.get(i);
      long gold = (goldPool / count) + (i < (goldPool % count) ? 1L : 0L);
      long dia = (diaPool / count) + (i < (diaPool % count) ? 1L : 0L);
      boolean granted =
          grantOrRollbackMember(
              conn, raidSerial, region, weekKey, memberId, gold, dia, bossItemId, bossItemQty, now);
      if (granted) {
        grants.add(new RaidInstanceService.RaidLootGrant(memberId, gold, dia, bossItemId));
      } else {
        L008RaidSettlementStore.upsertWeeklyLockoutIfPresent(
            conn, memberId, region, weekKey, raidSerial, now);
        long pendingId =
            L008PendingLootVault_PR1007.stashPendingLoot(
                conn, raidSerial, region, weekKey, memberId, gold, dia, bossItemId, bossItemQty,
                now, L008PendingLootVault_PR1007.DEFAULT_TTL_MILLIS);
        stashed.add(new StashedLootEntry(pendingId, memberId, gold, dia, bossItemId, bossItemQty));
      }
    }
  }

  private static boolean grantOrRollbackMember(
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
    L008RaidSettlementStore.execSql(conn, "SAVEPOINT " + MEMBER_SAVEPOINT);
    try {
      L008RaidSettlementStore.upsertWeeklyLockoutIfPresent(
          conn, characterId, region, weekKey, raidSerial, now);
      L008RaidSettlementStore.insertLootLogIfPresent(
          conn, raidSerial, region, weekKey, characterId, gold, dia, bossItemId, now);
      L008PendingLootVault_PR1007.creditWalletIfPresent(conn, characterId, gold, dia);
      if (!bossItemId.isEmpty() && bossItemQty > 0) {
        RewardInventory.give(conn, characterId, bossItemId, bossItemQty);
      }
      L008RaidSettlementStore.execSql(conn, "RELEASE SAVEPOINT " + MEMBER_SAVEPOINT);
      return true;
    } catch (RewardInventory.Full full) {
      rollbackSavepoint(conn);
      return false;
    } catch (SQLException | RuntimeException failure) {
      rollbackSavepoint(conn);
      throw failure;
    } catch (Exception failure) {
      rollbackSavepoint(conn);
      throw new SQLException("L008 raid reward grant failed", failure);
    }
  }

  private static void rollbackSavepoint(Connection conn) throws SQLException {
    L008RaidSettlementStore.execSql(conn, "ROLLBACK TO SAVEPOINT " + MEMBER_SAVEPOINT);
    L008RaidSettlementStore.execSql(conn, "RELEASE SAVEPOINT " + MEMBER_SAVEPOINT);
  }
}
