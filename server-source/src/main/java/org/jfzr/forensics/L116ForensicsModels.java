/* 【模块职责】定义 L116 只读 RMT 图谱取证引擎的不可变 Java 21 record 数据契约与风险报告模型。
 * 【上游入口与下游输出】上游接收复式账本只读流水与风控配置；下游向取证引擎与 JSON 序列化输出确定性报告。
 * 【线程模型与不变量】所有 record 深度不可变，公开集合经 List.copyOf 防御拷贝，禁止任何写库或状态变更。
 * 【安全修改指南（供人类与轻量 AI 阅读）】保持只读与确定性排序契约，修改后运行 python3 server-source/build.py 与 L116RmtFlowGraphEngineTest。
 */

package org.jfzr.forensics;

import java.util.List;
import java.util.Objects;

public final class L116ForensicsModels {
  public static final int REASON_TRADE = 101;
  public static final int REASON_MAIL = 201;
  public static final int REASON_AUCTION = 301;

  private L116ForensicsModels() {}

  public record TransferEvent(
      long txId,
      long timestampMs,
      String sourceAccount,
      String sinkAccount,
      String assetType,
      long itemUid,
      String itemId,
      long amount,
      int reasonOpcode,
      int quantity) {
    public TransferEvent {
      if (timestampMs < 0) {
        throw new IllegalArgumentException("timestampMs must be non-negative");
      }
      Objects.requireNonNull(sourceAccount, "sourceAccount must not be null");
      Objects.requireNonNull(sinkAccount, "sinkAccount must not be null");
      Objects.requireNonNull(assetType, "assetType must not be null");
      if (sourceAccount.isEmpty() || sinkAccount.isEmpty()) {
        throw new IllegalArgumentException("account id must not be empty");
      }
      if (sourceAccount.equals(sinkAccount)) {
        throw new IllegalArgumentException("self-transfer is not allowed: " + sourceAccount);
      }
      if (assetType.isEmpty()) {
        throw new IllegalArgumentException("assetType must not be empty");
      }
      if (amount <= 0) {
        throw new IllegalArgumentException("amount must be positive: " + amount);
      }
      if (quantity < 1) {
        throw new IllegalArgumentException("quantity must be >= 1: " + quantity);
      }
      itemId = itemId == null ? "" : itemId;
    }

    public TransferEvent(
        long txId,
        long timestampMs,
        String sourceAccount,
        String sinkAccount,
        String assetType,
        long itemUid,
        String itemId,
        long amount,
        int reasonOpcode) {
      this(txId, timestampMs, sourceAccount, sinkAccount, assetType,
          itemUid, itemId, amount, reasonOpcode, 1);
    }

    public boolean isAuctionTransfer() {
      return reasonOpcode == REASON_AUCTION && !itemId.isEmpty();
    }
  }

  public record ForensicsConfig(
      boolean ignoreSystemAccounts,
      int starMinUniqueSources,
      double starMinInOutRatio,
      double starMinNetInflowRatio,
      double starMaxInflowGini,
      int maxCycleHops,
      long cycleMaxWindowMs,
      double cycleMinRetentionRatio,
      long cycleMinAmount,
      int maxCyclesPerScc,
      int auctionMinItemSamples,
      double auctionMadMultiplier,
      double auctionMinPriceRatio,
      long auctionJunkMaxMedianPrice,
      double taintDecayFactor,
      int maxTaintHops,
      double taintReportThreshold,
      int maxEvidenceNodes,
      int maxEvidenceEdges) {
    public ForensicsConfig {
      if (starMinUniqueSources < 2) {
        throw new IllegalArgumentException("starMinUniqueSources must be >= 2");
      }
      if (maxCycleHops < 2 || maxCycleHops > 8) {
        throw new IllegalArgumentException("maxCycleHops must be in [2, 8]");
      }
      if (cycleMaxWindowMs <= 0) {
        throw new IllegalArgumentException("cycleMaxWindowMs must be positive");
      }
      if (cycleMinRetentionRatio <= 0.0 || cycleMinRetentionRatio > 1.0) {
        throw new IllegalArgumentException("cycleMinRetentionRatio must be in (0, 1]");
      }
      if (taintDecayFactor <= 0.0 || taintDecayFactor > 1.0) {
        throw new IllegalArgumentException("taintDecayFactor must be in (0, 1]");
      }
      if (maxTaintHops < 1) {
        throw new IllegalArgumentException("maxTaintHops must be >= 1");
      }
    }

    public static ForensicsConfig defaults() {
      return new ForensicsConfig(
          true,
          15,
          4.0,
          0.55,
          0.65,
          5,
          3_600_000L,
          0.70,
          10_000L,
          128,
          5,
          6.0,
          5.0,
          50_000L,
          0.85,
          4,
          0.15,
          200,
          500);
    }
  }

