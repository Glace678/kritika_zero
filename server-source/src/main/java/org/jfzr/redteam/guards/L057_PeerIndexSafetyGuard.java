// 【模块职责】为同场移动网格索引提供零空指针、坐标边界与锚点容差解析及安全回退守卫。
// 【上游入口与下游输出】供 VillagePositionStream.indexMovementPeer 接入；读取候选坐标与最后合法锚点，输出可入网三维坐标或 null。
// 【线程模型与不变量】无共享可变状态且返回防御性拷贝；单次读取 session.scenePosition() 避免跨 EventLoop 瞬态竞态，绝不抛 NPE。
// 【安全修改指南（供人类与轻量 AI 阅读）】调整世界坐标极值或容差判据后，须复跑 L057_PeerIndexNullRegressionTest 与 server-source/build.py。

package org.jfzr.redteam.guards;

import org.jfzr.session.Session;

/**
 * L057 同场网格索引空值与容差守卫胶囊。
 *
 * <p>针对 {@code VillagePositionStream.indexMovementPeer} 未校验 {@code pos == null || pos.length < 3}、
 * 非有限值、世界极值（{@code ±100_000}）及锚点偏移容差即解引用 {@code pos[0]/pos[2]} 的缺陷，
 * 提供零空指针、带合法锚点回退的坐标解析入口。
 */
public final class L057_PeerIndexSafetyGuard {
  public static final float MAX_WORLD_COORD = 100_000.0f;
  public static final float DEFAULT_MAX_ANCHOR_DELTA = 150.0f;

  public enum IndexAction {
    INDEX,
    SKIP_TRANSIENT,
    REMOVE_FROM_GRID
  }

  private L057_PeerIndexSafetyGuard() {}

  /**
   * 解析可安全写入 {@code movementGrid} 的三维坐标。
   *
   * <p>当 {@code candidatePos} 为 {@code null}、长度不足 3、含 {@code NaN/±Infinity}、
   * 任一分量超出 {@code ±100_000}，或相对合法 {@code lastAcceptedPos} 的三维偏移超过
   * {@code maxAnchorDelta} 时，自动回退至合法 {@code lastAcceptedPos}；若无合法锚点则返回
   * {@code null} 指示调用方安全跳过（未入网瞬态）或从 {@code movementGrid} 安全移除，绝不抛 NPE。
   *
   * @param candidatePos 候选坐标（如 {@code session.scenePosition()} 快照）
   * @param lastAcceptedPos 最后已接受的权威锚点坐标，可为 {@code null}
   * @param maxAnchorDelta 允许相对锚点的最大三维欧氏偏移（世界单位）
   * @return 可安全入网的 3 元素防御性拷贝，或 {@code null}
   */
  public static float[] resolveIndexablePosition(
      float[] candidatePos, float[] lastAcceptedPos, float maxAnchorDelta) {
    boolean anchorValid = isValidPosition(lastAcceptedPos);
    if (!isValidPosition(candidatePos)) {
      return anchorValid ? copyPoint(lastAcceptedPos) : null;
    }
    if (anchorValid && !isWithinAnchorTolerance(candidatePos, lastAcceptedPos, maxAnchorDelta)) {
      return copyPoint(lastAcceptedPos);
    }
    return copyPoint(candidatePos);
  }

  /**
   * 单次快照读取 {@link Session#scenePosition()} 并执行空值、边界与锚点容差解析。
   *
   * <p>避免跨 EventLoop 线程刚设置 {@code identityFrameSent(true)} 而 {@code scenePosition} 尚未初始化时发生
   * TOCTOU 空指针解引用。
   */
  public static float[] resolveIndexablePosition(
      Session session, float[] lastAcceptedPos, float maxAnchorDelta) {
    float[] snapshot = session == null ? null : session.scenePosition();
    return resolveIndexablePosition(snapshot, lastAcceptedPos, maxAnchorDelta);
  }

  /**
   * 校验坐标非空、长度至少为 3、全有限且各分量均落在 {@code [-100_000, +100_000]} 范围内。
   */
  public static boolean isValidPosition(float[] pos) {
    if (pos == null || pos.length < 3) {
      return false;
    }
    float x = pos[0];
    float y = pos[1];
    float z = pos[2];
    if (!Float.isFinite(x) || !Float.isFinite(y) || !Float.isFinite(z)) {
      return false;
    }
    return Math.abs(x) <= MAX_WORLD_COORD
        && Math.abs(y) <= MAX_WORLD_COORD
        && Math.abs(z) <= MAX_WORLD_COORD;
  }

  /**
   * 校验候选坐标相对合法锚点的三维欧氏距离是否不超过 {@code maxAnchorDelta}。
   * 若容差参数为负数或非有限值，按 fail-closed 返回 {@code false}。
   */
  public static boolean isWithinAnchorTolerance(
      float[] candidatePos, float[] lastAcceptedPos, float maxAnchorDelta) {
    if (!isValidPosition(candidatePos) || !isValidPosition(lastAcceptedPos)) {
      return false;
    }
    if (!Float.isFinite(maxAnchorDelta) || maxAnchorDelta < 0.0f) {
      return false;
    }
    double dx = (double) candidatePos[0] - lastAcceptedPos[0];
    double dy = (double) candidatePos[1] - lastAcceptedPos[1];
    double dz = (double) candidatePos[2] - lastAcceptedPos[2];
    double distance = Math.sqrt(dx * dx + dy * dy + dz * dz);
    return Double.isFinite(distance) && distance <= maxAnchorDelta;
  }

  /**
   * 根据当前是否已在 {@code movementGrid} 中及解析结果决定网格动作：
   * 未入网且解析为 {@code null} 时返回 {@link IndexAction#SKIP_TRANSIENT}，确保瞬态竞态安全跳过而不移除合法连接；
   * 已入网且解析为 {@code null} 时返回 {@link IndexAction#REMOVE_FROM_GRID}；
   * 解析出合法坐标时返回 {@link IndexAction#INDEX}。
   */
  public static IndexAction decideIndexAction(boolean currentlyIndexed, float[] resolvedPos) {
    if (resolvedPos != null) {
      return IndexAction.INDEX;
    }
    return currentlyIndexed ? IndexAction.REMOVE_FROM_GRID : IndexAction.SKIP_TRANSIENT;
  }

  private static float[] copyPoint(float[] pos) {
    return new float[] {pos[0], pos[1], pos[2]};
  }
}
