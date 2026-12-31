// 【模块职责】提供 L059 全职业技能强校验与快捷栏被动/跨职禁入独立安全胶囊。
// 【上游入口与下游输出】供 SkillCast、QuickSlotDao 与 ClassSkillSlots 接线调用；返回显式放行或拒绝裁决。
// 【线程模型与不变量】无状态不可变工具类，线程安全；缺失职业约束默认 fail-closed，只读校验不改写数据库。
// 【安全修改指南（供人类与轻量 AI 阅读）】修改后运行 server-source/build.py 与 L059_SkillCooldownCancelFuzzTest。
package org.jfzr.redteam.guards;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.HashSet;
import java.util.Locale;
import java.util.Set;

/**
 * L059 独立安全胶囊：对主动施法与快捷栏绑定执行全职业 fail-closed 强校验，
 * 严禁被动/非主动技能进入主动施法或快捷栏，并拒绝缺失职业字段与跨职业残留技能。
 */
public final class L059_ClassAndSkillTypeGuard {
  public static final String REASON_ALLOWED = "ALLOWED";
  public static final String REASON_INVALID_INPUT = "INVALID_ACTOR_OR_SKILL";
  public static final String REASON_PASSIVE_FORBIDDEN = "PASSIVE_AS_ACTIVE_FORBIDDEN";
  public static final String REASON_MISSING_CLASS_CONSTRAINT = "MISSING_CLASS_CONSTRAINT";
  public static final String REASON_CLASS_MISMATCH = "CLASS_MISMATCH";
  public static final String REASON_SKILL_NOT_LEARNED = "SKILL_NOT_LEARNED";
  public static final String REASON_INVALID_SKILL_LEVEL = "INVALID_SKILL_LEVEL";
  public static final String REASON_LEVEL_PREREQUISITE_NOT_MET = "LEVEL_PREREQUISITE_NOT_MET";
  public static final String REASON_QUICK_SLOT_UNLEARNED = "QUICK_SLOT_UNLEARNED_OR_UNKNOWN";
  public static final String REASON_AMBIGUOUS_BINDING = "AMBIGUOUS_QUICK_SLOT_BINDING";

  public static final Set<String> DEFAULT_COMMON_SKILL_WHITELIST = Set.of(
      "COMMON_DASH",
      "COMMON_EVASION",
      "COMMON_EMERGENCY_ESCAPE",
      "COMMON_STAND_UP",
      "COMMON_BREAK_FALL");

  private static final String QUICK_SLOT_BINDING_SQL = """
      SELECT cs.level, ci.Id, s.SkillType,
             COALESCE(s.OwnerClassType, ''),
             COALESCE(s.UsableClassTypeList, '')
      FROM character_skill cs
      JOIN game_character gc ON gc.id = cs.character_id
      JOIN ClassInfo ci ON CAST(ci.ClassType AS INTEGER) = gc.class_id
      JOIN Skill s ON s.Id = cs.skill_id
      WHERE cs.character_id = ? AND cs.skill_id = ? AND gc.delete_at IS NULL
      """;

  private L059_ClassAndSkillTypeGuard() {}

  public record GuardVerdict(boolean allowed, String reasonCode, String detail) {
    public static GuardVerdict allow(String detail) {
      return new GuardVerdict(true, REASON_ALLOWED, detail);
    }

    public static GuardVerdict deny(String reasonCode, String detail) {
      return new GuardVerdict(false, reasonCode, detail);
    }
  }

  /**
   * 校验角色主动施法资格：
   * 1. 严禁 PASSIVE 或任意非 ACTIVE 技能进入主动施法；
   * 2. ownerClassType 与 usableClassTypes 均为空且不在显式 COMMON 白名单内时 fail-closed 拒绝；
   * 3. 严格校验 actorClassId 属于职业约束集合，且已学等级与角色等级前置均合法。
   */
  public static GuardVerdict validateCastEligibility(
      String actorClassId,
      int actorLevel,
      String skillId,
      String skillType,
      String ownerClassType,
      Set<String> usableClassTypes,
      int learnedLevel,
      int maxLevel,
      int minLevelToLearn,
      int learnInterval) {
    return validateCastEligibility(
        actorClassId,
        actorLevel,
        skillId,
        skillType,
        ownerClassType,
        usableClassTypes,
        learnedLevel,
        maxLevel,
        minLevelToLearn,
        learnInterval,
        DEFAULT_COMMON_SKILL_WHITELIST);
  }

