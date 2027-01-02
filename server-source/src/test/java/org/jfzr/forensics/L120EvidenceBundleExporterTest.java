// 【模块职责】验证 L120 Canonical JSON 确定性序列化、逐节篡改精确定位、HMAC 验签与畸形 JSON 防护。
// 【上游入口与下游输出】通过独立 main 入口运行全部断言；验证 L120CanonicalJson 与 L120BundleIntegrity 契约。
// 【线程模型与不变量】纯内存单线程确定性回归测试，不依赖外部数据库、网络或第三方测试框架。
// 【安全修改指南（供人类与轻量 AI 阅读）】新增节或编码规则时同步补充对应篡改与边界用例。
package org.jfzr.forensics;

import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.jfzr.forensics.L120BundleIntegrity.SealedBundle;
import org.jfzr.forensics.L120BundleIntegrity.SectionDiff;
import org.jfzr.forensics.L120BundleIntegrity.VerificationResult;
import org.jfzr.forensics.L120CanonicalJson.JsonSyntaxException;

/** Verification suite for L120CanonicalJson and L120BundleIntegrity. */
public final class L120EvidenceBundleExporterTest {
  private static final String TEST_HMAC_KEY = "l120-audit-signing-key-2026-secret";
  private static final String WRONG_HMAC_KEY = "l120-audit-signing-key-2026-WRONG!";

  private L120EvidenceBundleExporterTest() {}

  public static void main(String[] args) {
    testDeterminismAcrossInsertionOrders();
    testSingleCharTamperPinpointing();
    testHmacKeyVerificationAndOptionalMode();
    testFailClosedWhenHmacKeyOmitted();
    testIntegrityWhitelistAndSchemaVersionBinding();
    testNumericNormalizationAndEscaping();
    testMalformedJsonAndGuardrails();
    testLatencyBudget();
    System.out.println("L120_FORENSICS_ALL_PASSED");
  }

  private static void testDeterminismAcrossInsertionOrders() {
    Map<String, Object> orderA = buildSampleSections(false);
    Map<String, Object> orderB = buildSampleSections(true);
    SealedBundle sealedA = L120BundleIntegrity.sealBundle(orderA, TEST_HMAC_KEY);
    SealedBundle sealedB = L120BundleIntegrity.sealBundle(orderB, TEST_HMAC_KEY);

    check(Arrays.equals(sealedA.canonicalBytes(), sealedB.canonicalBytes()), "canonical bytes must match");
    String shaA = L120BundleIntegrity.sha256Hex(sealedA.canonicalBytes());
    String shaB = L120BundleIntegrity.sha256Hex(sealedB.canonicalBytes());
    check(shaA.equals(shaB), "bundle SHA-256 must match");
    check(sealedA.rootChainHash().equals(sealedB.rootChainHash()), "rootChainHash must match");
    check(sealedA.hmacSha256().equals(sealedB.hmacSha256()), "hmacSha256 must match");
    check(!sealedA.canonicalJson().contains(TEST_HMAC_KEY), "plaintext HMAC key must never appear in JSON");

    VerificationResult verified = L120BundleIntegrity.verifyBundle(sealedA.canonicalJson(), TEST_HMAC_KEY);
    check(verified.valid(), "sealed bundle must verify valid");
    check(verified.integrityValid(), "integrityValid must be true");
    check(verified.hmacChecked() && verified.hmacVerified(), "hmac must be checked and verified");
    check(verified.tamperedSections().isEmpty(), "tamperedSections must be empty");
  }

