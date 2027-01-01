/* 【模块职责】L116 只读端到端取证编排门面与四层模型桥接器，串联只读账本、图谱算子、拍卖 MAD 共图评分与裁剪 JSON 导出。
 * 【上游入口与下游输出】上游接收只读 SQLite Connection 或 LedgerSnapshot 与时间窗；下游输出 PipelineResult 及 l116.risk-report.v1 JSON。
 * 【线程模型与不变量】无实例状态纯只读编排，零写 SQL、零封号调用；同一快照重复执行输出字节级完全一致。
 * 【安全修改指南】保持只读与零冲突边界，变更后运行 python3 server-source/build.py 并执行 L116ForensicsPipelineTest 验收。
 */

package org.jfzr.forensics;

import java.sql.Connection;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.TreeMap;
import java.util.TreeSet;
import org.jfzr.forensics.L116AuctionCoGraphIndex.CoGraphRelation;
import org.jfzr.forensics.L116AuctionCoGraphIndex.FlowEdge;
import org.jfzr.forensics.L116AuctionMadScorer.AuctionDeal;
import org.jfzr.forensics.L116AuctionMadScorer.ScoredAuctionAnomaly;
import org.jfzr.forensics.L116AuctionMadScorer.ScoringReport;
import org.jfzr.forensics.L116ForensicsModels.AccountTaintResult;
import org.jfzr.forensics.L116ForensicsModels.AuctionOutlierHit;
import org.jfzr.forensics.L116ForensicsModels.ForensicsConfig;
import org.jfzr.forensics.L116ForensicsModels.ForensicsReport;
import org.jfzr.forensics.L116ForensicsModels.StarHubHit;
import org.jfzr.forensics.L116ForensicsModels.TransferEvent;
import org.jfzr.forensics.L116ForensicsModels.WashCycleHit;
import org.jfzr.forensics.L116LedgerReadOnlyAdapter.AccountTransferEdge;
import org.jfzr.forensics.L116LedgerReadOnlyAdapter.AuctionPriceEvent;
import org.jfzr.forensics.L116LedgerReadOnlyAdapter.Channel;
import org.jfzr.forensics.L116LedgerReadOnlyAdapter.LedgerSnapshot;
import org.jfzr.forensics.L116RiskReportExporter.AccountRisk;
import org.jfzr.forensics.L116RiskReportExporter.EvidenceEdge;
import org.jfzr.forensics.L116RiskReportExporter.EvidenceNode;
import org.jfzr.forensics.L116RiskReportExporter.ExportOptions;
import org.jfzr.forensics.L116RiskReportExporter.RiskLevel;
import org.jfzr.forensics.L116RiskReportExporter.RiskReport;

public final class L116ForensicsPipeline {
  private static final String PREFIX_ACCOUNT = "account:";
  private static final String PREFIX_SYSTEM = "system:";
  private static final String UNKNOWN_TAG = "UNKNOWN";
  private static final long SYNTHETIC_TX_BASE = 1_000_000_000_000L;
  private static final long SYNTHETIC_ID_BASE = 1L << 62;
  private static final long SYNTHETIC_ID_MASK = SYNTHETIC_ID_BASE - 1L;
  private static final long FNV_OFFSET_BASIS = 0xcbf29ce484222325L;
  private static final long FNV_PRIME = 0x100000001b3L;

  public record PipelineConfig(
      ForensicsConfig forensicsConfig,
      L116AuctionMadScorer.Config auctionConfig,
      ExportOptions exportOptions,
      int coGraphHubDegreeThreshold,
      String reportId,
      long generatedAtMs) {
    public PipelineConfig {
      forensicsConfig = forensicsConfig == null ? ForensicsConfig.defaults() : forensicsConfig;
      auctionConfig = auctionConfig == null ? L116AuctionMadScorer.Config.defaults() : auctionConfig;
      exportOptions = exportOptions == null ? ExportOptions.defaults() : exportOptions;
      if (coGraphHubDegreeThreshold < 2) {
        throw new IllegalArgumentException("coGraphHubDegreeThreshold must be >= 2");
      }
      reportId = reportId == null ? "" : reportId;
    }

    public static PipelineConfig defaults() {
      return new PipelineConfig(
          ForensicsConfig.defaults(),
          L116AuctionMadScorer.Config.defaults(),
          ExportOptions.defaults(),
          L116AuctionCoGraphIndex.DEFAULT_HUB_DEGREE_THRESHOLD,
          "",
          0L);
    }
  }

