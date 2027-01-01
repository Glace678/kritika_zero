// 【职责】验证 L064_AccessoryPartCanonicalGuard 对原生 SDB 饰品、旧别名、非饰品边界与 equipment_slot_defaults.sql 的一致性。
// 【上游入口与下游输出】独立运行 main 入口调用 L064_AccessoryPartCanonicalGuard 与 classpath/源码 SQL 定义，校验全绿无断言失败。
// 【线程模型与不变量】无状态纯函数与只读资源读取，零数据库写副作用，不修改任何存量业务或测试文件。
// 【修改指南】变更饰品部位或槽位表后运行 java -ea org.jfzr.redteam.fuzz.L064_AccessoryPartMismatchTest 全量回归。
package org.jfzr.redteam.fuzz;

import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import org.jfzr.economy.RepairAndOptionService.Wear;
import org.jfzr.redteam.guards.L064_AccessoryPartCanonicalGuard;

public final class L064_AccessoryPartMismatchTest {
  private static final Pattern SLOT_ROW_PATTERN =
      Pattern.compile("\\('([A-Z0-9_]+)'\\s*,\\s*'BASIC'\\s*,\\s*0\\s*,\\s*\\d+\\s*,\\s*'([A-Z_]+)'\\s*,\\s*([01])\\s*,");

  public static void main(String[] args) throws Exception {
    verifyNativeSdbAccessoryParts();
    verifyLegacyAccessoryAliases();
    verifyNegativeNonAccessoryParts();
    verifyTargetMatchingAndCategoryFallback();
    verifyEquipmentSlotDefaultsSqlCrossCheck();
    System.out.println("ALL L064 ACCESSORY PART CANONICAL GUARD TESTS PASSED (5/5)!");
  }

  private static void verifyNativeSdbAccessoryParts() {
    List<String> nativeParts = List.of("NECK", "EAR", "FINGER", "BELT", "BELTACC");
    for (String part : nativeParts) {
      check(part.equals(L064_AccessoryPartCanonicalGuard.canonicalPart(part)),
          "原生饰品规范化应保持原名: " + part);
      check(L064_AccessoryPartCanonicalGuard.isAccessoryPart(part),
          "原生饰品应判定为饰品: " + part);
      check(L064_AccessoryPartCanonicalGuard.matchesAccessoryTarget("ACCESSORY", part, ""),
          "TargetItemType=ACCESSORY 应放行原生饰品: " + part);
      check(L064_AccessoryPartCanonicalGuard.resolveExpectedWearEvent(part) == Wear.ACCESSORY_HIT,
          "原生饰品磨损事件应映射为 ACCESSORY_HIT: " + part);
    }

    List<String> variantInputs = List.of("neck", "  Ear  ", "\tfinger\n", "Belt", "  beltAcc ");
    List<String> expectedCanonical = List.of("NECK", "EAR", "FINGER", "BELT", "BELTACC");
    for (int i = 0; i < variantInputs.size(); i++) {
      String raw = variantInputs.get(i);
      String expected = expectedCanonical.get(i);
      check(expected.equals(L064_AccessoryPartCanonicalGuard.canonicalPart(raw)),
          "大小写与空白变体应正确归一化: " + raw);
      check(L064_AccessoryPartCanonicalGuard.isAccessoryPart(raw),
          "大小写与空白变体应判定为饰品: " + raw);
      check(L064_AccessoryPartCanonicalGuard.matchesAccessoryTarget(" accessory ", raw, ""),
          "小写与空白 targetType/part 应匹配 ACCESSORY: " + raw);
      check(L064_AccessoryPartCanonicalGuard.resolveExpectedWearEvent(raw) == Wear.ACCESSORY_HIT,
          "大小写与空白变体磨损事件应映射为 ACCESSORY_HIT: " + raw);
    }
  }