  private static void testSingleCharTamperPinpointing() {
    SealedBundle sealed = L120BundleIntegrity.sealBundle(buildSampleSections(false), TEST_HMAC_KEY);
    String json = sealed.canonicalJson();

    assertSingleSectionTamper(replaceOnce(json, "1735560000123", "1735560000124"), "meta", "meta timestamp");
    assertSingleSectionTamper(replaceOnce(json, "92.75", "92.76"), "signals", "signals score");
    assertSingleSectionTamper(replaceOnce(json, "SPEED_HACK", "SPEED_HACX"), "signals", "signals category");
    assertSingleSectionTamper(replaceOnce(json, "v2.4.1", "v2.4.2"), "policySnapshot", "policy version");
    assertSingleSectionTamper(replaceOnce(json, "0.85", "0.86"), "policySnapshot", "policy threshold");

    String flippedRoot = flipFirstHexChar(sealed.rootChainHash());
    assertSingleSectionTamper(
        replaceOnce(json, sealed.rootChainHash(), flippedRoot), "integrity", "integrity rootChainHash");

    String policyHash = sealed.sectionHashes().get("policySnapshot");
    assertSingleSectionTamper(
        replaceOnce(json, policyHash, flipFirstHexChar(policyHash)), "integrity", "integrity sectionHashes");

    String flippedHmac = flipFirstHexChar(sealed.hmacSha256());
    VerificationResult hmacTamper =
        L120BundleIntegrity.verifyBundle(replaceOnce(json, sealed.hmacSha256(), flippedHmac), TEST_HMAC_KEY);
    check(!hmacTamper.valid(), "tampered hmac must fail");
    check(!hmacTamper.hmacVerified(), "hmacVerified must be false on tampered hmac");
    check(hmacTamper.tamperedSections().equals(List.of("integrity")), "tampered hmac must pinpoint integrity");
  }

  private static void assertSingleSectionTamper(String tamperedJson, String expectedSection, String label) {
    VerificationResult result = L120BundleIntegrity.verifyBundle(tamperedJson, TEST_HMAC_KEY);
    check(!result.valid(), label + ": must be invalid");
    check(
        result.tamperedSections().equals(List.of(expectedSection)),
        label + ": expected [" + expectedSection + "] but got " + result.tamperedSections());
    if (!"integrity".equals(expectedSection)) {
      SectionDiff diff = findDiff(result.sectionDiffs(), expectedSection);
      check(diff != null && !diff.matched(), label + ": diff must mark section mismatched");
      check(diff.expectedHash() != null && diff.actualHash() != null, label + ": hashes must be populated");
    }
  }

  private static void testHmacKeyVerificationAndOptionalMode() {
    SealedBundle signed = L120BundleIntegrity.sealBundle(buildSampleSections(false), TEST_HMAC_KEY);
    VerificationResult wrongKey = L120BundleIntegrity.verifyBundle(signed.canonicalJson(), WRONG_HMAC_KEY);
    check(!wrongKey.valid(), "wrong HMAC key must fail");
    check(wrongKey.hmacChecked() && !wrongKey.hmacVerified(), "hmacVerified must be false for wrong key");
    check(wrongKey.errorMessage().contains("hmac"), "errorMessage must mention hmac failure");
    check(wrongKey.tamperedSections().contains("integrity"), "wrong key must report integrity");

    SealedBundle unsigned = L120BundleIntegrity.sealBundle(buildSampleSections(false), (String) null);
    check(unsigned.hmacSha256() == null, "unsigned bundle must omit hmacSha256");
    VerificationResult unsignedOk = L120BundleIntegrity.verifyBundle(unsigned.canonicalJson(), (String) null);
    check(unsignedOk.valid() && unsignedOk.integrityValid(), "unsigned bundle must verify without key");
    check(!unsignedOk.hmacChecked() && !unsignedOk.hmacVerified(), "hmacChecked must be false without key");

    VerificationResult unsignedMissingHmac =
        L120BundleIntegrity.verifyBundle(unsigned.canonicalJson(), TEST_HMAC_KEY);
    check(!unsignedMissingHmac.valid(), "unsigned bundle must fail when verifier requires HMAC key");
    check(unsignedMissingHmac.errorMessage().contains("hmac"), "missing hmac must report hmac failure");
  }

