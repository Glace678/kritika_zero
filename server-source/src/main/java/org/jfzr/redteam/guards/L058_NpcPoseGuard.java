// 【模块职责】校验客户端上报的存活敌对 NPC 坐标样本，拦截瞬移拉怪、越界漂移与垂直浮空伪造。
// 【上游入口与下游输出】供 StageCombatCoordinator.observeNpcMotion 与 refreshNpcPose 1 行接入；输出不可变 Decision 与 FairPlay Signal。
// 【线程模型与不变量】无状态 evaluate 纯函数线程安全；房间锚点账本按 StageCombatState 弱引用并随 sectorEntryGeneration 自动重置，拒绝未锚定与非有限坐标。
// 【安全修改指南（供人类与轻量 AI 阅读）】阈值须对齐 MonsterLootSync（350/1200）且不改原版伤害系数；修改后编译并运行 L058_CombatHitSpoofFuzzTest。
package org.jfzr.redteam.guards;

import java.util.HashMap;
import java.util.Map;
import java.util.WeakHashMap;
import org.jfzr.fairplay.Signal;
import org.jfzr.protocol.LootPositionCodec;
import org.jfzr.protocol.StageCombatState;
import org.jfzr.session.Session;

/**
 * Bounded validation capsule for hostile NPC pose updates reported by clients via
 * {@link LootPositionCodec} frames (e.g. {@code 0xA8B2}/{@code 0x1E82}).
 */
public final class L058_NpcPoseGuard {
  public static final double DEFAULT_MAX_STEP_HORIZONTAL = 350.0;
  public static final double DEFAULT_MAX_STEP_VERTICAL = 250.0;
  public static final double DEFAULT_MAX_ANCHOR_DRIFT_HORIZONTAL = 1200.0;
  public static final double DEFAULT_MAX_ANCHOR_DRIFT_VERTICAL = 300.0;
  public static final double DEFAULT_MAX_ABS_HORIZONTAL = 100_000.0;
  public static final double DEFAULT_MAX_ABS_VERTICAL = 10_000.0;

  private static final int WEIGHT_NON_FINITE = 100;
  private static final int WEIGHT_OUT_OF_BOUNDS = 100;
  private static final int WEIGHT_UNANCHORED = 40;
  private static final int WEIGHT_STEP_HORIZONTAL = 80;
  private static final int WEIGHT_STEP_VERTICAL = 70;
  private static final int WEIGHT_DRIFT_HORIZONTAL = 80;
  private static final int WEIGHT_DRIFT_VERTICAL = 70;

  private static final WeakHashMap<StageCombatState, RoomAnchorLedger> ROOM_LEDGERS =
      new WeakHashMap<>();

  public enum Reason {
    ACCEPTED,
    NON_FINITE_COORDINATE,
    OUT_OF_WORLD_BOUNDS,
    UNANCHORED_NPC,
    HORIZONTAL_STEP_EXCEEDED,
    VERTICAL_STEP_EXCEEDED,
    HORIZONTAL_ANCHOR_DRIFT_EXCEEDED,
    VERTICAL_ANCHOR_DRIFT_EXCEEDED
  }

  public record Policy(
      double maxStepHorizontal,
      double maxStepVertical,
      double maxAnchorDriftHorizontal,
      double maxAnchorDriftVertical,
      double maxAbsHorizontal,
      double maxAbsVertical) {
    public static final Policy STANDARD =
        new Policy(
            DEFAULT_MAX_STEP_HORIZONTAL,
            DEFAULT_MAX_STEP_VERTICAL,
            DEFAULT_MAX_ANCHOR_DRIFT_HORIZONTAL,
            DEFAULT_MAX_ANCHOR_DRIFT_VERTICAL,
            DEFAULT_MAX_ABS_HORIZONTAL,
            DEFAULT_MAX_ABS_VERTICAL);

    public Policy {
      requirePositiveFinite(maxStepHorizontal, "maxStepHorizontal");
      requirePositiveFinite(maxStepVertical, "maxStepVertical");
      requirePositiveFinite(maxAnchorDriftHorizontal, "maxAnchorDriftHorizontal");
      requirePositiveFinite(maxAnchorDriftVertical, "maxAnchorDriftVertical");
      requirePositiveFinite(maxAbsHorizontal, "maxAbsHorizontal");
      requirePositiveFinite(maxAbsVertical, "maxAbsVertical");
    }

    private static void requirePositiveFinite(double value, String name) {
      if (!Double.isFinite(value) || value <= 0.0) {
        throw new IllegalArgumentException(name + " must be finite and > 0");
      }
    }
  }

