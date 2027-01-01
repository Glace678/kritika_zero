// 【模块职责】整合 L061 传送门扇区清场态、前置踩门快照与空间距离联合校验的零冲突守卫胶囊。
// 【上游入口与下游输出】供 StageSectorRouter.onStepInWarpGate 与 onChangeSector 单行接线；复用 L061_WarpGateProximityGuard、StageWaveRuntime.Passage 与 FairPlayReportBridge 边界。
// 【线程模型与不变量】按会话弱引用并发加锁维护踩门快照；非有限或越界玩家坐标一律拒绝，缺失门坐标时仅告警并安全降级。
// 【安全修改指南（供人类与轻量 AI 阅读）】调整校验策略后执行 python3 server-source/build.py 与 L061_WarpGateClearAndProximityFuzzTest 核对。
package org.jfzr.redteam.guards;

import java.util.Map;
import java.util.Objects;
import java.util.WeakHashMap;
import org.jfzr.fairplay.FairPlayReportBridge;
import org.jfzr.handler.StageSectorRouter;
import org.jfzr.session.Session;
import org.jfzr.world.stage.StageGraph;
import org.jfzr.world.stage.StageWaveRuntime;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

public final class L061_WarpGateClearAndProximityGuard {
  private static final Logger log =
      LoggerFactory.getLogger(L061_WarpGateClearAndProximityGuard.class);

  public enum RejectReason {
    ALLOWED,
    ALLOWED_DEGRADED_MISSING_GATE,
    INVALID_CONTEXT,
    SECTOR_NOT_CLEARED,
    INVALID_PLAYER_COORDINATES,
    OUT_OF_GATE_PROXIMITY,
    MISSING_STEP_IN_PREREQUISITE,
    STEP_IN_THROTTLED_OR_DUPLICATE
  }

  public record Decision(boolean allowed, RejectReason reason, boolean degradedMissingGate) {
    public static Decision allow(boolean degradedMissingGate) {
      RejectReason code =
          degradedMissingGate ? RejectReason.ALLOWED_DEGRADED_MISSING_GATE : RejectReason.ALLOWED;
      return new Decision(true, code, degradedMissingGate);
    }

    public static Decision reject(RejectReason reason) {
      return new Decision(false, reason, false);
    }
  }

  private record StepInRecord(
      long characterId, String stageId, String sectorId, String gateId, long recordedAtMs) {
    boolean matches(long charId, String stage, String sector, String gate) {
      return characterId == charId
          && Objects.equals(stageId, stage)
          && Objects.equals(sectorId, sector)
          && Objects.equals(gateId, gate);
    }
  }

  private static final Map<Session, StepInRecord> ACTIVE_STEP_INS = new WeakHashMap<>();

  private L061_WarpGateClearAndProximityGuard() {}

  /**
   * StageSectorRouter.onStepInWarpGate（L128）单行接线入口。
   * 自动读取当前会话波次清场态，联合校验清场、玩家坐标边界、传送门距离与写库去重限流。
   */
  public static boolean authorizeStepInWarpGate(
      Session session,
      StageGraph stageGraph,
      String stageId,
      String sectorId,
      String gateId,
      boolean stepIn) {
    StageWaveRuntime.Passage passage = resolvePassage(session, stageId, sectorId);
    return evaluateStepIn(
            session, stageGraph, stageId, sectorId, gateId, stepIn, passage, System.currentTimeMillis())
        .allowed();
  }

  /**
   * 显式传入 StageWaveRuntime.Passage 与时间戳的踩门裁决入口，便于测试与审计复现。
   */
  public static Decision evaluateStepIn(
      Session session,
      StageGraph stageGraph,
      String stageId,
      String sectorId,
      String gateId,
      boolean stepIn,
      StageWaveRuntime.Passage passage,
      long nowMs) {
    if (!hasValidContext(session, stageId, sectorId, gateId)) {
      return Decision.reject(RejectReason.INVALID_CONTEXT);
    }
    if (passage != StageWaveRuntime.Passage.READY) {
      log.debug(
          "[L061] Rejected 0x75AA before sector clear: char={} gate={} passage={}",
          session.characterId(),
          gateId,
          passage);
      return Decision.reject(RejectReason.SECTOR_NOT_CLEARED);
    }
    if (!isValidPlayerPosition(session.scenePosition())) {
      log.warn(
          "[L061] Rejected 0x75AA with invalid/out-of-bounds player coordinates: char={} gate={}",
          session.characterId(),
          gateId);
      return Decision.reject(RejectReason.INVALID_PLAYER_COORDINATES);
    }
    if (!stepIn) {
      return handleStepOut(session, stageId, sectorId, gateId, nowMs);
    }
    Decision proximity = checkProximityWithDegradation(session.scenePosition(), stageGraph, sectorId, gateId);
    if (!proximity.allowed()) {
      return proximity;
    }
    boolean persistable =
        L061_WarpGateProximityGuard.shouldPersistStepIn(
            session, stageId, sectorId, gateId, true, true, nowMs);
    if (!persistable) {
      return Decision.reject(RejectReason.STEP_IN_THROTTLED_OR_DUPLICATE);
    }
    recordStepIn(session, stageId, sectorId, gateId, nowMs);
    return proximity;
  }

