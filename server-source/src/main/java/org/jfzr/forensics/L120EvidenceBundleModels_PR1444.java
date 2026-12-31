// 【模块职责】定义 L120 案件取证证据包的不可变 Record 契约模型及 L116–L119 扩展结构。
// 【上游入口与下游输出】L120EvidenceBundleExporter_PR1444 构造并导出 EvidenceBundle；审计与申诉核验消费只读模型与规范化 Map。
// 【线程模型与不变量】所有 Record 与集合字段均不可变且无副作用；hmacKey 禁止出现在 toString 与导出摘要载荷中。
// 【安全修改指南（供人类与轻量 AI 阅读）】保持 7 个标准证据节与 L116–L119 占位字段稳定；改后运行 L120EvidenceBundleExporter_PR1444Test。

package org.jfzr.forensics;

import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import org.jfzr.data.Database;
import org.jfzr.fairplay.FairPlayEnforcementEngine;
import org.jfzr.fairplay.telemetry.ReviewFamily;
import org.jfzr.fairplay.telemetry.SequentialMonitor;

/** Immutable contract models for L120 read-only multi-source forensic evidence bundles. */
public final class L120EvidenceBundleModels_PR1444 {
  public static final String SCHEMA_VERSION = "L120.v1";
  public static final int DEFAULT_MAX_ROWS = 10_000;
  public static final int MAX_ALLOWED_ROWS = 1_000_000;

  public static final String ENGINE_L116_RMT_GRAPH = "L116_RMT_GRAPH";
  public static final String ENGINE_L117_KINEMATICS = "L117_KINEMATICS";
  public static final String ENGINE_L118_DUNGEON_STATS = "L118_DUNGEON_STATS";
  public static final String ENGINE_L119_STUDIO_CLUSTER = "L119_STUDIO_CLUSTER";

  private L120EvidenceBundleModels_PR1444() {}

  public enum RedactionMode {
    NONE,
    MASKED,
    HASHED
  }

  public record CaseRequest(
      String caseId,
      String accountId,
      long characterId,
      long windowStartMs,
      long windowEndMs,
      RedactionMode redactionMode,
      String hmacKey,
      int maxRows) {
    public CaseRequest(
        String caseId,
        String accountId,
        long characterId,
        long windowStartMs,
        long windowEndMs,
        RedactionMode redactionMode,
        String hmacKey) {
      this(
          caseId,
          accountId,
          characterId,
          windowStartMs,
          windowEndMs,
          redactionMode,
          hmacKey,
          DEFAULT_MAX_ROWS);
    }

    public CaseRequest {
      if (caseId == null || caseId.isBlank()) {
        throw new IllegalArgumentException("caseId must not be blank");
      }
      caseId = caseId.trim();
      accountId = accountId == null ? "" : accountId.trim();
      if (characterId < 0L) {
        throw new IllegalArgumentException("characterId must be non-negative");
      }
      if (accountId.isEmpty() && characterId == 0L) {
        throw new IllegalArgumentException("accountId or characterId is required");
      }
      if (windowStartMs < 0L || windowEndMs < windowStartMs) {
        throw new IllegalArgumentException("invalid time window");
      }
      Objects.requireNonNull(redactionMode, "redactionMode");
      hmacKey = hmacKey == null ? "" : hmacKey;
      if (maxRows < 1 || maxRows > MAX_ALLOWED_ROWS) {
        throw new IllegalArgumentException("maxRows out of range");
      }
    }

    public boolean hasHmacKey() {
      return !hmacKey.isEmpty();
    }

    @Override
    public String toString() {
      return "CaseRequest[caseId=" + caseId
          + ", accountId=" + accountId
          + ", characterId=" + characterId
          + ", windowStartMs=" + windowStartMs
          + ", windowEndMs=" + windowEndMs
          + ", redactionMode=" + redactionMode
          + ", hmacKeyPresent=" + hasHmacKey()
          + ", maxRows=" + maxRows + "]";
    }
  }

