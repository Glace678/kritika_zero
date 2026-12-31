// 【模块职责】L059 职业/转职交叉 fail-closed、技能学习等级上下限与被动/专精注入防线胶囊。
// 【上游入口与下游输出】可单行接入 SkillCast.readVerifiedSkillLevel 与 QuickSlotDao.validateAssignment；输出允许/拒绝判定。
// 【线程模型与不变量】无状态纯函数校验，线程安全；缺职业元数据且不在显式通用白名单内一律 fail-closed 拒绝。
// 【安全修改指南（供人类与轻量 AI 阅读）】修改后跑 python3 server-source/build.py 与 L059_SkillCooldownCancelFuzzTest。
package org.jfzr.redteam.guards;

import java.util.Set;
import org.jfzr.combat.SkillCast;

/** Independent defense capsule for fail-closed class matrix, learned level bounds, and active-only checks. */
public final class L059_SkillClassAndLearnGuard {
  public enum SkillKind {
    ACTIVE,
    PASSIVE,
    SPECIALIZATION,
    UNKNOWN
  }

  public record Decision(boolean allowed, String reason) {
    public static Decision allow() {
      return new Decision(true, "OK");
    }

    public static Decision reject(String reason) {
      return new Decision(false, reason);
    }
  }

  public record SkillMetadata(
      String id,
      SkillKind kind,
      String ownerClassType,
      Set<String> usableClassTypes,
      int maxLevel,
      int minLevelToLearn,
      int learnInterval) {
    public SkillMetadata {
      ownerClassType = ownerClassType == null ? "" : ownerClassType.trim();
      usableClassTypes = usableClassTypes == null ? Set.of() : Set.copyOf(usableClassTypes);
      kind = kind == null ? SkillKind.UNKNOWN : kind;
    }

    public boolean hasClassConstraint() {
      return !ownerClassType.isBlank() || !usableClassTypes.isEmpty();
    }

    public boolean permitsClass(String classId) {
      if (classId == null || classId.isBlank()) {
        return false;
      }
      return classId.equals(ownerClassType) || usableClassTypes.contains(classId);
    }

    public long requiredCharacterLevel(int learnedLevel) {
      return (long) minLevelToLearn + (learnedLevel - 1L) * learnInterval;
    }

    public static SkillMetadata fromDefinition(SkillCast.Definition def, SkillKind kind) {
      if (def == null) {
        return null;
      }
      return new SkillMetadata(
          def.id(),
          kind,
          def.ownerClassType(),
          def.usableClassTypes(),
          def.max(),
          def.minLevelToLearn(),
          def.learnInterval());
    }
  }

  private L059_SkillClassAndLearnGuard() {}

  public static Decision validateCast(
      String actorClassId,
      int actorLevel,
      int learnedLevel,
      SkillMetadata metadata,
      Set<String> commonSkillAllowlist) {
    if (metadata == null || metadata.id() == null || metadata.id().isBlank()) {
      return Decision.reject("UNKNOWN_SKILL_METADATA");
    }
    if (metadata.kind() != SkillKind.ACTIVE) {
      return Decision.reject("NON_ACTIVE_SKILL_TYPE:" + metadata.kind());
    }
    Decision classCheck = validateClassOwnership(actorClassId, metadata, commonSkillAllowlist);
    if (!classCheck.allowed()) {
      return classCheck;
    }
    return validateLearnedLevel(actorLevel, learnedLevel, metadata);
  }

  public static Decision validateQuickSlotBind(
      int slotKind,
      String skillId,
      String actorClassId,
      int actorLevel,
      int learnedLevel,
      SkillMetadata metadata,
      Set<String> commonSkillAllowlist) {
    if (slotKind != 1) {
      return Decision.allow();
    }
    if (skillId == null || skillId.isBlank()) {
      return Decision.allow();
    }
    if (metadata == null || !skillId.equals(metadata.id())) {
      return Decision.reject("QUICKSLOT_UNKNOWN_SKILL");
    }
    return validateCast(actorClassId, actorLevel, learnedLevel, metadata, commonSkillAllowlist);
  }

  private static Decision validateClassOwnership(
      String actorClassId, SkillMetadata metadata, Set<String> commonSkillAllowlist) {
    if (actorClassId == null || actorClassId.isBlank()) {
      return Decision.reject("MISSING_ACTOR_CLASS_FAIL_CLOSED");
    }
    if (!metadata.hasClassConstraint()) {
      boolean explicitlyCommon =
          commonSkillAllowlist != null && commonSkillAllowlist.contains(metadata.id());
      if (!explicitlyCommon) {
        return Decision.reject("MISSING_SKILL_CLASS_CONSTRAINT_FAIL_CLOSED");
      }
      return Decision.allow();
    }
    if (!metadata.permitsClass(actorClassId.trim())) {
      return Decision.reject("CROSS_CLASS_SKILL_FORBIDDEN");
    }
    return Decision.allow();
  }

  private static Decision validateLearnedLevel(
      int actorLevel, int learnedLevel, SkillMetadata metadata) {
    if (metadata.maxLevel() < 1) {
      return Decision.reject("INVALID_SKILL_MAX_LEVEL");
    }
    if (learnedLevel <= 0) {
      return Decision.reject("UNLEARNED_OR_ZERO_LEVEL_SKILL");
    }
    if (learnedLevel > metadata.maxLevel()) {
      return Decision.reject("OVER_CAP_SKILL_LEVEL");
    }
    if (actorLevel < metadata.requiredCharacterLevel(learnedLevel)) {
      return Decision.reject("ACTOR_LEVEL_BELOW_PREREQUISITE");
    }
    return Decision.allow();
  }
}
