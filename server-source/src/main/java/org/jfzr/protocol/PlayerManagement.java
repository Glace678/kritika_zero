package org.jfzr.protocol;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Map;

public final class PlayerManagement {
  public static final String[] APPEARANCE_SLOTS = new String[]{"HEAD", "UPPER", "LOWER", "HAND", "FOOT", "FACE", "EYE"};
  public static final int MAX_CLASS_TYPE = 32;

  private PlayerManagement() {
  }

  public static PlayerManagement.Customizing parseCustomizing(byte[] var0, String var1) {
    try {
      PacketReader var2 = new PacketReader(var0, nameSpan(var1) + 8);
      if (var2.u16() == OpcodeHash.hash16("CustomizingData")
        && var2.u16() == OpcodeHash.hash16("Apple::CustomizingData")
        && var2.u16() == OpcodeHash.hash16("CustomizingPartDatas")
        && var2.u16() == 14652) {
        long var3 = var2.u32();
        if (var3 > (long)APPEARANCE_SLOTS.length) {
          return null;
        } else {
          ArrayList var5 = new ArrayList();
          HashSet var6 = new HashSet();
          int var7 = 0;

          while ((long)var7 < var3) {
            if (var2.u16() == OpcodeHash.hash16("item_" + var7) && var2.u16() == OpcodeHash.hash16("Apple::CustomizingData::CustomizingPartData")) {
              String var8 = QuestCodec.readString(var2);
              if (List.of(APPEARANCE_SLOTS).contains(var8) && var6.add(var8)) {
                var5.add(
                  Map.of(
                    "PartType",
                    var8,
                    "SelectedMeshInfoIndex",
                    (long)((byte)var2.u8()),
                    "SelectedPart1ColorIndex",
                    (long)((byte)var2.u8()),
                    "SelectedPart2ColorIndex",
                    (long)((byte)var2.u8())
                  )
                );
                var7++;
                continue;
              }

              return null;
            }

            return null;
          }

          return new PlayerManagement.Customizing(List.copyOf(var5), (int)var2.u32());
        }
      } else {
        return null;
      }
    } catch (IllegalArgumentException | IndexOutOfBoundsException var9) {
      return null;
    }
  }

  public static String readLeadingWString(byte[] var0) {
    if (var0 != null && var0.length >= 4) {
      try {
        int var1 = var0[0] & 255 | (var0[1] & 255) << 8;
        if (var1 > 0 && var1 <= 64 && 2 + var1 * 2 <= var0.length) {
          String var2 = new String(var0, 2, var1 * 2, StandardCharsets.UTF_16LE).replace("\u0000", "");
          return var2.isEmpty() ? null : var2;
        } else {
          return null;
        }
      } catch (Throwable var3) {
        return null;
      }
    } else {
      return null;
    }
  }

  public static int nameSpan(String var0) {
    return 2 + (var0 == null ? 0 : (var0.length() + 1) * 2);
  }

  public static int parseClassType(byte[] body, String name) {
    if (body == null || name == null) return 0;
    int value = u32At(body, nameSpan(name) + 4);
    return value >= 1 && value <= MAX_CLASS_TYPE ? value : 0;
  }

  public static int parsePlayerGender(byte[] var0, String var1) {
    if (var0 != null && var1 != null) {
      int var2 = nameSpan(var1);
      if (var2 + 4 > var0.length) {
        return 0;
      } else {
        int var3 = u32At(var0, var2);
        if (var3 == 0) {
          return 1;
        } else {
          return var3 == 1 ? 2 : 0;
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
    if (customizing == null) return null;
    int[] values = new int[APPEARANCE_SLOTS.length];
    for (var part : customizing.parts()) {
      int slot = List.of(APPEARANCE_SLOTS).indexOf(part.get("PartType"));
      if (slot < 0) return null;
      int mesh = ((Number)part.get("SelectedMeshInfoIndex")).intValue() & 255;
      int first = ((Number)part.get("SelectedPart1ColorIndex")).intValue() & 255;
      int second = ((Number)part.get("SelectedPart2ColorIndex")).intValue() & 255;
      values[slot] = colors ? first | (second << 8) : mesh;
    }
    return values;
  }

  /** Historical public entry point. The class is a declared field, not a byte search. */
  public static int probeClassType(byte[] body, String name) {
    return parseClassType(body, name);
  }

  public static int u32At(byte[] var0, int var1) {
    return var0 != null && var1 >= 0 && var1 + 4 <= var0.length
      ? var0[var1] & 0xFF | (var0[var1 + 1] & 0xFF) << 8 | (var0[var1 + 2] & 0xFF) << 16 | (var0[var1 + 3] & 0xFF) << 24
      : -1;
  }

  public static record Customizing(List<Map<String, Object>> parts, int skinIndex) {
  }
}
