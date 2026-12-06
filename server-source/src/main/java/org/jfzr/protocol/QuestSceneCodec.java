package org.jfzr.protocol;

import java.util.Arrays;
import java.util.Collection;
import java.util.LinkedHashSet;
import org.jfzr.data.dao.QuestSceneDao;

public final class QuestSceneCodec {
  public static final int MARKS = 54262;

  private QuestSceneCodec() {
  }

  public static byte[] scenery(QuestSceneDao.Scenery var0, int var1, int var2, long var3) {
    byte[] var5 = WaveSpawner.buildCreateNpc(
      var0.npc(), var0.action(), var1, var2, var0.x(), var0.z(), var0.dx(), var0.dy(), var0.dz(), var3, var0.sx(), var0.sy(), var0.sz()
    );
    PacketReader var6 = new PacketReader(var5);

    for (int var7 = 0; var7 < 4; var7++) {
      QuestCodec.readString(var6);
    }

    return new PacketWriter()
      .bytes(RoleListBuilder.wstr(var0.npc()))
      .bytes(RoleListBuilder.wstr(var0.team()))
      .bytes(RoleListBuilder.wstr(var0.action()))
      .bytes(RoleListBuilder.wstr(var0.location()))
      .bytes(Arrays.copyOfRange(var5, var6.position(), var5.length))
      .toByteArray();
  }

  public static byte[] marks(String var0, Collection<String> var1) {
    LinkedHashSet var2 = new LinkedHashSet(var1);
    PacketWriter var3 = new PacketWriter().bytes(RoleListBuilder.wstr(var0)).fieldTag("EnabledSectorIds").fieldTag("array").u32((long)var2.size());

    for (String var5 : (java.lang.Iterable<String>)(java.lang.Iterable<?>)(var2)) {
      if (var5 == null || var5.isBlank()) {
        throw new IllegalArgumentException("Invalid quest target sector");
      }

      var3.bytes(RoleListBuilder.wstr(var5));
    }

    return var3.toByteArray();
  }
}
