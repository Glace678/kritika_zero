package org.jfzr.protocol;

import org.jfzr.data.dao.EquipmentDao;
import org.jfzr.game.GameContext;
import org.jfzr.session.Session;

public final class InventoryItemMetadataSync {
  private InventoryItemMetadataSync() {
  }

  public static Packet rewrite(GameContext var0, Session var1, Packet var2) {
    if (var2.opcode() == 60812 && var1.characterId() > 0 && var2.body().length >= 26) {
      PacketReader var3 = new PacketReader(var2.body());
      int var4 = (int)var3.u32();
      if (var3.u16() == 36483 && var3.u16() == 24720) {
        var3.u16();
        int var5 = (int)var3.u32();
        if (var5 == 0) {
          return var2;
        } else {
          long var6 = var3.u64();
          EquipmentDao.InventoryMetadata var8 = var0.equipment().inventoryMetadata((long)var1.characterId(), var6, var4, var5);
          if (var8 == null) {
            return var2;
          } else {
            String var9 = var8.grade();
            if (var9.length() <= 64 && var9.indexOf(0) < 0) {
              byte[] var10 = EquipmentCodec.patchInventoryMetadata(var2.body(), var9, var8.durability(), var8.status());
              if (var8.enhanceLevel() > 0) {
                var10 = EquipmentCodec.patchInventoryEnhanceLevel(var10, var8.enhanceLevel());
              }

              return new Packet(var2.opcode(), var10);
            } else {
              throw new IllegalArgumentException("Invalid persisted inventory grade");
            }
          }
        }
      } else {
        return var2;
      }
    } else {
      return var2;
    }
  }
}
