// 【模块职责】发布制作、鉴定和修理引起的背包、装备变化。
// 【上游入口与下游输出】EconomyPacketRouter 调用 CraftingService 和 RepairAndOptionService，再发送 0xED8C 等更新。
// 【线程模型与不变量】业务服务成败先于会话通知；刷新以结算后记录为准。
// 【安全修改指南（供人类与轻量 AI 阅读）】改背包更新需覆盖鉴定前后、整包修理与目标不存在。

package org.jfzr.economy;

import java.nio.file.Path;
import java.util.*;
import java.util.concurrent.ThreadLocalRandom;
import org.jfzr.data.dao.RewardInventory;
import org.jfzr.feature.*;
import org.jfzr.game.GameContext;
import org.jfzr.protocol.*;
import org.jfzr.session.Session;

/** Thin authenticated adapters. Socket publication never runs inside a SQLite transaction. */
public final class CraftingSync {
  private static final Map<GameContext, CraftingService> CRAFT = new WeakHashMap<>();
  private static final Map<GameContext, RepairAndOptionService> ITEMS = new WeakHashMap<>();

  private static synchronized CraftingService book(GameContext gameContext) throws Exception {
    var craftingService = CRAFT.get(gameContext);
    if (craftingService == null) {
      craftingService =
          CraftingService.forGameplay(
              gameContext.database(), Path.of(gameContext.config().effectiveResourceRoot()));
      CRAFT.put(gameContext, craftingService);
    }
    return craftingService;
  }

  private static synchronized RepairAndOptionService items(GameContext gameContext)
      throws Exception {
    var repairAndOptionService = ITEMS.get(gameContext);
    if (repairAndOptionService == null) {
      repairAndOptionService =
          new RepairAndOptionService(
              gameContext.database(), Path.of(gameContext.config().effectiveResourceRoot()));
      ITEMS.put(gameContext, repairAndOptionService);
    }
    return repairAndOptionService;
  }

  private static void spent(
      GameContext gameContext, Session clientSession, List<RewardInventory.Removed> rows) {
    for (var removed : rows) {
      byte[] payload =
          removed.after() == null
              ? BackpackSender.buildEmpty(removed.before().tab(), removed.before().slot())
              : BackpackSender.buildDefinition(removed.after(), removed.after().count());
      gameContext.sendPacket(clientSession, new Packet(60812, payload));
    }
  }

  public static CraftingService.Result apply(
      GameContext gameContext, Session clientSession, String npc, int recipe, int n)
      throws Exception {
    int owner = EconomySession.owner(gameContext, clientSession, true);
    if (!npc.equals(clientSession.visibleNpc(ItemHash.of(npc)))) {
      throw new IllegalArgumentException("Craftsman not visible in this village");
    }

    var result =
        book(gameContext)
            .craft(
                owner,
                npc,
                recipe,
                n,
                clientSession.actorStatusValues().getOrDefault("TierAttackPower", 0d));
    if (EconomySession.same(clientSession, owner)) {
      spent(gameContext, clientSession, result.consumed());
      EconomySession.grants(gameContext, clientSession, result.grants());
      GoldSender.send(gameContext, clientSession, result.wallet());
    }
    return result;
  }

  private static void changed(
      GameContext gameContext, Session clientSession, int owner, long id, String worn)
      throws Exception {
    if (worn == null) {
      var row =
          new FeatureDb(gameContext.database())
              .inventory(owner).stream()
                  .filter(invRow -> invRow.id() == id && !invRow.equipped())
                  .findFirst();
      if (row.isPresent()) {
        gameContext.sendPacket(
            clientSession,
            new Packet(60812, BackpackSender.buildDefinition(row.get(), row.get().count())));
      }

    } else {
      var snap = gameContext.equipment().snapshot(owner);
      var current = snap.item(worn);
      var role = gameContext.characters().findById(owner);
      if (role == null || current == null || current.inventoryId() != id) {
        return;
      }

      clientSession.equipmentSnapshot(snap);
      gameContext.sendPacket(
          clientSession,
          EquipmentSync.delta(snap, role.name(), clientSession.playerSerial(), worn, true));
      clientSession.equipmentPublishedRevision(snap.revision());
    }
  }

  public static RepairAndOptionService.Identification identify(
      GameContext gameContext, Session clientSession, long id, Long catalyst) throws Exception {
    int owner = EconomySession.owner(gameContext, clientSession, true);
    var result =
        items(gameContext).identify(owner, id, catalyst, ThreadLocalRandom.current().nextLong());
    publishIdentification(gameContext, clientSession, owner, result);
    return result;
  }

