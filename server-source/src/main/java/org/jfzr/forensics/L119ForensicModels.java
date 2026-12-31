// 【模块职责】定义 L119 离线聚类取证的不可变输入样本、行为指纹与只读审计报告模型。
// 【上游入口与下游输出】供 L119BehaviorSignalExtractor、L119CybercafeGuardPolicy 与 L119BotClusterCorrelator 共用。
// 【线程模型与不变量】全部为不可变 record；所有数值在构造期完成边界校验，不含任何封禁或写库句柄。
// 【安全修改指南（供人类与轻量 AI 阅读）】仅做只读取证数据结构扩展，禁止引入任何封禁存储或会话写引用。

package org.jfzr.forensics;

import java.util.List;
import java.util.Map;
import java.util.Objects;

/**
 * Immutable read-only value models for L119 bot-cluster correlation and cybercafe guard auditing.
 */
public final class L119ForensicModels {
  private L119ForensicModels() {}

  public record AccountProfile(
      String accountId, String remoteIp, String deviceHash, double onlineRatio24h) {
    public AccountProfile {
      requireNonBlank(accountId, "accountId");
      if (!Double.isFinite(onlineRatio24h) || onlineRatio24h < 0.0 || onlineRatio24h > 1.0) {
        throw new IllegalArgumentException("onlineRatio24h must be within [0.0, 1.0]");
      }
      remoteIp = normalizeOptional(remoteIp);
      deviceHash = normalizeOptional(deviceHash);
    }
  }

  public record ActionEvent(
      String accountId, long timestampMs, String actionType, String stageId) {
    public ActionEvent {
      requireNonBlank(accountId, "accountId");
      requireNonBlank(actionType, "actionType");
      if (timestampMs < 0L) {
        throw new IllegalArgumentException("timestampMs must be >= 0");
      }
      stageId = normalizeOptional(stageId);
    }
  }

  public record GoldTransfer(
      String fromAccountId,
      String toAccountId,
      long goldAmount,
      long timestampMs,
      String channel) {
    public GoldTransfer {
      requireNonBlank(fromAccountId, "fromAccountId");
      requireNonBlank(toAccountId, "toAccountId");
      if (goldAmount < 0L) {
        throw new IllegalArgumentException("goldAmount must be >= 0");
      }
      if (timestampMs < 0L) {
        throw new IllegalArgumentException("timestampMs must be >= 0");
      }
      channel = normalizeOptional(channel);
    }
  }

  public record BehaviorFingerprint(
      String accountId,
      double iaiEntropyBits,
      double fftPeakRatio,
      double onlineRatio24h,
      double botLikelihood,
      int actionCount) {
    public BehaviorFingerprint {
      requireNonBlank(accountId, "accountId");
      if (!Double.isFinite(iaiEntropyBits) || iaiEntropyBits < 0.0) {
        throw new IllegalArgumentException("iaiEntropyBits must be finite and >= 0");
      }
      if (!Double.isFinite(fftPeakRatio) || fftPeakRatio < 0.0) {
        throw new IllegalArgumentException("fftPeakRatio must be finite and >= 0");
      }
      if (!Double.isFinite(botLikelihood) || botLikelihood < 0.0 || botLikelihood > 1.0) {
        throw new IllegalArgumentException("botLikelihood must be within [0.0, 1.0]");
      }
    }
  }

  public record EdgeGateDecision(
      boolean accepted,
      String rejectReason,
      double avgBotLikelihood,
      double syncRatio,
      double networkBonus) {
    public static EdgeGateDecision accept(
        double avgBotLikelihood, double syncRatio, double networkBonus) {
      return new EdgeGateDecision(true, "ACCEPTED", avgBotLikelihood, syncRatio, networkBonus);
    }

    public static EdgeGateDecision reject(
        String reason, double avgBotLikelihood, double syncRatio, double networkBonus) {
      return new EdgeGateDecision(false, reason, avgBotLikelihood, syncRatio, networkBonus);
    }
  }

  public record CandidateEdge(
      String accountA,
      String accountB,
      String triggerKind,
      double syncRatio,
      int syncHitCount,
      boolean goldFunnelEdge,
      double avgBotLikelihood,
      double networkBonus,
      double weight) {
    public CandidateEdge {
      requireNonBlank(accountA, "accountA");
      requireNonBlank(accountB, "accountB");
      requireNonBlank(triggerKind, "triggerKind");
    }
  }

  public record BotClusterReport(
      String clusterId,
      List<String> accountIds,
      double meanIaiEntropy,
      double meanFftPeakRatio,
      int syncPairCount,
      double sameSubnetRatio,
      double goldFunnelHubRatio,
      double meanBotLikelihood,
      List<CandidateEdge> edges) {
    public BotClusterReport {
      requireNonBlank(clusterId, "clusterId");
      accountIds = List.copyOf(Objects.requireNonNull(accountIds, "accountIds"));
      edges = List.copyOf(Objects.requireNonNull(edges, "edges"));
    }
  }

  public record CorrelationSummary(
      List<BotClusterReport> clusters,
      Map<String, BehaviorFingerprint> fingerprints,
      int candidateEdgesEvaluated,
      int edgesBlockedByEntropyGate,
      int edgesBlockedByNoBehavioralTrigger) {
    public CorrelationSummary {
      clusters = List.copyOf(Objects.requireNonNull(clusters, "clusters"));
      fingerprints = Map.copyOf(Objects.requireNonNull(fingerprints, "fingerprints"));
    }
  }

  private static void requireNonBlank(String value, String name) {
    if (value == null || value.isBlank()) {
      throw new IllegalArgumentException(name + " must be non-blank");
    }
  }

  private static String normalizeOptional(String value) {
    return value == null ? "" : value.trim();
  }
}
