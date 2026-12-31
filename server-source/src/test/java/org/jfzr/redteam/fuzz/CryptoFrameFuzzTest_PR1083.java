/* 【模块职责】验证 PROBE-8 对应的 4 组协议边界缺陷在 L051_ProtocolEdgeGuard_PR1083 下全部被封堵。
 * 【上游入口与下游输出】独立运行无资产纯内存单测，覆盖写入截断、读游标污染、信封空指针/旁路与帧预览空指针。
 * 【线程模型与不变量】单线程执行；修改系统属性后必须在 finally 中严格恢复，避免跨用例污染。
 * 【安全修改指南（供人类与轻量 AI 阅读）】调整 L051_ProtocolEdgeGuard_PR1083 后运行本测试与 PacketReaderBoundsRegression。
 */

package org.jfzr.redteam.fuzz;

import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import org.jfzr.protocol.FrameCodec;
import org.jfzr.protocol.Packet;
import org.jfzr.protocol.PacketReader;
import org.jfzr.protocol.PacketWriter;
import org.jfzr.redteam.guards.L051_ProtocolEdgeGuard_PR1083;

public final class CryptoFrameFuzzTest_PR1083 {
  private static final String PROP_LEGACY_UPLINKS = "jfzr.test.legacyUplinks";
  private static final String PROP_DIAGNOSTICS_FRAMES = "jfzr.diagnostics.frames";
  private static final int NON_SENSITIVE_OP = 0x1234;
  private static final int SENSITIVE_OP_HANDOFF = 46725; // 0xB685

  private CryptoFrameFuzzTest_PR1083() {}

  public static void main(String[] args) {
    verifyProbe8WriterUtf8Limit();
    verifyProbe8ReaderCursorPreservation();
    verifyProbe8EnvelopeNullAndBypassRejection();
    verifyProbe8FramePreviewNullAndRedaction();
    System.out.println("crypto_frame_fuzz_probe8: all 4 boundary groups passed");
  }

  private static void verifyProbe8WriterUtf8Limit() {
    PacketWriter overAscii = new PacketWriter();
    String ascii65536 = "a".repeat(65536);
    expectIllegalArg(
        "65536B ASCII UTF-8 write rejected",
        () -> L051_ProtocolEdgeGuard_PR1083.safeLenPrefixedUtf8(overAscii, ascii65536));
    assertEquals(0, overAscii.size(), "writer size unchanged after 65536B rejection");

    PacketWriter overMultibyte = new PacketWriter();
    String zh21846 = "中".repeat(21846); // 21846 chars < 65535, but 65538 UTF-8 bytes > 65535
    assertEquals(65538, zh21846.getBytes(StandardCharsets.UTF_8).length, "multibyte UTF-8 length");
    expectIllegalArg(
        "65538B multi-byte UTF-8 write rejected",
        () -> L051_ProtocolEdgeGuard_PR1083.safeLenPrefixedUtf8(overMultibyte, zh21846));
    assertEquals(0, overMultibyte.size(), "writer size unchanged after multi-byte rejection");

    expectIllegalArg(
        "null writer rejected",
        () -> L051_ProtocolEdgeGuard_PR1083.safeLenPrefixedUtf8(null, "ok"));

    PacketWriter maxAsciiWriter = new PacketWriter();
    String ascii65535 = "b".repeat(65535);
    L051_ProtocolEdgeGuard_PR1083.safeLenPrefixedUtf8(maxAsciiWriter, ascii65535);
    assertEquals(65537, maxAsciiWriter.size(), "65535B ASCII writes 2+65535 bytes");
    PacketReader asciiReader = new PacketReader(maxAsciiWriter.toByteArray());
    assertStringEquals(
        ascii65535,
        L051_ProtocolEdgeGuard_PR1083.safeReadLenPrefixedUtf8(asciiReader),
        "65535B ASCII roundtrip");

    PacketWriter maxZhWriter = new PacketWriter();
    String zh21845 = "中".repeat(21845); // 21845 * 3 = 65535 UTF-8 bytes
    L051_ProtocolEdgeGuard_PR1083.safeLenPrefixedUtf8(maxZhWriter, zh21845);
    assertEquals(65537, maxZhWriter.size(), "65535B multi-byte writes 2+65535 bytes");

    PacketWriter nullTextWriter = new PacketWriter();
    L051_ProtocolEdgeGuard_PR1083.safeLenPrefixedUtf8(nullTextWriter, null);
    assertEquals(2, nullTextWriter.size(), "null text writes 2-byte zero length");
    assertStringEquals(
        "",
        L051_ProtocolEdgeGuard_PR1083.safeReadLenPrefixedUtf8(new PacketReader(nullTextWriter.toByteArray())),
        "null text decodes to empty string");
  }

