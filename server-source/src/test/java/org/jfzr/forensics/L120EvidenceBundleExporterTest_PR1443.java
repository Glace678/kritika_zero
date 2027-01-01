// 【模块职责】验证 L120 封签前确定性 PII 脱敏投影器与证据包导出器的零泄露、字节一致性及离线重放。
// 【上游入口与下游输出】直接作为独立测试主类运行，覆盖 APPEAL_REDACTED、INTERNAL_FULL、篡改检测与主诉脱敏。
// 【线程模型与不变量】纯内存确定性用例，不依赖外部数据库或网络；所有断言失败均抛出 AssertionError。
// 【安全修改指南（供人类与轻量 AI 阅读）】保持全文本 IPv4/IPv6 与非关联玩家零命中扫描及两次导出字节比对。

package org.jfzr.forensics;

import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import org.jfzr.fairplay.FairPlayEnforcementEngine;
import org.jfzr.fairplay.Signal;

public final class L120EvidenceBundleExporterTest_PR1443 {
  private static final Pattern IPV4_SCAN =
      Pattern.compile("(?<![0-9.])(\\d{1,3}\\.\\d{1,3}\\.\\d{1,3}\\.\\d{1,3})(?![0-9.])");
  private static final Pattern IPV6_SCAN =
      Pattern.compile("[0-9a-fA-F:]{2,}:[0-9a-fA-F:.]+");

  private static final byte[] TEST_HMAC_KEY =
      "l120-pr1443-audit-hmac-secret-2026".getBytes(StandardCharsets.UTF_8);

  private L120EvidenceBundleExporterTest_PR1443() {}

  public static void main(String[] args) {
    testAppealRedactedZeroLeakageAndReplay();
    testInternalFullAuditMode();
    testCrossSectionPseudonymConsistency();
    testTamperDetectionFailsIntegrity();
    testOptionalSubjectRedactionStillReplays();
    testHmacSigningAndFailClosedVerification();
    testKeyWhitelistParserGuardrailsAndSectionTampering();
    System.out.println("L120EvidenceBundleExporterTest_PR1443 PASSED (7/7)");
  }

  private static L120EvidenceBundleExporter.EvidenceCase sampleCase() {
    FairPlayEnforcementEngine.Policy policy = FairPlayEnforcementEngine.Policy.standard();
    List<L120EvidenceBundleExporter.SignalEntry> signals =
        List.of(
            new L120EvidenceBundleExporter.SignalEntry(
                1_700_000_000_000L, new Signal(Signal.Kind.SPEED, 35, 18.5, 10.0, false)),
            new L120EvidenceBundleExporter.SignalEntry(
                1_700_000_005_000L, new Signal(Signal.Kind.DAMAGE, 45, 9500.0, 4000.0, false)),
            new L120EvidenceBundleExporter.SignalEntry(
                1_700_000_010_000L, new Signal(Signal.Kind.CURRENCY, 50, 999999.0, 50000.0, true)));

    List<L120EvidenceBundleExporter.BanRecord> bans =
        List.of(
            new L120EvidenceBundleExporter.BanRecord(
                101L,
                1_700_000_020L,
                0L,
                "ACCOUNT",
                "victim_appeal_01",
                "auto_suspend_hard_currency",
                "system",
                true),
            new L120EvidenceBundleExporter.BanRecord(
                102L,
                1_700_000_021L,
                0L,
                "IP",
                "198.51.100.77",
                "shared_exit_node 192.0.2.88 and studio_mule_acc_99",
                "gm_audit",
                true),
            new L120EvidenceBundleExporter.BanRecord(
                103L,
                1_700_000_022L,
                0L,
                "IP",
                "2001:0db8:85a3:0000:0000:8a2e:0370:7334",
                "ipv6 relay 2001:db8::99",
                "gm_audit",
                true),
            new L120EvidenceBundleExporter.BanRecord(
                104L,
                1_700_000_023L,
                0L,
                "ACCOUNT",
                "studio_mule_acc_99",
                "linked_rmt_mule",
                "gm_audit",
                true),
            new L120EvidenceBundleExporter.BanRecord(
                105L,
                1_700_000_024L,
                0L,
                "CHARACTER",
                "90099",
                "mule_char_ban",
                "gm_audit",
                true));

    List<L120EvidenceBundleExporter.RmtEdge> rmt =
        List.of(
            new L120EvidenceBundleExporter.RmtEdge(
                "victim_appeal_01",
                10001L,
                "rmt_broker_acc_01",
                50001L,
                250_000L,
                1_700_000_001_000L,
                "trade via 198.51.100.77"),
            new L120EvidenceBundleExporter.RmtEdge(
                "rmt_broker_acc_01",
                50001L,
                "rmt_vault_acc_02",
                50002L,
                240_000L,
                1_700_000_002_000L,
                "handoff from [2001:db8::1]"));

    L120EvidenceBundleExporter.StudioCluster cluster =
        new L120EvidenceBundleExporter.StudioCluster(
            "cluster-L119-07",
            List.of("203.0.113.42", "2001:db8:85a3::8a2e:370:7334", "::ffff:198.51.100.77"),
            List.of(
                new L120EvidenceBundleExporter.ClusterMember(
                    "victim_appeal_01", 10001L, "203.0.113.42", "SUBJECT"),
                new L120EvidenceBundleExporter.ClusterMember(
                    "studio_bot_01", 60001L, "192.0.2.55", "FARMER"),
                new L120EvidenceBundleExporter.ClusterMember(
                    "studio_bot_02", 60002L, "2001:db8::1", "MULE")),
            "Cluster observed on 203.0.113.42 and 2001:db8::1 with studio_bot_01");

    return new L120EvidenceBundleExporter.EvidenceCase(
        "CASE-L120-2026-0001",
        1_700_000_100_000L,
        "victim_appeal_01",
        10001L,
        "203.0.113.42",
        policy,
        signals,
        bans,
        rmt,
        cluster);
  }

