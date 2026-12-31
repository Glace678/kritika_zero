/* 【模块职责】维护原版《疾风之刃》7 可转职母系职业树、5 外传黑名单与 CN_Ticket_ClassChange_* 权威规则。
 * 【上游入口与下游输出】供 L003ClassLineagePolicy 与 L003VoucherCatalog 在缺表或原版核验时只读查询。
 * 【线程模型与不变量】纯静态不可变常量与无副作用解析函数；千月姬仅开放血妖姬与魅罗刹，5 外传恒禁转。
 * 【安全修改指南（供人类与轻量 AI 阅读）】严禁私自扩增未开放分支或外传职业；变更后运行 L003VoucherAndLineageTest。
 */

package org.jfzr.expansion.l003;

import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

public final class L003VanillaLineageCatalog {
  public static final int DEFAULT_MIN_LEVEL = 15;
  public static final int ALL_LEVEL_MAX_LEVEL = 75;
  public static final int UNBOUNDED_MAX_LEVEL = 999;

  private static final Pattern ALL_LEVEL_GROUP_PATTERN =
      Pattern.compile("^CN_Ticket_ClassChange_AllLevel_Group_([A-Z0-9]{2})_\\d{2}(?:_(?:AC)?Bind)?$");
  private static final Pattern STANDARD_GROUP_PATTERN =
      Pattern.compile("^CN_Ticket_ClassChange_Group_([A-Z0-9]{2})_\\d{2}(?:_(?:AC)?Bind)?$");
  private static final Pattern ALL_LEVEL_TARGET_PATTERN =
      Pattern.compile("^CN_Ticket_ClassChange_AllLevel_Target_([A-Z0-9]{2})_\\d{2}(?:_(?:AC)?Bind)?$");
  private static final Pattern STANDARD_TARGET_PATTERN =
      Pattern.compile("^CN_Ticket_ClassChange_Target_([A-Z0-9]{2})_\\d{2}(?:_(?:AC)?Bind)?$");

  public enum VoucherKind {
    GROUP,
    TARGET
  }

  public record VanillaVoucherRule(
      String itemId,
      VoucherKind kind,
      String familyActionListId,
      Set<String> allowedBaseBranches,
      int minLevel,
      int maxLevel) {}

  private static final Set<String> SIDE_CHARACTER_FAMILIES =
      Set.of(
          "SIDECHARACTER1",
          "SIDECHARACTER2",
          "SIDECHARACTER3",
          "SIDECHARACTER4",
          "SIDECHARACTER5");

  private static final Map<String, Set<String>> CONVERTIBLE_FAMILY_BRANCHES =
      Map.of(
          "WARRIOR", Set.of("GLADIBERSERKER", "DOOMBLADE", "GIGONGSA"),
          "THIEF", Set.of("ASSASSIN", "RIPPER", "MISTRESSOFFENRIR"),
          "MAGICGUNNER", Set.of("DARKSTALKER", "ICEMAGICIAN", "ARCHITECT"),
          "F_SCYTHE_00", Set.of("F_SCYTHE_01", "F_SCYTHE_03"),
          "F_LOLITA_00", Set.of("F_LOLITA_01", "F_LOLITA_02", "F_LOLITA_03"),
          "MONK", Set.of("BLACKLORD", "GALAXYLORD", "FIGHTER"),
          "F_WARRIOR", Set.of("F_DOOMBLADE", "F_GIGONGSA"));

  private static final Set<String> ALL_LEVEL_MONK_BRANCHES = Set.of("BLACKLORD", "GALAXYLORD");

  private static final Map<String, String> GROUP_CODE_TO_FAMILY =
      Map.of(
          "WA", "WARRIOR",
          "TH", "THIEF",
          "MG", "MAGICGUNNER",
          "SC", "F_SCYTHE_00",
          "LO", "F_LOLITA_00",
          "MO", "MONK",
          "FW", "F_WARRIOR");

  private static final Map<String, String> TARGET_CODE_TO_BRANCH =
      Map.ofEntries(
          Map.entry("GB", "GLADIBERSERKER"),
          Map.entry("DB", "DOOMBLADE"),
          Map.entry("GI", "GIGONGSA"),
          Map.entry("AS", "ASSASSIN"),
          Map.entry("RI", "RIPPER"),
          Map.entry("MF", "MISTRESSOFFENRIR"),
          Map.entry("DS", "DARKSTALKER"),
          Map.entry("IM", "ICEMAGICIAN"),
          Map.entry("AR", "ARCHITECT"),
          Map.entry("TS", "F_SCYTHE_01"),
          Map.entry("VA", "F_SCYTHE_03"),
          Map.entry("L1", "F_LOLITA_01"),
          Map.entry("L2", "F_LOLITA_02"),
          Map.entry("L3", "F_LOLITA_03"),
          Map.entry("M1", "BLACKLORD"),
          Map.entry("M2", "GALAXYLORD"),
          Map.entry("M3", "FIGHTER"),
          Map.entry("FD", "F_DOOMBLADE"),
          Map.entry("FG", "F_GIGONGSA"));

