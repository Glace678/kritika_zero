/* 【模块职责】定向回归验证 P12WireDecoders 的宽串 NUL 终止符、内嵌零拦截、防溢出偏移与 readIntAt 边界保护。
 * 【上下游】直接调用同包 org.jfzr.feature.P12WireDecoders 的包级静态解码方法，无外部数据库或网络依赖。
 * 【不变量】非法宽串统一返回 ""/-1 且不抛出越界异常；readIntAt 非法输入统一抛出 IllegalArgumentException；合法解码行为完全不变。
 * 【修改指南】调整 P12WireDecoders 边界逻辑后单独运行本类，并与 P12AllWavesRegression、P12DeepeningRegression、TradeCurrencyOfferRegression 联合验证。
 */
package org.jfzr.feature;

import java.nio.charset.StandardCharsets;

public final class P12WireDecodersHardeningRegression {
  private P12WireDecodersHardeningRegression() {}

  public static void main(String[] args) {
    verifyMissingNulTerminator();
    verifyEmbeddedNulRejected();
    verifyBoundsAndOverflowGuards();
    verifyReadIntAtBoundsAndNullGuards();
    verifyValidDecodingRegression();
    System.out.println("P12WireDecodersHardeningRegression PASSED");
  }

  private static void verifyMissingNulTerminator() {
    byte[] missingNul = rawWidePacket(3, 'A', 'B', 'X');
    check("".equals(P12WireDecoders.tryReadWideStringAt(missingNul, 0)),
        "missing NUL wide string must decode to empty");
    check("".equals(P12WireDecoders.tryReadWideString(missingNul)),
        "missing NUL tryReadWideString must decode to empty");
    check(P12WireDecoders.nextWideStringOffset(missingNul, 0) == -1,
        "missing NUL wide string nextWideStringOffset must return -1");

    byte[] singleNonNul = rawWidePacket(1, 'Z');
    check("".equals(P12WireDecoders.tryReadWideStringAt(singleNonNul, 0)),
        "codeUnits=1 non-NUL must decode to empty");
    check(P12WireDecoders.nextWideStringOffset(singleNonNul, 0) == -1,
        "codeUnits=1 non-NUL nextWideStringOffset must return -1");

    byte[] partialNulHigh = new byte[] {1, 0, 0x00, 0x01};
    check(P12WireDecoders.nextWideStringOffset(partialNulHigh, 0) == -1,
        "partial NUL high byte must be rejected");
    byte[] partialNulLow = new byte[] {1, 0, 0x01, 0x00};
    check(P12WireDecoders.nextWideStringOffset(partialNulLow, 0) == -1,
        "partial NUL low byte must be rejected");
  }

  private static void verifyEmbeddedNulRejected() {
    byte[] embedded = rawWidePacket(4, 'A', '\0', 'B', '\0');
    check("".equals(P12WireDecoders.tryReadWideStringAt(embedded, 0)),
        "embedded NUL wide string must decode to empty");
    check(P12WireDecoders.nextWideStringOffset(embedded, 0) == -1,
        "embedded NUL wide string nextWideStringOffset must return -1");

    byte[] leadingEmbedded = rawWidePacket(3, '\0', 'A', '\0');
    check("".equals(P12WireDecoders.tryReadWideStringAt(leadingEmbedded, 0)),
        "leading embedded NUL must decode to empty");
    check(P12WireDecoders.nextWideStringOffset(leadingEmbedded, 0) == -1,
        "leading embedded NUL nextWideStringOffset must return -1");

    byte[] doubleTrailingNul = rawWidePacket(3, 'A', '\0', '\0');
    check("".equals(P12WireDecoders.tryReadWideStringAt(doubleTrailingNul, 0)),
        "double trailing NUL has embedded NUL and must decode to empty");
    check(P12WireDecoders.nextWideStringOffset(doubleTrailingNul, 0) == -1,
        "double trailing NUL nextWideStringOffset must return -1");
  }

  private static void verifyBoundsAndOverflowGuards() {
    byte[] valid = encodeWideString("OK");
    int[] badOffsets = {-1, Integer.MIN_VALUE, Integer.MAX_VALUE, Integer.MAX_VALUE - 2, valid.length};
    for (int badOffset : badOffsets) {
      check("".equals(P12WireDecoders.tryReadWideStringAt(valid, badOffset)),
          "bad offset must decode to empty: " + badOffset);
      check(P12WireDecoders.nextWideStringOffset(valid, badOffset) == -1,
          "bad offset nextWideStringOffset must return -1: " + badOffset);
    }

    check("".equals(P12WireDecoders.tryReadWideStringAt(null, 0)), "null body must decode to empty");
    check("".equals(P12WireDecoders.tryReadWideString(null)), "null body tryReadWideString must decode to empty");
    check(P12WireDecoders.nextWideStringOffset(null, 0) == -1, "null body nextWideStringOffset must return -1");

    byte[] zeroCodeUnits = new byte[] {0, 0, 0, 0};
    check("".equals(P12WireDecoders.tryReadWideStringAt(zeroCodeUnits, 0)), "codeUnits=0 must decode to empty");
    check(P12WireDecoders.nextWideStringOffset(zeroCodeUnits, 0) == -1, "codeUnits=0 nextWideStringOffset must return -1");

    byte[] truncatedHeader = new byte[] {1, 0, 0};
    check("".equals(P12WireDecoders.tryReadWideStringAt(truncatedHeader, 0)), "truncated 3-byte packet must decode to empty");
    check(P12WireDecoders.nextWideStringOffset(truncatedHeader, 0) == -1, "truncated 3-byte packet must return -1");

    byte[] truncatedPayload = new byte[] {5, 0, 'A', 0, 'B', 0, 0, 0};
    check("".equals(P12WireDecoders.tryReadWideStringAt(truncatedPayload, 0)), "truncated payload must decode to empty");
    check(P12WireDecoders.nextWideStringOffset(truncatedPayload, 0) == -1, "truncated payload must return -1");
  }

