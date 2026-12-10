package org.jfzr.protocol;

import java.io.ByteArrayOutputStream;
import java.nio.charset.StandardCharsets;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.Map.Entry;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

public final class EquipmentCodec {
  private static final Logger log = LoggerFactory.getLogger(EquipmentCodec.class);
  private static final int ITEM = 24720;
  private static final int ARRAY = 14652;
  private static final int MAP = 52878;
  private static final int PAIR_FIRST_0 = 29619;

  private EquipmentCodec() {
  }

  public static byte[] patchInventoryMetadata(byte[] var0, String var1, Float var2, Map<String, Float> var3) {
    EquipmentCodec.Item var4 = parseItem(var0, 6, false);
    if (var4.hash == 0) {
      return var0;
    } else {
      ByteArrayOutputStream var5 = new ByteArrayOutputStream();
      var5.write(var0, 6, 20);
      string(var5, var1 == null ? var4.grade : var1);
      u32(var5, Float.floatToIntBits(var2 == null ? var4.durability : var2));
      floatMap(var5, 64627, var3 == null ? var4.status : var3);
      return replace(var0, 6, var4.tail, var5.toByteArray());
    }
  }

  public static EquipmentCodec.ItemView readInventoryItem(byte[] var0) {
    return view(parseItem(var0, 6, false));
  }

  public static byte[] patchInventoryEnhanceLevel(byte[] var0, int var1) {
    if (var1 < 0) {
      throw new IllegalArgumentException("Negative inventory enhancement level");
    } else {
      int var2 = enhanceLevelOffset(var0, 6);
      byte[] var3 = (byte[])var0.clone();

      for (int var4 = 0; var4 < 4; var4++) {
        var3[var2 + var4] = (byte)(var1 >>> 8 * var4);
      }

      return var3;
    }
  }

  public static int itemEnhanceLevel(byte[] var0, int var1) {
    return new EquipmentCodec.Cursor(var0, enhanceLevelOffset(var0, var1)).u32();
  }

  private static int enhanceLevelOffset(byte[] var0, int var1) {
    EquipmentCodec.Cursor var2 = new EquipmentCodec.Cursor(var0, var1);
    var2.expectU16(24720);
    var2.skip(2);
    if (var2.u32() == 0) {
      throw var2.error("Empty Item has no enhancement level");
    } else {
      var2.skip(12);
      var2.string();
      var2.skip(4);
      var2.floatMap(64627);
      var2.floatMap(57430);
      var2.emptyContainer(35605, 14652);
      var2.emptyContainer(10973, 52878);
      var2.emptyContainer(25700, 14652);
      var2.emptyContainer(51167, 14652);
      return var2.position;
    }
  }

  public static byte[] patchPlayerItems(byte[] var0, EquipmentCodec.Weapon var1) {
    int var2 = playerMainItem(var0);
    EquipmentCodec.Item var3 = parseItem(var0, var2, true);
    byte[] var4 = encodeItem(var1);
    return replace(var0, var2, var3.end, var4);
  }

  public static byte[] patchPlayerEquipment(byte[] var0, Map<Integer, EquipmentCodec.Weapon> var1) {
    EquipmentCodec.Cursor var2 = new EquipmentCodec.Cursor(var0, 0);
    var2.string();
    var2.string();
    var2.tag(2768, 14652);
    if (var2.count() != 4) {
      throw var2.error("Unexpected PlayerItems group count");
    } else {
      var2.tag(21346, 14652);
      int var3 = var2.count();
      int var4 = var2.position;

      for (int var6 : var1.keySet()) {
        if (var6 < 0 || var6 >= var3) {
          throw var2.error("Equipped slot exceeds native BASIC array");
        }
      }

      for (int var7 = 0; var7 < var3; var7++) {
        var2.expectU16(OpcodeHash.hash16("item_" + var7));
        var2.position = parseItem(var0, var2.position, true).end;
      }

      ByteArrayOutputStream var8 = new ByteArrayOutputStream();

      for (int var9 = 0; var9 < var3; var9++) {
        u16(var8, OpcodeHash.hash16("item_" + var9));
        var8.writeBytes(encodeItem((EquipmentCodec.Weapon)var1.get(var9)));
      }

      return replace(var0, var4, var2.position, var8.toByteArray());
    }
  }

