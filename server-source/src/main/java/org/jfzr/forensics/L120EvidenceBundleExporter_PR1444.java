// 【模块职责】只读聚合 FairPlay 证据表、封禁表、会话摘要、遥测复核及 L116–L119 扩展切片。
// 【上游入口与下游输出】接收只读 SQLite Connection、CaseRequest 与 ExportInputs，输出不可变 EvidenceBundle 与规范 JSON。
// 【线程模型与不变量】无状态纯只读；仅执行参数化 SELECT，绝不执行 DDL/DML，绝不将 ReviewFamily.Report 计入评分或封禁。
// 【安全修改指南（供人类与轻量 AI 阅读）】保留 sqlite_master 预检与秒转毫秒边界；修改后运行 L120EvidenceBundleExporter_PR1444Test。

package org.jfzr.forensics;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import org.jfzr.admin.AdminSupport;
import org.jfzr.data.Database;
import org.jfzr.fairplay.FairPlayEnforcementEngine;
import org.jfzr.fairplay.SessionObservations;
import org.jfzr.fairplay.telemetry.ReviewFamily;
import org.jfzr.fairplay.telemetry.SequentialMonitor;
import org.jfzr.forensics.L120EvidenceBundleModels_PR1444.*;

/**
 * Zero-mutation, read-only multi-source forensic evidence bundle exporter for L120 appeals and
 * audits.
 */
public final class L120EvidenceBundleExporter_PR1444 {
  private static final String TABLE_EXISTS_SQL =
      "SELECT COUNT(*) FROM sqlite_master WHERE type='table' AND name=?";
  private static final String TABLE_EVIDENCE = "p9_fairplay_evidence";
  private static final String TABLE_BANS = "p9_fairplay_bans";
  private static final String SELECT_SIGNALS_SQL =
      "SELECT id, at, owner, category, score, verdict, detail, previous, digest "
          + "FROM p9_fairplay_evidence "
          + "WHERE owner = ? AND at >= ? AND at <= ? "
          + "ORDER BY at ASC, id ASC LIMIT ?";
  private static final String SELECT_BANS_BOTH_SQL =
      "SELECT id, created_at, expires_at, target_type, target_value, reason, actor, active, "
          + "unbanned_at, unbanned_by FROM p9_fairplay_bans "
          + "WHERE created_at >= ? AND created_at <= ? "
          + "AND ((target_type = 'ACCOUNT' AND LOWER(target_value) = ?) "
          + "OR (target_type = 'CHARACTER' AND target_value = ?)) "
          + "ORDER BY created_at ASC, id ASC LIMIT ?";
  private static final String SELECT_BANS_ACCOUNT_SQL =
      "SELECT id, created_at, expires_at, target_type, target_value, reason, actor, active, "
          + "unbanned_at, unbanned_by FROM p9_fairplay_bans "
          + "WHERE created_at >= ? AND created_at <= ? "
          + "AND target_type = 'ACCOUNT' AND LOWER(target_value) = ? "
          + "ORDER BY created_at ASC, id ASC LIMIT ?";
  private static final String SELECT_BANS_CHARACTER_SQL =
      "SELECT id, created_at, expires_at, target_type, target_value, reason, actor, active, "
          + "unbanned_at, unbanned_by FROM p9_fairplay_bans "
          + "WHERE created_at >= ? AND created_at <= ? "
          + "AND target_type = 'CHARACTER' AND target_value = ? "
          + "ORDER BY created_at ASC, id ASC LIMIT ?";

  private L120EvidenceBundleExporter_PR1444() {}

  public static EvidenceBundle export(Connection readOnlyConnection, CaseRequest request)
      throws SQLException {
    return export(readOnlyConnection, request, ExportInputs.empty(), System.currentTimeMillis());
  }

  public static EvidenceBundle export(
      Connection readOnlyConnection, CaseRequest request, ExportInputs inputs) throws SQLException {
    return export(readOnlyConnection, request, inputs, System.currentTimeMillis());
  }