  public record PipelineResult(
      LedgerSnapshot snapshot,
      ForensicsReport forensicsReport,
      ScoringReport auctionReport,
      RiskReport riskReport,
      String reportJson) {
    public PipelineResult {
      Objects.requireNonNull(snapshot, "snapshot");
      Objects.requireNonNull(forensicsReport, "forensicsReport");
      Objects.requireNonNull(auctionReport, "auctionReport");
      Objects.requireNonNull(riskReport, "riskReport");
      Objects.requireNonNull(reportJson, "reportJson");
    }
  }

  private L116ForensicsPipeline() {}

  public static PipelineResult runReadOnly(Connection conn, long startMs, long endMs)
      throws SQLException {
    return runReadOnly(conn, startMs, endMs, PipelineConfig.defaults());
  }

  public static PipelineResult runReadOnly(
      Connection conn, long startMs, long endMs, PipelineConfig config) throws SQLException {
    L116LedgerReadOnlyAdapter.assertReadOnly(conn);
    LedgerSnapshot snapshot = L116LedgerReadOnlyAdapter.readWindow(conn, startMs, endMs);
    return runOnSnapshot(snapshot, startMs, endMs, config);
  }

  public static PipelineResult runOnSnapshot(
      LedgerSnapshot snapshot, long windowStartMs, long windowEndMs, PipelineConfig config) {
    Objects.requireNonNull(snapshot, "snapshot");
    PipelineConfig cfg = config == null ? PipelineConfig.defaults() : config;

    AccountIdBridge idBridge = new AccountIdBridge();
    BridgedInputs bridged = bridgeTransferEdges(snapshot.accountLevelEdges(), idBridge);
    ForensicsReport forensicsReport =
        L116RmtFlowGraphEngine.analyze(bridged.events, cfg.forensicsConfig());

    List<AuctionDeal> deals = bridgeAuctionDeals(snapshot.auctionPrices(), idBridge);
    L116AuctionCoGraphIndex coGraph =
        L116AuctionCoGraphIndex.fromFlowEdges(bridged.flowEdges, cfg.coGraphHubDegreeThreshold());
    ScoringReport auctionReport = new L116AuctionMadScorer(cfg.auctionConfig()).score(deals, coGraph);

    RiskReport riskReport = buildRiskReport(
        windowStartMs, windowEndMs, cfg, snapshot, bridged, idBridge, forensicsReport, auctionReport);
    String reportJson = L116RiskReportExporter.toJson(riskReport, cfg.exportOptions());
    return new PipelineResult(snapshot, forensicsReport, auctionReport, riskReport, reportJson);
  }

  private static BridgedInputs bridgeTransferEdges(
      List<AccountTransferEdge> edges, AccountIdBridge idBridge) {
    int cap = Math.max(16, edges.size());
    List<TransferEvent> events = new ArrayList<>(cap);
    List<FlowEdge> flowEdges = new ArrayList<>(cap);
    Map<String, Long> inflowByAcc = new HashMap<>(Math.max(16, cap / 4));
    Map<String, Long> outflowByAcc = new HashMap<>(Math.max(16, cap / 4));
    Map<Long, String> channelByTx = new HashMap<>(cap);
    long syntheticTxSeq = 1L;

    for (AccountTransferEdge edge : edges) {
      if (!isBridgeableEdge(edge)) {
        continue;
      }
      long txId = edge.txId() > 0L ? edge.txId() : (SYNTHETIC_TX_BASE + syntheticTxSeq++);
      String asset = (edge.assetType() == null || edge.assetType().isEmpty()) ? "GOLD" : edge.assetType();
      String itemId = (edge.auctionMeta() == null || edge.auctionMeta().itemId() == null)
          ? "" : edge.auctionMeta().itemId();
      events.add(new TransferEvent(
          txId, edge.timestampMs(), edge.fromNode(), edge.toNode(), asset,
          edge.itemUid(), itemId, edge.amount(), channelToOpcode(edge.channel())));

      inflowByAcc.merge(edge.toNode(), edge.amount(), Long::sum);
      outflowByAcc.merge(edge.fromNode(), edge.amount(), Long::sum);
      channelByTx.putIfAbsent(txId, edge.channel().name());

      if (isCoGraphFlowEdge(edge)) {
        flowEdges.add(new FlowEdge(
            idBridge.toLongId(edge.fromNode()), idBridge.toLongId(edge.toNode()),
            edge.amount(), edge.channel().name()));
      }
    }
    return new BridgedInputs(events, flowEdges, inflowByAcc, outflowByAcc, channelByTx);
  }

