// 【模块职责】在默认非强制模式下原子仲裁移动上行接受结果与 P12 战斗位置同步提交，阻断瞬移或越界坐标覆写合法锚点。
// 【上游入口与下游输出】供 GameHandler.checkAndDispatchAoiMovement 默认分支单行接入；校验 VillagePositionStream 接受状态并有条件触发 P12CombatReports 同步回调。
// 【线程模型与不变量】使用无锁 AtomicLong 统计阻断与提交次数，无共享会话可变状态；任一拒收或超界坐标绝不执行 p12Sync，且绝不污染 session.scenePosition 与 SpatialAoiGrid。
// 【安全修改指南（供人类与轻量 AI 阅读）】调整边界阈值或首包锚定判定后，须复跑 L057_DefaultModeP12OverwriteTest、MovementTeleportFuzzTest 与 server-source/build.py。

package org.jfzr.redteam.guards;

import java.util.concurrent.atomic.AtomicLong;
import org.jfzr.feature.P12CombatReports;
import org.jfzr.net.aoi.VillagePositionStream;
import org.jfzr.protocol.Packet;
import org.jfzr.session.Session;

/**
 * L057 默认非强制模式位置提交守卫胶囊。
 *
 * <p>在默认 {@code jfzr.p9.enforceReports=false} 模式下，{@code GameHandler.checkAndDispatchAoiMovement}
 * 调用 {@link VillagePositionStream#onMovementUplink(Session, Packet)} 后若忽略拒收状态并无条件执行
 * {@link P12CombatReports#recordVerifiedPositionSync(Session, float[], long)}，会导致已被拉回的非法坐标
 * 在同一帧内重新覆写 {@link Session#scenePosition()} 与 {@code ActorReportState.lastPosition}。
 * 本守卫提供原子仲裁接口，确保仅当移动已被接受且坐标处于安全有限边界内时才允许执行 P12 同步。
 */
public final class L057_DefaultModeCommitGuard {
  public static final float SAFE_MAX_ABS_XZ = 100_000f;
  public static final float SAFE_MIN_Y = -10_000f;
  public static final float SAFE_MAX_Y = 10_000f;

  private static final AtomicLong BLOCKED_COUNT = new AtomicLong();
  private static final AtomicLong COMMITTED_COUNT = new AtomicLong();

  private L057_DefaultModeCommitGuard() {}

  /**
   * 原子仲裁是否允许执行 P12 位置同步回调。
   *
   * <p>仅当 {@code movementAccepted == true}、{@code session != null}、{@code p12Sync != null}
   * 且 {@code pos} 满足三维有限值及 {@code ±100_000}（Y 轴 {@code ±10_000}）安全边界时才执行
   * {@code p12Sync.run()}；否则维持现有锚点不变、递增阻断计数并返回 {@code false}。
   *
   * @param movementAccepted 上游 AOI 移动校验是否已接受本帧位移
   * @param session 当前玩家会话
   * @param pos 解码后的三维坐标 {@code [x, y, z]}
   * @param clientTs 客户端时间戳（无符号 32 位展开值）
   * @param p12Sync P12 战斗位置同步回调
   * @return 放行并完成同步返回 {@code true}，阻断并保留原锚点返回 {@code false}
   */
  public static boolean commitIfAccepted(
      boolean movementAccepted,
      Session session,
      float[] pos,
      long clientTs,
      Runnable p12Sync) {
    if (!movementAccepted || session == null || p12Sync == null || !isWithinSafeBounds(pos)) {
      BLOCKED_COUNT.incrementAndGet();
      return false;
    }
    p12Sync.run();
    COMMITTED_COUNT.incrementAndGet();
    return true;
  }

