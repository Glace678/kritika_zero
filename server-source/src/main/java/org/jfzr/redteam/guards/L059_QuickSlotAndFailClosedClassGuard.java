// 【模块职责】L059 快捷栏主动技能/职业强守卫与无约束技能 fail-closed 独立防线胶囊。
// 【上游入口与下游输出】供 QuickSlotDao、ClassSkillSlots 与 SkillCast.Definition 1 行接线；返回不可变允许/拒绝裁决。
// 【线程模型与不变量】无状态纯函数与只读查询，线程安全；缺职业约束、缺 ClassInfo 或非 ACTIVE 技能一律 fail-closed 拒绝。
// 【安全修改指南（供人类与轻量 AI 阅读）】修改后运行 server-source/build.py 与 L059_QuickSlotFailClosedFuzzTest 验收。
package org.jfzr.redteam.guards;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.HashSet;
import java.util.Locale;
import java.util.Set;
import org.jfzr.combat.SkillCast;

/**
 * L059 独立防线胶囊：统一拦截快捷栏/槽位排序中的非 ACTIVE 技能、跨职业/跨转职技能，
 * 并对缺失职业约束或缺失 ClassInfo 的技能默认执行 fail-closed 拒绝。
 */
public final class L059_QuickSlotAndFailClosedClassGuard {
  public static final String REASON_ALLOWED = "ALLOWED";
  public static final String REASON_UNKNOWN_SKILL = "UNKNOWN_SKILL_METADATA";
  public static final String REASON_UNLEARNED = "UNLEARNED_OR_ZERO_LEVEL_SKILL";
  public static final String REASON_OVER_CAP = "OVER_CAP_SKILL_LEVEL";
  public static final String REASON_NON_ACTIVE = "NON_ACTIVE_SKILL_TYPE";
  public static final String REASON_MISSING_CHARACTER_CLASS = "MISSING_CHARACTER_CLASS_FAIL_CLOSED";
  public static final String REASON_MISSING_CLASS_CONSTRAINT =
      "MISSING_CLASS_CONSTRAINT_FAIL_CLOSED";
  public static final String REASON_CROSS_CLASS = "CROSS_CLASS_SKILL_FORBIDDEN";
  public static final String REASON_INVALID_DB_INPUT = "INVALID_DB_QUERY_INPUT";
  public static final String REASON_DB_NOT_FOUND = "CHARACTER_CLASS_OR_SKILL_NOT_FOUND";
  public static final String REASON_DB_AMBIGUOUS = "AMBIGUOUS_CLASS_OR_SKILL_RECORD";

  public static final Set<String> DEFAULT_COMMON_SKILL_ALLOWLIST = Set.of(
      "COMMON_DASH",
      "COMMON_EVASION",
      "COMMON_EMERGENCY_ESCAPE",
      "COMMON_STAND_UP",
      "COMMON_BREAK_FALL");

  private static final String QUICK_SLOT_VERIFY_SQL = """
      SELECT cs.level, ci.Id, s.SkillType,
             COALESCE(s.OwnerClassType, ''),
             COALESCE(s.UsableClassTypeList, '')
      FROM character_skill cs
      JOIN game_character gc ON gc.id = cs.character_id
      JOIN ClassInfo ci ON CAST(ci.ClassType AS INTEGER) = gc.class_id
      JOIN Skill s ON s.Id = cs.skill_id
      WHERE cs.character_id = ? AND cs.skill_id = ? AND gc.delete_at IS NULL
      """;

  private L059_QuickSlotAndFailClosedClassGuard() {}

  public record Decision(boolean allowed, String reasonCode, String detail) {
    public static Decision allow(String detail) {
      return new Decision(true, REASON_ALLOWED, detail);
    }

    public static Decision deny(String reasonCode, String detail) {
      return new Decision(false, reasonCode, detail);
    }
  }