  private static List<AuctionDeal> bridgeAuctionDeals(
      List<AuctionPriceEvent> prices, AccountIdBridge idBridge) {
    if (prices == null || prices.isEmpty()) {
      return List.of();
    }
    List<AuctionDeal> deals = new ArrayList<>(prices.size());
    for (AuctionPriceEvent p : prices) {
      if (p == null || p.itemId() == null || p.itemId().isBlank() || p.unitPrice() <= 0L) {
        continue;
      }
      String ch = (p.marketChannel() == null || p.marketChannel().isBlank()) ? "AUCTION" : p.marketChannel();
      deals.add(new AuctionDeal(
          p.dealId(), ch, p.refId(), p.itemId(), UNKNOWN_TAG, UNKNOWN_TAG,
          p.unitPrice(), Math.max(1, p.quantity()),
          idBridge.toLongId(p.sellerAccount()), idBridge.toLongId(p.buyerAccount()), p.settledAtMs()));
    }
    return deals;
  }

  private static RiskReport buildRiskReport(
      long startMs, long endMs, PipelineConfig cfg, LedgerSnapshot snapshot,
      BridgedInputs bridged, AccountIdBridge idBridge,
      ForensicsReport forensics, ScoringReport auctionReport) {
    Map<String, AccountSignal> signals = new TreeMap<>();
    mergeForensicsSignals(signals, forensics);
    mergeAuctionMadSignals(signals, auctionReport, idBridge);

    List<AccountRisk> accounts = buildAccountRisks(signals, snapshot.legitimateGoldByAccount(), bridged);
    List<EvidenceEdge> evidenceEdges = buildEvidenceEdges(forensics, auctionReport, idBridge, bridged, signals);
    List<EvidenceNode> evidenceNodes = buildEvidenceNodes(signals, evidenceEdges, bridged);
    String reportId = cfg.reportId().isBlank() ? ("l116-" + startMs + "-" + endMs) : cfg.reportId();
    long generatedAtMs = cfg.generatedAtMs() > 0L ? cfg.generatedAtMs() : Math.max(0L, endMs);
    return new RiskReport(reportId, generatedAtMs, 0L, accounts, evidenceNodes, evidenceEdges);
  }

  private static void mergeForensicsSignals(
      Map<String, AccountSignal> signals, ForensicsReport forensics) {
    for (StarHubHit hit : forensics.starHubs()) {
      signals.computeIfAbsent(hit.hubAccount(), AccountSignal::new)
          .mergeOperator("STAR_HUB", hit.riskScore() * 100.0);
    }
    for (WashCycleHit cycle : forensics.washCycles()) {
      for (String acc : cycle.accounts()) {
        signals.computeIfAbsent(acc, AccountSignal::new)
            .mergeOperator("WASH_CYCLE", cycle.riskScore() * 100.0);
      }
    }
    for (AuctionOutlierHit outlier : forensics.auctionOutliers()) {
      double score = outlier.riskScore() * 100.0;
      signals.computeIfAbsent(outlier.buyerAccount(), AccountSignal::new)
          .mergeOperator("AUCTION_OUTLIER", score);
      signals.computeIfAbsent(outlier.sellerAccount(), AccountSignal::new)
          .mergeOperator("AUCTION_OUTLIER", score);
    }
    for (AccountTaintResult taint : forensics.taintedAccounts()) {
      AccountSignal sig = signals.computeIfAbsent(taint.accountId(), AccountSignal::new);
      sig.raiseTaint(taint.taintRatio(), Math.round(taint.taintedVolume()), Math.round(taint.totalObservedVolume()));
      sig.raiseScore(taint.taintRatio() * 60.0);
      for (String op : taint.seedReasons()) {
        sig.addOperator(op);
      }
      sig.preferRole("TAINT_ACCOUNT");
    }
  }

  private static void mergeAuctionMadSignals(
      Map<String, AccountSignal> signals, ScoringReport auctionReport, AccountIdBridge idBridge) {
    for (ScoredAuctionAnomaly anomaly : auctionReport.anomalies()) {
      double score = Math.min(100.0, Math.max(55.0, anomaly.riskScore()));
      recordMadSignal(signals, idBridge.toAccountId(anomaly.sellerId()), score, anomaly);
      recordMadSignal(signals, idBridge.toAccountId(anomaly.buyerId()), score, anomaly);
    }
  }

  private static void recordMadSignal(
      Map<String, AccountSignal> signals, String accountId, double score, ScoredAuctionAnomaly anomaly) {
    AccountSignal sig = signals.computeIfAbsent(accountId, AccountSignal::new);
    sig.mergeOperator("AUCTION_MAD_ANOMALY", score);
    for (CoGraphRelation rel : anomaly.coGraphRelations()) {
      sig.addOperator("COGRAPH_" + rel.name());
    }
  }