  /**
   * 一步完成 {@link VillagePositionStream#onMovementUplink(Session, Packet)} 调度与原子 P12 同步仲裁。
   *
   * <p>若坐标本身越界或非法，将在进入 {@code stream.onMovementUplink} 前直接拒收，避免先污染
   * {@code SpatialAoiGrid} 或 {@code ActorReportState.lastPosition}；随后基于调用前后会话坐标快照、
   * 扇出结果与合法首包锚定规则计算 {@code movementAccepted}，交由 {@link #commitIfAccepted} 裁决。
   */
  public static boolean dispatchAndCommit(
      Session session,
      Packet packet,
      VillagePositionStream stream,
      float[] pos,
      long clientTs,
      Runnable p12Sync) {
    if (session == null || packet == null || !isWithinSafeBounds(pos)) {
      return commitIfAccepted(false, session, pos, clientTs, p12Sync);
    }
    if (stream == null) {
      return commitIfAccepted(true, session, pos, clientTs, p12Sync);
    }
    float[] before = copyPoint(session.scenePosition());
    int delivered = stream.onMovementUplink(session, packet);
    float[] after = session.scenePosition();
    boolean accepted = isAcceptedByStream(session, packet, before, after, pos, delivered);
    if (!accepted) {
      preserveAnchorIfCorrupted(session, before, after);
    }
    return commitIfAccepted(accepted, session, pos, clientTs, p12Sync);
  }

  /** 校验三维坐标是否为有限浮点且位于安全世界边界内（XZ ±100_000，Y ±10_000）。 */
  public static boolean isWithinSafeBounds(float[] pos) {
    if (pos == null || pos.length != 3) {
      return false;
    }
    float x = pos[0];
    float y = pos[1];
    float z = pos[2];
    if (!Float.isFinite(x) || !Float.isFinite(y) || !Float.isFinite(z)) {
      return false;
    }
    return Math.abs(x) <= SAFE_MAX_ABS_XZ
        && Math.abs(z) <= SAFE_MAX_ABS_XZ
        && y >= SAFE_MIN_Y
        && y <= SAFE_MAX_Y;
  }

  public static long blockedCount() {
    return BLOCKED_COUNT.get();
  }

  public static long committedCount() {
    return COMMITTED_COUNT.get();
  }

  public static void resetCountersForTest() {
    BLOCKED_COUNT.set(0L);
    COMMITTED_COUNT.set(0L);
  }

  private static boolean isAcceptedByStream(
      Session session,
      Packet packet,
      float[] before,
      float[] after,
      float[] targetPos,
      int delivered) {
    if (!samePoint(after, targetPos)) {
      return false;
    }
    if (!samePoint(before, targetPos) || delivered > 0) {
      return true;
    }
    return isInitialAnchorSync(session, packet, targetPos);
  }

  private static boolean isInitialAnchorSync(Session session, Packet packet, float[] targetPos) {
    if (packet.opcode() != VillagePositionStream.OP_POSITION_SYNC) {
      return false;
    }
    P12CombatReports.ActorReportState state = P12CombatReports.stateOf(session);
    if (samePoint(state.lastPosition, targetPos)) {
      return false;
    }
    try {
      VillagePositionStream.PositionSync decoded =
          VillagePositionStream.decodePositionSync(packet.body());
      return session.playerSerial() <= 0 || decoded.serial() == session.playerSerial();
    } catch (IllegalArgumentException ignored) {
      return false;
    }
  }

  private static void preserveAnchorIfCorrupted(Session session, float[] before, float[] after) {
    if (!isWithinSafeBounds(after) && isWithinSafeBounds(before)) {
      session.scenePosition(copyPoint(before));
    }
  }

  private static boolean samePoint(float[] first, float[] second) {
    if (first == null || second == null || first.length != 3 || second.length != 3) {
      return false;
    }
    return first[0] == second[0] && first[1] == second[1] && first[2] == second[2];
  }

  private static float[] copyPoint(float[] pos) {
    if (pos == null || pos.length != 3) {
      return null;
    }
    return new float[] {pos[0], pos[1], pos[2]};
  }
}
