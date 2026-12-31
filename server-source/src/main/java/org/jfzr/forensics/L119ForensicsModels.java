// 【模块职责】定义 L119 跨账号工作室聚类取证模块的只读值对象、动作枚举与参数配置。
// 【上游入口与下游输出】供 L119BotClusterCorrelator 及离线测试构造遥测输入与输出可解释团伙报告。
// 【线程模型与不变量】全部模型均为不可变 record/enum，构造时完成防御性拷贝与边界校验，无状态共享。
// 【安全修改指南（供人类与轻量 AI 阅读）】仅追加只读字段，严禁引入数据库实体或会话引用；改后运行 L119BotClusterCorrelatorTest_PR1439。

package org.jfzr.forensics;

import java.util.Arrays;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;

/**
 * Pure read-only value objects for offline multi-account bot studio correlation.
 */
public final class L119ForensicsModels {
  private L119ForensicsModels() {}

  public enum ActionType {
    ENTER_STAGE,
    EXIT_STAGE,
    ACCEPT_QUEST,
    COMPLETE_QUEST,
    SELL_VENDOR,
    TRADE,
    LOGIN,
    MAIL_SEND
  }

  public record ActionEvent(long timestampMs, ActionType type, String stageOrTarget) {
    public ActionEvent {
      if (timestampMs < 0L) {
        throw new IllegalArgumentException("timestampMs must be >= 0");
      }
      Objects.requireNonNull(type, "type");
      stageOrTarget = stageOrTarget == null ? "" : stageOrTarget;
    }
  }

  public record AccountTelemetry(
      String accountId,
      String subnetCidr,
      String deviceHash,
      List<ActionEvent> events,
      double[] hourlyActivity24) {
    public AccountTelemetry {
      if (accountId == null || accountId.isBlank()) {
        throw new IllegalArgumentException("accountId must not be blank");
      }
      subnetCidr = subnetCidr == null ? "" : subnetCidr.trim();
      deviceHash = deviceHash == null ? "" : deviceHash.trim();
      events = events == null ? List.of() : List.copyOf(events);
      if (hourlyActivity24 == null) {
        hourlyActivity24 = new double[24];
      } else if (hourlyActivity24.length != 24) {
        throw new IllegalArgumentException("hourlyActivity24 must have length 24");
      } else {
        hourlyActivity24 = validateHourlyVector(hourlyActivity24);
      }
    }

    @Override
    public double[] hourlyActivity24() {
      return hourlyActivity24.clone();
    }

    @Override
    public boolean equals(Object obj) {
      if (this == obj) {
        return true;
      }
      if (!(obj instanceof AccountTelemetry other)) {
        return false;
      }
      return accountId.equals(other.accountId)
          && subnetCidr.equals(other.subnetCidr)
          && deviceHash.equals(other.deviceHash)
          && events.equals(other.events)
          && Arrays.equals(hourlyActivity24, other.hourlyActivity24);
    }

    @Override
    public int hashCode() {
      int result = Objects.hash(accountId, subnetCidr, deviceHash, events);
      return 31 * result + Arrays.hashCode(hourlyActivity24);
    }
  }

  public record TransferEdge(
      String fromAccountId, String toAccountId, long goldAmount, int transferCount) {
    public TransferEdge {
      if (fromAccountId == null || fromAccountId.isBlank()) {
        throw new IllegalArgumentException("fromAccountId must not be blank");
      }
      if (toAccountId == null || toAccountId.isBlank()) {
        throw new IllegalArgumentException("toAccountId must not be blank");
      }
      if (goldAmount < 0L || transferCount < 0) {
        throw new IllegalArgumentException("goldAmount and transferCount must be >= 0");
      }
    }
  }

  public record SyncEvidencePair(
      String accountA,
      String accountB,
      int alignedBursts,
      double medianDeltaMs,
      double ngramCosine,
      double edgeWeight) {
    public SyncEvidencePair {
      if (accountA == null || accountA.isBlank() || accountB == null || accountB.isBlank()) {
        throw new IllegalArgumentException("account ids must not be blank");
      }
      if (alignedBursts < 0
          || !Double.isFinite(medianDeltaMs)
          || !Double.isFinite(ngramCosine)
          || !Double.isFinite(edgeWeight)) {
        throw new IllegalArgumentException("invalid evidence metrics");
      }
    }
  }

  public record BotClusterReport(
      String clusterId,
      List<String> members,
      double confidenceScore,
      List<SyncEvidencePair> topSyncPairs,
      Map<String, Double> explainableFeatures) {
    public BotClusterReport {
      if (clusterId == null || clusterId.isBlank()) {
        throw new IllegalArgumentException("clusterId must not be blank");
      }
      members = members == null ? List.of() : List.copyOf(members);
      if (!Double.isFinite(confidenceScore) || confidenceScore < 0.0 || confidenceScore > 1.0) {
        throw new IllegalArgumentException("confidenceScore must be in [0, 1]");
      }
      topSyncPairs = topSyncPairs == null ? List.of() : List.copyOf(topSyncPairs);
      if (explainableFeatures == null) {
        explainableFeatures = Map.of();
      } else {
        explainableFeatures =
            Collections.unmodifiableMap(new LinkedHashMap<>(explainableFeatures));
      }
    }
  }

  public record CorrelatorConfig(
      long bucketSizeMs,
      long maxSyncDeltaMs,
      int broadcastBucketCap,
      int minAlignedBursts,
      double minEdgeWeight,
      double minSyncRatio,
      double minAvgBotLikelihood,
      int minClusterSize,
      int maxLouvainRounds,
      int topEvidenceLimit) {
    public CorrelatorConfig {
      if (bucketSizeMs <= 0L || maxSyncDeltaMs <= 0L || broadcastBucketCap <= 0) {
        throw new IllegalArgumentException("invalid bucket parameters");
      }
      if (minAlignedBursts <= 0 || minClusterSize < 2 || maxLouvainRounds <= 0) {
        throw new IllegalArgumentException("invalid threshold parameters");
      }
      if (!isUnitInterval(minEdgeWeight)
          || !isUnitInterval(minSyncRatio)
          || !isUnitInterval(minAvgBotLikelihood)
          || topEvidenceLimit <= 0) {
        throw new IllegalArgumentException("invalid gating parameters");
      }
    }

    public static CorrelatorConfig defaults() {
      return new CorrelatorConfig(40L, 80L, 64, 8, 0.65, 0.25, 0.45, 3, 10, 20);
    }
  }

  private static double[] validateHourlyVector(double[] raw) {
    double[] copy = new double[24];
    for (int i = 0; i < 24; i++) {
      double value = raw[i];
      if (!Double.isFinite(value) || value < 0.0) {
        throw new IllegalArgumentException("hourlyActivity24 entries must be finite and >= 0");
      }
      copy[i] = value;
    }
    return copy;
  }

  private static boolean isUnitInterval(double value) {
    return Double.isFinite(value) && value >= 0.0 && value <= 1.0;
  }
}