  public record ExtensionSlice(
      String engineId,
      boolean present,
      long capturedAtMs,
      String summary,
      Map<String, Object> metrics,
      List<Map<String, Object>> findings) {
    public ExtensionSlice {
      if (engineId == null || engineId.isBlank()) {
        throw new IllegalArgumentException("engineId must not be blank");
      }
      engineId = engineId.trim();
      if (capturedAtMs < 0L) {
        throw new IllegalArgumentException("capturedAtMs must be non-negative");
      }
      summary = summary == null ? "" : summary;
      metrics = immutableMap(metrics);
      findings = immutableFindingList(findings);
    }

    public static ExtensionSlice absent(String engineId) {
      return new ExtensionSlice(engineId, false, 0L, "", Map.of(), List.of());
    }

    public static ExtensionSlice present(
        String engineId,
        long capturedAtMs,
        String summary,
        Map<String, Object> metrics,
        List<Map<String, Object>> findings) {
      return new ExtensionSlice(engineId, true, capturedAtMs, summary, metrics, findings);
    }
  }

  public record ForensicsExtensionsInput(
      ExtensionSlice l116RmtGraph,
      ExtensionSlice l117Kinematics,
      ExtensionSlice l118DungeonStats,
      ExtensionSlice l119StudioCluster) {
    public static ForensicsExtensionsInput empty() {
      return new ForensicsExtensionsInput(null, null, null, null);
    }

    public ForensicsExtensionsSection resolve() {
      return new ForensicsExtensionsSection(
          resolveSlice(l116RmtGraph, ENGINE_L116_RMT_GRAPH),
          resolveSlice(l117Kinematics, ENGINE_L117_KINEMATICS),
          resolveSlice(l118DungeonStats, ENGINE_L118_DUNGEON_STATS),
          resolveSlice(l119StudioCluster, ENGINE_L119_STUDIO_CLUSTER));
    }

    private static ExtensionSlice resolveSlice(ExtensionSlice slice, String expectedEngineId) {
      if (slice == null) {
        return ExtensionSlice.absent(expectedEngineId);
      }
      if (!expectedEngineId.equals(slice.engineId())) {
        throw new IllegalArgumentException(
            "expected engineId " + expectedEngineId + " but got " + slice.engineId());
      }
      return slice;
    }
  }

  public record ExportInputs(
      Database sessionDb,
      FairPlayEnforcementEngine.Policy policy,
      List<SequentialMonitor> anonymousStreams,
      ForensicsExtensionsInput extensions) {
    public ExportInputs {
      anonymousStreams = anonymousStreams == null ? List.of() : List.copyOf(anonymousStreams);
      extensions = extensions == null ? ForensicsExtensionsInput.empty() : extensions;
    }

    public static ExportInputs empty() {
      return new ExportInputs(null, null, List.of(), ForensicsExtensionsInput.empty());
    }
  }

  public record BundleMeta(
      String schemaVersion,
      String caseId,
      String accountId,
      long characterId,
      long windowStartMs,
      long windowEndMs,
      long exportedAtMs,
      RedactionMode redactionMode,
      boolean evidenceTablePresent,
      boolean bansTablePresent,
      int maxRows,
      String bundleDigestSha256,
      String hmacSha256) {}

  public record SignalRecord(
      long id,
      long atMs,
      long owner,
      String category,
      double score,
      String verdict,
      String detail,
      String previous,
      String digest) {}

  public record SignalSection(
      boolean tablePresent, boolean truncated, int maxRows, List<SignalRecord> items) {
    public SignalSection {
      items = items == null ? List.of() : List.copyOf(items);
    }
  }

  public record PolicySnapshot(
      double watch,
      double correct,
      double quarantine,
      double suspend,
      double halfLifeMs,
      long windowMs,
      int quarantineViolationCap,
      int suspendViolationCap,
      String source) {
    public static PolicySnapshot from(FairPlayEnforcementEngine.Policy policy, String source) {
      Objects.requireNonNull(policy, "policy");
      return new PolicySnapshot(
          policy.watch(),
          policy.correct(),
          policy.quarantine(),
          policy.suspend(),
          policy.halfLifeMs(),
          policy.windowMs(),
          policy.quarantineViolationCap(),
          policy.suspendViolationCap(),
          source == null ? "unknown" : source);
    }
  }

