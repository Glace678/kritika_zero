// 【模块职责】证据包逐节 SHA-256 摘要、顺序哈希链 rootChainHash 与可选 HMAC-SHA256 封签及离线验真。
// 【上游入口与下游输出】由证据导出与申诉复核调用；输出确定性证据包字节流与精确到受损节名的结构化验真报告。
// 【线程模型与不变量】无状态工具类，线程安全；HMAC 密钥仅在内存瞬时计算，绝不落盘或写入 JSON，验签采用常量时间比较。
// 【安全修改指南（供人类与轻量 AI 阅读）】变更 SECTION_ORDER 或哈希链拼接规则须同步更新版本并运行 L120EvidenceBundleExporterTest。
package org.jfzr.forensics;

import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;

/** Per-section SHA-256 hashing, sequential rootChainHash, and optional HMAC-SHA256 verifier. */
public final class L120BundleIntegrity {
  public static final List<String> SECTION_ORDER =
      List.of(
          "meta",
          "policySnapshot",
          "signals",
          "bans",
          "sessionSummary",
          "telemetryReview",
          "forensicsExtensions");

  public static final String INTEGRITY_SECTION = "integrity";
  public static final String GENESIS_HASH = "0".repeat(64);
  public static final String DEFAULT_SCHEMA_VERSION = "l120.evidence.v1";

  private static final Set<String> ALLOWED_INTEGRITY_KEYS =
      Set.of("schemaVersion", "sectionHashes", "rootChainHash", "hmacSha256");
  private static final HexFormat LOWER_HEX = HexFormat.of();

  private L120BundleIntegrity() {}

  public record SealedBundle(
      String canonicalJson,
      byte[] canonicalBytes,
      Map<String, Object> bundleMap,
      Map<String, String> sectionHashes,
      String rootChainHash,
      String hmacSha256) {}

  public record SectionDiff(
      String sectionName,
      String expectedHash,
      String actualHash,
      boolean matched,
      String reason) {}

  public record VerificationResult(
      boolean valid,
      boolean integrityValid,
      boolean hmacChecked,
      boolean hmacVerified,
      List<String> tamperedSections,
      List<SectionDiff> sectionDiffs,
      String expectedRootChainHash,
      String actualRootChainHash,
      String errorMessage) {}

  public static SealedBundle sealBundle(Map<String, Object> sections, String hmacKey) {
    byte[] keyBytes =
        (hmacKey == null || hmacKey.isEmpty()) ? null : hmacKey.getBytes(StandardCharsets.UTF_8);
    return sealBundle(sections, keyBytes);
  }

  public static SealedBundle sealBundle(Map<String, Object> sections, byte[] hmacKey) {
    if (sections == null) {
      throw new IllegalArgumentException("sections_null");
    }
    TreeMap<String, Object> bundle = new TreeMap<>();
    Map<String, String> sectionHashes = new LinkedHashMap<>();
    for (String section : SECTION_ORDER) {
      if (!sections.containsKey(section)) {
        throw new IllegalArgumentException("missing_required_section:" + section);
      }
      Object value = sections.get(section);
      bundle.put(section, value);
      sectionHashes.put(section, sha256Hex(L120CanonicalJson.toCanonicalBytes(value)));
    }
    String rootChainHash = computeRootChainHash(sectionHashes);
    String schemaVersion = resolveSchemaVersion(bundle.get("meta"));
    TreeMap<String, Object> integrity = buildIntegritySection(sectionHashes, rootChainHash, schemaVersion, hmacKey);
    bundle.put(INTEGRITY_SECTION, integrity);
    String canonicalJson = L120CanonicalJson.toCanonicalJson(bundle);
    byte[] canonicalBytes = canonicalJson.getBytes(StandardCharsets.UTF_8);
    String hmacHex = (String) integrity.get("hmacSha256");
    return new SealedBundle(
        canonicalJson,
        canonicalBytes,
        Collections.unmodifiableMap(bundle),
        Collections.unmodifiableMap(sectionHashes),
        rootChainHash,
        hmacHex);
  }

  public static VerificationResult verifyBundle(String bundleJson, String hmacKey) {
    byte[] keyBytes =
        (hmacKey == null || hmacKey.isEmpty()) ? null : hmacKey.getBytes(StandardCharsets.UTF_8);
    return verifyBundle(bundleJson, keyBytes);
  }

