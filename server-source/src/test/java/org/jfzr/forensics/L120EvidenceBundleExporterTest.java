// 【模块职责】验证 L120 Canonical JSON 确定性序列化、逐节篡改精确定位、HMAC 验签与畸形 JSON 防护。
// 【上游入口与下游输出】通过独立 main 入口运行全部断言；验证 L120CanonicalJson 与 L120BundleIntegrity 契约。
// 【线程模型与不变量】纯内存单线程确定性回归测试，不依赖外部数据库、网络或第三方测试框架。
// 【安全修改指南（供人类与轻量 AI 阅读）】新增节或编码规则时同步补充对应篡改与边界用例。
package org.jfzr.forensics;

import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.PreparedStatement;
import java.sql.Statement;
import java.util.Arrays;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.jfzr.fairplay.FairPlayBanStore;
import org.jfzr.fairplay.FairPlayEnforcementEngine;
import org.jfzr.fairplay.Signal;
import org.jfzr.forensics.L120BundleIntegrity.SealedBundle;
import org.jfzr.forensics.L120BundleIntegrity.SectionDiff;
import org.jfzr.forensics.L120BundleIntegrity.VerificationResult;
import org.jfzr.forensics.L120CanonicalJson.JsonSyntaxException;
import org.jfzr.forensics.L120EvidenceBundleExporter.UnifiedExportResult;
import org.jfzr.forensics.L120EvidenceBundleModels_PR1444.CaseRequest;
import org.jfzr.forensics.L120EvidenceBundleModels_PR1444.ExportInputs;
import org.jfzr.forensics.L120EvidenceBundleModels_PR1444.ExtensionSlice;
import org.jfzr.forensics.L120EvidenceBundleModels_PR1444.ForensicsExtensionsInput;
import org.jfzr.forensics.L120EvidenceBundleModels_PR1444.RedactionMode;
import org.jfzr.forensics.L120EvidenceBundleModels_WT6.CrossEvidenceItem;
import org.jfzr.forensics.L120EvidenceBundleModels_WT6.ReplayConfidence;
import org.jfzr.forensics.L120EvidenceBundleModels_WT6.VerificationReport;

/** Verification suite for L120CanonicalJson and L120BundleIntegrity. */
public final class L120EvidenceBundleExporterTest {
  private static final String TEST_HMAC_KEY = "l120-audit-signing-key-2026-secret";
  private static final String WRONG_HMAC_KEY = "l120-audit-signing-key-2026-WRONG!";

  private L120EvidenceBundleExporterTest() {}

