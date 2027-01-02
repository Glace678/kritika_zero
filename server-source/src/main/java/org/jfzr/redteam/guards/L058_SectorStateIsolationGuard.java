// 【模块职责】隔离切扇区与同名换层时的房间名册残留及会话实体状态，并统一 fail-closed 目标坐标解析。
// 【上游入口与下游输出】供 StageSectorProgress 与 StageProjectileContact 1 行接入；输出不可变 TransitionAudit 与 TargetPosDecision。
// 【线程模型与不变量】无状态纯函数与反射句柄缓存线程安全；名册清理在调用方既有房间锁或 owner 线程内执行，不新增锁序。
// 【安全修改指南（供人类与轻量 AI 阅读）】保持 350.0 未注册近战上限与 1500.0 默认射程；修改后构建并运行 L058_SectorStateLeakFuzzTest。
package org.jfzr.redteam.guards;

import java.lang.reflect.Field;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import org.jfzr.fairplay.Signal;
import org.jfzr.physics.Vec;
import org.jfzr.protocol.StageCombatState;
import org.jfzr.session.Session;

/**
 * Stateless sector-transition isolation and authoritative target-position resolution guard for L058.
 */
public final class L058_SectorStateIsolationGuard {
  public static final double MAX_UNREGISTERED_MELEE_RANGE = 350.0;
  public static final double DEFAULT_PROJECTILE_RANGE = 1500.0;

  private static final int WEIGHT_STALE_OR_MISSING_TARGET = 60;

  public record TransitionAudit(
      int clearedLastValidPos,
      int clearedSummonedMeta,
      int clearedDynamicForms,
      boolean sessionActorsReset,
      boolean bossFlagReset) {
    public static final TransitionAudit EMPTY = new TransitionAudit(0, 0, 0, false, false);
  }

  public enum DecisionReason {
    ACCEPTED_SESSION_LOOT_POS,
    ACCEPTED_ROSTER_FALLBACK_POS,
    STALE_OR_MISSING_TARGET_POS
  }

  public record TargetPosDecision(
      boolean allowed,
      DecisionReason reason,
      Vec targetPos,
      boolean unregisteredMelee,
      double enforcedMaxRange) {
    public TargetPosDecision {
      Objects.requireNonNull(reason, "reason");
    }

    public boolean rejected() {
      return !allowed;
    }

    public Signal toSignal() {
      if (allowed) {
        return Signal.OK;
      }
      return new Signal(
          Signal.Kind.GEOMETRY, WEIGHT_STALE_OR_MISSING_TARGET, 0.0, 1.0, false);
    }

    static TargetPosDecision accept(
        DecisionReason reason, Vec targetPos, boolean unregisteredMelee) {
      double range =
          unregisteredMelee ? MAX_UNREGISTERED_MELEE_RANGE : DEFAULT_PROJECTILE_RANGE;
      return new TargetPosDecision(true, reason, targetPos, unregisteredMelee, range);
    }

    static TargetPosDecision reject(boolean unregisteredMelee) {
      double range =
          unregisteredMelee ? MAX_UNREGISTERED_MELEE_RANGE : DEFAULT_PROJECTILE_RANGE;
      return new TargetPosDecision(
          false, DecisionReason.STALE_OR_MISSING_TARGET_POS, null, unregisteredMelee, range);
    }
  }

  private static final class RosterFields {
    static final Field ROSTER = declaredField(StageCombatState.class, "roster");
    static final Field LAST_VALID_POSITIONS = rosterField("lastValidPositions");
    static final Field SUMMONED_DEAD_STAGES = rosterField("summonedDeadStages");
    static final Field SUMMONED_REVIVE_COUNTS = rosterField("summonedReviveCounts");
    static final Field SUMMONED_DEATHS = rosterField("summonedDeaths");
    static final Field INTRUSION_NPCS = rosterField("intrusionNpcs");
    static final Field TRANSFORMED_FORMS = rosterField("transformedForms");

    private RosterFields() {}

    private static Field rosterField(String name) {
      return declaredField(ROSTER.getType(), name);
    }

    private static Field declaredField(Class<?> owner, String name) {
      try {
        Field field = owner.getDeclaredField(name);
        field.setAccessible(true);
        return field;
      } catch (ReflectiveOperationException e) {
        throw new IllegalStateException(
            "Unable to bind field " + owner.getName() + "." + name, e);
      }
    }
  }

  private L058_SectorStateIsolationGuard() {}

