// 【模块职责】对抗性模糊测试套件，离线锁定 L072 公会文本清洗、严格 UTF-16LE 解码与宽串参数解包边界契约。
// 【上游入口与下游输出】独立调用 L072_GuildTextCodecGuard 静态入口，验证 5 倍膨胀、二次转义、孤立代理、3 字节包尾与内嵌 NUL 拦截。
// 【线程模型与不变量】单线程确定性种子（PRNG 固定种子），无外部依赖、无数据库与网络副作用。
// 【安全修改指南（供人类与轻量 AI 阅读）】修改 L072_GuildTextCodecGuard 或次日接线后运行本套件，确保全部断言退出码为 0。
package org.jfzr.redteam.fuzz;

import java.io.ByteArrayOutputStream;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Random;
import org.jfzr.redteam.guards.L072_GuildTextCodecGuard;

public final class GuildWarBankFuzzTest_PR1336 {
  private static int assertions;

  private GuildWarBankFuzzTest_PR1336() {}

  public static void main(String[] args) {
    testAmpersandExpansionRejected();
    testIdempotentRepeatEdit();
    testNoticeNewlineCapsAndNormalization();
    testControlFormatAndSurrogateTextRejected();
    testStrictUtf16LeDecoder();
    testWideArgsEnvelopeTailAndDirtyBytes();
    testDeterministicFuzzInvariants();
    System.out.println("PASS: GuildWarBankFuzzTest (" + assertions + " assertions passed)");
  }

  private static void testAmpersandExpansionRejected() {
    String sixtyFourAmps = "&".repeat(64);
    String rejectedMemo =
        L072_GuildTextCodecGuard.sanitizeBoundedIdempotent(sixtyFourAmps, 64, 128, false, 0);
    check(rejectedMemo == null, "64x '&' memo must be rejected after 5x expansion");

    String thirteenAmps = "&".repeat(13);
    check(
        L072_GuildTextCodecGuard.sanitizeBoundedIdempotent(thirteenAmps, 64, 128, false, 0) == null,
        "13x '&' expands to 65 chars / 130 bytes > 64 / 128 and must be rejected");

    String twelveAmps = "&".repeat(12);
    String okAmps =
        L072_GuildTextCodecGuard.sanitizeBoundedIdempotent(twelveAmps, 64, 128, false, 0);
    check("&amp;".repeat(12).equals(okAmps), "12x '&' expands to 60 chars / 120 bytes and fits");

    String normalText = "公会战备忘: Alpha & Beta <Lv.75>";
    String escaped =
        L072_GuildTextCodecGuard.sanitizeBoundedIdempotent(normalText, 64, 128, false, 0);
    check(
        "公会战备忘: Alpha &amp; Beta &lt;Lv.75&gt;".equals(escaped),
        "valid Chinese + ASCII guild memo escaped accurately");
  }

  private static void testIdempotentRepeatEdit() {
    String raw = "A & B < C > D &amp; E &lt; F &gt; G";
    String first = L072_GuildTextCodecGuard.sanitizeBoundedIdempotent(raw, 128, 256, false, 0);
    check(
        "A &amp; B &lt; C &gt; D &amp; E &lt; F &gt; G".equals(first),
        "first pass escapes raw tokens and preserves normalized entities");
    String second = L072_GuildTextCodecGuard.sanitizeBoundedIdempotent(first, 128, 256, false, 0);
    check(first.equals(second), "second pass must be idempotent without &amp;amp; inflation");
    String third = L072_GuildTextCodecGuard.sanitizeBoundedIdempotent(second, 128, 256, false, 0);
    check(first.equals(third), "third pass remains identical");
  }

  private static void testNoticeNewlineCapsAndNormalization() {
    String crlfNotice = "第一行\r\n第二行\r第三行";
    String normalized =
        L072_GuildTextCodecGuard.sanitizeBoundedIdempotent(crlfNotice, 120, 240, true, 4);
    check("第一行\n第二行\n第三行".equals(normalized), "CRLF and CR normalize to LF when allowed");

    String tooManyLines = "a\nb\nc\nd\ne\nf";
    check(
        L072_GuildTextCodecGuard.sanitizeBoundedIdempotent(tooManyLines, 120, 240, true, 4) == null,
        "notice exceeding total newline cap must be rejected");

    String consecutiveBlankLines = "a\n\n\nb";
    check(
        L072_GuildTextCodecGuard.sanitizeBoundedIdempotent(consecutiveBlankLines, 120, 240, true, 8)
            == null,
        "notice exceeding consecutive newline cap must be rejected");

    String paragraphBreak = "第一段\n\n第二段";
    check(
        "第一段\n\n第二段"
            .equals(
                L072_GuildTextCodecGuard.sanitizeBoundedIdempotent(
                    paragraphBreak, 120, 240, true, 4)),
        "single blank line paragraph break is permitted");

    check(
        L072_GuildTextCodecGuard.sanitizeBoundedIdempotent("line1\nline2", 64, 128, false, 0)
            == null,
        "newline rejected when allowNewline is false");
  }

