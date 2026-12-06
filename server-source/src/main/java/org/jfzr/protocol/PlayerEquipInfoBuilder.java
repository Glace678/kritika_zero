package org.jfzr.protocol;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;

public final class PlayerEquipInfoBuilder {
  private PlayerEquipInfoBuilder() {
  }

  public static byte[] build(byte[] var0, String var1, String var2, String var3) {
    if (var0 == null || var0.length < 256) {
      return null;
    } else if (var2 != null && !var2.isEmpty() && var3 != null && !var3.isEmpty()) {
      byte[] var4 = "SIDECHARACTER1".getBytes(StandardCharsets.UTF_16LE);
      byte[] var5 = "Default_Equip_GUN".getBytes(StandardCharsets.UTF_16LE);
      int var6 = indexOf(var0, var4, 0);
      int var7 = indexOf(var0, var5, 0);
      if (var6 < 0 || var7 < 0) {
        return null;
      } else if (var6 > var7) {
        return null;
      } else {
        int var8 = var6 - 2;
        int var9 = var7 - 2;
        ByteArrayOutputStream var10 = new ByteArrayOutputStream(var0.length + 32);

        try {
          var10.write(var0, 0, var8);
          writeWStrBody(var10, var2);
          int var11 = var6 + var4.length;
          var10.write(var0, var11, var9 - var11);
          writeWStrBody(var10, var3);
          int var12 = var7 + var5.length;
          var10.write(var0, var12, var0.length - var12);
        } catch (IOException var13) {
          return null;
        }

        return var10.toByteArray();
      }
    } else {
      return null;
    }
  }

  private static void writeWStrBody(ByteArrayOutputStream var0, String var1) throws IOException {
    String var2 = var1 + "\u0000";
    byte[] var3 = var2.getBytes(StandardCharsets.UTF_16LE);
    var0.write(var2.length() & 0xFF);
    var0.write(var2.length() >>> 8 & 0xFF);
    var0.write(var3);
  }

  private static int indexOf(byte[] var0, byte[] var1, int var2) {
    label24:
    for (int var3 = var2; var3 + var1.length <= var0.length; var3++) {
      for (int var4 = 0; var4 < var1.length; var4++) {
        if (var0[var3 + var4] != var1[var4]) {
          continue label24;
        }
      }

      return var3;
    }

    return -1;
  }
}
