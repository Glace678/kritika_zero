/* 【模块职责】提供创角外观参数校验、原版基础职业-性别一致性门禁及城镇广播出口非负钳制兜底。
 * 【上游入口与下游输出】次日接线后由 PlayerManagement、CharacterLifecycle、RoleAppearanceValues/RoleOtherPlayerNativeCodec 调用；仅依赖 JDK 21 与 PlayerManagement 公开类型。
 * 【线程模型与不变量】无状态纯函数，线程安全；合法性别仅允许 1(MALE)/2(FEMALE)，部件数量 1..7 且索引严格非负(0..127)，广播兜底不修改入参对象。
 * 【安全修改指南（供人类与轻量 AI 阅读）】变更职业性别表或索引边界后运行 L055_CustomizingGenderFuzzTest 与 CharacterCreateDeleteFuzzTest 核验。
 */

package org.jfzr.redteam.guards;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import org.jfzr.protocol.PlayerManagement;

public final class L055_CustomizingGenderGuard {
  public static final int GENDER_UNKNOWN = 0;
  public static final int GENDER_MALE = 1;
  public static final int GENDER_FEMALE = 2;

  public static final int MIN_PART_COUNT = 1;
  public static final int MAX_PART_COUNT = PlayerManagement.APPEARANCE_SLOTS.length;
  public static final int MIN_PART_INDEX = 0;
  public static final int MAX_PART_INDEX = 127;

  public static final int MIN_SKIN_INDEX = 0;
  /**
   * 原版《疾风之刃》建角肤色色板索引为非负小整数（典型范围 0..15）；
   * 此处显式标注保守非负上界 64，兼容扩展色板同时拦截恶意超大/负值肤色索引。
   */
  public static final int MAX_SKIN_INDEX = 64;

  private static final String KEY_PART_TYPE = "PartType";
  private static final String KEY_MESH_INDEX = "SelectedMeshInfoIndex";
  private static final String KEY_COLOR1_INDEX = "SelectedPart1ColorIndex";
  private static final String KEY_COLOR2_INDEX = "SelectedPart2ColorIndex";

  private static final Set<String> ALLOWED_SLOTS = Set.of(PlayerManagement.APPEARANCE_SLOTS);

  /**
   * 原版《疾风之刃》12 个基础可创职业的性别锁定表（依据 server-source/src/main/resources/locale_zh.json
   * 中 CharacterCreateInfo.*、CARD_Collection.Card_Character_Normal_* 及剧情台词核实）：
   * - 男性 (1): WARRIOR(剑斗士), MAGICGUNNER(控魔师), MONK(天武僧), SIDECHARACTER4(道士)
   * - 女性 (2): THIEF(刃武者/少女杀手), F_SCYTHE_00(千月姬), F_LOLITA_00(次元之女), F_WARRIOR(女剑士),
   *             SIDECHARACTER1(克莱尔), SIDECHARACTER2(红翎), SIDECHARACTER3(瑞娜), SIDECHARACTER5(浪)
   * 保守策略：不在基础职业表内的未知职业或转职后职业一律返回 false，禁止绕过创角职业-性别锁定。
   */
  private static final Map<String, Integer> BASE_CLASS_GENDER =
      Map.ofEntries(
          Map.entry("WARRIOR", GENDER_MALE),
          Map.entry("MAGICGUNNER", GENDER_MALE),
          Map.entry("MONK", GENDER_MALE),
          Map.entry("SIDECHARACTER4", GENDER_MALE),
          Map.entry("THIEF", GENDER_FEMALE),
          Map.entry("F_SCYTHE_00", GENDER_FEMALE),
          Map.entry("F_LOLITA_00", GENDER_FEMALE),
          Map.entry("F_WARRIOR", GENDER_FEMALE),
          Map.entry("SIDECHARACTER1", GENDER_FEMALE),
          Map.entry("SIDECHARACTER2", GENDER_FEMALE),
          Map.entry("SIDECHARACTER3", GENDER_FEMALE),
          Map.entry("SIDECHARACTER5", GENDER_FEMALE));

  private L055_CustomizingGenderGuard() {}

  public static boolean isValidGender(int playerGender) {
    return playerGender == GENDER_MALE || playerGender == GENDER_FEMALE;
  }

  public static int expectedGenderForClass(String classCode) {
    if (classCode == null || classCode.isBlank()) {
      return GENDER_UNKNOWN;
    }
    String normalized = classCode.trim().toUpperCase(Locale.ROOT);
    if ("UNKNOWN".equals(normalized)) {
      return GENDER_UNKNOWN;
    }
    return BASE_CLASS_GENDER.getOrDefault(normalized, GENDER_UNKNOWN);
  }

  public static boolean validateGenderForClass(int playerGender, int classType, String classCode) {
    if (!isValidGender(playerGender)) {
      return false;
    }
    if (classType < 1 || classType > PlayerManagement.MAX_CLASS_TYPE) {
      return false;
    }
    int expected = expectedGenderForClass(classCode);
    return expected != GENDER_UNKNOWN && expected == playerGender;
  }

