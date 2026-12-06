package org.jfzr.protocol;

import java.nio.charset.StandardCharsets;

public record ClientLogon(String account, String portalUserId, String loginKey, boolean otp, boolean inGameWeb, String gameSignature) {
  public static ClientLogon read(Packet var0) {
    if (var0.opcode() != 28971) {
      throw new IllegalArgumentException("Not a LogOn packet");
    } else {
      PacketReader var1 = new PacketReader(var0.body());
      String var2 = QuestCodec.readString(var1);
      String var3 = QuestCodec.readString(var1);
      String var4 = narrow(var1);
      boolean var5 = flag(var1);
      boolean var6 = flag(var1);
      String var7 = narrow(var1);
      return new ClientLogon(var2, var3, var4, var5, var6, var7);
    }
  }

  private static String narrow(PacketReader var0) {
    int var1 = var0.u16();
    if (var1 >= 1 && var1 <= var0.remaining()) {
      byte[] var2 = var0.bytes(var1);
      if (var2[var1 - 1] != 0) {
        throw new IllegalArgumentException("Missing native narrow string terminator");
      } else {
        return new String(var2, 0, var1 - 1, StandardCharsets.ISO_8859_1);
      }
    } else {
      throw new IllegalArgumentException("Invalid native narrow string length");
    }
  }

  private static boolean flag(PacketReader var0) {
    int var1 = var0.u8();
    if (var1 > 1) {
      throw new IllegalArgumentException("Invalid native boolean");
    } else {
      return var1 == 1;
    }
  }
}
