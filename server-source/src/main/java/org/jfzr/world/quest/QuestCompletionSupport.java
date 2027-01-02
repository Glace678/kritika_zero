/* 【模块职责】统一定义服务端可推进的 CompleteCondition 与子目标白名单，作为接取与完成的单一真源。
 * 【上游入口与下游输出】QuestActionCoordinator、QuestAcceptanceRules、QuestCollectionProgress、QuestAvailabilityRegistrar 与 QuestDeadlockDoctor 共用。
 * 【线程模型与不变量】纯无状态静态规则校验；不访问数据库、不修改存档、不放宽原版 SDB 条件。
 * 【安全修改指南（供人类与轻量 AI 阅读）】新增或放宽支持字段前先落盘对应推进器，并重跑 QuestSubObjectivesRegression。
 */

package org.jfzr.world.quest;

import java.util.Locale;
import java.util.Set;
import java.util.regex.Pattern;
import org.jfzr.data.dao.QuestEnhancementObjective;
import org.jfzr.data.dao.QuestRulesDao;

public final class QuestCompletionSupport {
  public static final Set<String> COMPLETION_FIELDS = Set.of(
      "MinimumDifficulty", "Classes", "Items", "NpcConditions", "StageConditions",
      "StageEnterCount", "IsAllowExpirableItems");
  public static final Set<String> STAGE_FIELDS = Set.of(
      "EnterCount", "ClearCount", "ClearAllSector", "Multikills", "Chains", "GotHitBySpecificNpcs");
  public static final Set<String> SUPPORTED_NPC_TYPES = Set.of("ID", "RANK", "RACE", "GROUP");
  private static final Set<String> TRIVIAL_TEXT = Set.of("", "0", "false", "NONE", "(0, 0)", "(0,0)");
  private static final Pattern ATTRIBUTE_KEY = Pattern.compile("[A-Za-z0-9_.-]+");

  private QuestCompletionSupport() {}

  public static boolean meaningful(QuestRulesDao.Value value) {
    return !value.children().isEmpty() || !TRIVIAL_TEXT.contains(value.text());
  }

  public static boolean isSupportedNpcType(String type) {
    return type != null && SUPPORTED_NPC_TYPES.contains(type.toUpperCase(Locale.ROOT));
  }

  public static String unsupportedField(QuestRulesDao.Rule rule) {
    if (rule == null) {
      return "";
    }
    for (QuestRulesDao.Value field : rule.complete().children()) {
      String issue = unsupportedCompleteField(rule, field);
      if (!issue.isEmpty()) {
        return issue;
      }
    }
    return "";
  }

  private static String unsupportedCompleteField(QuestRulesDao.Rule rule, QuestRulesDao.Value field) {
    String name = field.name();
    if ("EnhanceItems".equals(name)) {
      return meaningful(field) && QuestEnhancementObjective.read(rule) == null ? name : "";
    }
    if ("Items".equals(name)) {
      return hasInvalidItems(field) ? name : "";
    }
    if ("NpcConditions".equals(name)) {
      return unsupportedNpcConditions(rule, field);
    }
    if ("StageConditions".equals(name)) {
      return unsupportedStageConditions(field);
    }
    if (!COMPLETION_FIELDS.contains(name) && meaningful(field)) {
      return name;
    }
    return "";
  }

  private static String unsupportedNpcConditions(QuestRulesDao.Rule rule, QuestRulesDao.Value field) {
    for (QuestRulesDao.Value objective : field.children()) {
      if (objective.number(QuestSummonRequirement.FIELD, 0L) > 0) {
        if (QuestSummonRequirement.find(rule).isEmpty()) {
          return "NpcConditions";
        }
        continue;
      }
      String rawType = objective.value("Type");
      if (rawType.isBlank() || rawType.equalsIgnoreCase("NONE")) {
        if (hasUnexpectedEmptyTypeField(objective)) {
          return "NpcConditions";
        }
        continue;
      }
      String kind = rawType.toUpperCase(Locale.ROOT);
      if (!SUPPORTED_NPC_TYPES.contains(kind) || !validNpcKey(kind, objective.value("Key"))) {
        return "NpcConditions";
      }
    }
    return "";
  }