  public static VerificationResult verifyBundle(String bundleJson, byte[] hmacKey) {
    boolean hmacChecked = hmacKey != null && hmacKey.length > 0;
    Map<String, Object> root;
    try {
      root = L120CanonicalJson.parseObject(bundleJson);
    } catch (L120CanonicalJson.JsonSyntaxException ex) {
      return invalidSyntaxResult(hmacChecked, "invalid_json:" + ex.getMessage());
    }
    return verifyParsedBundle(root, hmacKey, hmacChecked);
  }

  private static VerificationResult verifyParsedBundle(
      Map<String, Object> root, byte[] hmacKey, boolean hmacChecked) {
    Object rawIntegrity = root.get(INTEGRITY_SECTION);
    if (!(rawIntegrity instanceof Map<?, ?> integrityMap)) {
      return missingIntegrityResult(hmacChecked);
    }
    Set<String> tampered = new LinkedHashSet<>();
    List<SectionDiff> diffs = new ArrayList<>();
    String expectedMetaVersion = resolveSchemaVersion(root.get("meta"));
    validateIntegrityStructure(integrityMap, expectedMetaVersion, tampered, diffs);
    Map<String, String> declaredHashes =
        extractDeclaredHashes(integrityMap.get("sectionHashes"), tampered, diffs);
    String declaredRootChain = asString(integrityMap.get("rootChainHash"));
    String declaredVersion = asString(integrityMap.get("schemaVersion"));
    String declaredHmac = asString(integrityMap.get("hmacSha256"));
    boolean hmacKeyRequired = !hmacChecked && integrityMap.containsKey("hmacSha256");

    Map<String, String> actualHashes = new LinkedHashMap<>();
    List<String> mismatchedSections = new ArrayList<>();
    boolean missingContentSection =
        evaluateSections(root, declaredHashes, actualHashes, diffs, mismatchedSections);
    String actualChain = missingContentSection ? null : computeRootChainHash(actualHashes);
    String declaredChainRecomputed = computeRootChainHash(declaredHashes);
    boolean integrityValid =
        classifyTamperedSections(
            root, mismatchedSections, declaredRootChain, actualChain, declaredChainRecomputed, tampered);

    boolean hmacVerified =
        evaluateHmac(
            hmacChecked, hmacKeyRequired, hmacKey, declaredRootChain, declaredVersion, declaredHmac, tampered, diffs);
    if (hmacKeyRequired) {
      integrityValid = false;
    }
    boolean valid = integrityValid && !hmacKeyRequired && (!hmacChecked || hmacVerified);
    String error = buildErrorMessage(valid, hmacChecked, hmacVerified, hmacKeyRequired, tampered);
    return new VerificationResult(
        valid,
        integrityValid,
        hmacChecked,
        hmacVerified,
        List.copyOf(tampered),
        List.copyOf(diffs),
        declaredRootChain,
        actualChain,
        error);
  }

  private static boolean evaluateSections(
      Map<String, Object> root,
      Map<String, String> declaredHashes,
      Map<String, String> actualHashes,
      List<SectionDiff> diffs,
      List<String> mismatchedSections) {
    boolean missingAny = false;
    for (String section : SECTION_ORDER) {
      String expected = declaredHashes.get(section);
      if (!root.containsKey(section)) {
        missingAny = true;
        mismatchedSections.add(section);
        diffs.add(new SectionDiff(section, expected, null, false, "missing_section"));
        continue;
      }
      String actual = sha256Hex(L120CanonicalJson.toCanonicalBytes(root.get(section)));
      actualHashes.put(section, actual);
      boolean matched = expected != null && constantTimeEquals(expected, actual);
      if (!matched) {
        mismatchedSections.add(section);
      }
      String reason = sectionDiffReason(matched, expected);
      diffs.add(new SectionDiff(section, expected, actual, matched, reason));
    }
    return missingAny;
  }

  private static String sectionDiffReason(boolean matched, String expected) {
    if (matched) {
      return "ok";
    }
    if (expected == null) {
      return "missing_declared_hash";
    }
    return "hash_mismatch";
  }

  private static boolean classifyTamperedSections(
      Map<String, Object> root,
      List<String> mismatchedSections,
      String declaredRootChain,
      String actualChain,
      String declaredChainRecomputed,
      Set<String> tampered) {
    boolean hasUnknownTopLevel = hasUnknownTopLevelKeys(root);
    boolean actualChainMatches =
        actualChain != null
            && declaredRootChain != null
            && constantTimeEquals(declaredRootChain, actualChain);
    boolean declaredChainMatches =
        declaredChainRecomputed != null
            && declaredRootChain != null
            && constantTimeEquals(declaredRootChain, declaredChainRecomputed);

    if (!mismatchedSections.isEmpty()) {
      if (actualChainMatches && !declaredChainMatches) {
        tampered.add(INTEGRITY_SECTION);
      } else {
        tampered.addAll(mismatchedSections);
        if (!declaredChainMatches) {
          tampered.add(INTEGRITY_SECTION);
        }
      }
    } else if (!actualChainMatches || !declaredChainMatches) {
      tampered.add(INTEGRITY_SECTION);
    }
    if (hasUnknownTopLevel) {
      tampered.add(INTEGRITY_SECTION);
    }
    return tampered.isEmpty();
  }

