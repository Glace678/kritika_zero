// 【模块职责】提供 L116–L119 取证报告到 L120 ExtensionSlice 与 CrossEvidenceItem 的强类型只读适配器及统一包重放解析。
// 【上游入口与下游输出】L120EvidenceBundleExporter 与 L120EvidenceBundleVerifier 调用；输出确定性切片、交叉证据与重放模型。
// 【线程模型与不变量】无状态纯函数，零写库零副作用；所有指标键字典序排序、发现列表确定性排序。
// 【安全修改指南（供人类与轻量 AI 阅读）】仅消费只读模型，账号键使用 L120PiiRedactor 可识别键名；改后运行 L120EvidenceBundleExporterTest。

package org.jfzr.forensics;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import org.jfzr.fairplay.FairPlayEnforcementEngine.Grade;
import org.jfzr.fairplay.Signal;
import org.jfzr.forensics.L120EvidenceBundleModels_PR1444.ExtensionSlice;
import org.jfzr.forensics.L120EvidenceBundleModels_PR1444.ForensicsExtensionsInput;
import org.jfzr.forensics.L120EvidenceBundleModels_WT6.BundleHeader;
import org.jfzr.forensics.L120EvidenceBundleModels_WT6.CrossEvidenceItem;
import org.jfzr.forensics.L120EvidenceBundleModels_WT6.EvidenceBundle;
import org.jfzr.forensics.L120EvidenceBundleModels_WT6.IntegrityManifest;
import org.jfzr.forensics.L120EvidenceBundleModels_WT6.PolicySnapshot;
import org.jfzr.forensics.L120EvidenceBundleModels_WT6.SignalEvidenceRecord;
import org.jfzr.forensics.L120EvidenceBundleModels_WT6.WeightRange;
import org.jfzr.forensics.L120EvidenceBundleModels_WT6.WeightSource;

/** Strongly-typed read-only adapters from L116–L119 forensic outputs to L120 bundle structures. */
public final class L120ForensicsExtensionAdapters {
  private static final List<String> EXTENSION_KEYS =
      List.of("l116RmtGraph", "l117Kinematics", "l118DungeonStats", "l119StudioCluster");

  private L120ForensicsExtensionAdapters() {}

  public static ForensicsExtensionsInput buildExtensionsInput(
      L116ForensicsModels.ForensicsReport l116Report,
      L117ForensicReport l117Report,
      List<L118OutlierVerdict> l118Verdicts,
      List<L119ForensicsModels.BotClusterReport> l119Clusters,
      long capturedAtMs) {
    return new ForensicsExtensionsInput(
        toL116Slice(l116Report, capturedAtMs),
        toL117Slice(l117Report, capturedAtMs),
        toL118Slice(l118Verdicts, capturedAtMs),
        toL119Slice(l119Clusters, capturedAtMs));
  }

  public static List<CrossEvidenceItem> buildCrossEvidenceItems(
      L116ForensicsModels.ForensicsReport l116Report,
      L117ForensicReport l117Report,
      List<L118OutlierVerdict> l118Verdicts,
      List<L119ForensicsModels.BotClusterReport> l119Clusters,
      long capturedAtMs) {
    List<CrossEvidenceItem> items = new ArrayList<>(4);
    if (l116Report != null) {
      items.add(toL116CrossEvidence(l116Report, capturedAtMs));
    }
    if (l117Report != null) {
      items.add(toL117CrossEvidence(l117Report, capturedAtMs));
    }
    if (l118Verdicts != null && !l118Verdicts.isEmpty()) {
      items.add(toL118CrossEvidence(l118Verdicts, capturedAtMs));
    }
    if (l119Clusters != null && !l119Clusters.isEmpty()) {
      items.add(toL119CrossEvidence(l119Clusters, capturedAtMs));
    }
    return List.copyOf(items);
  }

