// 【模块职责】提供 L081 写事务提交后的安全回包防线，隔离二次读库导致的背包/穿戴快照缺失异常。
// 【上游入口与下游输出】供 EnhanceSync.publishTarget 与 EconomyPacketRouter.publishReidentifyResult 接入；保持 60812/0x4BE3/9317/0x18AE/0x3234 正常路径字节与顺序不变。
// 【线程模型与不变量】无共享可变状态，线程安全；优先使用事务内最终快照，缺失时仅降级跳过目标单槽刷新并必发结果包与金币包。
// 【安全修改指南（供人类与轻量 AI 阅读）】改动后执行 build.py 并运行 EnhanceReidentifyRaceTest 验证靶场 5A 与无竞态字节等价性。

package org.jfzr.redteam.guards;

import java.util.List;
import java.util.NoSuchElementException;
import java.util.Optional;
import org.jfzr.balance.EnhanceService;
import org.jfzr.data.dao.CharacterDao;
import org.jfzr.data.dao.EquipmentSnapshot;
import org.jfzr.data.dao.RewardInventory;
import org.jfzr.economy.RepairAndOptionService;
import org.jfzr.feature.BackpackSender;
import org.jfzr.feature.FeatureDb;
import org.jfzr.feature.GoldSender;
import org.jfzr.game.GameContext;
import org.jfzr.protocol.EquipmentSync;
import org.jfzr.protocol.InventoryItemBusiness;
import org.jfzr.protocol.Packet;
import org.jfzr.protocol.Phase8EconomyCodec;
import org.jfzr.session.Session;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

public final class L081_PostCommitSyncGuard {
  private static final Logger log = LoggerFactory.getLogger(L081_PostCommitSyncGuard.class);
  private static final int OP_BAG_SLOT = 60812;

  public record WornTarget(
      EquipmentSnapshot snapshot,
      EquipmentSnapshot.Item entry,
      CharacterDao.Character role) {}

  private L081_PostCommitSyncGuard() {}

  /** 安全查找背包内未穿戴目标行；缺失时返回 empty，避免提交后二次读库抛出 NoSuchElementException。 */
  public static Optional<FeatureDb.InvRow> findBagRowSafely(
      List<FeatureDb.InvRow> bag, long itemId) {
    if (bag == null || itemId <= 0) {
      return Optional.empty();
    }
    for (FeatureDb.InvRow row : bag) {
      if (row != null && row.id() == itemId && !row.equipped()) {
        return Optional.of(row);
      }
    }
    return Optional.empty();
  }

  /** 优先使用写事务内最终快照；若快照未传入则降级到提交后的背包列表安全查找。 */
  public static Optional<FeatureDb.InvRow> findBagRowSafely(
      FeatureDb.InvRow committedSnapshot, List<FeatureDb.InvRow> bag, long itemId) {
    if (committedSnapshot != null
        && committedSnapshot.id() == itemId
        && !committedSnapshot.equipped()) {
      return Optional.of(committedSnapshot);
    }
    return findBagRowSafely(bag, itemId);
  }

  /** 安全解析穿戴槽快照与角色归属；若装备在提交后已被并发脱下或换装则返回 empty。 */
  public static Optional<WornTarget> findWornSnapshotSafely(
      GameContext ctx, Session clientSession, String wornSlot, long itemId) {
    if (ctx == null || clientSession == null || wornSlot == null || wornSlot.isBlank() || itemId <= 0) {
      return Optional.empty();
    }
    try {
      EquipmentSnapshot snap = ctx.equipment().snapshot(clientSession.characterId());
      if (snap == null) {
        return Optional.empty();
      }
      EquipmentSnapshot.Item entry = snap.item(wornSlot);
      if (entry == null || entry.inventoryId() != itemId) {
        return Optional.empty();
      }
      CharacterDao.Character role = ctx.characters().findById(clientSession.characterId());
      if (role == null) {
        return Optional.empty();
      }
      return Optional.of(new WornTarget(snap, entry, role));
    } catch (RuntimeException ex) {
      log.warn(
          "[L081] post-commit worn snapshot degraded char={} slot={} item={}: {}",
          clientSession.characterId(),
          wornSlot,
          itemId,
          ex.toString());
      return Optional.empty();
    }
  }

  /**
   * 隔离提交后单槽目标同步异常，保证必达结果包（如 0x18AE、金币 9317、0x3234）始终发出。
   * 返回 true 表示目标单槽同步成功完成；返回 false 表示目标单槽因并发移走/状态漂移已安全降级跳过。
   */
  public static boolean runSafePostCommitPublish(
      String contextTag, Runnable targetSlotPublish, Runnable mandatoryResultPublish) {
    boolean targetPublished = true;
    if (targetSlotPublish != null) {
      try {
        targetSlotPublish.run();
      } catch (NoSuchElementException | IllegalStateException | IllegalArgumentException ex) {
        targetPublished = false;
        log.warn(
            "[L081] post-commit target sync skipped context={}: {}",
            contextTag,
            ex.toString());
      }
    }
    if (mandatoryResultPublish != null) {
      mandatoryResultPublish.run();
    }
    return targetPublished;
  }

