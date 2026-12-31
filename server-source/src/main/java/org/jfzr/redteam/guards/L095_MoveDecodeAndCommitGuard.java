// 【模块职责】提供移动上行包的一次解码不可变视图、速度/坐标/边界门禁校验与校验通过后的原子提交防御胶囊。
// 【上游入口与下游输出】供 TownServiceRouter / GameHandler 接线调用，复用 VillagePositionStream 原生解码器并回调锚点提交与 AOI 广播。
// 【线程模型与不变量】synchronized 保护单会话锚点与位移令牌桶；任何非法帧在提交前被拦截，绝不污染 scenePosition 或触发 AOI 通知。
// 【安全修改指南（供人类与轻量 AI 阅读）】修改阈值或解码契约后须运行 L095_MoveDecodeAndCommitGuardTest 与 MovementValidationIsolationTest。

package org.jfzr.redteam.guards;

import java.util.Objects;
import java.util.function.Consumer;
import java.util.function.Function;
import org.jfzr.net.aoi.VillagePositionStream;
import org.jfzr.protocol.Packet;

public final class L095_MoveDecodeAndCommitGuard {
  private static final double DEFAULT_UNITS_PER_METRE = 10.0;
  private static final double DEFAULT_MAX_COORD_METRES = 10_000.0;
  private static final double MAX_SAFE_COORD_METRES = 1e7;
  private static final double DEFAULT_BURST_METRES = 15.0;
  private static final double DEFAULT_MAX_SPEED_MPS = 35.0;
  private static final double DEFAULT_CLIMB_BURST_METRES = 6.0;
  private static final double DEFAULT_MAX_CLIMB_SPEED_MPS = 12.0;
  private static final double DEFAULT_FALL_BURST_METRES = 15.0;
  private static final double DEFAULT_MAX_FALL_SPEED_MPS = 45.0;
  private static final double MAX_BURST_SECONDS = 2.0;

  public enum Status {
    ACCEPTED,
    REJECTED_NULL_INPUT,
    REJECTED_UNSUPPORTED_OPCODE,
    REJECTED_DECODE_ERROR,
    REJECTED_SERIAL_MISMATCH,
    REJECTED_NON_FINITE,
    REJECTED_OUT_OF_BOUNDS,
    REJECTED_TIMESTAMP_REGRESSION,
    REJECTED_SPEED_EXCEEDED
  }

  public record DecodedMove(
      int opcode,
      int serial,
      float x,
      float y,
      float z,
      int clientTimestamp,
      boolean hasTimestamp,
      short dirX,
      short dirY,
      short moveX,
      short moveY,
      VillagePositionStream.ActionSync actionSync) {

    public static DecodedMove ofPosition(int serial, float x, float y, float z, int timeStamp) {
      return new DecodedMove(
          VillagePositionStream.OP_POSITION_SYNC,
          serial, x, y, z, timeStamp, true,
          (short) 0, (short) 0, (short) 0, (short) 0, null);
    }

    public static DecodedMove ofDirection(
        int serial, float x, float y, float z,
        short dirX, short dirY, short moveX, short moveY) {
      return new DecodedMove(
          VillagePositionStream.OP_DIRECTION_SYNC,
          serial, x, y, z, 0, false,
          dirX, dirY, moveX, moveY, null);
    }

    public static DecodedMove ofAction(VillagePositionStream.ActionSync action) {
      Objects.requireNonNull(action, "action");
      return new DecodedMove(
          VillagePositionStream.OP_ACTION_SYNC,
          action.serial(), action.x(), action.y(), action.z(), action.clientTime(), true,
          action.dirX(), action.dirY(), action.moveX(), action.moveY(), action);
    }

    public float[] positionVector() {
      return new float[] {x, y, z};
    }

    public boolean hasFiniteCoordinates() {
      return Float.isFinite(x) && Float.isFinite(y) && Float.isFinite(z);
    }
  }

