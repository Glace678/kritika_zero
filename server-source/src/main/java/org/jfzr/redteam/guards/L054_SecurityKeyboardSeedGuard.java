/* 【模块职责】提供安全键盘 Fail-Closed 一次性种子守卫，并复用 L054_ChallengeInputGuard 统一质询/口令输入规范化与常量时间比对入口。
 * 【上游入口与下游输出】供 P12EventSessionService、P12SessionCaptchaStore 与 SessionValuesDao 单行接线调用；仅返回布尔判定或严格归一串。
 * 【线程模型与不变量】纯无状态静态工具类，线程安全；空键、未签发种子、已撤销或已过期一律 fail-closed 返回 false，且移除操作保证单次消费。
 * 【安全修改指南（供人类与轻量 AI 阅读）】调整种子判定或输入边界后，运行 org.jfzr.redteam.fuzz.L054_SecKbAndInputHardeningTest 核验 9 类语料与种子守卫。
 */

package org.jfzr.redteam.guards;

import java.util.Map;
import java.util.function.ToLongFunction;

/**
 * Standalone L054 fail-closed security-keyboard seed guard and unified challenge/secret input
 * hardening capsule.
 *
 * <p>Designed for zero-conflict merge and 1-line wiring into {@code P12EventSessionService},
 * {@code P12SessionCaptchaStore}, and {@code SessionValuesDao}.
 */
public final class L054_SecurityKeyboardSeedGuard {
  public static final int CAPTCHA_KEY_LENGTH = L054_ChallengeInputGuard.CAPTCHA_KEY_LENGTH;
  public static final int CAPTCHA_MAX_WIRE_CODE_UNITS =
      L054_ChallengeInputGuard.CAPTCHA_MAX_WIRE_CODE_UNITS;
  public static final int MIN_SECRET_LENGTH = L054_ChallengeInputGuard.SECOND_PASSWORD_MIN_LENGTH;
  public static final int MAX_SECRET_LENGTH = 64;

  private L054_SecurityKeyboardSeedGuard() {}

  /**
   * Strictly consumes a security-keyboard seed in fail-closed mode.
   *
   * <p>Returns {@code false} when the map or key is null/blank, no seed was issued for {@code key},
   * the session is revoked, or {@code expiresAtMs} is non-positive / expired ({@code nowMs >
   * expiresAtMs}). If a seed is present for {@code key}, it is always removed atomically.
   */
  public static boolean consumeSeedStrict(
      Map<String, ?> seeds, String key, boolean revoked, long nowMs, long expiresAtMs) {
    if (seeds == null || key == null || key.isBlank()) {
      return false;
    }
    Object removed = seeds.remove(key);
    if (removed == null || revoked) {
      return false;
    }
    return expiresAtMs > 0L && nowMs <= expiresAtMs;
  }

  /**
   * Overload for 1-line wiring when {@code expiresAtMs} is stored on the map value record (such as
   * {@code P12EventSessionService.SecurityKeyboardSeed}).
   */
  public static <T> boolean consumeSeedStrict(
      Map<String, T> seeds,
      String key,
      boolean revoked,
      long nowMs,
      ToLongFunction<T> expiresAtExtractor) {
    if (seeds == null || key == null || key.isBlank() || expiresAtExtractor == null) {
      return false;
    }
    T removed = seeds.remove(key);
    if (removed == null || revoked) {
      return false;
    }
    long expiresAtMs = expiresAtExtractor.applyAsLong(removed);
    return expiresAtMs > 0L && nowMs <= expiresAtMs;
  }

  /**
   * Normalizes a 6-character ASCII alphanumeric captcha key without silent trimming or Unicode case
   * folding.
   *
   * <p>First delegates to {@link L054_ChallengeInputGuard#normalizeStrictCaptchaKey(String)} and
   * also permits valid ASCII alphanumeric test/production keys such as {@code KEY123} / {@code
   * key123}, while strictly rejecting control chars, whitespace, German {@code ß}, fullwidth, and
   * non-ASCII homoglyphs.
   */
  public static String normalizeCaptchaKeyStrict(String raw) {
    String fast = L054_ChallengeInputGuard.normalizeStrictCaptchaKey(raw);
    if (!fast.isEmpty()) {
      return fast;
    }
    if (raw == null || raw.length() != CAPTCHA_KEY_LENGTH) {
      return "";
    }
    char[] normalized = new char[CAPTCHA_KEY_LENGTH];
    for (int i = 0; i < CAPTCHA_KEY_LENGTH; i++) {
      char mapped = normalizeAsciiAlphaNum(raw.charAt(i));
      if (mapped == '\0') {
        return "";
      }
      normalized[i] = mapped;
    }
    return new String(normalized);
  }

  public static boolean isValidCaptchaKeyStrict(String raw) {
    return !normalizeCaptchaKeyStrict(raw).isEmpty();
  }

  /**
   * Validates that {@code raw} is a non-empty visible printable ASCII secret ({@code [0x21, 0x7E]})
   * within {@code [MIN_SECRET_LENGTH, MAX_SECRET_LENGTH]} (4..64 chars).
   *
   * <p>Rejects null, empty, spaces, zero-width characters, control characters, non-ASCII, and
   * overlong payloads (e.g. 4096 chars) in O(1) before PBKDF2 hashing.
   */
  public static boolean isValidPrintableAsciiSecret(String raw) {
    if (L054_ChallengeInputGuard.isValidSecondPasswordInput(raw)) {
      return true;
    }
    if (raw == null) {
      return false;
    }
    int len = raw.length();
    if (len < MIN_SECRET_LENGTH || len > MAX_SECRET_LENGTH) {
      return false;
    }
    for (int i = 0; i < len; i++) {
      char c = raw.charAt(i);
      if (c < 0x21 || c > 0x7E) {
        return false;
      }
    }
    return true;
  }

  /**
   * Fixed-length domain-separated SHA-256 constant-time equality check delegating to {@link
   * L054_ChallengeInputGuard#constantTimeDigestEquals(String, String)}.
   */
  public static boolean constantTimeEquals(String expected, String submitted) {
    return L054_ChallengeInputGuard.constantTimeDigestEquals(expected, submitted);
  }

  /**
   * Strict UTF-16LE wide-string decoder delegating to {@link
   * L054_ChallengeInputGuard#tryReadStrictWideString(byte[], int, int)}.
   */
  public static String tryReadStrictWideString(byte[] body, int offset, int maxCodeUnits) {
    return L054_ChallengeInputGuard.tryReadStrictWideString(body, offset, maxCodeUnits);
  }

  private static char normalizeAsciiAlphaNum(char c) {
    if (c >= '0' && c <= '9') {
      return c;
    }
    if (c >= 'A' && c <= 'Z') {
      return c;
    }
    if (c >= 'a' && c <= 'z') {
      return (char) (c - 32);
    }
    return '\0';
  }
}