  public static ExtensionSlice toL116Slice(
      L116ForensicsModels.ForensicsReport report, long capturedAtMs) {
    if (report == null) {
      return ExtensionSlice.absent(L120EvidenceBundleModels_PR1444.ENGINE_L116_RMT_GRAPH);
    }
    double maxTaint =
        report.taintedAccounts().stream()
            .mapToDouble(L116ForensicsModels.AccountTaintResult::taintRatio)
            .max()
            .orElse(0.0);
    Map<String, Object> metrics =
        sortedMap(
            "auctionOutlierCount", report.auctionOutliers().size(),
            "edgeCount", report.edgeCount(),
            "inputEventCount", report.inputEventCount(),
            "maxTaintRatio", maxTaint,
            "nodeCount", report.nodeCount(),
            "nonTrivialSccCount", report.nonTrivialSccCount(),
            "starHubCount", report.starHubs().size(),
            "taintedAccountCount", report.taintedAccounts().size(),
            "washCycleCount", report.washCycles().size());
    String summary =
        "L116 RMT graph: nodes=" + report.nodeCount()
            + ", edges=" + report.edgeCount()
            + ", starHubs=" + report.starHubs().size()
            + ", washCycles=" + report.washCycles().size()
            + ", auctionOutliers=" + report.auctionOutliers().size()
            + ", taintedAccounts=" + report.taintedAccounts().size();
    return ExtensionSlice.present(
        L120EvidenceBundleModels_PR1444.ENGINE_L116_RMT_GRAPH,
        capturedAtMs,
        summary,
        metrics,
        buildL116Findings(report));
  }

  public static CrossEvidenceItem toL116CrossEvidence(
      L116ForensicsModels.ForensicsReport report, long capturedAtMs) {
    return sliceToCrossEvidence(toL116Slice(report, capturedAtMs), capturedAtMs);
  }

  public static ExtensionSlice toL117Slice(L117ForensicReport report, long capturedAtMs) {
    if (report == null) {
      return ExtensionSlice.absent(L120EvidenceBundleModels_PR1444.ENGINE_L117_KINEMATICS);
    }
    Map<String, Object> metrics =
        sortedMap(
            "anomalyCount", report.anomalies().size(),
            "clockDriftConfidenceHigh", report.clockDriftConfidenceHigh(),
            "clockDriftConfidenceLow", report.clockDriftConfidenceLow(),
            "clockDriftSlope", report.clockDriftSlope(),
            "droppedSamples", report.droppedSamples(),
            "maxPenetrationDistance", report.maxPenetrationDistance(),
            "totalSamples", report.totalSamples(),
            "validSamples", report.validSamples());
    List<Map<String, Object>> findings =
        report.anomalies().stream()
            .sorted(
                Comparator.comparingLong(L117ForensicReport.AnomalySegment::startServerMs)
                    .thenComparingLong(L117ForensicReport.AnomalySegment::endServerMs)
                    .thenComparing(seg -> seg.type().name())
                    .thenComparingInt(L117ForensicReport.AnomalySegment::startSampleIndex))
            .map(L120ForensicsExtensionAdapters::toL117Finding)
            .toList();
    String summary =
        "L117 kinematics: validSamples=" + report.validSamples()
            + "/" + report.totalSamples()
            + ", anomalies=" + report.anomalies().size()
            + ", maxPenetration=" + report.maxPenetrationDistance();
    return ExtensionSlice.present(
        L120EvidenceBundleModels_PR1444.ENGINE_L117_KINEMATICS,
        capturedAtMs,
        summary,
        metrics,
        findings);
  }

  public static CrossEvidenceItem toL117CrossEvidence(
      L117ForensicReport report, long capturedAtMs) {
    return sliceToCrossEvidence(toL117Slice(report, capturedAtMs), capturedAtMs);
  }

  public static ExtensionSlice toL118Slice(
      List<L118OutlierVerdict> verdicts, long capturedAtMs) {
    if (verdicts == null || verdicts.isEmpty()) {
      return ExtensionSlice.absent(L120EvidenceBundleModels_PR1444.ENGINE_L118_DUNGEON_STATS);
    }
    List<L118OutlierVerdict> sorted = new ArrayList<>(verdicts);
    sorted.sort(
        Comparator.comparing(L118OutlierVerdict::runId)
            .thenComparingLong(L118OutlierVerdict::accountId)
            .thenComparingLong(L118OutlierVerdict::clearTimeMs));
    int flagged = 0;
    long minClearMs = Long.MAX_VALUE;
    double maxDmgHp = 0.0;
    double maxHitCrit = 0.0;
    List<Map<String, Object>> findings = new ArrayList<>(sorted.size());
    for (L118OutlierVerdict v : sorted) {
      if (v.flagged()) {
        flagged++;
      }
      minClearMs = Math.min(minClearMs, v.clearTimeMs());
      maxDmgHp = Math.max(maxDmgHp, v.damageToHpRatio());
      maxHitCrit = Math.max(maxHitCrit, v.hitToCritCeilingRatio());
      findings.add(toL118Finding(v));
    }
    Map<String, Object> metrics =
        sortedMap(
            "flaggedRuns", flagged,
            "maxDamageToHpRatio", maxDmgHp,
            "maxHitToCritCeilingRatio", maxHitCrit,
            "minClearTimeMs", minClearMs,
            "totalRuns", sorted.size());
    String summary = "L118 dungeon stats: runs=" + sorted.size() + ", flagged=" + flagged;
    return ExtensionSlice.present(
        L120EvidenceBundleModels_PR1444.ENGINE_L118_DUNGEON_STATS,
        capturedAtMs,
        summary,
        metrics,
        findings);
  }