  public record MotionLimits(
      double unitsPerMetre,
      double maxWorldCoord,
      double burstMetres,
      double maxSpeedMps,
      double climbBurstMetres,
      double maxClimbSpeedMps,
      double fallBurstMetres,
      double maxFallSpeedMps) {

    public static MotionLimits defaults() {
      return new MotionLimits(
          DEFAULT_UNITS_PER_METRE,
          DEFAULT_MAX_COORD_METRES * DEFAULT_UNITS_PER_METRE,
          DEFAULT_BURST_METRES,
          DEFAULT_MAX_SPEED_MPS,
          DEFAULT_CLIMB_BURST_METRES,
          DEFAULT_MAX_CLIMB_SPEED_MPS,
          DEFAULT_FALL_BURST_METRES,
          DEFAULT_MAX_FALL_SPEED_MPS);
    }

    public static MotionLimits fromSystemProperties() {
      double upm = positiveProperty("jfzr.p14.aoi.unitsPerMetre", DEFAULT_UNITS_PER_METRE);
      double maxCoordMetres = Math.min(
          positiveProperty("jfzr.p14.aoi.maxCoordMetres", DEFAULT_MAX_COORD_METRES),
          MAX_SAFE_COORD_METRES);
      return new MotionLimits(
          upm,
          maxCoordMetres * upm,
          positiveProperty("jfzr.p14.aoi.burstMetres", DEFAULT_BURST_METRES),
          positiveProperty("jfzr.p14.aoi.maxSpeedMps", DEFAULT_MAX_SPEED_MPS),
          positiveProperty("jfzr.p14.aoi.climbBurstMetres", DEFAULT_CLIMB_BURST_METRES),
          positiveProperty("jfzr.p14.aoi.maxClimbSpeedMps", DEFAULT_MAX_CLIMB_SPEED_MPS),
          positiveProperty("jfzr.p14.aoi.fallBurstMetres", DEFAULT_FALL_BURST_METRES),
          positiveProperty("jfzr.p14.aoi.maxFallSpeedMps", DEFAULT_MAX_FALL_SPEED_MPS));
    }

    double clampElapsedSeconds(double elapsedSeconds) {
      return Math.min(Math.max(0.0, elapsedSeconds), MAX_BURST_SECONDS);
    }
  }

  public record CommitResult(
      Status status,
      DecodedMove move,
      float[] preservedAnchor,
      String reason) {

    public boolean accepted() {
      return status == Status.ACCEPTED;
    }

    public float[] preservedAnchorCopy() {
      return preservedAnchor == null ? null : preservedAnchor.clone();
    }
  }

  private final MotionLimits limits;
  private float[] lastAcceptedAnchor;
  private long lastAcceptedNanos;
  private boolean hasAnchor;
  private int lastPositionTimestamp;
  private boolean hasPositionTimestamp;
  private int lastActionClientTime;
  private boolean hasActionClientTime;
  private double horizBudget;
  private double climbBudget;
  private double fallBudget;

  public L095_MoveDecodeAndCommitGuard() {
    this(MotionLimits.fromSystemProperties());
  }

  public L095_MoveDecodeAndCommitGuard(MotionLimits limits) {
    this.limits = Objects.requireNonNull(limits, "limits");
    this.horizBudget = limits.burstMetres();
    this.climbBudget = limits.climbBurstMetres();
    this.fallBudget = limits.fallBurstMetres();
  }

  public MotionLimits limits() {
    return limits;
  }

  public synchronized void seedAnchor(float[] pos, long nowNanos) {
    if (!isFinitePoint(pos) || !isWithinWorldBounds(pos, limits.maxWorldCoord())) {
      return;
    }
    this.lastAcceptedAnchor = new float[] {pos[0], pos[1], pos[2]};
    this.lastAcceptedNanos = nowNanos;
    this.hasAnchor = true;
    this.horizBudget = limits.burstMetres();
    this.climbBudget = limits.climbBurstMetres();
    this.fallBudget = limits.fallBurstMetres();
    this.hasPositionTimestamp = false;
    this.hasActionClientTime = false;
  }

  public synchronized float[] lastAcceptedAnchor() {
    return lastAcceptedAnchor == null ? null : lastAcceptedAnchor.clone();
  }

