// 【模块职责】加载原版称号与子组元数据，并定义四类权威隐藏成就与子组阶梯奖励规则。
// 【上游入口与下游输出】供 L014HiddenAchievementEvaluator、L014HiddenAchievementLedger 与 L014TitleSubGroupNotifier 只读查询。
// 【线程模型与不变量】全部目录数据结构不可变，线程安全；100% 忠于原版 TitleInfo/TitleSubGroupInfo 门槛，缺权威数值时 fail-closed 不魔改。
// 【安全修改指南（供人类与轻量 AI 阅读）】新增原版称号或阶梯规则后运行 L014HiddenAchievementCatalogFidelityTest 与 L014HiddenAchievementConcurrencyTest。

package org.jfzr.expansion.l014;

import java.nio.file.Path;
import java.sql.Connection;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import org.jfzr.data.Database;
import org.jfzr.expansion.l014.L014TitleMetadataLoader.LocaleBundle;
import org.jfzr.expansion.l014.L014TitleMetadataLoader.SubGroupLoadResult;

public final class L014HiddenAchievementCatalog {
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
      if (stageId == null || stageId.isBlank()) {
        return false;
      }
      String candidate = stageId.trim();
      for (String allowed : requiredStageId.split("\\|")) {
        if (!allowed.isBlank() && allowed.trim().equalsIgnoreCase(candidate)) {
          return true;
        }
      }
      return false;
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

