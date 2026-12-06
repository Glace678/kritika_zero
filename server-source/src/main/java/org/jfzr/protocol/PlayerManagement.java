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

  public static int parseClassType(byte[] var0, String var1) {
    if (var0 != null && var1 != null) {
      int var2 = nameSpan(var1) + 4;
      if (var2 + 4 <= var0.length) {
        int var3 = u32At(var0, var2);
        if (var3 >= 1 && var3 <= 32) {
          return var3;
        }
      }

      return probeClassType(var0, var1);
    } else {
      return 0;
    }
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

  public static int[] parseAppearance(byte[] var0, String var1) {
    try {
      int var2 = nameSpan(var1) + 4 + 4 + 4 + 4;
      int var3 = u32At(var0, var2);
      var2 += 4;
      if (var3 >= 0 && var3 <= 16 && var2 < var0.length) {
        int[] var4 = new int[APPEARANCE_SLOTS.length];

        for (int var5 = 0; var5 < var3; var5++) {
          int var6 = u32At(var0, var2);
          var2 += 4;
          int var7 = var0[var2] & 255 | (var0[var2 + 1] & 255) << 8;
          String var8 = new String(var0, var2 + 2, Math.max(0, var7 - 1) * 2, StandardCharsets.UTF_16LE);
          var2 += 2 + var7 * 2 + 3;

          for (int var9 = 0; var9 < APPEARANCE_SLOTS.length; var9++) {
            if (APPEARANCE_SLOTS[var9].equalsIgnoreCase(var8.trim())) {
              var4[var9] = var6;
              break;
            }
          }
        }

        return var4;
      } else {
        return null;
      }
    } catch (Throwable var10) {
      return null;
    }
  }

  public static int[] parseAppearanceColors(byte[] var0, String var1) {
    try {
      int var2 = nameSpan(var1) + 4 + 4 + 4 + 4;
      int var3 = u32At(var0, var2);
      var2 += 4;
      if (var3 >= 0 && var3 <= 16 && var2 < var0.length) {
        int[] var4 = new int[APPEARANCE_SLOTS.length];

        for (int var5 = 0; var5 < var3; var5++) {
          var2 += 4;
          int var6 = var0[var2] & 255 | (var0[var2 + 1] & 255) << 8;
          String var7 = new String(var0, var2 + 2, Math.max(0, var6 - 1) * 2, StandardCharsets.UTF_16LE);
          var2 += 2 + var6 * 2;
          int var8 = var0[var2 + 1] & 255;
          int var9 = var0[var2 + 2] & 255;
          var2 += 3;

          for (int var10 = 0; var10 < APPEARANCE_SLOTS.length; var10++) {
            if (APPEARANCE_SLOTS[var10].equalsIgnoreCase(var7.trim())) {
              var4[var10] = var8 | var9 << 8;
              break;
            }
          }
        }

        return var4;
      } else {
        return null;
      }
    } catch (Throwable var11) {
      return null;
    }
  }

  public static int probeClassType(byte[] var0, String var1) {
    if (var0 != null && var1 != null) {
      int var2 = nameSpan(var1);
      if (var2 >= var0.length) {
        return 0;
      } else {
        int var3 = Math.min(16, var0.length - var2);

        for (int var4 = 0; var4 + 4 <= var3; var4++) {
          int var5 = u32At(var0, var2 + var4);
          if (var5 >= 1 && var5 <= 32) {
            return var5;
          }
        }

        for (int var6 = 0; var6 < var3; var6++) {
          int var7 = var0[var2 + var6] & 255;
          if (var7 >= 1 && var7 <= 32) {
            return var7;
          }
        }

        return 0;
      }
    } else {
      return 0;
    }
  }

  public static int u32At(byte[] var0, int var1) {
    return var0 != null && var1 >= 0 && var1 + 4 <= var0.length
      ? var0[var1] & 0xFF | (var0[var1 + 1] & 0xFF) << 8 | (var0[var1 + 2] & 0xFF) << 16 | (var0[var1 + 3] & 0xFF) << 24
      : -1;
  }

  public static record Customizing(List<Map<String, Object>> parts, int skinIndex) {
  }
}
