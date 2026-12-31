/* 【模块职责】回归验证 L054 安全键盘 Fail-Closed 种子守卫与 9 类畸形质询/二级密码语料的 100% 拒绝率与合法输入零误杀。
 * 【上游入口与下游输出】直接测试 L054_SecurityKeyboardSeedGuard 及复用链路 L054_ChallengeInputGuard，并探针校验 0x841D 签发状态机。
 * 【线程模型与不变量】单 JVM 顺序执行、零外部数据库与网络依赖；断言 9 类畸形语料与跳过 0x841D 均 100% 拒绝，合法 KEY123 与有效种子一次通过。
 * 【安全修改指南（供人类与轻量 AI 阅读）】先运行 JAVA_TOOL_OPTIONS=-Xmx2g python3 server-source/build.py，再编译并执行本类 main 入口。
 */

package org.jfzr.redteam.fuzz;

import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.HashMap;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicInteger;
import org.jfzr.feature.P12EventSessionService;
import org.jfzr.protocol.Packet;
import org.jfzr.redteam.guards.L054_SecurityKeyboardSeedGuard;
import org.jfzr.session.Session;
import org.jfzr.session.Stage;

public final class L054_SecKbAndInputHardeningTest {
  private static final AtomicInteger CHECKS = new AtomicInteger();

  private record SeedStub(int seed, long expiresAtMs) {}

  private L054_SecKbAndInputHardeningTest() {}

  public static void main(String[] args) {
    int rejectedClasses = 0;
    rejectedClasses += verifyClass1ControlCharWrappedKey();
    rejectedClasses += verifyClass2GermanSharpSFolding();
    rejectedClasses += verifyClass3MalformedWideStrings();
    rejectedClasses += verifyClass4FullwidthChars();
    rejectedClasses += verifyClass5CyrillicHomoglyphs();
    rejectedClasses += verifyClass6PureWhitespaceSecrets();
    rejectedClasses += verifyClass7ZeroWidthSecrets();
    rejectedClasses += verifyClass8ControlCharSecrets();
    rejectedClasses += verifyClass9Overlong4096Secret();
    check(rejectedClasses == 9, "All 9 malformed input classes must achieve 100% rejection");

    verifySeedGuardSkip0x841DRejected();
    verifySeedGuardBlankRevokedExpiredRejected();
    verifySeedGuardValidOnceAndReplayBlocked();
    verifyLegitimateKey123AndSecretsZeroFalsePositive();
    verifyConstantTimeDigestContract();
    verifySecurityKeyboard0x841DIssueLifecycle();

    System.out.println(
        "L054_SecKbAndInputHardeningTest PASS (malformedClassesRejected="
            + rejectedClasses
            + "/9, checks="
            + CHECKS.get()
            + ")");
  }

  private static int verifyClass1ControlCharWrappedKey() {
    String[] corpus = {
      "\u0001KEY123\u0002",
      "\u0000KEY123",
      "KEY123\u0000",
      "\tKEY123\n",
      " KEY123 ",
      "\rKEY123\r\n",
      "KEY\u000123",
      "KEY12\u007F"
    };
    for (String sample : corpus) {
      check(
          L054_SecurityKeyboardSeedGuard.normalizeCaptchaKeyStrict(sample).isEmpty(),
          "Class 1 control-char wrapped key must be rejected: " + escape(sample));
      check(
          !L054_SecurityKeyboardSeedGuard.isValidCaptchaKeyStrict(sample),
          "Class 1 isValidCaptchaKeyStrict must be false: " + escape(sample));
    }
    return 1;
  }

  private static int verifyClass2GermanSharpSFolding() {
    String[] corpus = {"AB\u00DFEF", "AB\u1E9EEF", "\u00DFKEY1", "KEY1\u00DF", "\u00DF\u00DF\u00DF"};
    for (String sample : corpus) {
      check(
          L054_SecurityKeyboardSeedGuard.normalizeCaptchaKeyStrict(sample).isEmpty(),
          "Class 2 German sharp-s folding must be rejected: " + escape(sample));
    }
    return 1;
  }

