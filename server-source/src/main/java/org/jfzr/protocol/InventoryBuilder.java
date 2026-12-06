package org.jfzr.protocol;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.List;
import org.jfzr.data.dao.InventoryDao;
import org.jfzr.util.SlotKey;

public final class InventoryBuilder {
  private static final int TAG_INVENTORIES = 38396;
  private static final int TAG_ARRAY = 14652;
  private static final int TAG_APPLE_ITEM = 24720;

  private InventoryBuilder() {
  }

  public static byte[] build(String var0, String var1, List<InventoryDao.Item> var2) {
    return build(var0, var1, 0, var2);
  }

  public static byte[] build(String var0, String var1, int var2, List<InventoryDao.Item> var3) {
    return build(var0, var1, var2, var3, 32);
  }

  public static byte[] build(String var0, String var1, int var2, List<InventoryDao.Item> var3, int var4) {
    if (var0 == null || var1 == null) {
      return null;
    } else if (var4 >= 1 && var4 <= 65535) {
      ByteArrayOutputStream var5 = new ByteArrayOutputStream(420);

      try {
        var5.write(var2 & 0xFF);
        var5.write(var2 >>> 8 & 0xFF);
        var5.write(var2 >>> 16 & 0xFF);
        var5.write(var2 >>> 24 & 0xFF);
        writeWStr(var5, var0);
        writeWStr(var5, var1);
        writeU16(var5, 38396);
        writeU16(var5, 14652);
        writeU16(var5, var4);

        for (int var6 = 0; var6 < var4; var6++) {
          InventoryDao.Item var7 = null;
          if (var3 != null) {
            for (InventoryDao.Item var9 : var3) {
              if (var9.slotIndex() == var6) {
                var7 = var9;
                break;
              }
            }
          }

          writeU16(var5, 0);
          writeU16(var5, SlotKey.of(var6));
          writeU16(var5, 24720);
          writeU32(var5, var7 == null ? 0L : (long)((int)(var7.serial() & 4294967295L)));
        }

        writeU16(var5, 0);
      } catch (IOException var10) {
        return null;
      }

      return var5.toByteArray();
    } else {
      throw new IllegalArgumentException("Invalid inventory table size");
    }
  }

  private static void writeWStr(ByteArrayOutputStream var0, String var1) throws IOException {
    String var2 = var1 + "\u0000";
    byte[] var3 = var2.getBytes(StandardCharsets.UTF_16LE);
    writeU16(var0, var2.length());
    var0.write(var3);
  }

  private static void writeU16(ByteArrayOutputStream var0, int var1) throws IOException {
    var0.write(var1 & 0xFF);
    var0.write(var1 >>> 8 & 0xFF);
  }

  private static void writeU32(ByteArrayOutputStream var0, long var1) throws IOException {
    var0.write((int)(var1 & 255L));
    var0.write((int)(var1 >>> 8 & 255L));
    var0.write((int)(var1 >>> 16 & 255L));
    var0.write((int)(var1 >>> 24 & 255L));
  }
}
