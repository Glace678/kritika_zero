// 【模块职责】无状态线程安全 L119 统一取证门面，串联只读快照读取、模型适配、Louvain 聚类与网吧高熵二次复核。
// 【上游入口与下游输出】公开 analyzeSnapshot 与 analyzeTelemetry 只读入口，输出不可变 UnifiedPipelineReport。
// 【线程模型与不变量】无状态可并发调用；零写库零封禁，严格复核 PRAGMA query_only 与网络加分上限 <= 0.10。
// 【安全修改指南（供人类与轻量 AI 阅读）】严禁绕过网吧高熵门控或引入写库句柄；变更后须运行 L119UnifiedPipelineEndToEndTest。

package org.jfzr.forensics;

import java.sql.Connection;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import org.jfzr.forensics.L119ForensicModels.AccountProfile;
import org.jfzr.forensics.L119ForensicModels.BehaviorFingerprint;
import org.jfzr.forensics.L119ForensicModels.EdgeGateDecision;
import org.jfzr.forensics.L119ForensicsModels.AccountTelemetry;
import org.jfzr.forensics.L119ForensicsModels.BotClusterReport;
import org.jfzr.forensics.L119ForensicsModels.CorrelatorConfig;
import org.jfzr.forensics.L119ForensicsModels.SyncEvidencePair;
import org.jfzr.forensics.L119ForensicsModels.TransferEdge;
import org.jfzr.forensics.L119ReadOnlySnapshotReader.SnapshotData;
import org.jfzr.forensics.L119SnapshotTelemetryAdapter.AccountNetworkMeta;
import org.jfzr.forensics.L119SnapshotTelemetryAdapter.AdaptedSnapshot;

/**
 * Stateless, thread-safe unified facade orchestrating L119 read-only snapshot ingestion,
 * behavioral fingerprinting, Louvain bot-cluster correlation, and cybercafe high-entropy guard
 * auditing.
 */
public final class L119UnifiedForensicsPipeline {
  private static final String REJECT_HIGH_ENTROPY = "HIGH_ENTROPY_HUMAN_PAIR";
  private static final String REJECT_NO_TRIGGER = "NO_BEHAVIORAL_TRIGGER";

  private final CorrelatorConfig correlatorConfig;
  private final L119CybercafeGuardPolicy guardPolicy;
  private final L119BotClusterCorrelator correlator;

  public L119UnifiedForensicsPipeline() {
    this(CorrelatorConfig.defaults(), L119CybercafeGuardPolicy.defaults());
  }

  public L119UnifiedForensicsPipeline(
      CorrelatorConfig correlatorConfig, L119CybercafeGuardPolicy guardPolicy) {
    this.correlatorConfig = Objects.requireNonNull(correlatorConfig, "correlatorConfig");
    this.guardPolicy = Objects.requireNonNull(guardPolicy, "guardPolicy");
    this.correlator = new L119BotClusterCorrelator(correlatorConfig);
  }

  public CorrelatorConfig correlatorConfig() {
    return correlatorConfig;
  }

  public L119CybercafeGuardPolicy guardPolicy() {
    return guardPolicy;
  }

  public record GuardAuditSummary(
      int candidatePairsAudited,
      int pairsBlockedByEntropyGate,
      int pairsBlockedByNoTrigger,
      int clustersFilteredByGuard) {
    public static final GuardAuditSummary ZERO = new GuardAuditSummary(0, 0, 0, 0);
  }

  public record UnifiedPipelineReport(
      List<BotClusterReport> clusters,
      GuardAuditSummary guardAudit,
      Map<String, BehaviorFingerprint> accountFingerprints,
      int totalAccountsAnalyzed,
      int skippedActionCount,
      int skippedTransferCount) {
    public UnifiedPipelineReport {
      clusters = List.copyOf(Objects.requireNonNull(clusters, "clusters"));
      Objects.requireNonNull(guardAudit, "guardAudit");
      Objects.requireNonNull(accountFingerprints, "accountFingerprints");
      accountFingerprints = Collections.unmodifiableMap(new LinkedHashMap<>(accountFingerprints));
    }
  }

  public UnifiedPipelineReport analyzeSnapshot(Connection connection) throws SQLException {
    return analyzeSnapshot(connection, Map.of());
  }

  public UnifiedPipelineReport analyzeSnapshot(
      Connection connection, Map<String, AccountNetworkMeta> networkMeta) throws SQLException {
    SnapshotData snapshot = L119ReadOnlySnapshotReader.readSnapshot(connection);
    AdaptedSnapshot adapted = L119SnapshotTelemetryAdapter.adaptSnapshot(snapshot, networkMeta);
    return analyzeTelemetryInternal(
        adapted.accounts(),
        adapted.transfers(),
        networkMeta,
        adapted.skippedActionCount(),
        adapted.skippedTransferCount());
  }