  private static int verifyClass3MalformedWideStrings() {
    byte[] missingNul = encodeRawWide("KEY123", false);
    check(
        L054_SecurityKeyboardSeedGuard.tryReadStrictWideString(
                missingNul, 0, L054_SecurityKeyboardSeedGuard.CAPTCHA_MAX_WIRE_CODE_UNITS)
            .isEmpty(),
        "Class 3 wide string missing NUL terminator must be rejected");

    byte[] embeddedNul = encodeRawWide("KE\u0000123", true);
    check(
        L054_SecurityKeyboardSeedGuard.tryReadStrictWideString(
                embeddedNul, 0, L054_SecurityKeyboardSeedGuard.CAPTCHA_MAX_WIRE_CODE_UNITS)
            .isEmpty(),
        "Class 3 wide string with embedded NUL must be rejected");

    byte[] truncated = Arrays.copyOf(encodeRawWide("KEY123", true), 8);
    check(
        L054_SecurityKeyboardSeedGuard.tryReadStrictWideString(
                truncated, 0, L054_SecurityKeyboardSeedGuard.CAPTCHA_MAX_WIRE_CODE_UNITS)
            .isEmpty(),
        "Class 3 truncated wide string must be rejected");
    return 1;
  }

  private static int verifyClass4FullwidthChars() {
    String[] corpus = {
      "\uFF2B\uFF25\uFF39\uFF11\uFF12\uFF13",
      "\uFF21\uFF22\uFF12\uFF13\uFF23\uFF24",
      "KEY12\uFF13",
      "\u3000KEY12"
    };
    for (String sample : corpus) {
      check(
          L054_SecurityKeyboardSeedGuard.normalizeCaptchaKeyStrict(sample).isEmpty(),
          "Class 4 fullwidth chars must be rejected: " + escape(sample));
    }
    return 1;
  }

  private static int verifyClass5CyrillicHomoglyphs() {
    String[] corpus = {"\u041AEY123", "K\u0415Y123", "\u0410B23CD", "A\u041223CD"};
    for (String sample : corpus) {
      check(
          L054_SecurityKeyboardSeedGuard.normalizeCaptchaKeyStrict(sample).isEmpty(),
          "Class 5 Cyrillic homoglyphs must be rejected: " + escape(sample));
    }
    return 1;
  }

  private static int verifyClass6PureWhitespaceSecrets() {
    String[] corpus = {"      ", "    ", " \t\r\n ", "12 345", " 135790", "135790 "};
    for (String sample : corpus) {
      check(
          !L054_SecurityKeyboardSeedGuard.isValidPrintableAsciiSecret(sample),
          "Class 6 whitespace secret must be rejected: " + escape(sample));
    }
    return 1;
  }

  private static int verifyClass7ZeroWidthSecrets() {
    String[] corpus = {
      "\u200B\u200C\u200D\u200E",
      "\u200B\u200B\u200B\u200B\u200B\u200B",
      "\uFEFF135790",
      "135\u200B790",
      "135\u2060790"
    };
    for (String sample : corpus) {
      check(
          !L054_SecurityKeyboardSeedGuard.isValidPrintableAsciiSecret(sample),
          "Class 7 zero-width secret must be rejected: " + escape(sample));
    }
    return 1;
  }

  private static int verifyClass8ControlCharSecrets() {
    String[] corpus = {
      "\u000012345", "\u0001KEY123\u0002", "1357\u0007\n", "135790\u007F", "135\r790"
    };
    for (String sample : corpus) {
      check(
          !L054_SecurityKeyboardSeedGuard.isValidPrintableAsciiSecret(sample),
          "Class 8 control-char secret must be rejected: " + escape(sample));
    }
    return 1;
  }

