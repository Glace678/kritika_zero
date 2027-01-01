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
  private static final String TEST_REDACTION_SALT = "secret-appeal-salt-l120-2026";
  private static final Pattern IPV4_SCAN =
      Pattern.compile("(?<![0-9.])(\\d{1,3}\\.\\d{1,3}\\.\\d{1,3}\\.\\d{1,3})(?![0-9.])");
  private static final Pattern IPV6_SCAN =
      Pattern.compile("[0-9a-fA-F:]{2,}:[0-9a-fA-F:.]+");

  private L120EvidenceBundleExporterTest_PR1443() {}

  public static void main(String[] args) {
    testAppealRedactedZeroLeakageAndReplay();
    testInternalFullAuditMode();
    testCrossSectionPseudonymConsistency();
    testTamperDetectionFailsIntegrity();
    testOptionalSubjectRedactionStillReplays();
    testIpv6TrailingPunctuationAndNonIpPreservation();
    testIpv4LeadingZerosAndMalformedPrefixGuard();
    testAppealRedactedRejectsBlankOrCaseIdSalt();
    testBanActorAndNonStandardTargetTypesRedacted();
    System.out.println("L120EvidenceBundleExporterTest_PR1443 PASSED (9/9)");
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
        L120EvidenceBundleExporter.export(
            sample, L120PiiRedactor.RedactionMode.APPEAL_REDACTED, TEST_REDACTION_SALT);
    L120EvidenceBundleExporter.ExportedBundle export2 =
        L120EvidenceBundleExporter.export(
            sample, L120PiiRedactor.RedactionMode.APPEAL_REDACTED, TEST_REDACTION_SALT);

    byte[] bytes1 = export1.canonicalJson().getBytes(StandardCharsets.UTF_8);
    byte[] bytes2 = export2.canonicalJson().getBytes(StandardCharsets.UTF_8);
    check(Arrays.equals(bytes1, bytes2), "redacted export must be 100% byte-identical");
    check(export1.redactedFieldCount() > 0, "redactedFieldCount must be > 0");

    String json = export1.canonicalJson();
    check(json.contains("\"redactionMode\":\"APPEAL_REDACTED\""), "meta redactionMode missing");
    check(json.contains("victim_appeal_01"), "subjectAccountId should be preserved");
    check(json.contains("10001"), "subjectCharacterId should be preserved");
    check(json.contains("\"actor\":\"system\""), "system actor should be preserved");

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
            "gm_audit",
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
        L120EvidenceBundleExporter.export(
            sample, L120PiiRedactor.RedactionMode.APPEAL_REDACTED, TEST_REDACTION_SALT);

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
        L120EvidenceBundleExporter.export(
            sample, L120PiiRedactor.RedactionMode.APPEAL_REDACTED, TEST_REDACTION_SALT);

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
        L120PiiRedactor.pseudonymizeIp(TEST_REDACTION_SALT, "198.51.100.77");
    check(ipv4BanToken.equals(expectedIpToken), "ip token must match SHA-256 spec formula");
  }

  private static void testTamperDetectionFailsIntegrity() {
    L120EvidenceBundleExporter.EvidenceCase sample = sampleCase();
    String json =
        L120EvidenceBundleExporter.exportJson(
            sample, L120PiiRedactor.RedactionMode.APPEAL_REDACTED, TEST_REDACTION_SALT);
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

  private static void testIpv6TrailingPunctuationAndNonIpPreservation() {
    boolean[] changed = new boolean[1];
    String input = "Connected from 2001:db8::1. Also 2001:db8::2: ok";
    String out =
        L120IpNormalizer.replaceIpsInText(
            input, raw -> L120PiiRedactor.pseudonymizeIp(TEST_REDACTION_SALT, raw), changed);
    String tok1 = L120PiiRedactor.pseudonymizeIp(TEST_REDACTION_SALT, "2001:db8::1");
    String tok2 = L120PiiRedactor.pseudonymizeIp(TEST_REDACTION_SALT, "2001:db8::2");
    check(changed[0], "IPv6 with trailing punctuation must be replaced");
    check(
        out.equals("Connected from " + tok1 + ". Also " + tok2 + ": ok"),
        "trailing punctuation must be preserved: " + out);

    boolean[] compressedChanged = new boolean[1];
    String compressed = "Net 2001:db8:: and 2001:db8::. plus [2001:db8::]:443 [2001:db8::1]:8080";
    String outCompressed =
        L120IpNormalizer.replaceIpsInText(
            compressed,
            raw -> L120PiiRedactor.pseudonymizeIp(TEST_REDACTION_SALT, raw),
            compressedChanged);
    String tokPrefix = L120PiiRedactor.pseudonymizeIp(TEST_REDACTION_SALT, "2001:db8::");
    check(compressedChanged[0], "compressed IPv6 variants must be replaced");
    check(
        outCompressed.equals(
            "Net "
                + tokPrefix
                + " and "
                + tokPrefix
                + ". plus "
                + tokPrefix
                + ":443 "
                + tok1
                + ":8080"),
        "compressed/bracketed IPv6 output mismatch: " + outCompressed);

    boolean[] nonIpChanged = new boolean[1];
    String nonIp = "Time 12:34:56 and code err:01:02 stay intact.";
    String outNonIp =
        L120IpNormalizer.replaceIpsInText(
            nonIp, raw -> L120PiiRedactor.pseudonymizeIp(TEST_REDACTION_SALT, raw), nonIpChanged);
    check(!nonIpChanged[0] && outNonIp.equals(nonIp), "non-IP text must remain untouched");
  }

  private static void testIpv4LeadingZerosAndMalformedPrefixGuard() {
    check("10.0.0.1".equals(L120IpNormalizer.normalizeIp("010.000.000.001")), "IPv4 leading zeros");
    check(
        "10.0.0.1".equals(L120IpNormalizer.normalizeIp("::ffff:010.000.000.001")),
        "::ffff: IPv4 leading zeros");
    check(
        "10.0.0.1".equals(L120IpNormalizer.normalizeIp("0:0:0:0:0:ffff:010.000.000.001")),
        "expanded IPv4-mapped IPv6 leading zeros");
    check(
        L120PiiRedactor.pseudonymizeIp(TEST_REDACTION_SALT, "010.000.000.001")
            .equals(L120PiiRedactor.pseudonymizeIp(TEST_REDACTION_SALT, "10.0.0.1")),
        "leading-zero IPv4 must map to same pseudonym");
    check(!L120IpNormalizer.isIpv6Literal(":1.2.3.4"), "single-colon :1.2.3.4 must be rejected");
    check(!L120IpNormalizer.isIpv6Literal(":0::1.2.3.4"), "single-colon :0::1.2.3.4 rejected");
    check(
        !L120IpNormalizer.isIpv6Literal(":1:2:3:4:5:6:1.2.3.4"),
        "single-colon 6-group IPv4-mapped must be rejected");
  }

  private static void testAppealRedactedRejectsBlankOrCaseIdSalt() {
    L120EvidenceBundleExporter.EvidenceCase sample = sampleCase();
    expectIllegalArg(
        () -> L120EvidenceBundleExporter.export(sample, L120PiiRedactor.RedactionMode.APPEAL_REDACTED),
        "2-arg APPEAL_REDACTED export must fail");
    expectIllegalArg(
        () ->
            L120EvidenceBundleExporter.export(
                sample, L120PiiRedactor.RedactionMode.APPEAL_REDACTED, null),
        "null salt must fail");
    expectIllegalArg(
        () ->
            L120EvidenceBundleExporter.export(
                sample, L120PiiRedactor.RedactionMode.APPEAL_REDACTED, "   "),
        "blank salt must fail");
    expectIllegalArg(
        () ->
            L120EvidenceBundleExporter.export(
                sample, L120PiiRedactor.RedactionMode.APPEAL_REDACTED, sample.caseId()),
        "salt == caseId must fail");
    expectIllegalArg(
        () ->
            L120PiiRedactor.RedactionContext.appealRedacted(
                sample.caseId(), sample.caseId(), sample.subjectAccountId(), sample.subjectCharacterId()),
        "RedactionContext with salt == caseId must fail");
  }

  @SuppressWarnings("unchecked")
  private static void testBanActorAndNonStandardTargetTypesRedacted() {
    L120EvidenceBundleExporter.EvidenceCase base = sampleCase();
    List<L120EvidenceBundleExporter.BanRecord> extendedBans =
        List.of(
            new L120EvidenceBundleExporter.BanRecord(
                201L, 1_700_000_030L, 0L, "DEVICE", "DEV-HWID-99887766",
                "Connected from 2001:db8::1. Also 2001:db8::2: ok", "gm_lead_07", true),
            new L120EvidenceBundleExporter.BanRecord(
                202L, 1_700_000_031L, 0L, "CUSTOM", "custom-secret@example.com",
                "auto_rule", "system", true));
    L120EvidenceBundleExporter.EvidenceCase customCase =
        new L120EvidenceBundleExporter.EvidenceCase(
            base.caseId(), base.exportedAtEpochMs(), base.subjectAccountId(),
            base.subjectCharacterId(), base.subjectRemoteIp(), base.policySnapshot(),
            base.signals(), extendedBans, base.rmtSubgraph(), base.studioCluster());

    L120EvidenceBundleExporter.ExportedBundle exported =
        L120EvidenceBundleExporter.export(
            customCase, L120PiiRedactor.RedactionMode.APPEAL_REDACTED, TEST_REDACTION_SALT);
    String json = exported.canonicalJson();
    check(!json.contains("DEV-HWID-99887766"), "DEVICE target_value leaked");
    check(!json.contains("custom-secret@example.com"), "CUSTOM target_value leaked");
    check(!json.contains("gm_lead_07"), "GM actor leaked");
    check(!json.contains("2001:db8::1") && !json.contains("2001:db8::2"), "IPv6 leaked in reason");
    assertZeroIpRegexHits(json);

    Map<String, Object> parsed = L120CanonicalJson_PR1443.parseObject(json);
    List<Map<String, Object>> bans = (List<Map<String, Object>>) parsed.get("bans");
    check(String.valueOf(bans.get(0).get("target_value")).startsWith("redacted_target_"), "DEVICE");
    check(String.valueOf(bans.get(0).get("actor")).startsWith("redacted_actor_"), "GM actor token");
    check(String.valueOf(bans.get(1).get("target_value")).startsWith("redacted_target_"), "CUSTOM");
    check("system".equals(bans.get(1).get("actor")), "system actor preserved");
    check(L120BundleIntegrity_PR1443.verifyAndReplay(json).passed(), "verifyAndReplay must pass");
  }

  private static void expectIllegalArg(Runnable action, String message) {
    try {
      action.run();
    } catch (IllegalArgumentException expected) {
      return;
    }
    throw new AssertionError(message);
  }

  private static void assertZeroIpRegexHits(String json) {
    Matcher m4 = IPV4_SCAN.matcher(json);
    while (m4.find()) {
      String candidate = m4.group(1);
      check(!L120IpNormalizer.isIpv4Literal(candidate), "IPv4 regex leak: " + candidate);
    }
    Matcher m6 = IPV6_SCAN.matcher(json);
    while (m6.find()) {
      String candidate = m6.group().replaceAll("[.]+$", "");
      if (candidate.endsWith(":") && !candidate.endsWith("::")) {
        candidate = candidate.substring(0, candidate.length() - 1);
      }
      check(!L120IpNormalizer.isIpv6Literal(candidate), "IPv6 regex leak: " + candidate);
    }
  }

  private static void check(boolean condition, String message) {
    if (!condition) {
      throw new AssertionError(message);
    }
  }
}
