package org.jfzr.protocol;

import java.io.ByteArrayOutputStream;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashSet;
import java.util.List;
import org.jfzr.data.dao.EquipmentSnapshot;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

public final class EquipmentBuilder {
  private static final Logger log = LoggerFactory.getLogger(EquipmentBuilder.class);

  private EquipmentBuilder() {
  }

  public static byte[] build(String var0, String var1, EquipmentSnapshot var2) {
    ArrayList var3 = new ArrayList();

    for (EquipmentSnapshot.Item var5 : var2.items()) {
      var3.add(new EquipmentBuilder.Location(1, 0, var2.slotIndex(var5.slot()), var5.serial()));
    }

    return buildLocations(var0, var1, var3);
  }

  public static byte[] buildLocations(String var0, String var1, List<EquipmentBuilder.Location> var2) {
    if (var0 != null && var1 != null && var2 != null) {
      ByteArrayOutputStream var3 = new ByteArrayOutputStream();
      writeWstr(var3, var0);
      writeWstr(var3, var1);
      writeU16(var3, 16780);
      writeU16(var3, 52878);
      writeU32(var3, var2.size());
      HashSet var4 = new HashSet();

      for (int var5 = 0; var5 < var2.size(); var5++) {
        EquipmentBuilder.Location var6 = (EquipmentBuilder.Location)var2.get(var5);
        if (var6.kind() < 0 || var6.tab() < 0 || var6.slotIndex() < 0 || !var4.add(var6.kind() + ":" + var6.tab() + ":" + var6.slotIndex())) {
          throw new IllegalArgumentException("Invalid or duplicate equipment location");
        }

        writeU16(var3, OpcodeHash.hash16("item_first_" + var5));
        writeU16(var3, 45978);
        writeU32(var3, var6.kind());
        writeU16(var3, 22612);
        writeU16(var3, 45978);
        writeU32(var3, var6.tab());
        writeU32(var3, var6.slotIndex());
        writeU32(var3, (int)var6.serial());
        writeU32(var3, (int)(var6.serial() >>> 32));
      }

      return var3.toByteArray();
    } else {
      throw new IllegalArgumentException("Missing location data");
    }
  }

  private static void writeU16(ByteArrayOutputStream var0, int var1) {
    var0.write(var1 & 0xFF);
    var0.write(var1 >>> 8 & 0xFF);
  }

  private static int wstrLen(byte[] var0, int var1) {
    int var2 = var0[var1] & 255 | (var0[var1 + 1] & 255) << 8;
    return 2 + var2 * 2;
  }

  public static int parseCount(byte[] var0) {
    try {
      int var1 = wstrLen(var0, 0);
      var1 += wstrLen(var0, var1);
      return var0[var1 + 4] & 0xFF | (var0[var1 + 5] & 0xFF) << 8 | (var0[var1 + 6] & 0xFF) << 16 | (var0[var1 + 7] & 0xFF) << 24;
    } catch (RuntimeException var2) {
      log.warn("[0xDD48] \u89e3\u6790\u4ef6\u6570\u5931\u8d25: {}", var2.toString());
      return 0;
    }
  }

  public static byte[] build(byte[] var0, String var1, String var2, String var3) {
    if (var0 != null && var1 != null && var2 != null) {
      ArrayList var4 = new ArrayList();
      if (var3 != null && !var3.isBlank()) {
        for (String var8 : var3.split(",")) {
          String var9 = var8.trim();
          if (!var9.isEmpty()) {
            try {
              var4.add(Integer.parseInt(var9));
            } catch (NumberFormatException var11) {
            }
          }
        }
      }

      if (var4.isEmpty()) {
        return null;
      } else {
        ByteArrayOutputStream var12 = new ByteArrayOutputStream(64 + var4.size() * 28);
        writeWstr(var12, var1);
        writeWstr(var12, var2);
        var12.write(140);
        var12.write(65);
        var12.write(142);
        var12.write(206);
        writeU32(var12, var4.size());

        for (int var13 = 0; var13 < var4.size(); var13++) {
          var12.write(179 + var13);
          var12.write(115);
          var12.write(154);
          var12.write(179);
          writeU32(var12, 1);
          var12.write(84);
          var12.write(88);
          var12.write(154);
          var12.write(179);
          writeU32(var12, 0);
          writeU32(var12, var13);
          writeU32(var12, (Integer)var4.get(var13));
          writeU32(var12, 0);
        }

        byte[] var14 = var12.toByteArray();
        log.info(
          "[0xDD48] \u81ea\u5efa ItemLocations: account={} name={} count={} ids={} \u2192 {}B", new Object[]{var1, var2, var4.size(), var4, var14.length}
        );
        return var14;
      }
    } else {
      return null;
    }
  }

  private static void writeU32(ByteArrayOutputStream var0, int var1) {
    var0.write(var1 & 0xFF);
    var0.write(var1 >>> 8 & 0xFF);
    var0.write(var1 >>> 16 & 0xFF);
    var0.write(var1 >>> 24 & 0xFF);
  }

  static int resolveRealItemRowId(int var0) {
    switch (var0) {
      case 336922:
        return 76463;
      case 337028:
        return 76462;
      case 337029:
        return 76471;
      case 337124:
        return 76468;
      default:
        return var0;
    }
  }

  public static byte[] extractEquipInfoContainer(byte[] var0) {
    if (var0 != null && var0.length >= 32) {
      int var1 = var0[0] & 255 | (var0[1] & 255) << 8;
      int var2 = 2 + var1 * 2 + 4;
      if (var2 + 2 > var0.length) {
        return null;
      } else {
        int var3 = var0[var2] & 255 | (var0[var2 + 1] & 255) << 8;
        var2 += 2 + var3 * 2;
        if (var2 + 4 > var0.length) {
          return null;
        } else {
          int var4 = var0[var2] & 255 | (var0[var2 + 1] & 255) << 8 | (var0[var2 + 2] & 255) << 16 | (var0[var2 + 3] & 255) << 24;
          return (var4 & 65535) == 61345 && (var4 >>> 16 & 65535) == 52878 ? Arrays.copyOfRange(var0, var2, var0.length) : null;
        }
      }
    } else {
      return null;
    }
  }

  private static int readU32(byte[] var0, int var1) {
    return var0[var1] & 0xFF | (var0[var1 + 1] & 0xFF) << 8 | (var0[var1 + 2] & 0xFF) << 16 | (var0[var1 + 3] & 0xFF) << 24;
  }

  private static void writeWstr(ByteArrayOutputStream var0, String var1) {
    byte[] var2 = (var1 + "\u0000").getBytes(StandardCharsets.UTF_16LE);
    var0.write(var2.length / 2 & 0xFF);
    var0.write(var2.length / 2 >> 8 & 0xFF);
    var0.writeBytes(var2);
  }

  public static record Location(int kind, int tab, int slotIndex, long serial) {
  }
}
