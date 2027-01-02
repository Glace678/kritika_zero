// 【模块职责】提供 L060 地板坐标变更（OP_CHANGE_FLOOR 4372）防御胶囊，阻断非战斗态、死亡态与超界坐标篡改。
// 【上游入口与下游输出】供 P12CombatReports.applyChangeFloor 接线调用；只读依赖 Session、ActorReportState 与 FairPlayReportBridge.isWithinBounds。
// 【线程模型与不变量】纯无状态静态校验，线程安全无锁；合法副本存活态与安全世界边界内的地板更新 100% 放行。
// 【安全修改指南（供人类与轻量 AI 阅读）】修改校验规则或开关后须重跑 L060_ChangeFloorGuardTest 与 python3 server-source/build.py。
package org.jfzr.redteam.guards;

import org.jfzr.fairplay.FairPlayReportBridge;
import org.jfzr.feature.P12CombatReports;
import org.jfzr.session.Session;

/**
 * L060 zero-conflict defense capsule for {@code OP_CHANGE_FLOOR} (4372).
 *
 * <p>Rejects floor coordinate updates from town/non-combat sessions, missing stage rooms, dead
 * actors, owner mismatches, non-finite vectors, and out-of-bounds coordinates (such as {@code
 * ±Float.MAX_VALUE}) while preserving legitimate movable floor skills inside combat instances.
 *
 * <p>Rollback: {@code -Djfzr.l060.changeFloorGuard=false} restores the legacy finite-vector and
 * ownership-only gate.
 */
public final class L060_ChangeFloorGuard {
  public static final String GUARD_ENABLED_PROP = "jfzr.l060.changeFloorGuard";

  /** Structured guard decision for audit logging and deterministic unit assertions. */
  public enum Decision {
    ALLOWED,
    ALLOWED_BYPASS_DISABLED,
    REJECTED_NULL_SESSION,
    REJECTED_OWNER_MISMATCH,
    REJECTED_VILLAGE_SESSION,
    REJECTED_NO_STAGE_ROOM,
    REJECTED_DEAD_OR_NULL_STATE,
    REJECTED_NON_FINITE_VECTOR,
    REJECTED_OUT_OF_BOUNDS
  }

  private L060_ChangeFloorGuard() {}

  public static boolean isGuardEnabled() {
    return Boolean.parseBoolean(System.getProperty(GUARD_ENABLED_PROP, "true"));
  }

  /**
   * One-line gate for {@code P12CombatReports.applyChangeFloor}.
   *
   * @return {@code true} only when the session is alive in an active combat stage room, owns
   *     {@code ownerSerial}, supplies finite position/direction vectors, and stays within {@link
   *     FairPlayReportBridge#isWithinBounds(float[])}.
   */
  public static boolean allowChangeFloor(
      Session session,
      P12CombatReports.ActorReportState state,
      int ownerSerial,
      float posX,
      float posY,
      float posZ,
      float dirX,
      float dirY,
      float dirZ) {
    Decision decision =
        evaluateChangeFloor(session, state, ownerSerial, posX, posY, posZ, dirX, dirY, dirZ);
    return decision == Decision.ALLOWED || decision == Decision.ALLOWED_BYPASS_DISABLED;
  }

  /** Evaluates {@code OP_CHANGE_FLOOR} invariants and returns a structured {@link Decision}. */
  public static Decision evaluateChangeFloor(
      Session session,
      P12CombatReports.ActorReportState state,
      int ownerSerial,
      float posX,
      float posY,
      float posZ,
      float dirX,
      float dirY,
      float dirZ) {
    if (session == null) {
      return Decision.REJECTED_NULL_SESSION;
    }
    if (session.playerSerial() <= 0 || ownerSerial != session.playerSerial()) {
      return Decision.REJECTED_OWNER_MISMATCH;
    }
    if (!isFiniteCoords(posX, posY, posZ, dirX, dirY, dirZ)) {
      return Decision.REJECTED_NON_FINITE_VECTOR;
    }
    if (!isGuardEnabled()) {
      return Decision.ALLOWED_BYPASS_DISABLED;
    }
    if (session.villageEntry()) {
      return Decision.REJECTED_VILLAGE_SESSION;
    }
    if (session.stageRoom() == null) {
      return Decision.REJECTED_NO_STAGE_ROOM;
    }
    if (state == null || state.dead) {
      return Decision.REJECTED_DEAD_OR_NULL_STATE;
    }
    if (!FairPlayReportBridge.isWithinBounds(new float[] {posX, posY, posZ})) {
      return Decision.REJECTED_OUT_OF_BOUNDS;
    }
    return Decision.ALLOWED;
  }

  private static boolean isFiniteCoords(
      float posX, float posY, float posZ, float dirX, float dirY, float dirZ) {
    return Float.isFinite(posX)
        && Float.isFinite(posY)
        && Float.isFinite(posZ)
        && Float.isFinite(dirX)
        && Float.isFinite(dirY)
        && Float.isFinite(dirZ);
  }
}
