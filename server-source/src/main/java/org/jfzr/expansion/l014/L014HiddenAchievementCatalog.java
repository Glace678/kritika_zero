// 【模块职责】加载原版称号与子组元数据，并定义四类权威隐藏成就与子组阶梯奖励规则。
// 【上游入口与下游输出】供 L014HiddenAchievementEvaluator、L014HiddenAchievementLedger 与 L014TitleSubGroupNotifier 只读查询。
// 【线程模型与不变量】全部目录数据结构不可变，线程安全；100% 忠于原版 TitleInfo/TitleSubGroupInfo 门槛，不魔改数值。
// 【安全修改指南（供人类与轻量 AI 阅读）】新增原版称号或阶梯规则后运行 L014HiddenAchievementConcurrencyTest 验证门槛与子组映射。

package org.jfzr.expansion.l014;

import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

public final class L014HiddenAchievementCatalog {
  private static final String LOCALE_RESOURCE = "/locale_zh.json";
  private static final Pattern TITLE_LOCALE_ENTRY =
      Pattern.compile("\"(Title\\.(?:TitleInfo|TitleSubGroupInfo)\\.[^\"]+)\"\\s*:\\s*\"((?:\\\\.|[^\"\\\\])*)\"");

  private static final Set<String> CONQUER_DIFFICULTIES =
      Set.of("MASTER", "HELL", "UBERMASTER", "UBERHELL", "HERO", "CONQUER");
  private static final Set<String> MYTH_DIFFICULTIES =
      Set.of(
          "MYTH",
          "INFINITE_MYTH_1",
          "INFINITE_MYTH_2",
          "INFINITE_MYTH_3",
          "INFINITE_MYTH_4",
          "INFINITE_MYTH_5",
          "INFINITE_MYTH_6",
          "INFINITE_MYTH_7",
          "INFINITE_MYTH_8",
          "INFINITE_MYTH_9",
          "INFINITE_MYTH_10",
          "INFINITE_MYTH_END");

  public enum ConditionKind {
    NO_HIT_SOLO_BOSS,
    COMBO_THOUSAND,
    CODEX_FULL_COLLECTION,
    MEMORIAL_EVENT_WINDOW
  }

  public record RewardItemSpec(String itemId, int quantity) {
    public RewardItemSpec {
      if (itemId != null && !itemId.isBlank() && quantity <= 0) {
        throw new IllegalArgumentException("Reward item quantity must be positive");
      }
    }

    public boolean present() {
      return itemId != null && !itemId.isBlank() && quantity > 0;
    }
  }

  public record HiddenAchievementRule(
      String achievementId, String titleId, String subGroupId, int milestoneStep,
      ConditionKind conditionKind, String requiredStageId, Set<String> allowedDifficulties,
      float maxClearTimeSec, int maxHitCount, int maxDeathCount, int minCombo, int maxPartySize,
      String codexCategoryId, String eventId, long windowStartEpochSec, long windowEndEpochSec,
      RewardItemSpec directReward) {
    public boolean matchesDifficulty(String difficulty) {
      if (allowedDifficulties == null || allowedDifficulties.isEmpty()) {
        return true;
      }
      return difficulty != null
          && !difficulty.isBlank()
          && allowedDifficulties.contains(difficulty.trim().toUpperCase(Locale.ROOT));
    }

    public boolean matchesStage(String stageId) {
      if (requiredStageId == null || requiredStageId.isBlank()) {
        return true;
      }
      return stageId != null && !stageId.isBlank() && requiredStageId.equalsIgnoreCase(stageId.trim());
    }
  }

  public record SubGroupStepSpec(
      int step, int requiredTitleCount, RewardItemSpec rewardBox, Map<String, Float> statusBonuses) {
    public SubGroupStepSpec {
      if (step <= 0 || requiredTitleCount <= 0) {
        throw new IllegalArgumentException("SubGroup step and requiredTitleCount must be positive");
      }
      statusBonuses = statusBonuses == null ? Map.of() : Map.copyOf(statusBonuses);
    }
  }