  public static CrossEvidenceItem toL118CrossEvidence(
      List<L118OutlierVerdict> verdicts, long capturedAtMs) {
    return sliceToCrossEvidence(toL118Slice(verdicts, capturedAtMs), capturedAtMs);
  }

  public static ExtensionSlice toL119Slice(
      List<L119ForensicsModels.BotClusterReport> clusters, long capturedAtMs) {
    if (clusters == null || clusters.isEmpty()) {
      return ExtensionSlice.absent(L120EvidenceBundleModels_PR1444.ENGINE_L119_STUDIO_CLUSTER);
    }
    List<L119ForensicsModels.BotClusterReport> sorted = new ArrayList<>(clusters);
    sorted.sort(Comparator.comparing(L119ForensicsModels.BotClusterReport::clusterId));
    int totalMembers = 0;
    int totalSyncPairs = 0;
    double maxConfidence = 0.0;
    List<Map<String, Object>> findings = new ArrayList<>(sorted.size());
    for (L119ForensicsModels.BotClusterReport c : sorted) {
      totalMembers += c.members().size();
      totalSyncPairs += c.topSyncPairs().size();
      maxConfidence = Math.max(maxConfidence, c.confidenceScore());
      findings.add(toL119Finding(c));
    }
    Map<String, Object> metrics =
        sortedMap(
            "clusterCount", sorted.size(),
            "maxConfidenceScore", maxConfidence,
            "totalMembers", totalMembers,
            "totalSyncPairs", totalSyncPairs);
    String summary =
        "L119 studio clusters: clusters=" + sorted.size()
            + ", totalMembers=" + totalMembers
            + ", maxConfidence=" + maxConfidence;
    return ExtensionSlice.present(
        L120EvidenceBundleModels_PR1444.ENGINE_L119_STUDIO_CLUSTER,
        capturedAtMs,
        summary,
        metrics,
        findings);
  }

  public static CrossEvidenceItem toL119CrossEvidence(
      List<L119ForensicsModels.BotClusterReport> clusters, long capturedAtMs) {
    return sliceToCrossEvidence(toL119Slice(clusters, capturedAtMs), capturedAtMs);
  }

  static EvidenceBundle parseUnifiedBundleForReplay(
      Map<String, Object> root, L120BundleIntegrity.VerificationResult integrityResult) {
    try {
      Map<String, Object> meta = asMap(root.get("meta"));
      Map<String, Object> policyMap = asMap(root.get("policySnapshot"));
      Map<String, Object> signalsMap = asMap(root.get("signals"));
      Map<String, Object> extensionsMap = asMap(root.get("forensicsExtensions"));
      if (meta == null || policyMap == null || signalsMap == null || extensionsMap == null) {
        return null;
      }
      List<SignalEvidenceRecord> signals = parseUnifiedSignals(signalsMap);
      long owner = resolveUnifiedOwner(meta, signals);
      BundleHeader header =
          new BundleHeader(
              nonBlank(asString(meta.get("schemaVersion")), L120EvidenceBundleModels_PR1444.SCHEMA_VERSION),
              nonBlank(asString(meta.get("caseId")), "unknown"),
              owner,
              asLong(meta.get("exportedAtMs"), 0L));
      return new EvidenceBundle(
          header,
          parseUnifiedPolicy(policyMap),
          signals,
          parseUnifiedCrossEvidence(extensionsMap),
          buildUnifiedManifest(root, integrityResult));
    } catch (RuntimeException ex) {
      return null;
    }
  }