  public static byte[] patchSetEquipmentSlots(byte[] var0, Map<Integer, EquipmentCodec.Weapon> var1) {
    EquipmentCodec.Cursor var2 = setEquipmentMap(var0);
    int var3 = var2.position;
    int var4 = setEquipmentTrailer(var0);
    var2.count();
    ByteArrayOutputStream var5 = new ByteArrayOutputStream();
    var5.write(var0, 0, var3);
    u32(var5, var1.size());
    int var6 = 0;

    for (Entry var8 : (java.lang.Iterable<Entry>)(java.lang.Iterable<?>)(new TreeMap(var1).entrySet())) {
      if ((Integer)var8.getKey() < 0 || (Integer)var8.getKey() > 65535) {
        throw new IllegalArgumentException("Invalid equipment slot");
      }

      u16(var5, OpcodeHash.hash16("item_first_" + var6));
      u16(var5, 45978);
      u16(var5, 0);
      u16(var5, (Integer)var8.getKey());
      u16(var5, OpcodeHash.hash16("item_second_" + var6++));
      var5.writeBytes(encodeItem((EquipmentCodec.Weapon)var8.getValue()));
    }

    var5.write(var0, var4, var0.length - var4);
    return var5.toByteArray();
  }

  public static String equipmentChangeType(byte[] var0) {
    EquipmentCodec.Cursor var1 = new EquipmentCodec.Cursor(var0, 0);
    var1.string();
    var1.skip(4);
    return var1.string();
  }

  public static byte[] equipmentChange(byte[] var0, String var1, Map<Integer, EquipmentCodec.Weapon> var2) {
    if (!var1.equals("EQUIP") && !var1.equals("UNEQUIP") && !var1.equals("INVALIDATE")) {
      throw new IllegalArgumentException("Unsupported equipment change");
    } else {
      EquipmentCodec.Cursor var3 = new EquipmentCodec.Cursor(var0, 0);
      var3.string();
      var3.skip(4);
      int var4 = var3.position;
      var3.string();
      ByteArrayOutputStream var5 = new ByteArrayOutputStream();
      string(var5, var1);
      return patchSetEquipmentSlots(replace(var0, var4, var3.position, var5.toByteArray()), var2);
    }
  }

  public static byte[] patchSetEquipment(byte[] var0, EquipmentCodec.Weapon var1) {
    EquipmentCodec.Cursor var2 = setEquipmentMap(var0);
    int var3 = setEquipmentTrailer(var0);
    int var4 = var2.position;
    int var5 = var2.count();
    if (var5 >= 0 && var5 <= 1) {
      if (var5 == 1) {
        var2.tag(29619, 45978);
        if (var2.u32() != 0) {
          throw var2.error("Expected main weapon enum key");
        }

        var2.expectU16(54386);
        int var6 = var2.position;
        EquipmentCodec.Item var7 = parseItem(var0, var6, false);
        if (var7.tail > var3) {
          throw var2.error("Item overlaps SetEquipment trailer");
        }
      } else if (var2.position != var3) {
        throw var2.error("Unexpected data in empty equipment map");
      }

      ByteArrayOutputStream var8 = new ByteArrayOutputStream(var0.length + 128);
      var8.write(var0, 0, var4);
      u32(var8, var1 == null ? 0 : 1);
      if (var1 != null) {
        u16(var8, 29619);
        u16(var8, 45978);
        u32(var8, 0);
        u16(var8, 54386);
        var8.writeBytes(encodeItem(var1));
      }

      var8.write(var0, var3, var0.length - var3);
      return var8.toByteArray();
    } else {
      throw var2.error("Unsupported multi-slot SetEquipment template");
    }
  }

  public static EquipmentCodec.ItemView readPlayerMainWeapon(byte[] var0) {
    return view(parseItem(var0, playerMainItem(var0), true));
  }

  public static EquipmentCodec.ItemView readSetEquipmentMainWeapon(byte[] var0) {
    return readSetEquipmentItems(var0).get(0);
  }