  public static EvidenceBundle export(
      Connection readOnlyConnection, CaseRequest request, ExportInputs inputs, long exportedAtMs)
      throws SQLException {
    Objects.requireNonNull(readOnlyConnection, "readOnlyConnection");
    Objects.requireNonNull(request, "request");
    ExportInputs safeInputs = inputs == null ? ExportInputs.empty() : inputs;
    if (exportedAtMs < 0L) {
      throw new IllegalArgumentException("exportedAtMs must be non-negative");
    }

    boolean evidencePresent = tableExists(readOnlyConnection, TABLE_EVIDENCE);
    boolean bansPresent = tableExists(readOnlyConnection, TABLE_BANS);
    SignalSection signals = querySignals(readOnlyConnection, request, evidencePresent);
    BanSection bans = queryBans(readOnlyConnection, request, bansPresent);
    PolicySnapshot policySnapshot = resolvePolicy(safeInputs.policy());
    SessionSummarySection sessionSummary = collectSessionSummary(safeInputs.sessionDb(), request);
    TelemetryReviewSection telemetryReview =
        collectTelemetryReview(safeInputs.anonymousStreams());
    ForensicsExtensionsSection extensions = safeInputs.extensions().resolve();

    BundleMeta unsignedMeta =
        new BundleMeta(
            L120EvidenceBundleModels_PR1444.SCHEMA_VERSION,
            request.caseId(),
            L120EvidenceBundleCodec_PR1444.redactValue(
                request.accountId(), request.redactionMode(), request.hmacKey()),
            request.characterId(),
            request.windowStartMs(),
            request.windowEndMs(),
            exportedAtMs,
            request.redactionMode(),
            evidencePresent,
            bansPresent,
            request.maxRows(),
            "",
            "");
    EvidenceBundle unsignedBundle =
        new EvidenceBundle(
            unsignedMeta,
            signals,
            policySnapshot,
            bans,
            sessionSummary,
            telemetryReview,
            extensions);
    return L120EvidenceBundleCodec_PR1444.signBundle(unsignedBundle, request.hmacKey());
  }

  public static String toJson(EvidenceBundle bundle) {
    return L120EvidenceBundleCodec_PR1444.toJson(bundle);
  }

  public static boolean verifyIntegrity(EvidenceBundle bundle, String hmacKey) {
    return L120EvidenceBundleCodec_PR1444.verifyIntegrity(bundle, hmacKey);
  }

  private static boolean tableExists(Connection connection, String tableName) throws SQLException {
    return AdminSupport.scalar(connection, TABLE_EXISTS_SQL, tableName) > 0L;
  }

  private static SignalSection querySignals(
      Connection connection, CaseRequest request, boolean tablePresent) throws SQLException {
    if (!tablePresent || request.characterId() <= 0L) {
      return new SignalSection(tablePresent, false, request.maxRows(), List.of());
    }
    int fetchLimit = request.maxRows() + 1;
    List<SignalRecord> records = new ArrayList<>();
    try (PreparedStatement stmt = connection.prepareStatement(SELECT_SIGNALS_SQL)) {
      stmt.setLong(1, request.characterId());
      stmt.setLong(2, request.windowStartMs());
      stmt.setLong(3, request.windowEndMs());
      stmt.setInt(4, fetchLimit);
      try (ResultSet rs = stmt.executeQuery()) {
        while (rs.next()) {
          records.add(readSignalRow(rs));
        }
      }
    }
    boolean truncated = records.size() > request.maxRows();
    if (truncated) {
      records = records.subList(0, request.maxRows());
    }
    return new SignalSection(true, truncated, request.maxRows(), records);
  }

  private static SignalRecord readSignalRow(ResultSet rs) throws SQLException {
    return new SignalRecord(
        rs.getLong(1),
        rs.getLong(2),
        rs.getLong(3),
        nonNull(rs.getString(4)),
        rs.getDouble(5),
        nonNull(rs.getString(6)),
        nonNull(rs.getString(7)),
        nonNull(rs.getString(8)),
        nonNull(rs.getString(9)));
  }

  private static BanSection queryBans(
      Connection connection, CaseRequest request, boolean tablePresent) throws SQLException {
    if (!tablePresent) {
      return new BanSection(false, false, request.maxRows(), List.of());
    }
    long minSec = Math.ceilDiv(request.windowStartMs(), 1000L);
    long maxSec = Math.floorDiv(request.windowEndMs(), 1000L);
    if (minSec > maxSec) {
      return new BanSection(true, false, request.maxRows(), List.of());
    }
    List<BanRecord> records = fetchBanRows(connection, request, minSec, maxSec);
    boolean truncated = records.size() > request.maxRows();
    if (truncated) {
      records = records.subList(0, request.maxRows());
    }
    return new BanSection(true, truncated, request.maxRows(), records);
  }

  private static List<BanRecord> fetchBanRows(
      Connection connection, CaseRequest request, long minSec, long maxSec) throws SQLException {
    boolean hasAccount = !request.accountId().isEmpty();
    boolean hasCharacter = request.characterId() > 0L;
    String sql = selectBanSql(hasAccount, hasCharacter);
    int fetchLimit = request.maxRows() + 1;
    List<BanRecord> records = new ArrayList<>();
    try (PreparedStatement stmt = connection.prepareStatement(sql)) {
      bindBanParams(stmt, request, minSec, maxSec, fetchLimit, hasAccount, hasCharacter);
      try (ResultSet rs = stmt.executeQuery()) {
        while (rs.next()) {
          records.add(readBanRow(rs, request.redactionMode(), request.hmacKey()));
        }
      }
    }
    return records;
  }