  public static GuardVerdict validateCastEligibility(
      String actorClassId,
      int actorLevel,
      String skillId,
      String skillType,
      String ownerClassType,
      Set<String> usableClassTypes,
      int learnedLevel,
      int maxLevel,
      int minLevelToLearn,
      int learnInterval,
      Set<String> commonSkillWhitelist) {
    String cleanActorClass = normalizeClassId(actorClassId);
    String cleanSkillId = normalizeToken(skillId);
    if (cleanActorClass.isEmpty() || cleanSkillId.isEmpty()
        || actorLevel <= 0 || maxLevel < 1 || minLevelToLearn < 0 || learnInterval < 0) {
      return GuardVerdict.deny(REASON_INVALID_INPUT, "无效角色职业、技能编号或等级参数");
    }
    if (!isActiveSkillType(skillType)) {
      return GuardVerdict.deny(REASON_PASSIVE_FORBIDDEN, "禁止非 ACTIVE/被动技能进入主动施法: " + cleanSkillId);
    }
    GuardVerdict classVerdict = validateClassConstraint(
        cleanActorClass, cleanSkillId, ownerClassType, usableClassTypes, commonSkillWhitelist);
    if (!classVerdict.allowed()) {
      return classVerdict;
    }
    return validateLevelConstraints(actorLevel, learnedLevel, maxLevel, minLevelToLearn, learnInterval);
  }

  /** 供 SkillCast.Definition.permitsClass 1 行接入的 fail-closed 职业许可判定。 */
  public static boolean permitsClassFailClosed(
      String actorClassId,
      String skillId,
      String ownerClassType,
      Set<String> usableClassTypes) {
    String cleanActorClass = normalizeClassId(actorClassId);
    String cleanSkillId = normalizeToken(skillId);
    if (cleanActorClass.isEmpty() || cleanSkillId.isEmpty()) {
      return false;
    }
    return validateClassConstraint(
        cleanActorClass, cleanSkillId, ownerClassType, usableClassTypes, DEFAULT_COMMON_SKILL_WHITELIST)
        .allowed();
  }

  /**
   * 校验快捷栏技能绑定资格：联表 character_skill + game_character + ClassInfo + Skill，
   * 强制要求 character_skill.level > 0、Skill.SkillType = 'ACTIVE' 且职业匹配当前 ClassInfo.Id。
   */
  public static GuardVerdict validateQuickSlotSkillBinding(
      Connection conn, long characterId, String skillId) {
    return validateQuickSlotSkillBinding(conn, characterId, skillId, DEFAULT_COMMON_SKILL_WHITELIST);
  }

  public static GuardVerdict validateQuickSlotSkillBinding(
      Connection conn, long characterId, String skillId, Set<String> commonSkillWhitelist) {
    String cleanSkillId = normalizeToken(skillId);
    if (conn == null || characterId <= 0L || cleanSkillId.isEmpty()) {
      return GuardVerdict.deny(REASON_INVALID_INPUT, "快捷栏绑定参数无效");
    }
    try (PreparedStatement stmt = conn.prepareStatement(QUICK_SLOT_BINDING_SQL)) {
      stmt.setLong(1, characterId);
      stmt.setString(2, cleanSkillId);
      try (ResultSet rs = stmt.executeQuery()) {
        return evaluateQuickSlotRow(rs, cleanSkillId, commonSkillWhitelist);
      }
    } catch (SQLException failure) {
      throw new IllegalStateException("L059 快捷栏技能资格校验查询失败: " + characterId + "/" + cleanSkillId, failure);
    }
  }

  /** 供 QuickSlotDao.validateAssignment 与 ClassSkillSlots 1 行接入的强校验抛出入口。 */
  public static void requireValidQuickSlotSkillBinding(
      Connection conn, long characterId, String skillId) {
    GuardVerdict verdict = validateQuickSlotSkillBinding(conn, characterId, skillId);
    if (!verdict.allowed()) {
      throw new IllegalArgumentException(verdict.reasonCode() + ": " + verdict.detail());
    }
  }

  /** 供 ClassSkillSlots 读取过滤使用的布尔判定。 */
  public static boolean isEligibleQuickSlotSkill(
      Connection conn, long characterId, String skillId) {
    return validateQuickSlotSkillBinding(conn, characterId, skillId).allowed();
  }

  private static GuardVerdict evaluateQuickSlotRow(
      ResultSet rs, String cleanSkillId, Set<String> commonSkillWhitelist) throws SQLException {
    if (!rs.next()) {
      return GuardVerdict.deny(REASON_QUICK_SLOT_UNLEARNED, "角色未学习技能、角色已删除或技能/职业目录缺失");
    }
    int learnedLevel = rs.getInt(1);
    String actorClassId = normalizeClassId(rs.getString(2));
    String skillType = rs.getString(3);
    String ownerClassType = rs.getString(4);
    Set<String> usableClassTypes = parseUsableClassList(rs.getString(5));
    if (rs.next()) {
      return GuardVerdict.deny(REASON_AMBIGUOUS_BINDING, "技能或职业目录存在歧义多行记录");
    }
    if (learnedLevel <= 0) {
      return GuardVerdict.deny(REASON_SKILL_NOT_LEARNED, "0 级或未学技能禁止绑定快捷栏");
    }
    if (!isActiveSkillType(skillType)) {
      return GuardVerdict.deny(REASON_PASSIVE_FORBIDDEN, "被动或非 ACTIVE 技能禁止绑定快捷栏");
    }
    if (actorClassId.isEmpty()) {
      return GuardVerdict.deny(REASON_INVALID_INPUT, "角色当前 ClassInfo.Id 非法");
    }
    return validateClassConstraint(
        actorClassId, cleanSkillId, ownerClassType, usableClassTypes, commonSkillWhitelist);
  }

