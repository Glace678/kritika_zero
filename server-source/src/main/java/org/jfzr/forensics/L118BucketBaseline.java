// 【模块职责】保存单个副本/难度/职业/战力十分位分桶的稳健统计学基线（中位数、MAD 与对数正态 P0.1 下界）。
// 【上游入口与下游输出】由 L118StageClearOutlierDetector 聚合构造，供单局异常评分与审计报表只读查询。
// 【线程模型与不变量】不可变值对象；所有尺度 MAD 均施加正地板以杜绝零方差除零异常。
// 【安全修改指南（供人类与轻量 AI 阅读）】调整分位系数或尺度地板后需运行 L118StageClearOutlierDetectorTest_PR1487 验证误报率。

package org.jfzr.forensics;

import java.util.Objects;

public record L118BucketBaseline(
    L118StageClearSample_PR1487.BucketKey bucketKey,
    int sampleCount,
    double medianLogClearTime,
    double madLogClearTime,
    double logNormalP01ClearTimeMs,
    double medianEffectiveDps,
    double madEffectiveDps,
    double medianSkillCastCount,
    double madSkillCastCount,
    double medianDamagePerCast,
    double madDamagePerCast) {

  public L118BucketBaseline {
    Objects.requireNonNull(bucketKey, "bucketKey");
    if (sampleCount < 1) {
      throw new IllegalArgumentException("sampleCount must be >= 1: " + sampleCount);
    }
    requireFinite(medianLogClearTime, "medianLogClearTime");
    requirePositiveFinite(madLogClearTime, "madLogClearTime");
    requirePositiveFinite(logNormalP01ClearTimeMs, "logNormalP01ClearTimeMs");
    requireFinite(medianEffectiveDps, "medianEffectiveDps");
    requirePositiveFinite(madEffectiveDps, "madEffectiveDps");
    requireFinite(medianSkillCastCount, "medianSkillCastCount");
    requirePositiveFinite(madSkillCastCount, "madSkillCastCount");
    requireFinite(medianDamagePerCast, "medianDamagePerCast");
    requirePositiveFinite(madDamagePerCast, "madDamagePerCast");
  }

  public double modifiedZLogClearTime(long clearTimeMs) {
    if (clearTimeMs <= 0L) {
      throw new IllegalArgumentException("clearTimeMs must be positive: " + clearTimeMs);
    }
    return (Math.log(clearTimeMs) - medianLogClearTime) / madLogClearTime;
  }

  public double modifiedZEffectiveDps(double effectiveDps) {
    return (effectiveDps - medianEffectiveDps) / madEffectiveDps;
  }

  public double modifiedZSkillCasts(int skillCastCount) {
    return (skillCastCount - medianSkillCastCount) / madSkillCastCount;
  }

  public double modifiedZDamagePerCast(double damagePerCast) {
    return (damagePerCast - medianDamagePerCast) / madDamagePerCast;
  }

  public boolean isInP01SpeedZone(long clearTimeMs) {
    return clearTimeMs <= logNormalP01ClearTimeMs;
  }

  public double clearTimeLeftTailPValue(long clearTimeMs) {
    double z = modifiedZLogClearTime(clearTimeMs);
    return L118ForensicsMath.standardNormalCdf(z);
  }

  private static void requireFinite(double value, String field) {
    if (!Double.isFinite(value)) {
      throw new IllegalArgumentException(field + " must be finite: " + value);
    }
  }

  private static void requirePositiveFinite(double value, String field) {
    if (!Double.isFinite(value) || value <= 0.0) {
      throw new IllegalArgumentException(field + " must be finite and > 0: " + value);
    }
  }
}
