// 【模块职责】保存账号级多局副本取证汇总与 Fisher 合并 p-value 可审计证据行。
// 【上游入口与下游输出】由 L118StageClearOutlierDetector 聚合单局判定生成，供反作弊审计报表只读输出。
// 【线程模型与不变量】不可变值对象；triggeredReasons 为不可变集合，不触发任何封禁或排行榜写操作。
// 【安全修改指南（供人类与轻量 AI 阅读）】变更证据列格式后需同步验证 L118StageClearOutlierDetectorTest_PR1487 输出断言。

package org.jfzr.forensics;

import java.util.Collections;
import java.util.EnumSet;
import java.util.Objects;
import java.util.Set;

public record L118AccountAuditRow(
    long accountId,
    int totalRuns,
    int flaggedRuns,
    int p01LowCastRuns,
    double fisherChiSquare,
    int fisherDegreesOfFreedom,
    double fisherCombinedPValue,
    Set<L118OutlierVerdict.FlagReason> triggeredReasons,
    boolean accountFlagged,
    String primarySuspectCategory,
    String evidenceSummary) {

  public L118AccountAuditRow {
    if (accountId <= 0L) {
      throw new IllegalArgumentException("accountId must be positive: " + accountId);
    }
    if (totalRuns < 1 || flaggedRuns < 0 || p01LowCastRuns < 0 || fisherDegreesOfFreedom < 0) {
      throw new IllegalArgumentException("Invalid run counts or degrees of freedom");
    }
    Objects.requireNonNull(triggeredReasons, "triggeredReasons");
    Objects.requireNonNull(primarySuspectCategory, "primarySuspectCategory");
    Objects.requireNonNull(evidenceSummary, "evidenceSummary");
    if (triggeredReasons.isEmpty()) {
      triggeredReasons = Set.of();
    } else {
      triggeredReasons = Collections.unmodifiableSet(EnumSet.copyOf(triggeredReasons));
    }
  }
}
