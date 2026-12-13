package org.jfzr.protocol;

import org.jfzr.data.dao.EquipmentDao;
import org.jfzr.game.GameContext;
import org.jfzr.session.Session;

public final class InventoryItemMetadataSync {
  private InventoryItemMetadataSync() {}

  public static Packet rewrite(GameContext gameContext, Session clientSession, Packet packet) {
    if (packet.opcode() == 60812 && clientSession.characterId() > 0 && packet.body().length >= 26) {
      PacketReader packetReader = new PacketReader(packet.body());
      int u32 = (int) packetReader.u32();
      if (packetReader.u16() == 36483 && packetReader.u16() == 24720) {
        packetReader.u16();
        int currentU32 = (int) packetReader.u32();
        if (currentU32 == 0) {
          return packet;
        } else {
          long u64 = packetReader.u64();
          EquipmentDao.InventoryMetadata inventoryMetadata =
              gameContext
                  .equipment()
                  .inventoryMetadata((long) clientSession.characterId(), u64, u32, currentU32);
          if (inventoryMetadata == null) {
            return packet;
          } else {
            byte[] updated = applyMetadata(packet.body(), inventoryMetadata);
            return updated == null ? packet : new Packet(packet.opcode(), updated);
          }
        }
      } else {
        return packet;
      }
    } else {
      return packet;
    }
  }

  public static byte[] applyMetadata(byte[] body, EquipmentDao.InventoryMetadata metadata) {
    if (metadata == null) {
      return body;
    }
    String grade = metadata.grade();
    if (grade != null && (grade.isBlank() || grade.length() > 64 || grade.indexOf(0) >= 0)) {
      org.slf4j.LoggerFactory.getLogger(InventoryItemMetadataSync.class)
          .warn("Ignoring invalid persisted inventory grade");
      grade = null;
    }
    byte[] updated =
        EquipmentCodec.patchInventoryMetadata(
            body, grade, metadata.durability(), metadata.status());
    if (updated != null && metadata.enhanceLevel() > 0) {
      updated = EquipmentCodec.patchInventoryEnhanceLevel(updated, metadata.enhanceLevel());
    }
    return updated;
  }
}
