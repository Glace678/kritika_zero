package org.jfzr.protocol;

import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.util.List;
import java.util.OptionalLong;
import org.jfzr.data.dao.NpcVitalDao;
import org.jfzr.game.GameContext;
import org.jfzr.session.Session;

public final class NpcVitalSync {
  private NpcVitalSync() {
  }

  public static Packet rewrite(GameContext var0, Session var1, Packet var2) {
    if (var1 != null && !var1.villageEntry() && (var2.opcode() == 63236 || var2.opcode() == 27988)) {
      String var3;
      int var4;
      int var5;
      if (var2.opcode() == 63236) {
        if (var2.body().length < 36) {
          return var2;
        }

        int var6 = (int)new PacketReader(var2.body()).u32();
        List var7 = var1.baseNpcIds();
        if (var7.isEmpty()) {
          var7 = var0.stageInfos().baseNpcs(var1.currentStage(), var1.combatSector());
        }

        if (var6 < 0 || var6 >= var7.size()) {
          return var2;
        }

        var3 = (String)var7.get(var6);
        var4 = 20;
        var5 = 28;
      } else {
        PacketReader var17 = new PacketReader(var2.body());
        var3 = QuestCodec.readString(var17);

        for (int var19 = 0; var19 < 3; var19++) {
          QuestCodec.readString(var17);
        }

        var5 = var17.position() + 16;
        var4 = var17.position() + 28;
      }

      OptionalLong var18 = new NpcVitalDao(var0.database()).maximum(var3, var1.currentStage());
      if (var18.isEmpty()) {
        return var2;
      } else {
        byte[] var20 = (byte[])var2.body().clone();
        ByteBuffer var8 = ByteBuffer.wrap(var20).order(ByteOrder.LITTLE_ENDIAN);
        long var9 = var8.getLong(var4);
        long var11 = var8.getLong(var5);
        long var13 = var18.getAsLong();
        long var15 = var9 > 0L ? Math.min(var13, Math.max(0L, (long)((double)var13 * (double)var11 / (double)var9))) : var13;
        var8.putLong(var4, var13);
        var8.putLong(var5, var15);
        return new Packet(var2.opcode(), var20);
      }
    } else {
      return var2;
    }
  }
}