  private static List<Map<String, Object>> buildL116Findings(
      L116ForensicsModels.ForensicsReport report) {
    List<Map<String, Object>> findings = new ArrayList<>();
    report.starHubs().stream()
        .sorted(Comparator.comparing(L116ForensicsModels.StarHubHit::hubAccount))
        .map(h -> sortedMap(
            "accountId", h.hubAccount(), "riskScore", h.riskScore(),
            "totalInAmount", h.totalInAmount(), "type", "STAR_HUB",
            "uniqueSourceCount", h.uniqueSourceCount()))
        .forEach(findings::add);
    report.washCycles().stream()
        .sorted(Comparator.comparing(c -> String.join(",", c.accounts())))
        .map(c -> sortedMap(
            "hopCount", c.hopCount(), "maxAmount", c.maxAmount(),
            "memberAccountIds", c.accounts(), "riskScore", c.riskScore(),
            "type", "WASH_CYCLE"))
        .forEach(findings::add);
    report.auctionOutliers().stream()
        .sorted(Comparator.comparingLong(L116ForensicsModels.AuctionOutlierHit::txId))
        .map(o -> sortedMap(
            "fromAccountId", o.buyerAccount(), "itemId", o.itemId(),
            "riskScore", o.riskScore(), "salePrice", o.salePrice(),
            "toAccountId", o.sellerAccount(), "txId", o.txId(),
            "type", "AUCTION_OUTLIER"))
        .forEach(findings::add);
    report.taintedAccounts().stream()
        .sorted(Comparator.comparing(L116ForensicsModels.AccountTaintResult::accountId))
        .map(t -> sortedMap(
            "accountId", t.accountId(), "hopDistance", t.hopDistance(),
            "seedReasons", t.seedReasons(), "taintRatio", t.taintRatio(),
            "type", "TAINTED_ACCOUNT"))
        .forEach(findings::add);
    return findings;
  }

  private static Map<String, Object> toL117Finding(L117ForensicReport.AnomalySegment seg) {
    return sortedMap(
        "endSampleIndex", seg.endSampleIndex(),
        "endServerMs", seg.endServerMs(),
        "estimatedSpeedMultiplier", seg.estimatedSpeedMultiplier(),
        "maxPenetrationDistance", seg.maxPenetrationDistance(),
        "peakScore", seg.peakScore(),
        "startSampleIndex", seg.startSampleIndex(),
        "startServerMs", seg.startServerMs(),
        "type", seg.type().name());
  }

  private static Map<String, Object> toL118Finding(L118OutlierVerdict v) {
    List<String> reasons = v.reasons().stream().map(Enum::name).sorted().toList();
    return sortedMap(
        "accountId", Long.toString(v.accountId()),
        "clearTimeMs", v.clearTimeMs(),
        "damageToHpRatio", v.damageToHpRatio(),
        "difficulty", v.bucketKey().difficulty(),
        "flagged", v.flagged(),
        "minPhysicalTraversalMs", v.minPhysicalTraversalMs(),
        "reasons", reasons,
        "runId", v.runId(),
        "stageId", v.bucketKey().stageId());
  }

  private static Map<String, Object> toL119Finding(L119ForensicsModels.BotClusterReport c) {
    List<String> members = c.members().stream().sorted().toList();
    return sortedMap(
        "clusterId", c.clusterId(),
        "confidenceScore", c.confidenceScore(),
        "explainableFeatures", new TreeMap<>(c.explainableFeatures()),
        "memberAccountIds", members,
        "memberCount", members.size(),
        "topSyncPairCount", c.topSyncPairs().size());
  }

  private static CrossEvidenceItem sliceToCrossEvidence(ExtensionSlice slice, long capturedAtMs) {
    Map<String, Object> sliceMap = L120EvidenceBundleCodec_PR1444.sliceMap(slice);
    String digest = L120BundleIntegrity.sha256Hex(L120CanonicalJson.toCanonicalBytes(sliceMap));
    return new CrossEvidenceItem(slice.engineId(), capturedAtMs, slice.summary(), digest);
  }

  private static List<SignalEvidenceRecord> parseUnifiedSignals(Map<String, Object> signalsMap) {
    if (!(signalsMap.get("items") instanceof List<?> items)) {
      return List.of();
    }
    List<SignalEvidenceRecord> out = new ArrayList<>(items.size());
    for (Object entry : items) {
      Map<String, Object> row = asMap(entry);
      if (row == null) {
        throw new IllegalArgumentException("invalid signal row");
      }
      out.add(parseUnifiedSignalRow(row));
    }
    return out;
  }