  public static boolean validateCustomizing(PlayerManagement.Customizing customizing) {
    if (customizing == null) {
      return false;
    }
    int skinIndex = customizing.skinIndex();
    if (skinIndex < MIN_SKIN_INDEX || skinIndex > MAX_SKIN_INDEX) {
      return false;
    }
    List<Map<String, Object>> parts = customizing.parts();
    if (parts == null || parts.size() < MIN_PART_COUNT || parts.size() > MAX_PART_COUNT) {
      return false;
    }
    return validateParts(parts);
  }

  private static boolean validateParts(List<Map<String, Object>> parts) {
    Set<String> seenSlots = new HashSet<>(parts.size());
    for (Map<String, Object> part : parts) {
      if (!isValidPartEntry(part, seenSlots)) {
        return false;
      }
    }
    return true;
  }

  private static boolean isValidPartEntry(Map<String, Object> part, Set<String> seenSlots) {
    if (part == null) {
      return false;
    }
    Object rawSlot = part.get(KEY_PART_TYPE);
    if (!(rawSlot instanceof String slot) || !ALLOWED_SLOTS.contains(slot)) {
      return false;
    }
    if (!seenSlots.add(slot)) {
      return false;
    }
    return isValidPartIndexValue(part.get(KEY_MESH_INDEX))
        && isValidPartIndexValue(part.get(KEY_COLOR1_INDEX))
        && isValidPartIndexValue(part.get(KEY_COLOR2_INDEX));
  }

  private static boolean isValidPartIndexValue(Object rawValue) {
    if (!(rawValue instanceof Byte
        || rawValue instanceof Short
        || rawValue instanceof Integer
        || rawValue instanceof Long)) {
      return false;
    }
    long value = ((Number) rawValue).longValue();
    return value >= MIN_PART_INDEX && value <= MAX_PART_INDEX;
  }

  public static int clampNonNegative(int value) {
    return Math.max(0, value);
  }

  public static int clampPartIndex(int value) {
    if (value < MIN_PART_INDEX) {
      return MIN_PART_INDEX;
    }
    if (value > MAX_PART_INDEX) {
      return MAX_PART_INDEX;
    }
    return value;
  }

  public static PlayerManagement.Customizing sanitizeCustomizingForBroadcast(
      PlayerManagement.Customizing customizing) {
    if (customizing == null) {
      return new PlayerManagement.Customizing(List.of(), MIN_SKIN_INDEX);
    }
    int safeSkin = clampNonNegative(customizing.skinIndex());
    List<Map<String, Object>> rawParts = customizing.parts();
    if (rawParts == null || rawParts.isEmpty()) {
      return new PlayerManagement.Customizing(List.of(), safeSkin);
    }
    List<Map<String, Object>> safeParts = sanitizeParts(rawParts);
    return new PlayerManagement.Customizing(List.copyOf(safeParts), safeSkin);
  }

  private static List<Map<String, Object>> sanitizeParts(List<Map<String, Object>> rawParts) {
    List<Map<String, Object>> sanitized = new ArrayList<>(Math.min(rawParts.size(), MAX_PART_COUNT));
    Set<String> seenSlots = new HashSet<>();
    for (Map<String, Object> part : rawParts) {
      Map<String, Object> cleaned = sanitizeSinglePart(part, seenSlots);
      if (cleaned != null) {
        sanitized.add(cleaned);
      }
    }
    return sanitized;
  }

  private static Map<String, Object> sanitizeSinglePart(
      Map<String, Object> part, Set<String> seenSlots) {
    if (part == null) {
      return null;
    }
    Object rawSlot = part.get(KEY_PART_TYPE);
    if (!(rawSlot instanceof String slot) || !ALLOWED_SLOTS.contains(slot)) {
      return null;
    }
    if (!seenSlots.add(slot)) {
      return null;
    }
    Map<String, Object> copy = new LinkedHashMap<>(4);
    copy.put(KEY_PART_TYPE, slot);
    copy.put(KEY_MESH_INDEX, (long) clampPartIndex(readIntOrZero(part.get(KEY_MESH_INDEX))));
    copy.put(KEY_COLOR1_INDEX, (long) clampPartIndex(readIntOrZero(part.get(KEY_COLOR1_INDEX))));
    copy.put(KEY_COLOR2_INDEX, (long) clampPartIndex(readIntOrZero(part.get(KEY_COLOR2_INDEX))));
    return Map.copyOf(copy);
  }

  private static int readIntOrZero(Object rawValue) {
    if (rawValue instanceof Number number) {
      long value = number.longValue();
      if (value < Integer.MIN_VALUE) {
        return Integer.MIN_VALUE;
      }
      if (value > Integer.MAX_VALUE) {
        return Integer.MAX_VALUE;
      }
      return (int) value;
    }
    return 0;
  }
}