  public UnifiedPipelineReport analyzeTelemetry(
      List<AccountTelemetry> accounts, List<TransferEdge> transfers) {
    return analyzeTelemetry(accounts, transfers, Map.of());
  }

  public UnifiedPipelineReport analyzeTelemetry(
      List<AccountTelemetry> accounts,
      List<TransferEdge> transfers,
      Map<String, AccountNetworkMeta> networkMeta) {
    Objects.requireNonNull(accounts, "accounts");
    List<TransferEdge> safeTransfers = transfers == null ? List.of() : transfers;
    return analyzeTelemetryInternal(accounts, safeTransfers, networkMeta, 0, 0);
  }

  private UnifiedPipelineReport analyzeTelemetryInternal(
      List<AccountTelemetry> accounts,
      List<TransferEdge> transfers,
      Map<String, AccountNetworkMeta> networkMeta,
      int skippedActions,
      int skippedTransfers) {
    Map<String, AccountNetworkMeta> safeMeta = networkMeta == null ? Map.of() : networkMeta;
    Map<String, AccountTelemetry> telemetryById = indexTelemetryDeterministically(accounts);
    Map<String, BehaviorFingerprint> guardFingerprints = extractGuardFingerprints(telemetryById);

    if (accounts.size() < correlatorConfig.minClusterSize()) {
      return new UnifiedPipelineReport(
          List.of(),
          GuardAuditSummary.ZERO,
          guardFingerprints,
          accounts.size(),
          skippedActions,
          skippedTransfers);
    }

    List<BotClusterReport> candidateClusters = correlator.correlate(accounts, transfers);
    Map<String, AccountProfile> guardProfiles =
        buildGuardProfiles(telemetryById, guardFingerprints, safeMeta);
    Set<String> transferPairs = indexTransferPairs(transfers);

    AuditAccumulator audit = new AuditAccumulator();
    List<BotClusterReport> verifiedClusters = new ArrayList<>(candidateClusters.size());
    for (BotClusterReport candidate : candidateClusters) {
      BotClusterReport audited =
          auditCluster(candidate, telemetryById, guardFingerprints, guardProfiles, transferPairs, audit);
      if (audited != null) {
        verifiedClusters.add(audited);
      }
    }
    verifiedClusters.sort(
        Comparator.comparingDouble(BotClusterReport::confidenceScore)
            .reversed()
            .thenComparing(report -> report.members().getFirst()));

    return new UnifiedPipelineReport(
        verifiedClusters,
        audit.toSummary(),
        guardFingerprints,
        accounts.size(),
        skippedActions,
        skippedTransfers);
  }

  private BotClusterReport auditCluster(
      BotClusterReport candidate,
      Map<String, AccountTelemetry> telemetryById,
      Map<String, BehaviorFingerprint> guardFingerprints,
      Map<String, AccountProfile> guardProfiles,
      Set<String> transferPairs,
      AuditAccumulator audit) {
    List<SyncEvidencePair> topPairs = candidate.topSyncPairs();
    List<SyncEvidencePair> acceptedPairs = new ArrayList<>(topPairs.size());
    Set<String> acceptedAccounts = new HashSet<>();

    for (SyncEvidencePair pair : topPairs) {
      EdgeGateDecision decision =
          evaluatePairWithGuard(pair, telemetryById, guardFingerprints, guardProfiles, transferPairs);
      audit.recordDecision(decision);
      if (decision.accepted()) {
        acceptedPairs.add(pair);
        acceptedAccounts.add(pair.accountA());
        acceptedAccounts.add(pair.accountB());
      }
    }

    if (acceptedPairs.isEmpty()) {
      audit.clustersFilteredByGuard++;
      return null;
    }
    if (acceptedPairs.size() == topPairs.size()) {
      return candidate;
    }
    List<String> retainedMembers =
        retainValidMembers(candidate.members(), acceptedAccounts, guardFingerprints);
    if (retainedMembers.size() < correlatorConfig.minClusterSize()) {
      audit.clustersFilteredByGuard++;
      return null;
    }
    return new BotClusterReport(
        candidate.clusterId(),
        retainedMembers,
        candidate.confidenceScore(),
        acceptedPairs,
        candidate.explainableFeatures());
  }