  private static final Map<String, String> BRANCH_TO_FAMILY = buildBranchToFamily();

  private L003VanillaLineageCatalog() {}

  private static Map<String, String> buildBranchToFamily() {
    var map = new java.util.HashMap<String, String>();
    for (var entry : CONVERTIBLE_FAMILY_BRANCHES.entrySet()) {
      for (String branch : entry.getValue()) {
        map.put(branch, entry.getKey());
      }
    }
    return Map.copyOf(map);
  }

  public static String normalizeId(String raw) {
    if (raw == null) {
      return "";
    }
    return raw.trim().toUpperCase(Locale.ROOT);
  }

  public static String stripExSuffix(String classId) {
    String normalized = normalizeId(classId);
    if (normalized.endsWith("_EX") && normalized.length() > 3) {
      return normalized.substring(0, normalized.length() - 3);
    }
    return normalized;
  }

  public static boolean isExClass(String classId) {
    String normalized = normalizeId(classId);
    return normalized.endsWith("_EX") && normalized.length() > 3;
  }

  public static boolean isSideCharacter(String classId, String actionListId) {
    String baseClass = stripExSuffix(classId);
    String baseAction = stripExSuffix(actionListId);
    return SIDE_CHARACTER_FAMILIES.contains(baseClass)
        || SIDE_CHARACTER_FAMILIES.contains(baseAction);
  }

  public static boolean isConvertibleFamily(String actionListId) {
    return CONVERTIBLE_FAMILY_BRANCHES.containsKey(normalizeId(actionListId));
  }

  public static boolean isOpenVanillaBranch(String actionListId, String classId) {
    String family = normalizeId(actionListId);
    Set<String> branches = CONVERTIBLE_FAMILY_BRANCHES.get(family);
    if (branches == null) {
      return false;
    }
    return branches.contains(stripExSuffix(classId));
  }

  public static Set<String> branchesForFamily(String actionListId) {
    Set<String> branches = CONVERTIBLE_FAMILY_BRANCHES.get(normalizeId(actionListId));
    return branches == null ? Set.of() : branches;
  }

  public static String familyForBranch(String classId) {
    return BRANCH_TO_FAMILY.get(stripExSuffix(classId));
  }

  public static VanillaVoucherRule parseVanillaVoucher(String itemId) {
    if (itemId == null || itemId.isBlank()) {
      return null;
    }
    String trimmed = itemId.trim();
    Matcher allGroup = ALL_LEVEL_GROUP_PATTERN.matcher(trimmed);
    if (allGroup.matches()) {
      return resolveGroupRule(trimmed, allGroup.group(1), true);
    }
    Matcher stdGroup = STANDARD_GROUP_PATTERN.matcher(trimmed);
    if (stdGroup.matches()) {
      return resolveGroupRule(trimmed, stdGroup.group(1), false);
    }
    Matcher allTarget = ALL_LEVEL_TARGET_PATTERN.matcher(trimmed);
    if (allTarget.matches()) {
      return resolveTargetRule(trimmed, allTarget.group(1), true);
    }
    Matcher stdTarget = STANDARD_TARGET_PATTERN.matcher(trimmed);
    if (stdTarget.matches()) {
      return resolveTargetRule(trimmed, stdTarget.group(1), false);
    }
    return null;
  }

  private static VanillaVoucherRule resolveGroupRule(
      String itemId, String familyCode, boolean allLevel) {
    String family = GROUP_CODE_TO_FAMILY.get(familyCode);
    if (family == null) {
      return null;
    }
    Set<String> branches =
        allLevel && "MONK".equals(family)
            ? ALL_LEVEL_MONK_BRANCHES
            : CONVERTIBLE_FAMILY_BRANCHES.get(family);
    int maxLevel = allLevel ? ALL_LEVEL_MAX_LEVEL : UNBOUNDED_MAX_LEVEL;
    return new VanillaVoucherRule(
        itemId, VoucherKind.GROUP, family, branches, DEFAULT_MIN_LEVEL, maxLevel);
  }

  private static VanillaVoucherRule resolveTargetRule(
      String itemId, String targetCode, boolean allLevel) {
    String branch = TARGET_CODE_TO_BRANCH.get(targetCode);
    if (branch == null) {
      return null;
    }
    String family = BRANCH_TO_FAMILY.get(branch);
    int maxLevel = allLevel ? ALL_LEVEL_MAX_LEVEL : UNBOUNDED_MAX_LEVEL;
    return new VanillaVoucherRule(
        itemId, VoucherKind.TARGET, family, Set.of(branch), DEFAULT_MIN_LEVEL, maxLevel);
  }
}
