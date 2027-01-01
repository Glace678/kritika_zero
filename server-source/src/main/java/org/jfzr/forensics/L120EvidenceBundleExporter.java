// 【模块职责】组装取证案件证据节，在封签前执行确定性 PII 脱敏并输出可验签的规范化 JSON 证据包。
// 【上游入口与下游输出】风控/申诉导出入口调用 export；经 L120PiiRedactor 与 L120BundleIntegrity_PR1443 输出封签包。
// 【线程模型与不变量】所有输入记录不可变、无隐式系统时钟；相同输入与模式 100% 产生字节级一致的 JSON。
// 【安全修改指南（供人类与轻量 AI 阅读）】脱敏必须在封签前执行且不得改写 signals/policySnapshot；修改后跑 L120EvidenceBundleExporterTest_PR1443。

package org.jfzr.forensics;

import java.nio.charset.StandardCharsets;
import java.sql.Connection;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import org.jfzr.fairplay.FairPlayEnforcementEngine;
import org.jfzr.fairplay.Signal;

/** Deterministic forensic evidence bundle exporter with pre-sealing PII redaction. */
public final class L120EvidenceBundleExporter {
  public static final String SCHEMA_VERSION = "L120-v1";

  public record SignalEntry(long at, Signal signal) {
    public SignalEntry {
      if (at < 0) {
        throw new IllegalArgumentException("at must be >= 0");
      }
      Objects.requireNonNull(signal, "signal");
    }
  }

  public record BanRecord(
      long id,
      long createdAt,
      long expiresAt,
      String targetType,
      String targetValue,
      String reason,
      String actor,
      boolean active) {}

  public record RmtEdge(
      String fromAccountId,
      long fromCharacterId,
      String toAccountId,
      long toCharacterId,
      long amount,
      long at,
      String note) {}

  public record ClusterMember(
      String accountId, long characterId, String remoteIp, String role) {}

  public record StudioCluster(
      String clusterId, List<String> sharedIps, List<ClusterMember> members, String summary) {
    public StudioCluster {
      clusterId = clusterId == null ? "" : clusterId;
      sharedIps = sharedIps == null ? List.of() : List.copyOf(sharedIps);
      members = members == null ? List.of() : List.copyOf(members);
      summary = summary == null ? "" : summary;
    }
  }

  public record EvidenceCase(
      String caseId,
      long exportedAtEpochMs,
      String subjectAccountId,
      long subjectCharacterId,
      String subjectRemoteIp,
      FairPlayEnforcementEngine.Policy policySnapshot,
      List<SignalEntry> signals,
      List<BanRecord> bans,
      List<RmtEdge> rmtSubgraph,
      StudioCluster studioCluster) {
    public EvidenceCase {
      if (caseId == null || caseId.isBlank()) {
        throw new IllegalArgumentException("caseId must not be blank");
      }
      Objects.requireNonNull(policySnapshot, "policySnapshot");
      signals = signals == null ? List.of() : List.copyOf(signals);
      bans = bans == null ? List.of() : List.copyOf(bans);
      rmtSubgraph = rmtSubgraph == null ? List.of() : List.copyOf(rmtSubgraph);
    }
  }

  public record ExportedBundle(
      String canonicalJson,
      Map<String, Object> bundleMap,
      L120PiiRedactor.RedactionMode redactionMode,
      int redactedFieldCount,
      String chainHash) {}

  public record UnifiedExportResult(
      L120EvidenceBundleModels_PR1444.EvidenceBundle sourceBundle,
      L120BundleIntegrity.SealedBundle sealedBundle,
      L120PiiRedactor.RedactionMode redactionMode,
      int redactedFieldCount) {
    public String canonicalJson() {
      return sealedBundle.canonicalJson();
    }

    public byte[] canonicalBytes() {
      return sealedBundle.canonicalBytes();
    }

    public Map<String, String> sectionHashes() {
      return sealedBundle.sectionHashes();
    }

    public String rootChainHash() {
      return sealedBundle.rootChainHash();
    }

    public String hmacSha256() {
      return sealedBundle.hmacSha256();
    }
  }

  private L120EvidenceBundleExporter() {}

