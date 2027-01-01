// 【模块职责】为 0xE5F2 技能页切换提供城镇/非副本/存活血量前置守卫与旧页祝福/觉醒会话清理胶囊。
// 【上游入口与下游输出】P12ProgressionMiscService.changeSkillTab 调用前置校验与后置清理；清理委派至 SkillBlessings 与 SpecialAttackStateService。
// 【线程模型与不变量】全静态无状态纯函数，线程安全；存活血量语义严格对齐 SkillResetSync.hasLivingHp，不误杀城镇初始 -1.0 哨兵值。
// 【安全修改指南（供人类与轻量 AI 阅读）】修改门禁条件或清理顺序后运行 L059_SkillTabHotswapFuzzTest 验证拦截率与城镇回归。
package org.jfzr.redteam.guards;

import org.jfzr.combat.SkillBlessings;
import org.jfzr.data.dao.P12WaveStateDao;
import org.jfzr.data.dao.P12WaveStateDao.BusinessRejectionException;
import org.jfzr.feature.SpecialAttackStateService;
import org.jfzr.session.Session;

/**
 * Stateless, composable L059 defense capsule for {@code OP_CHANGE_SKILL_TAB} ({@code 0xE5F2}).
 *
 * <p>Enforces village-only, non-dungeon, living-HP preconditions before skill tab switching and
 * clears derived combat state ({@link SkillBlessings} and {@link SpecialAttackStateService}) after
 * a committed tab swap.
 */
public final class L059_DungeonSkillTabGateGuard {

  private L059_DungeonSkillTabGateGuard() {}

  /** Deterministic evaluation reason for a skill tab switch attempt. */
  public enum DecisionReason {
    ALLOWED,
    REJECT_UNBOUND_SESSION,
    REJECT_UNSUPPORTED_TAB,
    REJECT_NOT_IN_VILLAGE,
    REJECT_ACTIVE_DUNGEON,
    REJECT_NOT_LIVING
  }

  /** Immutable gate decision returned by {@link #evaluateSwitch(Session, int)}. */
  public record GateDecision(boolean allowed, DecisionReason reason, String message) {
    public static GateDecision allow() {
      return new GateDecision(true, DecisionReason.ALLOWED, "skill tab switch allowed");
    }

    public static GateDecision reject(DecisionReason reason, String message) {
      return new GateDecision(false, reason, message);
    }
  }

  /** Immutable outcome of post-switch derived combat state cleanup. */
  public record CleanupResult(boolean blessingsCleared, boolean specialAttackSessionReset) {}

  /**
   * Living-HP contract aligned verbatim with {@code SkillResetSync.hasLivingHp(double)}:
   * permits positive HP and the pre-combat town sentinel {@code -1.0}; rejects {@code 0.0},
   * other negative values, {@code NaN}, and infinities.
   */
  public static boolean hasLivingHp(double hp) {
    return Double.isFinite(hp) && (hp > 0.0 || hp == -1.0);
  }

  /**
   * Evaluates whether {@code session} is permitted to switch to {@code targetTabIndex}.
   *
   * <p>Checks session binding, supported tab range ({@code 0} or {@code 1}), town presence
   * ({@code villageEntry()}), absence of an active {@code dungeonRunId()}, and living HP.
   */
  public static GateDecision evaluateSwitch(Session session, int targetTabIndex) {
    if (session == null || session.characterId() <= 0) {
      return GateDecision.reject(
          DecisionReason.REJECT_UNBOUND_SESSION, "unbound skill tab session");
    }
    if (targetTabIndex != 0 && targetTabIndex != 1) {
      return GateDecision.reject(
          DecisionReason.REJECT_UNSUPPORTED_TAB, "unsupported skill tab: " + targetTabIndex);
    }
    if (!session.villageEntry()) {
      return GateDecision.reject(
          DecisionReason.REJECT_NOT_IN_VILLAGE, "skill tab switch requires village state");
    }
    String runId = session.dungeonRunId();
    if (runId != null && !runId.isBlank()) {
      return GateDecision.reject(
          DecisionReason.REJECT_ACTIVE_DUNGEON, "skill tab switch forbidden during active dungeon");
    }
    if (!hasLivingHp(session.combatPlayerHp())) {
      return GateDecision.reject(
          DecisionReason.REJECT_NOT_LIVING, "skill tab switch requires living hp state");
    }
    return GateDecision.allow();
  }

  /**
   * One-line pre-guard wiring entrypoint for {@code P12ProgressionMiscService.changeSkillTab}.
   * Throws {@link BusinessRejectionException} with the deterministic reason code when blocked.
   */
  public static void requireSwitchAllowed(Session session, int targetTabIndex) {
    GateDecision decision = evaluateSwitch(session, targetTabIndex);
    if (!decision.allowed()) {
      throw new BusinessRejectionException(decision.reason().name() + ": " + decision.message());
    }
  }

  /**
   * Post-commit cleanup for derived combat states owned by the previous skill tab.
   * Explicitly clears active {@link SkillBlessings} and resets any active
   * {@link SpecialAttackStateService} session.
   */
  public static CleanupResult cleanupDerivedCombatState(
      P12WaveStateDao stateDao, int characterId, long nowMillis) {
    if (characterId <= 0) {
      return new CleanupResult(false, false);
    }
    SkillBlessings.clearForCharacter(characterId);
    boolean specialAttackReset = false;
    if (stateDao != null) {
      specialAttackReset =
          SpecialAttackStateService.resetActiveSession(stateDao, characterId, nowMillis);
    }
    return new CleanupResult(true, specialAttackReset);
  }

  /** Convenience overload using {@link System#currentTimeMillis()}. */
  public static CleanupResult cleanupDerivedCombatState(
      P12WaveStateDao stateDao, int characterId) {
    return cleanupDerivedCombatState(stateDao, characterId, System.currentTimeMillis());
  }
}