  public record SubGroupRule(
      String subGroupId, List<String> memberTitleIds, List<SubGroupStepSpec> steps) {
    public SubGroupRule {
      if (subGroupId == null || subGroupId.isBlank()) {
        throw new IllegalArgumentException("subGroupId must not be blank");
      }
      memberTitleIds = List.copyOf(memberTitleIds);
      steps = List.copyOf(steps);
    }

    public int completionThreshold() {
      return memberTitleIds.size();
    }
  }

  private final Map<String, String> titleNames;
  private final Map<String, String> titleDescriptions;
  private final Map<String, String> subGroupNames;
  private final List<HiddenAchievementRule> rules;
  private final Map<String, SubGroupRule> subGroupRules;

  private static volatile L014HiddenAchievementCatalog defaultInstance;

  private L014HiddenAchievementCatalog(
      Map<String, String> titleNames,
      Map<String, String> titleDescriptions,
      Map<String, String> subGroupNames,
      List<HiddenAchievementRule> rules,
      Map<String, SubGroupRule> subGroupRules) {
    this.titleNames = Collections.unmodifiableMap(titleNames);
    this.titleDescriptions = Collections.unmodifiableMap(titleDescriptions);
    this.subGroupNames = Collections.unmodifiableMap(subGroupNames);
    this.rules = List.copyOf(rules);
    this.subGroupRules = Collections.unmodifiableMap(subGroupRules);
  }

  public static L014HiddenAchievementCatalog loadDefault() {
    L014HiddenAchievementCatalog cached = defaultInstance;
    if (cached != null) {
      return cached;
    }
    synchronized (L014HiddenAchievementCatalog.class) {
      if (defaultInstance == null) {
        defaultInstance = buildCatalog(defaultRules(), defaultSubGroupRules());
      }
      return defaultInstance;
    }
  }

  public static L014HiddenAchievementCatalog of(
      List<HiddenAchievementRule> customRules, List<SubGroupRule> customSubGroups) {
    Objects.requireNonNull(customRules, "customRules");
    Objects.requireNonNull(customSubGroups, "customSubGroups");
    Map<String, SubGroupRule> sgMap = new LinkedHashMap<>();
    for (SubGroupRule sg : customSubGroups) {
      sgMap.put(sg.subGroupId(), sg);
    }
    return buildCatalog(customRules, sgMap);
  }

  private static L014HiddenAchievementCatalog buildCatalog(
      List<HiddenAchievementRule> rules, Map<String, SubGroupRule> subGroups) {
    Map<String, String> tNames = new LinkedHashMap<>();
    Map<String, String> tDescs = new LinkedHashMap<>();
    Map<String, String> sgNames = new LinkedHashMap<>();
    loadLocaleMetadata(tNames, tDescs, sgNames);
    return new L014HiddenAchievementCatalog(tNames, tDescs, sgNames, rules, subGroups);
  }

  public List<HiddenAchievementRule> rules() {
    return rules;
  }

  public List<HiddenAchievementRule> rulesByKind(ConditionKind kind) {
    List<HiddenAchievementRule> matched = new ArrayList<>();
    for (HiddenAchievementRule rule : rules) {
      if (rule.conditionKind() == kind) {
        matched.add(rule);
      }
    }
    return List.copyOf(matched);
  }

  public SubGroupRule subGroupRule(String subGroupId) {
    return subGroupId == null ? null : subGroupRules.get(subGroupId);
  }

  public Map<String, SubGroupRule> subGroupRules() {
    return subGroupRules;
  }

  public String titleName(String titleId) {
    return titleNames.getOrDefault(titleId, titleId);
  }

  public String titleDescription(String titleId) {
    return titleDescriptions.getOrDefault(titleId, "");
  }

  public String subGroupName(String subGroupId) {
    return subGroupNames.getOrDefault(subGroupId, subGroupId);
  }

  public int loadedTitleLocaleCount() {
    return titleNames.size();
  }

  public int loadedSubGroupLocaleCount() {
    return subGroupNames.size();
  }

