package org.jfzr.protocol;

import java.util.List;
import org.jfzr.data.dao.StageLicenseDao;

public final class StageLicenseCodec {
  public static final int PARTIAL = 3064;
  public static final int SET = 21494;
  public static final int START = 36249;
  public static final int FAILED = 1293;
  public static final int CHANGED = 36990;
  public static final int INVALID_LICENSE = 9;
  public static final int BLOCK_STAGE = 15;

  private StageLicenseCodec() {
  }

  public static byte[] licenses(List<StageLicenseDao.License> var0) {
    PacketWriter var1 = new PacketWriter().fieldTag("Licenses").u16(52878).u32((long)var0.size());

    for (int var2 = 0; var2 < var0.size(); var2++) {
      StageLicenseDao.License var3 = (StageLicenseDao.License)var0.get(var2);
      var1.bytes(RoleListBuilder.wstr(var3.stageId()))
        .fieldTag("item_second_" + var2)
        .u16(63039)
        .bytes(RoleListBuilder.wstr(var3.difficulty()))
        .u64(var3.oid())
        .u32((long)var3.type());
    }

    return var1.toByteArray();
  }

  public static byte[] partial(String var0, String var1, List<StageLicenseDao.License> var2) {
    return new PacketWriter().bytes(RoleListBuilder.wstr(var0)).bytes(RoleListBuilder.wstr(var1)).bytes(licenses(var2)).toByteArray();
  }

  public static byte[] changed(StageLicenseDao.License var0) {
    return new PacketWriter().u32((long)ItemHash.of(var0.stageId())).u32((long)var0.wire()).u32((long)var0.type()).u8(0).toByteArray();
  }

  public static byte[] failure(String var0, int var1) {
    return new PacketWriter()
      .fieldTag("PlayerIds")
      .u16(14652)
      .u32(1L)
      .bytes(RoleListBuilder.wstr(var0))
      .fieldTag("BlockExpiration")
      .u16(30425)
      .u64(0L)
      .u32((long)var1)
      .toByteArray();
  }

  public static byte[] start(byte[] var0, String var1, int var2, int var3) {
    PacketReader var4 = new PacketReader(var0);
    var4.u32();
    QuestCodec.readString(var4);
    int var5 = var4.position();
    if (var0.length < var5 + 8) {
      throw new IllegalArgumentException("Short StartStage template");
    } else {
      byte[] var6 = (byte[])var0.clone();
      put32(var6, 0, ItemHash.of(var1));
      put32(var6, var5, var2);
      int var7 = var5 + 20;
      if (var6.length >= var7 + 4) {
        put32(var6, var7, var3);
      }

      return var6;
    }
  }

  public static byte[] start(byte[] var0, String var1, int var2) {
    return start(var0, var1, var2, -1);
  }

  private static void put32(byte[] var0, int var1, int var2) {
    for (int var3 = 0; var3 < 4; var3++) {
      var0[var1 + var3] = (byte)(var2 >>> var3 * 8);
    }
  }
}