  private static void testFailClosedWhenHmacKeyOmitted() {
    SealedBundle signed = L120BundleIntegrity.sealBundle(buildSampleSections(false), TEST_HMAC_KEY);
    String flippedHmac = flipFirstHexChar(signed.hmacSha256());
    String tamperedJson = replaceOnce(signed.canonicalJson(), signed.hmacSha256(), flippedHmac);

    VerificationResult tamperedNoKey = L120BundleIntegrity.verifyBundle(tamperedJson, (String) null);
    check(!tamperedNoKey.valid(), "tampered signed bundle without key must fail closed");
    check(!tamperedNoKey.integrityValid(), "tampered signed bundle without key must mark integrityValid=false");
    check(!tamperedNoKey.hmacChecked() && !tamperedNoKey.hmacVerified(), "hmac flags must stay false without key");
    check(tamperedNoKey.tamperedSections().equals(List.of("integrity")), "must pinpoint integrity section");
    check("hmac_key_required".equals(tamperedNoKey.errorMessage()), "expected hmac_key_required");

    VerificationResult intactNoKey = L120BundleIntegrity.verifyBundle(signed.canonicalJson(), (String) null);
    check(!intactNoKey.valid(), "intact signed bundle without key must fail closed");
    check(!intactNoKey.integrityValid(), "intact signed bundle without key must mark integrityValid=false");
    check(intactNoKey.tamperedSections().equals(List.of("integrity")), "must pinpoint integrity section");
    check("hmac_key_required".equals(intactNoKey.errorMessage()), "expected hmac_key_required");

    String emptyHmacJson = replaceOnce(signed.canonicalJson(), "\"" + signed.hmacSha256() + "\"", "\"\"");
    VerificationResult emptyHmacNoKey = L120BundleIntegrity.verifyBundle(emptyHmacJson, (String) null);
    check(!emptyHmacNoKey.valid() && !emptyHmacNoKey.integrityValid(), "empty hmacSha256 without key must fail closed");
    check(emptyHmacNoKey.tamperedSections().equals(List.of("integrity")), "empty hmacSha256 must pinpoint integrity");
    check("hmac_key_required".equals(emptyHmacNoKey.errorMessage()), "empty hmacSha256 expected hmac_key_required");
  }

  private static void testIntegrityWhitelistAndSchemaVersionBinding() {
    SealedBundle signed = L120BundleIntegrity.sealBundle(buildSampleSections(false), TEST_HMAC_KEY);
    String signedJson = signed.canonicalJson();

    String injectedIntegrityKey =
        replaceOnce(signedJson, "\"hmacSha256\":", "\"forgedNote\":\"injected\",\"hmacSha256\":");
    VerificationResult unknownKeyRes = L120BundleIntegrity.verifyBundle(injectedIntegrityKey, TEST_HMAC_KEY);
    check(!unknownKeyRes.valid() && !unknownKeyRes.integrityValid(), "unknown integrity key must fail");
    check(unknownKeyRes.tamperedSections().equals(List.of("integrity")), "unknown integrity key must pinpoint integrity");

    String injectedSectionHashKey =
        replaceOnce(signedJson, "\"sectionHashes\":{", "\"sectionHashes\":{\"fakeSection\":\"deadbeef\",");
    VerificationResult extraHashRes = L120BundleIntegrity.verifyBundle(injectedSectionHashKey, TEST_HMAC_KEY);
    check(!extraHashRes.valid() && !extraHashRes.integrityValid(), "extra sectionHashes key must fail");
    check(extraHashRes.tamperedSections().equals(List.of("integrity")), "extra sectionHashes key must pinpoint integrity");

    String metaHash = signed.sectionHashes().get("meta");
    String nonStringHashJson = replaceOnce(signedJson, "\"meta\":\"" + metaHash + "\"", "\"meta\":12345");
    VerificationResult nonStringHashRes = L120BundleIntegrity.verifyBundle(nonStringHashJson, TEST_HMAC_KEY);
    check(!nonStringHashRes.valid() && !nonStringHashRes.integrityValid(), "non-string sectionHash must fail");
    check(nonStringHashRes.tamperedSections().equals(List.of("integrity")), "non-string sectionHash must pinpoint integrity");

    SealedBundle unsigned = L120BundleIntegrity.sealBundle(buildSampleSections(false), (String) null);
    String tamperedVersionJson =
        replaceOnce(
            unsigned.canonicalJson(),
            "\"integrity\":{\"rootChainHash\":\"" + unsigned.rootChainHash() + "\",\"schemaVersion\":\"l120.evidence.v1\"",
            "\"integrity\":{\"rootChainHash\":\"" + unsigned.rootChainHash() + "\",\"schemaVersion\":\"l120.evidence.v9\"");
    VerificationResult versionMismatch = L120BundleIntegrity.verifyBundle(tamperedVersionJson, (String) null);
    check(!versionMismatch.valid() && !versionMismatch.integrityValid(), "tampered integrity.schemaVersion must fail");
    check(versionMismatch.tamperedSections().equals(List.of("integrity")), "schemaVersion tamper must pinpoint integrity");
  }

