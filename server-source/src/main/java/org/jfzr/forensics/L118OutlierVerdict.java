// 【模块职责】表达单局副本通关样本的只读取证判定结果与触发原因集合。
// 【上游入口与下游输出】由 L118StageClearOutlierDetector 生成，输入账号级 Fisher 聚合与人工复核报表。
// 【线程模型与不变量】不可变值对象；reasons 经防御性拷贝冻结，flagged 与 reasons 非空保持一致。
// 【安全修改指南（供人类与轻量 AI 阅读）】新增 FlagReason 枚举后需同步更新账号归类与单测断言。

package org.jfzr.forensics;

import java.util.Collections;
import java.util.EnumSet;
import java.util.Objects;
import java.util.Set;

public record L118OutlierVerdict(
    String runId,
    long accountId,
    L118StageClearSample_PR1487.BucketKey bucketKey,
    long clearTimeMs,
    long minPhysicalTraversalMs,
    double modifiedZLogClearTime,
    double modifiedZEffectiveDps,
    double modifiedZSkillCasts,
    double clearTimePValue,
    double damageToHpRatio,
    double hitToCritCeilingRatio,
    boolean inP01LowCastZone,
    boolean flagged,
    Set<FlagReason> reasons) {

  public enum FlagReason {
    PHYSICAL_TRAVERSAL_BREACH,
    DAMAGE_CONSERVATION_BREACH,
    THEORETICAL_CRIT_CEILING_BREACH,
    ROBUST_DPS_OUTLIER,
    ROBUST_CLEAR_TIME_P01_LOW_CASTS
  }

  public L118OutlierVerdict {
    Objects.requireNonNull(runId, "runId");
    Objects.requireNonNull(bucketKey, "bucketKey");
    Objects.requireNonNull(reasons, "reasons");
    if (reasons.isEmpty()) {
      reasons = Set.of();
    } else {
      reasons = Collections.unmodifiableSet(EnumSet.copyOf(reasons));
    }
  }
}
