package org.jfzr.economy;

import java.util.List;
import org.jfzr.game.GameContext;
import org.jfzr.feature.*;
import org.jfzr.protocol.Packet;
import org.jfzr.session.*;

/**
 * Uses the authenticated game-channel login; the gateway's numeric account ID is not always copied.
 */
final class EconomySession {
  static int owner(GameContext ctx, Session session, boolean town) {
    if (!ctx.database().solo().enabled()
        || session == null
        || session.stage() != Stage.GAME
        || !session.channel().isActive()
        || session.characterId() <= 0
        || session.account().isBlank()
        || (town && (!session.villageEntry() || session.combatPlayerHp() <= 0))) {
      throw new IllegalArgumentException("An authenticated local character is required");
    }

    var selected = ctx.characters().findById(session.characterId());
    var owner =
        selected == null
            ? null
            : ctx.characters().findByLoginAndName(session.account(), selected.name());
    if (owner == null || owner.id() != session.characterId()) {
      throw new IllegalArgumentException("No selected character");
    }

    return session.characterId();
  }

  static boolean same(Session session, int owner) {
    return session.channel().isActive() && session.characterId() == owner;
  }

  static void grants(
      GameContext ctx, Session clientSession, List<FeatureDb.InventoryChange> grants) {
    for (var change : grants) {
      ctx.sendPacket(clientSession, new Packet(60812, BackpackSender.buildAcquired(change)));
    }
  }

  private EconomySession() {}
}
