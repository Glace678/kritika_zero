// 【模块职责】对规范化证据节执行逐节 SHA-256 封签、总链哈希校验与离线公平性评分重放。
// 【上游入口与下游输出】L120EvidenceBundleExporter 调用 seal；申诉复核方调用 verifyAndReplay 获取验真结果。
// 【线程模型与不变量】无共享可变状态，线程安全；验签按字典序遍历全部非 integrity 节并核对评分与裁决。
// 【安全修改指南（供人类与轻量 AI 阅读）】勿改变链哈希拼接格式与重放容差；修改后运行 L120EvidenceBundleExporterTest_PR1443。

package org.jfzr.forensics;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.TreeMap;
import org.jfzr.fairplay.FairPlayEnforcementEngine;
import org.jfzr.fairplay.Signal;

/** Per-section SHA-256 sealing, chain hashing, and offline FairPlay score replay verification. */
public final class L120BundleIntegrity_PR1443 {
  public static final String INTEGRITY_SECTION = "integrity";
  public static final String HASH_ALGORITHM = "SHA-256";
  private static final String GENESIS_CHAIN = "0".repeat(64);
  private static final double SCORE_EPSILON = 1e-9;
  private static final Set<String> ALLOWED_CONTENT_SECTIONS =
      Set.of(
          "meta",
          "subject",
          "policySnapshot",
          "signals",
          "verdict",
          "bans",
          "rmtSubgraph",
          "studioCluster");
  private static final Set<String> ALLOWED_INTEGRITY_KEYS =
      Set.of("algorithm", "chainHash", "sectionHashes", "hmacSha256");

  public record VerificationResult(
      boolean integrityValid,
      boolean replayValid,
      boolean passed,
      double replayedScore,
      FairPlayEnforcementEngine.Grade replayedGrade,
      String failureReason) {
    static VerificationResult fail(String reason, boolean integrityOk) {
      return new VerificationResult(
          integrityOk, false, false, 0.0, FairPlayEnforcementEngine.Grade.PASS, reason);
    }
  }

  private L120BundleIntegrity_PR1443() {}

  public static Map<String, Object> seal(Map<String, Object> sections) {
    return seal(sections, null);
  }

  public static Map<String, Object> seal(Map<String, Object> sections, byte[] hmacKey) {
    Objects.requireNonNull(sections, "sections");
    TreeMap<String, Object> sorted = new TreeMap<>();
    for (Map.Entry<String, Object> entry : sections.entrySet()) {
      if (INTEGRITY_SECTION.equals(entry.getKey())) {
        continue;
      }
      if (!ALLOWED_CONTENT_SECTIONS.contains(entry.getKey())) {
        throw new IllegalArgumentException("unknown_section:" + entry.getKey());
      }
      sorted.put(entry.getKey(), entry.getValue());
    }

    Map<String, String> sectionHashes = computeSectionHashes(sorted);
    String chainHash = computeChainHash(sectionHashes);

    Map<String, Object> integrity = new LinkedHashMap<>();
    integrity.put("algorithm", HASH_ALGORITHM);
    integrity.put("chainHash", chainHash);
    integrity.put("sectionHashes", sectionHashes);
    if (hmacKey != null && hmacKey.length > 0) {
      integrity.put("hmacSha256", L120EvidenceBundleCanonicalJson.hmacSha256Hex(hmacKey, chainHash));
    }

    Map<String, Object> sealed = new TreeMap<>(sorted);
    sealed.put(INTEGRITY_SECTION, integrity);
    return sealed;
  }

  public static VerificationResult verifyAndReplay(String bundleJson) {
    return verifyAndReplay(bundleJson, null);
  }

  public static VerificationResult verifyAndReplay(String bundleJson, byte[] hmacKey) {
    Map<String, Object> bundle;
    try {
      bundle = L120CanonicalJson.parseObject(bundleJson);
    } catch (Exception ex) {
      return VerificationResult.fail("invalid_json:" + ex.getMessage(), false);
    }

    String integrityError = verifyIntegrity(bundle, hmacKey);
    if (integrityError != null) {
      return VerificationResult.fail(integrityError, false);
    }
    return replaySignals(bundle);
  }

  private static Map<String, String> computeSectionHashes(TreeMap<String, Object> sortedSections) {
    Map<String, String> hashes = new TreeMap<>();
    for (Map.Entry<String, Object> entry : sortedSections.entrySet()) {
      String canonical = L120CanonicalJson.toCanonicalJson(entry.getValue());
      hashes.put(entry.getKey(), L120PiiRedactor.sha256Hex(canonical));
    }
    return hashes;
  }

  private static String computeChainHash(Map<String, String> sortedSectionHashes) {
    String chain = GENESIS_CHAIN;
    for (Map.Entry<String, String> entry : sortedSectionHashes.entrySet()) {
      chain = L120PiiRedactor.sha256Hex(chain + ":" + entry.getKey() + ":" + entry.getValue());
    }
    return chain;
  }

