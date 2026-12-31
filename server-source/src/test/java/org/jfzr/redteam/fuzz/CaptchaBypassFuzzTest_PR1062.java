/* 【模块职责】灰盒验证 L054 输入规范化与定长常量时间比对胶囊，覆盖 9 类畸形语料、核销重放拦截与时序统计。
 * 【上游入口与下游输出】直接测试 L054_ChallengeInputGuard 与 P12EventSessionService 验证码状态机；零外部数据库依赖。
 * 【线程模型与不变量】单 JVM 独立顺序执行；断言 9 类畸形输入拦截率 100%，正常玩家 6 位验证码与合法二级密码零误杀。
 * 【安全修改指南（供人类与轻量 AI 阅读）】运行前先执行 python3 server-source/build.py，再编译并运行本类 main 入口。
 */

package org.jfzr.redteam.fuzz;

import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.HashMap;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;
import org.jfzr.feature.P12EventSessionService;
import org.jfzr.protocol.Packet;
import org.jfzr.redteam.guards.L054_ChallengeInputGuard;
import org.jfzr.session.Session;
import org.jfzr.session.Stage;

public final class CaptchaBypassFuzzTest_PR1062 {
  private static final AtomicInteger CHECKS = new AtomicInteger();

  private CaptchaBypassFuzzTest_PR1062() {}

  public static void main(String[] args) {
    verifyClass1ControlCharWrap();
    verifyClass2UnicodeSharpS();
    verifyClass3MalformedWideStrings();
    verifyClass3BoundaryWideStrings();
    verifyClass4FullwidthChars();
    verifyClass5CyrillicHomoglyphs();
    verifyClass6WhitespaceSecondPasswords();
    verifyClass7ZeroWidthSecondPasswords();
    verifyClass8ControlSecondPasswords();
    verifyClass9OverlongAndBoundarySecondPasswords();
    verifyLegitimateCaptchasAndWideStrings();
    verifyLegitimateSecondPasswordsAndDigestContract();
    verifyPostConsumeReplayBlocked();
    verifyConstantTimeDigestDistribution();
    System.out.println("L054 CaptchaBypassFuzzTest PASS (" + CHECKS.get() + " checks)");
  }

  private static void verifyClass1ControlCharWrap() {
    String[] corpus = {
      "\u0000AB23CD",
      "AB23CD\u0000",
      "\tAB23CD\n",
      "\rAB23CD\r\n",
      " AB23CD ",
      "\u0001AB23CD\u001F",
      "\u000BAb23Cd\u000C",
      "AB2\u00003C",
      "AB2\t3C",
      "AB23C\u007F"
    };
    for (String sample : corpus) {
      check(
          L054_ChallengeInputGuard.normalizeStrictCaptchaKey(sample).isEmpty(),
          "Class 1 control-char wrapped captcha must be rejected: " + escape(sample));
      check(
          !L054_ChallengeInputGuard.isValidCaptchaKey(sample),
          "Class 1 isValidCaptchaKey must be false: " + escape(sample));
    }
  }

  private static void verifyClass2UnicodeSharpS() {
    String[] corpus = {
      "AB23\u00DF",
      "\u00DFAB23",
      "A\u00DF23C",
      "\u00DF\u00DF\u00DF",
      "AB23\u00DFD",
      "AB23\u1E9E"
    };
    for (String sample : corpus) {
      check(
          L054_ChallengeInputGuard.normalizeStrictCaptchaKey(sample).isEmpty(),
          "Class 2 Unicode sharp-S expansion must be rejected: " + escape(sample));
    }
  }

  private static void verifyClass3MalformedWideStrings() {
    byte[] missingNul = encodeRawWide("AB23CD", false);
    check(
        L054_ChallengeInputGuard.tryReadStrictWideString(
                missingNul, 0, L054_ChallengeInputGuard.CAPTCHA_MAX_WIRE_CODE_UNITS)
            .isEmpty(),
        "Class 3 wide string missing trailing NUL must be rejected");

    byte[] nonZeroTail = encodeWideWithCustomTail("AB23CD", 'X');
    check(
        L054_ChallengeInputGuard.tryReadStrictWideString(
                nonZeroTail, 0, L054_ChallengeInputGuard.CAPTCHA_MAX_WIRE_CODE_UNITS)
            .isEmpty(),
        "Class 3 wide string with non-zero tail code unit must be rejected");

    byte[] embeddedNul = encodeRawWide("AB\u00003CD", true);
    check(
        L054_ChallengeInputGuard.tryReadStrictWideString(
                embeddedNul, 0, L054_ChallengeInputGuard.CAPTCHA_MAX_WIRE_CODE_UNITS)
            .isEmpty(),
        "Class 3 wide string with embedded NUL must be rejected");

    byte[] overMax = encodeRawWide("AB23CDEF", true);
    check(
        L054_ChallengeInputGuard.tryReadStrictWideString(
                overMax, 0, L054_ChallengeInputGuard.CAPTCHA_MAX_WIRE_CODE_UNITS)
            .isEmpty(),
        "Class 3 wide string exceeding maxCodeUnits must be rejected");

    byte[] truncated = Arrays.copyOf(encodeRawWide("AB23CD", true), 8);
    check(
        L054_ChallengeInputGuard.tryReadStrictWideString(
                truncated, 0, L054_ChallengeInputGuard.CAPTCHA_MAX_WIRE_CODE_UNITS)
            .isEmpty(),
        "Class 3 truncated wide string must return empty safely");
  }

