// 【模块职责】将公平性裁决序列或历史 p9_fairplay_evidence 记录导出为带哈希链与可选 HMAC 的 L120 证据包。
// 【上游入口与下游输出】申诉复盘与取证调用导出/核验入口；输出规范化 JSON 证据包或核验报告，零副作用。
// 【线程模型与不变量】所有方法无状态；导出时完整固化权重与策略快照，历史缺权重记录显式标记 INFERRED_FROM_DB。
// 【安全修改指南（供人类与轻量 AI 阅读）】不修改 FairPlayEnforcementEngine 或建表语句；改动后运行 L120EvidenceBundleExporter_WT6Test。

package org.jfzr.forensics;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import org.jfzr.fairplay.FairPlayEnforcementEngine;
import org.jfzr.fairplay.FairPlayEnforcementEngine.Decision;
import org.jfzr.fairplay.FairPlayEnforcementEngine.Grade;
import org.jfzr.fairplay.FairPlayEnforcementEngine.Policy;
import org.jfzr.fairplay.Signal;
import org.jfzr.forensics.L120EvidenceBundleModels_WT6.BundleHeader;
import org.jfzr.forensics.L120EvidenceBundleModels_WT6.CrossEvidenceItem;
import org.jfzr.forensics.L120EvidenceBundleModels_WT6.PolicySnapshot;
import org.jfzr.forensics.L120EvidenceBundleModels_WT6.PolicySource;
import org.jfzr.forensics.L120EvidenceBundleModels_WT6.SignalEvidenceRecord;
import org.jfzr.forensics.L120EvidenceBundleModels_WT6.VerificationReport;
import org.jfzr.forensics.L120EvidenceBundleModels_WT6.WeightRange;
import org.jfzr.forensics.L120EvidenceBundleModels_WT6.WeightSource;

/** L120 证据包导出器及离线重放核验便捷入口。 */
public final class L120EvidenceBundleExporter_WT6 {
  static final String SECTION_HEADER = "header";
  static final String SECTION_POLICY = "policySnapshot";
  static final String SECTION_SIGNALS = "signals";
  static final String SECTION_CROSS = "crossEvidence";
  static final String SECTION_INTEGRITY = "integrity";

  private L120EvidenceBundleExporter_WT6() {}

  /** 从运行期内存 Decision 列表导出证据包（无 HMAC）。 */
  public static String exportFromDecisions(
      String caseId,
      long owner,
      long exportedAt,
      PolicySnapshot policySnapshot,
      List<Decision> decisions,
      List<CrossEvidenceItem> crossEvidence) {
    return exportFromDecisions(
        caseId, owner, exportedAt, policySnapshot, decisions, crossEvidence, null);
  }

  /** 从运行期内存 Decision 列表导出证据包（可选 HMAC 密钥）。 */
  public static String exportFromDecisions(
      String caseId,
      long owner,
      long exportedAt,
      PolicySnapshot policySnapshot,
      List<Decision> decisions,
      List<CrossEvidenceItem> crossEvidence,
      byte[] hmacKey) {
    Objects.requireNonNull(decisions, "decisions");
    List<SignalEvidenceRecord> records = new ArrayList<>(decisions.size());
    for (Decision decision : decisions) {
      records.add(SignalEvidenceRecord.fromDecision(decision));
    }
    BundleHeader header =
        new BundleHeader(L120EvidenceBundleModels_WT6.SCHEMA_VERSION, caseId, owner, exportedAt);
    return exportFromRecords(header, policySnapshot, records, crossEvidence, hmacKey);
  }

  /** 从历史 p9_fairplay_evidence 表导出证据包（显式标记 INFERRED_FROM_DB，不修改建表结构）。 */
  public static String exportFromLegacyDb(
      Connection connection,
      String caseId,
      long owner,
      long exportedAt,
      PolicySnapshot policySnapshot,
      List<CrossEvidenceItem> crossEvidence)
      throws SQLException {
    return exportFromLegacyDb(
        connection, caseId, owner, exportedAt, policySnapshot, crossEvidence, null);
  }

