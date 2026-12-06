package org.jfzr.protocol;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

public final class WarpGateTable {
  private static final Logger log = LoggerFactory.getLogger(WarpGateTable.class);
  private static volatile String RES_ROOT = org.jfzr.config.ServerConfig.load().effectiveResourceRoot();
  private static final Map<String, WarpGateTable.SectorInfo> CACHE = new HashMap<>();
  private static final double GATE_RADIUS_FACTOR = Double.parseDouble(System.getProperty("jfzr.warpGateRadiusFactor", "0.0"));
  private static final double GATE_MARGIN = Double.parseDouble(System.getProperty("jfzr.warpGateMargin", "4.0"));
  private static final double DEFAULT_RADIUS = 1.5;

  public static synchronized void bindResourceRoot(String root) {
    String normalized = Path.of(root).toAbsolutePath().normalize().toString();
    if (!normalized.equals(RES_ROOT)) {
      RES_ROOT = normalized;
      CACHE.clear();
    }
  }

  private WarpGateTable() {
  }

  public static synchronized WarpGateTable.SectorInfo sector(String var0, String var1) {
    String var2 = var0 + "/" + var1;
    WarpGateTable.SectorInfo var3 = CACHE.get(var2);
    if (var3 != null) {
      return var3;
    } else {
      WarpGateTable.SectorInfo var4 = parse(var0, var1);
      if (var4 != null) {
        CACHE.put(var2, var4);
      }

      return var4;
    }
  }

  public static float[] spawn(String var0, String var1, String var2) {
    WarpGateTable.SectorInfo var3 = sector(var0, var1);
    if (var3 == null) {
      return null;
    } else {
      double[] var4 = var3.gates.get(var2);
      if (var4 == null) {
        return null;
      } else {
        double[] var5 = var3.dirs.get(var2);
        double var6 = var5 == null ? 0.0 : var5[0];
        double var8 = var5 == null ? 0.0 : var5[1];
        Double var10 = var3.radius.get(var2);
        double var11 = (var10 == null ? 1.5 : var10) * GATE_RADIUS_FACTOR + GATE_MARGIN;
        double var13 = var4[0] + var6 * var11;
        double var15 = var4[1] + var8 * var11;
        return new float[]{(float)var13, (float)var3.centerY, (float)var15, (float)var6, (float)var8};
      }
    }
  }

  public static byte[] patchChangeSector(byte[] var0, int var1, float var2, float var3, float var4) {
    if (var0 != null && var0.length >= 8) {
      byte[] var5 = (byte[])var0.clone();
      int var6 = var5[0] & 255 | (var5[1] & 255) << 8;
      int var7 = 2 + var6 * 2 + 4;
      if (var7 + 20 > var5.length) {
        return var5;
      } else {
        writeU32(var5, var7, var1);
        writeF32(var5, var7 + 4, var2);
        writeF32(var5, var7 + 8, var3);
        writeF32(var5, var7 + 12, var4);
        return var5;
      }
    } else {
      return var0;
    }
  }

  private static void writeU32(byte[] var0, int var1, int var2) {
    var0[var1] = (byte)var2;
    var0[var1 + 1] = (byte)(var2 >>> 8);
    var0[var1 + 2] = (byte)(var2 >>> 16);
    var0[var1 + 3] = (byte)(var2 >>> 24);
  }

  private static void writeF32(byte[] var0, int var1, float var2) {
    writeU32(var0, var1, Float.floatToRawIntBits(var2));
  }

