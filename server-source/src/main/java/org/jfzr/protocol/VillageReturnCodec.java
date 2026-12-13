package org.jfzr.protocol;

public final class VillageReturnCodec {
  public static final int RESULT = 11111;

  private VillageReturnCodec() {}

  public static byte[] success(String successKey, String inputSuccessKey, long successId) {
    if (successKey != null
        && !successKey.isBlank()
        && inputSuccessKey != null
        && !inputSuccessKey.isBlank()) {
      return new PacketWriter()
          .bytes(RoleListBuilder.wstr(successKey))
          .bytes(RoleListBuilder.wstr(inputSuccessKey))
          .u32(successId)
          .toByteArray();
    } else {
      throw new IllegalArgumentException("Missing return-village destination");
    }
  }
}