  /**
   * Sanitizes omitted roster caches and session combat actors on sector transition or floor advance.
   * Must be invoked inside the caller's existing room lock / owner event loop without adding locks.
   */
  public static TransitionAudit sanitizeOnSectorTransition(
      StageCombatState room,
      Session session,
      String previousSector,
      String nextSector,
      boolean newInstance) {
    boolean shouldSanitize = newInstance || !Objects.equals(previousSector, nextSector);
    if (!shouldSanitize) {
      return TransitionAudit.EMPTY;
    }

    int clearedLastValidPos = 0;
    int clearedSummonedMeta = 0;
    int clearedDynamicForms = 0;

    if (room != null) {
      Object roster = readField(room, RosterFields.ROSTER);
      if (roster != null) {
        clearedLastValidPos = clearMap(roster, RosterFields.LAST_VALID_POSITIONS);
        clearedSummonedMeta =
            clearMap(roster, RosterFields.SUMMONED_DEAD_STAGES)
                + clearMap(roster, RosterFields.SUMMONED_REVIVE_COUNTS)
                + clearList(roster, RosterFields.SUMMONED_DEATHS);
        clearedDynamicForms =
            clearMap(roster, RosterFields.INTRUSION_NPCS)
                + clearMap(roster, RosterFields.TRANSFORMED_FORMS);
      }
    }

    boolean sessionActorsReset = false;
    boolean bossFlagReset = false;
    if (session != null) {
      session.resetQuestActors();
      session.combatBossSector(false);
      sessionActorsReset = true;
      bossFlagReset = true;
    }

    return new TransitionAudit(
        clearedLastValidPos,
        clearedSummonedMeta,
        clearedDynamicForms,
        sessionActorsReset,
        bossFlagReset);
  }

  /**
   * Fail-closed authoritative target coordinate resolution unified across outer contact checks and
   * inner projectile/melee authority checks.
   */
  public static TargetPosDecision resolveAuthoritativeTarget(
      long roomGeneration,
      float[] sessionLootPos,
      float[] rosterFallbackPos,
      long fallbackGeneration,
      boolean unregisteredMelee) {
    if (sessionLootPos != null) {
      Vec sessionVec = toValidVec(sessionLootPos);
      if (sessionVec == null) {
        return TargetPosDecision.reject(unregisteredMelee);
      }
      return TargetPosDecision.accept(
          DecisionReason.ACCEPTED_SESSION_LOOT_POS, sessionVec, unregisteredMelee);
    }

    if (fallbackGeneration != roomGeneration) {
      return TargetPosDecision.reject(unregisteredMelee);
    }
    Vec fallbackVec = toValidVec(rosterFallbackPos);
    if (fallbackVec == null) {
      return TargetPosDecision.reject(unregisteredMelee);
    }
    return TargetPosDecision.accept(
        DecisionReason.ACCEPTED_ROSTER_FALLBACK_POS, fallbackVec, unregisteredMelee);
  }

  /**
   * Evaluates 3D distance against the unified target decision, enforcing the 350.0 melee cap for
   * unregistered melee contacts and the configured range cap for registered skills.
   */
  public static boolean isWithinAuthoritativeRange(
      Vec origin, TargetPosDecision decision, double maxRange) {
    if (origin == null || decision == null || !decision.allowed() || decision.targetPos() == null) {
      return false;
    }
    if (!isFiniteVec(origin) || !isFiniteVec(decision.targetPos())) {
      return false;
    }
    double limit = resolveRangeLimit(decision.unregisteredMelee(), maxRange);
    double dx = origin.x() - decision.targetPos().x();
    double dy = origin.y() - decision.targetPos().y();
    double dz = origin.z() - decision.targetPos().z();
    double distance = Math.sqrt(dx * dx + dy * dy + dz * dz);
    return Double.isFinite(distance) && distance <= limit;
  }

  private static double resolveRangeLimit(boolean unregisteredMelee, double maxRange) {
    boolean validMax = Double.isFinite(maxRange) && maxRange > 0.0;
    if (unregisteredMelee) {
      return validMax
          ? Math.min(maxRange, MAX_UNREGISTERED_MELEE_RANGE)
          : MAX_UNREGISTERED_MELEE_RANGE;
    }
    return validMax ? maxRange : DEFAULT_PROJECTILE_RANGE;
  }

  private static Vec toValidVec(float[] pos) {
    if (pos == null || pos.length < 3) {
      return null;
    }
    float x = pos[0];
    float y = pos[1];
    float z = pos[2];
    if (!Float.isFinite(x) || !Float.isFinite(y) || !Float.isFinite(z)) {
      return null;
    }
    if (x == 0.0f && y == 0.0f && z == 0.0f) {
      return null;
    }
    return new Vec(x, y, z);
  }

  private static boolean isFiniteVec(Vec vec) {
    return Double.isFinite(vec.x()) && Double.isFinite(vec.y()) && Double.isFinite(vec.z());
  }

  private static int clearMap(Object roster, Field field) {
    Object value = readField(roster, field);
    if (!(value instanceof Map<?, ?> map)) {
      return 0;
    }
    int size = map.size();
    map.clear();
    return size;
  }

  private static int clearList(Object roster, Field field) {
    Object value = readField(roster, field);
    if (!(value instanceof List<?> list)) {
      return 0;
    }
    int size = list.size();
    list.clear();
    return size;
  }

  private static Object readField(Object target, Field field) {
    try {
      return field.get(target);
    } catch (IllegalAccessException e) {
      throw new IllegalStateException("Unable to read field " + field.getName(), e);
    }
  }
}