  /** 从历史 p9_fairplay_evidence 表导出证据包（可选 HMAC 密钥）。 */
  public static String exportFromLegacyDb(
      Connection connection,
      String caseId,
      long owner,
      long exportedAt,
      PolicySnapshot policySnapshot,
      List<CrossEvidenceItem> crossEvidence,
      byte[] hmacKey)
      throws SQLException {
    Objects.requireNonNull(connection, "connection");
    Objects.requireNonNull(policySnapshot, "policySnapshot");
    List<SignalEvidenceRecord> records = readLegacyRecords(connection, owner);
    BundleHeader header =
        new BundleHeader(L120EvidenceBundleModels_WT6.SCHEMA_VERSION, caseId, owner, exportedAt);
    PolicySnapshot assumedPolicy = policySnapshot.withSource(PolicySource.ASSUMED_EXTERNAL);
    return exportFromRecords(header, assumedPolicy, records, crossEvidence, hmacKey);
  }

  /** 从结构化记录导出带逐节 SHA-256、总链哈希及可选 HMAC 的 Canonical JSON 证据包。 */
  public static String exportFromRecords(
      BundleHeader header,
      PolicySnapshot policySnapshot,
      List<SignalEvidenceRecord> signals,
      List<CrossEvidenceItem> crossEvidence,
      byte[] hmacKey) {
    Objects.requireNonNull(header, "header");
    Objects.requireNonNull(policySnapshot, "policySnapshot");
    Objects.requireNonNull(signals, "signals");
    List<SignalEvidenceRecord> sortedSignals = new ArrayList<>(signals);
    sortedSignals.sort(Comparator.comparingLong(SignalEvidenceRecord::at));
    List<CrossEvidenceItem> safeCross = crossEvidence == null ? List.of() : crossEvidence;

    Map<String, Object> headerMap = toHeaderMap(header);
    Map<String, Object> policyMap = toPolicyMap(policySnapshot);
    List<Map<String, Object>> signalList = toSignalList(sortedSignals);
    List<Map<String, Object>> crossList = toCrossList(safeCross);
    Map<String, Object> integrityMap =
        buildIntegrityMap(headerMap, policyMap, signalList, crossList, hmacKey);

    Map<String, Object> root = new LinkedHashMap<>();
    root.put(SECTION_HEADER, headerMap);
    root.put(SECTION_POLICY, policyMap);
    root.put(SECTION_SIGNALS, signalList);
    root.put(SECTION_CROSS, crossList);
    root.put(SECTION_INTEGRITY, integrityMap);
    return L120EvidenceBundleCanonicalJson.encode(root);
  }

  /** 便捷入口：离线校验并重放证据包（默认以 Policy.standard() 作为漂移对照基线）。 */
  public static VerificationReport verifyAndReplay(String bundleJson) {
    return L120EvidenceBundleVerifier.verifyAndReplay(bundleJson);
  }

  /** 便捷入口：带 HMAC 密钥离线校验并重放证据包。 */
  public static VerificationReport verifyAndReplay(String bundleJson, byte[] hmacKey) {
    return L120EvidenceBundleVerifier.verifyAndReplay(bundleJson, hmacKey);
  }

  /** 便捷入口：带自定义对照策略离线校验并重放证据包。 */
  public static VerificationReport verifyAndReplay(String bundleJson, Policy baselinePolicy) {
    return L120EvidenceBundleVerifier.verifyAndReplay(bundleJson, baselinePolicy);
  }

  /** 便捷入口：带 HMAC 密钥与自定义对照策略离线校验并重放证据包。 */
  public static VerificationReport verifyAndReplay(
      String bundleJson, byte[] hmacKey, Policy baselinePolicy) {
    return L120EvidenceBundleVerifier.verifyAndReplay(bundleJson, hmacKey, baselinePolicy);
  }

  private static List<SignalEvidenceRecord> readLegacyRecords(Connection connection, long owner)
      throws SQLException {
    if (!evidenceTableExists(connection)) {
      return List.of();
    }
    String sql =
        "SELECT at, owner, category, score, verdict, detail FROM p9_fairplay_evidence"
            + " WHERE owner = ? ORDER BY at ASC, id ASC";
    List<SignalEvidenceRecord> records = new ArrayList<>();
    try (PreparedStatement stmt = connection.prepareStatement(sql)) {
      stmt.setLong(1, owner);
      try (ResultSet rs = stmt.executeQuery()) {
        while (rs.next()) {
          records.add(parseLegacyRow(rs));
        }
      }
    }
    return records;
  }

