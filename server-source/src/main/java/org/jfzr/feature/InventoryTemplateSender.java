package org.jfzr.feature;

import org.jfzr.game.GameContext;
import org.jfzr.protocol.Packet;
import org.jfzr.session.Session;

public final class InventoryTemplateSender {
  private InventoryTemplateSender() {
  }

  static int sdbm(String var0) {
    return BackpackSender.sdbm(var0);
  }

  public static void sendAll(GameContext var0, FeatureDb var1, Session var2, long var3) {
    if (FeatureConfig.INV_TEMPLATE && var2 != null && var3 > 0L) {
      for (FeatureDb.InvRow var6 : var1.inventory(var3)) {
        if (!var6.equipped() && var6.slot() >= 0) {
          var0.sendPacket(var2, new Packet(60812, BackpackSender.buildDefinition(var6, var6.count())));
        }
      }
    }
  }

  @Deprecated
  public static void sendOne(GameContext var0, FeatureDb var1, Session var2, long var3) {
    if (FeatureConfig.INV_TEMPLATE && var2 != null && var3 > 0L) {
      var1.inventory(var3)
        .stream()
        .filter(var0x -> !var0x.equipped() && var0x.slot() >= 0)
        .findFirst()
        .ifPresent(var2x -> var0.sendPacket(var2, new Packet(60812, BackpackSender.buildDefinition(var2x, var2x.count()))));
    }
  }
}
