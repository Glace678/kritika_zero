package org.jfzr.protocol;

import java.io.ByteArrayOutputStream;
import java.util.List;

public final class PopStageInfoBuilder {
  private static final int TAG_COMPRESSED_SET_POP_STAGE_INFOS = 53112;
  private static final int TAG_COMPRESSED_DATA = 34637;
  private static final int CONTAINER_ASSOCIATIVE = 52878;
  private static final int CONTAINER_ARRAY = 14652;
  private static final int ALGO_LZ4 = 1;

  private PopStageInfoBuilder() {
  }

  public static byte[] buildSetPopStageInfos(List<String> var0) {
    byte[] var1 = rawPayload(var0);
    byte[] var2 = lz4LiteralOnly(var1);
    PacketWriter var3 = new PacketWriter();
    var3.u16(53112);
    var3.u16(52878);
    var3.u32(1L);
    var3.u16(34637);
    var3.u16(14652);
    var3.u32((long)var1.length);
    var3.u8(1);
    var3.bytes(var2);
    return var3.toByteArray();
  }

  public static byte[] buildAvailableStartStageResult(List<String> var0) {
    PacketWriter var1 = new PacketWriter();
    var1.fieldTag("AvailableStartStageResult");
    var1.u16(14652);
    List var2 = var0 == null ? List.of() : var0;
    var1.u32((long)var2.size());

    for (String var4 : (java.lang.Iterable<String>)(java.lang.Iterable<?>)(var2)) {
      if (var4 != null && !var4.isBlank()) {
        var1.bytes(RoleListBuilder.wstr(var4));
      }
    }

    return var1.toByteArray();
  }

  public static byte[] rawPayload(List<String> var0) {
    ByteArrayOutputStream var1 = new ByteArrayOutputStream();
    PacketWriter var2 = new PacketWriter().u32(var0 == null ? 0L : (long)var0.size());
    var1.writeBytes(var2.toByteArray());
    if (var0 != null) {
      for (String var4 : var0) {
        if (var4 != null && !var4.isBlank()) {
          var1.writeBytes(RoleListBuilder.wstr(var4));
        }
      }
    }

    return var1.toByteArray();
  }

  public static byte[] lz4LiteralOnly(byte[] var0) {
    int var1 = var0 == null ? 0 : var0.length;
    ByteArrayOutputStream var2 = new ByteArrayOutputStream(var1 + 16);
    int var3 = Math.min(15, var1) << 4;
    var2.write(var3);
    int var4 = var1 - Math.min(15, var1);
    int var5 = 0;

    while (var4 > 0 && var5++ < 1024) {
      int var6 = Math.min(255, var4);
      var2.write(var6);
      var4 -= var6;
    }

    if (var1 > 0) {
      var2.writeBytes(var0);
    }

    return var2.toByteArray();
  }
}