  /**
   * StageSectorRouter.onChangeSector（L298）单行接线入口。
   * 联合校验扇区清场态、玩家坐标边界、前置踩门快照与目标传送门距离。
   */
  public static boolean authorizeSectorChange(
      Session session,
      StageGraph stageGraph,
      String stageId,
      String sectorId,
      String gateId,
      StageWaveRuntime.Passage passage) {
    return evaluateSectorChange(
            session, stageGraph, stageId, sectorId, gateId, passage, System.currentTimeMillis())
        .allowed();
  }

  /**
   * 显式传入 StageWaveRuntime.Passage 与时间戳的切区裁决入口，便于测试与审计复现。
   */
  public static Decision evaluateSectorChange(
      Session session,
      StageGraph stageGraph,
      String stageId,
      String sectorId,
      String gateId,
      StageWaveRuntime.Passage passage,
      long nowMs) {
    if (!hasValidContext(session, stageId, sectorId, gateId)) {
      return Decision.reject(RejectReason.INVALID_CONTEXT);
    }
    if (passage != StageWaveRuntime.Passage.READY) {
      log.debug(
          "[L061] Rejected 0xD753 before sector clear: char={} gate={} passage={}",
          session.characterId(),
          gateId,
          passage);
      return Decision.reject(RejectReason.SECTOR_NOT_CLEARED);
    }
    if (!isValidPlayerPosition(session.scenePosition())) {
      log.warn(
          "[L061] Rejected 0xD753 with invalid/out-of-bounds player coordinates: char={} gate={}",
          session.characterId(),
          gateId);
      return Decision.reject(RejectReason.INVALID_PLAYER_COORDINATES);
    }
    if (!hasMatchingStepIn(session, stageId, sectorId, gateId)) {
      log.debug(
          "[L061] Rejected 0xD753 without prior step-in snapshot: char={} stage={} sector={} gate={}",
          session.characterId(),
          stageId,
          sectorId,
          gateId);
      return Decision.reject(RejectReason.MISSING_STEP_IN_PREREQUISITE);
    }
    Decision proximity = checkProximityWithDegradation(session.scenePosition(), stageGraph, sectorId, gateId);
    if (!proximity.allowed()) {
      return proximity;
    }
    consumeStepIn(session, stageId, sectorId, gateId);
    return proximity;
  }

  /**
   * 校验显式玩家坐标是否合法且在目标传送门容差范围内；
   * 非有限浮点或越界玩家坐标直接拒绝，缺门坐标时按安全降级放行并告警。
   */
  public static Decision evaluateProximity(
      float[] playerPos, StageGraph stageGraph, String sectorId, String gateId) {
    if (!isValidPlayerPosition(playerPos)) {
      log.warn("[L061] Rejected warp proximity check with invalid/out-of-bounds player coordinates");
      return Decision.reject(RejectReason.INVALID_PLAYER_COORDINATES);
    }
    if (isBlank(sectorId) || isBlank(gateId)) {
      return Decision.reject(RejectReason.INVALID_CONTEXT);
    }
    return checkProximityWithDegradation(playerPos, stageGraph, sectorId, gateId);
  }

  /** 清理会话在 L061 传送门守卫链中的全部内存状态，用于切区、下线或测试隔离。 */
  public static void clearSessionState(Session session) {
    if (session == null) {
      return;
    }
    synchronized (ACTIVE_STEP_INS) {
      ACTIVE_STEP_INS.remove(session);
    }
    L061_WarpGateProximityGuard.clearSessionState(session);
  }

