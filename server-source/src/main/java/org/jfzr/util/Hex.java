package org.jfzr.util;

public final class Hex {
  private static final char[] DIGITS = "0123456789abcdef".toCharArray();

  private Hex() {
  }

  public static String toHex(byte[] var0) {
    return toHex(var0, 0, var0 == null ? 0 : var0.length);
  }

  public static String toHex(byte[] var0, int var1, int var2) {
    if (var0 == null) {
      return "(null)";
    } else {
      int var3 = Math.min(var0.length, var1 + var2);
      if (var1 >= var3) {
        return "";
      } else {
        char[] var4 = new char[(var3 - var1) * 2];
        int var5 = 0;

        for (int var6 = var1; var6 < var3; var6++) {
          int var7 = var0[var6] & 255;
          var4[var5++] = DIGITS[var7 >>> 4];
          var4[var5++] = DIGITS[var7 & 15];
        }

        return new String(var4);
      }
    }
  }

  public static String dump(byte[] var0, int var1, int var2) {
    String var3 = toHex(var0, var1, var2);
    int var4 = Math.min(var0.length, var1 + var2);
    StringBuilder var5 = new StringBuilder(var3.length() + (var4 - var1) + 8);
    var5.append(var3);
    var5.append("  |");

    for (int var6 = var1; var6 < var4; var6++) {
      int var7 = var0[var6] & 255;
      var5.append(var7 >= 32 && var7 < 127 ? (char)var7 : '.');
    }

    var5.append('|');
    return var5.toString();
  }

  public static byte[] fromHex(String var0) {
    String var1 = var0.replaceAll("[^0-9a-fA-F]", "");
    byte[] var2 = new byte[var1.length() / 2];

    for (int var3 = 0; var3 < var2.length; var3++) {
      var2[var3] = (byte)Integer.parseInt(var1.substring(var3 * 2, var3 * 2 + 2), 16);
    }

    return var2;
  }

  public static String u16(byte[] var0, int var1) {
    return String.format("0x%04X", var0[var1] & 255 | (var0[var1 + 1] & 255) << 8);
  }

  public static String u32(byte[] var0, int var1) {
    return String.format(
      "0x%08X", (long)var0[var1] & 255L | ((long)var0[var1 + 1] & 255L) << 8 | ((long)var0[var1 + 2] & 255L) << 16 | ((long)var0[var1 + 3] & 255L) << 24
    );
  }
}