  public static DecodedMove decodeOnce(Packet packet) {
    if (packet == null) {
      throw new IllegalArgumentException("Missing movement packet");
    }
    int opcode = packet.opcode();
    byte[] body = packet.body() == null ? new byte[0] : packet.body();
    if (opcode == VillagePositionStream.OP_POSITION_SYNC) {
      var p = VillagePositionStream.decodePositionSync(body);
      return DecodedMove.ofPosition(p.serial(), p.x(), p.y(), p.z(), p.timeStamp());
    }
    if (opcode == VillagePositionStream.OP_DIRECTION_SYNC) {
      var d = VillagePositionStream.decodeDirectionSync(body);
      return DecodedMove.ofDirection(
          d.serial(), d.x(), d.y(), d.z(), d.dirX(), d.dirY(), d.moveX(), d.moveY());
    }
    if (opcode == VillagePositionStream.OP_ACTION_SYNC) {
      var a = VillagePositionStream.decodeActionSync(body);
      return DecodedMove.ofAction(a);
    }
    throw new IllegalArgumentException("Unsupported movement opcode: " + opcode);
  }

  public CommitResult validateAndCommit(
      Packet packet,
      int expectedSerial,
      long nowNanos,
      Consumer<DecodedMove> onCommitAnchor,
      Consumer<DecodedMove> onNotifyAoi) {
    return validateAndCommit(
        packet, expectedSerial, nowNanos,
        L095_MoveDecodeAndCommitGuard::decodeOnce,
        onCommitAnchor, onNotifyAoi);
  }

  public synchronized CommitResult validateAndCommit(
      Packet packet,
      int expectedSerial,
      long nowNanos,
      Function<Packet, DecodedMove> singlePassDecoder,
      Consumer<DecodedMove> onCommitAnchor,
      Consumer<DecodedMove> onNotifyAoi) {
    if (packet == null || singlePassDecoder == null) {
      return rejected(Status.REJECTED_NULL_INPUT, null, "null packet or decoder");
    }
    if (!VillagePositionStream.isMovementUplink(packet.opcode())) {
      return rejected(Status.REJECTED_UNSUPPORTED_OPCODE, null, "unsupported movement opcode");
    }
    DecodedMove decoded;
    try {
      decoded = singlePassDecoder.apply(packet);
    } catch (IllegalArgumentException badWire) {
      return rejected(Status.REJECTED_DECODE_ERROR, null, badWire.getMessage());
    }
    return validateAndCommitDecoded(decoded, expectedSerial, nowNanos, onCommitAnchor, onNotifyAoi);
  }

  public synchronized CommitResult validateAndCommitDecoded(
      DecodedMove decoded,
      int expectedSerial,
      long nowNanos,
      Consumer<DecodedMove> onCommitAnchor,
      Consumer<DecodedMove> onNotifyAoi) {
    if (decoded == null) {
      return rejected(Status.REJECTED_DECODE_ERROR, null, "decoder returned null");
    }
    if (expectedSerial > 0 && decoded.serial() != expectedSerial) {
      return rejected(Status.REJECTED_SERIAL_MISMATCH, decoded, "actor serial mismatch");
    }
    if (!decoded.hasFiniteCoordinates()) {
      return rejected(Status.REJECTED_NON_FINITE, decoded, "non-finite coordinates");
    }
    float[] candidate = decoded.positionVector();
    if (!isWithinWorldBounds(candidate, limits.maxWorldCoord())) {
      return rejected(Status.REJECTED_OUT_OF_BOUNDS, decoded, "coordinates exceed world bounds");
    }
    if (!acceptTimestamp(decoded)) {
      return rejected(Status.REJECTED_TIMESTAMP_REGRESSION, decoded, "client timestamp regressed");
    }
    if (!checkAndConsumeMotionBudget(candidate, nowNanos)) {
      return rejected(Status.REJECTED_SPEED_EXCEEDED, decoded, "speed or teleport threshold exceeded");
    }
    commitAnchorAndNotify(decoded, candidate, nowNanos, onCommitAnchor, onNotifyAoi);
    return new CommitResult(Status.ACCEPTED, decoded, lastAcceptedAnchor(), "ok");
  }