  public record Decision(
      boolean accepted,
      Reason reason,
      double observed,
      double allowed,
      int riskWeight,
      Signal.Kind signalKind) {
    public static final Decision OK =
        new Decision(true, Reason.ACCEPTED, 0.0, 0.0, 0, Signal.Kind.OK);

    public Decision {
      if (reason == null || signalKind == null || riskWeight < 0) {
        throw new IllegalArgumentException("Invalid pose guard decision");
      }
    }

    public boolean rejected() {
      return !accepted;
    }

    public Signal toSignal() {
      if (accepted) {
        return Signal.OK;
      }
      double safeObserved = Double.isFinite(observed) ? observed : allowed;
      double safeAllowed = Double.isFinite(allowed) ? allowed : 0.0;
      return new Signal(signalKind, riskWeight, safeObserved, safeAllowed, riskWeight >= 100);
    }

    static Decision reject(
        Reason reason, double observed, double allowed, int riskWeight, Signal.Kind kind) {
      return new Decision(false, reason, observed, allowed, riskWeight, kind);
    }
  }

  private static final class RoomAnchorLedger {
    long generation;
    final Map<Integer, double[]> anchors = new HashMap<>();

    RoomAnchorLedger(long generation) {
      this.generation = generation;
    }

    void resetIfNeeded(long currentGeneration) {
      if (generation != currentGeneration) {
        generation = currentGeneration;
        anchors.clear();
      }
    }
  }

  private L058_NpcPoseGuard() {}

  public static Decision evaluate(
      double prevX,
      double prevY,
      double prevZ,
      double anchorX,
      double anchorY,
      double anchorZ,
      double candX,
      double candY,
      double candZ) {
    return evaluate(
        prevX, prevY, prevZ, anchorX, anchorY, anchorZ, candX, candY, candZ, Policy.STANDARD);
  }

  public static Decision evaluate(
      double prevX,
      double prevY,
      double prevZ,
      double anchorX,
      double anchorY,
      double anchorZ,
      double candX,
      double candY,
      double candZ,
      Policy policy) {
    Policy effective = policy != null ? policy : Policy.STANDARD;
    Decision candidateCheck = checkCandidate(candX, candY, candZ, effective);
    if (candidateCheck != null) {
      return candidateCheck;
    }
    if (!isWithinBounds(anchorX, anchorY, anchorZ, effective)) {
      return Decision.reject(
          Reason.UNANCHORED_NPC, 0.0, effective.maxAnchorDriftHorizontal(),
          WEIGHT_UNANCHORED, Signal.Kind.GEOMETRY);
    }
    boolean hasPrev = isWithinBounds(prevX, prevY, prevZ, effective);
    double baseX = hasPrev ? prevX : anchorX;
    double baseY = hasPrev ? prevY : anchorY;
    double baseZ = hasPrev ? prevZ : anchorZ;
    return evaluateDisplacement(baseX, baseY, baseZ, anchorX, anchorY, anchorZ,
        candX, candY, candZ, effective);
  }

  public static Decision evaluate(
      float[] previous, float[] anchor, float[] candidate, Policy policy) {
    Policy effective = policy != null ? policy : Policy.STANDARD;
    if (!hasThreeCoords(candidate)) {
      return Decision.reject(
          Reason.NON_FINITE_COORDINATE, Double.NaN, effective.maxAbsHorizontal(),
          WEIGHT_NON_FINITE, Signal.Kind.GEOMETRY);
    }
    if (!hasThreeCoords(anchor)) {
      return Decision.reject(
          Reason.UNANCHORED_NPC, 0.0, effective.maxAnchorDriftHorizontal(),
          WEIGHT_UNANCHORED, Signal.Kind.GEOMETRY);
    }
    double prevX = hasThreeCoords(previous) ? previous[0] : Double.NaN;
    double prevY = hasThreeCoords(previous) ? previous[1] : Double.NaN;
    double prevZ = hasThreeCoords(previous) ? previous[2] : Double.NaN;
    return evaluate(
        prevX, prevY, prevZ, anchor[0], anchor[1], anchor[2],
        candidate[0], candidate[1], candidate[2], effective);
  }