  private static List<HiddenAchievementRule> defaultRules() {
    List<HiddenAchievementRule> list = new ArrayList<>();
    // 1) 无伤/少伤单刷极限首领（100% 忠于原版 locale_zh.json 条件）
    list.add(
        soloBossRule("ACH_TITLEB_4_6", "TitleB_4_6", "TitleB_4", "Stage_Borg", CONQUER_DIFFICULTIES, 300.0f, 15));
    String[][] hardCoreSpecs = {
      {"Title_HardCore_1_05", "Title_HardCoreSet_1_01", "Stage_HardCore_1"},
      {"Title_HardCore_2_05", "Title_HardCoreSet_1_02", "Stage_HardCore_2"},
      {"Title_HardCore_3_05", "Title_HardCoreSet_2_01", "Stage_HardCore_3"},
      {"Title_HardCore_4_05", "Title_HardCoreSet_2_02", "Stage_HardCore_4"},
      {"Title_HardCore_5_05", "Title_HardCoreSet_3_01", "Stage_HardCore_5"},
      {"Title_HardCore_6_05", "Title_HardCoreSet_3_02", "Stage_HardCore_6"},
      {"Title_HardCore_7_05", "Title_HardCoreSet_4_01", "Stage_HardCore_7"},
      {"Title_HardCore_8_05", "Title_HardCoreSet_4_02", "Stage_HardCore_8"}
    };
    for (String[] spec : hardCoreSpecs) {
      String id = "ACH_" + spec[0].toUpperCase(Locale.ROOT);
      list.add(soloBossRule(id, spec[0], spec[1], spec[2], MYTH_DIFFICULTIES, 0.0f, Integer.MAX_VALUE));
    }
    // 2) 连击破千权威判定
    list.add(
        new HiddenAchievementRule(
            "ACH_COMBO_1000", "TitleB_5_1", "TitleB_5", 1, ConditionKind.COMBO_THOUSAND,
            "", Set.of(), 0.0f, Integer.MAX_VALUE, Integer.MAX_VALUE, 1000, Integer.MAX_VALUE,
            "", "", 0L, 0L, null));
    // 3) 图鉴全收集权威判定
    list.add(
        new HiddenAchievementRule(
            "ACH_CODEX_FULL_STARTER", "TitleB_6_1", "TitleB_6", 1, ConditionKind.CODEX_FULL_COLLECTION,
            "", Set.of(), 0.0f, Integer.MAX_VALUE, Integer.MAX_VALUE, 0, Integer.MAX_VALUE,
            "CODEX_ALL", "", 0L, 0L, null));
    // 4) 历史纪念绝版称号（严格绑定服务端活动窗，逾期仅允许 GM 审计授予）
    list.add(
        memorialRule(
            "ACH_MEMORIAL_OBT7", "ACBind_Title_Rare_OBT7", "Title_Event",
            "EVENT_OBT_7TH_ANNIVERSARY", 1_625_097_600L, 1_627_776_000L));
    list.add(
        memorialRule(
            "ACH_MEMORIAL_2019_NATIONAL", "CashTitle_2019GoldNationalDay_03", "Title2019NationalDay",
            "EVENT_2019_NATIONAL_DAY", 1_569_888_000L, 1_571_097_600L));
    return List.copyOf(list);
  }

  private static HiddenAchievementRule soloBossRule(
      String achievementId, String titleId, String subGroupId, String stageId,
      Set<String> difficulties, float maxClearTimeSec, int maxHitCount) {
    return new HiddenAchievementRule(
        achievementId, titleId, subGroupId, 1, ConditionKind.NO_HIT_SOLO_BOSS,
        stageId, difficulties, maxClearTimeSec, maxHitCount, 0, 0, 1, "", "", 0L, 0L, null);
  }

  private static HiddenAchievementRule memorialRule(
      String achievementId, String titleId, String subGroupId,
      String eventId, long windowStartEpochSec, long windowEndEpochSec) {
    return new HiddenAchievementRule(
        achievementId, titleId, subGroupId, 1, ConditionKind.MEMORIAL_EVENT_WINDOW,
        "", Set.of(), 0.0f, Integer.MAX_VALUE, Integer.MAX_VALUE, 0, Integer.MAX_VALUE,
        "", eventId, windowStartEpochSec, windowEndEpochSec, null);
  }

