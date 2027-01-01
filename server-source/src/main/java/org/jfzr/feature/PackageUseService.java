// 【模块职责】解析原生礼包使用，核对来源并发布消耗及到账物品。
// 【上游入口与下游输出】GameHandler 转入 PackageUseCodec，ConsumableUseDao 返回所消耗物品和发放结果。
// 【线程模型与不变量】包来源须唯一并属于当前角色；文本提示不替代真实库存变化。
// 【安全修改指南（供人类与轻量 AI 阅读）】改礼包类型先确认来源证据，复核不支持、重复和背包满。

package org.jfzr.feature;

import java.util.List;
import org.jfzr.data.dao.ConsumableUseDao;
import org.jfzr.data.dao.RewardInventory;
import org.jfzr.game.GameContext;
import org.jfzr.protocol.ConsumableUseCodec;
import org.jfzr.protocol.PackageUseCodec;
import org.jfzr.protocol.Packet;
import org.jfzr.protocol.PacketWriter;
import org.jfzr.protocol.RoleListBuilder;
import org.jfzr.session.Session;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

public final class PackageUseService {
  private static final Logger log = LoggerFactory.getLogger(PackageUseService.class);

  private PackageUseService() {}

  static byte[] buildUsedWithDelta(FeatureDb.InvRow before, int remaining) {
    byte[] used = ConsumableUseCodec.used(before, remaining);
    int consumed = Math.max(0, before.count() - remaining);
    int delta = -consumed;
    for (int index = 0; index < 4; index++) {
      used[used.length - 12 + index] = (byte) (delta >>> 8 * index);
    }
    return used;
  }

  private static void publishOpenedPackage(
      GameContext gameContext, Session clientSession, ConsumableUseDao.Outcome outcome) {
    gameContext.sendPacket(
        clientSession,
        new Packet(60812, buildUsedWithDelta(outcome.before(), outcome.remaining())));

    for (RewardInventory.Removed removed : outcome.consumedItems()) {
      int remaining = removed.after() == null ? 0 : removed.after().count();
      gameContext.sendPacket(
          clientSession, new Packet(60812, buildUsedWithDelta(removed.before(), remaining)));
    }

    if (outcome.walletGoldAfter() != null) {
      GoldSender.send(gameContext, clientSession, outcome.walletGoldAfter());
    }

    for (FeatureDb.InventoryChange inventoryChange : outcome.rewards()) {
      gameContext.sendPacket(
          clientSession, new Packet(60812, BackpackSender.buildAcquired(inventoryChange)));
    }
  }

  private record PackageSource(int tab, int slot) {}

  private static PackageSource resolvePackageSource(
      GameContext gameContext,
      Session clientSession,
      String requestedItem,
      PackageUseCodec.Request currentRequest) {
    int currentTab = currentRequest.tab();
    int currentSlot = currentRequest.slot();
    if (currentTab < 0 || currentSlot == 65535) {
      List entries =
          gameContext.features().db().inventory((long) clientSession.characterId()).stream()
              .filter(invRow -> !invRow.equipped() && invRow.itemId().equals(requestedItem))
              .toList();
      if (entries.size() != 1) {
        throw new IllegalArgumentException("Package source is not unique");
      }

      currentTab = ((FeatureDb.InvRow) entries.getFirst()).tab();
      currentSlot = ((FeatureDb.InvRow) entries.getFirst()).slot();
    }
    return new PackageSource(currentTab, currentSlot);
  }

  public static void open(GameContext gameContext, Session clientSession, Packet packet) {
    PackageUseCodec.Request currentRequest = null;

    ConsumableUseDao.Outcome outcome;
    try {
      currentRequest = PackageUseCodec.request(packet.body());
      if (clientSession.characterId() <= 0
          || currentRequest.cash()
          || !currentRequest.require().isBlank()) {
        throw new IllegalArgumentException("Unverified cash/key package request");
      }

      var source =
          resolvePackageSource(gameContext, clientSession, currentRequest.item(), currentRequest);
      int currentTab = source.tab(), currentSlot = source.slot();
      outcome =
          new ConsumableUseDao(gameContext.database())
              .open(
                  (long) clientSession.characterId(),
                  currentTab,
                  currentSlot,
                  clientSession.villageEntry(),
                  clientSession.combatPlayerHp() == 0.0,
                  currentRequest.item(),
                  currentRequest.count(),
                  currentRequest.selected());
      log.info(
          "[package-use] char={} item={} tab={} slot={} count={} selected={} code={} selectionReason={} detail={}",
          new Object[] {
            clientSession.characterId(),
            currentRequest.item(),
            currentTab,
            currentSlot,
            currentRequest.count(),
            currentRequest.selected(),
            outcome.code(),
            outcome.selectionIssue(),
            outcome.detail()
          });
    } catch (RuntimeException runtimeException) {
      log.warn("[package-use] rejected: {}", runtimeException.getMessage());
      outcome = new ConsumableUseDao.Outcome("INVALID_DATA", "", null, 0, List.of(), "");
    }

    publishOutcome(gameContext, clientSession, currentRequest, outcome);
  }

  private static void publishOutcome(
      GameContext gameContext,
      Session clientSession,
      PackageUseCodec.Request currentRequest,
      ConsumableUseDao.Outcome outcome) {
    if (outcome.ok()) {
      publishOpenedPackage(gameContext, clientSession, outcome);
    }

    gameContext.sendPacket(
        clientSession,
        new Packet(
            59175, PackageUseCodec.reply(gameContext, clientSession, currentRequest, outcome)));
    gameContext.sendPacket(
        clientSession,
        new Packet(58770, new PacketWriter().u8(outcome.ok() ? 1 : 0).toByteArray()));
    if (!outcome.ok()) {
      gameContext.sendPacket(
          clientSession, new Packet(3695, RoleListBuilder.wstr(failureNotice(outcome.code()))));
    }
  }

  private static String failureNotice(String code) {
    return switch (code) {
      case "INVENTORY_FULL" ->
          "\u80cc\u5305\u7a7a\u95f4\u4e0d\u8db3\uff0c\u793c\u5305\u5df2\u4fdd\u7559\u3002";
      case "UNSUPPORTED_PACKAGE" ->
          "\u8be5\u793c\u5305\u6682\u4e0d\u652f\u6301\uff0c\u7269\u54c1\u5df2\u4fdd\u7559\u3002";
      default ->
          "\u793c\u5305\u6761\u4ef6\u6216\u9009\u62e9\u4e0d\u5339\u914d\uff0c\u7269"
              + "\u54c1\u5df2\u4fdd\u7559\u3002";
    };
  }
}
