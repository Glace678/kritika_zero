package org.jfzr.feature;

import java.io.ByteArrayOutputStream;
import java.nio.charset.StandardCharsets;
import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import org.jfzr.game.GameContext;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

public final class VipLoginPatch {
  private static final Logger log = LoggerFactory.getLogger(VipLoginPatch.class);
  private static final int TAG = 378705198;
  private static final String[] STEPS = new String[]{"BRONZE", "SILVER", "GOLD", "DIAMOND", "MASTER", "BARON"};

  private VipLoginPatch() {
  }

  public static String stepName(int var0) {
    if (var0 >= 5) {
      return "MASTER";
    } else {
      return var0 >= 2 ? "SILVER" : "BRONZE";
    }
  }

  public static byte[] apply(GameContext var0, String var1, byte[] var2) {
    if (var2 != null && var1 != null && !var1.isEmpty()) {
      try {
        long var3 = var0.accounts().findOrCreate(var1, "").id();
        FeatureDb var5 = new FeatureDb(var0.database());
        DailyGrants.accountLevel(new FeatureService(var5), var5, var3);
        FeatureDb.Vip var6 = var5.vip(var3);
        String[] var7 = var5.vipRuleFor(var6.point());
        String var8 = var7[1];
        log.info("[vip] \u79ef\u5206 {} \u2192 \u7b49\u7ea7 {}\uff08{}\u00b7{}\uff09", new Object[]{var6.point(), var7[0], var8, var7[2]});
        String var9 = LocalDateTime.now().format(DateTimeFormatter.ofPattern("yyyy-MM-dd'T'HH:mm:ss"));
        int var10 = Math.max(0, Math.min(5, FeatureConfig.stepFor(var6.point()) - 1));
        byte[] var11 = patch(var2, var6.point(), 0L, var8, var9, boostExpire(), var10);
        if (var11 == null) {
          return var2;
        } else {
          log.info(
            "[vip] \u2605\u767b\u5f55\u5e27 VipInfo \u5df2\u6309\u5e93\u6539\u5199\uff1a\u79ef\u5206={} \u6bb5\u4f4d={}\uff08{}B\u2192{}B\uff09",
            new Object[]{var6.point(), var8, var2.length, var11.length}
          );
          return var11;
        }
      } catch (RuntimeException var12) {
        log.warn("[vip] VipInfo \u6539\u5199\u5931\u8d25\uff0c\u56de\u9000\u539f\u5e27: {}", var12.getMessage());
        return var2;
      }
    } else {
      return var2;
    }
  }

  public static String boostExpire() {
    return "2026-11-01T00:00:00";
  }

  public static byte[] patch(byte[] var0, long var1, long var3, String var5, String var6) {
    return patch(var0, var1, var3, var5, var6, null);
  }

  public static byte[] patch(byte[] var0, long var1, long var3, String var5, String var6, String var7) {
    return patch(var0, var1, var3, var5, var6, var7, -1);
  }

  public static byte[] patch(byte[] var0, long var1, long var3, String var5, String var6, String var7, int var8) {
    int var9 = indexOfTag(var0);
    if (var9 < 0) {
      return null;
    } else {
      int var10 = var9 + 4;
      if (var10 + 8 > var0.length) {
        return null;
      } else {
        var10 += 8;
        int var11 = skipWstr(var0, var10);
        if (var11 < 0) {
          return null;
        } else {
          int var12 = skipWstr(var0, var11);
          if (var12 < 0) {
            return null;
          } else {
            int var13 = skipWstr(var0, var12);
            if (var13 < 0) {
              return null;
            } else {
              String var14 = wstr(var0, var10);
              String var15 = wstr(var0, var11);
              if (var14 != null && var15 != null) {
                ByteArrayOutputStream var16 = new ByteArrayOutputStream(var0.length + 8);
                var16.write(var0, 0, var9);
                writeU32(var16, 378705198L);
                writeU32(var16, var1);
                writeU32(var16, var3);
                writeWstr(var16, var7 != null ? var7 : var14);
                writeWstr(var16, var6 != null ? var6 : var15);
                writeWstr(var16, var5 == null ? wstr(var0, var12) : var5);
                if (FeatureConfig.VIP_TAIL_PROBE && var13 + 8 <= var0.length) {
                  for (int var17 = 0; var17 < 8; var17++) {
                    var16.write(0);
                  }

                  var16.write(var0, var13 + 8, var0.length - var13 - 8);
                  log.info(
                    "[vip] \u5230\u671f\u65e5\u63a2\u9488\uff1aVipStep \u540e 8 \u5b57\u8282\u7f6e\u96f6\uff08\u539f\u503c {}\uff09",
                    String.format(
                      "%02x%02x%02x%02x%02x%02x%02x%02x",
                      var0[var13],
                      var0[var13 + 1],
                      var0[var13 + 2],
                      var0[var13 + 3],
                      var0[var13 + 4],
                      var0[var13 + 5],
                      var0[var13 + 6],
                      var0[var13 + 7]
                    )
                  );
                } else {
                  var16.write(var0, var13, var0.length - var13);
                }

                return var16.toByteArray();
              } else {
                return null;
              }
            }
          }
        }
      }
    }
  }

  private static int indexOfTag(byte[] var0) {
    for (int var1 = 0; var1 + 4 <= var0.length; var1++) {
      int var2 = var0[var1] & 255 | (var0[var1 + 1] & 255) << 8 | (var0[var1 + 2] & 255) << 16 | (var0[var1 + 3] & 255) << 24;
      if (var2 == 378705198) {
        return var1;
      }
    }

    return -1;
  }

  private static int skipWstr(byte[] var0, int var1) {
    if (var1 + 2 > var0.length) {
      return -1;
    } else {
      int var2 = var0[var1] & 255 | (var0[var1 + 1] & 255) << 8;
      int var3 = var1 + 2 + var2 * 2;
      return var3 <= var0.length ? var3 : -1;
    }
  }

  private static String wstr(byte[] var0, int var1) {
    if (var1 + 2 > var0.length) {
      return null;
    } else {
      int var2 = var0[var1] & 255 | (var0[var1 + 1] & 255) << 8;
      return var1 + 2 + var2 * 2 > var0.length ? null : new String(var0, var1 + 2, var2 * 2, StandardCharsets.UTF_16LE).replace("\u0000", "");
    }
  }

  private static void writeWstr(ByteArrayOutputStream var0, String var1) {
    String var2 = var1 == null ? "" : var1;
    writeU16(var0, var2.length() + 1);

    for (int var3 = 0; var3 < var2.length(); var3++) {
      writeU16(var0, var2.charAt(var3));
    }

    writeU16(var0, 0);
  }

  private static void writeU16(ByteArrayOutputStream var0, int var1) {
    var0.write(var1 & 0xFF);
    var0.write(var1 >>> 8 & 0xFF);
  }

  private static void writeU32(ByteArrayOutputStream var0, long var1) {
    var0.write((int)(var1 & 255L));
    var0.write((int)(var1 >>> 8 & 255L));
    var0.write((int)(var1 >>> 16 & 255L));
    var0.write((int)(var1 >>> 24 & 255L));
  }
}