  private static List<AccountRisk> buildAccountRisks(
      Map<String, AccountSignal> signals,
      Map<String, Long> legitimateGoldByAccount,
      BridgedInputs bridged) {
    List<AccountRisk> list = new ArrayList<>(signals.size());
    for (AccountSignal sig : signals.values()) {
      long observed = Math.max(sig.totalGold, bridged.inflowByAcc.getOrDefault(sig.accountId, 0L));
      long legit = Math.max(0L, legitimateGoldByAccount.getOrDefault(sig.accountId, 0L));
      long totalGold = Math.max(sig.taintedGold, observed + legit);
      list.add(new AccountRisk(
          sig.accountId, sig.riskScore, sig.taintRatio, toRiskLevel(sig.riskScore),
          List.copyOf(sig.operators), sig.taintedGold, totalGold));
    }
    return list;
  }

  private static List<EvidenceEdge> buildEvidenceEdges(
      ForensicsReport forensics, ScoringReport auctionReport, AccountIdBridge idBridge,
      BridgedInputs bridged, Map<String, AccountSignal> signals) {
    Map<String, EvidenceEdge> edgeMap = new LinkedHashMap<>();
    for (L116ForensicsModels.EvidenceEdge e : forensics.evidenceSubgraph().edges()) {
      String edgeId = "tx:" + e.txId() + ":" + e.sourceAccount() + "->" + e.sinkAccount();
      String fallbackChannel = e.itemId().isEmpty() ? "TRANSFER" : "AUCTION";
      String channel = bridged.channelByTx.getOrDefault(e.txId(), fallbackChannel);
      AccountSignal srcSig = signals.get(e.sourceAccount());
      long tainted = srcSig == null ? e.amount() : Math.round(e.amount() * Math.max(0.0, srcSig.taintRatio));
      edgeMap.putIfAbsent(edgeId, new EvidenceEdge(
          edgeId, e.sourceAccount(), e.sinkAccount(), channel, e.amount(),
          Math.min(e.amount(), tainted), e.timestampMs(), e.evidenceType()));
    }
    for (ScoredAuctionAnomaly a : auctionReport.anomalies()) {
      String edgeId = "auction-mad:" + a.dealId();
      long gross = Math.multiplyExact(a.unitPrice(), Math.max(1, a.quantity()));
      String ch = a.channel().isBlank() ? "AUCTION" : a.channel();
      edgeMap.putIfAbsent(edgeId, new EvidenceEdge(
          edgeId, idBridge.toAccountId(a.buyerId()), idBridge.toAccountId(a.sellerId()),
          ch, gross, gross, a.settledAt(), "AUCTION_MAD_ANOMALY"));
    }
    return List.copyOf(edgeMap.values());
  }

  private static List<EvidenceNode> buildEvidenceNodes(
      Map<String, AccountSignal> signals, List<EvidenceEdge> edges, BridgedInputs bridged) {
    Map<String, EvidenceNode> nodeMap = new TreeMap<>();
    for (AccountSignal sig : signals.values()) {
      nodeMap.put(sig.accountId, new EvidenceNode(
          sig.accountId, sig.role, sig.riskScore, sig.taintRatio, toRiskLevel(sig.riskScore),
          bridged.inflowByAcc.getOrDefault(sig.accountId, 0L),
          bridged.outflowByAcc.getOrDefault(sig.accountId, 0L), List.copyOf(sig.operators)));
    }
    for (EvidenceEdge e : edges) {
      nodeMap.computeIfAbsent(e.sourceAccountId(), id -> new EvidenceNode(
          id, "COUNTERPARTY", 0.0, 0.0, RiskLevel.LOW,
          bridged.inflowByAcc.getOrDefault(id, 0L), bridged.outflowByAcc.getOrDefault(id, 0L), List.of()));
      nodeMap.computeIfAbsent(e.targetAccountId(), id -> new EvidenceNode(
          id, "COUNTERPARTY", 0.0, 0.0, RiskLevel.LOW,
          bridged.inflowByAcc.getOrDefault(id, 0L), bridged.outflowByAcc.getOrDefault(id, 0L), List.of()));
    }
    return List.copyOf(nodeMap.values());
  }

  private static boolean isBridgeableEdge(AccountTransferEdge edge) {
    return edge != null && edge.fromNode() != null && !edge.fromNode().isBlank()
        && edge.toNode() != null && !edge.toNode().isBlank()
        && !edge.fromNode().equals(edge.toNode()) && edge.amount() > 0L && edge.timestampMs() >= 0L;
  }