  private static void verifyClass3BoundaryWideStrings() {
    check(
        L054_ChallengeInputGuard.tryReadStrictWideString(null, 0, 7).isEmpty(),
        "Class 3 null byte array must return empty safely");
    check(
        L054_ChallengeInputGuard.tryReadStrictWideString(new byte[0], 0, 7).isEmpty(),
        "Class 3 empty byte array must return empty safely");
    check(
        L054_ChallengeInputGuard.tryReadStrictWideString(new byte[16], -1, 7).isEmpty(),
        "Class 3 negative offset must return empty safely");
    check(
        L054_ChallengeInputGuard.tryReadStrictWideString(new byte[16], Integer.MAX_VALUE, 7)
            .isEmpty(),
        "Class 3 overflow offset must return empty safely");
    check(
        L054_ChallengeInputGuard.tryReadStrictWideString(new byte[] {0, 0, 0, 0}, 0, 7).isEmpty(),
        "Class 3 zero codeUnits must return empty safely");
  }

  private static void verifyClass4FullwidthChars() {
    String[] corpus = {
      "\uFF21\uFF22\uFF12\uFF13\uFF23\uFF24",
      "\uFF12\uFF13\uFF14\uFF15\uFF16\uFF17",
      "\uFF41\uFF42\uFF12\uFF13\uFF43\uFF44",
      "AB23C\uFF24",
      "\u3000AB23C"
    };
    for (String sample : corpus) {
      check(
          L054_ChallengeInputGuard.normalizeStrictCaptchaKey(sample).isEmpty(),
          "Class 4 fullwidth captcha must be rejected: " + escape(sample));
    }
  }

  private static void verifyClass5CyrillicHomoglyphs() {
    String[] corpus = {
      "\u0410B23CD",
      "A\u041223CD",
      "AB23\u0421D",
      "\u0410\u041223\u0421\u0415",
      "\u0430b23cd",
      "AB23\u041CD",
      "AB23\u0420D"
    };
    for (String sample : corpus) {
      check(
          L054_ChallengeInputGuard.normalizeStrictCaptchaKey(sample).isEmpty(),
          "Class 5 Cyrillic homoglyph captcha must be rejected: " + escape(sample));
    }
  }

  private static void verifyClass6WhitespaceSecondPasswords() {
    String[] whitespaceCorpus = {"      ", "    ", "   \t\r\n", "12 345", " 246810", "246810 "};
    for (String sample : whitespaceCorpus) {
      check(
          !L054_ChallengeInputGuard.isValidSecondPasswordInput(sample),
          "Class 6 whitespace second password must be rejected: " + escape(sample));
    }
  }

  private static void verifyClass7ZeroWidthSecondPasswords() {
    String[] zeroWidthCorpus = {
      "\u200B\u200C\u200D\u200E",
      "\u200B\u200B\u200B\u200B\u200B\u200B",
      "\uFEFF246810",
      "246\u200B810",
      "246\u200F810",
      "\u2060246810"
    };
    for (String sample : zeroWidthCorpus) {
      check(
          !L054_ChallengeInputGuard.isValidSecondPasswordInput(sample),
          "Class 7 zero-width second password must be rejected: " + escape(sample));
    }
  }

  private static void verifyClass8ControlSecondPasswords() {
    String[] controlCorpus = {
      "\u000012345",
      "1234\u0007\n",
      "\u0001\u0002\u0003\u0004",
      "246810\u007F",
      "246\r810"
    };
    for (String sample : controlCorpus) {
      check(
          !L054_ChallengeInputGuard.isValidSecondPasswordInput(sample),
          "Class 8 control-char second password must be rejected: " + escape(sample));
    }
  }

