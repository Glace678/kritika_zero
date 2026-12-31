// 【模块职责】承载单帧离线运动学取证轨迹样本八元组，并执行不可变边界校验。
// 【上游入口与下游输出】安全运营或测试回放构造样本列表，输入 L117KinematicOutlierAnalyzer。
// 【线程模型与不变量】不可变值类型；坐标与移速上限必须为有限数，时间戳、移速上限与 RTT 不可为负。
// 【安全修改指南（供人类与轻量 AI 阅读）】变更字段或校验规则须同步更新 L117KinematicOutlierAnalyzerTest_PR1502。

package org.jfzr.forensics;

import org.jfzr.physics.Vec;
import org.jfzr.physics.navigation.Point2;

/**
 * 离线运动学取证单帧轨迹样本（只读不可变）。
 *
 * @param tsServerMs 服务端单调接收时间戳（毫秒，>= 0）
 * @param tsClientMs 客户端上报时间戳（毫秒，>= 0）
 * @param x 水平 X 坐标（地图单位，有限数）
 * @param y 垂直高度 Y 坐标（地图单位，有限数）
 * @param z 水平 Z 坐标（地图单位，有限数）
 * @param moveSpeedCap 当前帧角色权威移速上限（单位/秒，有限数且 >= 0）
 * @param dashSkillId 当前帧激活的合法位移技能编号（0 表示无位移技能）
 * @param pingRttMs 当前帧往返时延观测值（毫秒，>= 0）
 */
public record L117TrajectorySample_PR1502(
    long tsServerMs,
    long tsClientMs,
    double x,
    double y,
    double z,
    double moveSpeedCap,
    int dashSkillId,
    int pingRttMs) {

  public L117TrajectorySample_PR1502 {
    if (tsServerMs < 0L || tsClientMs < 0L) {
      throw new IllegalArgumentException("时间戳不可为负: server=" + tsServerMs + ", client=" + tsClientMs);
    }
    if (!Double.isFinite(x) || !Double.isFinite(y) || !Double.isFinite(z)) {
      throw new IllegalArgumentException("空间坐标必须为有限数");
    }
    if (!Double.isFinite(moveSpeedCap) || moveSpeedCap < 0.0) {
      throw new IllegalArgumentException("移速上限必须为非负有限数: " + moveSpeedCap);
    }
    if (pingRttMs < 0) {
      throw new IllegalArgumentException("RTT 不可为负: " + pingRttMs);
    }
  }

  public Vec position3d() {
    return new Vec(x, y, z);
  }

  public Point2 planarPoint() {
    return new Point2(x, z);
  }

  public double planarDistanceTo(L117TrajectorySample_PR1502 other) {
    return Math.hypot(other.x - x, other.z - z);
  }
}