  private static void testControlFormatAndSurrogateTextRejected() {
    check(
        L072_GuildTextCodecGuard.sanitizeBoundedIdempotent("abc\u0000def", 64, 128, false, 0)
            == null,
        "NUL control character rejected");
    check(
        L072_GuildTextCodecGuard.sanitizeBoundedIdempotent("abc\u202Edef", 64, 128, false, 0)
            == null,
        "bidi format character U+202E rejected");
    check(
        L072_GuildTextCodecGuard.sanitizeBoundedIdempotent("abc\uD800def", 64, 128, false, 0)
            == null,
        "lone high surrogate in String rejected");
    check(
        L072_GuildTextCodecGuard.sanitizeBoundedIdempotent("abc\u2028def", 64, 128, true, 4)
            == null,
        "line separator U+2028 rejected");
  }

  private static void testStrictUtf16LeDecoder() {
    byte[] loneHigh = new byte[] {0x00, (byte) 0xD8};
    expectIllegalArgument(
        () -> L072_GuildTextCodecGuard.decodeStrictUtf16Le(loneHigh, 0, loneHigh.length),
        "lone high surrogate 0x00 0xD8 must be rejected instead of U+FFFD");

    byte[] loneLow = new byte[] {0x00, (byte) 0xDC};
    expectIllegalArgument(
        () -> L072_GuildTextCodecGuard.decodeStrictUtf16Le(loneLow, 0, loneLow.length),
        "lone low surrogate 0x00 0xDC must be rejected");

    byte[] reversedPair = new byte[] {0x00, (byte) 0xDC, 0x00, (byte) 0xD8};
    expectIllegalArgument(
        () -> L072_GuildTextCodecGuard.decodeStrictUtf16Le(reversedPair, 0, reversedPair.length),
        "reversed surrogate pair must be rejected");

    byte[] embeddedNul = new byte[] {0x41, 0x00, 0x00, 0x00, 0x42, 0x00};
    expectIllegalArgument(
        () -> L072_GuildTextCodecGuard.decodeStrictUtf16Le(embeddedNul, 0, embeddedNul.length),
        "embedded U+0000 must be rejected");

    byte[] oddBytes = new byte[] {0x41, 0x00, 0x42};
    expectIllegalArgument(
        () -> L072_GuildTextCodecGuard.decodeStrictUtf16Le(oddBytes, 0, oddBytes.length),
        "odd UTF-16LE byte length must be rejected");

    byte[] validMixed = "疾风公会Alpha😀".getBytes(StandardCharsets.UTF_16LE);
    check(
        "疾风公会Alpha😀"
            .equals(L072_GuildTextCodecGuard.decodeStrictUtf16Le(validMixed, 0, validMixed.length)),
        "valid CJK + ASCII + surrogate pair decodes cleanly");
  }

  private static void testWideArgsEnvelopeTailAndDirtyBytes() {
    byte[] nativeTail = new byte[] {0x07, (byte) 0xAA, 0x55};
    byte[] singleWithTail = concat(wstr("RenamedAlpha"), nativeTail);
    List<String> singleDecoded = L072_GuildTextCodecGuard.decodeWideArgsStrict(singleWithTail, 2);
    check(
        List.of("RenamedAlpha").equals(singleDecoded),
        "single-arg rename packet with 3-byte native envelope tail decodes accurately");

    byte[] singleNoTail = wstr("RenamedAlpha");
    check(
        List.of("RenamedAlpha").equals(L072_GuildTextCodecGuard.decodeWideArgsStrict(singleNoTail, 2)),
        "single-arg rename packet without tail remains compatible");

    byte[] dualWithTail = concat(wstr("AlphaGuild"), wstr("NewAlpha"), nativeTail);
    check(
        List.of("AlphaGuild", "NewAlpha")
            .equals(L072_GuildTextCodecGuard.decodeWideArgsStrict(dualWithTail, 2)),
        "dual-arg rename packet with 3-byte native tail decodes accurately");

    byte[] dualEmbeddedNul = concat(wstr("AlphaGuild"), rawWstrWithEmbeddedNul("New", "Evil"));
    check(
        L072_GuildTextCodecGuard.decodeWideArgsStrict(dualEmbeddedNul, 2) == null,
        "dual-arg packet with embedded 0x00 0x00 must return null");

    byte[] dualTrailing2B = concat(wstr("AlphaGuild"), wstr("NewAlpha"), new byte[] {0x11, 0x22});
    check(
        L072_GuildTextCodecGuard.decodeWideArgsStrict(dualTrailing2B, 2) == null,
        "dual-arg packet with 2 trailing dirty bytes must return null");

    byte[] dualTrailing4B =
        concat(wstr("AlphaGuild"), wstr("NewAlpha"), new byte[] {(byte) 0xDE, (byte) 0xAD, (byte) 0xBE, (byte) 0xEF});
    check(
        L072_GuildTextCodecGuard.decodeWideArgsStrict(dualTrailing4B, 2) == null,
        "dual-arg packet with 4 trailing dirty bytes must return null");

    byte[] dualTrailing5B =
        concat(wstr("AlphaGuild"), wstr("NewAlpha"), new byte[] {1, 2, 3, 4, 5});
    check(
        L072_GuildTextCodecGuard.decodeWideArgsStrict(dualTrailing5B, 2) == null,
        "dual-arg packet with 5 trailing dirty bytes must return null");

    byte[] loneSurrogateArg =
        concat(new byte[] {0x02, 0x00, 0x00, (byte) 0xD8, 0x00, 0x00}, nativeTail);
    check(
        L072_GuildTextCodecGuard.decodeWideArgsStrict(loneSurrogateArg, 2) == null,
        "wide arg containing lone high surrogate must return null");

    byte[] threeArgs = concat(wstr("A"), wstr("B"), wstr("C"));
    check(
        L072_GuildTextCodecGuard.decodeWideArgsStrict(threeArgs, 2) == null,
        "packet exceeding maxArgs must return null");
  }