  public static Map<Integer, EquipmentCodec.ItemView> readSetEquipmentItems(byte[] var0) {
    EquipmentCodec.Cursor var1 = setEquipmentMap(var0);
    int var2 = setEquipmentTrailer(var0);
    int var3 = var1.count();
    LinkedHashMap var4 = new LinkedHashMap();

    for (int var5 = 0; var5 < var3; var5++) {
      var1.tag(OpcodeHash.hash16("item_first_" + var5), 45978);
      if (var1.u16() != 0) {
        throw var1.error("Unsupported equipment tab");
      }

      int var6 = var1.u16();
      var1.expectU16(OpcodeHash.hash16("item_second_" + var5));
      EquipmentCodec.Item var7 = parseItem(var0, var1.position, var3 != 1);
      var1.position = var3 == 1 ? var2 : var7.end;
      if (var4.containsKey(var6)) {
        throw var1.error("Duplicate equipment slot");
      }

      var4.put(var6, view(var7));
    }

    if (var1.position != var2) {
      throw var1.error("Item overlaps SetEquipment trailer");
    } else {
      return Collections.unmodifiableMap(var4);
    }
  }

  public static Map<Integer, EquipmentCodec.ItemView> readPlayerEquipment(byte[] var0) {
    EquipmentCodec.Cursor var1 = new EquipmentCodec.Cursor(var0, 0);
    var1.string();
    var1.string();
    var1.tag(2768, 14652);
    if (var1.count() != 4) {
      throw var1.error("Unexpected PlayerItems group count");
    } else {
      var1.tag(21346, 14652);
      int var2 = var1.count();
      LinkedHashMap var3 = new LinkedHashMap();

      for (int var4 = 0; var4 < var2; var4++) {
        var1.expectU16(OpcodeHash.hash16("item_" + var4));
        EquipmentCodec.Item var5 = parseItem(var0, var1.position, true);
        var1.position = var5.end;
        if (var5.hash != 0) {
          var3.put(var4, view(var5));
        }
      }

      return Collections.unmodifiableMap(var3);
    }
  }

  private static EquipmentCodec.ItemView view(EquipmentCodec.Item var0) {
    return var0.hash == 0 ? null : new EquipmentCodec.ItemView(var0.hash, var0.serial, var0.stackCount, var0.grade, var0.durability, var0.status);
  }

  private static int playerMainItem(byte[] var0) {
    EquipmentCodec.Cursor var1 = new EquipmentCodec.Cursor(var0, 0);
    var1.string();
    var1.string();
    var1.tag(2768, 14652);
    if (var1.count() != 4) {
      throw var1.error("Unexpected PlayerItems group count");
    } else {
      var1.tag(21346, 14652);
      if (var1.count() < 1) {
        throw var1.error("PlayerItems has no main weapon field");
      } else {
        var1.expectU16(21346);
        return var1.position;
      }
    }
  }

  private static EquipmentCodec.Cursor setEquipmentMap(byte[] var0) {
    EquipmentCodec.Cursor var1 = new EquipmentCodec.Cursor(var0, 0);
    var1.string();
    var1.skip(4);
    if (!Set.of("INVALIDATE", "EQUIP", "UNEQUIP").contains(var1.string())) {
      throw var1.error("Unsupported equipment change type");
    } else {
      var1.tag(61345, 52878);
      return var1;
    }
  }

  private static int setEquipmentTrailer(byte[] var0) {
    if (var0 != null && var0.length >= 24) {
      int var1 = var0.length - 24;
      EquipmentCodec.Cursor var2 = new EquipmentCodec.Cursor(var0, var1);
      var2.emptyContainer(22244, 52878);
      var2.emptyContainer(35485, 52878);
      var2.emptyContainer(33066, 14652);
      return var1;
    } else {
      throw new IllegalArgumentException("Truncated SetEquipment trailer");
    }
  }