  private EdgeGateDecision evaluatePairWithGuard(
      SyncEvidencePair pair,
      Map<String, AccountTelemetry> telemetryById,
      Map<String, BehaviorFingerprint> guardFingerprints,
      Map<String, AccountProfile> guardProfiles,
      Set<String> transferPairs) {
    BehaviorFingerprint fpA = guardFingerprints.get(pair.accountA());
    BehaviorFingerprint fpB = guardFingerprints.get(pair.accountB());
    AccountTelemetry telA = telemetryById.get(pair.accountA());
    AccountTelemetry telB = telemetryById.get(pair.accountB());
    if (fpA == null || fpB == null || telA == null || telB == null) {
      return EdgeGateDecision.reject(REJECT_NO_TRIGGER, 0.0, 0.0, 0.0);
    }

    int minEvents = Math.max(1, Math.min(telA.events().size(), telB.events().size()));
    double syncRatio = Math.min(1.0, (double) pair.alignedBursts() / minEvents);
    boolean hasSyncBurst =
        pair.alignedBursts() >= guardPolicy.minSyncHits()
            && pair.medianDeltaMs() < guardPolicy.syncWindowMs();
    boolean hasGoldFunnel = transferPairs.contains(undirectedPairKey(pair.accountA(), pair.accountB()));
    double networkBonus =
        guardPolicy.computeNetworkBonus(
            guardProfiles.get(pair.accountA()), guardProfiles.get(pair.accountB()));
    return guardPolicy.evaluateEdgeGate(
        fpA, fpB, syncRatio, hasSyncBurst, hasGoldFunnel, networkBonus);
  }

  private List<String> retainValidMembers(
      List<String> originalMembers,
      Set<String> acceptedAccounts,
      Map<String, BehaviorFingerprint> guardFingerprints) {
    List<String> retained = new ArrayList<>(originalMembers.size());
    double entropyFloor = guardPolicy.highEntropyHumanFloorBits();
    for (String member : originalMembers) {
      BehaviorFingerprint fp = guardFingerprints.get(member);
      if (acceptedAccounts.contains(member) || (fp != null && fp.iaiEntropyBits() <= entropyFloor)) {
        retained.add(member);
      }
    }
    return retained;
  }

  private static Map<String, AccountTelemetry> indexTelemetryDeterministically(
      List<AccountTelemetry> accounts) {
    List<AccountTelemetry> sorted = new ArrayList<>(accounts);
    sorted.sort(Comparator.comparing(AccountTelemetry::accountId));
    Map<String, AccountTelemetry> byId = new LinkedHashMap<>(sorted.size() * 2);
    for (AccountTelemetry account : sorted) {
      byId.put(account.accountId(), account);
    }
    return byId;
  }

  private static Map<String, BehaviorFingerprint> extractGuardFingerprints(
      Map<String, AccountTelemetry> telemetryById) {
    Map<String, BehaviorFingerprint> map = new LinkedHashMap<>(telemetryById.size() * 2);
    for (AccountTelemetry telemetry : telemetryById.values()) {
      map.put(
          telemetry.accountId(), L119SnapshotTelemetryAdapter.extractGuardFingerprint(telemetry));
    }
    return map;
  }

  private static Map<String, AccountProfile> buildGuardProfiles(
      Map<String, AccountTelemetry> telemetryById,
      Map<String, BehaviorFingerprint> guardFingerprints,
      Map<String, AccountNetworkMeta> networkMeta) {
    Map<String, AccountProfile> profiles = new HashMap<>(telemetryById.size() * 2);
    for (AccountTelemetry telemetry : telemetryById.values()) {
      String accountId = telemetry.accountId();
      BehaviorFingerprint fp = guardFingerprints.get(accountId);
      AccountNetworkMeta meta = networkMeta.getOrDefault(accountId, AccountNetworkMeta.EMPTY);
      double onlineRatio = fp == null ? 0.0 : fp.onlineRatio24h();
      profiles.put(accountId, L119SnapshotTelemetryAdapter.toGuardProfile(telemetry, meta, onlineRatio));
    }
    return profiles;
  }

  private static Set<String> indexTransferPairs(List<TransferEdge> transfers) {
    Set<String> pairs = new HashSet<>();
    for (TransferEdge edge : transfers) {
      if (!edge.fromAccountId().equals(edge.toAccountId())
          && edge.goldAmount() > 0L
          && edge.transferCount() > 0) {
        pairs.add(undirectedPairKey(edge.fromAccountId(), edge.toAccountId()));
      }
    }
    return pairs;
  }

  private static String undirectedPairKey(String a, String b) {
    if (a.compareTo(b) <= 0) {
      return a + "|" + b;
    }
    return b + "|" + a;
  }

  private static final class AuditAccumulator {
    int candidatePairsAudited;
    int pairsBlockedByEntropyGate;
    int pairsBlockedByNoTrigger;
    int clustersFilteredByGuard;

    void recordDecision(EdgeGateDecision decision) {
      candidatePairsAudited++;
      if (decision.accepted()) {
        return;
      }
      if (REJECT_HIGH_ENTROPY.equals(decision.rejectReason())) {
        pairsBlockedByEntropyGate++;
      } else if (REJECT_NO_TRIGGER.equals(decision.rejectReason())) {
        pairsBlockedByNoTrigger++;
      }
    }

    GuardAuditSummary toSummary() {
      return new GuardAuditSummary(
          candidatePairsAudited,
          pairsBlockedByEntropyGate,
          pairsBlockedByNoTrigger,
          clustersFilteredByGuard);
    }
  }
}
