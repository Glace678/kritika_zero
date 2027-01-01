// 【模块职责】负责 L120 证据包的规范化 Map/JSON 编码、账号脱敏及 SHA-256/HMAC-SHA256 完整性验签。
// 【上游入口与下游输出】L120EvidenceBundleModels_PR1444 与 L120EvidenceBundleExporter_PR1444 调用编码和签名辅助方法，输出规范 JSON 或验签结果。
// 【线程模型与不变量】无状态纯函数；使用恒定时间字节比较校验摘要与 HMAC，绝不泄露原始 hmacKey。
// 【安全修改指南（供人类与轻量 AI 阅读）】增减模型字段时同步更新对应映射方法；修改后运行 L120EvidenceBundleExporter_PR1444Test。

package org.jfzr.forensics;

import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.security.MessageDigest;
import java.util.Collections;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Objects;
import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import org.jfzr.forensics.L120EvidenceBundleModels_PR1444.*;

/** Canonical Map/JSON serialization, redaction, and SHA-256/HMAC integrity codec for L120. */
public final class L120EvidenceBundleCodec_PR1444 {
  private L120EvidenceBundleCodec_PR1444() {}

  public static String toJson(EvidenceBundle bundle) {
    Objects.requireNonNull(bundle, "bundle");
    return L120CanonicalJson.toCanonicalJson(toCanonicalMap(bundle));
  }

  public static L120BundleIntegrity.SealedBundle sealBundle(
      EvidenceBundle bundle, String hmacKey) {
    Objects.requireNonNull(bundle, "bundle");
    return L120BundleIntegrity.sealBundle(toCanonicalPayloadMap(bundle), hmacKey);
  }

  public static L120BundleIntegrity.VerificationResult verifySealedJson(
      String bundleJson, String hmacKey) {
    return L120BundleIntegrity.verifyBundle(bundleJson, hmacKey);
  }

  public static Map<String, Object> toCanonicalPayloadMap(EvidenceBundle bundle) {
    Objects.requireNonNull(bundle, "bundle");
    return orderedMap(
        "meta", metaPayloadMap(bundle.meta()),
        "signals", signalSectionMap(bundle.signals()),
        "policySnapshot", policySnapshotMap(bundle.policySnapshot()),
        "bans", banSectionMap(bundle.bans()),
        "sessionSummary", sessionSummaryMap(bundle.sessionSummary()),
        "telemetryReview", telemetryReviewMap(bundle.telemetryReview()),
        "forensicsExtensions", extensionsSectionMap(bundle.forensicsExtensions()));
  }

  public static Map<String, Object> toCanonicalMap(EvidenceBundle bundle) {
    Objects.requireNonNull(bundle, "bundle");
    return orderedMap(
        "meta", metaMap(bundle.meta()),
        "signals", signalSectionMap(bundle.signals()),
        "policySnapshot", policySnapshotMap(bundle.policySnapshot()),
        "bans", banSectionMap(bundle.bans()),
        "sessionSummary", sessionSummaryMap(bundle.sessionSummary()),
        "telemetryReview", telemetryReviewMap(bundle.telemetryReview()),
        "forensicsExtensions", extensionsSectionMap(bundle.forensicsExtensions()));
  }

  public static boolean verifyIntegrity(EvidenceBundle bundle, String hmacKey) {
    Objects.requireNonNull(bundle, "bundle");
    String safeKey = hmacKey == null ? "" : hmacKey;
    Map<String, Object> sections = toCanonicalPayloadMap(bundle);
    L120BundleIntegrity.SealedBundle recomputed =
        L120BundleIntegrity.sealBundle(sections, safeKey);
    Map<String, Object> candidate = new LinkedHashMap<>(sections);
    Map<String, Object> integrity = new LinkedHashMap<>();
    integrity.put("schemaVersion", bundle.meta().schemaVersion());
    integrity.put("sectionHashes", recomputed.sectionHashes());
    integrity.put("rootChainHash", bundle.meta().bundleDigestSha256());
    if (!bundle.meta().hmacSha256().isEmpty()) {
      integrity.put("hmacSha256", bundle.meta().hmacSha256());
    }
    candidate.put(L120BundleIntegrity.INTEGRITY_SECTION, integrity);
    L120BundleIntegrity.VerificationResult result =
        L120BundleIntegrity.verifyBundle(L120CanonicalJson.toCanonicalJson(candidate), safeKey);
    if (!result.valid()) {
      return false;
    }
    if (safeKey.isEmpty()) {
      return bundle.meta().hmacSha256().isEmpty();
    }
    return result.hmacVerified();
  }

