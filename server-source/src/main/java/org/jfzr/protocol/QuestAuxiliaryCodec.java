package org.jfzr.protocol;

import java.util.Map;
import java.util.TreeMap;
import org.jfzr.data.dao.QuestAuxiliaryDao;

public final class QuestAuxiliaryCodec {
  private QuestAuxiliaryCodec() {
  }

  public static byte[] activeTitle(QuestAuxiliaryDao.Title var0) {
    PacketWriter var1 = new PacketWriter()
      .u32(0L)
      .bytes(RoleListBuilder.wstr(var0.group()))
      .bytes(RoleListBuilder.wstr(var0.subgroup()))
      .fieldTag("Title")
      .fieldTag("Apple::Title")
      .bytes(RoleListBuilder.wstr(var0.id()))
      .u64(var0.oid());
    status(var1, var0.status());
    empty(var1, "EventOptions", "array");
    var1.fieldTag("PeriodOption").fieldTag("Apple::Title::PeriodOptionInfo");
    status(var1, Map.of());
    empty(var1, "EventOptions", "array");
    date(var1, 0L);
    date(var1, 271389657600000000L);
    return var1.toByteArray();
  }

  public static byte[] unlocked(int var0) {
    return new PacketWriter().u32(0L).u32(0L).u16(var0).toByteArray();
  }

  private static void status(PacketWriter var0, Map<String, Float> var1) {
    var0.fieldTag("Status").fieldTag("associative_array").u32((long)var1.size());
    new TreeMap<String, Float>(var1).forEach((var1x, var2) -> var0.bytes(RoleListBuilder.wstr(var1x)).f32(var2));
  }

  private static void empty(PacketWriter var0, String var1, String var2) {
    var0.fieldTag(var1).fieldTag(var2).u32(0L);
  }

  private static void date(PacketWriter var0, long var1) {
    var0.fieldTag("ExpirationTime").fieldTag("Apple::DateTime").u64(var1);
  }
}