  private static void verifyProbe8ReaderCursorPreservation() {
    byte[] truncated = new byte[] {0x10, 0x00, 'a', 'b'};
    PacketReader reader = new PacketReader(truncated);
    expectIllegalArg(
        "truncated lenPrefixedUtf8 rejected",
        () -> L051_ProtocolEdgeGuard_PR1083.safeReadLenPrefixedUtf8(reader));
    assertEquals(0, reader.position(), "reader.position() must stay 0 after truncated read");
    assertEquals(4, reader.remaining(), "reader.remaining() must stay 4 after truncated read");

    PacketReader maxU16Reader = new PacketReader(new byte[] {(byte) 0xFF, (byte) 0xFF, 'x'});
    expectIllegalArg(
        "u16=65535 on 3B buffer rejected",
        () -> L051_ProtocolEdgeGuard_PR1083.safeReadLenPrefixedUtf8(maxU16Reader));
    assertEquals(0, maxU16Reader.position(), "position unchanged after max u16 rejection");

    PacketReader oneByteReader = new PacketReader(new byte[] {0x01});
    expectIllegalArg(
        "1B buffer rejected",
        () -> L051_ProtocolEdgeGuard_PR1083.safeReadLenPrefixedUtf8(oneByteReader));
    assertEquals(0, oneByteReader.position(), "position unchanged on 1B buffer");

    PacketReader midCursor = new PacketReader(new byte[] {0x11, 0x22, 0x33, 0x05, 0x00, 'x', 'y'});
    assertEquals(0x11, midCursor.u8(), "advance to 1");
    assertEquals(0x3322, midCursor.u16(), "advance to 3");
    expectIllegalArg(
        "mid-cursor truncated lenPrefixedUtf8 rejected",
        () -> L051_ProtocolEdgeGuard_PR1083.safeReadLenPrefixedUtf8(midCursor));
    assertEquals(3, midCursor.position(), "mid-cursor position unchanged after rejection");

    expectIllegalArg(
        "null reader rejected",
        () -> L051_ProtocolEdgeGuard_PR1083.safeReadLenPrefixedUtf8(null));

    PacketWriter validWriter = new PacketWriter();
    L051_ProtocolEdgeGuard_PR1083.safeLenPrefixedUtf8(validWriter, "疾风之刃-L051");
    PacketReader validReader = new PacketReader(validWriter.toByteArray());
    assertStringEquals(
        "疾风之刃-L051",
        L051_ProtocolEdgeGuard_PR1083.safeReadLenPrefixedUtf8(validReader),
        "valid UTF-8 read");
    assertEquals(0, validReader.remaining(), "valid read consumes exact bytes");
  }

