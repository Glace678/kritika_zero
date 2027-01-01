// 【模块职责】在证据包封签前提供确定性 PII 脱敏投影器，支持内部完整与申诉脱敏双模式。
// 【上游入口与下游输出】L120EvidenceBundleExporter 在封签前调用；输出脱敏后的证据节与脱敏字段计数。
// 【线程模型与不变量】无共享可变状态，线程安全；绝不修改 signals 与 policySnapshot，禁用随机 UUID。
// 【安全修改指南（供人类与轻量 AI 阅读）】新增字段时同步核对 IP/玩家键集合；修改后运行 L120EvidenceBundleExporterTest_PR1443。

package org.jfzr.forensics;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Deterministic pre-sealing PII redactor for L120 forensic evidence bundles.
 *
 * <p>Supports {@link RedactionMode#INTERNAL_FULL} and {@link RedactionMode#APPEAL_REDACTED}. All
 * redaction tokens are deterministically derived via SHA-256 with a fixed per-case salt so repeated
 * exports remain 100% byte-identical and offline verification/replay stays valid.
 */
public final class L120PiiRedactor {
  public enum RedactionMode {
    INTERNAL_FULL,
    APPEAL_REDACTED
  }

  public record RedactionContext(
      String caseId,
      String salt,
      String subjectAccountId,
      long subjectCharacterId,
      RedactionMode mode,
      boolean redactSubject) {
    public RedactionContext {
      if (caseId == null || caseId.isBlank()) {
        throw new IllegalArgumentException("caseId must not be blank");
      }
      caseId = caseId.trim();
      mode = Objects.requireNonNull(mode, "mode");
      String trimmedSalt = salt == null ? "" : salt.trim();
      if (mode == RedactionMode.APPEAL_REDACTED) {
        if (trimmedSalt.isEmpty()) {
          throw new IllegalArgumentException("salt must not be blank in APPEAL_REDACTED mode");
        }
        if (trimmedSalt.equals(caseId)) {
          throw new IllegalArgumentException(
              "salt must not equal public caseId in APPEAL_REDACTED mode");
        }
      }
      salt = trimmedSalt;
      subjectAccountId = subjectAccountId == null ? "" : subjectAccountId.trim();
    }

    public static RedactionContext internalFull(
        String caseId, String subjectAccountId, long subjectCharacterId) {
      return new RedactionContext(
          caseId, "", subjectAccountId, subjectCharacterId, RedactionMode.INTERNAL_FULL, false);
    }

    public static RedactionContext appealRedacted(
        String caseId, String salt, String subjectAccountId, long subjectCharacterId) {
      return appealRedacted(caseId, salt, subjectAccountId, subjectCharacterId, false);
    }

    public static RedactionContext appealRedacted(
        String caseId,
        String salt,
        String subjectAccountId,
        long subjectCharacterId,
        boolean redactSubject) {
      return new RedactionContext(
          caseId,
          salt,
          subjectAccountId,
          subjectCharacterId,
          RedactionMode.APPEAL_REDACTED,
          redactSubject);
    }
  }

  public record RedactionResult(
      Map<String, Object> redactedSections, RedactionMode mode, int redactedFieldCount) {}

  private static final Set<String> PROTECTED_SECTIONS = Set.of("signals", "policySnapshot");

  private static final Set<String> IP_FIELD_KEYS =
      Set.of(
          "remoteIp",
          "subjectRemoteIp",
          "ip",
          "clientIp",
          "sharedIp",
          "sourceIp",
          "lastIp",
          "sharedIps");

  private static final Set<String> ACCOUNT_FIELD_KEYS =
      Set.of(
          "accountId",
          "subjectAccountId",
          "account",
          "memberAccountId",
          "counterpartyAccountId",
          "fromAccountId",
          "toAccountId",
          "nodeAccountId",
          "playerId",
          "memberAccountIds",
          "counterpartyAccountIds");

  private static final Set<String> CHARACTER_FIELD_KEYS =
      Set.of(
          "characterId",
          "subjectCharacterId",
          "character",
          "ownerId",
          "memberCharacterId",
          "counterpartyCharacterId",
          "fromCharacterId",
          "toCharacterId",
          "nodeCharacterId",
          "memberCharacterIds",
          "counterpartyCharacterIds");

  private static final Set<String> ACTOR_FIELD_KEYS = Set.of("actor");

  private static final Set<String> SYSTEM_ACTOR_IDS = Set.of("system");

  private L120PiiRedactor() {}

  public static RedactionResult redact(
      Map<String, Object> rawSections, RedactionContext context) {
    Objects.requireNonNull(rawSections, "rawSections");
    Objects.requireNonNull(context, "context");
    if (context.mode() == RedactionMode.INTERNAL_FULL) {
      return new RedactionResult(deepCopyMap(rawSections), RedactionMode.INTERNAL_FULL, 0);
    }

    Set<String> knownUnrelatedIds = new LinkedHashSet<>();
    collectUnrelatedPlayerIds("", rawSections, context, knownUnrelatedIds);

    int[] counter = new int[1];
    Map<String, Object> out = new LinkedHashMap<>();
    for (Map.Entry<String, Object> entry : rawSections.entrySet()) {
      String section = entry.getKey();
      Object value = entry.getValue();
      if (PROTECTED_SECTIONS.contains(section)) {
        out.put(section, deepCopyValue(value));
      } else {
        out.put(section, redactValue(section, value, context, knownUnrelatedIds, counter));
      }
    }
    return new RedactionResult(out, RedactionMode.APPEAL_REDACTED, counter[0]);
  }

  public static String pseudonymizeIp(String caseSalt, String rawIp) {
    String normalized = L120IpNormalizer.normalizeIp(rawIp);
    String hash = sha256Hex("l120-ip:" + caseSalt + ":" + normalized);
    return "ip_" + hash.substring(0, 16);
  }

  public static String pseudonymizePlayer(String caseSalt, String rawPlayerId) {
    String normalized = rawPlayerId == null ? "" : rawPlayerId.trim().toLowerCase(Locale.ROOT);
    String hash = sha256Hex("l120-player:" + caseSalt + ":" + normalized);
    return "redacted_player_" + hash.substring(0, 16);
  }

  public static String pseudonymizeActor(String caseSalt, String rawActor) {
    String normalized = rawActor == null ? "" : rawActor.trim().toLowerCase(Locale.ROOT);
    String hash = sha256Hex("l120-actor:" + caseSalt + ":" + normalized);
    return "redacted_actor_" + hash.substring(0, 16);
  }

  public static String pseudonymizeTarget(String caseSalt, String targetType, String rawTarget) {
    String normType = targetType == null ? "" : targetType.trim().toLowerCase(Locale.ROOT);
    String normVal = rawTarget == null ? "" : rawTarget.trim().toLowerCase(Locale.ROOT);
    String hash = sha256Hex("l120-target:" + normType + ":" + caseSalt + ":" + normVal);
    return "redacted_target_" + hash.substring(0, 16);
  }

  public static String normalizeIp(String raw) {
    return L120IpNormalizer.normalizeIp(raw);
  }

  private static Object redactValue(
      String key,
      Object value,
      RedactionContext ctx,
      Set<String> unrelatedIds,
      int[] counter) {
    if (value == null) {
      return null;
    }
    if (value instanceof Map<?, ?> map) {
      return redactMap(map, ctx, unrelatedIds, counter);
    }
    if (value instanceof List<?> list) {
      return redactList(key, list, ctx, unrelatedIds, counter);
    }
    if (IP_FIELD_KEYS.contains(key)) {
      return redactIpScalar(value, ctx, counter);
    }
    if (ACCOUNT_FIELD_KEYS.contains(key)) {
      return redactAccountScalar(value, ctx, counter);
    }
    if (CHARACTER_FIELD_KEYS.contains(key)) {
      return redactCharacterScalar(value, ctx, counter);
    }
    if (ACTOR_FIELD_KEYS.contains(key)) {
      return redactActorScalar(value, ctx, counter);
    }
    if (value instanceof String text) {
      return redactFreeText(text, ctx, unrelatedIds, counter);
    }
    return value;
  }

  private static Map<String, Object> redactMap(
      Map<?, ?> map, RedactionContext ctx, Set<String> unrelatedIds, int[] counter) {
    String banTargetType = extractBanTargetType(map);
    Map<String, Object> copy = new LinkedHashMap<>();
    for (Map.Entry<?, ?> entry : map.entrySet()) {
      String key = String.valueOf(entry.getKey());
      Object val = entry.getValue();
      if (isBanTargetValueKey(key) && !banTargetType.isEmpty()) {
        copy.put(key, redactBanTarget(banTargetType, val, ctx, counter));
      } else {
        copy.put(key, redactValue(key, val, ctx, unrelatedIds, counter));
      }
    }
    return copy;
  }

  private static List<Object> redactList(
      String key, List<?> list, RedactionContext ctx, Set<String> unrelatedIds, int[] counter) {
    List<Object> copy = new ArrayList<>(list.size());
    for (Object item : list) {
      copy.add(redactValue(key, item, ctx, unrelatedIds, counter));
    }
    return copy;
  }

  private static String extractBanTargetType(Map<?, ?> map) {
    Object raw = map.containsKey("target_type") ? map.get("target_type") : map.get("targetType");
    return raw == null ? "" : String.valueOf(raw).trim().toUpperCase(Locale.ROOT);
  }

  private static boolean isBanTargetValueKey(String key) {
    return "target_value".equals(key) || "targetValue".equals(key);
  }

  private static Object redactBanTarget(
      String targetType, Object val, RedactionContext ctx, int[] counter) {
    if (val == null) {
      return null;
    }
    return switch (targetType) {
      case "IP" -> redactIpScalar(val, ctx, counter);
      case "ACCOUNT" -> redactAccountScalar(val, ctx, counter);
      case "CHARACTER" -> redactCharacterScalar(val, ctx, counter);
      default -> redactUnknownTargetScalar(targetType, val, ctx, counter);
    };
  }

  private static Object redactActorScalar(Object value, RedactionContext ctx, int[] counter) {
    String text = String.valueOf(value).trim();
    if (text.isEmpty() || SYSTEM_ACTOR_IDS.contains(text.toLowerCase(Locale.ROOT))) {
      return value;
    }
    counter[0]++;
    return pseudonymizeActor(ctx.salt(), text);
  }

  private static Object redactUnknownTargetScalar(
      String targetType, Object value, RedactionContext ctx, int[] counter) {
    String text = String.valueOf(value).trim();
    if (text.isEmpty()) {
      return text;
    }
    counter[0]++;
    return pseudonymizeTarget(ctx.salt(), targetType, text);
  }

  private static Object redactIpScalar(Object value, RedactionContext ctx, int[] counter) {
    String text = String.valueOf(value).trim();
    if (text.isEmpty()) {
      return text;
    }
    counter[0]++;
    return pseudonymizeIp(ctx.salt(), text);
  }

  private static Object redactAccountScalar(Object value, RedactionContext ctx, int[] counter) {
    String text = String.valueOf(value).trim();
    if (text.isEmpty()) {
      return text;
    }
    if (!ctx.redactSubject() && isSubjectAccount(text, ctx)) {
      return value;
    }
    counter[0]++;
    return pseudonymizePlayer(ctx.salt(), text);
  }

  private static Object redactCharacterScalar(Object value, RedactionContext ctx, int[] counter) {
    String text = String.valueOf(value).trim();
    if (text.isEmpty()) {
      return value;
    }
    if (!ctx.redactSubject() && isSubjectCharacter(text, ctx)) {
      return value;
    }
    counter[0]++;
    return pseudonymizePlayer(ctx.salt(), text);
  }

  private static boolean isSubjectAccount(String candidate, RedactionContext ctx) {
    return !ctx.subjectAccountId().isEmpty()
        && ctx.subjectAccountId().equalsIgnoreCase(candidate);
  }

  private static boolean isSubjectCharacter(String candidate, RedactionContext ctx) {
    return ctx.subjectCharacterId() > 0
        && String.valueOf(ctx.subjectCharacterId()).equals(candidate);
  }

  private static String redactFreeText(
      String text, RedactionContext ctx, Set<String> unrelatedIds, int[] counter) {
    if (text.isEmpty()) {
      return text;
    }
    boolean[] changed = new boolean[1];
    String afterIps =
        L120IpNormalizer.replaceIpsInText(
            text, rawIp -> pseudonymizeIp(ctx.salt(), rawIp), changed);
    String afterPlayers = replaceKnownPlayersInText(afterIps, ctx.salt(), unrelatedIds, changed);
    if (changed[0]) {
      counter[0]++;
    }
    return afterPlayers;
  }

  private static String replaceKnownPlayersInText(
      String text, String salt, Set<String> unrelatedIds, boolean[] changed) {
    String current = text;
    for (String entity : unrelatedIds) {
      if (entity.length() < 3) {
        continue;
      }
      Pattern p =
          Pattern.compile(
              "(?<![A-Za-z0-9_])" + Pattern.quote(entity) + "(?![A-Za-z0-9_])",
              Pattern.CASE_INSENSITIVE);
      Matcher m = p.matcher(current);
      if (m.find()) {
        current = m.replaceAll(Matcher.quoteReplacement(pseudonymizePlayer(salt, entity)));
        changed[0] = true;
      }
    }
    return current;
  }

  private static void collectUnrelatedPlayerIds(
      String parentKey, Object node, RedactionContext ctx, Set<String> out) {
    if (node instanceof Map<?, ?> map) {
      String banType = extractBanTargetType(map);
      for (Map.Entry<?, ?> entry : map.entrySet()) {
        String key = String.valueOf(entry.getKey());
        if (PROTECTED_SECTIONS.contains(key)) {
          continue;
        }
        collectEntryPlayerId(key, banType, entry.getValue(), ctx, out);
      }
      return;
    }
    if (node instanceof List<?> list) {
      for (Object item : list) {
        collectEntryPlayerId(parentKey, "", item, ctx, out);
      }
    }
  }

  private static void collectEntryPlayerId(
      String key, String banType, Object val, RedactionContext ctx, Set<String> out) {
    if (val == null) {
      return;
    }
    if (val instanceof Map<?, ?> || val instanceof List<?>) {
      collectUnrelatedPlayerIds(key, val, ctx, out);
      return;
    }
    boolean isAccount =
        ACCOUNT_FIELD_KEYS.contains(key)
            || (isBanTargetValueKey(key) && "ACCOUNT".equals(banType));
    boolean isChar =
        CHARACTER_FIELD_KEYS.contains(key)
            || (isBanTargetValueKey(key) && "CHARACTER".equals(banType));
    String text = String.valueOf(val).trim();
    if (text.isEmpty()) {
      return;
    }
    if (isAccount && (ctx.redactSubject() || !isSubjectAccount(text, ctx))) {
      out.add(text);
    } else if (isChar && (ctx.redactSubject() || !isSubjectCharacter(text, ctx))) {
      out.add(text);
    }
  }

  static String sha256Hex(String input) {
    try {
      MessageDigest digest = MessageDigest.getInstance("SHA-256");
      return HexFormat.of().formatHex(digest.digest(input.getBytes(StandardCharsets.UTF_8)));
    } catch (NoSuchAlgorithmException ex) {
      throw new IllegalStateException("SHA-256 unavailable", ex);
    }
  }

  private static Map<String, Object> deepCopyMap(Map<String, Object> map) {
    Map<String, Object> copy = new LinkedHashMap<>();
    for (Map.Entry<String, Object> entry : map.entrySet()) {
      copy.put(entry.getKey(), deepCopyValue(entry.getValue()));
    }
    return copy;
  }

  private static Object deepCopyValue(Object value) {
    if (value instanceof Map<?, ?> map) {
      Map<String, Object> copy = new LinkedHashMap<>();
      for (Map.Entry<?, ?> entry : map.entrySet()) {
        copy.put(String.valueOf(entry.getKey()), deepCopyValue(entry.getValue()));
      }
      return copy;
    }
    if (value instanceof List<?> list) {
      List<Object> copy = new ArrayList<>(list.size());
      for (Object item : list) {
        copy.add(deepCopyValue(item));
      }
      return copy;
    }
    return value;
  }
}