  private static boolean evidenceTableExists(Connection connection) throws SQLException {
    String sql =
        "SELECT COUNT(*) FROM sqlite_master WHERE type='table' AND name='p9_fairplay_evidence'";
    try (PreparedStatement stmt = connection.prepareStatement(sql);
        ResultSet rs = stmt.executeQuery()) {
      return rs.next() && rs.getInt(1) > 0;
    }
  }

  private static SignalEvidenceRecord parseLegacyRow(ResultSet rs) throws SQLException {
    long at = rs.getLong("at");
    long owner = rs.getLong("owner");
    Signal.Kind kind = Signal.Kind.valueOf(rs.getString("category"));
    double recordedScore = rs.getDouble("score");
    Grade recordedVerdict = Grade.valueOf(rs.getString("verdict"));
    Object parsedDetail = L120EvidenceBundleCanonicalJson.parse(rs.getString("detail"));
    if (parsedDetail instanceof List<?> arr && arr.size() >= 3) {
      return parseV1DetailRow(at, owner, kind, recordedScore, recordedVerdict, arr);
    }
    if (parsedDetail instanceof Map<?, ?> rawObj) {
      return parseV2DetailRow(at, owner, kind, recordedScore, recordedVerdict, rawObj);
    }
    throw new IllegalArgumentException("invalid legacy detail json");
  }

  private static SignalEvidenceRecord parseV1DetailRow(
      long at, long owner, Signal.Kind kind, double score, Grade verdict, List<?> arr) {
    if (!(arr.get(0) instanceof Number obsNum)
        || !(arr.get(1) instanceof Number allowNum)
        || !(arr.get(2) instanceof Boolean hard)) {
      throw new IllegalArgumentException("invalid legacy v1 detail json");
    }
    double observed = obsNum.doubleValue();
    double allowed = allowNum.doubleValue();
    WeightRange range = WeightRange.inferFromLegacy(kind, hard);
    return new SignalEvidenceRecord(
        at, owner, kind, range.minWeight(), observed, allowed, hard, score, verdict,
        WeightSource.INFERRED_FROM_DB);
  }

  private static SignalEvidenceRecord parseV2DetailRow(
      long at, long owner, Signal.Kind kind, double score, Grade verdict, Map<?, ?> rawObj) {
    Map<String, Object> obj = asStringObjectMap(rawObj);
    double observed = getDouble(obj, "observed");
    double allowed = getDouble(obj, "allowed");
    boolean hard = getBoolean(obj, "hard");
    Object weightVal = obj.get("weight");
    int weight;
    WeightSource weightSource;
    if (weightVal != null) {
      weight = parseExactWeight(weightVal);
      weightSource = WeightSource.EXACT_SIGNAL;
    } else {
      weight = WeightRange.inferFromLegacy(kind, hard).minWeight();
      weightSource = WeightSource.INFERRED_FROM_DB;
    }
    return new SignalEvidenceRecord(
        at, owner, kind, weight, observed, allowed, hard, score, verdict, weightSource);
  }

  private static int parseExactWeight(Object value) {
    long raw;
    if (value instanceof Long l) {
      raw = l;
    } else if (value instanceof Integer i) {
      raw = i;
    } else {
      throw new IllegalArgumentException("expected integer: weight");
    }
    if (raw < 0 || raw > Integer.MAX_VALUE) {
      throw new IllegalArgumentException("invalid weight: " + raw);
    }
    return (int) raw;
  }