    public boolean hasAuthoritativeSteps() {
      return !memberTitleIds.isEmpty() && !steps.isEmpty();
    }
  }

  private final Map<String, String> titleNames;
  private final Map<String, String> titleDescriptions;
  private final Map<String, String> subGroupNames;
  private final List<HiddenAchievementRule> rules;
  private final Map<String, SubGroupRule> subGroupRules;
  private final Map<String, String> failClosedReasons;

  private static volatile L014HiddenAchievementCatalog defaultInstance;

  private L014HiddenAchievementCatalog(
      LocaleBundle locale,
      List<HiddenAchievementRule> rules,
      Map<String, SubGroupRule> subGroupRules,
      Map<String, String> failClosedReasons) {
    this.titleNames = locale.titleNames();
    this.titleDescriptions = locale.titleDescriptions();
    this.subGroupNames = locale.subGroupNames();
    this.rules = List.copyOf(rules);
    this.subGroupRules = Collections.unmodifiableMap(subGroupRules);
    this.failClosedReasons = Collections.unmodifiableMap(failClosedReasons);
  }

  public static L014HiddenAchievementCatalog loadDefault() {
    L014HiddenAchievementCatalog cached = defaultInstance;
    if (cached != null) {
      return cached;
    }
    synchronized (L014HiddenAchievementCatalog.class) {
      if (defaultInstance == null) {
        LocaleBundle locale = L014TitleMetadataLoader.loadLocaleMetadata();
        List<HiddenAchievementRule> rules = defaultRules();
        SubGroupLoadResult loaded =
            L014TitleMetadataLoader.buildLocaleFailClosedSubGroups(
                locale, collectReferencedSubGroups(rules));
        defaultInstance =
            new L014HiddenAchievementCatalog(
                locale, rules, loaded.subGroupRules(), loaded.failClosedReasons());
      }
      return defaultInstance;
    }
  }

  public static L014HiddenAchievementCatalog loadFromDatabase(Database db) throws SQLException {
    Objects.requireNonNull(db, "db");
    try (Connection conn = db.open()) {
      return loadFromDatabase(conn);
    }
  }

  public static L014HiddenAchievementCatalog loadFromDatabase(Connection conn) throws SQLException {
    LocaleBundle locale = L014TitleMetadataLoader.loadLocaleMetadata();
    List<HiddenAchievementRule> rules = defaultRules();
    SubGroupLoadResult loaded =
        L014TitleMetadataLoader.loadSubGroupsFromDatabase(
            conn, locale, collectReferencedSubGroups(rules));
    return new L014HiddenAchievementCatalog(
        locale, rules, loaded.subGroupRules(), loaded.failClosedReasons());
  }

  public static L014HiddenAchievementCatalog loadFromStaticSource(Path titleSubGroupXmlPath)
      throws Exception {
    LocaleBundle locale = L014TitleMetadataLoader.loadLocaleMetadata();
    List<HiddenAchievementRule> rules = defaultRules();
    SubGroupLoadResult loaded =
        L014TitleMetadataLoader.loadSubGroupsFromXml(
            titleSubGroupXmlPath, locale, collectReferencedSubGroups(rules));
    return new L014HiddenAchievementCatalog(
        locale, rules, loaded.subGroupRules(), loaded.failClosedReasons());
  }

  public static L014HiddenAchievementCatalog of(
      List<HiddenAchievementRule> customRules, List<SubGroupRule> customSubGroups) {
    Objects.requireNonNull(customRules, "customRules");
    Objects.requireNonNull(customSubGroups, "customSubGroups");
    Map<String, SubGroupRule> sgMap = new LinkedHashMap<>();
    Map<String, String> failClosed = new LinkedHashMap<>();
    for (SubGroupRule sg : customSubGroups) {
      sgMap.put(sg.subGroupId(), sg);
      if (!sg.hasAuthoritativeSteps()) {
        failClosed.put(sg.subGroupId(), "custom subgroup lacks authoritative members or steps");
      }
    }
    LocaleBundle locale = L014TitleMetadataLoader.loadLocaleMetadata();
    return new L014HiddenAchievementCatalog(locale, customRules, sgMap, failClosed);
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

  public String failClosedReason(String subGroupId) {
    return subGroupId == null ? null : failClosedReasons.get(subGroupId);
  }

  public Map<String, String> failClosedSubGroups() {
    return failClosedReasons;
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

  private static Set<String> collectReferencedSubGroups(List<HiddenAchievementRule> rules) {
    Set<String> ids = new LinkedHashSet<>();
    for (HiddenAchievementRule rule : rules) {
      if (rule.subGroupId() != null && !rule.subGroupId().isBlank()) {
        ids.add(rule.subGroupId());
      }
    }
    return ids;
  }

  private static List<HiddenAchievementRule> defaultRules() {
    List<HiddenAchievementRule> list = new ArrayList<>();
    // 1) 无伤/少伤单刷极限首领（100% 对齐 locale_zh.json 原版真实关卡 ID）
    list.add(
        soloBossRule(
            "ACH_TITLEB_4_6",
            "TitleB_4_6",
            "TitleB_4",
            "Rg07Stage42",
            CONQUER_DIFFICULTIES,
            300.0f,
            15));
    String[][] hardCoreSpecs = {
      {"Title_HardCore_1_05", "Title_HardCoreSet_1_01", "Rg08_Ed16|Rg08_Ed01"},
      {"Title_HardCore_2_05", "Title_HardCoreSet_1_02", "Rg08_Ed17|Rg08_Ed02"},
      {"Title_HardCore_3_05", "Title_HardCoreSet_2_01", "Rg08_Ed18|Rg08_Ed06"},
      {"Title_HardCore_4_05", "Title_HardCoreSet_2_02", "Rg08_Ed19"},
      {"Title_HardCore_5_05", "Title_HardCoreSet_3_01", "Rg09_Ed01"},
      {"Title_HardCore_6_05", "Title_HardCoreSet_3_02", "Rg09_Ed02"},
      {"Title_HardCore_7_05", "Title_HardCoreSet_4_01", "Rg09_Ed04"},
      {"Title_HardCore_8_05", "Title_HardCoreSet_4_02", "Rg09_Ed05"}
    };
    for (String[] spec : hardCoreSpecs) {
      String id = "ACH_" + spec[0].toUpperCase(Locale.ROOT);
      list.add(
          soloBossRule(
              id, spec[0], spec[1], spec[2], MYTH_DIFFICULTIES, 0.0f, Integer.MAX_VALUE));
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
            "ACH_CODEX_FULL_STARTER", "TitleB_6_1", "TitleB_6", 1,
            ConditionKind.CODEX_FULL_COLLECTION,
            "", Set.of(), 0.0f, Integer.MAX_VALUE, Integer.MAX_VALUE, 0, Integer.MAX_VALUE,
            "CODEX_ALL", "", 0L, 0L, null));
    // 4) 历史纪念绝版称号（严格绑定服务端活动窗，逾期仅允许 GM 审计授予）
    list.add(
        memorialRule(
            "ACH_MEMORIAL_OBT7", "ACBind_Title_Rare_OBT7", "Title_Event",
            "EVENT_OBT_7TH_ANNIVERSARY", 1_625_097_600L, 1_627_776_000L));
    list.add(
        memorialRule(
            "ACH_MEMORIAL_2019_NATIONAL", "CashTitle_2019GoldNationalDay_03",
            "Title2019NationalDay", "EVENT_2019_NATIONAL_DAY", 1_569_888_000L, 1_571_097_600L));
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
}
