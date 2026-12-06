package org.jfzr.protocol;

public final class VillageReturnCodec {
  public static final int RESULT = 11111;

  private VillageReturnCodec() {
  }

  public static byte[] success(String var0, String var1, long var2) {
    if (var0 != null && !var0.isBlank() && var1 != null && !var1.isBlank()) {
      return new PacketWriter().bytes(RoleListBuilder.wstr(var0)).bytes(RoleListBuilder.wstr(var1)).u32(var2).toByteArray();
    } else {
      throw new IllegalArgumentException("Missing return-village destination");
    }
  }
}