  private static Map<String, SubGroupRule> defaultSubGroupRules() {
    Map<String, SubGroupRule> map = new LinkedHashMap<>();
    addSimpleSubGroup(map, "TitleB_4", List.of("TitleB_4_6"), Map.of("AttackPower", 120.0f));
    addSimpleSubGroup(map, "TitleB_5", List.of("TitleB_5_1"), Map.of("CriticalRating", 50.0f));
    addSimpleSubGroup(map, "TitleB_6", List.of("TitleB_6_1"), Map.of("Strength", 30.0f));
    addSimpleSubGroup(map, "Title_Event", List.of("ACBind_Title_Rare_OBT7"), Map.of("AttackPower", 60.0f));
    addSimpleSubGroup(
        map,
        "Title2019NationalDay",
        List.of("CashTitle_2019GoldNationalDay_03"),
        Map.of("AttackPower", 40.0f));
    String[][] hardCoreGroups = {
      {"Title_HardCoreSet_1_01", "Title_HardCore_1_05"},
      {"Title_HardCoreSet_1_02", "Title_HardCore_2_05"},
      {"Title_HardCoreSet_2_01", "Title_HardCore_3_05"},
      {"Title_HardCoreSet_2_02", "Title_HardCore_4_05"},
      {"Title_HardCoreSet_3_01", "Title_HardCore_5_05"},
      {"Title_HardCoreSet_3_02", "Title_HardCore_6_05"},
      {"Title_HardCoreSet_4_01", "Title_HardCore_7_05"},
      {"Title_HardCoreSet_4_02", "Title_HardCore_8_05"}
    };
    for (String[] pair : hardCoreGroups) {
      addSimpleSubGroup(map, pair[0], List.of(pair[1]), Map.of("AttackPower", 150.0f));
    }
    return map;
  }

  private static void addSimpleSubGroup(
      Map<String, SubGroupRule> map,
      String subGroupId,
      List<String> memberTitles,
      Map<String, Float> statusBonuses) {
    List<String> uniqueMembers = List.copyOf(new LinkedHashSet<>(memberTitles));
    SubGroupStepSpec step1 = new SubGroupStepSpec(1, 1, null, statusBonuses);
    map.put(subGroupId, new SubGroupRule(subGroupId, uniqueMembers, List.of(step1)));
  }

  private static void loadLocaleMetadata(
      Map<String, String> titleNames,
      Map<String, String> titleDescriptions,
      Map<String, String> subGroupNames) {
    try (InputStream stream = L014HiddenAchievementCatalog.class.getResourceAsStream(LOCALE_RESOURCE)) {
      if (stream == null) {
        return;
      }
      String content = new String(stream.readAllBytes(), StandardCharsets.UTF_8);
      Matcher matcher = TITLE_LOCALE_ENTRY.matcher(content);
      while (matcher.find()) {
        recordLocaleEntry(
            matcher.group(1), unescapeJson(matcher.group(2)), titleNames, titleDescriptions, subGroupNames);
      }
    } catch (IOException failure) {
      throw new IllegalStateException("Failed to load " + LOCALE_RESOURCE, failure);
    }
  }

  private static void recordLocaleEntry(
      String key,
      String value,
      Map<String, String> titleNames,
      Map<String, String> titleDescriptions,
      Map<String, String> subGroupNames) {
    String[] parts = key.split("\\.");
    if (parts.length < 4) {
      return;
    }
    if ("TitleInfo".equals(parts[1])) {
      if ("Name".equals(parts[3])) {
        titleNames.put(parts[2], value);
      } else if ("ActiveConditionDescription".equals(parts[3])) {
        titleDescriptions.put(parts[2], value);
      }
    } else if ("TitleSubGroupInfo".equals(parts[1]) && "Name".equals(parts[3])) {
      subGroupNames.put(parts[2], value);
    }
  }

  private static String unescapeJson(String raw) {
    if (raw.indexOf('\\') < 0) {
      return raw;
    }
    StringBuilder out = new StringBuilder(raw.length());
    for (int i = 0; i < raw.length(); i++) {
      char ch = raw.charAt(i);
      if (ch == '\\' && i + 1 < raw.length()) {
        char next = raw.charAt(++i);
        out.append(decodeEscape(next));
      } else {
        out.append(ch);
      }
    }
    return out.toString();
  }

  private static char decodeEscape(char escaped) {
    return switch (escaped) {
      case 'n' -> '\n';
      case 'r' -> '\r';
      case 't' -> '\t';
      case '"' -> '"';
      case '\\' -> '\\';
      default -> escaped;
    };
  }
}
