package org.jfzr.protocol;

import java.nio.charset.StandardCharsets;
import org.jfzr.util.Hex;

public final class WorldStatusPush {
  public static final int OPCODE = 65389;
  private static final int FLAG0 = 15;
  private static final int FLAG1 = 65;
  private static final int FLAG2 = 3;
  private static final int FLAG3 = 178;
  private static final int TAIL_U32_1 = 500;
  private static final int TAIL_U32_2 = 77;
  private static final int TAIL_U32_3 = 256;
  private static final int TAIL_U32_4 = 256;
  private static final int TAIL_U8 = 0;

  private WorldStatusPush() {
  }

  public static byte[] buildBody(String var0, String var1, String var2) {
    PacketWriter var3 = new PacketWriter();
    var3.u8(15).u8(65).u8(3).u8(178).u32(1L);
    wstr(var3, var0);
    wstr(var3, var0);
    wstr(var3, var1);
    wstr(var3, var2);
    var3.u32(500L).u32(77L).u32(256L).u32(256L).u8(0);
    return var3.toByteArray();
  }

  public static void wstr(PacketWriter var0, String var1) {
    byte[] var2 = (var1 + "\u0000").getBytes(StandardCharsets.UTF_16LE);
    var0.u16(var2.length / 2);
    var0.bytes(var2);
  }

  public static void selfCheck() {
    byte[] var0 = buildBody("\u4e00\u533a \u5b8c\u7f8e\u4e16\u754c", "127.0.0.1:39036", "COMFORTABLE");
    String var1 = Hex.toHex(var0, var0.length - 17, 17);
    String var2 = "f40100004d000000000100000001000000";
    if (!var2.equals(var1)) {
      throw new IllegalStateException(
        "WorldInfo \u5c3e\u5b57\u6bb5\u4e0e\u672c\u5730\u5b9e\u6d4b\u4e0d\u7b26 | \u671f\u671b " + var2 + " | \u5b9e\u9645 " + var1
      );
    } else {
      String var3 = Hex.toHex(var0, 0, 8);
      if (!"0f4103b201000000".equals(var3)) {
        throw new IllegalStateException("WorldInfo \u5934\u90e8\u4e0e\u672c\u5730\u5b9e\u6d4b\u4e0d\u7b26 | \u5b9e\u9645 " + var3);
      }
    }
  }
}
