package org.jfzr.protocol;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;
import java.util.Map.Entry;

public final class SkillSlotBuilder {
  private static final int TAG_HEAD = 960240040;
  private static final int TAG_BOX = -829533342;
  private static final int TAG_ENTRY = 1418908786;
  private static final String ENTRY_TYPE_SKILL = "SKILL";
  private static final int OFF_SLOT_COUNT = 12;
  private static final int OFF_FIRST_ENTRY = 16;
  private static final int FIRST_SLOT_INDEX = 1;
  private static final int TAG_ENTRY_MASK = -256;

  private SkillSlotBuilder() {
  }

  public static byte[] build(byte[] var0, List<String> var1) {
    return build(var0, var1, null, null);
  }

  public static byte[] buildBySlotMap(byte[] var0, Map<Integer, String> var1, String var2, String var3) {
    if (var0 != null && var1 != null && !var1.isEmpty()) {
      int var4 = indexOf(var0, leBytes(960240040), 0);
      if (var4 < 0) {
        return null;
      } else if (var0.length < var4 + 32) {
        return null;
      } else {
        ByteArrayOutputStream var5 = new ByteArrayOutputStream(var0.length + 256);

        try {
          int var6 = writeHeader(var5, var0, var2, var3);
          if (var6 != var4 + 12) {
            var5.write(var0, var6, var4 + 12 - var6);
          }

          writeU32(var5, var1.size());
          int var7 = 0;

          for (Entry var9 : var1.entrySet()) {
            writeU32(var5, (Integer)var9.getKey());
            writeU32(var5, 1418908786 + var7);
            writeWStr(var5, "SKILL");
            writeWStr(var5, (String)var9.getValue());
            var7++;
          }

          int var11 = findTail(var0, var4);
          if (var11 < 0) {
            var11 = var0.length;
          }

          var5.write(var0, var11, var0.length - var11);
        } catch (IOException var10) {
          return null;
        }

        return var5.toByteArray();
      }
    } else {
      return null;
    }
  }

  public static byte[] build(byte[] var0, List<String> var1, String var2, String var3) {
    if (var0 != null && var1 != null) {
      int var4 = indexOf(var0, leBytes(960240040), 0);
      if (var4 < 0) {
        return null;
      } else if (var0.length < var4 + 32) {
        return null;
      } else {
        ByteArrayOutputStream var5 = new ByteArrayOutputStream(var0.length + 256);

        try {
          int var6 = writeHeader(var5, var0, var2, var3);
          if (var6 != var4 + 12) {
            var5.write(var0, var6, var4 + 12 - var6);
          }

          writeU32(var5, var1.size());

          for (int var7 = 0; var7 < var1.size(); var7++) {
            writeU32(var5, var7 + 1);
            writeU32(var5, 1418908786 + var7);
            writeWStr(var5, "SKILL");
            writeWStr(var5, (String)var1.get(var7));
          }

          int var9 = findTail(var0, var4);
          if (var9 < 0) {
            var9 = var0.length;
          }

          var5.write(var0, var9, var0.length - var9);
        } catch (IOException var8) {
          return null;
        }

        return var5.toByteArray();
      }
    } else {
      return null;
    }
  }

  private static int writeHeader(ByteArrayOutputStream var0, byte[] var1, String var2, String var3) throws IOException {
    int var4 = 0;
    int var5 = readU16(var1, var4);
    var4 += 2 + var5 * 2;
    int var6 = readU16(var1, var4);
    var4 += 2 + var6 * 2;
    if (var2 != null) {
      writeWStr(var0, var2);
    } else {
      var0.write(var1, 0, 2 + var5 * 2);
    }

    if (var3 != null) {
      writeWStr(var0, var3);
    } else {
      var0.write(var1, 2 + var5 * 2, 2 + var6 * 2);
    }

    return var4;
  }

  private static int findTail(byte[] var0, int var1) {
    int var2 = var1 + 16;

    while (var2 + 8 <= var0.length) {
      int var3 = readU32(var0, var2 + 4);
      if ((var3 & -256) != 1418908672) {
        break;
      }

      var2 += 8;
      if (var2 + 2 > var0.length) {
        return -1;
      }

      int var4 = readU16(var0, var2);
      var2 += 2 + var4 * 2;
      if (var2 + 2 > var0.length) {
        return -1;
      }

      int var5 = readU16(var0, var2);
      var2 += 2 + var5 * 2;
    }

    return var2;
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

  private static byte[] leBytes(int var0) {
    return new byte[]{(byte)(var0 & 0xFF), (byte)(var0 >>> 8 & 0xFF), (byte)(var0 >>> 16 & 0xFF), (byte)(var0 >>> 24 & 0xFF)};
  }

  private static int readU16(byte[] var0, int var1) {
    return var0[var1] & 0xFF | (var0[var1 + 1] & 0xFF) << 8;
  }

  private static int readU32(byte[] var0, int var1) {
    return var0[var1] & 0xFF | (var0[var1 + 1] & 0xFF) << 8 | (var0[var1 + 2] & 0xFF) << 16 | (var0[var1 + 3] & 0xFF) << 24;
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
