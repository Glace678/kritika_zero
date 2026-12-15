/*
 * 【模块职责】读取建角名称、职业与外观自订字段。
 * 【上游入口与下游输出】GameHandler 建角入口调用 parseCustomizing 等辅助；持久化由 CharacterDao 执行。
 * 【线程模型与不变量】只解析结构，不创建账号或角色；宽字符串以及职业上界必须先核实。
 * 【安全修改指南（供人类与轻量 AI 阅读）】改建角输入时跑 zenith_native_journey.py 并复查角色归属。
 */
package org.jfzr.protocol;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Map;

public final class PlayerManagement {
  public static final String[] APPEARANCE_SLOTS =
      new String[] {"HEAD", "UPPER", "LOWER", "HAND", "FOOT", "FACE", "EYE"};
  public static final int MAX_CLASS_TYPE = 32;

  private PlayerManagement() {}

  public static PlayerManagement.Customizing parseCustomizing(
      byte[] payload, String customizingKey) {
    try {
      PacketReader packetReader = new PacketReader(payload, nameSpan(customizingKey) + 8);
      if (packetReader.u16() != OpcodeHash.hash16("CustomizingData")
          || packetReader.u16() != OpcodeHash.hash16("Apple::CustomizingData")
          || packetReader.u16() != OpcodeHash.hash16("CustomizingPartDatas")
          || packetReader.u16() != 14652) {
        return null;
      }
      long u32 = packetReader.u32();
      if (u32 > (long) APPEARANCE_SLOTS.length) {
        return null;
      }
      return readCustomizingParts(packetReader, u32);
    } catch (IllegalArgumentException | IndexOutOfBoundsException runtimeException) {
      return null;
    }
  }

  private static PlayerManagement.Customizing readCustomizingParts(
      PacketReader packetReader, long u32) {
    ArrayList entries = new ArrayList();
    HashSet members = new HashSet();
    int number = 0;

    while ((long) number < u32) {
      if (packetReader.u16() == OpcodeHash.hash16("item_" + number)
          && packetReader.u16()
              == OpcodeHash.hash16("Apple::CustomizingData::CustomizingPartData")) {
        String string = QuestCodec.readString(packetReader);
        if (List.of(APPEARANCE_SLOTS).contains(string) && members.add(string)) {
          entries.add(
              Map.of(
                  "PartType",
                  string,
                  "SelectedMeshInfoIndex",
                  (long) ((byte) packetReader.u8()),
                  "SelectedPart1ColorIndex",
                  (long) ((byte) packetReader.u8()),
                  "SelectedPart2ColorIndex",
                  (long) ((byte) packetReader.u8())));
          number++;
          continue;
        }

        return null;
      }

      return null;
    }

    return new PlayerManagement.Customizing(List.copyOf(entries), (int) packetReader.u32());
  }

  public static String readLeadingWString(byte[] payload) {
    if (payload != null && payload.length >= 4) {
      try {
        int number = payload[0] & 255 | (payload[1] & 255) << 8;
        if (number > 0 && number <= 64 && 2 + number * 2 <= payload.length) {
          String text =
              new String(payload, 2, number * 2, StandardCharsets.UTF_16LE).replace("\u0000", "");
          return text.isEmpty() ? null : text;
        } else {
          return null;
        }
      } catch (Throwable failure) {
        return null;
      }
    } else {
      return null;
    }
  }

  public static int nameSpan(String nameSpanKey) {
    return 2 + (nameSpanKey == null ? 0 : (nameSpanKey.length() + 1) * 2);
  }

  public static int parseClassType(byte[] body, String name) {
    if (body == null || name == null) {
      return 0;
    }

    int value = u32At(body, nameSpan(name) + 4);
    return value >= 1 && value <= MAX_CLASS_TYPE ? value : 0;
  }

  public static int parsePlayerGender(byte[] payload, String playerGenderKey) {
    if (payload != null && playerGenderKey != null) {
      int currentNameSpan = nameSpan(playerGenderKey);
      if (currentNameSpan + 4 > payload.length) {
        return 0;
      } else {
        int currentU32At = u32At(payload, currentNameSpan);
        if (currentU32At == 0) {
          return 1;
        } else {
          return currentU32At == 1 ? 2 : 0;
        }
      }
    } else {
      return 0;
    }
  }

  public static int[] parseAppearance(byte[] body, String name) {
    return appearanceIndices(parseCustomizing(body, name), false);
  }

  public static int[] parseAppearanceColors(byte[] body, String name) {
    return appearanceIndices(parseCustomizing(body, name), true);
  }

  private static int[] appearanceIndices(Customizing customizing, boolean colors) {
    if (customizing == null) {
      return null;
    }

    int[] values = new int[APPEARANCE_SLOTS.length];
    for (var part : customizing.parts()) {
      int slot = List.of(APPEARANCE_SLOTS).indexOf(part.get("PartType"));
      if (slot < 0) {
        return null;
      }

      int mesh = ((Number) part.get("SelectedMeshInfoIndex")).intValue() & 255;
      int first = ((Number) part.get("SelectedPart1ColorIndex")).intValue() & 255;
      int second = ((Number) part.get("SelectedPart2ColorIndex")).intValue() & 255;
      values[slot] = colors ? first | (second << 8) : mesh;
    }
    return values;
  }

  /** Historical public entry point. The class is a declared field, not a byte search. */
  public static int probeClassType(byte[] body, String name) {
    return parseClassType(body, name);
  }

  public static int u32At(byte[] payload, int u32AtIndex) {
    return payload != null && u32AtIndex >= 0 && u32AtIndex + 4 <= payload.length
        ? payload[u32AtIndex] & 0xFF
            | (payload[u32AtIndex + 1] & 0xFF) << 8
            | (payload[u32AtIndex + 2] & 0xFF) << 16
            | (payload[u32AtIndex + 3] & 0xFF) << 24
        : -1;
  }

  public static record Customizing(List<Map<String, Object>> parts, int skinIndex) {}
}