  public record SkillMeta(
      String skillId,
      String skillType,
      String ownerClassType,
      Set<String> usableClassTypes,
      int maxLevel) {
    public SkillMeta {
      skillId = normalizeToken(skillId);
      skillType = normalizeToken(skillType).toUpperCase(Locale.ROOT);
      ownerClassType = normalizeConstraintToken(ownerClassType);
      usableClassTypes = normalizeUsableSet(usableClassTypes);
    }

    public SkillMeta(
        String skillId,
        String skillType,
        String ownerClassType,
        Set<String> usableClassTypes) {
      this(skillId, skillType, ownerClassType, usableClassTypes, 0);
    }

    public boolean hasClassConstraint() {
      return !ownerClassType.isEmpty() || !usableClassTypes.isEmpty();
    }

    public boolean isActive() {
      return "ACTIVE".equals(skillType);
    }

    public static SkillMeta fromDefinition(SkillCast.Definition definition, String skillType) {
      if (definition == null) {
        return null;
      }
      return new SkillMeta(
          definition.id(),
          skillType,
          definition.ownerClassType(),
          definition.usableClassTypes(),
          definition.max());
    }

    public static SkillMeta fromDefinition(SkillCast.Definition definition) {
      return fromDefinition(definition, "ACTIVE");
    }
  }

  /**
   * 静态纯函数：校验快捷栏写入（QuickSlotDao）与槽位排序（ClassSkillSlots）资格。
   * 要求已学等级合法、SkillType 严格为 ACTIVE，且通过 fail-closed 职业归属校验。
   */
  public static Decision validateQuickSlotAndSlotOrder(
      String characterClassId,
      SkillMeta skillMeta,
      int learnedLevel,
      Set<String> commonSkillAllowlist) {
    if (skillMeta == null || skillMeta.skillId().isEmpty()) {
      return Decision.deny(REASON_UNKNOWN_SKILL, "技能元数据缺失或技能编号为空");
    }
    if (learnedLevel <= 0) {
      return Decision.deny(REASON_UNLEARNED, "未学习或 0 级技能禁止写入快捷栏: " + skillMeta.skillId());
    }
    if (skillMeta.maxLevel() > 0 && learnedLevel > skillMeta.maxLevel()) {
      return Decision.deny(
          REASON_OVER_CAP,
          "技能等级越界: " + learnedLevel + " > " + skillMeta.maxLevel());
    }
    if (!skillMeta.isActive()) {
      return Decision.deny(
          REASON_NON_ACTIVE,
          "非 ACTIVE 技能禁止绑定快捷栏: " + skillMeta.skillId() + " (" + skillMeta.skillType() + ")");
    }
    return evaluateClassFailClosed(characterClassId, skillMeta, commonSkillAllowlist);
  }

  /**
   * 静态纯函数：fail-closed 职业许可判定。
   * 缺角色职业 ID、缺技能职业约束且不在显式通用白名单内、或与 usableClassTypes/ownerClassType 不匹配均拒绝。
   */
  public static boolean permitsClassFailClosed(
      String characterClassId,
      SkillMeta skillMeta,
      Set<String> commonSkillAllowlist) {
    return evaluateClassFailClosed(characterClassId, skillMeta, commonSkillAllowlist).allowed();
  }

  /** 供 SkillCast.Definition.permitsClass 1 行接线的重载（使用自定义通用技能白名单）。 */
  public static boolean permitsClassFailClosed(
      String characterClassId,
      SkillCast.Definition definition,
      Set<String> commonSkillAllowlist) {
    return permitsClassFailClosed(
        characterClassId, SkillMeta.fromDefinition(definition), commonSkillAllowlist);
  }

  /** 供 SkillCast.Definition.permitsClass 1 行接线的重载（使用默认通用技能白名单）。 */
  public static boolean permitsClassFailClosed(
      String characterClassId, SkillCast.Definition definition) {
    return permitsClassFailClosed(
        characterClassId, SkillMeta.fromDefinition(definition), DEFAULT_COMMON_SKILL_ALLOWLIST);
  }