  private static void verifyProbe8EnvelopeNullAndBypassRejection() {
    String prevLegacy = System.getProperty(PROP_LEGACY_UPLINKS);
    try {
      System.clearProperty(PROP_LEGACY_UPLINKS);

      expectIllegalArg(
          "null Packet rejected with IllegalArgumentException",
          () -> L051_ProtocolEdgeGuard_PR1083.safeEnvelopePayload(null, 0, 64));

      Packet nullBodyPacket = new Packet(NON_SENSITIVE_OP, null);
      expectIllegalArg(
          "Packet(op, null) rejected with IllegalArgumentException",
          () -> L051_ProtocolEdgeGuard_PR1083.safeEnvelopePayload(nullBodyPacket, 0, 64));

      byte[] forgedBypass = new byte[] {1, 2, 3, 4, 0, (byte) 0xAA, 0x55};
      Packet bypassPacket = new Packet(NON_SENSITIVE_OP, forgedBypass);
      expectIllegalArg(
          "non-test 0xAA55 bypass rejected",
          () -> L051_ProtocolEdgeGuard_PR1083.safeEnvelopePayload(bypassPacket, 4, 64));

      byte[] expectedPayload = new byte[] {0x10, 0x20, 0x30, 0x40};
      byte[] validBody = withValidNativeTrailer(NON_SENSITIVE_OP, expectedPayload);
      byte[] actualPayload =
          L051_ProtocolEdgeGuard_PR1083.safeEnvelopePayload(new Packet(NON_SENSITIVE_OP, validBody), 4, 64);
      if (!Arrays.equals(expectedPayload, actualPayload)) {
        throw new AssertionError("valid CRC envelope payload mismatch");
      }

      expectIllegalArg(
          "invalid bounds min > max rejected",
          () -> L051_ProtocolEdgeGuard_PR1083.safeEnvelopePayload(
              new Packet(NON_SENSITIVE_OP, validBody), 10, 4));
    } finally {
      restoreProperty(PROP_LEGACY_UPLINKS, prevLegacy);
    }
  }

  private static void verifyProbe8FramePreviewNullAndRedaction() {
    String prevDiag = System.getProperty(PROP_DIAGNOSTICS_FRAMES);
    try {
      System.setProperty(PROP_DIAGNOSTICS_FRAMES, "true");
      assertStringEquals(
          "[null]",
          L051_ProtocolEdgeGuard_PR1083.safePreview(NON_SENSITIVE_OP, null),
          "diagnostics enabled + null data returns [null]");

      assertStringEquals(
          "[redacted]",
          L051_ProtocolEdgeGuard_PR1083.safePreview(SENSITIVE_OP_HANDOFF, null),
          "sensitive opcode + null data still returns [redacted]");

      assertStringEquals(
          "[redacted]",
          L051_ProtocolEdgeGuard_PR1083.safePreview(SENSITIVE_OP_HANDOFF, new byte[] {0x01, 0x02}),
          "sensitive opcode + non-null data returns [redacted]");

      assertStringEquals(
          "0102ff",
          L051_ProtocolEdgeGuard_PR1083.safePreview(NON_SENSITIVE_OP, new byte[] {0x01, 0x02, (byte) 0xFF}),
          "diagnostics enabled + non-null data returns hex");

      byte[] longPayload = new byte[128];
      Arrays.fill(longPayload, (byte) 0xAB);
      assertEquals(
          192,
          L051_ProtocolEdgeGuard_PR1083.safePreview(NON_SENSITIVE_OP, longPayload).length(),
          "preview truncates hex output to 96 bytes (192 hex chars)");

      System.setProperty(PROP_DIAGNOSTICS_FRAMES, "false");
      assertStringEquals(
          "[disabled]",
          L051_ProtocolEdgeGuard_PR1083.safePreview(NON_SENSITIVE_OP, null),
          "diagnostics disabled + null data returns [disabled]");
      assertStringEquals(
          "[redacted]",
          L051_ProtocolEdgeGuard_PR1083.safePreview(SENSITIVE_OP_HANDOFF, null),
          "diagnostics disabled + sensitive opcode returns [redacted]");
    } finally {
      restoreProperty(PROP_DIAGNOSTICS_FRAMES, prevDiag);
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