  private static void verifyReadIntAtBoundsAndNullGuards() {
    expectIllegalArgument(() -> P12WireDecoders.readIntAt(null, 0), "readIntAt(null, 0)");
    expectIllegalArgument(() -> P12WireDecoders.readIntAt(new byte[2], 0), "readIntAt(len=2, 0)");
    expectIllegalArgument(() -> P12WireDecoders.readIntAt(new byte[4], -1), "readIntAt(len=4, -1)");
    expectIllegalArgument(() -> P12WireDecoders.readIntAt(new byte[4], 1), "readIntAt(len=4, 1)");
    expectIllegalArgument(
        () -> P12WireDecoders.readIntAt(new byte[4], Integer.MAX_VALUE),
        "readIntAt(len=4, Integer.MAX_VALUE)");
    expectIllegalArgument(
        () -> P12WireDecoders.readIntAt(new byte[4], Integer.MAX_VALUE - 2),
        "readIntAt(len=4, Integer.MAX_VALUE - 2)");
  }

  private static void verifyValidDecodingRegression() {
    byte[] emptyWide = new byte[] {1, 0, 0, 0};
    check("".equals(P12WireDecoders.tryReadWideStringAt(emptyWide, 0)),
        "valid empty wide string must decode to empty");
    check(P12WireDecoders.nextWideStringOffset(emptyWide, 0) == 4,
        "valid empty wide string nextWideStringOffset must be 4");

    byte[] ascii = encodeWideString("Hero_01");
    check("Hero_01".equals(P12WireDecoders.tryReadWideString(ascii)),
        "valid ASCII wide string decode");
    check(P12WireDecoders.nextWideStringOffset(ascii, 0) == ascii.length,
        "valid ASCII wide string offset");

    byte[] cjk = encodeWideString("疾风之刃测试");
    check("疾风之刃测试".equals(P12WireDecoders.tryReadWideStringAt(cjk, 0)),
        "valid CJK UTF-16LE wide string decode");
    check(P12WireDecoders.nextWideStringOffset(cjk, 0) == cjk.length,
        "valid CJK UTF-16LE wide string offset");

    byte[] first = encodeWideString("Alpha");
    byte[] second = encodeWideString("中文Beta");
    byte[] combined = new byte[first.length + second.length + 4];
    System.arraycopy(first, 0, combined, 0, first.length);
    System.arraycopy(second, 0, combined, first.length, second.length);
    int intOffset = first.length + second.length;
    combined[intOffset] = 0x78;
    combined[intOffset + 1] = 0x56;
    combined[intOffset + 2] = 0x34;
    combined[intOffset + 3] = (byte) 0x92;

    check("Alpha".equals(P12WireDecoders.tryReadWideStringAt(combined, 0)), "first chained string");
    int secondOffset = P12WireDecoders.nextWideStringOffset(combined, 0);
    check(secondOffset == first.length, "first chained offset");
    check("中文Beta".equals(P12WireDecoders.tryReadWideStringAt(combined, secondOffset)), "second chained string");
    int tailOffset = P12WireDecoders.nextWideStringOffset(combined, secondOffset);
    check(tailOffset == intOffset, "second chained offset");
    check(P12WireDecoders.readIntAt(combined, tailOffset) == 0x92345678,
        "valid little-endian readIntAt after chained strings");
  }

  private static byte[] encodeWideString(String text) {
    byte[] chars = text.getBytes(StandardCharsets.UTF_16LE);
    int codeUnits = text.length() + 1;
    byte[] packet = new byte[2 + codeUnits * 2];
    packet[0] = (byte) (codeUnits & 0xFF);
    packet[1] = (byte) ((codeUnits >>> 8) & 0xFF);
    System.arraycopy(chars, 0, packet, 2, chars.length);
    return packet;
  }

  private static byte[] rawWidePacket(int codeUnits, char... units) {
    byte[] packet = new byte[2 + units.length * 2];
    packet[0] = (byte) (codeUnits & 0xFF);
    packet[1] = (byte) ((codeUnits >>> 8) & 0xFF);
    for (int i = 0; i < units.length; i++) {
      packet[2 + i * 2] = (byte) (units[i] & 0xFF);
      packet[2 + i * 2 + 1] = (byte) ((units[i] >>> 8) & 0xFF);
    }
    return packet;
  }

  private static void expectIllegalArgument(Runnable action, String label) {
    try {
      action.run();
    } catch (IllegalArgumentException expected) {
      return;
    } catch (Throwable other) {
      throw new AssertionError(label + " threw unexpected " + other, other);
    }
    throw new AssertionError(label + " did not throw IllegalArgumentException");
  }

  private static void check(boolean condition, String message) {
    if (!condition) {
      throw new AssertionError(message);
    }
  }
}
