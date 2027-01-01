// 【职责】提供原生 SDB 饰品部位规范化、饰品判定、TargetItemType=ACCESSORY 匹配与磨损事件映射纯函数胶囊。
// 【上下游】供 EquipmentIdentificationValues、RepairAndOptionService 与 L064_ReidentifyGuard 次日 1 行接线调用；零外部依赖与副作用。
// 【线程模型与不变量】无状态纯函数，线程安全；原生 SDB 部位（NECK/EAR/FINGER/BELT/BELTACC）与旧别名全覆盖，WAIST 等防具严格拒收。
// 【修改指南】变更饰品部位集合或映射规则后运行 org.jfzr.redteam.fuzz.L064_AccessoryPartMismatchTest 全量回归验证。
package org.jfzr.redteam.guards;

import java.util.Locale;
import java.util.Set;
import org.jfzr.economy.RepairAndOptionService;

public final class L064_AccessoryPartCanonicalGuard {
  /** 原生 Kritika SDB 饰品槽位（对齐 equipment_slot_defaults.sql:L9-L11,L23-L24）。 */
  public static final Set<String> NATIVE_ACCESSORY_PARTS =
      Set.of("NECK", "EAR", "FINGER", "BELT", "BELTACC");

  /** 向后兼容的历史饰品别名（避免破坏既有测试夹具或历史数据）。 */
  public static final Set<String> LEGACY_ACCESSORY_ALIASES =
      Set.of("NECKLACE", "EARRING", "RING", "BRACELET");

  /** 规范化后的权威饰品部位集合（不含防具 WAIST、武器与时装部位）。 */
  public static final Set<String> CANONICAL_ACCESSORY_PARTS =
      Set.of("NECK", "EAR", "FINGER", "BELT", "BELTACC", "BRACELET");

  private L064_AccessoryPartCanonicalGuard() {}

  /**
   * 去除首尾空白并转 Locale.ROOT 大写，按 EnchantSdbResolver.canonicalPart 语义归一化饰品别名：
   * NECKLACE -> NECK、EARRING -> EAR、RING -> FINGER。
   */
  public static String canonicalPart(String rawPart) {
    if (rawPart == null) {
      return "";
    }
    String norm = rawPart.trim().toUpperCase(Locale.ROOT);
    return switch (norm) {
      case "NECKLACE" -> "NECK";
      case "EARRING" -> "EAR";
      case "RING" -> "FINGER";
      default -> norm;
    };
  }

  /** 判定归一化后的部位是否属于权威饰品集合；空值、空白或非饰品部位一律返回 false（fail-closed）。 */
  public static boolean isAccessoryPart(String rawPart) {
    String canonical = canonicalPart(rawPart);
    return !canonical.isEmpty() && CANONICAL_ACCESSORY_PARTS.contains(canonical);
  }

  /**
   * 校验目标类型是否匹配饰品装备：当 targetType 为 ACCESSORY 时使用 isAccessoryPart(equipPart)，
   * 并兼容逗号分隔令牌、精确/规范化部位名或 equipCategory 匹配。
   */
  public static boolean matchesAccessoryTarget(
      String targetType, String equipPart, String equipCategory) {
    String rawTarget = trimOrEmpty(targetType).toUpperCase(Locale.ROOT);
    if (rawTarget.isEmpty()) {
      return false;
    }
    String normPart = trimOrEmpty(equipPart).toUpperCase(Locale.ROOT);
    String canonPart = canonicalPart(equipPart);
    String normCat = trimOrEmpty(equipCategory).toUpperCase(Locale.ROOT);
    for (String rawToken : rawTarget.split(",")) {
      String token = rawToken.trim();
      if (matchesSingleTargetToken(token, equipPart, normPart, canonPart, normCat)) {
        return true;
      }
    }
    return false;
  }

  /**
   * 解析装备部位对应的预期耐久磨损事件：
   * MAIN_WEAPON 映射为 WEAPON_HIT，权威饰品部位映射为 ACCESSORY_HIT，其余部位（含 SUB_WEAPON 与防具）映射为 ARMOR_HIT。
   */
  public static RepairAndOptionService.Wear resolveExpectedWearEvent(String rawPart) {
    String canonical = canonicalPart(rawPart);
    if ("MAIN_WEAPON".equals(canonical)) {
      return RepairAndOptionService.Wear.WEAPON_HIT;
    }
    if (isAccessoryPart(canonical)) {
      return RepairAndOptionService.Wear.ACCESSORY_HIT;
    }
    return RepairAndOptionService.Wear.ARMOR_HIT;
  }

  private static boolean matchesSingleTargetToken(
      String token, String rawPart, String normPart, String canonPart, String normCat) {
    if (token.isEmpty()) {
      return false;
    }
    if ("ACCESSORY".equals(token)) {
      return isAccessoryPart(rawPart) || (normPart.isEmpty() && "ACCESSORY".equals(normCat));
    }
    if (!normPart.isEmpty()
        && (token.equals(normPart) || canonicalPart(token).equals(canonPart))) {
      return true;
    }
    return !normCat.isEmpty() && token.equals(normCat);
  }

  private static String trimOrEmpty(String value) {
    if (value == null) {
      return "";
    }
    return value.trim();
  }
}
