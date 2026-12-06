package org.jfzr.protocol;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;

public final class QuickSlotBuilder {
  private static final int TAG_ENTRY = 1418910766;
  public static final String TYPE_SKILL = "SKILL";
  public static final String TYPE_ITEM = "ITEM";
  private static final int OFF_SLOT = 0;
  private static final int OFF_TAG = 4;
  private static final int TAIL_LEN = 2;

  private QuickSlotBuilder() {
  }

  public static byte[] build(int var0, String var1, String var2) {
    if (var0 >= 1 && var1 != null && !var1.isEmpty()) {
      String var3 = var2 == null ? "" : var2;
      ByteArrayOutputStream var4 = new ByteArrayOutputStream(40 + var3.length() * 2);

      try {
        writeU32(var4, var0);
        writeU32(var4, 1418910766);
        writeWStr(var4, var1);
        writeWStr(var4, var3);

        for (int var5 = 0; var5 < 2; var5++) {
          var4.write(0);
        }
      } catch (IOException var6) {
        return null;
      }

      return var4.toByteArray();
    } else {
      return null;
    }
  }

  private static void writeWStr(ByteArrayOutputStream var0, String var1) throws IOException {
    String var2 = var1 + "\u0000";
    var0.write(var2.length() & 0xFF);
    var0.write(var2.length() >>> 8 & 0xFF);
    var0.writeBytes(var2.getBytes(StandardCharsets.UTF_16LE));
  }

  private static void writeU32(ByteArrayOutputStream var0, int var1) throws IOException {
    var0.write(var1 & 0xFF);
    var0.write(var1 >>> 8 & 0xFF);
    var0.write(var1 >>> 16 & 0xFF);
    var0.write(var1 >>> 24 & 0xFF);
  }
}
