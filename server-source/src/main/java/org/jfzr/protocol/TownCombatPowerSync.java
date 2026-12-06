package org.jfzr.protocol;

import java.util.Arrays;
import org.jfzr.data.dao.CharacterDao;
import org.jfzr.game.GameContext;
import org.jfzr.game.StageCombatPowerCalculator;
import org.jfzr.session.Session;

public final class TownCombatPowerSync {
  private TownCombatPowerSync() {
  }

  public static void afterPacket(GameContext var0, Session var1, Packet var2) {
    if (var2.opcode() == 8730 && var1.characterId() > 0 && var1.playerSerial() != 0 && !var1.actorStatusValues().isEmpty()) {
      StatusBundleCodec.Bundle var3 = StatusBundleCodec.parse(var2.body());
      if (var3.serial() == var1.playerSerial()) {
        CharacterDao.Character var4 = var0.characters().findById((long)var1.characterId());
        if (var4 != null) {
          float var5 = new StageCombatPowerCalculator(var0.database()).calculate(var0.classCodeOf(var4.classId()), var4.level(), var1.actorStatusValues());
          if (Float.isFinite(var5) && !(var5 < 0.0F)) {
            var0.sendRaw(var1, new Packet(5132, new PacketWriter().u64((long)var5).toByteArray()));
          } else {
            throw new IllegalStateException("Invalid native combat power");
          }
        }
      }
    }
  }

  public static Packet rewrite(GameContext var0, Packet var1) {
    if (var1.opcode() != 15724) {
      return var1;
    } else {
      PacketReader var2 = new PacketReader(var1.body());
      String var3 = QuestCodec.readString(var2);
      String var4 = QuestCodec.readString(var2);
      if (var0.characters().findByLoginAndName(var3, var4) == null) {
        return var1;
      } else {
        int var5 = villageDpsOffset(var1.body());
        byte[] var6 = (byte[])var1.body().clone();
        Arrays.fill(var6, var5, var5 + 8, (byte)0);
        return new Packet(var1.opcode(), var6);
      }
    }
  }

  public static int villageDpsOffset(byte[] var0) {
    int var1 = InventoryCapacitySync.dynamicExpansionOffset(var0) + 4;
    int var2 = -1;

    for (int var3 = var1 + 24; var3 + 8 <= var0.length; var3++) {
      PacketReader var4 = new PacketReader(var0, var3);
      if (var4.u16() == OpcodeHash.hash16("ReceiveDpsRankRewardDateTimes") && var4.u16() == OpcodeHash.hash16("associative_array")) {
        long var5 = var4.u32();
        if (var5 <= 4096L && var5 * 12L <= (long)var4.remaining()) {
          if (var2 >= 0) {
            throw new IllegalArgumentException("Ambiguous village DPS scalar tail");
          }

          var2 = var3 - 20;
        }
      }
    }

    if (var2 < 0) {
      throw new IllegalArgumentException("Missing village DPS scalar tail");
    } else {
      return var2;
    }
  }
}