  private static void testAppealRedactedZeroLeakageAndReplay() {
    L120EvidenceBundleExporter.EvidenceCase sample = sampleCase();
    L120EvidenceBundleExporter.ExportedBundle export1 =
        L120EvidenceBundleExporter.export(sample, L120PiiRedactor.RedactionMode.APPEAL_REDACTED);
    L120EvidenceBundleExporter.ExportedBundle export2 =
        L120EvidenceBundleExporter.export(sample, L120PiiRedactor.RedactionMode.APPEAL_REDACTED);

    byte[] bytes1 = export1.canonicalJson().getBytes(StandardCharsets.UTF_8);
    byte[] bytes2 = export2.canonicalJson().getBytes(StandardCharsets.UTF_8);
    check(Arrays.equals(bytes1, bytes2), "redacted export must be 100% byte-identical");
    check(export1.redactedFieldCount() > 0, "redactedFieldCount must be > 0");

    String json = export1.canonicalJson();
    check(json.contains("\"redactionMode\":\"APPEAL_REDACTED\""), "meta redactionMode missing");
    check(json.contains("victim_appeal_01"), "subjectAccountId should be preserved");
    check(json.contains("10001"), "subjectCharacterId should be preserved");

    List<String> forbiddenPlaintexts =
        List.of(
            "203.0.113.42",
            "198.51.100.77",
            "192.0.2.88",
            "192.0.2.55",
            "2001:0db8:85a3:0000:0000:8a2e:0370:7334",
            "2001:db8:85a3::8a2e:370:7334",
            "2001:db8::99",
            "2001:db8::1",
            "::ffff:198.51.100.77",
            "studio_mule_acc_99",
            "rmt_broker_acc_01",
            "rmt_vault_acc_02",
            "studio_bot_01",
            "studio_bot_02",
            "50001",
            "50002",
            "60001",
            "60002",
            "90099");
    for (String secret : forbiddenPlaintexts) {
      check(!json.contains(secret), "PII leak detected for: " + secret);
    }

    assertZeroIpRegexHits(json);

    L120BundleIntegrity_PR1443.VerificationResult verify = L120BundleIntegrity_PR1443.verifyAndReplay(json);
    check(verify.integrityValid(), "integrity check failed: " + verify.failureReason());
    check(verify.replayValid(), "replay check failed: " + verify.failureReason());
    check(verify.passed(), "verifyAndReplay failed: " + verify.failureReason());
    check(
        verify.replayedGrade() == FairPlayEnforcementEngine.Grade.AUTO_SUSPEND,
        "expected AUTO_SUSPEND grade");
  }