  private static GuardVerdict validateClassConstraint(
      String actorClassId,
      String skillId,
      String ownerClassType,
      Set<String> usableClassTypes,
      Set<String> commonSkillWhitelist) {
    String cleanOwner = normalizeClassConstraint(ownerClassType);
    Set<String> cleanUsable = normalizeUsableClasses(usableClassTypes);
    boolean isWhitelistedCommon = commonSkillWhitelist != null && commonSkillWhitelist.contains(skillId);

    if (cleanOwner.isEmpty() && cleanUsable.isEmpty()) {
      if (isWhitelistedCommon) {
        return GuardVerdict.allow("显式 COMMON 公共白名单技能放行");
      }
      return GuardVerdict.deny(REASON_MISSING_CLASS_CONSTRAINT, "技能缺失职业约束且不在 COMMON 白名单内: " + skillId);
    }
    if (isWhitelistedCommon && ("COMMON".equals(cleanOwner) || cleanUsable.contains("COMMON"))) {
      return GuardVerdict.allow("显式 COMMON 公共白名单技能放行");
    }
    if (actorClassId.equals(cleanOwner) || cleanUsable.contains(actorClassId)) {
      return GuardVerdict.allow("职业校验通过");
    }
    return GuardVerdict.deny(REASON_CLASS_MISMATCH, "跨职业技能拦截: actor=" + actorClassId + ", skill=" + skillId);
  }

  private static GuardVerdict validateLevelConstraints(
      int actorLevel, int learnedLevel, int maxLevel, int minLevelToLearn, int learnInterval) {
    if (learnedLevel < 1) {
      return GuardVerdict.deny(REASON_SKILL_NOT_LEARNED, "未学或 0 级技能禁止施放");
    }
    if (learnedLevel > maxLevel) {
      return GuardVerdict.deny(REASON_INVALID_SKILL_LEVEL, "技能等级越界: " + learnedLevel + " > " + maxLevel);
    }
    long requiredActorLevel = (long) minLevelToLearn + (learnedLevel - 1L) * (long) learnInterval;
    if (actorLevel < requiredActorLevel) {
      return GuardVerdict.deny(
          REASON_LEVEL_PREREQUISITE_NOT_MET,
          "角色等级不足: actorLevel=" + actorLevel + ", required=" + requiredActorLevel);
    }
    return GuardVerdict.allow("主动施法资格校验通过");
  }

  private static boolean isActiveSkillType(String skillType) {
    return "ACTIVE".equals(normalizeToken(skillType).toUpperCase(Locale.ROOT));
  }

  private static String normalizeToken(String raw) {
    return raw == null ? "" : raw.trim();
  }

  private static String normalizeClassId(String raw) {
    String clean = normalizeToken(raw);
    if (clean.isEmpty()
        || "UNKNOWN".equalsIgnoreCase(clean)
        || "COMMON".equalsIgnoreCase(clean)) {
      return "";
    }
    return clean;
  }

  private static String normalizeClassConstraint(String raw) {
    String clean = normalizeToken(raw);
    if (clean.isEmpty() || "UNKNOWN".equalsIgnoreCase(clean)) {
      return "";
    }
    return clean;
  }

  private static Set<String> normalizeUsableClasses(Set<String> raw) {
    if (raw == null || raw.isEmpty()) {
      return Set.of();
    }
    Set<String> normalized = new HashSet<>();
    for (String item : raw) {
      String clean = normalizeClassConstraint(item);
      if (!clean.isEmpty()) {
        normalized.add(clean);
      }
    }
    return normalized.isEmpty() ? Set.of() : Set.copyOf(normalized);
  }

  private static Set<String> parseUsableClassList(String raw) {
    if (raw == null || raw.isBlank()) {
      return Set.of();
    }
    Set<String> parsed = new HashSet<>();
    for (String part : raw.split("\\|")) {
      String clean = normalizeClassConstraint(part);
      if (!clean.isEmpty()) {
        parsed.add(clean);
      }
    }
    return parsed.isEmpty() ? Set.of() : Set.copyOf(parsed);
  }
}
