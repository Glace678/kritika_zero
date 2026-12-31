// 【模块职责】原子仲裁默认非强制模式下的移动上行接受结果与 P12 战斗位置同步，阻断拒收坐标回写。
// 【上游入口与下游输出】供 GameHandler.checkAndDispatchAoiMovement 接入；按 VillagePositionStream 接受判定与安全边界门控 P12CombatReports 写入。
// 【线程模型与不变量】仅使用无锁 AtomicLong 统计计数，无共享会话可变状态；拒收、空坐标或越界坐标绝不执行 p12Sync 且不污染锚点。
// 【安全修改指南（供人类与轻量 AI 阅读）】调整边界阈值或提交判据后，须复跑 L057_DefaultModeP12OverwriteTest 与 server-source/build.py。

package org.jfzr.redteam.guards;

import java.util.concurrent.atomic.AtomicLong;
import org.jfzr.feature.P12CombatReports;
import org.jfzr.net.aoi.VillagePositionStream;
import org.jfzr.protocol.Packet;
import org.jfzr.session.Session;

/**
 * L057 默认模式（{@code jfzr.p9.enforceReports=false}）位置提交守卫胶囊。
 *
 * <p>在默认非强制配置下，{@code GameHandler.checkAndDispatchAoiMovement} 调用
 * {@link VillagePositionStream#onMovementUplink} 后若丢弃拒收状态并无条件调用
 * {@link P12CombatReports#recordVerifiedPositionSync}，会把已被回滚的瞬移坐标重新写入
 * {@link Session#scenePosition()} 与战斗状态。本胶囊通过原子仲裁接口确保仅在移动被接受且
 * 坐标满足有限值及 {@code ±100_000} 边界时才执行 P12 同步。
 */
public final class L057_DefaultModeCommitGuard {
  public static final float MAX_ABS_COORD = 100_000f;

  private static final AtomicLong BLOCKED_COUNT = new AtomicLong();
  private static final AtomicLong COMMITTED_COUNT = new AtomicLong();

  private L057_DefaultModeCommitGuard() {}

  /**
   * 原子仲裁是否允许执行 P12 位置同步。
   *
   * @param movementAccepted {@code VillagePositionStream} 是否接受本次移动
   * @param session 当前玩家会话
   * @param pos 解码后的 3 维坐标 {@code [x, y, z]}
   * @param clientTs 客户端时间戳
   * @param p12Sync 实际执行 P12 同步的回调（例如 {@code P12CombatReports::recordVerifiedPositionSync}）
   * @return 允许并完成同步返回 {@code true}；被阻断返回 {@code false} 且维持锚点不变
   */
  public static boolean commitIfAccepted(
      boolean movementAccepted,
      Session session,
      float[] pos,
      long clientTs,
      Runnable p12Sync) {
    if (!movementAccepted
        || session == null
        || p12Sync == null
        || !isWithinSafeBounds(pos)) {
      BLOCKED_COUNT.incrementAndGet();
      return false;
    }
    p12Sync.run();
    COMMITTED_COUNT.incrementAndGet();
    return true;
  }

  /**
   * 单行接线辅助入口：执行 {@code onMovementUplink} 判定并将结果传入 {@link #commitIfAccepted}。
   *
   * @param session 当前玩家会话
   * @param packet 原始移动上行包
   * @param villagePositions 村庄位置流（可为 {@code null}）
   * @param pos 已解码坐标
   * @param clientTs 客户端时间戳
   * @param validDecode 是否完成合法报文解码
   * @return 本次若为 {@code OP_POSITION_SYNC} 且成功提交 P12 同步则返回 {@code true}
   */
  public static boolean dispatchAndCommit(
      Session session,
      Packet packet,
      VillagePositionStream villagePositions,
      float[] pos,
      long clientTs,
      boolean validDecode) {
    if (session == null || packet == null) {
      BLOCKED_COUNT.incrementAndGet();
      return false;
    }
    float[] before = copyPoint(session.scenePosition());
    boolean movementAccepted = true;
    if (villagePositions != null) {
      int delivered = villagePositions.onMovementUplink(session, packet);
      float[] after = session.scenePosition();
      movementAccepted = wasMovementAccepted(before, after, pos, delivered);
      if (!movementAccepted) {
        preserveValidAnchor(session, before, after);
      }
    }
    if (packet.opcode() != VillagePositionStream.OP_POSITION_SYNC || !validDecode) {
      return movementAccepted;
    }
    float[] safeCopy = copyPoint(pos);
    return commitIfAccepted(
        movementAccepted,
        session,
        safeCopy,
        clientTs,
        () -> P12CombatReports.recordVerifiedPositionSync(session, safeCopy, clientTs));
  }

  public static boolean isWithinSafeBounds(float[] pos) {
    if (pos == null || pos.length != 3) {
      return false;
    }
    return isValidCoord(pos[0]) && isValidCoord(pos[1]) && isValidCoord(pos[2]);
  }

  public static boolean wasMovementAccepted(
      float[] before, float[] after, float[] target, int delivered) {
    if (!isWithinSafeBounds(target) || !samePoint(after, target)) {
      return false;
    }
    return !samePoint(before, target) || delivered > 0;
  }

  public static long blockedCount() {
    return BLOCKED_COUNT.get();
  }

  public static long committedCount() {
    return COMMITTED_COUNT.get();
  }

  public static void resetCounters() {
    BLOCKED_COUNT.set(0L);
    COMMITTED_COUNT.set(0L);
  }

  private static boolean isValidCoord(float value) {
    return Float.isFinite(value) && Math.abs(value) <= MAX_ABS_COORD;
  }

  private static void preserveValidAnchor(Session session, float[] before, float[] after) {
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