  private static boolean hasUnknownTopLevelKeys(Map<String, Object> root) {
    for (String key : root.keySet()) {
      if (!INTEGRITY_SECTION.equals(key) && !SECTION_ORDER.contains(key)) {
        return true;
      }
    }
    return false;
  }

  private static TreeMap<String, Object> buildIntegritySection(
      Map<String, String> sectionHashes,
      String rootChainHash,
      String schemaVersion,
      byte[] hmacKey) {
    TreeMap<String, Object> integrity = new TreeMap<>();
    integrity.put("schemaVersion", schemaVersion);
    integrity.put("sectionHashes", new TreeMap<>(sectionHashes));
    integrity.put("rootChainHash", rootChainHash);
    if (hmacKey != null && hmacKey.length > 0) {
      integrity.put("hmacSha256", computeHmacSha256(hmacKey, rootChainHash, schemaVersion));
    }
    return integrity;
  }

  public static String computeRootChainHash(Map<String, String> sectionHashes) {
    if (sectionHashes == null) {
      return null;
    }
    String chain = GENESIS_HASH;
    for (String section : SECTION_ORDER) {
      String sectionHash = sectionHashes.get(section);
      if (sectionHash == null) {
        return null;
      }
      String sectionChainInput = section + ":" + sectionHash;
      chain = sha256Hex((chain + ":" + sectionChainInput).getBytes(StandardCharsets.UTF_8));
    }
    return chain;
  }

  public static String computeHmacSha256(byte[] hmacKey, String rootChainHash, String schemaVersion) {
    if (hmacKey == null || hmacKey.length == 0) {
      throw new IllegalArgumentException("hmac_key_empty");
    }
    String payload = rootChainHash + ":" + schemaVersion;
    try {
      Mac mac = Mac.getInstance("HmacSHA256");
      mac.init(new SecretKeySpec(hmacKey, "HmacSHA256"));
      return LOWER_HEX.formatHex(mac.doFinal(payload.getBytes(StandardCharsets.UTF_8)));
    } catch (GeneralSecurityException ex) {
      throw new IllegalStateException("hmac_sha256_unavailable", ex);
    }
  }

  public static String sha256Hex(byte[] data) {
    try {
      return LOWER_HEX.formatHex(MessageDigest.getInstance("SHA-256").digest(data));
    } catch (GeneralSecurityException ex) {
      throw new IllegalStateException("sha256_unavailable", ex);
    }
  }

  private static void validateIntegrityStructure(
      Map<?, ?> integrityMap, String expectedMetaVersion, Set<String> tampered, List<SectionDiff> diffs) {
    for (Object key : integrityMap.keySet()) {
      if (!(key instanceof String keyName) || !ALLOWED_INTEGRITY_KEYS.contains(keyName)) {
        recordIntegrityFailure(
            tampered, diffs, "allowed_integrity_key", String.valueOf(key), "unknown_integrity_key");
      }
    }
    validateNonEmptyStringField(integrityMap, "rootChainHash", tampered, diffs);
    String declaredVersion = validateNonEmptyStringField(integrityMap, "schemaVersion", tampered, diffs);
    if (integrityMap.containsKey("hmacSha256")) {
      validateNonEmptyStringField(integrityMap, "hmacSha256", tampered, diffs);
    }
    if (declaredVersion != null && !constantTimeEquals(declaredVersion, expectedMetaVersion)) {
      recordIntegrityFailure(tampered, diffs, expectedMetaVersion, declaredVersion, "schema_version_mismatch");
    }
  }

  private static String validateNonEmptyStringField(
      Map<?, ?> integrityMap, String fieldName, Set<String> tampered, List<SectionDiff> diffs) {
    Object raw = integrityMap.get(fieldName);
    if (raw instanceof String text && !text.isEmpty()) {
      return text;
    }
    recordIntegrityFailure(
        tampered, diffs, fieldName + ":non_empty_string", String.valueOf(raw), "malformed_integrity_field");
    return null;
  }