  private static EquipmentCodec.Item parseItem(byte[] var0, int var1, boolean var2) {
    EquipmentCodec.Cursor var3 = new EquipmentCodec.Cursor(var0, var1);
    var3.expectU16(24720);
    int var4 = var3.u16();
    int var5 = var3.u32();
    if (var5 == 0) {
      return new EquipmentCodec.Item(var1, var3.position, var4, 0, 0L, 0, null, 0.0F, Map.of(), var3.position);
    } else {
      long var6 = var3.u64();
      int var8 = var3.u32();
      String var9 = var3.string();
      float var10 = var3.f32();
      Map var11 = var3.floatMap(64627);
      int var12 = var3.position;
      if (var2) {
        if (var4 != 0) {
          throw var3.error("Unsupported optional PlayerItems fields");
        } else {
          var3.floatMap(57430);
          var3.emptyContainer(35605, 14652);
          var3.emptyContainer(10973, 52878);
          var3.emptyContainer(25700, 14652);
          var3.emptyContainer(51167, 14652);
          var3.skip(4);
          var3.emptyContainer(43268, 14652);
          var3.emptyContainer(48452, 14652);
          var3.emptyContainer(58331, 52878);
          var3.skip(9);
          var3.tag(26014, 30425);
          var3.skip(8);
          var3.string();
          var3.string();
          var3.tag(38558, 30425);
          var3.skip(8);
          var3.skip(1);
          var3.string();
          var3.string();
          var3.emptyContainer(48823, 52878);
          var3.skip(5);
          var3.string();
          return new EquipmentCodec.Item(var1, var3.position, var4, var5, var6, var8, var9, var10, var11, var12);
        }
      } else {
        return new EquipmentCodec.Item(var1, var0.length, var4, var5, var6, var8, var9, var10, var11, var12);
      }
    }
  }

  public static byte[] encodeItem(EquipmentCodec.Weapon var0) {
    ByteArrayOutputStream var1 = new ByteArrayOutputStream();
    u16(var1, 24720);
    if (var0 == null) {
      u16(var1, 0);
      u32(var1, 0);
      return var1.toByteArray();
    } else {
      u16(var1, 0);
      u32(var1, var0.itemHash);
      u32(var1, (int)var0.serial);
      u32(var1, (int)(var0.serial >>> 32));
      u32(var1, var0.stackCount);
      string(var1, var0.grade);
      u32(var1, Float.floatToIntBits(var0.durability));
      floatMap(var1, 64627, var0.status);
      floatMap(var1, 57430, var0.enhanceFactors);
      empty(var1, 35605, 14652);
      empty(var1, 10973, 52878);
      empty(var1, 25700, 14652);
      empty(var1, 51167, 14652);
      u32(var1, var0.enhanceLevel);
      empty(var1, 43268, 14652);
      empty(var1, 48452, 14652);
      empty(var1, 58331, 52878);
      var1.write(0);
      var1.write(0);
      var1.write(0);
      var1.write(1);
      u32(var1, 0);
      var1.write(0);
      dateTime(var1, 26014, 15778454400000000L);
      string(var1, "");
      string(var1, "UNDEFINED");
      dateTime(var1, 38558, 271389657600000000L);
      var1.write(0);
      string(var1, "");
      string(var1, "");
      empty(var1, 48823, 52878);
      u32(var1, Float.floatToIntBits(var0.maxDurability));
      var1.write(0);
      string(var1, "NONE");
      return var1.toByteArray();
    }
  }

  private static void empty(ByteArrayOutputStream var0, int var1, int var2) {
    u16(var0, var1);
    u16(var0, var2);
    u32(var0, 0);
  }

  private static void floatMap(ByteArrayOutputStream var0, int var1, Map<String, Float> var2) {
    u16(var0, var1);
    u16(var0, 52878);
    u32(var0, var2.size());
    var2.forEach((var1x, var2x) -> {
      string(var0, var1x);
      u32(var0, Float.floatToIntBits(var2x));
    });
  }

  private static void dateTime(ByteArrayOutputStream var0, int var1, long var2) {
    u16(var0, var1);
    u16(var0, 30425);
    u32(var0, (int)var2);
    u32(var0, (int)(var2 >>> 32));
  }

  private static byte[] replace(byte[] var0, int var1, int var2, byte[] var3) {
    ByteArrayOutputStream var4 = new ByteArrayOutputStream(var0.length - (var2 - var1) + var3.length);
    var4.write(var0, 0, var1);
    var4.writeBytes(var3);
    var4.write(var0, var2, var0.length - var2);
    return var4.toByteArray();
  }

