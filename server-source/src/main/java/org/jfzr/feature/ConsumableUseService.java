// 【模块职责】分派原生消耗品使用并同步本次结果。
// 【上游入口与下游输出】游戏处理器传角色和包；消费与资源更新交 DAO。
// 【线程模型与不变量】请求指定物品仍须按会话角色回读；消费回执后更新面板。
// 【安全修改指南（供人类与轻量 AI 阅读）】改消耗品路径覆盖拒绝、库存不足及成功资源差额。

package org.jfzr.feature;

import java.util.List;
import org.jfzr.data.dao.ConsumableUseDao;
import org.jfzr.data.dao.PermanentVehicleCollection;
import org.jfzr.data.dao.RewardInventory;
import org.jfzr.game.GameContext;
import org.jfzr.protocol.ConsumableUseCodec;
import org.jfzr.protocol.Packet;
import org.jfzr.protocol.QuestAuxiliarySync;
import org.jfzr.protocol.RoleListBuilder;
import org.jfzr.session.Session;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

public final class ConsumableUseService {
  private static final Logger log = LoggerFactory.getLogger(ConsumableUseService.class);

  private ConsumableUseService() {}

  public static void use(GameContext gameContext, Session clientSession, Packet packet) {
    ConsumableUseDao.Outcome outcome;
    try {
      ConsumableUseCodec.Request request = ConsumableUseCodec.request(packet.body());
      if (clientSession.characterId() <= 0) {
        throw new IllegalArgumentException("No selected character");
      }

      outcome =
          new ConsumableUseDao(gameContext.database(), vehicleScope(gameContext, clientSession))
              .use(
                  (long) clientSession.characterId(),
                  request.tab(),
                  request.slot(),
                  clientSession.villageEntry(),
                  clientSession.combatPlayerHp() == 0.0);
      log.info(
          "[consumable-use] char={} tab={} slot={} code={} effect={} detail={}",
          new Object[] {
            clientSession.characterId(),
            request.tab(),
            request.slot(),
            outcome.code(),
            outcome.effect(),
            outcome.detail()
          });
    } catch (RuntimeException runtimeException) {
      log.warn("[consumable-use] rejected: {}", runtimeException.getMessage());
      outcome = new ConsumableUseDao.Outcome("INVALID_DATA", "", null, 0, List.of(), "");
    }

    publish(gameContext, clientSession, outcome);
  }

  private static PermanentVehicleCollection.Scope vehicleScope(GameContext gameContext, Session session) {
    if (!PermanentVehicleCollection.enabled() || !gameContext.database().solo().enabled()
        || !WearSync.selected(gameContext, session)) {
      return null;
    }
    return new PermanentVehicleCollection.Scope(session.accountId(),
        java.nio.file.Path.of(gameContext.config().effectiveResourceRoot()));
  }

  private static void publish(GameContext gameContext, Session clientSession, ConsumableUseDao.Outcome outcome) {
    if (outcome.ok()) {
      gameContext.sendPacket(
          clientSession,
          new Packet(60812, ConsumableUseCodec.used(outcome.before(), outcome.remaining())));

      for (RewardInventory.Removed removed : outcome.consumedItems()) {
        int remaining = removed.after() == null ? 0 : removed.after().count();
        gameContext.sendPacket(
            clientSession, new Packet(60812, ConsumableUseCodec.used(removed.before(), remaining)));
      }

      if (outcome.walletGoldAfter() != null) {
        GoldSender.send(gameContext, clientSession, outcome.walletGoldAfter());
      }

      for (FeatureDb.InventoryChange inventoryChange : outcome.rewards()) {
        gameContext.sendPacket(
            clientSession, new Packet(60812, BackpackSender.buildAcquired(inventoryChange)));
      }

      if (outcome.effect().equals("ACTIVE_TITLE")) {
        QuestAuxiliarySync.publish(gameContext, clientSession);
      }
    }

    gameContext.sendPacket(
        clientSession,
        new Packet(14117, ConsumableUseCodec.reply(gameContext, clientSession, outcome)));
    if ("VEHICLE_PREVIEW_ONLY".equals(outcome.code())) {
      gameContext.sendPacket(clientSession, new Packet(3695,
          RoleListBuilder.wstr("永久坐骑兑换资格已核验；骑乘尚未接入，物品未消耗。")));
      return;
    }
    if (outcome.selectionIssue() == ConsumableUseDao.SelectionIssue.PACKAGE_ROUTE_REQUIRED) {
      gameContext.sendPacket(clientSession,
          new Packet(3695, RoleListBuilder.wstr("请使用礼包选择界面，物品已保留。")));
    } else if (!outcome.ok()
        && (outcome.code().startsWith("UNSUPPORTED")
            || outcome.code().startsWith("UNVERIFIED")
            || outcome.code().equals("UNKNOWN_RESOURCES"))) {
      gameContext.sendPacket(
          clientSession,
          new Packet(
              3695,
              RoleListBuilder.wstr(
                  "\u8be5\u6d88\u8017\u54c1\u7684\u7279\u6b8a\u4f7f\u7528\u6d41\u7a0b"
                      + "\u5c1a\u672a\u652f\u6301\uff0c\u7269\u54c1\u5df2\u4fdd\u7559\u3002")));
    }
  }
}