  private static void testInternalFullAuditMode() {
    L120EvidenceBundleExporter.EvidenceCase sample = sampleCase();
    L120EvidenceBundleExporter.ExportedBundle internal =
        L120EvidenceBundleExporter.export(sample, L120PiiRedactor.RedactionMode.INTERNAL_FULL);
    L120EvidenceBundleExporter.ExportedBundle redacted =
        L120EvidenceBundleExporter.export(sample, L120PiiRedactor.RedactionMode.APPEAL_REDACTED);

    String json = internal.canonicalJson();
    check(json.contains("\"redactionMode\":\"INTERNAL_FULL\""), "INTERNAL_FULL mode not marked");
    check(internal.redactedFieldCount() == 0, "INTERNAL_FULL must have 0 redacted fields");
    check(json.contains("203.0.113.42"), "INTERNAL_FULL must retain raw IP");
    check(json.contains("rmt_broker_acc_01"), "INTERNAL_FULL must retain unrelated accounts");

    L120BundleIntegrity_PR1443.VerificationResult vInternal = L120BundleIntegrity_PR1443.verifyAndReplay(json);
    L120BundleIntegrity_PR1443.VerificationResult vRedacted =
        L120BundleIntegrity_PR1443.verifyAndReplay(redacted.canonicalJson());
    check(vInternal.passed(), "INTERNAL_FULL verifyAndReplay failed");
    check(
        Math.abs(vInternal.replayedScore() - vRedacted.replayedScore()) < 1e-9,
        "replayed scores must match between INTERNAL_FULL and APPEAL_REDACTED");
    check(
        vInternal.replayedGrade() == vRedacted.replayedGrade(),
        "replayed grades must match between INTERNAL_FULL and APPEAL_REDACTED");
  }

  @SuppressWarnings("unchecked")
  private static void testCrossSectionPseudonymConsistency() {
    L120EvidenceBundleExporter.EvidenceCase sample = sampleCase();
    L120EvidenceBundleExporter.ExportedBundle redacted =
        L120EvidenceBundleExporter.export(sample, L120PiiRedactor.RedactionMode.APPEAL_REDACTED);

    Map<String, Object> parsed = L120CanonicalJson_PR1443.parseObject(redacted.canonicalJson());
    List<Map<String, Object>> rmt = (List<Map<String, Object>>) parsed.get("rmtSubgraph");
    String edge0To = String.valueOf(rmt.get(0).get("toAccountId"));
    String edge1From = String.valueOf(rmt.get(1).get("fromAccountId"));
    check(edge0To.startsWith("redacted_player_"), "RMT counterparty must be pseudonymized");
    check(edge0To.length() == "redacted_player_".length() + 16, "player token must have 16 hex");
    check(edge0To.equals(edge1From), "same RMT counterparty must map to identical token");

    List<Map<String, Object>> bans = (List<Map<String, Object>>) parsed.get("bans");
    String ipv4BanToken = String.valueOf(bans.get(1).get("target_value"));
    String ipv6BanToken = String.valueOf(bans.get(2).get("target_value"));
    Map<String, Object> cluster = (Map<String, Object>) parsed.get("studioCluster");
    List<String> sharedIps = (List<String>) cluster.get("sharedIps");

    check(ipv4BanToken.startsWith("ip_") && ipv4BanToken.length() == 19, "ip token format");
    check(
        ipv4BanToken.equals(sharedIps.get(2)),
        "IPv4 and ::ffff:IPv4 must normalize to the same ip token");
    check(
        ipv6BanToken.equals(sharedIps.get(1)),
        "expanded and compressed IPv6 must normalize to the same ip token");

    String expectedIpToken =
        L120PiiRedactor.pseudonymizeIp("CASE-L120-2026-0001", "198.51.100.77");
    check(ipv4BanToken.equals(expectedIpToken), "ip token must match SHA-256 spec formula");
  }

  private static void testTamperDetectionFailsIntegrity() {
    L120EvidenceBundleExporter.EvidenceCase sample = sampleCase();
    String json =
        L120EvidenceBundleExporter.exportJson(
            sample, L120PiiRedactor.RedactionMode.APPEAL_REDACTED);
    String tampered = json.replace("\"weight\":35", "\"weight\":36");
    check(!tampered.equals(json), "tamper setup failed");

    L120BundleIntegrity_PR1443.VerificationResult result = L120BundleIntegrity_PR1443.verifyAndReplay(tampered);
    check(!result.integrityValid(), "tampered bundle must fail integrity check");
    check(!result.passed(), "tampered bundle must not pass");
  }