  public static UnifiedExportResult exportUnified(
      Connection readOnlyConnection,
      L120EvidenceBundleModels_PR1444.CaseRequest request,
      L120EvidenceBundleModels_PR1444.ExportInputs inputs,
      long exportedAtMs)
      throws SQLException {
    L120PiiRedactor.RedactionMode mode =
        request != null
                && request.redactionMode() != L120EvidenceBundleModels_PR1444.RedactionMode.NONE
            ? L120PiiRedactor.RedactionMode.APPEAL_REDACTED
            : L120PiiRedactor.RedactionMode.INTERNAL_FULL;
    return exportUnified(readOnlyConnection, request, inputs, exportedAtMs, mode);
  }

  public static UnifiedExportResult exportUnified(
      Connection readOnlyConnection,
      L120EvidenceBundleModels_PR1444.CaseRequest request,
      L120EvidenceBundleModels_PR1444.ExportInputs inputs,
      long exportedAtMs,
      L120PiiRedactor.RedactionMode mode)
      throws SQLException {
    Objects.requireNonNull(request, "request");
    Objects.requireNonNull(mode, "mode");
    L120PiiRedactor.RedactionContext ctx =
        new L120PiiRedactor.RedactionContext(
            request.caseId(),
            request.caseId(),
            request.accountId(),
            request.characterId(),
            mode,
            false);
    return exportUnified(readOnlyConnection, request, inputs, exportedAtMs, ctx);
  }

  public static UnifiedExportResult exportUnified(
      Connection readOnlyConnection,
      L120EvidenceBundleModels_PR1444.CaseRequest request,
      L120EvidenceBundleModels_PR1444.ExportInputs inputs,
      long exportedAtMs,
      L120PiiRedactor.RedactionContext redactionContext)
      throws SQLException {
    Objects.requireNonNull(readOnlyConnection, "readOnlyConnection");
    Objects.requireNonNull(request, "request");
    L120PiiRedactor.RedactionContext effectiveCtx =
        redactionContext != null
            ? redactionContext
            : L120PiiRedactor.RedactionContext.internalFull(
                request.caseId(), request.accountId(), request.characterId());

    L120EvidenceBundleModels_PR1444.EvidenceBundle sourceBundle =
        L120EvidenceBundleExporter_PR1444.export(readOnlyConnection, request, inputs, exportedAtMs);
    Map<String, Object> rawSections =
        L120EvidenceBundleCodec_PR1444.toCanonicalPayloadMap(sourceBundle);
    L120PiiRedactor.RedactionResult redaction = L120PiiRedactor.redact(rawSections, effectiveCtx);

    Map<String, Object> sealedInput = new LinkedHashMap<>(redaction.redactedSections());
    @SuppressWarnings("unchecked")
    Map<String, Object> metaCopy =
        new LinkedHashMap<>((Map<String, Object>) sealedInput.get("meta"));
    metaCopy.put("piiRedactionMode", redaction.mode().name());
    metaCopy.put("redactedFieldCount", redaction.redactedFieldCount());
    sealedInput.put("meta", metaCopy);

    L120BundleIntegrity.SealedBundle sealed =
        L120BundleIntegrity.sealBundle(sealedInput, request.hmacKey());
    return new UnifiedExportResult(
        sourceBundle, sealed, redaction.mode(), redaction.redactedFieldCount());
  }

  public static L120EvidenceBundleModels_WT6.VerificationReport verifyAndReplay(
      String bundleJson, String hmacKey, FairPlayEnforcementEngine.Policy baselinePolicy) {
    byte[] keyBytes =
        (hmacKey == null || hmacKey.isEmpty()) ? null : hmacKey.getBytes(StandardCharsets.UTF_8);
    return L120EvidenceBundleVerifier.verifyAndReplay(bundleJson, keyBytes, baselinePolicy);
  }

  public static String exportJson(
      EvidenceCase evidenceCase, L120PiiRedactor.RedactionMode mode) {
    return export(evidenceCase, mode).canonicalJson();
  }