  private static boolean evaluateHmac(
      boolean hmacChecked,
      boolean hmacKeyRequired,
      byte[] hmacKey,
      String declaredRootChain,
      String declaredVersion,
      String declaredHmac,
      Set<String> tampered,
      List<SectionDiff> diffs) {
    if (hmacKeyRequired) {
      recordIntegrityFailure(tampered, diffs, "hmac_key_required", declaredHmac, "hmac_key_required");
      return false;
    }
    boolean hmacVerified =
        verifyHmacIfRequested(hmacChecked, hmacKey, declaredRootChain, declaredVersion, declaredHmac);
    if (hmacChecked && !hmacVerified) {
      recordIntegrityFailure(tampered, diffs, "valid_hmac", declaredHmac, "hmac_verification_failed");
    }
    return hmacVerified;
  }

  private static boolean verifyHmacIfRequested(
      boolean hmacChecked,
      byte[] hmacKey,
      String declaredRootChain,
      String schemaVersion,
      String declaredHmac) {
    if (!hmacChecked) {
      return false;
    }
    if (declaredRootChain == null || declaredHmac == null || declaredHmac.isEmpty()) {
      return false;
    }
    if (schemaVersion == null || schemaVersion.isEmpty()) {
      return false;
    }
    String expectedHmac = computeHmacSha256(hmacKey, declaredRootChain, schemaVersion);
    return constantTimeEquals(expectedHmac, declaredHmac);
  }

  private static Map<String, String> extractDeclaredHashes(
      Object rawSectionHashes, Set<String> tampered, List<SectionDiff> diffs) {
    Map<String, String> hashes = new LinkedHashMap<>();
    if (!(rawSectionHashes instanceof Map<?, ?> map)) {
      recordIntegrityFailure(
          tampered, diffs, "section_hashes_map", String.valueOf(rawSectionHashes), "malformed_section_hash");
      return hashes;
    }
    for (Map.Entry<?, ?> entry : map.entrySet()) {
      if (!(entry.getKey() instanceof String key) || !SECTION_ORDER.contains(key)) {
        recordIntegrityFailure(
            tampered, diffs, "known_section_key", String.valueOf(entry.getKey()), "unknown_section_hash_key");
        continue;
      }
      if (!(entry.getValue() instanceof String val) || val.isEmpty()) {
        recordIntegrityFailure(
            tampered, diffs, "non_empty_hash", String.valueOf(entry.getValue()), "malformed_section_hash");
        continue;
      }
      hashes.put(key, val);
    }
    for (String section : SECTION_ORDER) {
      if (!map.containsKey(section)) {
        recordIntegrityFailure(tampered, diffs, section, null, "missing_section_hash_key");
      }
    }
    return hashes;
  }

  private static void recordIntegrityFailure(
      Set<String> tampered, List<SectionDiff> diffs, String expected, String actual, String reason) {
    tampered.add(INTEGRITY_SECTION);
    diffs.add(new SectionDiff(INTEGRITY_SECTION, expected, actual, false, reason));
  }

  private static String resolveSchemaVersion(Object metaSection) {
    if (metaSection instanceof Map<?, ?> meta && meta.get("schemaVersion") instanceof String ver && !ver.isEmpty()) {
      return ver;
    }
    return DEFAULT_SCHEMA_VERSION;
  }

  private static String asString(Object value) {
    return value instanceof String text ? text : null;
  }

  private static boolean constantTimeEquals(String left, String right) {
    return MessageDigest.isEqual(
        left.getBytes(StandardCharsets.UTF_8), right.getBytes(StandardCharsets.UTF_8));
  }

  private static VerificationResult invalidSyntaxResult(boolean hmacChecked, String errorMessage) {
    return new VerificationResult(
        false, false, hmacChecked, false, List.of(), List.of(), null, null, errorMessage);
  }

  private static VerificationResult missingIntegrityResult(boolean hmacChecked) {
    SectionDiff diff = new SectionDiff(INTEGRITY_SECTION, "present", null, false, "missing_integrity_section");
    return new VerificationResult(
        false,
        false,
        hmacChecked,
        false,
        List.of(INTEGRITY_SECTION),
        List.of(diff),
        null,
        null,
        "missing_integrity_section");
  }

  private static String buildErrorMessage(
      boolean valid, boolean hmacChecked, boolean hmacVerified, boolean hmacKeyRequired, Set<String> tampered) {
    if (valid) {
      return "";
    }
    if (hmacKeyRequired) {
      return "hmac_key_required";
    }
    if (hmacChecked && !hmacVerified) {
      return "hmac_verification_failed";
    }
    return "tampered_sections:" + String.join(",", tampered);
  }
}
