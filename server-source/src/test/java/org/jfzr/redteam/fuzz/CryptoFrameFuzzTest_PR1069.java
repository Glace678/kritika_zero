/* 【模块职责】验证 L051_ProtocolEdgeGuard 针对 PROBE-8 四项协议边界缺陷的拦截与正常路径等价性。
 * 【上游入口与下游输出】独立运行纯内存单测，不依赖数据库或资产文件，输出通过摘要。
 * 【线程模型与不变量】单线程执行，测试修改的系统属性均在 finally 中恢复原值。
 * 【安全修改指南（供人类与轻量 AI 阅读）】改动 L051_ProtocolEdgeGuard 或协议底层时同步运行本套件。
 */

package org.jfzr.redteam.fuzz;

import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import org.jfzr.protocol.FrameCodec;
import org.jfzr.protocol.Packet;
import org.jfzr.protocol.PacketReader;
import org.jfzr.protocol.PacketWriter;
import org.jfzr.redteam.guards.L051_ProtocolEdgeGuard;

public final class CryptoFrameFuzzTest_PR1069 {
  private static final int NORMAL_OPCODE = 0x1234;
  private static final int SENSITIVE_LOGIN_OPCODE = 0xB685;

  private CryptoFrameFuzzTest_PR1069() {}

  public static void main(String[] args) {
    verifySafeLenPrefixedUtf8();
    verifySafeReadLenPrefixedUtf8();
    verifySafeEnvelopePayload();
    verifySafePreview();
    System.out.println("l051_crypto_frame_fuzz: all 4 PROBE-8 boundary suites passed");
  }

  private static void verifySafeLenPrefixedUtf8() {
    PacketWriter oversizedAsciiWriter = new PacketWriter();
    String oversizedAscii = "A".repeat(65536);
    expectIllegalArg(
        "65536B ASCII utf8 write rejected",
        () -> L051_ProtocolEdgeGuard.safeLenPrefixedUtf8(oversizedAsciiWriter, oversizedAscii));
    assertEquals(0, oversizedAsciiWriter.size(), "writer untouched after oversized ASCII rejection");

    PacketWriter oversizedCjkWriter = new PacketWriter();
    String oversizedCjk = "中".repeat(21846);
    assertEquals(21846, oversizedCjk.length(), "CJK char length < 65535");
    assertEquals(
        65538, oversizedCjk.getBytes(StandardCharsets.UTF_8).length, "CJK UTF-8 byte length > 65535");
    expectIllegalArg(
        "multibyte UTF-8 exceeding 65535B rejected",
        () -> L051_ProtocolEdgeGuard.safeLenPrefixedUtf8(oversizedCjkWriter, oversizedCjk));
    assertEquals(0, oversizedCjkWriter.size(), "writer untouched after oversized CJK rejection");

    expectIllegalArg(
        "null PacketWriter rejected",
        () -> L051_ProtocolEdgeGuard.safeLenPrefixedUtf8(null, "ok"));

    String maxExact = "B".repeat(65535);
    PacketWriter validWriter = new PacketWriter();
    L051_ProtocolEdgeGuard.safeLenPrefixedUtf8(validWriter, maxExact);
    L051_ProtocolEdgeGuard.safeLenPrefixedUtf8(validWriter, null);
    L051_ProtocolEdgeGuard.safeLenPrefixedUtf8(validWriter, "疾风之刃");

    PacketReader reader = new PacketReader(validWriter.toByteArray());
    assertStringEquals(maxExact, L051_ProtocolEdgeGuard.safeReadLenPrefixedUtf8(reader), "65535B roundtrip");
    assertStringEquals("", L051_ProtocolEdgeGuard.safeReadLenPrefixedUtf8(reader), "null->empty roundtrip");
    assertStringEquals("疾风之刃", L051_ProtocolEdgeGuard.safeReadLenPrefixedUtf8(reader), "CJK roundtrip");
    assertEquals(0, reader.remaining(), "all bytes consumed");
  }

  private static void verifySafeReadLenPrefixedUtf8() {
    byte[] truncatedAtZero = new byte[] {0x10, 0x00, 'a', 'b'};
    PacketReader readerZero = new PacketReader(truncatedAtZero);
    expectIllegalArg(
        "truncated lenPrefixedUtf8 rejected at pos=0",
        () -> L051_ProtocolEdgeGuard.safeReadLenPrefixedUtf8(readerZero));
    assertEquals(0, readerZero.position(), "reader.position() remains 0 after failed read");
    assertEquals(4, readerZero.remaining(), "reader.remaining() intact after failed read");

    byte[] truncatedMid = new byte[] {0x01, 0x02, 0x03, (byte) 0xFF, (byte) 0xFF, 'x'};
    PacketReader readerMid = new PacketReader(truncatedMid);
    readerMid.bytes(3);
    assertEquals(3, readerMid.position(), "mid-cursor initial pos=3");
    expectIllegalArg(
        "truncated lenPrefixedUtf8 rejected at pos=3",
        () -> L051_ProtocolEdgeGuard.safeReadLenPrefixedUtf8(readerMid));
    assertEquals(3, readerMid.position(), "reader.position() remains 3 after mid-cursor failure");

    PacketReader oneByte = new PacketReader(new byte[] {0x01});
    expectIllegalArg(
        "1B buffer rejected",
        () -> L051_ProtocolEdgeGuard.safeReadLenPrefixedUtf8(oneByte));
    assertEquals(0, oneByte.position(), "1B buffer cursor unchanged");

    expectIllegalArg(
        "null PacketReader rejected",
        () -> L051_ProtocolEdgeGuard.safeReadLenPrefixedUtf8(null));
  }