  private static String selectBanSql(boolean hasAccount, boolean hasCharacter) {
    if (hasAccount && hasCharacter) {
      return SELECT_BANS_BOTH_SQL;
    }
    return hasAccount ? SELECT_BANS_ACCOUNT_SQL : SELECT_BANS_CHARACTER_SQL;
  }

  private static void bindBanParams(
      PreparedStatement stmt,
      CaseRequest request,
      long minSec,
      long maxSec,
      int fetchLimit,
      boolean hasAccount,
      boolean hasCharacter)
      throws SQLException {
    int idx = 1;
    stmt.setLong(idx++, minSec);
    stmt.setLong(idx++, maxSec);
    if (hasAccount) {
      stmt.setString(idx++, request.accountId().toLowerCase(Locale.ROOT));
    }
    if (hasCharacter) {
      stmt.setString(idx++, Long.toString(request.characterId()));
    }
    stmt.setInt(idx, fetchLimit);
  }

  private static BanRecord readBanRow(
      ResultSet rs, RedactionMode redactionMode, String hmacKey) throws SQLException {
    long createdAtSec = rs.getLong(2);
    long expiresAtSec = rs.getLong(3);
    String targetType = nonNull(rs.getString(4));
    String rawTarget = nonNull(rs.getString(5));
    String displayTarget =
        "ACCOUNT".equalsIgnoreCase(targetType)
            ? L120EvidenceBundleCodec_PR1444.redactValue(rawTarget, redactionMode, hmacKey)
            : rawTarget;
    Long unbannedAtSec = nullableLong(rs.getObject(9));
    Long unbannedAtMs = unbannedAtSec == null ? null : Math.multiplyExact(unbannedAtSec, 1000L);
    return new BanRecord(
        rs.getLong(1),
        createdAtSec,
        Math.multiplyExact(createdAtSec, 1000L),
        expiresAtSec,
        expiresAtSec == 0L ? 0L : Math.multiplyExact(expiresAtSec, 1000L),
        unbannedAtSec,
        unbannedAtMs,
        targetType,
        displayTarget,
        nonNull(rs.getString(6)),
        nonNull(rs.getString(7)),
        rs.getInt(8) != 0,
        rs.getString(10));
  }

  private static PolicySnapshot resolvePolicy(FairPlayEnforcementEngine.Policy provided) {
    if (provided != null) {
      return PolicySnapshot.from(provided, "provided");
    }
    return PolicySnapshot.from(FairPlayEnforcementEngine.Policy.standard(), "standard_default");
  }

  private static SessionSummarySection collectSessionSummary(Database db, CaseRequest request) {
    if (db == null) {
      return SessionSummarySection.unavailable();
    }
    long revision = SessionObservations.revision(db);
    List<Map<String, Object>> liveRows = SessionObservations.list(db);
    if (request.characterId() <= 0L || liveRows.isEmpty()) {
      return new SessionSummarySection(true, revision, liveRows.size(), false, List.of());
    }
    List<SessionObservationRecord> matched = new ArrayList<>();
    boolean truncated = false;
    for (Map<String, Object> row : liveRows) {
      long owner = asLong(row.get("owner"));
      long atMs = asLong(row.get("at"));
      if (owner != request.characterId()
          || atMs < request.windowStartMs()
          || atMs > request.windowEndMs()) {
        continue;
      }
      if (matched.size() >= request.maxRows()) {
        truncated = true;
        break;
      }
      matched.add(toSessionObservationRecord(row, owner, atMs));
    }
    return new SessionSummarySection(true, revision, liveRows.size(), truncated, matched);
  }

  private static SessionObservationRecord toSessionObservationRecord(
      Map<String, Object> row, long owner, long atMs) {
    return new SessionObservationRecord(
        asLong(row.get("id")),
        atMs,
        owner,
        String.valueOf(row.get("category")),
        asDouble(row.get("observed")),
        asDouble(row.get("allowance")),
        String.valueOf(row.get("verdict")),
        asDouble(row.get("score")),
        nonNull(row.get("digest") == null ? null : row.get("digest").toString()));
  }

  private static TelemetryReviewSection collectTelemetryReview(
      List<SequentialMonitor> anonymousStreams) {
    if (anonymousStreams == null || anonymousStreams.isEmpty()) {
      return TelemetryReviewSection.absent();
    }
    ReviewFamily.Report report = FairPlayEnforcementEngine.reviewTelemetry(anonymousStreams);
    return TelemetryReviewSection.fromReport(report);
  }

  private static Long nullableLong(Object raw) {
    if (raw == null) {
      return null;
    }
    return ((Number) raw).longValue();
  }

  private static long asLong(Object raw) {
    return raw instanceof Number num ? num.longValue() : 0L;
  }

  private static double asDouble(Object raw) {
    return raw instanceof Number num ? num.doubleValue() : 0.0;
  }

  private static String nonNull(String text) {
    return text == null ? "" : text;
  }
}
