// 【模块职责】定义离线运动学取证使用的不可变八元组轨迹样本值对象，并执行严格边界校验。
// 【上游入口与下游输出】上游离线轨迹采集或回放构造本记录；下游 L117TrajectorySanitizer 与分析器只读消费。
// 【线程模型与不变量】不可变值对象天然线程安全；所有时间戳非负、坐标与 RTT 有限、moveSpeedCap 严格为正、pingRttMs 非负。
// 【安全修改指南（供人类与轻量 AI 阅读）】修改字段或校验边界后，执行 L117KinematicOutlierAnalyzerTest 验证契约。
package org.jfzr.forensics;

/**
 * Immutable 8-tuple trajectory sample for offline kinematic forensics.
 *
 * @param tsServerMs server monotonic timestamp in milliseconds (>= 0)
 * @param tsClientMs client reported timestamp in milliseconds (>= 0, may wrap at 32-bit boundary)
 * @param x world X coordinate (finite)
 * @param y world Y coordinate (finite)
 * @param z world Z coordinate (finite)
 * @param moveSpeedCap authoritative movement speed cap (finite, > 0)
 * @param dashSkillId active dash/movement skill identifier (0 when none)
 * @param pingRttMs measured round-trip latency in milliseconds (finite, >= 0)
 */
public record L117TrajectorySample(
    long tsServerMs,
    long tsClientMs,
    double x,
    double y,
    double z,
    double moveSpeedCap,
    int dashSkillId,
    double pingRttMs) {

  public L117TrajectorySample {
    if (tsServerMs < 0L) {
      throw new IllegalArgumentException("tsServerMs must be non-negative: " + tsServerMs);
    }
    if (tsClientMs < 0L) {
      throw new IllegalArgumentException("tsClientMs must be non-negative: " + tsClientMs);
    }
    requireFinite("x", x);
    requireFinite("y", y);
    requireFinite("z", z);
    if (!Double.isFinite(moveSpeedCap) || moveSpeedCap <= 0.0) {
      throw new IllegalArgumentException("moveSpeedCap must be finite and > 0: " + moveSpeedCap);
    }
    if (!Double.isFinite(pingRttMs) || pingRttMs < 0.0) {
      throw new IllegalArgumentException("pingRttMs must be finite and >= 0: " + pingRttMs);
    }
  }

  private static void requireFinite(String field, double value) {
    if (!Double.isFinite(value)) {
      throw new IllegalArgumentException(field + " must be finite: " + value);
    }
  }
}