  static EvidenceBundle signBundle(EvidenceBundle unsignedBundle, String hmacKey) {
    String safeKey = hmacKey == null ? "" : hmacKey;
    L120BundleIntegrity.SealedBundle sealed =
        L120BundleIntegrity.sealBundle(toCanonicalPayloadMap(unsignedBundle), safeKey);
    String digest = sealed.rootChainHash();
    String hmac = sealed.hmacSha256() == null ? "" : sealed.hmacSha256();
    BundleMeta oldMeta = unsignedBundle.meta();
    BundleMeta signedMeta =
        new BundleMeta(
            oldMeta.schemaVersion(),
            oldMeta.caseId(),
            oldMeta.accountId(),
            oldMeta.characterId(),
            oldMeta.windowStartMs(),
            oldMeta.windowEndMs(),
            oldMeta.exportedAtMs(),
            oldMeta.redactionMode(),
            oldMeta.evidenceTablePresent(),
            oldMeta.bansTablePresent(),
            oldMeta.maxRows(),
            digest,
            hmac);
    return new EvidenceBundle(
        signedMeta,
        unsignedBundle.signals(),
        unsignedBundle.policySnapshot(),
        unsignedBundle.bans(),
        unsignedBundle.sessionSummary(),
        unsignedBundle.telemetryReview(),
        unsignedBundle.forensicsExtensions());
  }

  static String redactValue(String value, RedactionMode mode, String hmacKey) {
    if (value == null || value.isEmpty() || mode == RedactionMode.NONE) {
      return value == null ? "" : value;
    }
    if (mode == RedactionMode.MASKED) {
      if (value.length() <= 4) {
        return "***";
      }
      return value.substring(0, 2) + "***" + value.substring(value.length() - 2);
    }
    String digest = hmacKey.isEmpty() ? sha256Hex(value) : hmacSha256Hex(value, hmacKey);
    return "sha256:" + digest;
  }

  static Map<String, Object> metaPayloadMap(BundleMeta m) {
    return orderedMap(
        "schemaVersion", m.schemaVersion(),
        "caseId", m.caseId(),
        "accountId", m.accountId(),
        "characterId", m.characterId(),
        "windowStartMs", m.windowStartMs(),
        "windowEndMs", m.windowEndMs(),
        "exportedAtMs", m.exportedAtMs(),
        "redactionMode", m.redactionMode().name(),
        "evidenceTablePresent", m.evidenceTablePresent(),
        "bansTablePresent", m.bansTablePresent(),
        "maxRows", m.maxRows());
  }

  static Map<String, Object> metaMap(BundleMeta m) {
    Map<String, Object> out = new LinkedHashMap<>(metaPayloadMap(m));
    out.put("bundleDigestSha256", m.bundleDigestSha256());
    out.put("hmacSha256", m.hmacSha256());
    return Collections.unmodifiableMap(out);
  }

  static Map<String, Object> signalSectionMap(SignalSection s) {
    return orderedMap(
        "tablePresent", s.tablePresent(),
        "count", s.items().size(),
        "truncated", s.truncated(),
        "maxRows", s.maxRows(),
        "items", s.items().stream().map(L120EvidenceBundleCodec_PR1444::signalRecordMap).toList());
  }

  private static Map<String, Object> signalRecordMap(SignalRecord r) {
    return orderedMap(
        "id", r.id(),
        "atMs", r.atMs(),
        "owner", r.owner(),
        "category", r.category(),
        "score", r.score(),
        "verdict", r.verdict(),
        "detail", r.detail(),
        "previous", r.previous(),
        "digest", r.digest());
  }

  static Map<String, Object> policySnapshotMap(PolicySnapshot p) {
    return orderedMap(
        "watch", p.watch(),
        "correct", p.correct(),
        "quarantine", p.quarantine(),
        "suspend", p.suspend(),
        "halfLifeMs", p.halfLifeMs(),
        "windowMs", p.windowMs(),
        "quarantineViolationCap", p.quarantineViolationCap(),
        "suspendViolationCap", p.suspendViolationCap(),
        "source", p.source());
  }

