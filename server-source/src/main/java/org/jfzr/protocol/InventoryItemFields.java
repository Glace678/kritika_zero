// 【模块职责】写入或读取自有装备记录，保持基础类型、空装备和已有字段顺序。
// 【上游入口与下游输出】EquipmentCodec 的既有入口调用；输出 ItemView 或供仓库界面读取的字节。
// 【线程模型与不变量】不分配道具序号、不改变原数值；读取器只在单次操作内使用。
// 【安全修改指南（供人类与轻量 AI 阅读）】对照相同自有装备的序号、强化、耐久及可选数值，保留完全相同的输出。

package org.jfzr.protocol;

import java.io.ByteArrayOutputStream;
import java.nio.charset.StandardCharsets;
import java.util.Map;
import java.util.Set;

final class InventoryItemFields {
  private InventoryItemFields() {}

  static EquipmentCodec.ItemView view(EquipmentCodec.Item item) {
    return item.hash() == 0
        ? null
        : new EquipmentCodec.ItemView(
            item.hash(), item.serial(), item.stackCount(), item.grade(), item.durability(), item.status());
  }

  static int playerMainItem(byte[] payload) {
    InventoryFieldReader cursor = new InventoryFieldReader(payload, 0);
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
        return cursor.offset();
      }
    }
  }

  static InventoryFieldReader setEquipmentMap(byte[] payload) {
    InventoryFieldReader cursor = new InventoryFieldReader(payload, 0);
    cursor.string();
    cursor.skip(4);
    if (!Set.of("INVALIDATE", "EQUIP", "UNEQUIP").contains(cursor.string())) {
      throw cursor.error("Unsupported equipment change type");
    } else {
      cursor.tag(61345, 52878);
      return cursor;
    }
  }

  static int setEquipmentTrailer(byte[] payload) {
    if (payload != null && payload.length >= 24) {
      int number = payload.length - 24;
      InventoryFieldReader cursor = new InventoryFieldReader(payload, number);
      cursor.emptyContainer(22244, 52878);
      cursor.emptyContainer(35485, 52878);
      cursor.emptyContainer(33066, 14652);
      return number;
    } else {
      throw new IllegalArgumentException("Truncated SetEquipment trailer");
    }
  }

  static EquipmentCodec.Item parseItem(
      byte[] payload, int inputBody, boolean inputPosition) {
    InventoryFieldReader cursor = new InventoryFieldReader(payload, inputBody);
    cursor.expectU16(24720);
    int currentU16 = cursor.u16();
    int currentU32 = cursor.u32();
    if (currentU32 == 0) {
      return new EquipmentCodec.Item(
          inputBody, cursor.offset(), currentU16, 0, 0L, 0, null, 0.0F, Map.of(), cursor.offset());
    }
    long currentU64 = cursor.u64();
    int localU32 = cursor.u32();
    String currentString = cursor.string();
    float currentF32 = cursor.f32();
    Map lookup = cursor.floatMap(64627);
    int number = cursor.offset();
    if (inputPosition) {
      if (currentU16 != 0) {
        throw cursor.error("Unsupported optional PlayerItems fields");
      }
      readPlayerItemTrailer(cursor);
    }
    return new EquipmentCodec.Item(
        inputBody,
        inputPosition ? cursor.offset() : payload.length,
        currentU16,
        currentU32,
        currentU64,
        localU32,
        currentString,
        currentF32,
        lookup,
        number);
  }

  private static void readPlayerItemTrailer(InventoryFieldReader cursor) {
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

  static byte[] encodeItem(EquipmentCodec.Weapon inputWeapon) {
    ByteArrayOutputStream payloadStream = new ByteArrayOutputStream();
    u16(payloadStream, 24720);
    if (inputWeapon == null) {
      u16(payloadStream, 0);
      u32(payloadStream, 0);
      return payloadStream.toByteArray();
    } else {
      u16(payloadStream, 0);
      u32(payloadStream, inputWeapon.itemHash());
      u32(payloadStream, (int) inputWeapon.serial());
      u32(payloadStream, (int) (inputWeapon.serial() >>> 32));
      u32(payloadStream, inputWeapon.stackCount());
      string(payloadStream, inputWeapon.grade());
      u32(payloadStream, Float.floatToIntBits(inputWeapon.durability()));
      floatMap(payloadStream, 64627, inputWeapon.status());
      floatMap(payloadStream, 57430, inputWeapon.enhanceFactors());
      empty(payloadStream, 35605, 14652);
      empty(payloadStream, 10973, 52878);
      empty(payloadStream, 25700, 14652);
      empty(payloadStream, 51167, 14652);
      u32(payloadStream, inputWeapon.enhanceLevel());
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
      u32(payloadStream, Float.floatToIntBits(inputWeapon.maxDurability()));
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

  static void floatMap(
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

  static byte[] replace(
      byte[] payload, int inputBody, int inputPosition, byte[] inputPayload) {
    ByteArrayOutputStream payloadStream =
        new ByteArrayOutputStream(
            payload.length - (inputPosition - inputBody) + inputPayload.length);
    payloadStream.write(payload, 0, inputBody);
    payloadStream.writeBytes(inputPayload);
    payloadStream.write(payload, inputPosition, payload.length - inputPosition);
    return payloadStream.toByteArray();
  }

  static void u16(ByteArrayOutputStream payloadStream, int inputBody) {
    payloadStream.write(inputBody & 0xFF);
    payloadStream.write(inputBody >>> 8 & 0xFF);
  }

  static void u32(ByteArrayOutputStream payloadStream, int inputBody) {
    u16(payloadStream, inputBody);
    u16(payloadStream, inputBody >>> 16);
  }

  static void string(ByteArrayOutputStream payloadStream, String inputBody) {
    u16(payloadStream, inputBody.length() + 1);
    payloadStream.writeBytes(inputBody.getBytes(StandardCharsets.UTF_16LE));
    u16(payloadStream, 0);
  }
}
