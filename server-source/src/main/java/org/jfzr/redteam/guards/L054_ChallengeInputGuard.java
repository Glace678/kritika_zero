/* 【模块职责】提供验证码严格白名单归一化、定长常量时间摘要比对、UTF-16LE 宽串强校验与二级密码入参门禁。
 * 【上游入口与下游输出】供 P12SessionCaptchaStore、P12WireDecoders 与 SessionValuesDao 接线调用，拒绝畸形输入并输出安全归一值。
 * 【线程模型与不变量】纯无状态静态工具类，线程安全；无静默 trim、无非 ASCII 展开、无长度/空串早退、无未捕获解码异常。
 * 【安全修改指南（供人类与轻量 AI 阅读）】调整白名单、宽串上界或口令长度区间后，运行 org.jfzr.redteam.fuzz.CaptchaBypassFuzzTest。
 */

package org.jfzr.redteam.guards;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;

public final class L054_ChallengeInputGuard {
  public static final int CAPTCHA_KEY_LENGTH = 6;
  public static final int CAPTCHA_MAX_WIRE_CODE_UNITS = CAPTCHA_KEY_LENGTH + 1;
  public static final int DEFAULT_MAX_WIDE_CODE_UNITS = 256;
  public static final int SECOND_PASSWORD_MIN_LENGTH = 4;
  public static final int SECOND_PASSWORD_MAX_LENGTH = 16;

  private static final byte[] DIGEST_DOMAIN =
      "L054:CHALLENGE:V1:".getBytes(StandardCharsets.UTF_8);

  private L054_ChallengeInputGuard() {}

  public static String normalizeStrictCaptchaKey(String raw) {
    if (raw == null || raw.length() != CAPTCHA_KEY_LENGTH) {
      return "";
    }
    char[] normalized = new char[CAPTCHA_KEY_LENGTH];
    for (int i = 0; i < CAPTCHA_KEY_LENGTH; i++) {
      char mapped = normalizeCaptchaChar(raw.charAt(i));
      if (mapped == '\0') {
        return "";
      }
      normalized[i] = mapped;
    }
    return new String(normalized);
  }

  public static boolean isValidCaptchaKey(String raw) {
    return !normalizeStrictCaptchaKey(raw).isEmpty();
  }

  public static boolean constantTimeDigestEquals(String expected, String submitted) {
    boolean expectedPresent = expected != null && !expected.isEmpty();
    boolean submittedPresent = submitted != null && !submitted.isEmpty();
    String safeExpected = expectedPresent ? expected : "";
    String safeSubmitted = submittedPresent ? submitted : "";
    byte[] expectedDigest = sha256WithDomain(safeExpected);
    byte[] submittedDigest = sha256WithDomain(safeSubmitted);
    boolean digestMatched = MessageDigest.isEqual(expectedDigest, submittedDigest);
    return expectedPresent & submittedPresent & digestMatched;
  }

  public static String tryReadStrictWideString(byte[] body, int maxCodeUnits) {
    return tryReadStrictWideString(body, 0, maxCodeUnits);
  }

  public static String tryReadStrictWideString(byte[] body, int offset, int maxCodeUnits) {
    if (body == null || offset < 0 || maxCodeUnits < 1 || offset > body.length - 4) {
      return "";
    }
    int codeUnits = readU16(body, offset);
    if (codeUnits < 1 || codeUnits > maxCodeUnits) {
      return "";
    }
    int byteLength = codeUnits * 2;
    if (offset > body.length - 2 - byteLength) {
      return "";
    }
    int payloadStart = offset + 2;
    int terminatorOffset = payloadStart + (codeUnits - 1) * 2;
    if (readU16(body, terminatorOffset) != 0) {
      return "";
    }
    if (hasEmbeddedNul(body, payloadStart, codeUnits - 1)) {
      return "";
    }
    return new String(body, payloadStart, (codeUnits - 1) * 2, StandardCharsets.UTF_16LE);
  }

  public static boolean isValidSecondPasswordInput(String raw) {
    if (raw == null) {
      return false;
    }
    int length = raw.length();
    if (length < SECOND_PASSWORD_MIN_LENGTH || length > SECOND_PASSWORD_MAX_LENGTH) {
      return false;
    }
    for (int i = 0; i < length; i++) {
      char c = raw.charAt(i);
      if (c < 0x21 || c > 0x7E) {
        return false;
      }
    }
    return true;
  }

  private static char normalizeCaptchaChar(char c) {
    if (c >= '2' && c <= '9') {
      return c;
    }
    if (c >= 'A' && c <= 'Z' && c != 'I' && c != 'O') {
      return c;
    }
    if (c >= 'a' && c <= 'z' && c != 'i' && c != 'o') {
      return (char) (c - 32);
    }
    return '\0';
  }

  private static byte[] sha256WithDomain(String value) {
    try {
      MessageDigest digest = MessageDigest.getInstance("SHA-256");
      digest.update(DIGEST_DOMAIN);
      digest.update(value.getBytes(StandardCharsets.UTF_8));
      return digest.digest();
    } catch (NoSuchAlgorithmException failure) {
      throw new IllegalStateException("SHA-256 unavailable", failure);
    }
  }

  private static boolean hasEmbeddedNul(byte[] body, int payloadStart, int payloadCodeUnits) {
    for (int i = 0; i < payloadCodeUnits; i++) {
      if (readU16(body, payloadStart + i * 2) == 0) {
        return true;
      }
    }
    return false;
  }

  private static int readU16(byte[] body, int offset) {
    return (body[offset] & 0xFF) | ((body[offset + 1] & 0xFF) << 8);
  }
}