  private static void verifyClass9OverlongAndBoundarySecondPasswords() {
    String overlong4096 = "A".repeat(4096);
    long startNs = System.nanoTime();
    boolean accepted = L054_ChallengeInputGuard.isValidSecondPasswordInput(overlong4096);
    long elapsedNs = System.nanoTime() - startNs;
    check(!accepted, "Class 9 4096-char second password must be rejected");
    check(elapsedNs < 5_000_000L, "Class 9 rejection must be O(1) without PBKDF2 work");

    check(!L054_ChallengeInputGuard.isValidSecondPasswordInput(null), "null second password rejected");
    check(!L054_ChallengeInputGuard.isValidSecondPasswordInput(""), "empty second password rejected");
    check(
        !L054_ChallengeInputGuard.isValidSecondPasswordInput("123"),
        "too-short (3-char) second password rejected");
    check(
        !L054_ChallengeInputGuard.isValidSecondPasswordInput("12345678901234567"),
        "too-long (17-char) second password rejected");
    check(
        !L054_ChallengeInputGuard.isValidSecondPasswordInput("\uFF11\uFF12\uFF13\uFF14"),
        "fullwidth second password rejected");
  }

  private static void verifyLegitimateCaptchasAndWideStrings() {
    String[][] validCaptchas = {
      {"AB23CD", "AB23CD"},
      {"ab23cd", "AB23CD"},
      {"aB23cD", "AB23CD"},
      {"234567", "234567"},
      {"89HJNP", "89HJNP"},
      {"zxywvu", "ZXYWVU"},
      {"kmnpqr", "KMNPQR"}
    };
    for (String[] pair : validCaptchas) {
      String actual = L054_ChallengeInputGuard.normalizeStrictCaptchaKey(pair[0]);
      check(
          pair[1].equals(actual),
          "Valid captcha must normalize accurately: " + pair[0] + " -> " + pair[1]);
      check(
          L054_ChallengeInputGuard.constantTimeDigestEquals(pair[1], actual),
          "Normalized valid captcha must pass constantTimeDigestEquals");
    }

    String[] ambiguous = {"0B23CD", "1B23CD", "IB23CD", "OB23CD", "ib23cd", "ob23cd"};
    for (String sample : ambiguous) {
      check(
          L054_ChallengeInputGuard.normalizeStrictCaptchaKey(sample).isEmpty(),
          "Ambiguous non-alphabet char must be rejected: " + sample);
    }

    byte[] validWide = encodeRawWide("ab23cd", true);
    String decoded =
        L054_ChallengeInputGuard.tryReadStrictWideString(
            validWide, 0, L054_ChallengeInputGuard.CAPTCHA_MAX_WIRE_CODE_UNITS);
    check("ab23cd".equals(decoded), "Valid NUL-terminated UTF-16LE wide string must decode");

    byte[] prefixed = new byte[4 + validWide.length];
    System.arraycopy(validWide, 0, prefixed, 4, validWide.length);
    String decodedAtOffset =
        L054_ChallengeInputGuard.tryReadStrictWideString(
            prefixed, 4, L054_ChallengeInputGuard.CAPTCHA_MAX_WIRE_CODE_UNITS);
    check("ab23cd".equals(decodedAtOffset), "Valid wide string at offset 4 must decode");
  }

  private static void verifyLegitimateSecondPasswordsAndDigestContract() {
    String[] validPasswords = {
      "1234", "246810", "778899", "Ab12!@34", "P@ssw0rd_2026!", "1234567890123456"
    };
    for (String pwd : validPasswords) {
      check(
          L054_ChallengeInputGuard.isValidSecondPasswordInput(pwd),
          "Valid second password must pass: " + pwd);
    }

    check(!L054_ChallengeInputGuard.constantTimeDigestEquals("", ""), "empty==empty must be false");
    check(!L054_ChallengeInputGuard.constantTimeDigestEquals(null, null), "null==null must be false");
    check(
        !L054_ChallengeInputGuard.constantTimeDigestEquals("AB23CD", ""),
        "expected vs empty must be false");
    check(
        !L054_ChallengeInputGuard.constantTimeDigestEquals("AB23CD", "AB23CX"),
        "mismatched captcha must be false");
  }