  private static void testDeterministicFuzzInvariants() {
    Random rng = new Random(0x0072_2026L);
    String[] tokens = {"&", "<", ">", "&amp;", "&lt;", "&gt;", "A", "中", "\n", "\r\n", " "};
    for (int i = 0; i < 500; i++) {
      StringBuilder sb = new StringBuilder();
      int count = rng.nextInt(40);
      for (int j = 0; j < count; j++) {
        sb.append(tokens[rng.nextInt(tokens.length)]);
      }
      String raw = sb.toString();
      boolean allowNl = (i & 1) == 0;
      String first =
          L072_GuildTextCodecGuard.sanitizeBoundedIdempotent(raw, 64, 128, allowNl, 4);
      if (first != null) {
        check(first.codePointCount(0, first.length()) <= 64, "fuzz codePoint bound holds");
        check(first.length() * 2 <= 128, "fuzz UTF-16LE byte bound holds");
        String second =
            L072_GuildTextCodecGuard.sanitizeBoundedIdempotent(first, 64, 128, allowNl, 4);
        check(first.equals(second), "fuzz idempotency invariant holds");
      }
    }

    for (int i = 0; i < 500; i++) {
      byte[] noise = new byte[rng.nextInt(64)];
      rng.nextBytes(noise);
      List<String> decoded = L072_GuildTextCodecGuard.decodeWideArgsStrict(noise, 2);
      if (decoded != null) {
        check(decoded.size() <= 2, "fuzz decoded arg count <= maxArgs");
        for (String arg : decoded) {
          check(arg.indexOf('\0') < 0, "fuzz decoded arg has no embedded NUL");
        }
      }
    }
  }

  private static byte[] wstr(String text) {
    byte[] utf16 = text.getBytes(StandardCharsets.UTF_16LE);
    int units = text.length() + 1;
    ByteArrayOutputStream out = new ByteArrayOutputStream(2 + units * 2);
    out.write(units & 0xFF);
    out.write((units >>> 8) & 0xFF);
    out.writeBytes(utf16);
    out.write(0);
    out.write(0);
    return out.toByteArray();
  }

  private static byte[] rawWstrWithEmbeddedNul(String prefix, String suffix) {
    byte[] a = prefix.getBytes(StandardCharsets.UTF_16LE);
    byte[] b = suffix.getBytes(StandardCharsets.UTF_16LE);
    int units = prefix.length() + 1 + suffix.length() + 1;
    ByteArrayOutputStream out = new ByteArrayOutputStream(2 + units * 2);
    out.write(units & 0xFF);
    out.write((units >>> 8) & 0xFF);
    out.writeBytes(a);
    out.write(0);
    out.write(0);
    out.writeBytes(b);
    out.write(0);
    out.write(0);
    return out.toByteArray();
  }

  private static byte[] concat(byte[]... parts) {
    ByteArrayOutputStream out = new ByteArrayOutputStream();
    for (byte[] part : parts) {
      out.writeBytes(part);
    }
    return out.toByteArray();
  }

  private static void expectIllegalArgument(Runnable action, String message) {
    try {
      action.run();
    } catch (IllegalArgumentException expected) {
      assertions++;
      return;
    }
    throw new AssertionError("Expected IllegalArgumentException: " + message);
  }

  private static void check(boolean condition, String message) {
    if (!condition) {
      throw new AssertionError("FAIL: " + message);
    }
    assertions++;
  }
}
