// 【模块职责】提供 PVP 擂台坐标有限性预检、移动流回滚联动校验与 AABB 包围盒守卫，阻断越界覆写与 NaN 异常泄漏。
// 【上游入口与下游输出】供 GameHandler、P12CombatStageService 与 P12CombatReports 在 OP_POSITION_SYNC 路径调用，输出无异常裁决与安全回滚坐标。
// 【线程模型与不变量】全静态无状态与不可变值对象，线程安全；任何坐标拒绝分支绝不向 Netty 事件循环抛出未受检异常。
// 【安全修改指南（供人类与轻量 AI 阅读）】仅在 OP_POSITION_SYNC 增量位移路径生效，不影响城镇传送点切换；修改后运行 L073_ArenaPositionGuardTest 与 PvpArenaBettingFuzzTest。

package org.jfzr.redteam.guards;

import java.util.Locale;
import java.util.Map;
import org.jfzr.feature.P12CombatReports;
import org.jfzr.session.Session;

/**
 * L073 擂台坐标包围盒与 NaN 拦截守卫胶囊。
 *
 * <p>在进入 {@code session.scenePosition} 与 {@code P12CombatReports.recordVerifiedPositionSync}
 * 前统一执行三道校验：有限性预检、移动流回滚状态联动校验（{@code uplinkResult > 0}）以及擂台 AABB 包围盒判定。
 */
public final class L073_ArenaPositionGuard {
  /** 默认 PVP 擂台安全包围盒（世界单位，10 units/m 下覆盖 200m×200m 擂台及浮空连招/击退高度）。 */
  public static final ArenaBounds DEFAULT_PVP_ARENA_BOUNDS =
      new ArenaBounds(-2000.0f, 2000.0f, -50.0f, 500.0f, -2000.0f, 2000.0f);

  /** 标准 1v1 紧凑擂台包围盒配置（例如 Arena01 / Colosseum）。 */
  public static final ArenaBounds COMPACT_DUEL_ARENA_BOUNDS =
      new ArenaBounds(-1200.0f, 1200.0f, -30.0f, 350.0f, -1200.0f, 1200.0f);

  private static final float[] ORIGIN_FALLBACK = new float[] {0.0f, 0.0f, 0.0f};

  private static final Map<String, ArenaBounds> STAGE_BOUNDS =
      Map.of(
          "arena01", DEFAULT_PVP_ARENA_BOUNDS,
          "arena02", DEFAULT_PVP_ARENA_BOUNDS,
          "pvparena", DEFAULT_PVP_ARENA_BOUNDS,
          "duel_compact", COMPACT_DUEL_ARENA_BOUNDS);

  private L073_ArenaPositionGuard() {}

  /** 位置同步守卫裁决。 */
  public enum Decision {
    ACCEPT,
    REJECT_ROLLBACK
  }

  /** 坐标拒绝原因分类，便于审计与遥测归因。 */
  public enum RejectReason {
    NONE,
    NULL_OR_INVALID_ARRAY,
    NON_FINITE_COORDINATE,
    UPLINK_REJECTED,
    OUT_OF_ARENA_BOUNDS
  }

  /** 不可变三维轴对齐包围盒（AABB），支持按地图/副本配置扩展。 */
  public record ArenaBounds(
      float minX, float maxX, float minY, float maxY, float minZ, float maxZ) {
    public ArenaBounds {
      if (!isFinitePosition(minX, minY, minZ) || !isFinitePosition(maxX, maxY, maxZ)) {
        throw new IllegalArgumentException("ArenaBounds requires finite coordinates");
      }
      if (minX > maxX || minY > maxY || minZ > maxZ) {
        throw new IllegalArgumentException("ArenaBounds min must not exceed max");
      }
    }

    /** 判定三维坐标是否为有限浮点且位于闭区间 AABB 包围盒内。 */
    public boolean contains(float x, float y, float z) {
      if (!isFinitePosition(x, y, z)) {
        return false;
      }
      return x >= minX && x <= maxX
          && y >= minY && y <= maxY
          && z >= minZ && z <= maxZ;
    }

    /** 返回包围盒中心点，用作无历史合法坐标时的安全兜底。 */
    public float[] center() {
      return new float[] {
        minX + (maxX - minX) * 0.5f,
        minY + (maxY - minY) * 0.5f,
        minZ + (maxZ - minZ) * 0.5f
      };
    }

    /** 将任意坐标安全钳位至包围盒内；非有限分量回退到对应轴中点，绝不抛出异常。 */
    public float[] clamp(float x, float y, float z) {
      float[] mid = center();
      return new float[] {
        clampAxis(x, minX, maxX, mid[0]),
        clampAxis(y, minY, maxY, mid[1]),
        clampAxis(z, minZ, maxZ, mid[2])
      };
    }

    private static float clampAxis(float value, float min, float max, float fallback) {
      if (!Float.isFinite(value)) {
        return fallback;
      }
      if (value < min) {
        return min;
      }
      if (value > max) {
        return max;
      }
      return value;
    }
  }

  /** 带拒绝原因与安全回滚坐标的守卫评估结果。 */
  public record SyncEvaluation(Decision decision, RejectReason reason, float[] safePosition) {
    public SyncEvaluation {
      safePosition = safePosition == null ? ORIGIN_FALLBACK.clone() : safePosition.clone();
    }

    public boolean accepted() {
      return decision == Decision.ACCEPT;
    }

    @Override
    public float[] safePosition() {
      return safePosition.clone();
    }
  }