  private static String verifyIntegrity(Map<String, Object> bundle, byte[] hmacKey) {
    String topLevelError = validateTopLevelKeys(bundle);
    if (topLevelError != null) {
      return topLevelError;
    }
    Object rawIntegrity = bundle.get(INTEGRITY_SECTION);
    if (!(rawIntegrity instanceof Map<?, ?> integrityMap)) {
      return "missing_integrity_section";
    }
    String integrityKeysError = validateIntegrityKeys(integrityMap);
    if (integrityKeysError != null) {
      return integrityKeysError;
    }
    if (!HASH_ALGORITHM.equals(integrityMap.get("algorithm"))) {
      return "unsupported_hash_algorithm";
    }
    Object rawHashes = integrityMap.get("sectionHashes");
    Object expectedChain = integrityMap.get("chainHash");
    if (!(rawHashes instanceof Map<?, ?> recordedHashes) || !(expectedChain instanceof String)) {
      return "malformed_integrity_fields";
    }

    TreeMap<String, Object> contentSections = extractContentSections(bundle);
    String hashError = validateSectionAndChainHashes(contentSections, recordedHashes, (String) expectedChain);
    if (hashError != null) {
      return hashError;
    }
    return verifyHmac(integrityMap, (String) expectedChain, hmacKey);
  }

  private static String validateTopLevelKeys(Map<String, Object> bundle) {
    for (String key : bundle.keySet()) {
      if (!INTEGRITY_SECTION.equals(key) && !ALLOWED_CONTENT_SECTIONS.contains(key)) {
        return "unknown_top_level_key:" + key;
      }
    }
    return null;
  }

  private static String validateIntegrityKeys(Map<?, ?> integrityMap) {
    for (Object keyObj : integrityMap.keySet()) {
      if (!(keyObj instanceof String key) || !ALLOWED_INTEGRITY_KEYS.contains(key)) {
        return "unknown_integrity_key:" + keyObj;
      }
    }
    return null;
  }

  private static TreeMap<String, Object> extractContentSections(Map<String, Object> bundle) {
    TreeMap<String, Object> contentSections = new TreeMap<>();
    for (Map.Entry<String, Object> entry : bundle.entrySet()) {
      if (!INTEGRITY_SECTION.equals(entry.getKey())) {
        contentSections.put(entry.getKey(), entry.getValue());
      }
    }
    return contentSections;
  }

  private static String validateSectionAndChainHashes(
      TreeMap<String, Object> contentSections, Map<?, ?> recordedHashes, String expectedChain) {
    if (recordedHashes.size() != contentSections.size()) {
      return "section_count_mismatch";
    }
    for (Map.Entry<?, ?> entry : recordedHashes.entrySet()) {
      if (!(entry.getKey() instanceof String key) || !ALLOWED_CONTENT_SECTIONS.contains(key)) {
        return "unknown_section_hash_key:" + entry.getKey();
      }
      if (!(entry.getValue() instanceof String)) {
        return "malformed_section_hash:" + key;
      }
    }
    Map<String, String> actualHashes = computeSectionHashes(contentSections);
    for (Map.Entry<String, String> entry : actualHashes.entrySet()) {
      String recorded = (String) recordedHashes.get(entry.getKey());
      if (!L120EvidenceBundleCanonicalJson.constantTimeEquals(entry.getValue(), recorded)) {
        return "section_hash_mismatch:" + entry.getKey();
      }
    }
    String actualChain = computeChainHash(actualHashes);
    if (!L120EvidenceBundleCanonicalJson.constantTimeEquals(actualChain, expectedChain)) {
      return "chain_hash_mismatch";
    }
    return null;
  }

  private static String verifyHmac(Map<?, ?> integrityMap, String expectedChain, byte[] hmacKey) {
    boolean hasHmacField = integrityMap.containsKey("hmacSha256");
    Object rawHmac = integrityMap.get("hmacSha256");
    if (hasHmacField && !(rawHmac instanceof String)) {
      return "malformed_hmac_field";
    }
    String declaredHmac = (String) rawHmac;
    boolean hasDeclaredHmac = declaredHmac != null && !declaredHmac.isEmpty();
    boolean hasKey = hmacKey != null && hmacKey.length > 0;
    if (!hasKey && hasDeclaredHmac) {
      return "hmac_key_required";
    }
    if (hasKey && !hasDeclaredHmac) {
      return "hmac_missing";
    }
    if (!hasKey) {
      return null;
    }
    String expectedHmac = L120EvidenceBundleCanonicalJson.hmacSha256Hex(hmacKey, expectedChain);
    if (!L120EvidenceBundleCanonicalJson.constantTimeEquals(expectedHmac, declaredHmac)) {
      return "hmac_mismatch";
    }
    return null;
  }