  public static ExportedBundle export(
      EvidenceCase evidenceCase, L120PiiRedactor.RedactionMode mode) {
    Objects.requireNonNull(evidenceCase, "evidenceCase");
    Objects.requireNonNull(mode, "mode");
    L120PiiRedactor.RedactionContext ctx =
        new L120PiiRedactor.RedactionContext(
            evidenceCase.caseId(),
            evidenceCase.caseId(),
            evidenceCase.subjectAccountId(),
            evidenceCase.subjectCharacterId(),
            mode,
            false);
    return export(evidenceCase, ctx);
  }

  public static ExportedBundle export(
      EvidenceCase evidenceCase, L120PiiRedactor.RedactionContext context) {
    Objects.requireNonNull(evidenceCase, "evidenceCase");
    Objects.requireNonNull(context, "context");

    Map<String, Object> rawSections = buildRawSections(evidenceCase);
    L120PiiRedactor.RedactionResult redaction = L120PiiRedactor.redact(rawSections, context);

    Map<String, Object> sections = new LinkedHashMap<>();
    sections.put(
        "meta",
        buildMetaSection(evidenceCase, redaction.mode(), redaction.redactedFieldCount()));
    sections.putAll(redaction.redactedSections());

    Map<String, Object> sealed = L120BundleIntegrity_PR1443.seal(sections);
    String canonicalJson = L120CanonicalJson_PR1443.toJson(sealed);
    @SuppressWarnings("unchecked")
    Map<String, Object> integrity =
        (Map<String, Object>) sealed.get(L120BundleIntegrity_PR1443.INTEGRITY_SECTION);
    String chainHash = String.valueOf(integrity.get("chainHash"));

    return new ExportedBundle(
        canonicalJson, sealed, redaction.mode(), redaction.redactedFieldCount(), chainHash);
  }

  private static Map<String, Object> buildMetaSection(
      EvidenceCase evidenceCase,
      L120PiiRedactor.RedactionMode mode,
      int redactedFieldCount) {
    Map<String, Object> meta = new LinkedHashMap<>();
    meta.put("schemaVersion", SCHEMA_VERSION);
    meta.put("caseId", evidenceCase.caseId());
    meta.put("exportedAtEpochMs", evidenceCase.exportedAtEpochMs());
    meta.put("redactionMode", mode.name());
    meta.put("redactedFieldCount", redactedFieldCount);
    return meta;
  }

  private static Map<String, Object> buildRawSections(EvidenceCase evidenceCase) {
    Map<String, Object> sections = new LinkedHashMap<>();
    sections.put("subject", buildSubjectSection(evidenceCase));
    sections.put("policySnapshot", buildPolicySection(evidenceCase.policySnapshot()));
    sections.put("signals", buildSignalsSection(evidenceCase.signals()));
    sections.put("verdict", buildVerdictSection(evidenceCase));
    sections.put("bans", buildBansSection(evidenceCase.bans()));
    sections.put("rmtSubgraph", buildRmtSection(evidenceCase.rmtSubgraph()));
    sections.put("studioCluster", buildStudioClusterSection(evidenceCase.studioCluster()));
    return sections;
  }

  private static Map<String, Object> buildSubjectSection(EvidenceCase evidenceCase) {
    Map<String, Object> subject = new LinkedHashMap<>();
    subject.put(
        "subjectAccountId",
        evidenceCase.subjectAccountId() == null ? "" : evidenceCase.subjectAccountId());
    subject.put("subjectCharacterId", evidenceCase.subjectCharacterId());
    subject.put(
        "remoteIp", evidenceCase.subjectRemoteIp() == null ? "" : evidenceCase.subjectRemoteIp());
    return subject;
  }

  private static Map<String, Object> buildPolicySection(FairPlayEnforcementEngine.Policy policy) {
    Map<String, Object> map = new LinkedHashMap<>();
    map.put("watch", policy.watch());
    map.put("correct", policy.correct());
    map.put("quarantine", policy.quarantine());
    map.put("suspend", policy.suspend());
    map.put("halfLifeMs", policy.halfLifeMs());
    map.put("windowMs", policy.windowMs());
    map.put("quarantineViolationCap", policy.quarantineViolationCap());
    map.put("suspendViolationCap", policy.suspendViolationCap());
    return map;
  }