  public record AccountNodeMetrics(
      String accountId,
      int inEdgeCount,
      int outEdgeCount,
      int uniqueInDegree,
      int uniqueOutDegree,
      long totalInAmount,
      long totalOutAmount,
      double inOutDegreeRatio,
      double netInflowRatio,
      double inflowGini) {}

  public record StarHubHit(
      String hubAccount,
      int uniqueSourceCount,
      int uniqueOutCount,
      double inOutDegreeRatio,
      double netInflowRatio,
      double inflowGini,
      long totalInAmount,
      long totalOutAmount,
      double riskScore,
      List<String> feederAccounts) {
    public StarHubHit {
      feederAccounts = List.copyOf(feederAccounts);
    }
  }

  public record WashCycleHit(
      List<String> accounts,
      List<Long> txIds,
      int hopCount,
      long windowMs,
      long minAmount,
      long maxAmount,
      double retentionRatio,
      double riskScore) {
    public WashCycleHit {
      accounts = List.copyOf(accounts);
      txIds = List.copyOf(txIds);
    }
  }

  public record AuctionOutlierHit(
      long txId,
      long timestampMs,
      String buyerAccount,
      String sellerAccount,
      String itemId,
      long itemUid,
      long salePrice,
      double itemMedianPrice,
      double itemMad,
      double priceRatio,
      double madScore,
      boolean coGraphLinked,
      double riskScore) {}

  public record AccountTaintResult(
      String accountId,
      double taintRatio,
      double taintedVolume,
      double totalObservedVolume,
      int hopDistance,
      List<String> seedReasons) {
    public AccountTaintResult {
      seedReasons = List.copyOf(seedReasons);
    }
  }

  public record EvidenceNode(
      String accountId,
      double taintRatio,
      int hopDistance,
      List<String> tags) {
    public EvidenceNode {
      tags = List.copyOf(tags);
    }
  }

  public record EvidenceEdge(
      long txId,
      long timestampMs,
      String sourceAccount,
      String sinkAccount,
      long amount,
      String itemId,
      String evidenceType) {}

  public record EvidenceSubgraph(
      List<EvidenceNode> nodes,
      List<EvidenceEdge> edges) {
    public EvidenceSubgraph {
      nodes = List.copyOf(nodes);
      edges = List.copyOf(edges);
    }
  }

  public record ForensicsReport(
      int inputEventCount,
      int nodeCount,
      int edgeCount,
      int nonTrivialSccCount,
      List<StarHubHit> starHubs,
      List<WashCycleHit> washCycles,
      List<AuctionOutlierHit> auctionOutliers,
      List<AccountTaintResult> taintedAccounts,
      EvidenceSubgraph evidenceSubgraph) {
    public ForensicsReport {
      starHubs = List.copyOf(starHubs);
      washCycles = List.copyOf(washCycles);
      auctionOutliers = List.copyOf(auctionOutliers);
      taintedAccounts = List.copyOf(taintedAccounts);
    }
  }
}