  private static boolean isCoGraphFlowEdge(AccountTransferEdge edge) {
    return edge.channel() != Channel.AUCTION && edge.channel() != Channel.STAGE_CLEAR
        && !edge.fromNode().startsWith(PREFIX_SYSTEM) && !edge.toNode().startsWith(PREFIX_SYSTEM);
  }

  private static int channelToOpcode(Channel channel) {
    if (channel == Channel.MAIL) {
      return L116ForensicsModels.REASON_MAIL;
    }
    if (channel == Channel.AUCTION) {
      return L116ForensicsModels.REASON_AUCTION;
    }
    return L116ForensicsModels.REASON_TRADE;
  }

  private static RiskLevel toRiskLevel(double riskScore) {
    if (riskScore >= 80.0) {
      return RiskLevel.CRITICAL;
    }
    if (riskScore >= 55.0) {
      return RiskLevel.HIGH;
    }
    if (riskScore >= 25.0) {
      return RiskLevel.MEDIUM;
    }
    return RiskLevel.LOW;
  }

  private record BridgedInputs(
      List<TransferEvent> events, List<FlowEdge> flowEdges,
      Map<String, Long> inflowByAcc, Map<String, Long> outflowByAcc, Map<Long, String> channelByTx) {}

  private static final class AccountSignal {
    final String accountId;
    final TreeSet<String> operators = new TreeSet<>();
    double riskScore;
    double taintRatio;
    long taintedGold;
    long totalGold;
    String role = UNKNOWN_TAG;

    AccountSignal(String accountId) {
      this.accountId = accountId;
    }

    void mergeOperator(String operator, double score) {
      raiseScore(score);
      addOperator(operator);
      preferRole(operator);
    }

    void raiseScore(double candidate) {
      this.riskScore = Math.max(this.riskScore, Math.max(0.0, Math.min(100.0, candidate)));
    }

    void raiseTaint(double ratio, long tainted, long total) {
      this.taintRatio = Math.max(this.taintRatio, Math.max(0.0, Math.min(1.0, ratio)));
      this.taintedGold = Math.max(this.taintedGold, tainted);
      this.totalGold = Math.max(this.totalGold, total);
    }

    void addOperator(String op) {
      if (op != null && !op.isBlank()) {
        operators.add(op);
      }
    }

    void preferRole(String candidate) {
      if (UNKNOWN_TAG.equals(this.role) || "TAINT_ACCOUNT".equals(this.role)) {
        this.role = candidate;
      }
    }
  }

  static final class AccountIdBridge {
    private final Map<String, Long> accountToLong = new HashMap<>();
    private final Map<Long, String> longToAccount = new HashMap<>();

    long toLongId(String accountId) {
      String key = (accountId == null || accountId.isBlank()) ? UNKNOWN_TAG : accountId;
      Long cached = accountToLong.get(key);
      if (cached != null) {
        return cached;
      }
      long mapped = tryParseDirectAccountId(key);
      if (mapped <= 0L || longToAccount.containsKey(mapped)) {
        mapped = allocateSyntheticId(key);
      }
      accountToLong.put(key, mapped);
      longToAccount.put(mapped, key);
      return mapped;
    }

    String toAccountId(long id) {
      String original = longToAccount.get(id);
      return original != null ? original : (PREFIX_ACCOUNT + id);
    }

    private static long tryParseDirectAccountId(String accountId) {
      if (!accountId.startsWith(PREFIX_ACCOUNT)) {
        return 0L;
      }
      String digits = accountId.substring(PREFIX_ACCOUNT.length());
      if (digits.isEmpty() || digits.length() > 18) {
        return 0L;
      }
      for (int i = 0; i < digits.length(); i++) {
        if (digits.charAt(i) < '0' || digits.charAt(i) > '9') {
          return 0L;
        }
      }
      long val = Long.parseLong(digits);
      return (val > 0L && val < SYNTHETIC_ID_BASE) ? val : 0L;
    }

    private long allocateSyntheticId(String key) {
      long hash = FNV_OFFSET_BASIS;
      for (int i = 0; i < key.length(); i++) {
        hash ^= key.charAt(i);
        hash *= FNV_PRIME;
      }
      long candidate = SYNTHETIC_ID_BASE | (hash & SYNTHETIC_ID_MASK);
      while (longToAccount.containsKey(candidate)) {
        candidate = SYNTHETIC_ID_BASE | ((candidate + 1L) & SYNTHETIC_ID_MASK);
      }
      return candidate;
    }
  }
}
