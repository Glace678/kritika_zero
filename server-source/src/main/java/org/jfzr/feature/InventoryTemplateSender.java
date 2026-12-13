package org.jfzr.feature;

import org.jfzr.game.GameContext;
import org.jfzr.protocol.Packet;
import org.jfzr.session.Session;

public final class InventoryTemplateSender {
  private InventoryTemplateSender() {}

  static int sdbm(String sdbmKey) {
    return BackpackSender.sdbm(sdbmKey);
  }

  public static void sendAll(
      GameContext gameContext, FeatureDb featureDb, Session clientSession, long sendAllId) {
    if (FeatureConfig.INV_TEMPLATE && clientSession != null && sendAllId > 0L) {
      for (FeatureDb.InvRow invRow : featureDb.inventory(sendAllId)) {
        if (!invRow.equipped() && invRow.slot() >= 0) {
          gameContext.sendPacket(
              clientSession,
              new Packet(60812, BackpackSender.buildDefinition(invRow, invRow.count())));
        }
      }
    }
  }

  @Deprecated
  public static void sendOne(
      GameContext gameContext, FeatureDb featureDb, Session clientSession, long sendOneId) {
    if (FeatureConfig.INV_TEMPLATE && clientSession != null && sendOneId > 0L) {
      featureDb.inventory(sendOneId).stream()
          .filter(invRow -> !invRow.equipped() && invRow.slot() >= 0)
          .findFirst()
          .ifPresent(
              inputInvRow ->
                  gameContext.sendPacket(
                      clientSession,
                      new Packet(
                          60812,
                          BackpackSender.buildDefinition(inputInvRow, inputInvRow.count()))));
    }
  }
}