  public static void identifyBag(GameContext gameContext, Session clientSession, int tab, int slot)
      throws Exception {
    int owner = EconomySession.owner(gameContext, clientSession, true);
    var result =
        items(gameContext).identifyBag(owner, tab, slot, ThreadLocalRandom.current().nextLong());
    publishIdentification(gameContext, clientSession, owner, result);
  }

  private static void publishIdentification(
      GameContext gameContext,
      Session clientSession,
      int owner,
      RepairAndOptionService.Identification result)
      throws Exception {
    if (EconomySession.same(clientSession, owner)) {
      spent(gameContext, clientSession, result.consumed());
      changed(gameContext, clientSession, owner, result.instance(), result.worn());
      GoldSender.send(gameContext, clientSession, result.wallet());
    }
  }

  public static RepairAndOptionService.Repair repair(
      GameContext gameContext, Session clientSession, Long selected) throws Exception {
    int owner = EconomySession.owner(gameContext, clientSession, true);
    var result = items(gameContext).repair(owner, selected);
    if (EconomySession.same(clientSession, owner)) {
      for (var gear : result.repaired()) {
        changed(gameContext, clientSession, owner, gear.id(), gear.worn());
      }
      GoldSender.send(gameContext, clientSession, result.wallet());
    }
    return result;
  }

  public static RepairAndOptionService.Repair repairAll(
      GameContext gameContext, Session clientSession) throws Exception {
    int owner = EconomySession.owner(gameContext, clientSession, true);
    var result = items(gameContext).repairAll(owner);
    if (EconomySession.same(clientSession, owner)) {
      for (var gear : result.repaired()) {
        changed(gameContext, clientSession, owner, gear.id(), gear.worn());
      }
      GoldSender.send(gameContext, clientSession, result.wallet());
    }
    return result;
  }

  /**
   * Resolves bag equipment (tab, slot) and a catalyst (either by consume-tab slot or itemId),
   * executes reidentify, publishes inventory/gold updates, and returns the updated InvRow for
   * 0x3234 RequestedItem.
   */
  static FeatureDb.InvRow reassignNative(
      GameContext game, Session session, int targetSlot, int catalystSlot) throws Exception {
    return reforgeBag(game, session, 0, targetSlot, catalystSlot, null, true);
  }

  public static FeatureDb.InvRow reidentifyBag(
      GameContext gameContext,
      Session clientSession,
      int targetTab,
      int targetSlot,
      Integer catalystSlot,
      String catalystItemId)
      throws Exception {
    return reforgeBag(gameContext, clientSession, targetTab, targetSlot, catalystSlot, catalystItemId, false);
  }

  private static FeatureDb.InvRow reforgeBag(
      GameContext gameContext, Session clientSession, int targetTab, int targetSlot, Integer catalystSlot,
      String catalystItemId, boolean reassign) throws Exception {
    int owner = EconomySession.owner(gameContext, clientSession, true);
    var inv = new FeatureDb(gameContext.database()).inventory(owner);
    var target =
        inv.stream()
            .filter(
                invRow ->
                    !invRow.equipped() && invRow.tab() == targetTab && invRow.slot() == targetSlot)
            .findFirst()
            .orElseThrow(() -> new IllegalArgumentException("Target equipment not found in bag"));
    var catalyst =
        inv.stream()
            .filter(
                inputInvRow ->
                    !inputInvRow.equipped()
                        && inputInvRow.count() > 0
                        && ((catalystSlot != null
                                && inputInvRow.tab() == 1
                                && inputInvRow.slot() == catalystSlot)
                            || (catalystItemId != null
                                && !catalystItemId.isBlank()
                                && catalystItemId.equals(inputInvRow.itemId()))))
            .findFirst()
            .orElseThrow(
                () -> new IllegalArgumentException("Reidentify catalyst not found in bag"));
    var service = items(gameContext);
    long seed = ThreadLocalRandom.current().nextLong();
    var result = reassign
        ? service.reassignNative(owner, target.id(), catalyst.id(), seed)
        : service.identify(owner, target.id(), catalyst.id(), seed);
    publishIdentification(gameContext, clientSession, owner, result);
    return new FeatureDb(gameContext.database())
        .inventory(owner).stream()
            .filter(localInvRow -> localInvRow.id() == target.id())
            .findFirst()
            .orElse(target);
  }

  private CraftingSync() {}
}
