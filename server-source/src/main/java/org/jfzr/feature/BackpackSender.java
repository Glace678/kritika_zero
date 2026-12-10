package org.jfzr.feature;

import java.sql.Connection;
import java.sql.SQLException;
import java.util.Map;
import org.jfzr.game.GameContext;
import org.jfzr.net.WireDiagnostics;
import org.jfzr.protocol.ActorInventoryNativeCodec;
import org.jfzr.protocol.InventoryItemBusiness;
import org.jfzr.session.Session;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

public final class BackpackSender {
  private static final Logger log = LoggerFactory.getLogger(BackpackSender.class);

  private BackpackSender() {
  }

  public static int sdbm(String var0) {
    int var1 = 0;

    for (int var2 = 0; var2 < var0.length(); var2++) {
      var1 = var0.charAt(var2) + (var1 << 6) + (var1 << 16) - var1;
    }

    return var1;
  }

  public static int sendAll(GameContext var0, FeatureDb var1, Session var2, long var3) {
    if (!FeatureConfig.INV_SEND) {
      return 0;
    } else {
      int var5 = 0;

      try (Connection var6 = var0.database().open()) {
        var6.setAutoCommit(false);

        for (FeatureDb.InvRow var8 : var1.inventory(var3)) {
          if (!var8.equipped() && var8.slot() >= 0 && send(var0, var2, var8, var6)) {
            var5++;
          }
        }

        var6.commit();
      } catch (SQLException var11) {
        throw new IllegalStateException("Restore inventory snapshot failed", var11);
      }

      log.info("[backpack] sent {} database item definitions (character={})", var5, var3);
      return var5;
    }
  }

  public static byte[] buildDefinition(FeatureDb.InvRow var0, int var1) {
    return buildDefinition(var0, var1, false);
  }

  public static byte[] buildDefinition(FeatureDb.InvRow var0, int var1, boolean var2) {
    return definition(var0, Math.max(0, var1), FeatureConfig.DELTA_UPDATE, FeatureConfig.MOVE_REASON);
  }

  public static byte[] buildCommittedDefinition(Connection connection, FeatureDb.InvRow row) {
    return definition(row, row.count(), FeatureConfig.DELTA_UPDATE, FeatureConfig.MOVE_REASON, connection);
  }

  public static byte[] buildAcquired(FeatureDb.InventoryChange var0) {
    return definition(var0.item(), var0.item().count(), var0.added(), 1);
  }

  public static byte[] buildDelete(FeatureDb.InvRow var0, int var1) {
    return buildEmpty(Math.max(0, var0.tab()), var0.slot(), -Math.max(1, var1));
  }

  public static byte[] buildEmpty(int var0, int var1) {
    return buildEmpty(var0, var1, -1);
  }

  private static byte[] buildEmpty(int var0, int var1, int var2) {
    return encode(var0, var1, InventoryItemBusiness.empty(), var2, FeatureConfig.MOVE_REASON);
  }

  private static byte[] definition(FeatureDb.InvRow var0, int var1, int var2, int var3) {
    return definition(var0, var1, var2, var3, null);
  }

  private static byte[] definition(FeatureDb.InvRow var0, int var1, int var2, int var3, Connection var4) {
    if (FeatureConfig.MOVE_FLAGS > 0) {
      throw new IllegalStateException("SetItem optional flags are derived from typed instance fields");
    } else {
      return encode(
        Math.max(0, var0.tab()),
        var0.slot(),
        var4 == null ? InventoryItemBusiness.inventory(var0, var1) : InventoryItemBusiness.inventory(var4, var0, var1),
        var2,
        var3
      );
    }
  }

  private static byte[] encode(int var0, int var1, Map<String, Object> var2, int var3, int var4) {
    if (var0 >= 0 && var1 >= 0 && var1 <= 65535) {
      return ActorInventoryNativeCodec.encode(
        60812,
        Map.of(
          "TabIndex",
          (long)var0,
          "ItemInfo",
          var2,
          "SlotIndex",
          (long)var1,
          "DeltaStackCount",
          (long)var3,
          "ChangeReason",
          Integer.toUnsignedLong(var4),
          "OldItemId",
          ""
        )
      );
    } else {
      throw new IllegalArgumentException("Invalid inventory position");
    }
  }

  private static boolean send(GameContext var0, Session var1, FeatureDb.InvRow var2, Connection var3) {
    if (!FeatureConfig.INV_DEF) {
      return false;
    } else {
      try {
        byte[] var4 = definition(var2, Math.max(1, var2.count()), 1, FeatureConfig.RESTORE_REASON, var3);
        var0.sendInventoryDefinition(var1, var4);
        if (FeatureConfig.INV_REPLAY_ALL) {
          log.warn("[backpack] obsolete capture-segment replay ignored; only database SetItem is sent");
        }

        if (WireDiagnostics.frames()) {
          log.info(
            "[backpack] restored tab={} slot={} item={} serial={} stack={} reason={}",
            new Object[]{var2.tab(), var2.slot(), var2.itemId(), var2.id(), var2.count(), FeatureConfig.RESTORE_REASON}
          );
        }
        return true;
      } catch (RuntimeException var5) {
        log.warn("[backpack] item definition failed: {}", var5.getMessage());
        return false;
      }
    }
  }
}
