package org.jfzr.protocol;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.util.Arrays;
import java.util.Map;
import org.jfzr.data.dao.ConsumableUseDao;
import org.jfzr.feature.BackpackSender;
import org.jfzr.feature.FeatureDb;
import org.jfzr.game.GameContext;
import org.jfzr.session.Session;

public final class ConsumableUseCodec {
  public static final int RESULT = 14117;

  private ConsumableUseCodec() {
  }

  public static ConsumableUseCodec.Request request(byte[] var0) {
    if (var0 != null && (var0.length == 6 || var0.length == 9)) {
      PacketReader var1 = new PacketReader(var0);
      long var2 = var1.u32();
      if (var2 > 2147483647L) {
        throw new IllegalArgumentException("Invalid inventory tab");
      } else {
        return new ConsumableUseCodec.Request((int)var2, var1.u16());
      }
    } else {
      throw new IllegalArgumentException("Invalid UseItem request length");
    }
  }

  public static byte[] used(FeatureDb.InvRow var0, int var1) {
    byte[] var2 = var1 == 0 ? BackpackSender.buildEmpty(var0.tab(), var0.slot()) : BackpackSender.buildDefinition(var0, var1);
    if (var2 == null) {
      throw new IllegalStateException("Missing inventory item template");
    } else {
      put32(var2, var2.length - 12, -1);
      put32(var2, var2.length - 8, 3);
      return var2;
    }
  }

  public static int result(String var0) {
    return switch (var0) {
      case "OK" -> 0;
      case "NO_USABLE_ITEM" -> 1;
      case "LEVEL_LIMIT" -> 3;
      case "INVENTORY_FULL" -> 6;
      case "COOLDOWN_NOT_FINISHED" -> 8;
      case "NO_CHARACTER" -> 16;
      case "UNKNOWN_COOLDOWN" -> 17;
      case "PLAYER_IS_DEAD" -> 19;
      case "CURRENT_HP_FULL" -> 20;
      case "CURRENT_MP_FULL" -> 21;
      case "CURRENT_HP_AND_MP_FULL" -> 22;
      case "CANNOT_USE_IN_VILLAGE" -> 23;
      case "TITLE_ALREADY_ACTIVE" -> 34;
      default -> 47;
    };
  }

  public static int effect(String var0) {
    return switch (var0) {
      case "OPEN_ITEMPACKAGE" -> 6;
      case "ACTIVE_TITLE" -> 37;
      default -> 0;
    };
  }

  public static byte[] reply(GameContext var0, Session var1, ConsumableUseDao.Outcome var2) {
    PacketWriter var3 = new PacketWriter().u32((long)result(var2.code())).u32((long)var1.playerSerial());
    var3.fieldTag("ItemInfo");
    if (var2.before() == null) {
      var3.u16(24720).u16(0).u32(0L);
    } else {
      var3.bytes(item(var0, var1, var2.before(), var2.before().count()));
    }

    var3.u32((long)effect(var2.effect())).fieldTag("UseItemOutputItems").fieldTag("array").u32((long)var2.rewards().size());

    for (int var4 = 0; var4 < var2.rewards().size(); var4++) {
      FeatureDb.InvRow var5 = var2.rewards().get(var4).item();
      var3.fieldTag("item_" + var4).bytes(item(var0, var1, var5, var5.count()));
    }

    var3.fieldTag("RecoveredFatigues").fieldTag("associative_array").u32(0L).fieldTag("BlockExpiration").u16(30425).u64(0L);
    return var3.toByteArray();
  }

  private static byte[] item(GameContext var0, Session var1, FeatureDb.InvRow var2, int var3) {
    byte[] var4 = BackpackSender.buildDefinition(var2, var3);
    if (var4 == null) {
      throw new IllegalStateException("Missing item template");
    } else {
      var4 = InventoryItemMetadataSync.rewrite(var0, var1, new Packet(60812, var4)).body();
      if (var0.equipment().inventoryMetadata((long)var1.characterId(), var2.id(), var2.tab(), ItemHash.of(var2.itemId())) == null) {
        try (
          Connection var5 = var0.database().open();
          PreparedStatement var6 = var5.prepareStatement("SELECT Grade FROM ItemInfo WHERE row_id=? AND Id=?");
        ) {
          var6.setLong(1, var2.itemRowId());
          var6.setString(2, var2.itemId());

          try (ResultSet var7 = var6.executeQuery()) {
            if (!var7.next()) {
              throw new IllegalStateException("Consumed item definition missing");
            }

            var4 = EquipmentCodec.patchInventoryMetadata(var4, var7.getString(1), 0.0F, Map.of());
          }
        } catch (Exception var16) {
          throw new IllegalStateException("Encode consumed source item failed", var16);
        }
      }

      return Arrays.copyOfRange(var4, 6, var4.length - 14);
    }
  }

  private static void put32(byte[] var0, int var1, int var2) {
    for (int var3 = 0; var3 < 4; var3++) {
      var0[var1 + var3] = (byte)(var2 >>> 8 * var3);
    }
  }

  public static record Request(int tab, int slot) {
  }
}