  private static void verifyLegacyAccessoryAliases() {
    check("NECK".equals(L064_AccessoryPartCanonicalGuard.canonicalPart("NECKLACE")),
        "NECKLACE 应归一化为 NECK");
    check("EAR".equals(L064_AccessoryPartCanonicalGuard.canonicalPart("EARRING")),
        "EARRING 应归一化为 EAR");
    check("FINGER".equals(L064_AccessoryPartCanonicalGuard.canonicalPart("RING")),
        "RING 应归一化为 FINGER");
    check("BRACELET".equals(L064_AccessoryPartCanonicalGuard.canonicalPart("BRACELET")),
        "BRACELET 应保留为 BRACELET");

    List<String> aliases = List.of("NECKLACE", "EARRING", "RING", "BRACELET", " necklace ", "ring");
    for (String alias : aliases) {
      check(L064_AccessoryPartCanonicalGuard.isAccessoryPart(alias),
          "历史别名应向后兼容判定为饰品: " + alias);
      check(L064_AccessoryPartCanonicalGuard.matchesAccessoryTarget("ACCESSORY", alias, ""),
          "TargetItemType=ACCESSORY 应兼容历史别名: " + alias);
      check(L064_AccessoryPartCanonicalGuard.resolveExpectedWearEvent(alias) == Wear.ACCESSORY_HIT,
          "历史别名磨损事件应映射为 ACCESSORY_HIT: " + alias);
    }

    check(L064_AccessoryPartCanonicalGuard.matchesAccessoryTarget("NECKLACE", "NECK", ""),
        "旧别名目标 NECKLACE 应兼容原生部位 NECK");
    check(L064_AccessoryPartCanonicalGuard.matchesAccessoryTarget("EAR", "EARRING", ""),
        "原生目标 EAR 应兼容旧别名 EARRING");
    check(L064_AccessoryPartCanonicalGuard.matchesAccessoryTarget("RING", "FINGER", ""),
        "旧别名目标 RING 应兼容原生部位 FINGER");
  }

  private static void verifyNegativeNonAccessoryParts() {
    check(!L064_AccessoryPartCanonicalGuard.isAccessoryPart("MAIN_WEAPON"),
        "MAIN_WEAPON 不得判定为饰品");
    check(L064_AccessoryPartCanonicalGuard.resolveExpectedWearEvent("MAIN_WEAPON") == Wear.WEAPON_HIT,
        "MAIN_WEAPON 磨损事件应为 WEAPON_HIT");
    check(L064_AccessoryPartCanonicalGuard.resolveExpectedWearEvent(" main_weapon ") == Wear.WEAPON_HIT,
        "小写空白 MAIN_WEAPON 磨损事件应为 WEAPON_HIT");
    check(!L064_AccessoryPartCanonicalGuard.isAccessoryPart("SUB_WEAPON"),
        "SUB_WEAPON 不得判定为饰品");
    check(L064_AccessoryPartCanonicalGuard.resolveExpectedWearEvent("SUB_WEAPON") == Wear.ARMOR_HIT,
        "SUB_WEAPON 维持现状磨损约定 ARMOR_HIT");

    List<String> armorAndAvatarParts = List.of(
        "HEAD", "UPPER", "LOWER", "HAND", "FOOT", "BACK", "WAIST", "SHOULDER",
        "AVATAR_HEAD", "AVATAR_NECK", "AVATAR_WEAPON", "WING", "BADGE",
        "WAPPEN", "EYE", "FACE", "HAIR", "AETHERARTIFACT", "TALISMAN", "DICE");
    for (String part : armorAndAvatarParts) {
      check(!L064_AccessoryPartCanonicalGuard.isAccessoryPart(part),
          "非饰品部位必须被拒收: " + part);
      check(!L064_AccessoryPartCanonicalGuard.matchesAccessoryTarget("ACCESSORY", part, ""),
          "ACCESSORY 催化剂必须拒绝非饰品部位: " + part);
      check(L064_AccessoryPartCanonicalGuard.resolveExpectedWearEvent(part) == Wear.ARMOR_HIT,
          "非武器非饰品部位磨损事件应为 ARMOR_HIT: " + part);
    }

    List<String> invalidInputs = List.of("", "   ", "\t\n", "UNKNOWN_SLOT", "PET", "ACCESSORY");
    for (String invalid : invalidInputs) {
      check(!L064_AccessoryPartCanonicalGuard.isAccessoryPart(invalid),
          "非法或空白输入必须 fail-closed: [" + invalid + "]");
      check(!L064_AccessoryPartCanonicalGuard.matchesAccessoryTarget("ACCESSORY", invalid, ""),
          "ACCESSORY 匹配必须拒绝非法或空白部位: [" + invalid + "]");
      check(L064_AccessoryPartCanonicalGuard.resolveExpectedWearEvent(invalid) == Wear.ARMOR_HIT,
          "非法或空白输入不得归类为 ACCESSORY_HIT: [" + invalid + "]");
    }

    check("".equals(L064_AccessoryPartCanonicalGuard.canonicalPart(null)),
        "null 输入规范化应返回空串");
    check(!L064_AccessoryPartCanonicalGuard.isAccessoryPart(null),
        "null 输入必须 fail-closed");
    check(!L064_AccessoryPartCanonicalGuard.matchesAccessoryTarget("ACCESSORY", null, null),
        "null 部位与分类必须被 ACCESSORY 拒绝");
    check(L064_AccessoryPartCanonicalGuard.resolveExpectedWearEvent(null) == Wear.ARMOR_HIT,
        "null 部位不应抛出 NPE 且不得归类为 ACCESSORY_HIT");
  }