  private static boolean hasUnexpectedEmptyTypeField(QuestRulesDao.Value objective) {
    for (QuestRulesDao.Value child : objective.children()) {
      String name = child.name();
      if ("Type".equals(name) || "ApprovedStages".equals(name)) {
        continue;
      }
      if (meaningful(child)) {
        return true;
      }
    }
    return false;
  }

  private static boolean validNpcKey(String kind, String key) {
    if (key == null || key.isBlank() || key.indexOf(0) >= 0) {
      return false;
    }
    if ("ID".equals(kind)) {
      return true;
    }
    return ATTRIBUTE_KEY.matcher(key).matches();
  }

  private static String unsupportedStageConditions(QuestRulesDao.Value stageConditions) {
    for (QuestRulesDao.Value stage : stageConditions.children()) {
      String issue = unsupportedStageValue(stage.child("value"));
      if (!issue.isEmpty()) {
        return issue;
      }
    }
    return "";
  }

  private static String unsupportedStageValue(QuestRulesDao.Value stageValue) {
    for (QuestRulesDao.Value field : stageValue.children()) {
      String name = field.name();
      if ("Multikills".equals(name) || "Chains".equals(name)) {
        if (hasInvalidPositiveIntPairs(field)) {
          return name;
        }
        continue;
      }
      if ("GotHitBySpecificNpcs".equals(name)) {
        if (hasSpecificNpcHitCondition(field)) {
          return name;
        }
        continue;
      }
      if (!STAGE_FIELDS.contains(name) && meaningful(field)) {
        return name;
      }
    }
    return "";
  }

  private static boolean hasInvalidItems(QuestRulesDao.Value items) {
    for (QuestRulesDao.Value child : items.children()) {
      String key = child.value("key");
      if (!"pair".equals(child.type())
          || key.isBlank()
          || key.indexOf(0) >= 0
          || !isPositiveInt(child.value("value"))) {
        return true;
      }
    }
    return false;
  }

  private static boolean hasInvalidPositiveIntPairs(QuestRulesDao.Value mapField) {
    for (QuestRulesDao.Value child : mapField.children()) {
      if (!"pair".equals(child.type())
          || !isPositiveInt(child.value("key"))
          || !isPositiveInt(child.value("value"))) {
        return true;
      }
    }
    return false;
  }

  private static boolean hasSpecificNpcHitCondition(QuestRulesDao.Value gotHit) {
    for (QuestRulesDao.Value condition : gotHit.children()) {
      boolean globalCap = condition.value("Type").equalsIgnoreCase("NONE")
          && condition.value("Key").isBlank()
          && isPositiveInt(condition.value("GotHitCount"))
          && !hasUnexpectedHitField(condition);
      if (!globalCap) {
        return true;
      }
    }
    return false;
  }

  private static boolean hasUnexpectedHitField(QuestRulesDao.Value condition) {
    for (QuestRulesDao.Value child : condition.children()) {
      String name = child.name();
      if ("Type".equals(name) || "Key".equals(name) || "GotHitCount".equals(name)) {
        continue;
      }
      if (meaningful(child)) {
        return true;
      }
    }
    return false;
  }

  private static boolean isPositiveInt(String raw) {
    if (raw == null || raw.isEmpty()) {
      return false;
    }
    long value = 0L;
    for (int i = 0; i < raw.length(); i++) {
      char ch = raw.charAt(i);
      if (ch < '0' || ch > '9') {
        return false;
      }
      value = value * 10L + (ch - '0');
      if (value > Integer.MAX_VALUE) {
        return false;
      }
    }
    return value > 0L;
  }
}
