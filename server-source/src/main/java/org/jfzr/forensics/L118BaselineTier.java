// 【模块职责】定义 L118 稀疏安全基线的置信度层级枚举与不可变分层基线值对象。
// 【上游入口与下游输出】由 L118HierarchicalBaselineBuilder 构造，供 L118SparseSafeOutlierDetector 与审计报表只读消费。
// 【线程模型与不变量】完全不可变值对象；非 INSUFFICIENT_BASELINE 层级强制 baseline 非空，includedDeciles 冻结有序。
// 【安全修改指南（供人类与轻量 AI 阅读）】变更层级枚举或校验规则后须运行 L118SparseSafeOutlierDetectorTest 验证。

package org.jfzr.forensics;

import java.util.Collections;
import java.util.Objects;
import java.util.Set;
import java.util.TreeSet;

public enum L118BaselineTier {
  EXACT_BUCKET,
  ADJACENT_DECILE_BUCKET,
  INSUFFICIENT_BASELINE;

  public record L118HierarchicalBaseline(
      L118StageClearSample_PR1487.BucketKey bucketKey,
      L118BaselineTier tier,
      Set<Integer> includedDeciles,
      int distinctAccountCount,
      int rawSampleCount,
      L118BucketBaseline baseline) {

    public L118HierarchicalBaseline {
      Objects.requireNonNull(bucketKey, "bucketKey");
      Objects.requireNonNull(tier, "tier");
      Objects.requireNonNull(includedDeciles, "includedDeciles");
      includedDeciles = freezeDeciles(includedDeciles);
      validateCounts(tier, distinctAccountCount, rawSampleCount);
      if (tier != INSUFFICIENT_BASELINE) {
        Objects.requireNonNull(baseline, "baseline must not be null when tier is " + tier);
      }
    }

    public boolean hasUsableBaseline() {
      return tier != INSUFFICIENT_BASELINE && baseline != null;
    }

    private static Set<Integer> freezeDeciles(Set<Integer> deciles) {
      TreeSet<Integer> sorted = new TreeSet<>();
      for (Integer decile : deciles) {
        Objects.requireNonNull(decile, "includedDeciles must not contain null");
        if (decile < L118StageClearSample_PR1487.MIN_DECILE
            || decile > L118StageClearSample_PR1487.MAX_DECILE) {
          throw new IllegalArgumentException("decile must be in [1, 10]: " + decile);
        }
        sorted.add(decile);
      }
      if (sorted.isEmpty()) {
        throw new IllegalArgumentException("includedDeciles must not be empty");
      }
      return Collections.unmodifiableSet(sorted);
    }

    private static void validateCounts(
        L118BaselineTier tier, int distinctAccountCount, int rawSampleCount) {
      if (distinctAccountCount < 0 || rawSampleCount < 0) {
        throw new IllegalArgumentException(
            "Counts must be non-negative: distinct="
                + distinctAccountCount
                + ", raw="
                + rawSampleCount);
      }
      if (rawSampleCount < distinctAccountCount) {
        throw new IllegalArgumentException(
            "rawSampleCount must be >= distinctAccountCount: raw="
                + rawSampleCount
                + ", distinct="
                + distinctAccountCount);
      }
      if (tier != INSUFFICIENT_BASELINE && distinctAccountCount < 1) {
        throw new IllegalArgumentException(
            "distinctAccountCount must be >= 1 for tier " + tier);
      }
    }
  }
}