  private boolean acceptTimestamp(DecodedMove decoded) {
    if (!decoded.hasTimestamp()) {
      return true;
    }
    if (decoded.opcode() == VillagePositionStream.OP_POSITION_SYNC && hasPositionTimestamp) {
      return (decoded.clientTimestamp() - lastPositionTimestamp) >= 0;
    }
    if (decoded.opcode() == VillagePositionStream.OP_ACTION_SYNC && hasActionClientTime) {
      return (decoded.clientTimestamp() - lastActionClientTime) >= 0;
    }
    return true;
  }

  private boolean checkAndConsumeMotionBudget(float[] candidate, long nowNanos) {
    if (!hasAnchor || lastAcceptedAnchor == null) {
      return true;
    }
    double elapsed = limits.clampElapsedSeconds((nowNanos - lastAcceptedNanos) / 1e9);
    double availHoriz = horizBudget + limits.maxSpeedMps() * elapsed;
    double availClimb = climbBudget + limits.maxClimbSpeedMps() * elapsed;
    double availFall = fallBudget + limits.maxFallSpeedMps() * elapsed;
    double horiz = Math.hypot(
        candidate[0] - lastAcceptedAnchor[0],
        candidate[2] - lastAcceptedAnchor[2]) / limits.unitsPerMetre();
    double dy = (candidate[1] - lastAcceptedAnchor[1]) / limits.unitsPerMetre();
    double climb = Math.max(0.0, dy);
    double fall = Math.max(0.0, -dy);
    if (horiz > availHoriz || climb > availClimb || fall > availFall) {
      return false;
    }
    horizBudget = Math.min(limits.burstMetres(), availHoriz - horiz);
    climbBudget = Math.min(limits.climbBurstMetres(), availClimb - climb);
    fallBudget = Math.min(limits.fallBurstMetres(), availFall - fall);
    return true;
  }

  private void commitAnchorAndNotify(
      DecodedMove decoded,
      float[] candidate,
      long nowNanos,
      Consumer<DecodedMove> onCommitAnchor,
      Consumer<DecodedMove> onNotifyAoi) {
    lastAcceptedAnchor = new float[] {candidate[0], candidate[1], candidate[2]};
    lastAcceptedNanos = nowNanos;
    hasAnchor = true;
    if (decoded.hasTimestamp()) {
      if (decoded.opcode() == VillagePositionStream.OP_POSITION_SYNC) {
        lastPositionTimestamp = decoded.clientTimestamp();
        hasPositionTimestamp = true;
      } else if (decoded.opcode() == VillagePositionStream.OP_ACTION_SYNC) {
        lastActionClientTime = decoded.clientTimestamp();
        hasActionClientTime = true;
      }
    }
    if (onCommitAnchor != null) {
      onCommitAnchor.accept(decoded);
    }
    if (onNotifyAoi != null) {
      onNotifyAoi.accept(decoded);
    }
  }

  private CommitResult rejected(Status status, DecodedMove move, String reason) {
    return new CommitResult(status, move, lastAcceptedAnchor(), reason);
  }

  private static boolean isFinitePoint(float[] pos) {
    return pos != null
        && pos.length == 3
        && Float.isFinite(pos[0])
        && Float.isFinite(pos[1])
        && Float.isFinite(pos[2]);
  }

  private static boolean isWithinWorldBounds(float[] pos, double maxWorldCoord) {
    return Math.abs(pos[0]) <= maxWorldCoord
        && Math.abs(pos[1]) <= maxWorldCoord
        && Math.abs(pos[2]) <= maxWorldCoord;
  }

  private static double positiveProperty(String key, double fallback) {
    String raw = System.getProperty(key);
    if (raw == null || raw.isBlank()) {
      return fallback;
    }
    try {
      double parsed = Double.parseDouble(raw.trim());
      return (Double.isFinite(parsed) && parsed > 0.0) ? parsed : fallback;
    } catch (NumberFormatException ignored) {
      return fallback;
    }
  }
}