  private static List<Map<String, Object>> buildSignalsSection(List<SignalEntry> signals) {
    List<Map<String, Object>> list = new ArrayList<>(signals.size());
    for (SignalEntry entry : signals) {
      Signal sig = entry.signal();
      Map<String, Object> map = new LinkedHashMap<>();
      map.put("at", entry.at());
      map.put("kind", sig.kind().name());
      map.put("weight", sig.weight());
      map.put("observed", sig.observed());
      map.put("allowed", sig.allowed());
      map.put("hard", sig.hard());
      list.add(map);
    }
    return list;
  }

  private static Map<String, Object> buildVerdictSection(EvidenceCase evidenceCase) {
    FairPlayEnforcementEngine engine =
        new FairPlayEnforcementEngine(evidenceCase.policySnapshot());
    long owner = evidenceCase.subjectCharacterId() > 0 ? evidenceCase.subjectCharacterId() : 1L;
    double finalScore = 0.0;
    FairPlayEnforcementEngine.Grade finalGrade = FairPlayEnforcementEngine.Grade.PASS;
    for (SignalEntry entry : evidenceCase.signals()) {
      FairPlayEnforcementEngine.Decision decision =
          engine.assessMonotonic(owner, entry.at(), entry.signal());
      finalScore = decision.score();
      finalGrade = decision.grade();
    }
    Map<String, Object> verdict = new LinkedHashMap<>();
    verdict.put("finalScore", finalScore);
    verdict.put("finalGrade", finalGrade.name());
    verdict.put("signalCount", evidenceCase.signals().size());
    return verdict;
  }

  private static List<Map<String, Object>> buildBansSection(List<BanRecord> bans) {
    List<Map<String, Object>> list = new ArrayList<>(bans.size());
    for (BanRecord ban : bans) {
      Map<String, Object> map = new LinkedHashMap<>();
      map.put("id", ban.id());
      map.put("created_at", ban.createdAt());
      map.put("expires_at", ban.expiresAt());
      map.put("target_type", ban.targetType() == null ? "" : ban.targetType());
      map.put("target_value", ban.targetValue() == null ? "" : ban.targetValue());
      map.put("reason", ban.reason() == null ? "" : ban.reason());
      map.put("actor", ban.actor() == null ? "" : ban.actor());
      map.put("active", ban.active());
      list.add(map);
    }
    return list;
  }

  private static List<Map<String, Object>> buildRmtSection(List<RmtEdge> edges) {
    List<Map<String, Object>> list = new ArrayList<>(edges.size());
    for (RmtEdge edge : edges) {
      Map<String, Object> map = new LinkedHashMap<>();
      map.put("fromAccountId", edge.fromAccountId() == null ? "" : edge.fromAccountId());
      map.put("fromCharacterId", edge.fromCharacterId());
      map.put("toAccountId", edge.toAccountId() == null ? "" : edge.toAccountId());
      map.put("toCharacterId", edge.toCharacterId());
      map.put("amount", edge.amount());
      map.put("at", edge.at());
      map.put("note", edge.note() == null ? "" : edge.note());
      list.add(map);
    }
    return list;
  }

  private static Map<String, Object> buildStudioClusterSection(StudioCluster cluster) {
    Map<String, Object> map = new LinkedHashMap<>();
    if (cluster == null) {
      map.put("clusterId", "");
      map.put("sharedIps", List.of());
      map.put("members", List.of());
      map.put("summary", "");
      return map;
    }
    List<Map<String, Object>> members = new ArrayList<>(cluster.members().size());
    for (ClusterMember member : cluster.members()) {
      Map<String, Object> m = new LinkedHashMap<>();
      m.put("accountId", member.accountId() == null ? "" : member.accountId());
      m.put("characterId", member.characterId());
      m.put("remoteIp", member.remoteIp() == null ? "" : member.remoteIp());
      m.put("role", member.role() == null ? "" : member.role());
      members.add(m);
    }
    map.put("clusterId", cluster.clusterId());
    map.put("sharedIps", new ArrayList<>(cluster.sharedIps()));
    map.put("members", members);
    map.put("summary", cluster.summary());
    return map;
  }
}