  private static int verifyClass9Overlong4096Secret() {
    String overlong4096 = "A".repeat(4096);
    long startNs = System.nanoTime();
    boolean accepted = L054_SecurityKeyboardSeedGuard.isValidPrintableAsciiSecret(overlong4096);
    long elapsedNs = System.nanoTime() - startNs;
    check(!accepted, "Class 9 4096-char overlong secret must be rejected");
    check(elapsedNs < 5_000_000L, "Class 9 4096-char rejection must be O(1) without PBKDF2 work");

    check(
        !L054_SecurityKeyboardSeedGuard.isValidPrintableAsciiSecret("A".repeat(65)),
        "Class 9 65-char secret (>64 cap) must be rejected");
    check(
        !L054_SecurityKeyboardSeedGuard.isValidPrintableAsciiSecret("123"),
        "Class 9 3-char secret (<4 min) must be rejected");
    check(
        !L054_SecurityKeyboardSeedGuard.isValidPrintableAsciiSecret(""),
        "Class 9 empty secret must be rejected");
    check(
        !L054_SecurityKeyboardSeedGuard.isValidPrintableAsciiSecret(null),
        "Class 9 null secret must be rejected");
    return 1;
  }

  private static void verifySeedGuardSkip0x841DRejected() {
    Map<String, SeedStub> seeds = new ConcurrentHashMap<>();
    String key = "sess-bypass#acc:4201";
    long nowMs = 1_700_000_000_000L;
    long expiresAtMs = nowMs + 300_000L;

    check(
        !L054_SecurityKeyboardSeedGuard.consumeSeedStrict(seeds, key, false, nowMs, expiresAtMs),
        "Skipping 0x841D (absent seed) must fail closed");
    check(
        !L054_SecurityKeyboardSeedGuard.consumeSeedStrict(
            seeds, key, false, nowMs, SeedStub::expiresAtMs),
        "Overload skipping 0x841D (absent seed) must fail closed");
  }

  private static void verifySeedGuardBlankRevokedExpiredRejected() {
    long nowMs = 1_700_000_000_000L;
    Map<String, SeedStub> seeds = new ConcurrentHashMap<>();

    check(
        !L054_SecurityKeyboardSeedGuard.consumeSeedStrict(
            null, "sess#acc:1", false, nowMs, nowMs + 60_000L),
        "Null seed map must fail closed");
    check(
        !L054_SecurityKeyboardSeedGuard.consumeSeedStrict(
            seeds, null, false, nowMs, nowMs + 60_000L),
        "Null key must fail closed");
    check(
        !L054_SecurityKeyboardSeedGuard.consumeSeedStrict(
            seeds, "", false, nowMs, nowMs + 60_000L),
        "Empty key must fail closed");
    check(
        !L054_SecurityKeyboardSeedGuard.consumeSeedStrict(
            seeds, "   ", false, nowMs, nowMs + 60_000L),
        "Blank key must fail closed");

    String revokedKey = "sess-revoked#acc:4202";
    seeds.put(revokedKey, new SeedStub(12345, nowMs + 60_000L));
    check(
        !L054_SecurityKeyboardSeedGuard.consumeSeedStrict(
            seeds, revokedKey, true, nowMs, nowMs + 60_000L),
        "Revoked session must fail closed");
    check(!seeds.containsKey(revokedKey), "Revoked session seed must be burned on attempt");

    String expiredKey = "sess-expired#acc:4203";
    seeds.put(expiredKey, new SeedStub(54321, nowMs - 1L));
    check(
        !L054_SecurityKeyboardSeedGuard.consumeSeedStrict(
            seeds, expiredKey, false, nowMs, SeedStub::expiresAtMs),
        "Expired seed must fail closed");
    check(!seeds.containsKey(expiredKey), "Expired seed must be burned on attempt");

    String zeroExpiryKey = "sess-zero#acc:4204";
    seeds.put(zeroExpiryKey, new SeedStub(11111, 0L));
    check(
        !L054_SecurityKeyboardSeedGuard.consumeSeedStrict(seeds, zeroExpiryKey, false, nowMs, 0L),
        "Non-positive expiresAtMs must fail closed");
  }