  /** 查询当前会话是否持有匹配目标传送门的有效踩门前置快照。 */
  public static boolean hasMatchingStepIn(
      Session session, String stageId, String sectorId, String gateId) {
    if (!hasValidContext(session, stageId, sectorId, gateId)) {
      return false;
    }
    long charId = session.characterId();
    synchronized (ACTIVE_STEP_INS) {
      StepInRecord record = ACTIVE_STEP_INS.get(session);
      if (record != null && record.matches(charId, stageId, sectorId, gateId)) {
        return true;
      }
    }
    StageSectorRouter.WarpGateState active =
        StageSectorRouter.activeWarpGateState(charId, stageId, sectorId);
    return active != null && active.stepIn() && gateId.equals(active.gateId());
  }

  private static Decision handleStepOut(
      Session session, String stageId, String sectorId, String gateId, long nowMs) {
    consumeStepIn(session, stageId, sectorId, gateId);
    boolean persistable =
        L061_WarpGateProximityGuard.shouldPersistStepIn(
            session, stageId, sectorId, gateId, false, true, nowMs);
    if (!persistable) {
      return Decision.reject(RejectReason.STEP_IN_THROTTLED_OR_DUPLICATE);
    }
    return Decision.allow(false);
  }

  private static Decision checkProximityWithDegradation(
      float[] playerPos, StageGraph stageGraph, String sectorId, String gateId) {
    StageGraph.Gate gate = resolveGate(stageGraph, sectorId, gateId);
    if (gate == null || gate.position() == null) {
      boolean allowed =
          L061_WarpGateProximityGuard.isWithinGateProximity(
              playerPos, null, L061_WarpGateProximityGuard.DEFAULT_PROXIMITY_TOLERANCE);
      return allowed
          ? Decision.allow(true)
          : Decision.reject(RejectReason.OUT_OF_GATE_PROXIMITY);
    }
    float[] gatePos = new float[] {(float) gate.position().x(), (float) gate.position().z()};
    double tolerance = effectiveTolerance(gate.radius());
    boolean within = L061_WarpGateProximityGuard.isWithinGateProximity(playerPos, gatePos, tolerance);
    return within ? Decision.allow(false) : Decision.reject(RejectReason.OUT_OF_GATE_PROXIMITY);
  }

  private static StageWaveRuntime.Passage resolvePassage(
      Session session, String stageId, String sectorId) {
    if (session == null || session.stageRoom() == null || session.channel() == null) {
      return StageWaveRuntime.Passage.WRONG_OWNER;
    }
    return session
        .stageRoom()
        .waves()
        .passage(session, session.stageRoom().combat(), stageId, sectorId);
  }

  private static void recordStepIn(
      Session session, String stageId, String sectorId, String gateId, long nowMs) {
    synchronized (ACTIVE_STEP_INS) {
      ACTIVE_STEP_INS.put(
          session, new StepInRecord(session.characterId(), stageId, sectorId, gateId, nowMs));
    }
  }

  private static void consumeStepIn(
      Session session, String stageId, String sectorId, String gateId) {
    synchronized (ACTIVE_STEP_INS) {
      StepInRecord current = ACTIVE_STEP_INS.get(session);
      if (current != null
          && current.matches(session.characterId(), stageId, sectorId, gateId)) {
        ACTIVE_STEP_INS.remove(session);
      }
    }
  }

  private static StageGraph.Gate resolveGate(
      StageGraph stageGraph, String sectorId, String gateId) {
    if (stageGraph == null) {
      return null;
    }
    StageGraph.Sector sector = stageGraph.sectors().get(sectorId);
    if (sector == null) {
      return null;
    }
    return sector.gates().get(gateId);
  }

  private static double effectiveTolerance(Double gateRadius) {
    if (gateRadius != null && Double.isFinite(gateRadius) && gateRadius >= 0.0) {
      return gateRadius + L061_WarpGateProximityGuard.CLIENT_SYNC_LAG_MARGIN;
    }
    return L061_WarpGateProximityGuard.DEFAULT_PROXIMITY_TOLERANCE;
  }

  private static boolean isValidPlayerPosition(float[] playerPos) {
    if (playerPos == null || playerPos.length < 2) {
      return false;
    }
    if (playerPos.length >= 3) {
      return FairPlayReportBridge.isWithinBounds(playerPos);
    }
    return FairPlayReportBridge.isWithinBounds(new float[] {playerPos[0], 0.0f, playerPos[1]});
  }

  private static boolean hasValidContext(
      Session session, String stageId, String sectorId, String gateId) {
    return session != null
        && session.characterId() > 0
        && !isBlank(stageId)
        && !isBlank(sectorId)
        && !isBlank(gateId);
  }

  private static boolean isBlank(String value) {
    return value == null || value.isBlank();
  }
}
