package org.jfzr.protocol;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

public final class RoleListBuilder {
  private static final int APPLE_ITEM_TAG = 24720;
  private static final int STATUS_TAG = 64627;
  private static final int ASSOC_ARRAY_TAG = 52878;
  private static final Logger log = LoggerFactory.getLogger(RoleListBuilder.class);
  private static final byte[] THIEF_PARTS = new byte[]{
    98,
    83,
    48,
    17,
    5,
    0,
    72,
    0,
    69,
    0,
    65,
    0,
    68,
    0,
    0,
    0,
    0,
    3,
    -1,
    99,
    83,
    48,
    17,
    6,
    0,
    85,
    0,
    80,
    0,
    80,
    0,
    69,
    0,
    82,
    0,
    0,
    0,
    0,
    4,
    0,
    100,
    83,
    48,
    17,
    6,
    0,
    76,
    0,
    79,
    0,
    87,
    0,
    69,
    0,
    82,
    0,
    0,
    0,
    0,
    9,
    0,
    101,
    83,
    48,
    17,
    5,
    0,
    72,
    0,
    65,
    0,
    78,
    0,
    68,
    0,
    0,
    0,
    0,
    9,
    7,
    102,
    83,
    48,
    17,
    5,
    0,
    70,
    0,
    79,
    0,
    79,
    0,
    84,
    0,
    0,
    0,
    0,
    4,
    9,
    103,
    83,
    48,
    17,
    5,
    0,
    70,
    0,
    65,
    0,
    67,
    0,
    69,
    0,
    0,
    0,
    0,
    -1,
    -1,
    104,
    83,
    48,
    17,
    4,
    0,
    69,
    0,
    89,
    0,
    69,
    0,
    0,
    0,
    0,
    8,
    -1
  };
  public static final long DELETE_GRACE_US = 259200000000L;
  public static final long CLIENT_NOW_TICKS = 19778166415000000L;
  public static final long DELETED_SENTINEL_TICKS = 18618595200000000L;

  private RoleListBuilder() {
  }

  public static byte[] wstr(String var0) {
    byte[] var1 = (var0 + "\u0000").getBytes(StandardCharsets.UTF_16LE);
    byte[] var2 = new byte[2 + var1.length];
    var2[0] = (byte)(var1.length / 2 & 0xFF);
    var2[1] = (byte)(var1.length / 2 >> 8 & 0xFF);
    System.arraycopy(var1, 0, var2, 2, var1.length);
    return var2;
  }

  public static Object[] readWstr(byte[] var0, int var1) {
    if (var1 + 2 > var0.length) {
      return new Object[]{"", 0};
    } else {
      int var2 = var0[var1] & 255 | (var0[var1 + 1] & 255) << 8;
      int var3 = var1 + 2 + var2 * 2;
      return var2 > 0 && var3 <= var0.length
        ? new Object[]{new String(var0, var1 + 2, var2 * 2, StandardCharsets.UTF_16LE).replace("\u0000", ""), 2 + var2 * 2}
        : new Object[]{"", 0};
    }
  }

  public static int wstrLen(byte[] var0, int var1) {
    if (var1 + 2 > var0.length) {
      return 0;
    } else {
      int var2 = var0[var1] & 255 | (var0[var1 + 1] & 255) << 8;
      int var3 = 2 + var2 * 2;
      return var1 + var3 <= var0.length && var2 > 0 ? var3 : 0;
    }
  }

  public static byte[] replaceEqualLengthWString(byte[] var0, String var1, String var2) {
    if (var0 != null && var1 != null && var2 != null && !var1.equals(var2)) {
      byte[] var3 = wstr(var1);
      String var4 = equalize(var2, var1.length());
      byte[] var5 = wstr(var4);
      if (var3.length != var5.length) {
        log.warn(
          "[RoleList] \u7b49\u957f\u66ff\u6362\u957f\u5ea6\u4e0d\u5339\u914d\uff1a{}({}) -> {}({})\uff0c\u8df3\u8fc7",
          new Object[]{var1, var1.length(), var2, var2.length()}
        );
        return var0;
      } else {
        int var6 = 0;

        for (int var7 = 0; var7 + var3.length <= var0.length; var7++) {
          boolean var8 = true;

          for (int var9 = 0; var9 < var3.length; var9++) {
            if (var0[var7 + var9] != var3[var9]) {
              var8 = false;
              break;
            }
          }

          if (var8) {
            System.arraycopy(var5, 0, var0, var7, var5.length);
            var6++;
            var7 += var5.length - 1;
          }
        }

        if (var6 > 0) {
          log.info(
            "[RoleList]   \u7b49\u957f\u66ff\u6362 {} -> {}\uff08{} \u5904\uff0c\u603b\u957f\u4e0d\u53d8={}B\uff09",
            new Object[]{var1, var4.replace("\u0000", "\\0"), var6, var0.length}
          );
        }

        return var0;
      }
    } else {
      return var0;
    }
  }

  private static String equalize(String var0, int var1) {
    if (var0 == null) {
      var0 = "";
    }

    if (var0.length() >= var1) {
      return var0.substring(0, var1 - 1) + "\u0000";
    } else {
      StringBuilder var2 = new StringBuilder(var1);
      var2.append(var0);

      for (int var3 = var0.length(); var3 < var1; var3++) {
        var2.append('\u0000');
      }

      return var2.toString();
    }
  }