  /** EnhanceSync.publishTarget 1 行接线入口：无竞态时字节与触发顺序与基线 100% 一致。 */
  public static boolean publishEnhanceTargetSafely(
      GameContext ctx,
      Session clientSession,
      EnhanceService.Attempt attempt,
      List<FeatureDb.InvRow> bag) {
    return publishEnhanceTargetSafely(ctx, clientSession, attempt, bag, null);
  }

  /** 支持优先传入写事务内最终背包快照的强化目标发布入口。 */
  public static boolean publishEnhanceTargetSafely(
      GameContext ctx,
      Session clientSession,
      EnhanceService.Attempt attempt,
      List<FeatureDb.InvRow> bag,
      FeatureDb.InvRow committedSnapshot) {
    if (ctx == null || clientSession == null || attempt == null) {
      return false;
    }
    if (attempt.wornSlot() == null) {
      Optional<FeatureDb.InvRow> rowOpt =
          findBagRowSafely(committedSnapshot, bag, attempt.item());
      if (rowOpt.isEmpty()) {
        log.warn(
            "[L081] enhance bag target moved after commit char={} item={} level={}; skip 60812",
            clientSession.characterId(),
            attempt.item(),
            attempt.level());
        return false;
      }
      FeatureDb.InvRow row = rowOpt.get();
      ctx.sendPacket(
          clientSession, new Packet(OP_BAG_SLOT, BackpackSender.buildDefinition(row, row.count())));
      return true;
    }
    return publishWornEnhanceTargetSafely(ctx, clientSession, attempt);
  }

  private static boolean publishWornEnhanceTargetSafely(
      GameContext ctx, Session clientSession, EnhanceService.Attempt attempt) {
    Optional<WornTarget> wornOpt =
        findWornSnapshotSafely(ctx, clientSession, attempt.wornSlot(), attempt.item());
    if (wornOpt.isEmpty()) {
      log.warn(
          "[L081] enhance worn target changed after commit char={} slot={} item={}; skip 0x4BE3",
          clientSession.characterId(),
          attempt.wornSlot(),
          attempt.item());
      return false;
    }
    WornTarget target = wornOpt.get();
    clientSession.equipmentSnapshot(target.snapshot());
    ctx.sendPacket(
        clientSession,
        EquipmentSync.delta(
            target.snapshot(),
            target.role().name(),
            clientSession.playerSerial(),
            attempt.wornSlot(),
            true));
    clientSession.equipmentPublishedRevision(target.snapshot().revision());
    return true;
  }

  /** EconomyPacketRouter.publishReidentifyResult 1 行接线入口：防止并发移走误报 Result=1。 */
  public static boolean publishReidentifyResultSafely(
      GameContext ctx,
      Session clientSession,
      int owner,
      RepairAndOptionService.Identification result) {
    return publishReidentifyResultSafely(ctx, clientSession, owner, result, null);
  }

  /** 支持优先传入写事务内最终背包快照的重鉴定回包发布入口。 */
  public static boolean publishReidentifyResultSafely(
      GameContext ctx,
      Session clientSession,
      int owner,
      RepairAndOptionService.Identification result,
      FeatureDb.InvRow committedSnapshot) {
    if (ctx == null || clientSession == null || result == null) {
      return false;
    }
    publishConsumedRows(ctx, clientSession, result.consumed());
    Optional<FeatureDb.InvRow> rowOpt = resolveReidentifyRow(ctx, owner, result, committedSnapshot);
    if (rowOpt.isPresent()) {
      FeatureDb.InvRow updated = rowOpt.get();
      ctx.sendPacket(
          clientSession,
          new Packet(OP_BAG_SLOT, BackpackSender.buildDefinition(updated, updated.count())));
      GoldSender.send(ctx, clientSession, result.wallet());
      var itemMap = InventoryItemBusiness.inventory(updated, updated.count());
      ctx.sendPacket(clientSession, Phase8EconomyCodec.reidentifyResult(0, 0, itemMap, 0));
      return true;
    }
    log.warn(
        "[L081] reidentify target moved after commit char={} instance={}; degrade 60812 and keep Result=0",
        owner,
        result.instance());
    GoldSender.send(ctx, clientSession, result.wallet());
    ctx.sendPacket(clientSession, Phase8EconomyCodec.reidentifyResult(0, 0, null, 0));
    return false;
  }

  private static Optional<FeatureDb.InvRow> resolveReidentifyRow(
      GameContext ctx,
      int owner,
      RepairAndOptionService.Identification result,
      FeatureDb.InvRow committedSnapshot) {
    if (committedSnapshot != null
        && committedSnapshot.id() == result.instance()
        && !committedSnapshot.equipped()) {
      return Optional.of(committedSnapshot);
    }
    List<FeatureDb.InvRow> bag = new FeatureDb(ctx.database()).inventory(owner);
    return findBagRowSafely(bag, result.instance());
  }

  private static void publishConsumedRows(
      GameContext ctx, Session clientSession, List<RewardInventory.Removed> rows) {
    if (rows == null) {
      return;
    }
    for (RewardInventory.Removed removed : rows) {
      byte[] payload =
          removed.after() == null
              ? BackpackSender.buildEmpty(removed.before().tab(), removed.before().slot())
              : BackpackSender.buildDefinition(removed.after(), removed.after().count());
      ctx.sendPacket(clientSession, new Packet(OP_BAG_SLOT, payload));
    }
  }
}