  private static void verifyTargetMatchingAndCategoryFallback() {
    check(L064_AccessoryPartCanonicalGuard.matchesAccessoryTarget("BELTACC", "BELTACC", ""),
        "精确部位 BELTACC 应匹配");
    check(L064_AccessoryPartCanonicalGuard.matchesAccessoryTarget("WEAPON,ACCESSORY", "FINGER", ""),
        "逗号分隔目标应匹配 ACCESSORY 分支");
    check(L064_AccessoryPartCanonicalGuard.matchesAccessoryTarget("CUSTOM_CAT", "NECK", "CUSTOM_CAT"),
        "equipCategory 精确匹配应放行");
    check(L064_AccessoryPartCanonicalGuard.matchesAccessoryTarget("ACCESSORY", "", "ACCESSORY"),
        "部位为空时 equipCategory=ACCESSORY 应兼容放行");
    check(!L064_AccessoryPartCanonicalGuard.matchesAccessoryTarget("ACCESSORY", "MAIN_WEAPON", "ACCESSORY"),
        "非饰品部位 MAIN_WEAPON 不得借 equipCategory=ACCESSORY 越权绕过");
    check(!L064_AccessoryPartCanonicalGuard.matchesAccessoryTarget("ACCESSORY", "WAIST", "ACCESSORY"),
        "防具部位 WAIST 不得借 equipCategory=ACCESSORY 越权绕过");
    check(!L064_AccessoryPartCanonicalGuard.matchesAccessoryTarget("PET", "NECK", ""),
        "不相关目标 PET 不得匹配饰品 NECK");
    check(!L064_AccessoryPartCanonicalGuard.matchesAccessoryTarget("", "NECK", ""),
        "空 targetType 必须 fail-closed");
    check(!L064_AccessoryPartCanonicalGuard.matchesAccessoryTarget(null, "NECK", ""),
        "null targetType 必须 fail-closed");
  }

  private static void verifyEquipmentSlotDefaultsSqlCrossCheck() throws IOException {
    String sql = loadEquipmentSlotDefaultsSql();
    Set<String> enabledEquipmentSlots = new LinkedHashSet<>();
    Matcher matcher = SLOT_ROW_PATTERN.matcher(sql);
    while (matcher.find()) {
      String slot = matcher.group(1);
      String inventoryTab = matcher.group(2);
      String enabled = matcher.group(3);
      if ("EQUIPMENT_TAB".equals(inventoryTab) && "1".equals(enabled)) {
        enabledEquipmentSlots.add(slot);
      }
    }

    Set<String> expectedNonAccessoryEnabled =
        Set.of("MAIN_WEAPON", "HEAD", "UPPER", "LOWER", "HAND", "FOOT");
    Set<String> expectedAccessoryEnabled =
        Set.of("NECK", "EAR", "FINGER", "BELT", "BELTACC");

    check(!enabledEquipmentSlots.isEmpty(), "equipment_slot_defaults.sql 必须解析出启用槽位");
    for (String slot : expectedAccessoryEnabled) {
      check(enabledEquipmentSlots.contains(slot),
          "equipment_slot_defaults.sql 应声明启用饰品槽位: " + slot);
      check(L064_AccessoryPartCanonicalGuard.isAccessoryPart(slot),
          "SQL 中启用的饰品槽位必须被胶囊识别: " + slot);
    }
    for (String slot : enabledEquipmentSlots) {
      boolean isKnownNonAccessory = expectedNonAccessoryEnabled.contains(slot);
      boolean isKnownAccessory = expectedAccessoryEnabled.contains(slot);
      check(isKnownNonAccessory || isKnownAccessory,
          "发现未分类的新增启用 EQUIPMENT_TAB 槽位，需显式核对饰品契约: " + slot);
      if (isKnownNonAccessory) {
        check(!L064_AccessoryPartCanonicalGuard.isAccessoryPart(slot),
            "SQL 中的非饰品槽位不得被误判为饰品: " + slot);
      }
    }
  }

  private static String loadEquipmentSlotDefaultsSql() throws IOException {
    try (InputStream stream =
        L064_AccessoryPartMismatchTest.class.getResourceAsStream("/equipment_slot_defaults.sql")) {
      if (stream != null) {
        return new String(stream.readAllBytes(), StandardCharsets.UTF_8);
      }
    }
    List<Path> candidates = List.of(
        Path.of("server-source/src/main/resources/equipment_slot_defaults.sql"),
        Path.of("src/main/resources/equipment_slot_defaults.sql"));
    for (Path candidate : candidates) {
      if (Files.isRegularFile(candidate)) {
        return Files.readString(candidate, StandardCharsets.UTF_8);
      }
    }
    throw new IOException("Unable to locate equipment_slot_defaults.sql on classpath or workspace");
  }

  private static void check(boolean condition, String message) {
    if (!condition) {
      throw new AssertionError("L064_AccessoryPartMismatchTest failed: " + message);
    }
  }
}