  public static void registerAnchor(
      StageCombatState room, int npcSerial, double x, double y, double z) {
    if (room == null || npcSerial == 0 || !isWithinBounds(x, y, z, Policy.STANDARD)) {
      return;
    }
    RoomAnchorLedger ledger = ledgerFor(room);
    synchronized (ledger) {
      ledger.resetIfNeeded(room.sectorEntryGeneration());
      ledger.anchors.put(npcSerial, new double[] {x, y, z});
    }
  }

  public static void resetRoom(StageCombatState room) {
    if (room == null) {
      return;
    }
    synchronized (ROOM_LEDGERS) {
      ROOM_LEDGERS.remove(room);
    }
  }

  public static Decision verify(
      StageCombatState room, Session session, LootPositionCodec.Position sample) {
    return verify(room, session, sample, Policy.STANDARD);
  }

  public static Decision verify(
      StageCombatState room, Session session, LootPositionCodec.Position sample, Policy policy) {
    Policy effective = policy != null ? policy : Policy.STANDARD;
    if (sample == null) {
      return Decision.reject(
          Reason.NON_FINITE_COORDINATE, Double.NaN, effective.maxAbsHorizontal(),
          WEIGHT_NON_FINITE, Signal.Kind.GEOMETRY);
    }
    if (room == null || session == null || sample.serial() == 0) {
      return Decision.reject(
          Reason.UNANCHORED_NPC, 0.0, effective.maxAnchorDriftHorizontal(),
          WEIGHT_UNANCHORED, Signal.Kind.GEOMETRY);
    }
    float[] previous = session.lootPosition(sample.serial());
    double prevX = hasThreeCoords(previous) ? previous[0] : Double.NaN;
    double prevY = hasThreeCoords(previous) ? previous[1] : Double.NaN;
    double prevZ = hasThreeCoords(previous) ? previous[2] : Double.NaN;
    return verify(
        room, sample.serial(), prevX, prevY, prevZ, sample.x(), sample.y(), sample.z(), effective);
  }

  public static Decision verify(
      StageCombatState room,
      int npcSerial,
      double prevX,
      double prevY,
      double prevZ,
      double candX,
      double candY,
      double candZ) {
    return verify(room, npcSerial, prevX, prevY, prevZ, candX, candY, candZ, Policy.STANDARD);
  }

  public static Decision verify(
      StageCombatState room,
      int npcSerial,
      double prevX,
      double prevY,
      double prevZ,
      double candX,
      double candY,
      double candZ,
      Policy policy) {
    Policy effective = policy != null ? policy : Policy.STANDARD;
    Decision candidateCheck = checkCandidate(candX, candY, candZ, effective);
    if (candidateCheck != null) {
      return candidateCheck;
    }
    if (room == null || npcSerial == 0) {
      return Decision.reject(
          Reason.UNANCHORED_NPC, 0.0, effective.maxAnchorDriftHorizontal(),
          WEIGHT_UNANCHORED, Signal.Kind.GEOMETRY);
    }
    double[] anchor = resolveOrPinAnchor(room, npcSerial, prevX, prevY, prevZ, effective);
    if (anchor == null) {
      return Decision.reject(
          Reason.UNANCHORED_NPC, 0.0, effective.maxAnchorDriftHorizontal(),
          WEIGHT_UNANCHORED, Signal.Kind.GEOMETRY);
    }
    return evaluate(
        prevX, prevY, prevZ, anchor[0], anchor[1], anchor[2], candX, candY, candZ, effective);
  }