  private static Map<String, Object> buildIntegrityMap(
      Map<String, Object> headerMap,
      Map<String, Object> policyMap,
      List<Map<String, Object>> signalList,
      List<Map<String, Object>> crossList,
      byte[] hmacKey) {
    String headerHash =
        L120EvidenceBundleCanonicalJson.sha256Hex(L120EvidenceBundleCanonicalJson.encode(headerMap));
    String policyHash =
        L120EvidenceBundleCanonicalJson.sha256Hex(L120EvidenceBundleCanonicalJson.encode(policyMap));
    String signalsHash =
        L120EvidenceBundleCanonicalJson.sha256Hex(L120EvidenceBundleCanonicalJson.encode(signalList));
    String crossHash =
        L120EvidenceBundleCanonicalJson.sha256Hex(L120EvidenceBundleCanonicalJson.encode(crossList));

    Map<String, Object> sectionHashes = new LinkedHashMap<>();
    sectionHashes.put(SECTION_HEADER, headerHash);
    sectionHashes.put(SECTION_POLICY, policyHash);
    sectionHashes.put(SECTION_SIGNALS, signalsHash);
    sectionHashes.put(SECTION_CROSS, crossHash);

    String chainHash =
        L120EvidenceBundleCanonicalJson.sha256Hex(
            L120EvidenceBundleCanonicalJson.encode(
                List.of(headerHash, policyHash, signalsHash, crossHash)));
    String hmac =
        hmacKey != null && hmacKey.length > 0
            ? L120EvidenceBundleCanonicalJson.hmacSha256Hex(hmacKey, chainHash)
            : "";

    Map<String, Object> integrity = new LinkedHashMap<>();
    integrity.put("sectionHashes", sectionHashes);
    integrity.put("chainHash", chainHash);
    integrity.put("hmacSha256", hmac);
    return integrity;
  }

  private static Map<String, Object> toHeaderMap(BundleHeader header) {
    Map<String, Object> map = new LinkedHashMap<>();
    map.put("schemaVersion", header.schemaVersion());
    map.put("caseId", header.caseId());
    map.put("owner", header.owner());
    map.put("exportedAt", header.exportedAt());
    return map;
  }

  private static Map<String, Object> toPolicyMap(PolicySnapshot policy) {
    Map<String, Object> map = new LinkedHashMap<>();
    map.put("policyVersion", policy.policyVersion());
    map.put("watch", policy.watch());
    map.put("correct", policy.correct());
    map.put("quarantine", policy.quarantine());
    map.put("suspend", policy.suspend());
    map.put("halfLifeMs", policy.halfLifeMs());
    map.put("windowMs", policy.windowMs());
    map.put("quarantineViolationCap", policy.quarantineViolationCap());
    map.put("suspendViolationCap", policy.suspendViolationCap());
    map.put("policySource", policy.policySource().name());
    return map;
  }

  private static List<Map<String, Object>> toSignalList(List<SignalEvidenceRecord> signals) {
    List<Map<String, Object>> list = new ArrayList<>(signals.size());
    for (SignalEvidenceRecord rec : signals) {
      Map<String, Object> item = new LinkedHashMap<>();
      item.put("at", rec.at());
      item.put("owner", rec.owner());
      item.put("kind", rec.kind().name());
      item.put("weight", rec.weight());
      item.put("observed", rec.observed());
      item.put("allowed", rec.allowed());
      item.put("hard", rec.hard());
      item.put("recordedScore", rec.recordedScore());
      item.put("recordedVerdict", rec.recordedVerdict().name());
      item.put("weightSource", rec.weightSource().name());
      list.add(item);
    }
    return list;
  }

  private static List<Map<String, Object>> toCrossList(List<CrossEvidenceItem> items) {
    List<Map<String, Object>> list = new ArrayList<>(items.size());
    for (CrossEvidenceItem item : items) {
      Map<String, Object> map = new LinkedHashMap<>();
      map.put("source", item.source());
      map.put("at", item.at());
      map.put("summary", item.summary());
      map.put("digest", item.digest());
      list.add(map);
    }
    return list;
  }

  static L120EvidenceBundleModels_WT6.EvidenceBundle parseValidatedBundle(
      Map<String, Object> root, L120EvidenceBundleModels_WT6.IntegrityManifest manifest) {
    try {
      Map<String, Object> headerMap = getMap(root, SECTION_HEADER);
      Map<String, Object> policyMap = getMap(root, SECTION_POLICY);
      List<?> signalRaw = getList(root, SECTION_SIGNALS);
      List<?> crossRaw = getList(root, SECTION_CROSS);
      if (headerMap == null || policyMap == null || signalRaw == null || crossRaw == null) {
        return null;
      }
      BundleHeader header =
          new BundleHeader(
              getString(headerMap, "schemaVersion"),
              getString(headerMap, "caseId"),
              getLong(headerMap, "owner"),
              getLong(headerMap, "exportedAt"));
      return new L120EvidenceBundleModels_WT6.EvidenceBundle(
          header,
          parsePolicy(policyMap),
          parseSignals(signalRaw),
          parseCrossEvidence(crossRaw),
          manifest);
    } catch (RuntimeException ex) {
      return null;
    }
  }