  private static WarpGateTable.SectorInfo parse(String var0, String var1) {
    try {
      Matcher var2 = Pattern.compile("^(Ep\\d+)(Stage\\d+)$").matcher(var0);
      if (!var2.matches()) {
        log.warn("[warp] \u65e0\u6cd5\u4ece {} \u63a8\u51fa\u5730\u56fe\u8def\u5f84", var0);
        return null;
      } else {
        Path var3 = Path.of(RES_ROOT, "Common", "Database", "Stage", var2.group(1), var2.group(2) + ".xml");
        if (!Files.isRegularFile(var3)) {
          log.warn("[warp] \u5730\u56fe XML \u4e0d\u5b58\u5728: {}", var3);
          return null;
        } else {
          byte[] var4 = Files.readAllBytes(var3);
          String var5 = var4.length >= 2 && (var4[0] & 255) == 255 && (var4[1] & 255) == 254
            ? new String(var4, StandardCharsets.UTF_16LE)
            : new String(var4, StandardCharsets.UTF_8);
          int var6 = var5.indexOf("<Id type=\"wstring\" value=\"" + var1 + "\"");
          if (var6 < 0) {
            log.warn("[warp] XML \u4e2d\u627e\u4e0d\u5230\u6247\u533a {}", var1);
            return null;
          } else {
            int var7 = var5.indexOf("<Id type=\"wstring\" value=\"Sector", var6 + 10);
            String var8 = var5.substring(var6, var7 > var6 ? var7 : var5.length());
            double var9 = 0.0;
            Matcher var11 = Pattern.compile("<SectorCenterPosition[^>]*value=\"\\(([-0-9.]+),([-0-9.]+),([-0-9.]+)\\)\"").matcher(var8);
            if (var11.find()) {
              var9 = Double.parseDouble(var11.group(2));
            }

            WarpGateTable.SectorInfo var12 = new WarpGateTable.SectorInfo(var9);
            Matcher var13 = Pattern.compile(
                "<Id type=\"wstring\" value=\"(Warp\\d+)\"\\s*/>[\\s\\S]{0,400}?<Position type=\"float2\" value=\"\\(([-0-9.]+),([-0-9.]+)\\)\""
              )
              .matcher(var8);

            while (var13.find()) {
              var12.gates.put(var13.group(1), new double[]{Double.parseDouble(var13.group(2)), Double.parseDouble(var13.group(3))});
            }

            Matcher var14 = Pattern.compile(
                "<Id type=\"wstring\" value=\"(Warp\\d+)\"\\s*/>[\\s\\S]{0,400}?<Direction type=\"float3\" value=\"\\(([-0-9.]+),([-0-9.]+),([-0-9.]+)\\)\""
              )
              .matcher(var8);

            while (var14.find()) {
              var12.dirs.put(var14.group(1), new double[]{Double.parseDouble(var14.group(2)), Double.parseDouble(var14.group(4))});
            }

            for (String var16 : new ArrayList<>(var12.gates.keySet())) {
              int var17 = var8.indexOf("value=\"" + var16 + "\"");
              if (var17 >= 0) {
                int var18 = var8.indexOf("<Radius type=\"float\" value=\"", var17);
                if (var18 >= 0 && var18 - var17 <= 800) {
                  int var19 = var18 + "<Radius type=\"float\" value=\"".length();
                  int var20 = var8.indexOf(34, var19);
                  if (var20 > var19) {
                    try {
                      var12.radius.put(var16, Double.parseDouble(var8.substring(var19, var20)));
                    } catch (NumberFormatException var22) {
                    }
                  }
                }
              }
            }

            log.info("[warp] \u89e3\u6790 {} / {} \u2192 centerY={} gates={}", new Object[]{var0, var1, var9, var12.gates.keySet()});
            return var12;
          }
        }
      }
    } catch (Exception var23) {
      log.warn("[warp] \u89e3\u6790\u5730\u56fe XML \u5931\u8d25: {}", var23.getMessage());
      return null;
    }
  }

  public static final class SectorInfo {
    public final double centerY;
    public final Map<String, double[]> gates = new HashMap<>();
    public final Map<String, double[]> dirs = new HashMap<>();
    public final Map<String, Double> radius = new HashMap<>();

    SectorInfo(double var1) {
      this.centerY = var1;
    }
  }
}