  public static byte[] build3B88(byte[] var0, RoleListBuilder.Ident var1) {
    ArrayList var2 = new ArrayList();
    int var3 = 0;
    int var4 = wstrLen(var0, var3);
    var2.add(wstr(var1.account()));
    var3 += var4;
    var2.add(slice(var0, var3, var3 + 4));
    var3 += 4;
    int var5 = wstrLen(var0, var3);
    var2.add(wstr(var1.name()));
    var3 += var5;
    int var6 = var1.frameUid() != 0 ? var1.frameUid() : readU32(var0, var3);
    byte[] var7 = new byte[8];
    var7[0] = (byte)(var6 & 0xFF);
    var7[1] = (byte)(var6 >>> 8 & 0xFF);
    var7[2] = (byte)(var6 >>> 16 & 0xFF);
    var7[3] = (byte)(var6 >>> 24 & 0xFF);
    if (var1.deleteRemainingSec() > 0L) {
      long var8 = var1.deleteRemainingSec();
      var7[4] = (byte)((int)(var8 & 255L));
      var7[5] = (byte)((int)(var8 >>> 8 & 255L));
      var7[6] = (byte)((int)(var8 >>> 16 & 255L));
      var7[7] = (byte)((int)(var8 >>> 24 & 255L));
    } else {
      System.arraycopy(var0, var3 + 4, var7, 4, 4);
    }

    var2.add(var7);
    var3 += 8;
    int var18 = wstrLen(var0, var3);
    Object[] var9 = readWstr(var0, var3);
    String var10 = var1.deleteRemainingSec() > 0L ? "DELETING" : (String)var9[0];
    var2.add(wstr(var10));
    var3 += var18;
    int var11 = wstrLen(var0, var3);
    var2.add(wstr(var1.classCode()));
    var3 += var11;
    var2.add(slice(var0, var3, var0.length));
    return join(var2);
  }

  public static byte[] rebuildJoinVillage(byte[] var0, String var1, String var2, int var3) {
    if (var0 != null && var0.length >= 4) {
      Object[] var4 = readWstr(var0, 2);
      int var5 = 2 + (Integer)var4[1];
      Object[] var6 = readWstr(var0, var5);
      int var7 = var5 + (Integer)var6[1];
      ByteArrayOutputStream var8 = new ByteArrayOutputStream(var0.length + 16);
      var8.write(var3 & 0xFF);
      var8.write(var3 >>> 8 & 0xFF);
      var8.writeBytes(wstr(var1 != null && !var1.isBlank() ? var1 : (String)var4[0]));
      var8.writeBytes(wstr(var2 != null && !var2.isBlank() ? var2 : (String)var6[0]));
      var8.write(var0, var7, var0.length - var7);
      return var8.toByteArray();
    } else {
      return var0;
    }
  }

  public static byte[] rebuildJoinVillage(byte[] var0, String var1, String var2) {
    return var0 != null && var0.length >= 4 ? rebuildJoinVillage(var0, var1, var2, var0[0] & 255 | (var0[1] & 255) << 8) : var0;
  }

  public static byte[] replaceAllWStrings(byte[] var0, String var1, String var2) {
    if (var0 != null && var1 != null && var2 != null && !var1.equals(var2)) {
      byte[] var3 = wstr(var1);
      byte[] var4 = wstr(var2);
      ByteArrayOutputStream var5 = new ByteArrayOutputStream(var0.length);
      int var6 = 0;

      while (var6 < var0.length) {
        boolean var7 = var6 + var3.length <= var0.length;
        if (var7) {
          for (int var8 = 0; var8 < var3.length; var8++) {
            if (var0[var6 + var8] != var3[var8]) {
              var7 = false;
              break;
            }
          }
        }

        if (var7) {
          var5.writeBytes(var4);
          var6 += var3.length;
        } else {
          var5.write(var0[var6]);
          var6++;
        }
      }

      return var5.toByteArray();
    } else {
      return var0;
    }
  }

  public static byte[] retargetEquipPayload(byte[] var0, int var1, float var2) {
    if (var0 == null) {
      return null;
    } else if (var0.length < var1 + 260) {
      return null;
    } else {
      float var3 = readFloatLE(var0, var1 + 48);
      float var4 = readFloatLE(var0, var1 + 250);
      if (var3 == 50.0F && var4 == 50.0F) {
        int var5 = readU16LE(var0, var1 + 255);
        writeFloatLE(var0, var1 + 48, var2);
        writeFloatLE(var0, var1 + 250, var2);
        int var6 = readU16LE(var0, var1 + 255);
        if (var5 != var6) {
          log.error("[0x4BE3] \u5199\u5165\u7834\u574f\u4e86\u5b57\u7b26\u4e32\u957f\u5ea6\u524d\u7f00\uff08{} -> {}\uff09\uff0c\u56de\u6eda", var5, var6);
          writeFloatLE(var0, var1 + 48, 50.0F);
          writeFloatLE(var0, var1 + 250, 50.0F);
          return null;
        } else {
          log.info(
            "[0x4BE3] \u8010\u4e45\u6539\u5199\u4e3a {}\uff1a+0x30 \u4e0e +0xfa \u5404\u4e00\u5904\uff08NONE \u957f\u5ea6\u524d\u7f00 {} \u4fdd\u6301\u4e0d\u53d8\uff09",
            var2,
            var6
          );
          return var0;
        }
      } else {
        log.error("[0x4BE3] \u8010\u4e45\u69fd\u975e\u9884\u671f\u503c\uff08+0x30={} +0xfa={}\uff09\uff0c\u62d2\u7edd\u6539\u5199", var3, var4);
        return null;
      }
    }
  }

  private static float readFloatLE(byte[] var0, int var1) {
    int var2 = var0[var1] & 255 | (var0[var1 + 1] & 255) << 8 | (var0[var1 + 2] & 255) << 16 | (var0[var1 + 3] & 255) << 24;
    return Float.intBitsToFloat(var2);
  }

  private static int readU16LE(byte[] var0, int var1) {
    return var0[var1] & 0xFF | (var0[var1 + 1] & 0xFF) << 8;
  }

  private static void writeFloatLE(byte[] var0, int var1, float var2) {
    int var3 = Float.floatToRawIntBits(var2);
    var0[var1] = (byte)(var3 & 0xFF);
    var0[var1 + 1] = (byte)(var3 >>> 8 & 0xFF);
    var0[var1 + 2] = (byte)(var3 >>> 16 & 0xFF);
    var0[var1 + 3] = (byte)(var3 >>> 24 & 0xFF);
  }

  public static byte[] patchSetEquipment(byte[] var0, String var1, int var2) {
    return patchSetEquipment(var0, var1, var2, false);
  }

  public static byte[] patchSetEquipment(byte[] var0, String var1, int var2, boolean var3) {
    return patchSetEquipment(var0, var1, var2, var3, null);
  }