  private static SignalEvidenceRecord parseUnifiedSignalRow(Map<String, Object> row) {
    Signal.Kind kind = Signal.Kind.valueOf(asString(row.get("category")));
    Object parsedDetail = L120CanonicalJson.parse(asString(row.get("detail")));
    if (!(parsedDetail instanceof List<?> arr) || arr.size() < 3) {
      throw new IllegalArgumentException("invalid signal detail json");
    }
    boolean hard = (Boolean) arr.get(2);
    WeightRange range = WeightRange.inferFromLegacy(kind, hard);
    return new SignalEvidenceRecord(
        asLong(row.get("atMs"), -1L),
        asLong(row.get("owner"), -1L),
        kind,
        range.minWeight(),
        asDouble(arr.get(0)),
        asDouble(arr.get(1)),
        hard,
        asDouble(row.get("score")),
        Grade.valueOf(asString(row.get("verdict"))),
        WeightSource.INFERRED_FROM_DB);
  }

  private static PolicySnapshot parseUnifiedPolicy(Map<String, Object> map) {
    return new PolicySnapshot(
        nonBlank(asString(map.get("source")), "unified"),
        asDouble(map.get("watch")),
        asDouble(map.get("correct")),
        asDouble(map.get("quarantine")),
        asDouble(map.get("suspend")),
        asDouble(map.get("halfLifeMs")),
        asLong(map.get("windowMs"), 0L),
        (int) asLong(map.get("quarantineViolationCap"), 0L),
        (int) asLong(map.get("suspendViolationCap"), 0L));
  }

  private static List<CrossEvidenceItem> parseUnifiedCrossEvidence(Map<String, Object> extensions) {
    List<CrossEvidenceItem> items = new ArrayList<>(4);
    for (String key : EXTENSION_KEYS) {
      Map<String, Object> slice = asMap(extensions.get(key));
      if (slice == null || !Boolean.TRUE.equals(slice.get("present"))) {
        continue;
      }
      String summary = asString(slice.get("summary"));
      String digest = L120BundleIntegrity.sha256Hex(L120CanonicalJson.toCanonicalBytes(slice));
      items.add(
          new CrossEvidenceItem(
              nonBlank(asString(slice.get("engineId")), key),
              asLong(slice.get("capturedAtMs"), 0L),
              summary == null ? "" : summary,
              digest));
    }
    return items;
  }

  private static IntegrityManifest buildUnifiedManifest(
      Map<String, Object> root, L120BundleIntegrity.VerificationResult vr) {
    Map<String, String> hashes = new LinkedHashMap<>();
    for (L120BundleIntegrity.SectionDiff diff : vr.sectionDiffs()) {
      if (diff.actualHash() != null) {
        hashes.put(diff.sectionName(), diff.actualHash());
      }
    }
    Map<String, Object> integrityMap = asMap(root.get(L120BundleIntegrity.INTEGRITY_SECTION));
    String hmac = integrityMap == null ? "" : asString(integrityMap.get("hmacSha256"));
    return new IntegrityManifest(hashes, vr.actualRootChainHash(), hmac == null ? "" : hmac);
  }

  private static long resolveUnifiedOwner(
      Map<String, Object> meta, List<SignalEvidenceRecord> signals) {
    long fromMeta = asLong(meta.get("characterId"), 0L);
    if (fromMeta > 0L) {
      return fromMeta;
    }
    return signals.isEmpty() ? 1L : signals.get(0).owner();
  }

  private static Map<String, Object> sortedMap(Object... kv) {
    Map<String, Object> out = new TreeMap<>();
    for (int i = 0; i < kv.length; i += 2) {
      out.put((String) kv[i], kv[i + 1]);
    }
    return out;
  }

  @SuppressWarnings("unchecked")
  private static Map<String, Object> asMap(Object raw) {
    return raw instanceof Map<?, ?> ? (Map<String, Object>) raw : null;
  }

  private static String asString(Object raw) {
    return raw instanceof String s ? s : null;
  }

  private static String nonBlank(String raw, String fallback) {
    return (raw == null || raw.isBlank()) ? fallback : raw;
  }

  private static long asLong(Object raw, long fallback) {
    return raw instanceof Number n ? n.longValue() : fallback;
  }

  private static double asDouble(Object raw) {
    if (raw instanceof Number n) {
      return n.doubleValue();
    }
    throw new IllegalArgumentException("expected number");
  }
}
