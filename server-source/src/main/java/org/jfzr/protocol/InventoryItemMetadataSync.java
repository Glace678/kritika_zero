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
            byte[] updated = applyMetadata(var2.body(), var8);
            return updated == null ? var2 : new Packet(var2.opcode(), updated);
          }
        }
      } else {
        return var2;
      }
    } else {
      return var2;
    }
  }

  public static byte[] applyMetadata(byte[] body, EquipmentDao.InventoryMetadata metadata) {
    if (metadata == null) {
      return body;
    }
    String grade = metadata.grade();
    if (grade != null && (grade.isBlank() || grade.length() > 64 || grade.indexOf(0) >= 0)) {
      org.slf4j.LoggerFactory.getLogger(InventoryItemMetadataSync.class).warn("Ignoring invalid persisted inventory grade");
      grade = null;
    }
    byte[] updated = EquipmentCodec.patchInventoryMetadata(body, grade, metadata.durability(), metadata.status());
    if (updated != null && metadata.enhanceLevel() > 0) {
      updated = EquipmentCodec.patchInventoryEnhanceLevel(updated, metadata.enhanceLevel());
    }
    return updated;
  }
}