  public static byte[] patchSetEquipment(byte[] var0, String var1, int var2, boolean var3, int[] var4) {
    if (var0 != null && var0.length >= 8) {
      int var5 = var0[0] & 255 | (var0[1] & 255) << 8;
      if (var5 <= 0) {
        return null;
      } else {
        int var6 = 2 + var5 * 2;
        if (var6 + 4 > var0.length) {
          return null;
        } else {
          int var8 = var6 + 4;
          if (var8 + 2 > var0.length) {
            return null;
          } else {
            int var9 = var0[var8] & 255 | (var0[var8 + 1] & 255) << 8;
            if (var9 <= 0) {
              return null;
            } else {
              int var10 = var8 + 2 + var9 * 2;
              if (var10 > var0.length) {
                return null;
              } else {
                String var11 = var1 != null && !var1.isBlank() ? var1 : new String(var0, 2, var5 * 2, StandardCharsets.UTF_16LE).replace("\u0000", "");
                ByteArrayOutputStream var12 = new ByteArrayOutputStream(var0.length + 8);
                var12.writeBytes(wstr(var11));
                writeU32LE(var12, var2);
                var12.write(var0, var8, var0.length - var8);
                byte[] var13 = var12.toByteArray();
                if (var3 && var4 != null && var4.length >= 3) {
                  int var14 = var13[0] & 255 | (var13[1] & 255) << 8;
                  int var15 = 2 + var14 * 2 + 4;
                  int var16 = var13[var15] & 255 | (var13[var15 + 1] & 255) << 8;
                  int var17 = var15 + 2 + var16 * 2;
                  int var18 = var17 + 20;
                  if (var18 + 10 <= var13.length) {
                    writeU16LE(var13, var18 + 2, var4[0]);
                    writeU16LE(var13, var18 + 4, var4[1]);
                    log.info("[0x4BE3] weapon uid \u2192 0x{} (\u6309\u89d2\u8272\u54cd\u5e94\u5f0f)", String.format("%04X%04X%04X", var4[2], var4[1], var4[0]));
                  }
                }

                int var21 = var13[0] & 255 | (var13[1] & 255) << 8;
                int var22 = 2 + var21 * 2 + 4;
                int var23 = var13[var22] & 255 | (var13[var22 + 1] & 255) << 8;
                int var24 = var22 + 2 + var23 * 2;
                int var25 = var13[var24] & 255 | (var13[var24 + 1] & 255) << 8;
                int var19 = var0[var10] & 255 | (var0[var10 + 1] & 255) << 8;
                if (var25 != var19) {
                  log.error("[0x4BE3] \u81ea\u6821\u9a8c\u5931\u8d25\uff1apayload \u9996 u16 {} != {}\uff0c\u62d2\u7edd\u4e0b\u53d1", var25, var19);
                  return null;
                } else {
                  log.info(
                    "[0x4BE3] \u8eab\u4efd\u6539\u5199\u5b8c\u6210 name='{}' serial={} \u957f\u5ea6 {}B\u2192{}B payload@0x{}",
                    new Object[]{var11, var2, var0.length, var13.length, Integer.toHexString(var24)}
                  );
                  if (var3) {
                    byte[] var20 = retargetEquipPayload(var13, var24, 100.0F);
                    if (var20 == null) {
                      log.error("[0x4BE3] \u8010\u4e45\u6539\u5199\u5931\u8d25\uff0c\u56de\u9000\u539f\u5e27");
                      return var13;
                    } else {
                      return var20;
                    }
                  } else {
                    return var13;
                  }
                }
              }
            }
          }
        }
      }
    } else {
      return null;
    }
  }

  public static byte[] patchCreatePlayer(byte[] var0, int var1, String var2, String var3) {
    if (var0 != null && var0.length >= 12) {
      byte[] var4 = (byte[])var0.clone();
      var4[4] = (byte)(var1 & 0xFF);
      var4[5] = (byte)(var1 >>> 8 & 0xFF);
      var4[6] = (byte)(var1 >>> 16 & 0xFF);
      var4[7] = (byte)(var1 >>> 24 & 0xFF);
      Object[] var5 = readWstr(var4, 8);
      int var6 = 8 + (Integer)var5[1];
      Object[] var7 = readWstr(var4, var6);
      boolean var8 = ((String)var5[0]).length() == (var2 == null ? 0 : var2.length()) && ((String)var7[0]).length() == (var3 == null ? 0 : var3.length());
      if (var8) {
        writeWstrInPlace(var4, 8, var2 == null ? (String)var5[0] : var2);
        writeWstrInPlace(var4, var6, var3 == null ? (String)var7[0] : var3);
        return var4;
      } else {
        int var9 = var6 + (Integer)var7[1];
        ByteArrayOutputStream var10 = new ByteArrayOutputStream(var4.length + 16);
        var10.write(var4, 0, 8);
        var10.writeBytes(wstr(var2 == null ? (String)var5[0] : var2));
        var10.writeBytes(wstr(var3 == null ? (String)var7[0] : var3));
        var10.write(var4, var9, var4.length - var9);
        return var10.toByteArray();
      }
    } else {
      return var0;
    }
  }