  static Map<String, Object> banSectionMap(BanSection s) {
    return orderedMap(
        "tablePresent", s.tablePresent(),
        "count", s.items().size(),
        "truncated", s.truncated(),
        "maxRows", s.maxRows(),
        "items", s.items().stream().map(L120EvidenceBundleCodec_PR1444::banRecordMap).toList());
  }

  private static Map<String, Object> banRecordMap(BanRecord b) {
    return orderedMap(
        "id", b.id(),
        "createdAtSec", b.createdAtSec(),
        "createdAtMs", b.createdAtMs(),
        "expiresAtSec", b.expiresAtSec(),
        "expiresAtMs", b.expiresAtMs(),
        "unbannedAtSec", b.unbannedAtSec(),
        "unbannedAtMs", b.unbannedAtMs(),
        "targetType", b.targetType(),
        "targetValue", b.targetValue(),
        "reason", b.reason(),
        "actor", b.actor(),
        "active", b.active(),
        "unbannedBy", b.unbannedBy());
  }

  static Map<String, Object> sessionSummaryMap(SessionSummarySection s) {
    return orderedMap(
        "available", s.available(),
        "revision", s.revision(),
        "totalInMemory", s.totalInMemory(),
        "matchedCount", s.observations().size(),
        "truncated", s.truncated(),
        "observations",
            s.observations().stream().map(L120EvidenceBundleCodec_PR1444::sessionObsMap).toList());
  }

  private static Map<String, Object> sessionObsMap(SessionObservationRecord o) {
    return orderedMap(
        "id", o.id(),
        "atMs", o.atMs(),
        "owner", o.owner(),
        "category", o.category(),
        "observed", o.observed(),
        "allowance", o.allowance(),
        "verdict", o.verdict(),
        "score", o.score(),
        "digest", o.digest());
  }

  static Map<String, Object> telemetryReviewMap(TelemetryReviewSection t) {
    return orderedMap(
        "present", t.present(),
        "isolatedFromEnforcement", t.isolatedFromEnforcement(),
        "streams", t.streams(),
        "tested", t.tested(),
        "observed", t.observed(),
        "bh", t.bh(),
        "by", t.by(),
        "reviewStreams", t.reviewStreams());
  }

  static Map<String, Object> extensionsSectionMap(ForensicsExtensionsSection e) {
    return orderedMap(
        "l116RmtGraph", sliceMap(e.l116RmtGraph()),
        "l117Kinematics", sliceMap(e.l117Kinematics()),
        "l118DungeonStats", sliceMap(e.l118DungeonStats()),
        "l119StudioCluster", sliceMap(e.l119StudioCluster()));
  }

  static Map<String, Object> sliceMap(ExtensionSlice s) {
    return orderedMap(
        "engineId", s.engineId(),
        "present", s.present(),
        "capturedAtMs", s.capturedAtMs(),
        "summary", s.summary(),
        "metrics", s.metrics(),
        "findings", s.findings());
  }

  private static Map<String, Object> orderedMap(Object... keyValues) {
    Map<String, Object> out = new LinkedHashMap<>(keyValues.length / 2);
    for (int i = 0; i < keyValues.length; i += 2) {
      out.put((String) keyValues[i], keyValues[i + 1]);
    }
    return Collections.unmodifiableMap(out);
  }

  private static String sha256Hex(String payload) {
    return L120BundleIntegrity.sha256Hex(payload.getBytes(StandardCharsets.UTF_8));
  }

  private static String hmacSha256Hex(String payload, String key) {
    try {
      Mac mac = Mac.getInstance("HmacSHA256");
      mac.init(new SecretKeySpec(key.getBytes(StandardCharsets.UTF_8), "HmacSHA256"));
      byte[] raw = mac.doFinal(payload.getBytes(StandardCharsets.UTF_8));
      return HexFormat.of().formatHex(raw);
    } catch (GeneralSecurityException ex) {
      throw new IllegalStateException("HmacSHA256 unavailable", ex);
    }
  }

  private static boolean constantTimeEquals(String a, String b) {
    if (a == null || b == null) {
      return false;
    }
    return MessageDigest.isEqual(
        a.getBytes(StandardCharsets.UTF_8), b.getBytes(StandardCharsets.UTF_8));
  }
}