  public static void main(String[] args) throws Exception {
    testDeterminismAcrossInsertionOrders();
    testSingleCharTamperPinpointing();
    testHmacKeyVerificationAndOptionalMode();
    testNumericNormalizationAndEscaping();
    testMalformedJsonAndGuardrails();
    testLatencyBudget();
    testUnifiedEndToEndPipeline();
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

  private static void testUnifiedEndToEndPipeline() throws Exception {
    Class.forName("org.sqlite.JDBC");
    long baseSec = 1_735_560_000L;
    long baseMs = baseSec * 1000L;
    long owner = 42001L;
    String subjectAcc = "subject_player_01";
    FairPlayEnforcementEngine.Policy policy = FairPlayEnforcementEngine.Policy.standard();

    L116ForensicsModels.ForensicsReport l116 = buildSampleL116Report(subjectAcc);
    L117ForensicReport l117 = buildSampleL117Report(baseMs);
    List<L118OutlierVerdict> l118 = buildSampleL118Verdicts(owner);
    List<L119ForensicsModels.BotClusterReport> l119 = buildSampleL119Reports(subjectAcc);

    List<CrossEvidenceItem> crossItems =
        L120ForensicsExtensionAdapters.buildCrossEvidenceItems(l116, l117, l118, l119, baseMs + 5000L);
    check(crossItems.size() == 4, "all 4 L116-L119 cross evidence items must be adapted");

    UnifiedExportResult internalFull;
    UnifiedExportResult appealRedacted;
    UnifiedExportResult appealRedactedRepeat;
    UnifiedExportResult shuffledMetricsExport;
    try (Connection conn = DriverManager.getConnection("jdbc:sqlite::memory:")) {
      seedUnifiedSqliteCase(conn, policy, owner, subjectAcc, baseSec, baseMs);
      try (Statement stmt = conn.createStatement()) {
        stmt.execute("PRAGMA query_only = ON");
      }

      CaseRequest req =
          new CaseRequest(
              "CASE-L120-UNIFIED-001",
              subjectAcc,
              owner,
              baseMs,
              baseMs + 60_000L,
              RedactionMode.NONE,
              TEST_HMAC_KEY);
      ForensicsExtensionsInput extInput =
          L120ForensicsExtensionAdapters.buildExtensionsInput(l116, l117, l118, l119, baseMs + 5000L);
      ExportInputs inputs = new ExportInputs(null, policy, List.of(), extInput);

      internalFull =
          L120EvidenceBundleExporter.exportUnified(
              conn, req, inputs, baseMs + 10_000L, L120PiiRedactor.RedactionMode.INTERNAL_FULL);
      appealRedacted =
          L120EvidenceBundleExporter.exportUnified(
              conn, req, inputs, baseMs + 10_000L, L120PiiRedactor.RedactionMode.APPEAL_REDACTED);
      appealRedactedRepeat =
          L120EvidenceBundleExporter.exportUnified(
              conn, req, inputs, baseMs + 10_000L, L120PiiRedactor.RedactionMode.APPEAL_REDACTED);

      // Shuffle ExtensionSlice.metrics insertion order and verify byte-identical Canonical JSON & rootChainHash
      ForensicsExtensionsInput shuffledExt = buildShuffledMetricsInput(extInput);
      ExportInputs shuffledInputs = new ExportInputs(null, policy, List.of(), shuffledExt);
      shuffledMetricsExport =
          L120EvidenceBundleExporter.exportUnified(
              conn, req, shuffledInputs, baseMs + 10_000L, L120PiiRedactor.RedactionMode.INTERNAL_FULL);
    }

    // 1. Determinism across unordered ExtensionSlice.metrics insertion orders & repeat redacted export
    check(
        Arrays.equals(internalFull.canonicalBytes(), shuffledMetricsExport.canonicalBytes()),
        "shuffled ExtensionSlice.metrics must produce byte-identical Canonical JSON");
    check(
        L120EvidenceBundleCodec_PR1444.toJson(internalFull.sourceBundle())
            .equals(L120EvidenceBundleCodec_PR1444.toJson(shuffledMetricsExport.sourceBundle())),
        "L120EvidenceBundleCodec_PR1444.toJson must be deterministic for unordered metrics");
    check(
        internalFull.rootChainHash().equals(shuffledMetricsExport.rootChainHash()),
        "shuffled ExtensionSlice.metrics must produce identical rootChainHash");
    check(
        Arrays.equals(appealRedacted.canonicalBytes(), appealRedactedRepeat.canonicalBytes()),
        "repeated APPEAL_REDACTED export must be byte-identical");

    // 2. APPEAL_REDACTED hides IP & third-party accounts while leaving signals & policySnapshot untouched
    String redactedJson = appealRedacted.canonicalJson();
    check(appealRedacted.redactedFieldCount() > 0, "APPEAL_REDACTED must redact PII fields");
    check(!redactedJson.contains("198.51.100.44"), "IPv4 in ban reason must be redacted");
    check(!redactedJson.contains("mule_third_party_99"), "third-party account in L116/ban must be redacted");
    check(!redactedJson.contains("studio_peer_bot_02"), "third-party studio member in L119 must be redacted");
    check(redactedJson.contains(subjectAcc), "subject account preserved when redactSubject=false");
    check(
        internalFull.sectionHashes().get("signals").equals(appealRedacted.sectionHashes().get("signals")),
        "signals section must remain byte-identical after PII redaction");
    check(
        internalFull.sectionHashes().get("policySnapshot").equals(appealRedacted.sectionHashes().get("policySnapshot")),
        "policySnapshot section must remain byte-identical after PII redaction");

    // 3. Per-section SHA-256, rootChainHash, HMAC verification and single-section tamper pinpointing
    check(internalFull.sectionHashes().size() == 7, "must hash all 7 standard sections");
    check(internalFull.hmacSha256() != null && !internalFull.hmacSha256().isEmpty(), "HMAC must be present");
    check(!internalFull.canonicalJson().contains(TEST_HMAC_KEY), "HMAC key must never leak into JSON");

    VerificationResult fullVerify = L120BundleIntegrity.verifyBundle(internalFull.canonicalJson(), TEST_HMAC_KEY);
    check(fullVerify.valid() && fullVerify.hmacVerified(), "INTERNAL_FULL bundle must verify valid with HMAC");
    assertSingleSectionTamper(
        replaceOnce(internalFull.canonicalJson(), "L116 RMT graph:", "L116 RMT grapX:"),
        "forensicsExtensions",
        "unified forensicsExtensions tamper");
    assertSingleSectionTamper(
        replaceOnce(internalFull.canonicalJson(), "198.51.100.44", "198.51.100.45"),
        "bans",
        "unified bans tamper");

    // 4. Offline verifyAndReplay with zero database connection for both INTERNAL_FULL and APPEAL_REDACTED
    byte[] hmacBytes = TEST_HMAC_KEY.getBytes(StandardCharsets.UTF_8);
    VerificationReport fullReplay =
        L120EvidenceBundleVerifier.verifyAndReplay(internalFull.canonicalJson(), hmacBytes, policy);
    check(fullReplay.integrityValid() && fullReplay.hmacVerified(), "offline full integrity + HMAC must pass");
    check(fullReplay.replayMatched(), "offline full replay must match recorded verdict");
    check(fullReplay.replayConfidence() == ReplayConfidence.EXACT, "offline full replay must be EXACT");
    check(fullReplay.maxScoreDelta() <= 1e-9, "offline full replay score delta <= 1e-9");
    check(fullReplay.replayedFinalGrade() == FairPlayEnforcementEngine.Grade.AUTO_SUSPEND, "expected AUTO_SUSPEND");
    check(!fullReplay.singleEvidenceIsolationRisk(), "L116-L119 cross-corroboration must clear isolation risk");

    VerificationReport redactedReplay =
        L120EvidenceBundleExporter.verifyAndReplay(redactedJson, TEST_HMAC_KEY, policy);
    check(redactedReplay.integrityValid() && redactedReplay.hmacVerified(), "offline redacted integrity + HMAC must pass");
    check(redactedReplay.replayMatched(), "offline redacted replay must match recorded verdict");
    check(redactedReplay.replayedFinalGrade() == fullReplay.replayedFinalGrade(), "redacted replay grade must match");
  }

  private static void seedUnifiedSqliteCase(
      Connection conn,
      FairPlayEnforcementEngine.Policy policy,
      long owner,
      String subjectAcc,
      long baseSec,
      long baseMs)
      throws Exception {
    FairPlayBanStore.ensureSchema(conn);
    FairPlayEnforcementEngine engine = new FairPlayEnforcementEngine(policy);
    FairPlayEnforcementEngine.journal(
        conn, engine.assessMonotonic(owner, baseMs + 1000L, new Signal(Signal.Kind.SPEED, 34, 18.0, 10.0, false)));
    FairPlayEnforcementEngine.journal(
        conn, engine.assessMonotonic(owner, baseMs + 3000L, new Signal(Signal.Kind.DAMAGE, 100, 99000.0, 4000.0, true)));
    String banSql =
        "INSERT INTO p9_fairplay_bans(created_at,expires_at,target_type,target_value,reason,actor,active,unbanned_at,unbanned_by)"
            + " VALUES(?,?,?,?,?,?,?,?,?)";
    try (PreparedStatement stmt = conn.prepareStatement(banSql)) {
      stmt.setLong(1, baseSec + 4L);
      stmt.setLong(2, 0L);
      stmt.setString(3, "ACCOUNT");
      stmt.setString(4, subjectAcc);
      stmt.setString(5, "linked exit ip 198.51.100.44 and mule_third_party_99");
      stmt.setString(6, "fairplay-engine");
      stmt.setInt(7, 1);
      stmt.setNull(8, java.sql.Types.INTEGER);
      stmt.setString(9, null);
      stmt.executeUpdate();
    }
  }

  private static L116ForensicsModels.ForensicsReport buildSampleL116Report(String subjectAcc) {
    return new L116ForensicsModels.ForensicsReport(
        42,
        5,
        8,
        1,
        List.of(
            new L116ForensicsModels.StarHubHit(
                "mule_third_party_99", 18, 2, 9.0, 0.85, 0.25, 5_000_000L, 400_000L, 0.92, List.of(subjectAcc))),
        List.of(
            new L116ForensicsModels.WashCycleHit(
                List.of(subjectAcc, "mule_third_party_99"), List.of(9001L, 9002L), 2, 120_000L, 500_000L, 520_000L, 0.96, 0.88)),
        List.of(
            new L116ForensicsModels.AuctionOutlierHit(
                9003L, 1_735_560_002_000L, subjectAcc, "mule_third_party_99", "junk_item_01", 77L, 2_000_000L, 1000.0, 100.0, 2000.0, 19.0, true, 0.95)),
        List.of(
            new L116ForensicsModels.AccountTaintResult(
                subjectAcc, 0.78, 2_000_000.0, 2_560_000.0, 1, List.of("AUCTION_OUTLIER"))),
        new L116ForensicsModels.EvidenceSubgraph(List.of(), List.of()));
  }

  private static L117ForensicReport buildSampleL117Report(long baseMs) {
    return new L117ForensicReport(
        120,
        118,
        2,
        1.002,
        0.999,
        1.005,
        3.4,
        List.of(
            new L117ForensicReport.AnomalySegment(
                L117ForensicReport.AnomalyType.MICRO_SPEED_HACK,
                baseMs + 500L,
                baseMs + 2500L,
                10,
                25,
                1.85,
                1.72,
                1.98,
                3.4,
                0.96,
                List.of(10, 11, 12))));
  }

  private static List<L118OutlierVerdict> buildSampleL118Verdicts(long owner) {
    return List.of(
        new L118OutlierVerdict(
            "run-l118-01",
            owner,
            new L118StageClearSample_PR1487.BucketKey("stage_401", "MYTHIC", "WARRIOR", 8),
            9200L,
            15000L,
            -4.8,
            5.1,
            -2.1,
            0.0002,
            1.45,
            1.32,
            true,
            true,
            Set.of(
                L118OutlierVerdict.FlagReason.PHYSICAL_TRAVERSAL_BREACH,
                L118OutlierVerdict.FlagReason.ROBUST_DPS_OUTLIER)));
  }

  private static List<L119ForensicsModels.BotClusterReport> buildSampleL119Reports(String subjectAcc) {
    return List.of(
        new L119ForensicsModels.BotClusterReport(
            "CLUSTER-L119-01",
            List.of(subjectAcc, "studio_peer_bot_02", "studio_peer_bot_03"),
            0.94,
            List.of(new L119ForensicsModels.SyncEvidencePair(subjectAcc, "studio_peer_bot_02", 14, 18.5, 0.96, 0.91)),
            Map.of("syncRatio", 0.91, "avgBotLikelihood", 0.89)));
  }

  private static ForensicsExtensionsInput buildShuffledMetricsInput(ForensicsExtensionsInput orig) {
    ExtensionSlice s116 = orig.l116RmtGraph();
    Map<String, Object> reversedMetrics = new LinkedHashMap<>();
    List<String> keys = new java.util.ArrayList<>(s116.metrics().keySet());
    java.util.Collections.reverse(keys);
    for (String k : keys) {
      reversedMetrics.put(k, s116.metrics().get(k));
    }
    ExtensionSlice shuffled116 =
        ExtensionSlice.present(
            s116.engineId(), s116.capturedAtMs(), s116.summary(), reversedMetrics, s116.findings());
    return new ForensicsExtensionsInput(
        shuffled116, orig.l117Kinematics(), orig.l118DungeonStats(), orig.l119StudioCluster());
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
