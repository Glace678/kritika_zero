// 【模块职责】为同场网格索引入口提供零空指针、坐标合法性及锚点容差校验与安全回退解析。
// 【上游入口与下游输出】供 VillagePositionStream.indexMovementPeer 接线调用；输出可安全入网的三维坐标副本或 null（指示安全移除/跳过）。
// 【线程模型与不变量】纯函数无共享可变状态，防御性复制输出数组；绝不抛出 NullPointerException 或返回含非有限值/越界坐标。
// 【安全修改指南（供人类与轻量 AI 阅读）】调整世界坐标上限或默认锚点容差后，须复跑 L057_PeerIndexNullRegressionTest 与 server-source/build.py。

package org.jfzr.redteam.guards;

/**
 * L057 同场网格索引空值与容差守卫胶囊。
 *
 * <p>用于防护 {@code VillagePositionStream.indexMovementPeer} 在裸读 {@code session.scenePosition()}
 * 后直接解引用 {@code pos[0]} / {@code pos[2]} 导致的 {@link NullPointerException}、数组越界、
 * 非有限浮点及外部坐标污染问题。
 */
public final class L057_PeerIndexSafetyGuard {
  public static final float MAX_WORLD_COORD = 100_000f;
  public static final float DEFAULT_MAX_ANCHOR_DELTA = 150f;

  private L057_PeerIndexSafetyGuard() {}

  /**
   * 解析可安全写入 {@code movementGrid} 的三维坐标。
   *
   * <p>当 {@code candidatePos} 为 {@code null}、长度不足 3、含非有限值、超 {@code ±100_000}，
   * 或相对合法 {@code lastAcceptedPos} 偏离超过 {@code maxAnchorDelta} 时，自动回退至合法
   * {@code lastAcceptedPos} 的防御性副本；若无合法锚点可用，则返回 {@code null} 指示调用方
   * 从 {@code movementGrid} 安全移除或跳过，而不断开合法会话连接。
   *
   * @param candidatePos 会话当前候选坐标（可能为 null、短数组、含 NaN/Infinity 或越界）
   * @param lastAcceptedPos 最近一次服务端已接受的锚点坐标（可为 null）
   * @param maxAnchorDelta 相对 {@code lastAcceptedPos} 允许的最大三维位移容差（须有限且非负）
   * @return 长度为 3 的合法坐标防御性副本，或 {@code null} 指示安全移除/跳过
   */
  public static float[] resolveIndexablePosition(
      float[] candidatePos, float[] lastAcceptedPos, float maxAnchorDelta) {
    boolean candidateValid = isValidPoint(candidatePos);
    boolean anchorValid = isValidPoint(lastAcceptedPos);

    if (!candidateValid) {
      if (anchorValid) {
        return copyPoint(lastAcceptedPos);
      }
      return null;
    }

    if (anchorValid && !isWithinAnchorDelta(candidatePos, lastAcceptedPos, maxAnchorDelta)) {
      return copyPoint(lastAcceptedPos);
    }

    return copyPoint(candidatePos);
  }

  /**
   * 校验坐标是否为非空、长度不少于 3、全有限且三轴均在 {@code ±100_000} 范围内的合法点。
   */
  public static boolean isValidPoint(float[] pos) {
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
   * 校验合法候选点相对合法锚点的三维欧氏距离是否位于非负有限容差内。
   */
  public static boolean isWithinAnchorDelta(
      float[] candidatePos, float[] lastAcceptedPos, float maxAnchorDelta) {
    if (!isValidPoint(candidatePos) || !isValidPoint(lastAcceptedPos)) {
      return false;
    }
    if (!Float.isFinite(maxAnchorDelta) || maxAnchorDelta < 0f) {
      return false;
    }
    double dx = (double) candidatePos[0] - lastAcceptedPos[0];
    double dy = (double) candidatePos[1] - lastAcceptedPos[1];
    double dz = (double) candidatePos[2] - lastAcceptedPos[2];
    double distance = Math.sqrt(dx * dx + dy * dy + dz * dz);
    return Double.isFinite(distance) && distance <= maxAnchorDelta;
  }

  private static float[] copyPoint(float[] pos) {
    return new float[] {pos[0], pos[1], pos[2]};
  }
}
