package org.jfzr.protocol;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;

public final class SkillLevelBuilder {
  private SkillLevelBuilder() {
  }

  public static byte[] build(byte[] var0, String var1, int var2) {
    if (var0 == null || var0.length < 80 || var1 == null || var1.isEmpty()) {
      return null;
    } else if (readU32(var0, 4) != 960277699) {
      return null;
    } else if (readU32(var0, 8) != 1) {
      return null;
    } else {
      byte var3 = 16;
      int var4 = readU16(var0, var3);
      if (var4 >= 2 && var4 <= 60) {
        int var5 = var3 + 2 + var4 * 2;
        if (var5 + 4 + 4 + 28 > var0.length) {
          return null;
        } else {
          int var6 = var5 + 4;
          int var7 = var0.length - var6;
          ByteArrayOutputStream var8 = new ByteArrayOutputStream(var0.length + 64);

          try {
            var8.write(var0, 0, var3);
            String var9 = var1 + "\u0000";
            byte[] var10 = var9.getBytes(StandardCharsets.UTF_16LE);
            var8.write(var9.length() & 0xFF);
            var8.write(var9.length() >>> 8 & 0xFF);
            var8.writeBytes(var10);
            writeU32(var8, Math.max(1, var2));
            var8.write(var0, var6, var7);
          } catch (IOException var11) {
            return null;
          }

          return var8.toByteArray();
        }
      } else {
        return null;
      }
    }
  }

  private static void writeU32(ByteArrayOutputStream var0, int var1) throws IOException {
    var0.write(var1 & 0xFF);
    var0.write(var1 >>> 8 & 0xFF);
    var0.write(var1 >>> 16 & 0xFF);
    var0.write(var1 >>> 24 & 0xFF);
  }

  private static int readU16(byte[] var0, int var1) {
    return var1 + 2 > var0.length ? 0 : var0[var1] & 0xFF | (var0[var1 + 1] & 0xFF) << 8;
  }

  private static int readU32(byte[] var0, int var1) {
    return var1 + 4 > var0.length ? 0 : var0[var1] & 0xFF | (var0[var1 + 1] & 0xFF) << 8 | (var0[var1 + 2] & 0xFF) << 16 | (var0[var1 + 3] & 0xFF) << 24;
  }
}
