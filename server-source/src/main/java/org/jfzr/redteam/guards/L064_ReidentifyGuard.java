// 【职责】提供重鉴定保护石拒收防线、高级词条池准入判定与催化剂 TargetItemType 校验纯函数胶囊。
// 【上下游】供 RepairAndOptionService 与 EquipmentIdentificationValues 接线调用，零外部依赖、零持久化副作用。
// 【线程模型与不变量】无状态纯函数，线程安全；禁止无保护石拒收、禁止普通石升格高级池、禁止跨类型催化剂生效。
// 【修改指南】任何规则变更后必须运行 L064_EnhanceEnchantFuzzTest 与 8 套打造回归验证。
package org.jfzr.redteam.guards;

import java.util.Locale;
import java.util.Set;

public final class L064_ReidentifyGuard {
  private static final Set<String> WEAPON_PARTS = Set.of("MAIN_WEAPON", "SUB_WEAPON");
  private static final Set<String> ARMOR_PARTS =
      Set.of("HEAD", "UPPER", "LOWER", "HAND", "FOOT", "BACK", "WAIST", "SHOULDER");
  private static final Set<String> ACCESSORY_PARTS =
      Set.of("NECKLACE", "EARRING", "RING", "BRACELET", "BELT");
  private static final Set<String> AVATAR_EXTRA_PARTS =
      Set.of("WING", "BADGE", "WAPPEN", "EYE", "FACE", "HAIR");

  private L064_ReidentifyGuard() {}

  public static void requireProtectorForPendingCancel(String protectorItemId, boolean confirm) {
    if (confirm) {
      return;
    }
    if (protectorItemId == null || protectorItemId.isBlank()) {
      throw new IllegalArgumentException(
          "Protector item is required to reject pending reidentify options");
    }
  }

  public static boolean shouldStagePending(String protectorItemId) {
    return protectorItemId != null && !protectorItemId.isBlank();
  }

  public static boolean resolveGoodPoolEligibility(String catalystUseEffect, boolean sdbGoodFlag) {
    String normalized = trimOrEmpty(catalystUseEffect).toUpperCase(Locale.ROOT);
    if (normalized.isEmpty()) {
      throw new IllegalArgumentException("Missing catalyst UseEffect");
    }
    return switch (normalized) {
      case "REIDENTIFY_ALL_GOOD", "REIDENTIFY_GOOD" -> true;
      case "REIDENTIFY_ALL_IN_ONE" -> sdbGoodFlag;
      case "REIDENTIFY_ALL", "REIDENTIFY" -> false;
      default -> throw new IllegalArgumentException("Unsupported catalyst UseEffect: " + normalized);
    };
  }

  public static void validateTargetItemType(
      String catalystTargetType, String equipPart, String equipCategory) {
    String rawTarget = trimOrEmpty(catalystTargetType);
    if (rawTarget.isEmpty()) {
      return;
    }
    String normPart = trimOrEmpty(equipPart).toUpperCase(Locale.ROOT);
    String normCat = trimOrEmpty(equipCategory).toUpperCase(Locale.ROOT);
    for (String token : rawTarget.split(",")) {
      String type = token.trim().toUpperCase(Locale.ROOT);
      if (matchesSingleType(type, normPart, normCat)) {
        return;
      }
    }
    throw new IllegalArgumentException(
        "Catalyst target item type mismatch: target="
            + rawTarget
            + ", part="
            + normPart
            + ", category="
            + normCat);
  }

  public static void validateTargetItemTypeParams(
      String paramKeys, String paramValues, String equipPart, String equipCategory) {
    String keysText = trimOrEmpty(paramKeys);
    String valsText = trimOrEmpty(paramValues);
    if (keysText.isEmpty() && valsText.isEmpty()) {
      return;
    }
    if (keysText.isEmpty() || valsText.isEmpty()) {
      throw new IllegalArgumentException("Malformed catalyst UsableInfo_Params");
    }
    String[] keys = keysText.split("\\|", -1);
    String[] vals = valsText.split("\\|", -1);
    if (keys.length != vals.length) {
      throw new IllegalArgumentException("Mismatched catalyst UsableInfo_Params length");
    }
    for (int i = 0; i < keys.length; i++) {
      if ("TargetItemType".equalsIgnoreCase(keys[i].trim())) {
        validateTargetItemType(vals[i], equipPart, equipCategory);
        return;
      }
    }
  }

  private static boolean matchesSingleType(String type, String normPart, String normCat) {
    if (type.isEmpty()) {
      return false;
    }
    if ("ALL".equals(type)) {
      return true;
    }
    if (!normPart.isEmpty() && type.equals(normPart)) {
      return true;
    }
    if (!normCat.isEmpty() && type.equals(normCat)) {
      return true;
    }
    return switch (type) {
      case "WEAPON" -> WEAPON_PARTS.contains(normPart);
      case "ARMOR" -> ARMOR_PARTS.contains(normPart);
      case "ACCESSORY" -> ACCESSORY_PARTS.contains(normPart);
      case "AVATAR" -> normPart.startsWith("AVATAR_") || AVATAR_EXTRA_PARTS.contains(normPart);
      default -> false;
    };
  }

  private static String trimOrEmpty(String value) {
    if (value == null) {
      return "";
    }
    return value.trim();
  }
}