  private static void testNumericNormalizationAndEscaping() {
    Map<String, Object> nums = new LinkedHashMap<>();
    nums.put("negZeroD", -0.0d);
    nums.put("posZeroD", 0.0d);
    nums.put("negZeroF", -0.0f);
    nums.put("negZeroBd", new BigDecimal("-0.000"));
    nums.put("tiny", 1e-7d);
    nums.put("wholeDouble", 100.0d);
    nums.put("trailingBd", new BigDecimal("12.3400"));
    nums.put("intVal", 42);
    nums.put("longVal", 1735560000123L);
    nums.put("text", "引号\"反斜杠\\换行\n制表\t控制\u0001中文申诉");

    String json = L120CanonicalJson.toCanonicalJson(nums);
    check(json.contains("\"negZeroD\":0.0"), "-0.0d must normalize to 0.0");
    check(json.contains("\"negZeroF\":0.0"), "-0.0f must normalize to 0.0");
    check(json.contains("\"negZeroBd\":0.0"), "-0.000 BigDecimal must normalize to 0.0");
    check(json.contains("\"tiny\":0.0000001"), "1e-7 must avoid scientific notation");
    check(json.contains("\"trailingBd\":12.34"), "trailing zeros must be stripped");
    check(json.contains("\\u0001"), "control chars < 0x20 must be escaped");

    Object reparsed = L120CanonicalJson.parse(json);
    String roundTripped = L120CanonicalJson.toCanonicalJson(reparsed);
    check(json.equals(roundTripped), "parse -> serialize round-trip must be byte-identical");

    expectSyntaxError(() -> L120CanonicalJson.toCanonicalJson(Double.NaN), "NaN");
    expectSyntaxError(() -> L120CanonicalJson.toCanonicalJson(Double.POSITIVE_INFINITY), "+Inf");
    expectSyntaxError(() -> L120CanonicalJson.toCanonicalJson(Float.NEGATIVE_INFINITY), "-Inf");
  }

  private static void testMalformedJsonAndGuardrails() {
    expectSyntaxError(() -> L120CanonicalJson.parse("{\"a\":1,\"a\":2}"), "duplicate keys");
    expectSyntaxError(() -> L120CanonicalJson.parse("{\"a\":1} trailing"), "trailing garbage");
    expectSyntaxError(() -> L120CanonicalJson.parse("{\"a\":\"bad\nline\"}"), "unescaped control char");
    expectSyntaxError(() -> L120CanonicalJson.parse("{\"a\":01}"), "leading zero");
    expectSyntaxError(() -> L120CanonicalJson.parse("{\"a\":1,}"), "trailing comma");

    String tooDeep = "[".repeat(33) + "1" + "]".repeat(33);
    expectSyntaxError(() -> L120CanonicalJson.parse(tooDeep), "max nesting depth");

    byte[] oversized = new byte[L120CanonicalJson.MAX_INPUT_BYTES + 1];
    expectSyntaxError(() -> L120CanonicalJson.parseBytes(oversized), "max input bytes");

    VerificationResult badBundle = L120BundleIntegrity.verifyBundle("{broken_json", TEST_HMAC_KEY);
    check(!badBundle.valid() && !badBundle.integrityValid(), "malformed bundle must return invalid result");
    check(badBundle.errorMessage().startsWith("invalid_json:"), "error must report invalid_json");
  }