  @SuppressWarnings("unchecked")
  private static VerificationResult replaySignals(Map<String, Object> bundle) {
    Object rawPolicy = bundle.get("policySnapshot");
    Object rawSignals = bundle.get("signals");
    Object rawVerdict = bundle.get("verdict");
    if (!(rawPolicy instanceof Map<?, ?> policyMap)
        || !(rawSignals instanceof List<?> signalList)
        || !(rawVerdict instanceof Map<?, ?> verdictMap)) {
      return VerificationResult.fail("missing_replay_sections", true);
    }

    FairPlayEnforcementEngine.Policy policy;
    try {
      policy = parsePolicy((Map<String, Object>) policyMap);
    } catch (Exception ex) {
      return VerificationResult.fail("invalid_policy_snapshot:" + ex.getMessage(), true);
    }

    long replayOwner = resolveReplayOwner(bundle.get("subject"));
    FairPlayEnforcementEngine engine = new FairPlayEnforcementEngine(policy);
    double finalScore = 0.0;
    FairPlayEnforcementEngine.Grade finalGrade = FairPlayEnforcementEngine.Grade.PASS;

    for (Object item : signalList) {
      if (!(item instanceof Map<?, ?> sigMap)) {
        return VerificationResult.fail("invalid_signal_entry", true);
      }
      FairPlayEnforcementEngine.Decision decision =
          replayOne(engine, replayOwner, (Map<String, Object>) sigMap);
      finalScore = decision.score();
      finalGrade = decision.grade();
    }

    return compareVerdict((Map<String, Object>) verdictMap, finalScore, finalGrade);
  }

  private static FairPlayEnforcementEngine.Decision replayOne(
      FairPlayEnforcementEngine engine, long owner, Map<String, Object> sigMap) {
    long at = requireLong(sigMap, "at");
    Signal.Kind kind = Signal.Kind.valueOf(String.valueOf(sigMap.get("kind")));
    int weight = (int) requireLong(sigMap, "weight");
    double observed = requireDouble(sigMap, "observed");
    double allowed = requireDouble(sigMap, "allowed");
    boolean hard = requireBoolean(sigMap, "hard");
    Signal signal = new Signal(kind, weight, observed, allowed, hard);
    return engine.assessMonotonic(owner, at, signal);
  }

  private static VerificationResult compareVerdict(
      Map<String, Object> verdictMap,
      double replayedScore,
      FairPlayEnforcementEngine.Grade replayedGrade) {
    double expectedScore = requireDouble(verdictMap, "finalScore");
    String expectedGrade = String.valueOf(verdictMap.get("finalGrade"));
    boolean scoreOk = Math.abs(expectedScore - replayedScore) <= SCORE_EPSILON;
    boolean gradeOk = replayedGrade.name().equals(expectedGrade);
    if (!scoreOk || !gradeOk) {
      String reason =
          "replay_mismatch:expected="
              + expectedScore
              + "/"
              + expectedGrade
              + ",actual="
              + replayedScore
              + "/"
              + replayedGrade;
      return new VerificationResult(true, false, false, replayedScore, replayedGrade, reason);
    }
    return new VerificationResult(true, true, true, replayedScore, replayedGrade, "");
  }

  private static FairPlayEnforcementEngine.Policy parsePolicy(Map<String, Object> map) {
    return new FairPlayEnforcementEngine.Policy(
        requireDouble(map, "watch"),
        requireDouble(map, "correct"),
        requireDouble(map, "quarantine"),
        requireDouble(map, "suspend"),
        requireDouble(map, "halfLifeMs"),
        requireLong(map, "windowMs"),
        (int) requireLong(map, "quarantineViolationCap"),
        (int) requireLong(map, "suspendViolationCap"));
  }

  private static long resolveReplayOwner(Object rawSubject) {
    if (rawSubject instanceof Map<?, ?> subjectMap) {
      Object rawId = subjectMap.get("subjectCharacterId");
      if (rawId instanceof Number num && num.longValue() > 0) {
        return num.longValue();
      }
    }
    return 1L;
  }

  private static long requireLong(Map<String, Object> map, String key) {
    Object val = map.get(key);
    if (!(val instanceof Number num)) {
      throw new IllegalArgumentException("missing integer field:" + key);
    }
    return num.longValue();
  }

  private static double requireDouble(Map<String, Object> map, String key) {
    Object val = map.get(key);
    if (!(val instanceof Number num)) {
      throw new IllegalArgumentException("missing numeric field:" + key);
    }
    return num.doubleValue();
  }

  private static boolean requireBoolean(Map<String, Object> map, String key) {
    Object val = map.get(key);
    if (!(val instanceof Boolean bool)) {
      throw new IllegalArgumentException("missing boolean field:" + key);
    }
    return bool.booleanValue();
  }
}