  private static void u16(ByteArrayOutputStream var0, int var1) {
    var0.write(var1 & 0xFF);
    var0.write(var1 >>> 8 & 0xFF);
  }

  private static void u32(ByteArrayOutputStream var0, int var1) {
    u16(var0, var1);
    u16(var0, var1 >>> 16);
  }

  private static void string(ByteArrayOutputStream var0, String var1) {
    u16(var0, var1.length() + 1);
    var0.writeBytes(var1.getBytes(StandardCharsets.UTF_16LE));
    u16(var0, 0);
  }

  public static byte[] rewriteItemStatus(byte[] var0, Map<String, Float> var1) {
    if (var0 != null && var1 != null && !var1.isEmpty()) {
      int var2 = -1;

      for (int var3 = 0; var3 + 8 <= var0.length; var3++) {
        if ((var0[var3] & 255) == 115 && (var0[var3 + 1] & 255) == 252 && (var0[var3 + 2] & 255) == 142 && (var0[var3 + 3] & 255) == 206) {
          var2 = var3;
          break;
        }
      }

      if (var2 < 0) {
        return var0;
      } else {
        byte[] var14 = (byte[])var0.clone();
        int var4 = var14[var2 + 4] & 255 | (var14[var2 + 5] & 255) << 8 | (var14[var2 + 6] & 255) << 16 | (var14[var2 + 7] & 255) << 24;
        int var5 = var2 + 8;

        for (int var6 = 0; var6 < var4 && var5 + 2 <= var14.length; var6++) {
          int var7 = var14[var5] & 255 | (var14[var5 + 1] & 255) << 8;
          int var8 = var5 + 2 + var7 * 2;
          int var9 = var8;
          if (var7 <= 0 || var8 + 4 > var14.length) {
            break;
          }

          String var10 = new String(var14, var5 + 2, var7 * 2, StandardCharsets.UTF_16LE);
          if (var10.endsWith("\u0000")) {
            var10 = var10.substring(0, var10.length() - 1);
          }

          Float var11 = (Float)var1.get(var10);
          if (var11 != null) {
            int var12 = Float.floatToRawIntBits(var11);

            for (int var13 = 0; var13 < 4; var13++) {
              var14[var9 + var13] = (byte)(var12 >>> 8 * var13 & 0xFF);
            }

            log.info(
              "[Equipment] 0xBBF5 \u4e3b\u6b66\u5668\u5c5e\u6027 {} \u6539\u5199\u4e3a {}\uff08\u5b98\u65b9\u6a21\u677f\u503c\u5df2\u8986\u76d6\uff09",
              var10,
              var11
            );
          }

          var5 = var9 + 4;
        }

        return var14;
      }
    } else {
      return var0;
    }
  }

  private static final class Cursor {
    private final byte[] body;
    private int position;

    Cursor(byte[] var1, int var2) {
      if (var1 == null) {
        throw new IllegalArgumentException("Missing equipment body");
      } else {
        this.body = var1;
        this.position = var2;
      }
    }

    IllegalArgumentException error(String var1) {
      return new IllegalArgumentException(var1 + " at byte " + this.position);
    }

    void skip(int var1) {
      if (var1 >= 0 && this.position >= 0 && var1 <= this.body.length - this.position) {
        this.position += var1;
      } else {
        throw this.error("Truncated equipment body");
      }
    }

    int u16() {
      int var1 = this.position;
      this.skip(2);
      return this.body[var1] & 0xFF | (this.body[var1 + 1] & 0xFF) << 8;
    }

    int u32() {
      return this.u16() | this.u16() << 16;
    }

    long u64() {
      return Integer.toUnsignedLong(this.u32()) | Integer.toUnsignedLong(this.u32()) << 32;
    }

    float f32() {
      return Float.intBitsToFloat(this.u32());
    }

    int count() {
      int var1 = this.u32();
      if (var1 >= 0 && var1 <= 4096) {
        return var1;
      } else {
        throw this.error("Invalid container count");
      }
    }

    void expectU16(int var1) {
      if (this.u16() != var1) {
        throw this.error("Unexpected equipment tag " + Integer.toHexString(var1));
      }
    }

