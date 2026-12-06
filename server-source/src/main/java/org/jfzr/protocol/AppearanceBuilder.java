package org.jfzr.protocol;

import java.io.ByteArrayOutputStream;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

public final class AppearanceBuilder {
  private static final Logger log = LoggerFactory.getLogger(AppearanceBuilder.class);
  public static final int SLOT_HASH_BASE = 288379746;
  public static final String[] SLOT_NAMES = new String[]{"HEAD", "UPPER", "LOWER", "HAND", "FOOT", "FACE", "EYE"};

  private AppearanceBuilder() {
  }

  private static void putWstr(ByteArrayOutputStream var0, String var1) {
    byte[] var2 = (var1 + "\u0000").getBytes(StandardCharsets.UTF_16LE);
    var0.write(var2.length / 2 & 0xFF);
    var0.write(var2.length / 2 >> 8 & 0xFF);
    var0.writeBytes(var2);
  }

  public static Object[] readWstr(byte[] var0, int var1) {
    int var2 = var0[var1] & 255 | (var0[var1 + 1] & 255) << 8;
    return new Object[]{new String(var0, var1 + 2, var2 * 2, StandardCharsets.UTF_16LE).replace("\u0000", ""), 2 + var2 * 2};
  }

  private static int findCount(byte[] var0, int var1) {
    for (int var2 = var1; var2 + 4 <= var0.length; var2++) {
      if (var0[var2] == 7 && var0[var2 + 1] == 0 && var0[var2 + 2] == 0 && var0[var2 + 3] == 0) {
        return var2;
      }
    }

    return -1;
  }

  public static String[] parseSlots(byte[] var0) {
    int var1 = 0;
    var1 += (var0[0] & 255 | (var0[1] & 255) << 8) * 2 + 2;
    var1 += (var0[var1] & 255 | (var0[var1 + 1] & 255) << 8) * 2 + 2;
    int var2 = findCount(var0, var1);
    if (var2 < 0) {
      return null;
    } else {
      int var3 = var2 + 4;
      String[] var4 = new String[7];

      for (int var5 = 0; var5 < 7; var5++) {
        var3 += 4;
        Object[] var6 = readWstr(var0, var3);
        var4[var5] = (String)var6[0];
        var3 += (Integer)var6[1] + 3;
      }

      return var4;
    }
  }

  public static int[] parseHashes(byte[] var0) {
    int var1 = 0;
    var1 += (var0[0] & 255 | (var0[1] & 255) << 8) * 2 + 2;
    var1 += (var0[var1] & 255 | (var0[var1 + 1] & 255) << 8) * 2 + 2;
    int var2 = findCount(var0, var1);
    if (var2 < 0) {
      return null;
    } else {
      int var3 = var2 + 4;
      int[] var4 = new int[7];

      for (int var5 = 0; var5 < 7; var5++) {
        var4[var5] = var0[var3] & 255 | (var0[var3 + 1] & 255) << 8 | (var0[var3 + 2] & 255) << 16 | (var0[var3 + 3] & 255) << 24;
        var3 += 4;
        Object[] var6 = readWstr(var0, var3);
        var3 += (Integer)var6[1] + 3;
      }

      return var4;
    }
  }

  public static int[] parseColors(byte[] var0) {
    int var1 = 0;
    var1 += (var0[0] & 255 | (var0[1] & 255) << 8) * 2 + 2;
    var1 += (var0[var1] & 255 | (var0[var1 + 1] & 255) << 8) * 2 + 2;
    int var2 = findCount(var0, var1);
    if (var2 < 0) {
      return null;
    } else {
      int var3 = var2 + 4;
      int[] var4 = new int[7];

      for (int var5 = 0; var5 < 7; var5++) {
        var3 += 4;
        Object[] var6 = readWstr(var0, var3);
        var3 += (Integer)var6[1];
        var4[var5] = (var0[var3] & 255) << 16 | (var0[var3 + 1] & 255) << 8 | var0[var3 + 2] & 255;
        var3 += 3;
      }

      return var4;
    }
  }

  public static byte[] build(byte[] var0, String var1, String var2, int[] var3, int[] var4) {
    int var5 = 0;
    int var6 = (var0[var5] & 255 | (var0[var5 + 1] & 255) << 8) * 2 + 2;
    var5 += var6;
    int var7 = (var0[var5] & 255 | (var0[var5 + 1] & 255) << 8) * 2 + 2;
    var5 += var7;
    int var8 = -1;

    for (int var9 = var5; var9 + 4 <= var0.length; var9++) {
      if (var0[var9] == 7 && var0[var9 + 1] == 0 && var0[var9 + 2] == 0 && var0[var9 + 3] == 0) {
        var8 = var9;
        break;
      }
    }

    if (var8 < 0) {
      log.warn("[0x3FC6] \u9aa8\u67b6\u4e2d\u672a\u627e\u5230\u90e8\u4ef6\u6570(count=7) \u2014\u2014 \u9000\u56de\u4ec5\u66ff\u6362\u8d26\u53f7/\u540d\u5b57");
      return null;
    } else {
      byte[] var21 = Arrays.copyOfRange(var0, var5, var8);
      int var10 = var8 + 4;
      String[] var11 = new String[7];
      int[] var12 = new int[7];
      int[] var13 = new int[7];

      for (int var14 = 0; var14 < 7; var14++) {
        var13[var14] = var0[var10] & 255 | (var0[var10 + 1] & 255) << 8 | (var0[var10 + 2] & 255) << 16 | (var0[var10 + 3] & 255) << 24;
        var10 += 4;
        Object[] var15 = readWstr(var0, var10);
        var11[var14] = (String)var15[0];
        var10 += (Integer)var15[1];
        var12[var14] = (var0[var10] & 255) << 16 | (var0[var10 + 1] & 255) << 8 | var0[var10 + 2] & 255;
        var10 += 3;
      }

      byte[] var24 = Arrays.copyOfRange(var0, var10, var0.length);
      ByteArrayOutputStream var25 = new ByteArrayOutputStream(var0.length);
      putWstr(var25, var1);
      putWstr(var25, var2);
      var25.writeBytes(var21);
      var25.write(7);
      var25.write(0);
      var25.write(0);
      var25.write(0);

      for (int var16 = 0; var16 < 7; var16++) {
        int var17 = var4 != null && var16 < var4.length && var4[var16] != 0 ? var4[var16] : 288379746 + var16;
        int var18 = var3 != null && var16 < var3.length ? var3[var16] : var12[var16];
        var25.write(var17 & 0xFF);
        var25.write(var17 >>> 8 & 0xFF);
        var25.write(var17 >>> 16 & 0xFF);
        var25.write(var17 >>> 24 & 0xFF);
        putWstr(var25, var11[var16]);
        var25.write(var18 >>> 16 & 0xFF);
        var25.write(var18 >>> 8 & 0xFF);
        var25.write(var18 & 0xFF);
      }

      var25.writeBytes(var24);
      return var25.toByteArray();
    }
  }
}