  /** 静态纯函数：返回带有明确拒绝原因码的 fail-closed 职业归属裁决。 */
  public static Decision evaluateClassFailClosed(
      String characterClassId,
      SkillMeta skillMeta,
      Set<String> commonSkillAllowlist) {
    if (skillMeta == null || skillMeta.skillId().isEmpty()) {
      return Decision.deny(REASON_UNKNOWN_SKILL, "技能元数据缺失或技能编号为空");
    }
    String cleanClassId = normalizeCharacterClassId(characterClassId);
    if (cleanClassId.isEmpty()) {
      return Decision.deny(REASON_MISSING_CHARACTER_CLASS, "角色职业 ID 缺失或无效");
    }
    if (!skillMeta.hasClassConstraint()) {
      return evaluateUnconstrainedSkill(skillMeta.skillId(), commonSkillAllowlist);
    }
    return evaluateConstrainedSkill(cleanClassId, skillMeta);
  }

  /**
   * 联表只读校验快捷栏/槽位排序目标技能，强制要求 character_skill.level > 0、
   * ClassInfo 存在、SkillType='ACTIVE' 且职业归属合法。
   */
  public static Decision validateQuickSlotFromDb(
      Connection connection,
      long characterId,
      String skillId,
      Set<String> commonSkillAllowlist) {
    String cleanSkillId = normalizeToken(skillId);
    if (connection == null || characterId <= 0L || cleanSkillId.isEmpty()) {
      return Decision.deny(REASON_INVALID_DB_INPUT, "无效数据库连接、角色 ID 或技能编号");
    }
    try (PreparedStatement stmt = connection.prepareStatement(QUICK_SLOT_VERIFY_SQL)) {
      stmt.setLong(1, characterId);
      stmt.setString(2, cleanSkillId);
      try (ResultSet rs = stmt.executeQuery()) {
        return evaluateDbResult(rs, cleanSkillId, commonSkillAllowlist);
      }
    } catch (SQLException failure) {
      throw new IllegalStateException(
          "L059 快捷栏主动职业守卫查询失败: " + characterId + "/" + cleanSkillId, failure);
    }
  }

  /** 供 QuickSlotDao.validateAssignment 1 行接线的强制守卫入口。 */
  public static void requireValidQuickSlotAssignment(
      Connection connection, long characterId, int kind, String command) {
    requireValidQuickSlotAssignment(
        connection, characterId, kind, command, DEFAULT_COMMON_SKILL_ALLOWLIST);
  }

  /** 供 QuickSlotDao.validateAssignment 使用自定义通用白名单的强制守卫入口。 */
  public static void requireValidQuickSlotAssignment(
      Connection connection,
      long characterId,
      int kind,
      String command,
      Set<String> commonSkillAllowlist) {
    if (kind != 1 || command == null || command.isBlank()) {
      return;
    }
    Decision decision =
        validateQuickSlotFromDb(connection, characterId, command, commonSkillAllowlist);
    if (!decision.allowed()) {
      throw new IllegalArgumentException(decision.reasonCode() + ": " + decision.detail());
    }
  }

  /** 供 ClassSkillSlots.setSlotOrder 1 行接线的布尔守卫入口。 */
  public static boolean isValidSlotOrderTarget(
      Connection connection, long characterId, String skillId) {
    return isValidSlotOrderTarget(
        connection, characterId, skillId, DEFAULT_COMMON_SKILL_ALLOWLIST);
  }

  /** 供 ClassSkillSlots.setSlotOrder 使用自定义通用白名单的布尔守卫入口。 */
  public static boolean isValidSlotOrderTarget(
      Connection connection,
      long characterId,
      String skillId,
      Set<String> commonSkillAllowlist) {
    return validateQuickSlotFromDb(connection, characterId, skillId, commonSkillAllowlist)
        .allowed();
  }

