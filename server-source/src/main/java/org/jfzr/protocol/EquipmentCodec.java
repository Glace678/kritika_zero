/*
 * 【模块职责】读写装备物品、穿戴容器及原生库存元数据。
 * 【上游入口与下游输出】StageSettlementSync 与 MonsterLootSync 复用 Weapon/ItemView；EquipmentSync 改写装备投影。
 * 【线程模型与不变量】每次只编解码传入包；保持物品序号高低位和模板 ID，不能重新绑定物品。
 * 【安全修改指南（供人类与轻量 AI 阅读）】改物品字段先跑 RecoveryRegression，再跑 zenith_native_journey.py 拾取检查。
 */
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

  private EquipmentCodec() {}

  public static byte[] patchInventoryMetadata(
      byte[] payload,
      String patchInventoryMetadataKey,
      Float floatValue,
      Map<String, Float> lookup) {
    EquipmentCodec.Item item = parseItem(payload, 6, false);
    if (item.hash == 0) {
      return payload;
    } else {
      ByteArrayOutputStream payloadStream = new ByteArrayOutputStream();
      payloadStream.write(payload, 6, 20);
      string(
          payloadStream,
          patchInventoryMetadataKey == null ? item.grade : patchInventoryMetadataKey);
      u32(payloadStream, Float.floatToIntBits(floatValue == null ? item.durability : floatValue));
      floatMap(payloadStream, 64627, lookup == null ? item.status : lookup);
      return replace(payload, 6, item.tail, payloadStream.toByteArray());
    }
  }

  public static EquipmentCodec.ItemView readInventoryItem(byte[] payload) {
    return view(parseItem(payload, 6, false));
  }

  public static byte[] patchInventoryEnhanceLevel(
      byte[] payload, int patchInventoryEnhanceLevelIndex) {
    if (patchInventoryEnhanceLevelIndex < 0) {
      throw new IllegalArgumentException("Negative inventory enhancement level");
    } else {
      int currentEnhanceLevelOffset = enhanceLevelOffset(payload, 6);
      byte[] clone = (byte[]) payload.clone();

      for (int index = 0; index < 4; index++) {
        clone[currentEnhanceLevelOffset + index] =
            (byte) (patchInventoryEnhanceLevelIndex >>> 8 * index);
      }

      return clone;
    }
  }

  public static int itemEnhanceLevel(byte[] payload, int itemEnhanceLevelIndex) {
    return new EquipmentCodec.Cursor(payload, enhanceLevelOffset(payload, itemEnhanceLevelIndex))
        .u32();
  }

  private static int enhanceLevelOffset(byte[] payload, int enhanceLevelOffsetIndex) {
    EquipmentCodec.Cursor cursor = new EquipmentCodec.Cursor(payload, enhanceLevelOffsetIndex);
    cursor.expectU16(24720);
    cursor.skip(2);
    if (cursor.u32() == 0) {
      throw cursor.error("Empty Item has no enhancement level");
    } else {
      cursor.skip(12);
      cursor.string();
      cursor.skip(4);
      cursor.floatMap(64627);
      cursor.floatMap(57430);
      cursor.emptyContainer(35605, 14652);
      cursor.emptyContainer(10973, 52878);
      cursor.emptyContainer(25700, 14652);
      cursor.emptyContainer(51167, 14652);
      return cursor.position;
    }
  }

  public static byte[] patchPlayerItems(byte[] payload, EquipmentCodec.Weapon inputWeapon) {
    int currentPlayerMainItem = playerMainItem(payload);
    EquipmentCodec.Item item = parseItem(payload, currentPlayerMainItem, true);
    byte[] currentEncodeItem = encodeItem(inputWeapon);
    return replace(payload, currentPlayerMainItem, item.end, currentEncodeItem);
  }

  public static byte[] patchPlayerEquipment(
      byte[] payload, Map<Integer, EquipmentCodec.Weapon> weaponByKey) {
    EquipmentCodec.Cursor cursor = new EquipmentCodec.Cursor(payload, 0);
    cursor.string();
    cursor.string();
    cursor.tag(2768, 14652);
    if (cursor.count() != 4) {
      throw cursor.error("Unexpected PlayerItems group count");
    } else {
      cursor.tag(21346, 14652);
      int currentCount = cursor.count();
      int number = cursor.position;

      for (int currentNumber : weaponByKey.keySet()) {
        if (currentNumber < 0 || currentNumber >= currentCount) {
          throw cursor.error("Equipped slot exceeds native BASIC array");
        }
      }

      for (int index = 0; index < currentCount; index++) {
        cursor.expectU16(OpcodeHash.hash16("item_" + index));
        cursor.position = parseItem(payload, cursor.position, true).end;
      }

      ByteArrayOutputStream payloadStream = new ByteArrayOutputStream();

      for (int currentIndex = 0; currentIndex < currentCount; currentIndex++) {
        u16(payloadStream, OpcodeHash.hash16("item_" + currentIndex));
        payloadStream.writeBytes(encodeItem((EquipmentCodec.Weapon) weaponByKey.get(currentIndex)));
      }

      return replace(payload, number, cursor.position, payloadStream.toByteArray());
    }
  }

  public static byte[] patchSetEquipmentSlots(
      byte[] payload, Map<Integer, EquipmentCodec.Weapon> weaponByKey) {
    EquipmentCodec.Cursor cursor = setEquipmentMap(payload);
    int number = cursor.position;
    int currentSetEquipmentTrailer = setEquipmentTrailer(payload);
    cursor.count();
    ByteArrayOutputStream payloadStream = new ByteArrayOutputStream();
    payloadStream.write(payload, 0, number);
    u32(payloadStream, weaponByKey.size());
    int currentNumber = 0;

    for (Entry currentEntry :
        (java.lang.Iterable<Entry>) (java.lang.Iterable<?>) (new TreeMap(weaponByKey).entrySet())) {
      if ((Integer) currentEntry.getKey() < 0 || (Integer) currentEntry.getKey() > 65535) {
        throw new IllegalArgumentException("Invalid equipment slot");
      }

      u16(payloadStream, OpcodeHash.hash16("item_first_" + currentNumber));
      u16(payloadStream, 45978);
      u16(payloadStream, 0);
      u16(payloadStream, (Integer) currentEntry.getKey());
      u16(payloadStream, OpcodeHash.hash16("item_second_" + currentNumber++));
      payloadStream.writeBytes(encodeItem((EquipmentCodec.Weapon) currentEntry.getValue()));
    }

    payloadStream.write(
        payload, currentSetEquipmentTrailer, payload.length - currentSetEquipmentTrailer);
    return payloadStream.toByteArray();
  }

  public static String equipmentChangeType(byte[] payload) {
    EquipmentCodec.Cursor cursor = new EquipmentCodec.Cursor(payload, 0);
    cursor.string();
    cursor.skip(4);
    return cursor.string();
  }

  public static byte[] equipmentChange(
      byte[] payload, String inputKey, Map<Integer, EquipmentCodec.Weapon> weaponByKey) {
    if (!inputKey.equals("EQUIP")
        && !inputKey.equals("UNEQUIP")
        && !inputKey.equals("INVALIDATE")) {
      throw new IllegalArgumentException("Unsupported equipment change");
    } else {
      EquipmentCodec.Cursor cursor = new EquipmentCodec.Cursor(payload, 0);
      cursor.string();
      cursor.skip(4);
      int number = cursor.position;
      cursor.string();
      ByteArrayOutputStream payloadStream = new ByteArrayOutputStream();
      string(payloadStream, inputKey);
      return patchSetEquipmentSlots(
          replace(payload, number, cursor.position, payloadStream.toByteArray()), weaponByKey);
    }
  }

  public static byte[] patchSetEquipment(byte[] payload, EquipmentCodec.Weapon inputWeapon) {
    EquipmentCodec.Cursor cursor = setEquipmentMap(payload);
    int currentSetEquipmentTrailer = setEquipmentTrailer(payload);
    int number = cursor.position;
    int currentCount = cursor.count();
    if (currentCount >= 0 && currentCount <= 1) {
      if (currentCount == 1) {
        cursor.tag(29619, 45978);
        if (cursor.u32() != 0) {
          throw cursor.error("Expected main weapon enum key");
        }

        cursor.expectU16(54386);
        int currentNumber = cursor.position;
        EquipmentCodec.Item item = parseItem(payload, currentNumber, false);
        if (item.tail > currentSetEquipmentTrailer) {
          throw cursor.error("Item overlaps SetEquipment trailer");
        }
      } else if (cursor.position != currentSetEquipmentTrailer) {
        throw cursor.error("Unexpected data in empty equipment map");
      }

      ByteArrayOutputStream payloadStream = new ByteArrayOutputStream(payload.length + 128);
      payloadStream.write(payload, 0, number);
      u32(payloadStream, inputWeapon == null ? 0 : 1);
      if (inputWeapon != null) {
        u16(payloadStream, 29619);
        u16(payloadStream, 45978);
        u32(payloadStream, 0);
        u16(payloadStream, 54386);
        payloadStream.writeBytes(encodeItem(inputWeapon));
      }

      payloadStream.write(
          payload, currentSetEquipmentTrailer, payload.length - currentSetEquipmentTrailer);
      return payloadStream.toByteArray();
    } else {
      throw cursor.error("Unsupported multi-slot SetEquipment template");
    }
  }

  public static EquipmentCodec.ItemView readPlayerMainWeapon(byte[] payload) {
    return view(parseItem(payload, playerMainItem(payload), true));
  }

  public static EquipmentCodec.ItemView readSetEquipmentMainWeapon(byte[] payload) {
    return readSetEquipmentItems(payload).get(0);
  }

  public static Map<Integer, EquipmentCodec.ItemView> readSetEquipmentItems(byte[] payload) {
    EquipmentCodec.Cursor cursor = setEquipmentMap(payload);
    int currentSetEquipmentTrailer = setEquipmentTrailer(payload);
    int currentCount = cursor.count();
    LinkedHashMap orderedLookup = new LinkedHashMap();

    for (int index = 0; index < currentCount; index++) {
      cursor.tag(OpcodeHash.hash16("item_first_" + index), 45978);
      if (cursor.u16() != 0) {
        throw cursor.error("Unsupported equipment tab");
      }

      int currentU16 = cursor.u16();
      cursor.expectU16(OpcodeHash.hash16("item_second_" + index));
      EquipmentCodec.Item item = parseItem(payload, cursor.position, currentCount != 1);
      cursor.position = currentCount == 1 ? currentSetEquipmentTrailer : item.end;
      if (orderedLookup.containsKey(currentU16)) {
        throw cursor.error("Duplicate equipment slot");
      }

      orderedLookup.put(currentU16, view(item));
    }

    if (cursor.position != currentSetEquipmentTrailer) {
      throw cursor.error("Item overlaps SetEquipment trailer");
    } else {
      return Collections.unmodifiableMap(orderedLookup);
    }
  }

  public static Map<Integer, EquipmentCodec.ItemView> readPlayerEquipment(byte[] payload) {
    EquipmentCodec.Cursor cursor = new EquipmentCodec.Cursor(payload, 0);
    cursor.string();
    cursor.string();
    cursor.tag(2768, 14652);
    if (cursor.count() != 4) {
      throw cursor.error("Unexpected PlayerItems group count");
    } else {
      cursor.tag(21346, 14652);
      int currentCount = cursor.count();
      LinkedHashMap orderedLookup = new LinkedHashMap();

      for (int index = 0; index < currentCount; index++) {
        cursor.expectU16(OpcodeHash.hash16("item_" + index));
        EquipmentCodec.Item item = parseItem(payload, cursor.position, true);
        cursor.position = item.end;
        if (item.hash != 0) {
          orderedLookup.put(index, view(item));
        }
      }

      return Collections.unmodifiableMap(orderedLookup);
    }
  }

  private static EquipmentCodec.ItemView view(EquipmentCodec.Item item) {
    return item.hash == 0
        ? null
        : new EquipmentCodec.ItemView(
            item.hash, item.serial, item.stackCount, item.grade, item.durability, item.status);
  }

  private static int playerMainItem(byte[] payload) {
    EquipmentCodec.Cursor cursor = new EquipmentCodec.Cursor(payload, 0);
    cursor.string();
    cursor.string();
    cursor.tag(2768, 14652);
    if (cursor.count() != 4) {
      throw cursor.error("Unexpected PlayerItems group count");
    } else {
      cursor.tag(21346, 14652);
      if (cursor.count() < 1) {
        throw cursor.error("PlayerItems has no main weapon field");
      } else {
        cursor.expectU16(21346);
        return cursor.position;
      }
    }
  }

  private static EquipmentCodec.Cursor setEquipmentMap(byte[] payload) {
    EquipmentCodec.Cursor cursor = new EquipmentCodec.Cursor(payload, 0);
    cursor.string();
    cursor.skip(4);
    if (!Set.of("INVALIDATE", "EQUIP", "UNEQUIP").contains(cursor.string())) {
      throw cursor.error("Unsupported equipment change type");
    } else {
      cursor.tag(61345, 52878);
      return cursor;
    }
  }

  private static int setEquipmentTrailer(byte[] payload) {
    if (payload != null && payload.length >= 24) {
      int number = payload.length - 24;
      EquipmentCodec.Cursor cursor = new EquipmentCodec.Cursor(payload, number);
      cursor.emptyContainer(22244, 52878);
      cursor.emptyContainer(35485, 52878);
      cursor.emptyContainer(33066, 14652);
      return number;
    } else {
      throw new IllegalArgumentException("Truncated SetEquipment trailer");
    }
  }

  private static EquipmentCodec.Item parseItem(
      byte[] payload, int inputBody, boolean inputPosition) {
    EquipmentCodec.Cursor cursor = new EquipmentCodec.Cursor(payload, inputBody);
    cursor.expectU16(24720);
    int currentU16 = cursor.u16();
    int currentU32 = cursor.u32();
    if (currentU32 == 0) {
      return new EquipmentCodec.Item(
          inputBody, cursor.position, currentU16, 0, 0L, 0, null, 0.0F, Map.of(), cursor.position);
    }
    long currentU64 = cursor.u64();
    int localU32 = cursor.u32();
    String currentString = cursor.string();
    float currentF32 = cursor.f32();
    Map lookup = cursor.floatMap(64627);
    int number = cursor.position;
    if (inputPosition) {
      if (currentU16 != 0) {
        throw cursor.error("Unsupported optional PlayerItems fields");
      }
      readPlayerItemTrailer(cursor);
    }
    return new EquipmentCodec.Item(
        inputBody,
        inputPosition ? cursor.position : payload.length,
        currentU16,
        currentU32,
        currentU64,
        localU32,
        currentString,
        currentF32,
        lookup,
        number);
  }

  private static void readPlayerItemTrailer(Cursor cursor) {
    cursor.floatMap(57430);
    cursor.emptyContainer(35605, 14652);
    cursor.emptyContainer(10973, 52878);
    cursor.emptyContainer(25700, 14652);
    cursor.emptyContainer(51167, 14652);
    cursor.skip(4);
    cursor.emptyContainer(43268, 14652);
    cursor.emptyContainer(48452, 14652);
    cursor.emptyContainer(58331, 52878);
    cursor.skip(9);
    cursor.tag(26014, 30425);
    cursor.skip(8);
    cursor.string();
    cursor.string();
    cursor.tag(38558, 30425);
    cursor.skip(8);
    cursor.skip(1);
    cursor.string();
    cursor.string();
    cursor.emptyContainer(48823, 52878);
    cursor.skip(5);
    cursor.string();
  }

  public static byte[] encodeItem(EquipmentCodec.Weapon inputWeapon) {
    ByteArrayOutputStream payloadStream = new ByteArrayOutputStream();
    u16(payloadStream, 24720);
    if (inputWeapon == null) {
      u16(payloadStream, 0);
      u32(payloadStream, 0);
      return payloadStream.toByteArray();
    } else {
      u16(payloadStream, 0);
      u32(payloadStream, inputWeapon.itemHash);
      u32(payloadStream, (int) inputWeapon.serial);
      u32(payloadStream, (int) (inputWeapon.serial >>> 32));
      u32(payloadStream, inputWeapon.stackCount);
      string(payloadStream, inputWeapon.grade);
      u32(payloadStream, Float.floatToIntBits(inputWeapon.durability));
      floatMap(payloadStream, 64627, inputWeapon.status);
      floatMap(payloadStream, 57430, inputWeapon.enhanceFactors);
      empty(payloadStream, 35605, 14652);
      empty(payloadStream, 10973, 52878);
      empty(payloadStream, 25700, 14652);
      empty(payloadStream, 51167, 14652);
      u32(payloadStream, inputWeapon.enhanceLevel);
      empty(payloadStream, 43268, 14652);
      empty(payloadStream, 48452, 14652);
      empty(payloadStream, 58331, 52878);
      payloadStream.write(0);
      payloadStream.write(0);
      payloadStream.write(0);
      payloadStream.write(1);
      u32(payloadStream, 0);
      payloadStream.write(0);
      dateTime(payloadStream, 26014, 15778454400000000L);
      string(payloadStream, "");
      string(payloadStream, "UNDEFINED");
      dateTime(payloadStream, 38558, 271389657600000000L);
      payloadStream.write(0);
      string(payloadStream, "");
      string(payloadStream, "");
      empty(payloadStream, 48823, 52878);
      u32(payloadStream, Float.floatToIntBits(inputWeapon.maxDurability));
      payloadStream.write(0);
      string(payloadStream, "NONE");
      return payloadStream.toByteArray();
    }
  }

  private static void empty(ByteArrayOutputStream payloadStream, int inputBody, int inputPosition) {
    u16(payloadStream, inputBody);
    u16(payloadStream, inputPosition);
    u32(payloadStream, 0);
  }

  private static void floatMap(
      ByteArrayOutputStream payloadStream, int inputBody, Map<String, Float> inputPosition) {
    u16(payloadStream, inputBody);
    u16(payloadStream, 52878);
    u32(payloadStream, inputPosition.size());
    inputPosition.forEach(
        (floatMapKey, floatValue) -> {
          string(payloadStream, floatMapKey);
          u32(payloadStream, Float.floatToIntBits(floatValue));
        });
  }

  private static void dateTime(
      ByteArrayOutputStream payloadStream, int inputBody, long inputPosition) {
    u16(payloadStream, inputBody);
    u16(payloadStream, 30425);
    u32(payloadStream, (int) inputPosition);
    u32(payloadStream, (int) (inputPosition >>> 32));
  }

  private static byte[] replace(
      byte[] payload, int inputBody, int inputPosition, byte[] inputPayload) {
    ByteArrayOutputStream payloadStream =
        new ByteArrayOutputStream(
            payload.length - (inputPosition - inputBody) + inputPayload.length);
    payloadStream.write(payload, 0, inputBody);
    payloadStream.writeBytes(inputPayload);
    payloadStream.write(payload, inputPosition, payload.length - inputPosition);
    return payloadStream.toByteArray();
  }

  private static void u16(ByteArrayOutputStream payloadStream, int inputBody) {
    payloadStream.write(inputBody & 0xFF);
    payloadStream.write(inputBody >>> 8 & 0xFF);
  }

  private static void u32(ByteArrayOutputStream payloadStream, int inputBody) {
    u16(payloadStream, inputBody);
    u16(payloadStream, inputBody >>> 16);
  }

  private static void string(ByteArrayOutputStream payloadStream, String inputBody) {
    u16(payloadStream, inputBody.length() + 1);
    payloadStream.writeBytes(inputBody.getBytes(StandardCharsets.UTF_16LE));
    u16(payloadStream, 0);
  }

  public static byte[] rewriteItemStatus(byte[] payload, Map<String, Float> inputBody) {
    if (payload == null || inputBody == null || inputBody.isEmpty()) {
      return payload;
    }
    int number = -1;

    for (int index = 0; index + 8 <= payload.length; index++) {
      if ((payload[index] & 255) == 115
          && (payload[index + 1] & 255) == 252
          && (payload[index + 2] & 255) == 142
          && (payload[index + 3] & 255) == 206) {
        number = index;
        break;
      }
    }

    if (number < 0) {
      return payload;
    }
    byte[] clone = (byte[]) payload.clone();
    int currentIndex =
        clone[number + 4] & 255
            | (clone[number + 5] & 255) << 8
            | (clone[number + 6] & 255) << 16
            | (clone[number + 7] & 255) << 24;
    int localIndex = number + 8;

    for (int index2 = 0; index2 < currentIndex && localIndex + 2 <= clone.length; index2++) {
      int currentNumber = clone[localIndex] & 255 | (clone[localIndex + 1] & 255) << 8;
      int localNumber = localIndex + 2 + currentNumber * 2;
      int number2 = localNumber;
      if (currentNumber <= 0 || localNumber + 4 > clone.length) {
        break;
      }

      String text = new String(clone, localIndex + 2, currentNumber * 2, StandardCharsets.UTF_16LE);
      if (text.endsWith("\u0000")) {
        text = text.substring(0, text.length() - 1);
      }

      Float floatValue = (Float) inputBody.get(text);
      if (floatValue != null) {
        int floatToRawIntBits = Float.floatToRawIntBits(floatValue);

        for (int index3 = 0; index3 < 4; index3++) {
          clone[number2 + index3] = (byte) (floatToRawIntBits >>> 8 * index3 & 0xFF);
        }

        log.info("[Equipment] 0xBBF5 主武器属性 {} 改写为 {}（官方模板值已覆盖）", text, floatValue);
      }

      localIndex = number2 + 4;
    }

    return clone;
  }

  private static final class Cursor {
    private final byte[] body;
    private int position;

    Cursor(byte[] inputBody, int inputPosition) {
      if (inputBody == null) {
        throw new IllegalArgumentException("Missing equipment body");
      } else {
        this.body = inputBody;
        this.position = inputPosition;
      }
    }

    IllegalArgumentException error(String errorKey) {
      return new IllegalArgumentException(errorKey + " at byte " + this.position);
    }

    void skip(int skipIndex) {
      if (skipIndex >= 0 && this.position >= 0 && skipIndex <= this.body.length - this.position) {
        this.position += skipIndex;
      } else {
        throw this.error("Truncated equipment body");
      }
    }

    int u16() {
      int number = this.position;
      this.skip(2);
      return this.body[number] & 0xFF | (this.body[number + 1] & 0xFF) << 8;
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
      int currentU32 = this.u32();
      if (currentU32 >= 0 && currentU32 <= 4096) {
        return currentU32;
      } else {
        throw this.error("Invalid container count");
      }
    }

    void expectU16(int expectU16Index) {
      if (this.u16() != expectU16Index) {
        throw this.error("Unexpected equipment tag " + Integer.toHexString(expectU16Index));
      }
    }

    void tag(int tagIndex, int inputTagIndex) {
      this.expectU16(tagIndex);
      this.expectU16(inputTagIndex);
    }

    String string() {
      int currentU16 = this.u16();
      if (currentU16 >= 1 && currentU16 <= 1024) {
        int number = this.position;
        this.skip(currentU16 * 2);
        if (this.body[this.position - 2] == 0 && this.body[this.position - 1] == 0) {
          return new String(this.body, number, (currentU16 - 1) * 2, StandardCharsets.UTF_16LE);
        } else {
          throw this.error("Unterminated equipment string");
        }
      } else {
        throw this.error("Invalid equipment string length");
      }
    }

    Map<String, Float> floatMap(int floatMapIndex) {
      this.tag(floatMapIndex, 52878);
      int currentCount = this.count();
      LinkedHashMap orderedLookup = new LinkedHashMap();

      for (int index = 0; index < currentCount; index++) {
        String currentString = this.string();
        float currentF32 = this.f32();
        if (!Float.isFinite(currentF32) || orderedLookup.put(currentString, currentF32) != null) {
          throw this.error("Invalid status entry");
        }
      }

      return Collections.unmodifiableMap(orderedLookup);
    }

    void emptyContainer(int emptyContainerIndex, int inputEmptyContainerIndex) {
      this.tag(emptyContainerIndex, inputEmptyContainerIndex);
      if (this.count() != 0) {
        throw this.error("Unsupported nonempty optional Item field");
      }
    }
  }

  private static record Item(
      int start,
      int end,
      int flags,
      int hash,
      long serial,
      int stackCount,
      String grade,
      float durability,
      Map<String, Float> status,
      int tail) {}

  public static record ItemView(
      int itemHash,
      long serial,
      int stackCount,
      String grade,
      float durability,
      Map<String, Float> status) {}

  public static record Weapon(
      int itemHash,
      long serial,
      int stackCount,
      String grade,
      float durability,
      float maxDurability,
      int enhanceLevel,
      Map<String, Float> status,
      Map<String, Float> enhanceFactors) {
    public Weapon(
        int itemHash,
        long serial,
        int stackCount,
        String grade,
        float durability,
        float maxDurability,
        int enhanceLevel,
        Map<String, Float> status,
        Map<String, Float> enhanceFactors) {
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
        LinkedHashMap orderedLookup = new LinkedHashMap();
        status.forEach(
            (text, floatValue) -> {
              if (text != null
                  && !text.isBlank()
                  && text.length() <= 1023
                  && text.indexOf(0) < 0
                  && floatValue != null
                  && Float.isFinite(floatValue)) {
                orderedLookup.put(text, floatValue);
              } else {
                throw new IllegalArgumentException("Invalid weapon status");
              }
            });
        status = Collections.unmodifiableMap(orderedLookup);
        LinkedHashMap currentOrderedLookup = new LinkedHashMap();
        enhanceFactors.forEach(
            (inputText, inputFloatValue) -> {
              if (inputText != null
                  && !inputText.isBlank()
                  && inputText.length() <= 1023
                  && inputText.indexOf(0) < 0
                  && inputFloatValue != null
                  && Float.isFinite(inputFloatValue)) {
                currentOrderedLookup.put(inputText, inputFloatValue);
              } else {
                throw new IllegalArgumentException("Invalid enhancement factor");
              }
            });
        enhanceFactors = Collections.unmodifiableMap(currentOrderedLookup);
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

    public Weapon(
        int number,
        long identifier,
        int inputNumber,
        String text,
        float amount,
        Map<String, Float> lookup) {
      this(number, identifier, inputNumber, text, amount, amount, 0, lookup, Map.of());
    }

    public Weapon(
        int number, long identifier, String text, float amount, Map<String, Float> lookup) {
      this(number, identifier, 1, text, amount, lookup);
    }
  }
}