  private static void testOptionalSubjectRedactionStillReplays() {
    L120EvidenceBundleExporter.EvidenceCase sample = sampleCase();
    L120PiiRedactor.RedactionContext ctx =
        L120PiiRedactor.RedactionContext.appealRedacted(
            sample.caseId(), "custom-salt-99", sample.subjectAccountId(), sample.subjectCharacterId(), true);
    L120EvidenceBundleExporter.ExportedBundle exported =
        L120EvidenceBundleExporter.export(sample, ctx);

    String json = exported.canonicalJson();
    check(!json.contains("victim_appeal_01"), "subjectAccountId must be redacted when requested");
    check(!json.contains("10001"), "subjectCharacterId must be redacted when requested");
    L120BundleIntegrity_PR1443.VerificationResult verify = L120BundleIntegrity_PR1443.verifyAndReplay(json);
    check(verify.passed(), "subject-redacted bundle must still pass verifyAndReplay");
  }

  private static void testHmacSigningAndFailClosedVerification() {
    L120EvidenceBundleExporter.EvidenceCase sample = sampleCase();
    String signedJson =
        L120EvidenceBundleExporter.exportJson(
            sample, L120PiiRedactor.RedactionMode.APPEAL_REDACTED, TEST_HMAC_KEY);
    check(signedJson.contains("\"hmacSha256\":\""), "signed bundle must contain hmacSha256");

    L120BundleIntegrity_PR1443.VerificationResult ok =
        L120BundleIntegrity_PR1443.verifyAndReplay(signedJson, TEST_HMAC_KEY);
    check(ok.integrityValid() && ok.replayValid() && ok.passed(), "valid signed bundle must pass");

    byte[] wrongKey = "wrong-pr1443-hmac-key".getBytes(StandardCharsets.UTF_8);
    L120BundleIntegrity_PR1443.VerificationResult wrongRes =
        L120BundleIntegrity_PR1443.verifyAndReplay(signedJson, wrongKey);
    check(!wrongRes.integrityValid() && !wrongRes.passed(), "wrong HMAC key must fail");
    check(wrongRes.failureReason().contains("hmac"), "wrong key must report hmac failure");

    String tamperedHmac = replaceHmacWithAllF(signedJson);
    L120BundleIntegrity_PR1443.VerificationResult tamperedNoKey =
        L120BundleIntegrity_PR1443.verifyAndReplay(tamperedHmac, null);
    check(!tamperedNoKey.integrityValid() && !tamperedNoKey.passed(), "tampered HMAC without key must fail-closed");
    check(tamperedNoKey.failureReason().contains("hmac"), "tampered HMAC without key must mention hmac");

    L120BundleIntegrity_PR1443.VerificationResult signedNoKey =
        L120BundleIntegrity_PR1443.verifyAndReplay(signedJson);
    check(!signedNoKey.integrityValid() && !signedNoKey.passed(), "signed bundle without key must fail-closed");
    check(signedNoKey.failureReason().contains("hmac"), "signed bundle without key must mention hmac");

    String unsignedJson =
        L120EvidenceBundleExporter.exportJson(sample, L120PiiRedactor.RedactionMode.APPEAL_REDACTED);
    L120BundleIntegrity_PR1443.VerificationResult unsignedWithKey =
        L120BundleIntegrity_PR1443.verifyAndReplay(unsignedJson, TEST_HMAC_KEY);
    check(!unsignedWithKey.integrityValid() && !unsignedWithKey.passed(), "unsigned bundle with key must fail-closed");
    check(unsignedWithKey.failureReason().contains("hmac"), "missing hmac must mention hmac");
  }