  private static void testLatencyBudget() {
    Map<String, Object> sections = buildSampleSections(false);
    L120BundleIntegrity.sealBundle(sections, TEST_HMAC_KEY);
    int iterations = 20;
    long startNanos = System.nanoTime();
    for (int i = 0; i < iterations; i++) {
      SealedBundle sealed = L120BundleIntegrity.sealBundle(sections, TEST_HMAC_KEY);
      VerificationResult verified = L120BundleIntegrity.verifyBundle(sealed.canonicalJson(), TEST_HMAC_KEY);
      check(verified.valid(), "latency iteration must verify valid");
    }
    double avgMs = (System.nanoTime() - startNanos) / 1_000_000.0 / iterations;
    System.out.printf("L120_LATENCY avg=%.3fms (budget=50ms)%n", avgMs);
    check(avgMs < 50.0, "average seal+verify latency exceeded 50ms: " + avgMs);
  }

  private static Map<String, Object> buildSampleSections(boolean reverseOrder) {
    Map<String, Object> meta = orderedMap(reverseOrder,
        "caseId", "CASE-2026-0001",
        "exportedAtMs", 1735560000123L,
        "schemaVersion", "l120.evidence.v1");
    Map<String, Object> policy = orderedMap(reverseOrder,
        "policyVersion", "v2.4.1",
        "banThreshold", 0.85d,
        "zeroFloor", -0.0d);
    Map<String, Object> signalItem = orderedMap(reverseOrder,
        "category", "SPEED_HACK",
        "score", 92.75d,
        "ticks", 14);
    Map<String, Object> signals = orderedMap(reverseOrder,
        "count", 1,
        "items", List.of(signalItem));
    Map<String, Object> bans = orderedMap(reverseOrder, "active", true, "durationSec", 86400);
    Map<String, Object> session = orderedMap(reverseOrder, "accountId", 9001L, "zone", "town_01");
    Map<String, Object> telemetry = orderedMap(reverseOrder, "sampleRate", 1.0d, "dropped", 0);
    Map<String, Object> extensions = orderedMap(reverseOrder, "reviewer", "fairplay-audit", "tags", List.of("p9"));

    Map<String, Object> sections = reverseOrder ? new HashMap<>() : new LinkedHashMap<>();
    if (reverseOrder) {
      sections.put("forensicsExtensions", extensions);
      sections.put("telemetryReview", telemetry);
      sections.put("sessionSummary", session);
      sections.put("bans", bans);
      sections.put("signals", signals);
      sections.put("policySnapshot", policy);
      sections.put("meta", meta);
    } else {
      sections.put("meta", meta);
      sections.put("policySnapshot", policy);
      sections.put("signals", signals);
      sections.put("bans", bans);
      sections.put("sessionSummary", session);
      sections.put("telemetryReview", telemetry);
      sections.put("forensicsExtensions", extensions);
    }
    return sections;
  }

  private static Map<String, Object> orderedMap(boolean reverse, Object... kv) {
    Map<String, Object> map = new LinkedHashMap<>();
    if (reverse) {
      for (int i = kv.length - 2; i >= 0; i -= 2) {
        map.put((String) kv[i], kv[i + 1]);
      }
      return map;
    }
    for (int i = 0; i < kv.length; i += 2) {
      map.put((String) kv[i], kv[i + 1]);
    }
    return map;
  }

  private static String replaceOnce(String source, String target, String replacement) {
    int idx = source.indexOf(target);
    check(idx >= 0, "target not found in JSON: " + target);
    return source.substring(0, idx) + replacement + source.substring(idx + target.length());
  }

  private static String flipFirstHexChar(String hex) {
    char first = hex.charAt(0);
    char flipped = (first == '0') ? '1' : '0';
    return flipped + hex.substring(1);
  }

  private static SectionDiff findDiff(List<SectionDiff> diffs, String sectionName) {
    for (SectionDiff diff : diffs) {
      if (sectionName.equals(diff.sectionName())) {
        return diff;
      }
    }
    return null;
  }

  private static void expectSyntaxError(Runnable action, String label) {
    try {
      action.run();
      throw new AssertionError(label + ": expected JsonSyntaxException");
    } catch (JsonSyntaxException expected) {
      check(expected.getMessage() != null && !expected.getMessage().isEmpty(), label + ": empty error");
    }
  }

  private static void check(boolean condition, String message) {
    if (!condition) {
      throw new AssertionError(message);
    }
  }
}
