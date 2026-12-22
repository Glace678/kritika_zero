/* 【模块职责】把装备位置和物品数据组装成完整装备容器。
 * 【上游入口与下游输出】GameHandler 请求角色装备时调用；另支持从已有回包抽出装备容器。
 * 【线程模型与不变量】每包独立生成；位置保留种类、页签、槽位和原序号，不能混同物品定义 ID。
 * 【安全修改指南（供人类与轻量 AI 阅读）】改容器后跑 p4_feature_completion_e2e.py 的角色装备与穿戴对照。
 */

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

  private EquipmentBuilder() {}

  public static byte[] build(
      String buildKey, String inputBuildKey, EquipmentSnapshot equipmentSnapshot) {
    ArrayList entries = new ArrayList();

    for (EquipmentSnapshot.Item item : equipmentSnapshot.items()) {
      entries.add(
          new EquipmentBuilder.Location(
              1, 0, equipmentSnapshot.slotIndex(item.slot()), item.serial()));
    }

    return buildLocations(buildKey, inputBuildKey, entries);
  }

  public static byte[] buildLocations(
      String locationsKey, String inputLocationsKey, List<EquipmentBuilder.Location> locationList) {
    if (locationsKey != null && inputLocationsKey != null && locationList != null) {
      ByteArrayOutputStream payloadStream = new ByteArrayOutputStream();
      writeWstr(payloadStream, locationsKey);
      writeWstr(payloadStream, inputLocationsKey);
      writeU16(payloadStream, 16780);
      writeU16(payloadStream, 52878);
      writeU32(payloadStream, locationList.size());
      HashSet members = new HashSet();

      for (int index = 0; index < locationList.size(); index++) {
        EquipmentBuilder.Location currentLocation =
            (EquipmentBuilder.Location) locationList.get(index);
        if (currentLocation.kind() < 0
            || currentLocation.tab() < 0
            || currentLocation.slotIndex() < 0
            || !members.add(
                currentLocation.kind()
                    + ":"
                    + currentLocation.tab()
                    + ":"
                    + currentLocation.slotIndex())) {
          throw new IllegalArgumentException("Invalid or duplicate equipment location");
        }

        writeU16(payloadStream, OpcodeHash.hash16("item_first_" + index));
        writeU16(payloadStream, 45978);
        writeU32(payloadStream, currentLocation.kind());
        writeU16(payloadStream, 22612);
        writeU16(payloadStream, 45978);
        writeU32(payloadStream, currentLocation.tab());
        writeU32(payloadStream, currentLocation.slotIndex());
        writeU32(payloadStream, (int) currentLocation.serial());
        writeU32(payloadStream, (int) (currentLocation.serial() >>> 32));
      }

      return payloadStream.toByteArray();
    } else {
      throw new IllegalArgumentException("Missing location data");
    }
  }

  private static void writeU16(ByteArrayOutputStream payloadStream, int offset) {
    payloadStream.write(offset & 0xFF);
    payloadStream.write(offset >>> 8 & 0xFF);
  }

  private static int wstrLen(byte[] payload, int wstrLenIndex) {
    int number = payload[wstrLenIndex] & 255 | (payload[wstrLenIndex + 1] & 255) << 8;
    return 2 + number * 2;
  }

  public static int parseCount(byte[] payload) {
    try {
      int currentWstrLen = wstrLen(payload, 0);
      currentWstrLen += wstrLen(payload, currentWstrLen);
      return payload[currentWstrLen + 4] & 0xFF
          | (payload[currentWstrLen + 5] & 0xFF) << 8
          | (payload[currentWstrLen + 6] & 0xFF) << 16
          | (payload[currentWstrLen + 7] & 0xFF) << 24;
    } catch (RuntimeException runtimeException) {
      log.warn("[0xDD48] \u89e3\u6790\u4ef6\u6570\u5931\u8d25: {}", runtimeException.toString());
      return 0;
    }
  }

  public static byte[] build(
      byte[] payload, String buildKey, String inputBuildKey, String localBuildKey) {
    if (payload == null || buildKey == null || inputBuildKey == null) {
      return null;
    }
    List<Integer> entries = parseEquipmentLocationIds(localBuildKey);
    if (entries.isEmpty()) {
      return null;
    }
    ByteArrayOutputStream payloadStream = new ByteArrayOutputStream(64 + entries.size() * 28);
    writeWstr(payloadStream, buildKey);
    writeWstr(payloadStream, inputBuildKey);
    payloadStream.write(140);
    payloadStream.write(65);
    payloadStream.write(142);
    payloadStream.write(206);
    writeU32(payloadStream, entries.size());

    for (int index = 0; index < entries.size(); index++) {
      payloadStream.write(179 + index);
      payloadStream.write(115);
      payloadStream.write(154);
      payloadStream.write(179);
      writeU32(payloadStream, 1);
      payloadStream.write(84);
      payloadStream.write(88);
      payloadStream.write(154);
      payloadStream.write(179);
      writeU32(payloadStream, 0);
      writeU32(payloadStream, index);
      writeU32(payloadStream, entries.get(index));
      writeU32(payloadStream, 0);
    }

    byte[] toByteArray = payloadStream.toByteArray();
    log.info(
        "[0xDD48] \u81ea\u5efa ItemLocations: account={} name={} count={} ids={} \u2192 {}B",
        new Object[] {buildKey, inputBuildKey, entries.size(), entries, toByteArray.length});
    return toByteArray;
  }

  private static List<Integer> parseEquipmentLocationIds(String localBuildKey) {
    List<Integer> entries = new ArrayList<>();
    if (localBuildKey == null || localBuildKey.isBlank()) {
      return entries;
    }
    int skipped = 0;
    for (String text : localBuildKey.split(",")) {
      String currentText = text.trim();
      if (currentText.isEmpty()) {
        continue;
      }
      try {
        entries.add(Integer.parseInt(currentText));
      } catch (NumberFormatException invalidLocation) {
        skipped++;
      }
    }
    if (skipped > 0) {
      log.warn("Ignored {} malformed equipment locations in optional list", skipped);
    }
    return entries;
  }

  private static void writeU32(ByteArrayOutputStream payloadStream, int offset) {
    payloadStream.write(offset & 0xFF);
    payloadStream.write(offset >>> 8 & 0xFF);
    payloadStream.write(offset >>> 16 & 0xFF);
    payloadStream.write(offset >>> 24 & 0xFF);
  }

  static int resolveRealItemRowId(int realItemRowIdIndex) {
    switch (realItemRowIdIndex) {
      case 336922:
        return 76463;
      case 337028:
        return 76462;
      case 337029:
        return 76471;
      case 337124:
        return 76468;
      default:
        return realItemRowIdIndex;
    }
  }

  public static byte[] extractEquipInfoContainer(byte[] payload) {
    if (payload != null && payload.length >= 32) {
      int number = payload[0] & 255 | (payload[1] & 255) << 8;
      int currentNumber = 2 + number * 2 + 4;
      if (currentNumber + 2 > payload.length) {
        return null;
      } else {
        int localNumber = payload[currentNumber] & 255 | (payload[currentNumber + 1] & 255) << 8;
        currentNumber += 2 + localNumber * 2;
        if (currentNumber + 4 > payload.length) {
          return null;
        } else {
          int number2 =
              payload[currentNumber] & 255
                  | (payload[currentNumber + 1] & 255) << 8
                  | (payload[currentNumber + 2] & 255) << 16
                  | (payload[currentNumber + 3] & 255) << 24;
          return (number2 & 65535) == 61345 && (number2 >>> 16 & 65535) == 52878
              ? Arrays.copyOfRange(payload, currentNumber, payload.length)
              : null;
        }
      }
    } else {
      return null;
    }
  }

  private static int readU32(byte[] payload, int offset) {
    return payload[offset] & 0xFF
        | (payload[offset + 1] & 0xFF) << 8
        | (payload[offset + 2] & 0xFF) << 16
        | (payload[offset + 3] & 0xFF) << 24;
  }

  private static void writeWstr(ByteArrayOutputStream payloadStream, String writeWstrKey) {
    byte[] payload = (writeWstrKey + "\u0000").getBytes(StandardCharsets.UTF_16LE);
    payloadStream.write(payload.length / 2 & 0xFF);
    payloadStream.write(payload.length / 2 >> 8 & 0xFF);
    payloadStream.writeBytes(payload);
  }

  public static record Location(int kind, int tab, int slotIndex, long serial) {}
}