  private static void testKeyWhitelistParserGuardrailsAndSectionTampering() {
    L120EvidenceBundleExporter.EvidenceCase sample = sampleCase();
    String signedJson =
        L120EvidenceBundleExporter.exportJson(
            sample, L120PiiRedactor.RedactionMode.APPEAL_REDACTED, TEST_HMAC_KEY);

    String topInjected = "{\"forgedNote\":\"innocent\"," + signedJson.substring(1);
    L120BundleIntegrity_PR1443.VerificationResult topRes =
        L120BundleIntegrity_PR1443.verifyAndReplay(topInjected, TEST_HMAC_KEY);
    check(!topRes.integrityValid() && !topRes.passed(), "top-level injected key must fail");
    check(topRes.failureReason().startsWith("unknown_top_level_key:"), "must report unknown top-level key");

    String integrityInjected =
        signedJson.replace("\"chainHash\":", "\"extra\":\"1\",\"chainHash\":");
    check(!integrityInjected.equals(signedJson), "integrity injection setup failed");
    L120BundleIntegrity_PR1443.VerificationResult integrityRes =
        L120BundleIntegrity_PR1443.verifyAndReplay(integrityInjected, TEST_HMAC_KEY);
    check(!integrityRes.integrityValid() && !integrityRes.passed(), "integrity injected key must fail");
    check(integrityRes.failureReason().startsWith("unknown_integrity_key:"), "must report unknown integrity key");

    L120BundleIntegrity_PR1443.VerificationResult dupKey =
        L120BundleIntegrity_PR1443.verifyAndReplay("{\"a\":1,\"a\":2}", TEST_HMAC_KEY);
    check(!dupKey.integrityValid() && !dupKey.passed(), "duplicate JSON key must fail");
    check(dupKey.failureReason().startsWith("invalid_json:"), "duplicate key must report invalid_json");

    String deepJson = "[".repeat(33) + "1" + "]".repeat(33);
    L120BundleIntegrity_PR1443.VerificationResult deepRes =
        L120BundleIntegrity_PR1443.verifyAndReplay(deepJson, TEST_HMAC_KEY);
    check(!deepRes.integrityValid() && !deepRes.passed(), "depth > 32 must fail safely");
    check(deepRes.failureReason().startsWith("invalid_json:"), "deep nesting must report invalid_json");

    assertSingleSectionTamper(signedJson, "1700000100000", "1700000100001", "meta");
    assertSingleSectionTamper(signedJson, "\"suspend\":100.0", "\"suspend\":101.0", "policySnapshot");
    assertSingleSectionTamper(signedJson, "\"weight\":35", "\"weight\":36", "signals");
    assertSingleSectionTamper(signedJson, "\"signalCount\":3", "\"signalCount\":4", "verdict");
  }

  private static void assertSingleSectionTamper(
      String signedJson, String target, String replacement, String expectedSection) {
    int idx = signedJson.indexOf(target);
    check(idx >= 0, "target not found: " + target);
    String tampered =
        signedJson.substring(0, idx) + replacement + signedJson.substring(idx + target.length());
    L120BundleIntegrity_PR1443.VerificationResult res =
        L120BundleIntegrity_PR1443.verifyAndReplay(tampered, TEST_HMAC_KEY);
    check(!res.integrityValid() && !res.passed(), expectedSection + " tamper must fail");
    check(
        ("section_hash_mismatch:" + expectedSection).equals(res.failureReason()),
        "expected section_hash_mismatch:" + expectedSection + " but got " + res.failureReason());
  }

  private static String replaceHmacWithAllF(String json) {
    String marker = "\"hmacSha256\":\"";
    int start = json.indexOf(marker);
    check(start >= 0, "hmacSha256 marker not found");
    int valStart = start + marker.length();
    int valEnd = json.indexOf('"', valStart);
    check(valEnd > valStart, "hmacSha256 value invalid");
    return json.substring(0, valStart) + "f".repeat(64) + json.substring(valEnd);
  }

  private static void assertZeroIpRegexHits(String json) {
    Matcher m4 = IPV4_SCAN.matcher(json);
    while (m4.find()) {
      String candidate = m4.group(1);
      check(!L120IpNormalizer.isIpv4Literal(candidate), "IPv4 regex leak: " + candidate);
    }
    Matcher m6 = IPV6_SCAN.matcher(json);
    while (m6.find()) {
      String candidate = m6.group();
      check(!L120IpNormalizer.isIpv6Literal(candidate), "IPv6 regex leak: " + candidate);
    }
  }

  private static void check(boolean condition, String message) {
    if (!condition) {
      throw new AssertionError(message);
    }
  }
}