  public record BanRecord(
      long id,
      long createdAtSec,
      long createdAtMs,
      long expiresAtSec,
      long expiresAtMs,
      Long unbannedAtSec,
      Long unbannedAtMs,
      String targetType,
      String targetValue,
      String reason,
      String actor,
      boolean active,
      String unbannedBy) {}

  public record BanSection(
      boolean tablePresent, boolean truncated, int maxRows, List<BanRecord> items) {
    public BanSection {
      items = items == null ? List.of() : List.copyOf(items);
    }
  }

  public record SessionObservationRecord(
      long id,
      long atMs,
      long owner,
      String category,
      double observed,
      double allowance,
      String verdict,
      double score,
      String digest) {}

  public record SessionSummarySection(
      boolean available,
      long revision,
      int totalInMemory,
      boolean truncated,
      List<SessionObservationRecord> observations) {
    public SessionSummarySection {
      observations = observations == null ? List.of() : List.copyOf(observations);
    }

    public static SessionSummarySection unavailable() {
      return new SessionSummarySection(false, 0L, 0, false, List.of());
    }
  }

  public record TelemetryReviewSection(
      boolean present,
      boolean isolatedFromEnforcement,
      int streams,
      int tested,
      int observed,
      int bh,
      int by,
      int reviewStreams) {
    public static TelemetryReviewSection absent() {
      return new TelemetryReviewSection(false, true, 0, 0, 0, 0, 0, 0);
    }

    public static TelemetryReviewSection fromReport(ReviewFamily.Report report) {
      Objects.requireNonNull(report, "report");
      return new TelemetryReviewSection(
          true,
          true,
          report.streams(),
          report.tested(),
          report.observed(),
          report.bh(),
          report.by(),
          report.reviewStreams());
    }
  }

  public record ForensicsExtensionsSection(
      ExtensionSlice l116RmtGraph,
      ExtensionSlice l117Kinematics,
      ExtensionSlice l118DungeonStats,
      ExtensionSlice l119StudioCluster) {
    public ForensicsExtensionsSection {
      Objects.requireNonNull(l116RmtGraph, "l116RmtGraph");
      Objects.requireNonNull(l117Kinematics, "l117Kinematics");
      Objects.requireNonNull(l118DungeonStats, "l118DungeonStats");
      Objects.requireNonNull(l119StudioCluster, "l119StudioCluster");
    }
  }

  public record EvidenceBundle(
      BundleMeta meta,
      SignalSection signals,
      PolicySnapshot policySnapshot,
      BanSection bans,
      SessionSummarySection sessionSummary,
      TelemetryReviewSection telemetryReview,
      ForensicsExtensionsSection forensicsExtensions) {
    public EvidenceBundle {
      Objects.requireNonNull(meta, "meta");
      Objects.requireNonNull(signals, "signals");
      Objects.requireNonNull(policySnapshot, "policySnapshot");
      Objects.requireNonNull(bans, "bans");
      Objects.requireNonNull(sessionSummary, "sessionSummary");
      Objects.requireNonNull(telemetryReview, "telemetryReview");
      Objects.requireNonNull(forensicsExtensions, "forensicsExtensions");
    }

    public Map<String, Object> toCanonicalPayloadMap() {
      return L120EvidenceBundleCodec_PR1444.toCanonicalPayloadMap(this);
    }

    public Map<String, Object> toCanonicalMap() {
      return L120EvidenceBundleCodec_PR1444.toCanonicalMap(this);
    }
  }

  private static Map<String, Object> immutableMap(Map<String, Object> raw) {
    if (raw == null || raw.isEmpty()) {
      return Map.of();
    }
    return Collections.unmodifiableMap(new LinkedHashMap<>(raw));
  }

  private static List<Map<String, Object>> immutableFindingList(List<Map<String, Object>> raw) {
    if (raw == null || raw.isEmpty()) {
      return List.of();
    }
    List<Map<String, Object>> copy = new ArrayList<>(raw.size());
    for (Map<String, Object> item : raw) {
      copy.add(immutableMap(item));
    }
    return Collections.unmodifiableList(copy);
  }
}