  public static byte[] patchCreatePlayerForClass(byte[] var0, int var1, String var2, String var3, int var4, byte[] var5) {
    if (var0 != null && var0.length >= 330 && var2 != null) {
      Object[] var6 = readWstr(var0, 8);
      if (var6 == null) {
        return var0;
      } else {
        String var7 = (String)var6[0];
        byte[] var8 = patchCreatePlayer(var0, var1, var2, var3);
        if (var8 != null && var8.length >= 330) {
          int var9 = var4 <= 0 ? frameUidForClass(var2) : var4;
          if (var9 <= 0) {
            var9 = 2034;
          }

          byte[] var10 = "SIDECHARACTER3".getBytes(StandardCharsets.UTF_16LE);
          int var11 = createPlayerPosOffset(var8);
          if (var11 >= 0 && var11 < var8.length) {
            int var12 = indexOf(var8, var10, var11);
            if (var12 > 0 && var12 - 10 >= 0) {
              int var13 = readU32(var8, var12 - 10);
              Object[] var14 = readWstr(var8, var12 - 2);
              String var15 = (String)var14[0];
              if (var13 != var9) {
                var8[var12 - 10] = (byte)(var9 & 0xFF);
                var8[var12 - 9] = (byte)(var9 >>> 8 & 0xFF);
                var8[var12 - 8] = (byte)(var9 >>> 16 & 0xFF);
                var8[var12 - 7] = (byte)(var9 >>> 24 & 0xFF);
                log.info("[RoleList]   0x1DD9 frameUid @{} \u6539\u5199 {} \u2192 {}", new Object[]{var12 - 10, var13, var9});
              }

              if (!var2.equals(var15)) {
                var8 = replaceAllWStrings(var8, var15, var2);
              }
            }
          }

          if (!var2.equals(var7)) {
            var8 = replaceAllWStrings(var8, var7, var2);
          }

          byte[] var16 = null;
          if ("THIEF".equals(var2)) {
            var16 = THIEF_PARTS;
          }

          if (var16 != null) {
            byte[] var17 = new byte[]{98, 83, 48, 17, 5, 0, 72, 0, 69, 0, 65, 0, 68};
            int var18 = indexOf(var8, var17, 8);
            if (var18 >= 0 && var18 + var16.length <= var8.length) {
              System.arraycopy(var16, 0, var8, var18, var16.length);
              log.info(
                "[RoleList]   0x1DD9 \u90e8\u4ef6\u5757 @{} \u5df2\u66ff\u6362\u4e3a {} ({}B) \u603b\u957f={}",
                new Object[]{var18, var2, var16.length, var8.length}
              );
            } else {
              log.warn("[RoleList]   0x1DD9 \u90e8\u4ef6\u5757HEAD\u672a\u627e\u5230@>=8\uff0c\u8df3\u8fc7\u90e8\u4ef6\u66ff\u6362 (at={})", var18);
            }
          }

          return var8;
        } else {
          return var8;
        }
      }
    } else {
      return var0;
    }
  }

  private static int frameUidForClass(String var0) {
    if (var0 == null) {
      return 0;
    } else if ("SIDECHARACTER1".equals(var0)) {
      return 2031;
    } else if ("THIEF".equals(var0)) {
      return 2033;
    } else if ("SIDECHARACTER3".equals(var0)) {
      return 2034;
    } else {
      return "SIDECHARACTER5".equals(var0) ? 371 : 0;
    }
  }

  private static byte[] wstrU32(int var0) {
    return new byte[]{(byte)(var0 & 0xFF), (byte)(var0 >>> 8 & 0xFF), (byte)(var0 >>> 16 & 0xFF), (byte)(var0 >>> 24 & 0xFF)};
  }