    void tag(int var1, int var2) {
      this.expectU16(var1);
      this.expectU16(var2);
    }

    String string() {
      int var1 = this.u16();
      if (var1 >= 1 && var1 <= 1024) {
        int var2 = this.position;
        this.skip(var1 * 2);
        if (this.body[this.position - 2] == 0 && this.body[this.position - 1] == 0) {
          return new String(this.body, var2, (var1 - 1) * 2, StandardCharsets.UTF_16LE);
        } else {
          throw this.error("Unterminated equipment string");
        }
      } else {
        throw this.error("Invalid equipment string length");
      }
    }

    Map<String, Float> floatMap(int var1) {
      this.tag(var1, 52878);
      int var2 = this.count();
      LinkedHashMap var3 = new LinkedHashMap();

      for (int var4 = 0; var4 < var2; var4++) {
        String var5 = this.string();
        float var6 = this.f32();
        if (!Float.isFinite(var6) || var3.put(var5, var6) != null) {
          throw this.error("Invalid status entry");
        }
      }

      return Collections.unmodifiableMap(var3);
    }

    void emptyContainer(int var1, int var2) {
      this.tag(var1, var2);
      if (this.count() != 0) {
        throw this.error("Unsupported nonempty optional Item field");
      }
    }
  }

  private static record Item(
    int start, int end, int flags, int hash, long serial, int stackCount, String grade, float durability, Map<String, Float> status, int tail
  ) {
  }

  public static record ItemView(int itemHash, long serial, int stackCount, String grade, float durability, Map<String, Float> status) {
  }

  public static record Weapon(
    int itemHash,
    long serial,
    int stackCount,
    String grade,
    float durability,
    float maxDurability,
    int enhanceLevel,
    Map<String, Float> status,
    Map<String, Float> enhanceFactors
  ) {
    public Weapon(
      int itemHash,
      long serial,
      int stackCount,
      String grade,
      float durability,
      float maxDurability,
      int enhanceLevel,
      Map<String, Float> status,
      Map<String, Float> enhanceFactors
    ) {
      if (itemHash != 0
        && stackCount >= 0
        && grade != null
        && !grade.isBlank()
        && grade.length() <= 1023
        && grade.indexOf(0) < 0
        && Float.isFinite(durability)
        && !(durability < 0.0F)
        && status != null
        && Float.isFinite(maxDurability)
        && !(maxDurability < 0.0F)
        && enhanceLevel >= 0
        && enhanceFactors != null) {
        LinkedHashMap var11 = new LinkedHashMap();
        status.forEach((var1, var2) -> {
          if (var1 != null && !var1.isBlank() && var1.length() <= 1023 && var1.indexOf(0) < 0 && var2 != null && Float.isFinite(var2)) {
            var11.put(var1, var2);
          } else {
            throw new IllegalArgumentException("Invalid weapon status");
          }
        });
        status = Collections.unmodifiableMap(var11);
        LinkedHashMap var12 = new LinkedHashMap();
        enhanceFactors.forEach((var1, var2) -> {
          if (var1 != null && !var1.isBlank() && var1.length() <= 1023 && var1.indexOf(0) < 0 && var2 != null && Float.isFinite(var2)) {
            var12.put(var1, var2);
          } else {
            throw new IllegalArgumentException("Invalid enhancement factor");
          }
        });
        enhanceFactors = Collections.unmodifiableMap(var12);
        this.itemHash = itemHash;
        this.serial = serial;
        this.stackCount = stackCount;
        this.grade = grade;
        this.durability = durability;
        this.maxDurability = maxDurability;
        this.enhanceLevel = enhanceLevel;
        this.status = status;
        this.enhanceFactors = enhanceFactors;
      } else {
        throw new IllegalArgumentException("Invalid weapon data");
      }
    }

    public Weapon(int var1, long var2, int var4, String var5, float var6, Map<String, Float> var7) {
      this(var1, var2, var4, var5, var6, var6, 0, var7, Map.of());
    }

    public Weapon(int var1, long var2, String var4, float var5, Map<String, Float> var6) {
      this(var1, var2, 1, var4, var5, var6);
    }
  }
}
