/* 【模块职责】读写装备物品、穿戴容器及原生库存元数据。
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

import static org.jfzr.protocol.InventoryItemFields.floatMap;
import static org.jfzr.protocol.InventoryItemFields.parseItem;
import static org.jfzr.protocol.InventoryItemFields.playerMainItem;
import static org.jfzr.protocol.InventoryItemFields.replace;
import static org.jfzr.protocol.InventoryItemFields.setEquipmentMap;
import static org.jfzr.protocol.InventoryItemFields.setEquipmentTrailer;
import static org.jfzr.protocol.InventoryItemFields.string;
import static org.jfzr.protocol.InventoryItemFields.u16;
import static org.jfzr.protocol.InventoryItemFields.u32;
import static org.jfzr.protocol.InventoryItemFields.view;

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
    return new InventoryFieldReader(payload, enhanceLevelOffset(payload, itemEnhanceLevelIndex))
        .u32();
  }

  private static int enhanceLevelOffset(byte[] payload, int enhanceLevelOffsetIndex) {
    InventoryFieldReader cursor = new InventoryFieldReader(payload, enhanceLevelOffsetIndex);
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
      return cursor.offset();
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
    InventoryFieldReader cursor = new InventoryFieldReader(payload, 0);
    cursor.string();
    cursor.string();
    cursor.tag(2768, 14652);
    if (cursor.count() != 4) {
      throw cursor.error("Unexpected PlayerItems group count");
    } else {
      cursor.tag(21346, 14652);
      int currentCount = cursor.count();
      int number = cursor.offset();

      for (int currentNumber : weaponByKey.keySet()) {
        if (currentNumber < 0 || currentNumber >= currentCount) {
          throw cursor.error("Equipped slot exceeds native BASIC array");
        }
      }

      for (int index = 0; index < currentCount; index++) {
        cursor.expectU16(OpcodeHash.hash16("item_" + index));
        cursor.resumeAt(parseItem(payload, cursor.offset(), true).end);
      }

      ByteArrayOutputStream payloadStream = new ByteArrayOutputStream();

      for (int currentIndex = 0; currentIndex < currentCount; currentIndex++) {
        u16(payloadStream, OpcodeHash.hash16("item_" + currentIndex));
        payloadStream.writeBytes(encodeItem((EquipmentCodec.Weapon) weaponByKey.get(currentIndex)));
      }

      return replace(payload, number, cursor.offset(), payloadStream.toByteArray());
    }
  }

  public static byte[] patchSetEquipmentSlots(
      byte[] payload, Map<Integer, EquipmentCodec.Weapon> weaponByKey) {
    InventoryFieldReader cursor = setEquipmentMap(payload);
    int number = cursor.offset();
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
    InventoryFieldReader cursor = new InventoryFieldReader(payload, 0);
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
      InventoryFieldReader cursor = new InventoryFieldReader(payload, 0);
      cursor.string();
      cursor.skip(4);
      int number = cursor.offset();
      cursor.string();
      ByteArrayOutputStream payloadStream = new ByteArrayOutputStream();
      string(payloadStream, inputKey);
      return patchSetEquipmentSlots(
          replace(payload, number, cursor.offset(), payloadStream.toByteArray()), weaponByKey);
    }
  }

  public static byte[] patchSetEquipment(byte[] payload, EquipmentCodec.Weapon inputWeapon) {
    InventoryFieldReader cursor = setEquipmentMap(payload);
    int currentSetEquipmentTrailer = setEquipmentTrailer(payload);
    int number = cursor.offset();
    int currentCount = cursor.count();
    if (currentCount >= 0 && currentCount <= 1) {
      if (currentCount == 1) {
        cursor.tag(29619, 45978);
        if (cursor.u32() != 0) {
          throw cursor.error("Expected main weapon enum key");
        }

        cursor.expectU16(54386);
        int currentNumber = cursor.offset();
        EquipmentCodec.Item item = parseItem(payload, currentNumber, false);
        if (item.tail > currentSetEquipmentTrailer) {
          throw cursor.error("Item overlaps SetEquipment trailer");
        }
      } else if (cursor.offset() != currentSetEquipmentTrailer) {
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
    InventoryFieldReader cursor = setEquipmentMap(payload);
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
      EquipmentCodec.Item item = parseItem(payload, cursor.offset(), currentCount != 1);
      cursor.resumeAt(currentCount == 1 ? currentSetEquipmentTrailer : item.end);
      if (orderedLookup.containsKey(currentU16)) {
        throw cursor.error("Duplicate equipment slot");
      }

      orderedLookup.put(currentU16, view(item));
    }

    if (cursor.offset() != currentSetEquipmentTrailer) {
      throw cursor.error("Item overlaps SetEquipment trailer");
    } else {
      return Collections.unmodifiableMap(orderedLookup);
    }
  }

  public static Map<Integer, EquipmentCodec.ItemView> readPlayerEquipment(byte[] payload) {
    InventoryFieldReader cursor = new InventoryFieldReader(payload, 0);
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
        EquipmentCodec.Item item = parseItem(payload, cursor.offset(), true);
        cursor.resumeAt(item.end);
        if (item.hash != 0) {
          orderedLookup.put(index, view(item));
        }
      }

      return Collections.unmodifiableMap(orderedLookup);
    }
  }

  public static byte[] encodeItem(EquipmentCodec.Weapon item) {
    return InventoryItemFields.encodeItem(item);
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

  static record Item(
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
    public Weapon {
      if (itemHash == 0 || stackCount < 0 || !validName(grade)
          || !Float.isFinite(durability) || durability < 0
          || !Float.isFinite(maxDurability) || maxDurability < 0
          || enhanceLevel < 0 || status == null || enhanceFactors == null) {
        throw new IllegalArgumentException("Invalid weapon data");
      }
      status = orderedValues(status, "Invalid weapon status");
      enhanceFactors = orderedValues(enhanceFactors, "Invalid enhancement factor");
    }

    private static boolean validName(String name) {
      return name != null && !name.isBlank() && name.length() <= 1023 && name.indexOf(0) < 0;
    }

    private static Map<String, Float> orderedValues(Map<String, Float> source, String error) {
      var copy = new LinkedHashMap<String, Float>();
      source.forEach((name, value) -> {
        if (!validName(name) || value == null || !Float.isFinite(value)) {
          throw new IllegalArgumentException(error);
        }
        copy.put(name, value);
      });
      return Collections.unmodifiableMap(copy);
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
