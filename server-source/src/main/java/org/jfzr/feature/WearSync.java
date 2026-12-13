package org.jfzr.feature;

import org.jfzr.game.GameContext;
import org.jfzr.protocol.*;
import org.jfzr.session.Session;

/** Publish the same typed selection frames as relog, never a fabricated BASIC-slot delta. */
public final class WearSync {
  private WearSync() {}

  public static boolean selected(GameContext gameContext, Session clientSession) {
    if (clientSession.characterId() <= 0 || clientSession.account() == null) {
      return false;
    }

    var ch = gameContext.characters().findById(clientSession.characterId());
    if (ch == null) {
      return false;
    }
    var owned = gameContext.characters().findByName(clientSession.account(), ch.name());
    return owned != null && owned.id() == ch.id();
  }

  public static void publish(GameContext gameContext, Session clientSession) {
    if (!selected(gameContext, clientSession)) {
      throw new IllegalArgumentException("No owned character");
    }

    var ch = gameContext.characters().findById(clientSession.characterId());
    var roles = new RoleBusinessFrames(gameContext);
    var snap = roles.snapshot(clientSession.account(), ch, clientSession.villageEntry());
    clientSession.equipmentSnapshot(snap.equipment());
    for (int op : new int[] {56648, 48117, 16326}) {
      gameContext.sendPacket(clientSession, roles.byOpcode(snap, op));
    }

    ActorEquipmentStatusSync.publish(gameContext, clientSession);
  }
}
