// 【职责】无状态收口修饰符重鉴定三项经济不变量：催化剂池分级、TargetItemType 部位校验与保护符取消回滚守卫。
// 【上下游】供 RepairAndOptionService 与 EquipmentIdentificationValues 热路径单行挂载，不持有状态也不直接操作数据库。
// 【线程/不变量】纯函数线程安全；REIDENTIFY_ALL 严禁越级高级池，跨部位催化剂必拒，无保护符禁止 confirm=false 回滚。
// 【验证入口】执行 org.jfzr.redteam.fuzz.JewelImprintCraftFuzzTest 与 ReidentifyPendingConfirmRegression 验证。
package org.jfzr.redteam.guards;

import java.util.Locale;
import java.util.Set;

public final class L065_ReidentifyModifierGuard {
  private static final Set<String> WEAPON_PARTS = Set.of("MAIN_WEAPON", "SUB_WEAPON");
  private static final Set<String> ARMOR_PARTS =
      Set.of("HEAD", "UPPER", "LOWER", "HAND", "FOOT", "BACK", "WAIST", "SHOULDER");
  private static final Set<String> ACCESSORY_PARTS =
      Set.of("NECKLACE", "EARRING", "RING", "BRACELET", "BELT");
  private static final Set<String> AVATAR_EXTRA_PARTS =
      Set.of("WING", "BADGE", "WAPPEN", "EYE", "FACE", "HAIR");

  private L065_ReidentifyModifierGuard() {}

  public static boolean resolveGoodPool(String useEffect) {
    return switch (trimOrEmpty(useEffect).toUpperCase(Locale.ROOT)) {
      case "REIDENTIFY_ALL_GOOD", "REIDENTIFY_GOOD", "REIDENTIFY_ALL_IN_ONE" -> true;
      case "REIDENTIFY_ALL", "REIDENTIFY" -> false;
      default -> throw new IllegalArgumentException("Missing eligible reforge catalyst");
    };
  }

  public static void assertTargetItemTypeMatches(
      String paramKeys, String paramValues, String equipPart, String equipCategory) {
    if (!matchesTargetItemType(paramKeys, paramValues, equipPart, equipCategory)) {
      throw new IllegalArgumentException("Catalyst target item type mismatch");
    }
  }

  public static boolean matchesTargetItemType(
      String paramKeys, String paramValues, String equipPart, String equipCategory) {
    String keysText = trimOrEmpty(paramKeys);
    String valsText = trimOrEmpty(paramValues);
    if (keysText.isEmpty() && valsText.isEmpty()) {
      return true;
    }
    if (keysText.isEmpty() || valsText.isEmpty()) {
      return false;
    }
    String[] keys = keysText.split("\\|", -1);
    String[] vals = valsText.split("\\|", -1);
    if (keys.length != vals.length) {
      return false;
    }
    for (int index = 0; index < keys.length; index++) {
      if ("TargetItemType".equalsIgnoreCase(keys[index].trim())) {
        return matchesTypeTokens(vals[index], equipPart, equipCategory);
      }
    }
    return true;
  }

  public static void assertCancelPermitted(String consumedProtectorItemId) {
    if (trimOrEmpty(consumedProtectorItemId).isEmpty()) {
      throw new IllegalArgumentException("Cannot cancel reidentify without consumed protector");
    }
  }

  public static void assertConfirmActionPermitted(
      boolean confirm, String consumedProtectorItemId) {
    if (!confirm) {
      assertCancelPermitted(consumedProtectorItemId);
    }
  }

  private static boolean matchesTypeTokens(
      String rawValue, String equipPart, String equipCategory) {
    String normPart = trimOrEmpty(equipPart).toUpperCase(Locale.ROOT);
    String normCat = trimOrEmpty(equipCategory).toUpperCase(Locale.ROOT);
    for (String token : rawValue.split(",")) {
      String type = token.trim().toUpperCase(Locale.ROOT);
      if (matchesSingleType(type, normPart, normCat)) {
        return true;
      }
    }
    return false;
  }

  private static boolean matchesSingleType(String type, String normPart, String normCat) {
    if (type.isEmpty()) {
      return false;
    }
    if ("ALL".equals(type) || type.equals(normPart) || (!normCat.isEmpty() && type.equals(normCat))) {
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

  private static String trimOrEmpty(String text) {
    return text == null ? "" : text.trim();
  }
}