  private static PolicySnapshot parsePolicy(Map<String, Object> map) {
    PolicySource source = PolicySource.RECORDED;
    if (map.containsKey("policySource")) {
      String rawSource = getString(map, "policySource");
      if (rawSource == null) {
        throw new IllegalArgumentException("expected string: policySource");
      }
      source = PolicySource.valueOf(rawSource);
    }
    return new PolicySnapshot(
        getString(map, "policyVersion"),
        getDouble(map, "watch"),
        getDouble(map, "correct"),
        getDouble(map, "quarantine"),
        getDouble(map, "suspend"),
        getDouble(map, "halfLifeMs"),
        getLong(map, "windowMs"),
        (int) getLong(map, "quarantineViolationCap"),
        (int) getLong(map, "suspendViolationCap"),
        source);
  }

  private static List<SignalEvidenceRecord> parseSignals(List<?> rawList) {
    List<SignalEvidenceRecord> out = new ArrayList<>(rawList.size());
    for (Object item : rawList) {
      Map<String, Object> map = asStringObjectMap((Map<?, ?>) item);
      out.add(
          new SignalEvidenceRecord(
              getLong(map, "at"),
              getLong(map, "owner"),
              Signal.Kind.valueOf(getString(map, "kind")),
              (int) getLong(map, "weight"),
              getDouble(map, "observed"),
              getDouble(map, "allowed"),
              (Boolean) map.get("hard"),
              getDouble(map, "recordedScore"),
              Grade.valueOf(getString(map, "recordedVerdict")),
              WeightSource.valueOf(getString(map, "weightSource"))));
    }
    return out;
  }

  private static List<CrossEvidenceItem> parseCrossEvidence(List<?> rawList) {
    List<CrossEvidenceItem> out = new ArrayList<>(rawList.size());
    for (Object item : rawList) {
      Map<String, Object> map = asStringObjectMap((Map<?, ?>) item);
      out.add(
          new CrossEvidenceItem(
              getString(map, "source"),
              getLong(map, "at"),
              getString(map, "summary"),
              getString(map, "digest")));
    }
    return out;
  }

  static Map<String, Object> asStringObjectMap(Map<?, ?> raw) {
    Map<String, Object> out = new LinkedHashMap<>(raw.size());
    for (Map.Entry<?, ?> e : raw.entrySet()) {
      out.put(String.valueOf(e.getKey()), e.getValue());
    }
    return out;
  }

  static Map<String, Object> getMap(Map<String, Object> map, String key) {
    Object value = map.get(key);
    return value instanceof Map<?, ?> m ? asStringObjectMap(m) : null;
  }

  static List<?> getList(Map<String, Object> map, String key) {
    Object value = map.get(key);
    return value instanceof List<?> list ? list : null;
  }

  static String getString(Map<String, Object> map, String key) {
    Object value = map.get(key);
    return value instanceof String s ? s : null;
  }

  private static long getLong(Map<String, Object> map, String key) {
    Object value = map.get(key);
    if (value instanceof Long l) {
      return l;
    }
    if (value instanceof Integer i) {
      return i;
    }
    throw new IllegalArgumentException("expected integer: " + key);
  }

  private static double getDouble(Map<String, Object> map, String key) {
    Object value = map.get(key);
    if (value instanceof Number n && Double.isFinite(n.doubleValue())) {
      return n.doubleValue();
    }
    throw new IllegalArgumentException("expected finite number: " + key);
  }

  private static boolean getBoolean(Map<String, Object> map, String key) {
    Object value = map.get(key);
    if (value instanceof Boolean b) {
      return b;
    }
    throw new IllegalArgumentException("expected boolean: " + key);
  }
}