  private static Decision checkCandidate(double x, double y, double z, Policy policy) {
    if (!Double.isFinite(x) || !Double.isFinite(y) || !Double.isFinite(z)) {
      return Decision.reject(
          Reason.NON_FINITE_COORDINATE, Double.NaN, policy.maxAbsHorizontal(),
          WEIGHT_NON_FINITE, Signal.Kind.GEOMETRY);
    }
    double maxH = Math.max(Math.abs(x), Math.abs(z));
    if (maxH > policy.maxAbsHorizontal()) {
      return Decision.reject(
          Reason.OUT_OF_WORLD_BOUNDS, maxH, policy.maxAbsHorizontal(),
          WEIGHT_OUT_OF_BOUNDS, Signal.Kind.GEOMETRY);
    }
    double absY = Math.abs(y);
    if (absY > policy.maxAbsVertical()) {
      return Decision.reject(
          Reason.OUT_OF_WORLD_BOUNDS, absY, policy.maxAbsVertical(),
          WEIGHT_OUT_OF_BOUNDS, Signal.Kind.GEOMETRY);
    }
    return null;
  }

  private static Decision evaluateDisplacement(
      double baseX,
      double baseY,
      double baseZ,
      double anchorX,
      double anchorY,
      double anchorZ,
      double candX,
      double candY,
      double candZ,
      Policy policy) {
    double stepH = Math.hypot(candX - baseX, candZ - baseZ);
    if (!Double.isFinite(stepH) || stepH > policy.maxStepHorizontal()) {
      return Decision.reject(
          Reason.HORIZONTAL_STEP_EXCEEDED, stepH, policy.maxStepHorizontal(),
          WEIGHT_STEP_HORIZONTAL, Signal.Kind.DISCONTINUITY);
    }
    double stepV = Math.abs(candY - baseY);
    if (!Double.isFinite(stepV) || stepV > policy.maxStepVertical()) {
      return Decision.reject(
          Reason.VERTICAL_STEP_EXCEEDED, stepV, policy.maxStepVertical(),
          WEIGHT_STEP_VERTICAL, Signal.Kind.FLIGHT);
    }
    double driftH = Math.hypot(candX - anchorX, candZ - anchorZ);
    if (!Double.isFinite(driftH) || driftH > policy.maxAnchorDriftHorizontal()) {
      return Decision.reject(
          Reason.HORIZONTAL_ANCHOR_DRIFT_EXCEEDED, driftH, policy.maxAnchorDriftHorizontal(),
          WEIGHT_DRIFT_HORIZONTAL, Signal.Kind.DISCONTINUITY);
    }
    double driftV = Math.abs(candY - anchorY);
    if (!Double.isFinite(driftV) || driftV > policy.maxAnchorDriftVertical()) {
      return Decision.reject(
          Reason.VERTICAL_ANCHOR_DRIFT_EXCEEDED, driftV, policy.maxAnchorDriftVertical(),
          WEIGHT_DRIFT_VERTICAL, Signal.Kind.FLIGHT);
    }
    return Decision.OK;
  }

  private static RoomAnchorLedger ledgerFor(StageCombatState room) {
    synchronized (ROOM_LEDGERS) {
      return ROOM_LEDGERS.computeIfAbsent(
          room, r -> new RoomAnchorLedger(r.sectorEntryGeneration()));
    }
  }

  private static double[] resolveOrPinAnchor(
      StageCombatState room,
      int npcSerial,
      double prevX,
      double prevY,
      double prevZ,
      Policy policy) {
    RoomAnchorLedger ledger = ledgerFor(room);
    synchronized (ledger) {
      ledger.resetIfNeeded(room.sectorEntryGeneration());
      double[] anchor = ledger.anchors.get(npcSerial);
      if (anchor == null && isWithinBounds(prevX, prevY, prevZ, policy)) {
        anchor = new double[] {prevX, prevY, prevZ};
        ledger.anchors.put(npcSerial, anchor);
      }
      return anchor;
    }
  }

  private static boolean hasThreeCoords(float[] coords) {
    return coords != null && coords.length >= 3;
  }

  private static boolean isWithinBounds(double x, double y, double z, Policy policy) {
    return Double.isFinite(x)
        && Double.isFinite(y)
        && Double.isFinite(z)
        && Math.abs(x) <= policy.maxAbsHorizontal()
        && Math.abs(z) <= policy.maxAbsHorizontal()
        && Math.abs(y) <= policy.maxAbsVertical();
  }
}