  private static void verifySafeEnvelopePayload() {
    expectIllegalArg(
        "null packet rejected with IAE (not NPE)",
        () -> L051_ProtocolEdgeGuard.safeEnvelopePayload(null, 0, 64));

    Packet nullBodyPacket = new Packet(NORMAL_OPCODE, null);
    expectIllegalArg(
        "Packet(op, null) rejected with IAE (not NPE)",
        () -> L051_ProtocolEdgeGuard.safeEnvelopePayload(nullBodyPacket, 0, 64));

    byte[] rawPayload = new byte[] {0x11, 0x22, 0x33, 0x44};
    byte[] validBody = withValidNativeTrailer(NORMAL_OPCODE, rawPayload);
    byte[] extracted =
        L051_ProtocolEdgeGuard.safeEnvelopePayload(new Packet(NORMAL_OPCODE, validBody), 4, 64);
    if (!Arrays.equals(rawPayload, extracted)) {
      throw new AssertionError("valid CRC-16 native payload mismatch");
    }

    String prevLegacy = System.getProperty("jfzr.test.legacyUplinks");
    try {
      System.clearProperty("jfzr.test.legacyUplinks");
      byte[] bypassBody = new byte[] {0x11, 0x22, 0x33, 0x44, 0x00, (byte) 0xAA, 0x55};
      expectIllegalArg(
          "non-test mode rejects 0xAA55 bypass",
          () ->
              L051_ProtocolEdgeGuard.safeEnvelopePayload(
                  new Packet(NORMAL_OPCODE, bypassBody), 4, 64));
    } finally {
      restoreProperty("jfzr.test.legacyUplinks", prevLegacy);
    }

    expectIllegalArg(
        "invalid bounds rejected",
        () -> L051_ProtocolEdgeGuard.safeEnvelopePayload(new Packet(NORMAL_OPCODE, validBody), 10, 4));
  }

  private static void verifySafePreview() {
    String prevDiag = System.getProperty("jfzr.diagnostics.frames");
    try {
      System.setProperty("jfzr.diagnostics.frames", "true");
      assertStringEquals(
          "[null]",
          L051_ProtocolEdgeGuard.safePreview(NORMAL_OPCODE, null),
          "diagnostics enabled + null data returns [null]");
      assertStringEquals(
          "[redacted]",
          L051_ProtocolEdgeGuard.safePreview(SENSITIVE_LOGIN_OPCODE, null),
          "sensitive opcode + null data still returns [redacted]");
      assertStringEquals(
          "0a0b0c",
          L051_ProtocolEdgeGuard.safePreview(NORMAL_OPCODE, new byte[] {0x0A, 0x0B, 0x0C}),
          "diagnostics enabled + non-null data returns hex");

      System.setProperty("jfzr.diagnostics.frames", "false");
      assertStringEquals(
          "[disabled]",
          L051_ProtocolEdgeGuard.safePreview(NORMAL_OPCODE, null),
          "diagnostics disabled + normal opcode returns [disabled]");
      assertStringEquals(
          "[redacted]",
          L051_ProtocolEdgeGuard.safePreview(SENSITIVE_LOGIN_OPCODE, null),
          "diagnostics disabled + sensitive opcode returns [redacted]");
    } finally {
      restoreProperty("jfzr.diagnostics.frames", prevDiag);
    }
  }

  private static byte[] withValidNativeTrailer(int opcode, byte[] payload) {
    byte[] body = Arrays.copyOf(payload, payload.length + 3);
    int total = FrameCodec.HEADER_LEN + body.length;
    int stream = FrameCodec.HASH_NETSTREAM;
    int crc = 0;
    crc = crc16Step(crc, total);
    crc = crc16Step(crc, total >>> 8);
    crc = crc16Step(crc, stream);
    crc = crc16Step(crc, stream >>> 8);
    crc = crc16Step(crc, opcode);
    crc = crc16Step(crc, opcode >>> 8);
    for (int i = 0; i < body.length - 2; i++) {
      crc = crc16Step(crc, body[i]);
    }
    body[body.length - 2] = (byte) ((crc >>> 8) & 0xFF);
    body[body.length - 1] = (byte) (crc & 0xFF);
    return body;
  }

  private static int crc16Step(int crc, int input) {
    crc ^= (input & 0xFF) << 8;
    for (int bit = 0; bit < 8; bit++) {
      int poly = (crc & 0x8000) != 0 ? 0x8005 : 0;
      crc = ((crc << 1) ^ poly) & 0xFFFF;
    }
    return crc;
  }

  private static void restoreProperty(String key, String previousValue) {
    if (previousValue == null) {
      System.clearProperty(key);
    } else {
      System.setProperty(key, previousValue);
    }
  }

  private static void expectIllegalArg(String label, Runnable action) {
    try {
      action.run();
    } catch (IllegalArgumentException expected) {
      return;
    } catch (Throwable other) {
      throw new AssertionError(
          label + " threw " + other.getClass().getName() + " instead of IllegalArgumentException",
          other);
    }
    throw new AssertionError(label + " did not throw IllegalArgumentException");
  }

  private static void assertEquals(int expected, int actual, String label) {
    if (expected != actual) {
      throw new AssertionError(label + ": expected " + expected + ", got " + actual);
    }
  }

  private static void assertStringEquals(String expected, String actual, String label) {
    if (!expected.equals(actual)) {
      throw new AssertionError(label + ": expected \"" + expected + "\", got \"" + actual + "\"");
    }
  }
}
