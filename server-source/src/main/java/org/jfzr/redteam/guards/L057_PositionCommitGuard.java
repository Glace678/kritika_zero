// 【模块职责】原子化衔接村庄移动上行校验与战斗位置同步提交，阻断默认模式下的回滚坐标覆写。
// 【上游入口与下游输出】供 GameHandler.checkAndDispatchAoiMovement 接入；调用 VillagePositionStream.onMovementUplink 并按接受结果有条件写入 P12CombatReports。
// 【线程模型与不变量】无共享可变状态，仅依赖单会话事件循环顺序执行；非法或被回滚坐标绝不写入 session.scenePosition 或战斗位置状态。
// 【安全修改指南（供人类与轻量 AI 阅读）】调整坐标安全边界或提交判据后，须复跑 MovementTeleportFuzzTest 与 server-source/build.py。

package org.jfzr.redteam.guards;

import org.jfzr.feature.P12CombatReports;
import org.jfzr.net.aoi.VillagePositionStream;
import org.jfzr.protocol.Packet;
import org.jfzr.session.Session;

/**
 * L057 原子位置提交守卫胶囊。
 *
 * <p>在 {@code jfzr.p9.enforceReports=false} 的默认生产模式下，{@code GameHandler} 调用
 * {@link VillagePositionStream#onMovementUplink} 后若忽略其拒收/回滚结果并继续调用
 * {@link P12CombatReports#recordVerifiedPositionSync}，会将非法坐标重新写回
 * {@link Session#scenePosition()}。本守卫将坐标边界校验、AOI 上行检验与战斗位置提交收敛为单次原子门控。
 */
public final class L057_PositionCommitGuard {
  public static final float SAFE_MAX_ABS_XZ = 100_000f;
  public static final float SAFE_MIN_Y = -10_000f;
  public static final float SAFE_MAX_Y = 10_000f;

  public enum CommitResult {
    COMMITTED,
    REJECTED_AND_PRESERVED
  }

  private L057_PositionCommitGuard() {}

  /**
   * 校验解码坐标并在 {@link VillagePositionStream#onMovementUplink} 确实接受且未回滚时提交已验证位置同步。
   *
   * @param session 当前玩家会话
   * @param packet 原始移动上行包（如 {@code 0xA8B2}）
   * @param stream 村庄/场景位置流校验器
   * @param decodedPos 解码后的 3 维目标坐标 {@code [x, y, z]}
   * @param clientTs 客户端 32 位时间戳
   * @return 接受并提交返回 {@link CommitResult#COMMITTED}，否则保持合法回滚坐标并返回 {@link CommitResult#REJECTED_AND_PRESERVED}
   */
  public static CommitResult commitIfAccepted(
      Session session,
      Packet packet,
      VillagePositionStream stream,
      float[] decodedPos,
      int clientTs) {
    if (session == null || packet == null || stream == null || !isWithinSafeBounds(decodedPos)) {
      return CommitResult.REJECTED_AND_PRESERVED;
    }

    float[] before = copyPoint(session.scenePosition());
    int delivered = stream.onMovementUplink(session, packet);
    float[] after = session.scenePosition();

    if (!isAcceptedByStream(before, after, decodedPos, delivered)) {
      preserveRollbackPosition(session, before, after);
      return CommitResult.REJECTED_AND_PRESERVED;
    }

    if (packet.opcode() == VillagePositionStream.OP_POSITION_SYNC) {
      P12CombatReports.recordVerifiedPositionSync(
          session, copyPoint(decodedPos), Integer.toUnsignedLong(clientTs));
    }
    return CommitResult.COMMITTED;
  }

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

  private static boolean isAcceptedByStream(
      float[] before, float[] after, float[] decodedPos, int delivered) {
    if (!samePoint(after, decodedPos)) {
      return false;
    }
    return !samePoint(before, decodedPos) || delivered > 0;
  }

  private static void preserveRollbackPosition(Session session, float[] before, float[] after) {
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