  /**
   * 有限性预检：先于任何算术运算与对象构造拦截 {@code NaN}、{@code +Infinity} 与 {@code -Infinity}。
   */
  public static boolean isFinitePosition(float x, float y, float z) {
    return Float.isFinite(x) && Float.isFinite(y) && Float.isFinite(z);
  }

  /** 校验三维坐标数组非空、长度合法且三分量均为有限浮点。 */
  public static boolean isFinitePosition(float[] pos) {
    return pos != null
        && pos.length >= 3
        && isFinitePosition(pos[0], pos[1], pos[2]);
  }

  /** 判断地图标识是否为已注册 PVP 擂台场景，避免将普通城镇或大地图误套擂台包围盒。 */
  public static boolean isRegisteredArenaStage(String stageId) {
    if (stageId == null || stageId.isBlank()) {
      return false;
    }
    String key = stageId.trim().toLowerCase(Locale.ROOT);
    return STAGE_BOUNDS.containsKey(key);
  }

  /** 按地图/副本标识解析擂台包围盒配置，未注册或为空时回退 {@link #DEFAULT_PVP_ARENA_BOUNDS}。 */
  public static ArenaBounds boundsForStage(String stageId) {
    if (stageId == null || stageId.isBlank()) {
      return DEFAULT_PVP_ARENA_BOUNDS;
    }
    String key = stageId.trim().toLowerCase(Locale.ROOT);
    return STAGE_BOUNDS.getOrDefault(key, DEFAULT_PVP_ARENA_BOUNDS);
  }

  /**
   * 校验单帧擂台位置同步是否允许写入权威会话坐标。
   *
   * <p>当坐标包含非有限浮点、{@code uplinkResult <= 0}（如 {@code VillagePositionStream.onMovementUplink}
   * 返回 {@code 0} 判定回滚）或坐标超出擂台 AABB 包围盒时，返回 {@link Decision#REJECT_ROLLBACK}，
   * 绝不抛出异常。
   */
  public static Decision validateArenaPositionSync(
      int uplinkResult, float x, float y, float z, ArenaBounds bounds) {
    if (!isFinitePosition(x, y, z)) {
      return Decision.REJECT_ROLLBACK;
    }
    if (uplinkResult <= 0) {
      return Decision.REJECT_ROLLBACK;
    }
    ArenaBounds effectiveBounds = bounds != null ? bounds : DEFAULT_PVP_ARENA_BOUNDS;
    if (!effectiveBounds.contains(x, y, z)) {
      return Decision.REJECT_ROLLBACK;
    }
    return Decision.ACCEPT;
  }

  /**
   * 执行完整评估并计算安全回滚坐标：拒绝时保留上一次合法坐标（若缺失则回退至包围盒中心），0 异常抛出。
   */
  public static SyncEvaluation evaluatePositionSync(
      int uplinkResult,
      float x,
      float y,
      float z,
      float[] lastValidPosition,
      ArenaBounds bounds) {
    ArenaBounds effectiveBounds = bounds != null ? bounds : DEFAULT_PVP_ARENA_BOUNDS;
    float[] rollback = resolveRollbackPosition(lastValidPosition, effectiveBounds);
    if (!isFinitePosition(x, y, z)) {
      return new SyncEvaluation(
          Decision.REJECT_ROLLBACK, RejectReason.NON_FINITE_COORDINATE, rollback);
    }
    if (uplinkResult <= 0) {
      return new SyncEvaluation(
          Decision.REJECT_ROLLBACK, RejectReason.UPLINK_REJECTED, rollback);
    }
    if (!effectiveBounds.contains(x, y, z)) {
      return new SyncEvaluation(
          Decision.REJECT_ROLLBACK, RejectReason.OUT_OF_ARENA_BOUNDS, rollback);
    }
    return new SyncEvaluation(
        Decision.ACCEPT, RejectReason.NONE, new float[] {x, y, z});
  }

  /**
   * 次日单行接线入口：仅在守卫判定 {@link Decision#ACCEPT} 时调用
   * {@link P12CombatReports#recordVerifiedPositionSync(Session, float[], long)}；
   * 拒绝时保留 {@code session.scenePosition()} 原合法坐标并返回安全回滚坐标，绝不向 Netty 抛异常。
   */
  public static SyncEvaluation applyGuardedPositionSync(
      Session session, int uplinkResult, float[] candidatePos, long clientTs, ArenaBounds bounds) {
    ArenaBounds effectiveBounds = bounds != null ? bounds : DEFAULT_PVP_ARENA_BOUNDS;
    float[] lastValid = session == null ? null : session.scenePosition();
    float[] rollback = resolveRollbackPosition(lastValid, effectiveBounds);
    if (session == null || candidatePos == null || candidatePos.length < 3) {
      return new SyncEvaluation(
          Decision.REJECT_ROLLBACK, RejectReason.NULL_OR_INVALID_ARRAY, rollback);
    }
    SyncEvaluation evaluation =
        evaluatePositionSync(
            uplinkResult, candidatePos[0], candidatePos[1], candidatePos[2], lastValid, effectiveBounds);
    if (!evaluation.accepted()) {
      return evaluation;
    }
    P12CombatReports.recordVerifiedPositionSync(session, evaluation.safePosition(), clientTs);
    return evaluation;
  }

  private static float[] resolveRollbackPosition(float[] lastValid, ArenaBounds bounds) {
    if (isFinitePosition(lastValid)) {
      return new float[] {lastValid[0], lastValid[1], lastValid[2]};
    }
    return bounds.center();
  }
}
