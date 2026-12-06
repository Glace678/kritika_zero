package org.jfzr.protocol;

import org.jfzr.data.dao.CharacterDao;
import org.jfzr.data.dao.InventoryCapacityDao;
import org.jfzr.game.GameContext;
import org.jfzr.session.Session;

public final class InventoryCapacitySync {
  private InventoryCapacitySync() {
  }

  public static void publish(GameContext var0, Session var1) {
    if (var1.characterId() > 0) {
      CharacterDao.Character var2 = var0.characters().findById((long)var1.characterId());
      if (var2 != null) {
        InventoryCapacityDao.State var3 = new InventoryCapacityDao(var0.database()).state(var2.id());
        var0.sendRaw(var1, new Packet(9317, ProgressionSync.playerInfo(var2.name(), 41, (long)var3.wireLevel(), (long)var3.wireLevel(), 0)));
      }
    }
  }

  public static Packet rewrite(GameContext var0, Session var1, Packet var2) {
    if (var2.opcode() != 15724) {
      if (var2.opcode() == 9317 && var1.characterId() > 0) {
        PacketReader var11 = new PacketReader(var2.body());
        String var12 = QuestCodec.readString(var11);
        if (var11.u32() != 41L) {
          return var2;
        } else {
          CharacterDao.Character var13 = var0.characters().findById((long)var1.characterId());
          if (var13 != null && var13.name().equals(var12)) {
            InventoryCapacityDao.State var14 = new InventoryCapacityDao(var0.database()).state(var13.id());
            return new Packet(var2.opcode(), ProgressionSync.playerInfo(var12, 41, (long)var14.wireLevel(), (long)var14.wireLevel(), 0));
          } else {
            return var2;
          }
        }
      } else {
        return var2;
      }
    } else {
      PacketReader var3 = new PacketReader(var2.body());
      String var4 = QuestCodec.readString(var3);
      String var5 = QuestCodec.readString(var3);
      CharacterDao.Character var6 = var0.characters().findByLoginAndName(var4, var5);
      if (var6 == null) {
        return var2;
      } else {
        int var7 = dynamicExpansionOffset(var2.body());
        byte[] var8 = (byte[])var2.body().clone();
        int var9 = new InventoryCapacityDao(var0.database()).state(var6.id()).wireLevel();

        for (int var10 = 0; var10 < 4; var10++) {
          var8[var7 + var10] = (byte)(var9 >>> 8 * var10);
        }

        return new Packet(var2.opcode(), var8);
      }
    }
  }

  public static int dynamicExpansionOffset(byte[] var0) {
    PacketReader var1 = new PacketReader(var0);
    QuestCodec.readString(var1);
    QuestCodec.readString(var1);
    if (var1.u16() == OpcodeHash.hash16("DynamicInfo") && var1.u16() == OpcodeHash.hash16("Apple::DynamicPlayerInfo")) {
      int var2 = -1;

      for (int var3 = var1.position(); var3 + 20 <= var0.length; var3++) {
        PacketReader var4 = new PacketReader(var0, var3);
        if (var4.u16() == OpcodeHash.hash16("PartyIntrusionProbabilites") && var4.u16() == OpcodeHash.hash16("associative_array")) {
          int var5;
          try {
            long var6 = var4.u32();
            if (var6 > 4096L || var6 * 8L > (long)var4.remaining()) {
              continue;
            }

            for (int var8 = 0; (long)var8 < var6; var8++) {
              QuestCodec.readString(var4);
              if (!Float.isFinite(Float.intBitsToFloat((int)var4.u32()))) {
                throw new IllegalArgumentException("Invalid intrusion probability");
              }
            }

            var4.u32();
            var5 = var4.position();
            var4.u32();
            if (var4.u16() != OpcodeHash.hash16("EventInfo") || var4.u16() != OpcodeHash.hash16("Apple::DynamicPlayerInfo::EventPlayerInfo")) {
              continue;
            }
          } catch (IndexOutOfBoundsException | IllegalArgumentException var9) {
            continue;
          }

          if (var2 >= 0) {
            throw new IllegalArgumentException("Ambiguous DynamicPlayerInfo capacity field");
          }

          var2 = var5;
        }
      }

      if (var2 < 0) {
        throw new IllegalArgumentException("Missing typed DynamicPlayerInfo capacity field");
      } else {
        return var2;
      }
    } else {
      throw new IllegalArgumentException("Unsupported DynamicPlayerInfo object");
    }
  }
}
