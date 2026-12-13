package org.jfzr.feature;

import java.util.List;
import org.jfzr.data.dao.ConsumableUseDao;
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
          new ConsumableUseDao(gameContext.database())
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

    if (outcome.ok()) {
      gameContext.sendPacket(
          clientSession,
          new Packet(60812, ConsumableUseCodec.used(outcome.before(), outcome.remaining())));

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
    if (!outcome.ok()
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