  private static Decision evaluateUnconstrainedSkill(
      String skillId, Set<String> commonSkillAllowlist) {
    if (commonSkillAllowlist != null && commonSkillAllowlist.contains(skillId)) {
      return Decision.allow("显式通用技能白名单放行: " + skillId);
    }
    return Decision.deny(
        REASON_MISSING_CLASS_CONSTRAINT,
        "技能缺失职业约束且不在显式通用白名单内: " + skillId);
  }

  private static Decision evaluateConstrainedSkill(String cleanClassId, SkillMeta skillMeta) {
    // 角色未转职（基础职业）与已转职（分支职业）的继承关系按 usableClassTypes 严格匹配；
    // 仅当 usableClassTypes 为空时，退回精确匹配 ownerClassType。
    Set<String> usable = skillMeta.usableClassTypes();
    boolean permitted = !usable.isEmpty()
        ? usable.contains(cleanClassId)
        : cleanClassId.equals(skillMeta.ownerClassType());
    if (permitted) {
      return Decision.allow("本职/合法转职继承技能放行: " + cleanClassId + " -> " + skillMeta.skillId());
    }
    return Decision.deny(
        REASON_CROSS_CLASS,
        "跨职业或跨转职分支技能拦截: class=" + cleanClassId + ", skill=" + skillMeta.skillId());
  }

  private static Decision evaluateDbResult(
      ResultSet rs, String cleanSkillId, Set<String> commonSkillAllowlist) throws SQLException {
    if (!rs.next()) {
      return Decision.deny(
          REASON_DB_NOT_FOUND, "未学习技能、角色已删除或缺失 ClassInfo/Skill 记录: " + cleanSkillId);
    }
    int learnedLevel = rs.getInt(1);
    String characterClassId = rs.getString(2);
    String skillType = rs.getString(3);
    String ownerClassType = rs.getString(4);
    Set<String> usableClassTypes = parseUsableClassList(rs.getString(5));
    if (rs.next()) {
      return Decision.deny(REASON_DB_AMBIGUOUS, "ClassInfo 或 Skill 存在多行歧义记录: " + cleanSkillId);
    }
    SkillMeta meta = new SkillMeta(cleanSkillId, skillType, ownerClassType, usableClassTypes);
    return validateQuickSlotAndSlotOrder(
        characterClassId, meta, learnedLevel, commonSkillAllowlist);
  }

  private static String normalizeToken(String raw) {
    if (raw == null) {
      return "";
    }
    return raw.trim();
  }

  private static String normalizeCharacterClassId(String raw) {
    String clean = normalizeToken(raw);
    if (clean.isEmpty()
        || "UNKNOWN".equalsIgnoreCase(clean)
        || "COMMON".equalsIgnoreCase(clean)) {
      return "";
    }
    return clean;
  }

  private static String normalizeConstraintToken(String raw) {
    String clean = normalizeToken(raw);
    if (clean.isEmpty()
        || "UNKNOWN".equalsIgnoreCase(clean)
        || "COMMON".equalsIgnoreCase(clean)) {
      return "";
    }
    return clean;
  }

  private static Set<String> normalizeUsableSet(Set<String> raw) {
    if (raw == null || raw.isEmpty()) {
      return Set.of();
    }
    Set<String> normalized = new HashSet<>();
    for (String entry : raw) {
      String clean = normalizeConstraintToken(entry);
      if (!clean.isEmpty()) {
        normalized.add(clean);
      }
    }
    if (normalized.isEmpty()) {
      return Set.of();
    }
    return Set.copyOf(normalized);
  }

  private static Set<String> parseUsableClassList(String raw) {
    if (raw == null || raw.isBlank()) {
      return Set.of();
    }
    Set<String> parsed = new HashSet<>();
    for (String token : raw.split("\\|")) {
      String clean = normalizeConstraintToken(token);
      if (!clean.isEmpty()) {
        parsed.add(clean);
      }
    }
    if (parsed.isEmpty()) {
      return Set.of();
    }
    return Set.copyOf(parsed);
  }
}