  public static byte[] replaceWStringPrefix(byte[] var0, String var1, String var2) {
    if (var0 != null && var1 != null && var2 != null) {
      byte[] var3 = var1.getBytes(StandardCharsets.UTF_16LE);
      ByteArrayOutputStream var4 = new ByteArrayOutputStream(var0.length + 64);
      int var5 = 0;
      int var6 = 0;

      while (var5 < var0.length) {
        boolean var7 = false;
        if (var5 + 2 <= var0.length) {
          int var8 = var0[var5] & 255 | (var0[var5 + 1] & 255) << 8;
          int var9 = var5 + 2 + var8 * 2;
          if (var8 >= var1.length() && var9 <= var0.length) {
            boolean var10 = true;

            for (int var11 = 0; var11 < var3.length; var11++) {
              if (var0[var5 + 2 + var11] != var3[var11]) {
                var10 = false;
                break;
              }
            }

            if (var10) {
              String var13 = new String(var0, var5 + 2, var8 * 2, StandardCharsets.UTF_16LE).replace("\u0000", "");
              String var12 = var13.substring(var1.length());
              var4.writeBytes(wstr(var2 + var12));
              var5 = var9;
              var6++;
              var7 = true;
            }
          }
        }

        if (!var7) {
          var4.write(var0[var5]);
          var5++;
        }
      }

      if (var6 > 0) {
        log.info("[RoleList]   0x1DD9 \u524d\u7f00\u66ff\u6362 {}* -> {}*\uff08{} \u5904\uff09", new Object[]{var1, var2, var6});
      }

      return var4.toByteArray();
    } else {
      return var0;
    }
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

  public static byte[] patchCreatePlayerPosition(byte[] var0, float var1, float var2, float var3) {
    int var4 = createPlayerPosOffset(var0);
    if (var4 >= 0 && var4 + 12 <= var0.length) {
      ByteBuffer var5 = ByteBuffer.wrap(var0).order(ByteOrder.LITTLE_ENDIAN);
      var5.putFloat(var4, var1);
      var5.putFloat(var4 + 4, var2);
      var5.putFloat(var4 + 8, var3);
      return var0;
    } else {
      if (var0 != null) {
        java.util.logging.Logger.getLogger("jfzr")
          .warning(
            "[role] 0x1DD9 \u5750\u6807\u504f\u79fb\u4e0d\u53ef\u89e3\u6790\uff08len="
              + (var0 == null ? 0 : var0.length)
              + "\uff09\u21d2 \u8df3\u8fc7\u5750\u6807\u6539\u5199"
          );
      }

      return var0;
    }
  }

  public static int createPlayerPosOffset(byte[] var0) {
    if (var0 != null && var0.length >= 12) {
      Object[] var1 = readWstr(var0, 8);
      if (var1 == null) {
        return -1;
      } else {
        int var2 = 8 + (Integer)var1[1];
        Object[] var3 = readWstr(var0, var2);
        if (var3 == null) {
          return -1;
        } else {
          int var4 = var2 + (Integer)var3[1];
          return var4 + 2;
        }
      }
    } else {
      return -1;
    }
  }

  private static void writeWstrInPlace(byte[] var0, int var1, String var2) {
    int var3 = var0[var1] & 255 | (var0[var1 + 1] & 255) << 8;

    for (int var4 = 0; var4 < var2.length() && var4 < var3; var4++) {
      var0[var1 + 2 + var4 * 2] = (byte)(var2.charAt(var4) & 255);
      var0[var1 + 3 + var4 * 2] = (byte)(var2.charAt(var4) >> '\b' & 0xFF);
    }
  }

  public static byte[] buildSyncProgress(String var0, int var1) {
    byte[] var2 = wstr(var0 == null ? "" : var0);
    byte[] var3 = new byte[var2.length + 4];
    System.arraycopy(var2, 0, var3, 0, var2.length);
    int var4 = var2.length;
    var3[var4] = (byte)(var1 & 0xFF);
    var3[var4 + 1] = (byte)(var1 >>> 8 & 0xFF);
    var3[var4 + 2] = (byte)(var1 >>> 16 & 0xFF);
    var3[var4 + 3] = (byte)(var1 >>> 24 & 0xFF);
    return var3;
  }

  public static byte[] normalizeDeletedDateTime(byte[] var0, long var1) {
    if (var0 == null) {
      return var0;
    } else {
      byte[] var3 = new byte[]{24, -92};
      byte[] var4 = new byte[]{-25, -29};
      int var5 = -1;
      long var6 = 0L;

      for (int var8 = 0; var8 + 12 <= var0.length; var8++) {
        if (var0[var8] == var4[0] && var0[var8 + 1] == var4[1]) {
          int var9 = var8 + 4;

          for (int var10 = 0; var10 < 8; var10++) {
            var6 |= (long)(var0[var9 + var10] & 255) << var10 * 8;
          }
        }

        if (var0[var8] == var3[0] && var0[var8 + 1] == var3[1]) {
          var5 = var8;
        }
      }

      if (var5 >= 0 && var6 > 0L) {
        long var12 = var1 > 0L ? var6 + 259200000000L : 18618595200000000L;
        int var13 = var5 + 4;

        for (int var11 = 0; var11 < 8; var11++) {
          var0[var13 + var11] = (byte)((int)(var12 >>> var11 * 8 & 255L));
        }

        return var0;
      } else {
        return var0;
      }
    }
  }

  public static byte[] markDeletedOracle(byte[] var0, long var1) {
    if (var0 == null) {
      return var0;
    } else {
      byte[] var3 = new byte[]{24, -92};
      int var4 = -1;

      for (int var5 = 0; var5 + 12 <= var0.length; var5++) {
        if (var0[var5] == var3[0] && var0[var5 + 1] == var3[1]) {
          var4 = var5;
        }
      }

      if (var4 >= 0) {
        long var9 = 19778166415000000L + var1 * 1000000L;
        int var7 = var4 + 4;

        for (int var8 = 0; var8 < 8; var8++) {
          var0[var7 + var8] = (byte)((int)(var9 >>> var8 * 8 & 255L));
        }
      }

      if (var0.length > 0) {
        var0[var0.length - 1] = 1;
      }

      return var0;
    }
  }

  public static byte[] rebuildAccountName(byte[] var0, String var1, String var2) {
    int var3 = wstrLen(var0, 0);
    int var4 = wstrLen(var0, var3);
    ArrayList var5 = new ArrayList();
    var5.add(wstr(var1));
    var5.add(wstr(var2));
    var5.add(slice(var0, var3 + var4, var0.length));
    return join(var5);
  }

  public static byte[] setLevelInDetail(byte[] var0, String var1, String var2, int var3) {
    byte[] var4 = rebuildAccountName(var0, var1, var2);
    Object[] var5 = readWstr(var4, 0);
    int var6 = (Integer)var5[1];
    Object[] var7 = readWstr(var4, var6);
    int var8 = var6 + (Integer)var7[1];
    int var9 = var8 + 4 + 4;
    if (var9 > var4.length) {
      return var4;
    } else {
      var4[var9 - 4] = (byte)(var3 & 0xFF);
      var4[var9 - 3] = (byte)(var3 >>> 8 & 0xFF);
      var4[var9 - 2] = (byte)(var3 >>> 16 & 0xFF);
      var4[var9 - 1] = (byte)(var3 >>> 24 & 0xFF);
      return normalizeVillage(var4, var3);
    }
  }

  public static byte[] setGoldInDetail(byte[] var0, long var1) {
    Object[] var3 = readWstr(var0, 0);
    int var4 = (Integer)var3[1];
    Object[] var5 = readWstr(var0, var4);
    int var6 = var4 + (Integer)var5[1];
    int var7 = var6 + 12;
    if (var7 + 4 > var0.length) {
      return var0;
    } else {
      var0[var7] = (byte)((int)(var1 & 255L));
      var0[var7 + 1] = (byte)((int)(var1 >>> 8 & 255L));
      var0[var7 + 2] = (byte)((int)(var1 >>> 16 & 255L));
      var0[var7 + 3] = (byte)((int)(var1 >>> 24 & 255L));
      return var0;
    }
  }

  private static byte[] normalizeVillage(byte[] var0, int var1) {
    String var2 = var1 >= 15 ? "Ep02Village01" : "Ep01Village01";
    byte[] var3 = wstr(var2);
    byte[] var4 = wstr("Ep02Village01");
    byte[] var5 = wstr("Ep01Village01");

    for (int var6 = 0; var6 + var3.length <= var0.length; var6++) {
      boolean var7 = true;
      boolean var8 = true;

      for (int var9 = 0; var9 < var4.length; var9++) {
        if (var0[var6 + var9] != var4[var9]) {
          var7 = false;
          break;
        }
      }

      if (var7) {
        System.arraycopy(var3, 0, var0, var6, var3.length);
      } else {
        for (int var10 = 0; var10 < var5.length; var10++) {
          if (var0[var6 + var10] != var5[var10]) {
            var8 = false;
            break;
          }
        }

        if (var8) {
          System.arraycopy(var3, 0, var0, var6, var3.length);
        }
      }
    }

    return var0;
  }

  public static int setEquipmentPayloadOffset(byte[] var0) {
    if (var0 != null && var0.length >= 12) {
      int var1 = var0[0] & 255 | (var0[1] & 255) << 8;
      if (var1 <= 0) {
        return -1;
      } else {
        int var2 = 2 + var1 * 2;
        if (var2 + 4 > var0.length) {
          return -1;
        } else {
          int var3 = var2 + 4;
          if (var3 + 2 > var0.length) {
            return -1;
          } else {
            int var4 = var0[var3] & 255 | (var0[var3 + 1] & 255) << 8;
            if (var4 <= 0) {
              return -1;
            } else {
              int var5 = var3 + 2 + var4 * 2;
              return var5 <= var0.length ? var5 : -1;
            }
          }
        }
      }
    } else {
      return -1;
    }
  }

  public static byte[] clearEquipSlotAsEmptyWString(byte[] var0, int var1) {
    if (var0 == null || var0.length < var1 + 56) {
      return null;
    } else if (readU32(var0, var1) != -829493343) {
      log.error("[0x4BE3] payload \u9996 tag \u975e EquipInfo/assoc\uff0c\u62d2\u7edd\u6539\u5199");
      return null;
    } else if (readU32(var0, var1 + 8) != -1281723469) {
      log.error("[0x4BE3] \u69fd 0 \u5757\u7ed3\u6784\u975e\u9884\u671f\uff0c\u62d2\u7edd\u6539\u5199");
      return null;
    } else {
      int var2 = -1;

      for (int var3 = var1 + 20; var3 + 4 <= var0.length; var3++) {
        if (readU32(var0, var3) == -829490061) {
          var2 = var3;
          break;
        }
      }

      if (var2 < 0) {
        log.error("[0x4BE3] \u672a\u627e\u5230 Status \u6807\u7b7e\uff0c\u62d2\u7edd\u6539\u5199");
        return null;
      } else {
        byte[] var7 = Arrays.copyOfRange(var0, 0, var1 + 20);
        writeU16LE(var7, var1 + 18, 30247);
        ByteArrayOutputStream var4 = new ByteArrayOutputStream(var0.length);

        try {
          var4.write(var7);
          var4.writeBytes(new byte[]{1, 0, 0, 0});
          var4.write(var0, var2, var0.length - var2);
        } catch (IOException var6) {
          log.error("[0x4BE3] \u62fc\u63a5\u5931\u8d25: {}", var6.toString());
          return null;
        }

        byte[] var5 = var4.toByteArray();
        log.info(
          "[0x4BE3] \u69fd 0 \u5df2\u6539\u4e3a\u7a7a wstring\uff1a{}B \u2192 {}B\uff08\u7f29 {}B\uff0cStatus@0x{}\uff09",
          new Object[]{var0.length, var5.length, var0.length - var5.length, Integer.toHexString(var2).toUpperCase()}
        );
        return var5;
      }
    }
  }

  public static byte[] buildSetEquipment(String var0, int var1, String var2, byte[] var3) {
    if (var0 == null || var2 == null || var3 == null) {
      return null;
    } else if (!var0.isEmpty() && !var2.isEmpty()) {
      ByteArrayOutputStream var4 = new ByteArrayOutputStream(400);

      try {
        var4.write(writeWStr(var0));
        var4.write(writeU32(var1));
        var4.write(writeWStr("INVALIDATE"));
        var4.write(writeU32(-829493343));
        var4.write(writeU32(1));
        var4.write(writeU16(29619));
        var4.write(writeU16(45978));
        var4.write(writeU32(0));
        var4.write(writeU16(54386));
        var4.write(writeU16(30247));
        var4.write(writeWStr(var2));
        var4.write(var3);
      } catch (IOException var6) {
        log.error("[0x4BE3] \u81ea\u5efa\u5e27\u5931\u8d25: {}", var6.toString());
        return null;
      }

      byte[] var5 = var4.toByteArray();
      log.info(
        "[0x4BE3] \u81ea\u5efa\u5e27\u5b8c\u6210: name='{}' serial={} weapon='{}' tail={}B \u2192 \u5171 {}B",
        new Object[]{var0, var1, var2, var3.length, var5.length}
      );
      return var5;
    } else {
      return null;
    }
  }

  public static String weaponTemplateForClass(String var0) {
    if (var0 == null) {
      return null;
    } else {
      switch (var0) {
        case "THIEF":
          return "Default_Equip_KNIFE";
        case "SIDECHARACTER1":
          return "Default_Equip_GUN";
        case "SIDECHARACTER2":
          return "Default_Equip_SCYTHE";
        case "SIDECHARACTER3":
          return "Default_Equip_SPEAR";
        case "SIDECHARACTER4":
          return "Default_Equip_STAFF";
        case "SIDECHARACTER5":
          return "Default_Equip_DUELBLADE";
        case "KNIGHT":
          return "Default_Equip_SWORD";
        case "WARRIOR":
          return "Default_Equip_LONGBLADE";
        default:
          return null;
      }
    }
  }

  public static byte[] extractEquipmentTail(byte[] var0, int var1) {
    if (var0 != null && var1 >= 0) {
      for (int var2 = var1 + 8; var2 + 4 <= var0.length; var2++) {
        if (readU32(var0, var2) == -829490061) {
          return Arrays.copyOfRange(var0, var2, var0.length);
        }
      }

      return null;
    } else {
      return null;
    }
  }

  private static byte[] writeU16(int var0) {
    return new byte[]{(byte)(var0 & 0xFF), (byte)(var0 >>> 8 & 0xFF)};
  }

  private static byte[] writeU32(int var0) {
    return new byte[]{(byte)(var0 & 0xFF), (byte)(var0 >>> 8 & 0xFF), (byte)(var0 >>> 16 & 0xFF), (byte)(var0 >>> 24 & 0xFF)};
  }

  private static byte[] writeWStr(String var0) {
    String var1 = var0 + "\u0000";
    byte[] var2 = var1.getBytes(StandardCharsets.UTF_16LE);
    byte[] var3 = new byte[2 + var2.length];
    var3[0] = (byte)(var1.length() & 0xFF);
    var3[1] = (byte)(var1.length() >>> 8 & 0xFF);
    System.arraycopy(var2, 0, var3, 2, var2.length);
    return var3;
  }

  private static void writeU16LE(byte[] var0, int var1, int var2) {
    var0[var1] = (byte)(var2 & 0xFF);
    var0[var1 + 1] = (byte)(var2 >>> 8 & 0xFF);
  }

  private static void writeU32LE(byte[] var0, int var1, int var2) {
    var0[var1] = (byte)(var2 & 0xFF);
    var0[var1 + 1] = (byte)(var2 >>> 8 & 0xFF);
    var0[var1 + 2] = (byte)(var2 >>> 16 & 0xFF);
    var0[var1 + 3] = (byte)(var2 >>> 24 & 0xFF);
  }

  private static int readU32(byte[] var0, int var1) {
    return var0[var1] & 0xFF | (var0[var1 + 1] & 0xFF) << 8 | (var0[var1 + 2] & 0xFF) << 16 | (var0[var1 + 3] & 0xFF) << 24;
  }

  private static byte[] slice(byte[] var0, int var1, int var2) {
    if (var2 <= var1) {
      return new byte[0];
    } else {
      int var3 = Math.min(var2, var0.length);
      byte[] var4 = new byte[var3 - var1];
      System.arraycopy(var0, var1, var4, 0, var4.length);
      return var4;
    }
  }

  private static byte[] join(List<byte[]> var0) {
    int var1 = 0;

    for (byte[] var3 : var0) {
      var1 += var3.length;
    }

    byte[] var6 = new byte[var1];
    int var7 = 0;

    for (byte[] var5 : var0) {
      System.arraycopy(var5, 0, var6, var7, var5.length);
      var7 += var5.length;
    }

    return var6;
  }

  public static byte[] buildClassEquipFrame(byte[] var0, int var1, String var2, String var3) {
    String var5 = var3 == null ? "" : var3;
    String var4;
    switch (var5) {
      case "THIEF":
        var4 = "Default_Equip_KNIFE";
        break;
      case "SIDECHARACTER1":
        var4 = "Default_Equip_GUN";
        break;
      case "SIDECHARACTER3":
        var4 = "Default_Equip_SPEAR";
        break;
      case "SIDECHARACTER5":
        var4 = "Default_Equip_DUELBLADE";
        break;
      default:
        return null;
    }

    return buildClassEquipFrame(var0, var1, var2, var3, var4);
  }

  public static byte[] buildClassEquipFrame(byte[] var0, int var1, String var2, String var3, String var4) {
    if (var0 == null || var0.length < 384 || var3 == null) {
      return null;
    } else if (var4 != null && !var4.isBlank()) {
      byte[] var5 = var0;
      Object[] var6 = readWstr(var0, 8);
      if (var6 == null) {
        return null;
      } else {
        int var7 = 8 + (Integer)var6[1];
        int var8 = indexOf(var0, "Default_Equip".getBytes(StandardCharsets.UTF_16LE), var7);
        int var9 = var8 >= 0 ? var8 - 2 : -1;
        if (var9 < 0) {
          return null;
        } else {
          int var10 = -1;

          for (int var11 = var7; var11 + 2 <= var9; var11++) {
            int var12 = var5[var11] & 255 | (var5[var11 + 1] & 255) << 8;
            if (var12 >= 3 && var12 <= 24 && var11 + 2 + var12 * 2 <= var9) {
              String var13 = new String(var5, var11 + 2, var12 * 2, StandardCharsets.UTF_16LE).replace("\u0000", "");
              if (var13.matches("[A-Za-z_0-9]+")) {
                var10 = var11;
                break;
              }
            }
          }

          int var15 = var10 + 2 + (var5[var10] & 255 | (var5[var10 + 1] & 255) << 8) * 2;
          ByteArrayOutputStream var16 = new ByteArrayOutputStream(var5.length + 32);
          var16.write(var5, 0, 4);
          writeU32LE(var16, var1);
          var16.writeBytes(wstr(var2));
          var16.write(var5, var7, var10 - var7);
          var16.writeBytes(wstr(var3));
          var16.write(var5, var15, var9 - var15);
          var16.writeBytes(wstr(var4));
          int var17 = var9 + 2;
          int var14 = var5[var9] & 255 | (var5[var9 + 1] & 255) << 8;
          var16.write(var5, var17 + var14 * 2, var5.length - (var17 + var14 * 2));
          return var16.toByteArray();
        }
      }
    } else {
      return null;
    }
  }

  private static void writeU32LE(ByteArrayOutputStream var0, int var1) {
    var0.write(var1 & 0xFF);
    var0.write(var1 >>> 8 & 0xFF);
    var0.write(var1 >>> 16 & 0xFF);
    var0.write(var1 >>> 24 & 0xFF);
  }

  public static byte[] patchAppleItemUid(byte[] var0, int[] var1) {
    if (var0 != null && var1 != null && var1.length >= 3) {
      byte[] var2 = Arrays.copyOf(var0, var0.length);

      for (byte var3 = 0; var3 + 12 <= var2.length; var3 += 2) {
        int var4 = var2[var3] & 255 | (var2[var3 + 1] & 255) << 8;
        if (var4 == 24720) {
          writeU16LE(var2, var3 + 4, var1[0]);
          writeU16LE(var2, var3 + 6, var1[1]);
          return var2;
        }
      }

      return null;
    } else {
      return null;
    }
  }

  public static byte[] patchStatusFloat(byte[] var0, String var1, float var2) {
    if (var0 != null && var1 != null) {
      byte[] var3 = Arrays.copyOf(var0, var0.length);

      for (byte var4 = 0; var4 + 8 <= var3.length; var4 += 2) {
        int var5 = var3[var4] & 255 | (var3[var4 + 1] & 255) << 8;
        if (var5 == 64627) {
          int var6 = var3[var4 + 2] & 255 | (var3[var4 + 3] & 255) << 8;
          if (var6 == 52878) {
            int var7 = readU32(var3, var4 + 4);
            int var8 = var4 + 8;

            for (int var9 = 0; var9 < var7 && var8 + 4 <= var3.length; var9++) {
              int var10 = var3[var8] & 255 | (var3[var8 + 1] & 255) << 8;
              if (var10 < 1 || var10 > 64) {
                break;
              }

              int var11 = var8 + 2;
              int var12 = var11 + var10 * 2;
              if (var12 + 4 > var3.length) {
                break;
              }

              String var13 = new String(var3, var11, var10 * 2 - 2, StandardCharsets.UTF_16LE);
              if (var1.equals(var13)) {
                writeU32LE(var3, var12, Float.floatToIntBits(var2));
                return var3;
              }

              var8 = var12 + 4;
            }
          }
        }
      }

      return null;
    } else {
      return null;
    }
  }

  record Wardrobe(long character, List<org.jfzr.feature.Phase3Gear.Worn> items){}
  @SuppressWarnings("unchecked")
  static byte[] withWardrobe(org.jfzr.game.GameContext ctx,java.util.Map<String,Wardrobe> known,int op,byte[] original){
    // Restream only server-built typed packets. Never search/replace byte substrings or infer an owner.
    if(op==56648){
      var reader=new PacketReader(original);String account=QuestCodec.readString(reader),name=QuestCodec.readString(reader);
      var w=known.get(name);if(w==null)return original;
      if(reader.u16()!=16780||reader.u16()!=52878)throw new IllegalStateException("Unknown equipment locations");
      int count=Math.toIntExact(reader.u32());var all=new java.util.ArrayList<EquipmentBuilder.Location>();
      for(int n=0;n<count;n++){
        if(reader.u16()!=OpcodeHash.hash16("item_first_"+n)||reader.u16()!=45978)throw new IllegalStateException("Unknown equipment location tag");
        int kind=(int)reader.u32();if(reader.u16()!=22612||reader.u16()!=45978)throw new IllegalStateException("Unknown equipment location pair");
        all.add(new EquipmentBuilder.Location(kind,(int)reader.u32(),(int)reader.u32(),reader.u64()));
      }
      if(reader.remaining()!=0)throw new IllegalStateException("Unexpected equipment location trailing bytes");
      for(var x:w.items)all.add(new EquipmentBuilder.Location(1,x.tab(),x.slot(),x.serial()));
      return EquipmentBuilder.buildLocations(account,name,all);
    }
    if(op==48117||op==16326){
      var reader=new PacketReader(original);QuestCodec.readString(reader);String name=QuestCodec.readString(reader);
      var w=known.get(name);if(w==null)return original;
      var vals=new java.util.HashMap<>(RolePartialNativeCodec.decode(op,original).values());
      if(op==48117){
        var groups=(List<java.util.Map<String,Object>>)vals.get("EquipItems");
        for(var x:w.items){
          var entries=(List<java.util.Map<String,Object>>)groups.get(x.tab()).get("Value");
          var definition=InventoryItemBusiness.inventory(new org.jfzr.feature.FeatureDb.InvRow(x.instance(),-1,x.tab()==3?6:4,x.row(),x.id(),1,true,null),1);
          definition.put("Serial",x.serial()); // preserve exact instance serial (lo/hi), not its inventory row id
          definition.put("DyePartColors",org.jfzr.feature.AvatarDyes.palette(ctx.database(),x.instance()).entrySet().stream().map(e->java.util.Map.of("Key",e.getKey(),"Value",e.getValue())).toList());
          entries.set(x.slot(),java.util.Map.of("Item",definition));
        }
      }else{
        var map=new java.util.TreeMap<Integer,java.util.List<java.util.Map<String,Object>>>();
        for(var x:w.items)if(x.tab()!=3)map.computeIfAbsent(x.tab(),k->new java.util.ArrayList<>()).add(java.util.Map.of("Key",x.slot(),"Value",x.visible()?1:0));
        vals.put("VisibleAvatar",map.entrySet().stream().map(e->java.util.Map.of("Key",e.getKey(),"Value",e.getValue())).toList());
      }
      return RolePartialNativeCodec.encode(op,vals);
    }
    var decoded=op==7641?RoleScenePlayerNativeCodec.decode(original):RoleOtherPlayerNativeCodec.decode(original);
    var vals=new java.util.HashMap<>(decoded.values());var player=(java.util.Map<String,Object>)vals.get("Player");
    var w=known.get((String)player.get("ActorId"));if(w==null)return original;
    var all=new java.util.ArrayList<>((List<java.util.Map<String,Object>>)vals.get("MinimumEquipRenderInfos"));
    for(var x:w.items){
      var v=new java.util.HashMap<String,Object>();v.put("ItemId",x.id());v.put("OptionId","");v.put("EnhanceLevel",x.enhance());v.put("Durability",x.durability());
      v.put("IsVisible",x.visible()?1:0);v.put("IsBroken",x.durability()<=0?1:0);v.put("GradeId",x.grade());v.put("GivenName","");v.put("PetInfoId",x.pet());v.put("PetExp",0);
      var channels=org.jfzr.feature.AvatarDyes.palette(ctx.database(),x.instance());var colors=new java.util.ArrayList<>();var catalog=org.jfzr.feature.SoloGuildProgress.catalog(ctx.database());
      int max=channels.keySet().stream().mapToInt(Integer::intValue).max().orElse(-1);
      for(int channel=0;channel<=max;channel++){var rgba=catalog.colors.get(channels.getOrDefault(channel,0));if(rgba==null)throw new IllegalStateException("Missing dye color");colors.add(java.util.Map.of("R",rgba.get(0),"G",rgba.get(1),"B",rgba.get(2),"A",rgba.get(3)));}
      v.put("ChannelColors",colors);all.add(java.util.Map.of("Key",java.util.Map.of("Tab",x.tab(),"Slot",x.slot()),"Value",v));
    }
    vals.put("MinimumEquipRenderInfos",all);
    return op==7641?RoleScenePlayerNativeCodec.encode(vals):RoleOtherPlayerNativeCodec.encode(vals);
  }
  public static record Ident(String account, String name, String classCode, int seq, int frameUid, long deleteRemainingSec) {
    public Ident(String var1, String var2, String var3, int var4, int var5) {
      this(var1, var2, var3, var4, var5, 0L);
    }
  }
}