  private static void verifySeedGuardValidOnceAndReplayBlocked() {
    long nowMs = 1_700_000_000_000L;
    long expiresAtMs = nowMs + 300_000L;
    Map<String, SeedStub> seeds = new ConcurrentHashMap<>();
    String key = "sess-legit#acc:4205";
    seeds.put(key, new SeedStub(98765, expiresAtMs));

    check(
        L054_SecurityKeyboardSeedGuard.consumeSeedStrict(seeds, key, false, nowMs, expiresAtMs),
        "Valid issued unexpired seed must pass once");
    check(!seeds.containsKey(key), "Consumed seed must be removed immediately");
    check(
        !L054_SecurityKeyboardSeedGuard.consumeSeedStrict(seeds, key, false, nowMs, expiresAtMs),
        "Replaying already-consumed seed must fail closed");

    String exactBoundaryKey = "sess-boundary#acc:4206";
    seeds.put(exactBoundaryKey, new SeedStub(24680, nowMs));
    check(
        L054_SecurityKeyboardSeedGuard.consumeSeedStrict(
            seeds, exactBoundaryKey, false, nowMs, SeedStub::expiresAtMs),
        "Seed at exact expiresAtMs boundary (nowMs == expiresAtMs) must pass once");
  }

  private static void verifyLegitimateKey123AndSecretsZeroFalsePositive() {
    String[][] validKeys = {
      {"KEY123", "KEY123"},
      {"key123", "KEY123"},
      {"KeY123", "KEY123"},
      {"AB23CD", "AB23CD"},
      {"ab23cd", "AB23CD"},
      {"012345", "012345"}
    };
    for (String[] pair : validKeys) {
      String normalized = L054_SecurityKeyboardSeedGuard.normalizeCaptchaKeyStrict(pair[0]);
      check(
          pair[1].equals(normalized),
          "Valid ASCII alphanumeric key must normalize accurately: " + pair[0] + " -> " + pair[1]);
      check(
          L054_SecurityKeyboardSeedGuard.isValidCaptchaKeyStrict(pair[0]),
          "Valid ASCII alphanumeric key must be accepted: " + pair[0]);
      check(
          L054_SecurityKeyboardSeedGuard.constantTimeEquals(pair[1], normalized),
          "Normalized valid key must match via constantTimeEquals: " + pair[1]);
    }

    String[] validSecrets = {
      "1234",
      "135790",
      "KEY123",
      "Ab12!@34",
      "P@ssw0rd_2026!",
      "A".repeat(L054_SecurityKeyboardSeedGuard.MAX_SECRET_LENGTH)
    };
    for (String secret : validSecrets) {
      check(
          L054_SecurityKeyboardSeedGuard.isValidPrintableAsciiSecret(secret),
          "Valid printable ASCII secret (<=64 chars) must pass: len=" + secret.length());
    }
  }

  private static void verifyConstantTimeDigestContract() {
    check(
        L054_SecurityKeyboardSeedGuard.constantTimeEquals("KEY123", "KEY123"),
        "Identical keys must match");
    check(
        !L054_SecurityKeyboardSeedGuard.constantTimeEquals("KEY123", "KEY124"),
        "Different keys must not match");
    check(
        !L054_SecurityKeyboardSeedGuard.constantTimeEquals("KEY123", ""),
        "Expected vs empty must not match");
    check(
        !L054_SecurityKeyboardSeedGuard.constantTimeEquals("", ""),
        "Empty vs empty must not match");
    check(
        !L054_SecurityKeyboardSeedGuard.constantTimeEquals(null, null),
        "Null vs null must not match");
  }

  private static void verifySecurityKeyboard0x841DIssueLifecycle() {
    P12EventSessionService.clearSecurityKeyboardStateForTest();
    try {
      Session session = new Session("l054-seckb-test", null, Stage.GAME);
      session.accountId(4209L);
      session.account("l054_legit_user");
      Map<String, Object> kbReply = new HashMap<>();
      P12EventSessionService.handleWave5(
          null,
          0,
          session,
          "SessionSystem",
          new Packet(P12EventSessionService.OP_CREATE_SECURITY_KB, new byte[0]),
          kbReply);
      check(
          Integer.valueOf(0).equals(kbReply.get("Result")),
          "0x841D RequestCreateSecurityKeyboard must succeed with Result=0");
      int issuedSeed = P12EventSessionService.activeSecurityKeyboardSeed(session);
      check(issuedSeed > 0, "0x841D must register a positive active seed");
    } finally {
      P12EventSessionService.clearSecurityKeyboardStateForTest();
    }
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