  private static void verifyPostConsumeReplayBlocked() {
    P12EventSessionService.clearCaptchaStateForTest();
    try {
      int charId = 905401;
      Session session = new Session("l054-replay-test", null, Stage.GAME);
      session.characterId(charId);

      P12EventSessionService.issueCaptchaChallenge(null, charId, "AB23CD");
      check(P12EventSessionService.hasPendingCaptcha(charId), "challenge should be pending after issue");

      byte[] validPayload = encodeRawWide("AB23CD", true);
      Map<String, Object> firstReply = new HashMap<>();
      P12EventSessionService.handleWave5(
          null,
          charId,
          session,
          "SessionSystem",
          new Packet(P12EventSessionService.OP_VALIDATE_CAPTCHA, validPayload),
          firstReply);
      check(Integer.valueOf(0).equals(firstReply.get("Result")), "first valid submission returns Result=0");
      check(!P12EventSessionService.hasPendingCaptcha(charId), "challenge must be consumed after success");

      Map<String, Object> replayReply = new HashMap<>();
      P12EventSessionService.handleWave5(
          null,
          charId,
          session,
          "SessionSystem",
          new Packet(P12EventSessionService.OP_VALIDATE_CAPTCHA, validPayload),
          replayReply);
      check(
          Integer.valueOf(1).equals(replayReply.get("Result")),
          "replaying consumed captcha answer must be rejected with Result=1");
    } finally {
      P12EventSessionService.clearCaptchaStateForTest();
    }
  }

  private static void verifyConstantTimeDigestDistribution() {
    String expected = "AB23CD";
    String[] candidates = {
      "ZZZZZZ", // 0-char prefix match
      "AB2ZZZ", // 3-char prefix match
      "AB23CZ", // 5-char prefix match
      "AB23",   // unequal length
      ""        // empty string
    };
    int warmupIterations = 15_000;
    boolean sink = false;
    for (int i = 0; i < warmupIterations; i++) {
      sink ^= L054_ChallengeInputGuard.constantTimeDigestEquals(expected, candidates[i % candidates.length]);
    }

    int rounds = 21;
    int opsPerRound = 1_500;
    long[][] samples = new long[candidates.length][rounds];
    for (int r = 0; r < rounds; r++) {
      for (int offset = 0; offset < candidates.length; offset++) {
        int idx = (r + offset) % candidates.length;
        String candidate = candidates[idx];
        long t0 = System.nanoTime();
        for (int op = 0; op < opsPerRound; op++) {
          sink ^= L054_ChallengeInputGuard.constantTimeDigestEquals(expected, candidate);
        }
        samples[idx][r] = System.nanoTime() - t0;
      }
    }

    long minMedian = Long.MAX_VALUE;
    long maxMedian = 0L;
    for (int idx = 0; idx < candidates.length; idx++) {
      Arrays.sort(samples[idx]);
      long median = samples[idx][rounds / 2];
      minMedian = Math.min(minMedian, median);
      maxMedian = Math.max(maxMedian, median);
    }

    double ratio = (double) maxMedian / (double) Math.max(1L, minMedian);
    check(!sink, "mismatched timing candidates must never match expected key");
    check(
        ratio <= 2.5,
        String.format(
            "constantTimeDigestEquals timing skew too large: ratio=%.2f (minMedian=%dns, maxMedian=%dns)",
            ratio, minMedian, maxMedian));
    System.out.printf(
        "L054 timing ratio=%.2f (minMedian=%dns, maxMedian=%dns)%n", ratio, minMedian, maxMedian);
  }

  private static byte[] encodeRawWide(String text, boolean includeTrailingNul) {
    int codeUnits = text.length() + (includeTrailingNul ? 1 : 0);
    byte[] out = new byte[2 + codeUnits * 2];
    out[0] = (byte) (codeUnits & 0xFF);
    out[1] = (byte) ((codeUnits >>> 8) & 0xFF);
    byte[] utf16 = text.getBytes(StandardCharsets.UTF_16LE);
    System.arraycopy(utf16, 0, out, 2, utf16.length);
    return out;
  }

  private static byte[] encodeWideWithCustomTail(String text, char tailChar) {
    int codeUnits = text.length() + 1;
    byte[] out = new byte[2 + codeUnits * 2];
    out[0] = (byte) (codeUnits & 0xFF);
    out[1] = (byte) ((codeUnits >>> 8) & 0xFF);
    byte[] utf16 = text.getBytes(StandardCharsets.UTF_16LE);
    System.arraycopy(utf16, 0, out, 2, utf16.length);
    int tailPos = 2 + utf16.length;
    out[tailPos] = (byte) (tailChar & 0xFF);
    out[tailPos + 1] = (byte) ((tailChar >>> 8) & 0xFF);
    return out;
  }

  private static String escape(String value) {
    StringBuilder sb = new StringBuilder();
    for (int i = 0; i < value.length(); i++) {
      char c = value.charAt(i);
      if (c >= 0x20 && c <= 0x7E) {
        sb.append(c);
      } else {
        sb.append(String.format("\\u%04X", (int) c));
      }
    }
    return sb.toString();
  }

  private static void check(boolean condition, String message) {
    if (!condition) {
      throw new AssertionError("FAIL: " + message);
    }
    CHECKS.incrementAndGet();
  }
}
