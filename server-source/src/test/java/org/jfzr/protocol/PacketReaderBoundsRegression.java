/* 【模块职责】验证 PacketReader 构造偏移、标量读取与 bytes()/lenPrefixedUtf8()/rest() 的前置边界校验。
 * 【上游入口与下游输出】独立运行无资产回归测试，输出通过计数；不依赖数据库或网络。
 * 【线程模型与不变量】纯内存单线程测试；非法偏移或截断负载必须在读取或分配前抛出 IllegalArgumentException 且不推进游标。
 * 【安全修改指南（供人类与轻量 AI 阅读）】改动 PacketReader 时同步运行本测试、Phase8PlayabilityRegression 与 WorldBossWireRegression。
 */

package org.jfzr.protocol;

import java.nio.charset.StandardCharsets;
import java.util.Arrays;

public final class PacketReaderBoundsRegression {
  private PacketReaderBoundsRegression() {}

  public static void main(String[] args) {
    verifyConstructorBounds();
    verifyScalarBounds();
    verifyBytesBounds();
    verifyLenPrefixedUtf8Bounds();
    verifyLenPrefixedUtf8StrictDecoding();
    verifyWriterBoundsAndOverflow();
    verifyTruncatedCodecRegressions();
    verifyValidReadsAndBoundaries();
    System.out.println("packet_reader_bounds: all checks passed");
  }

  private static void verifyConstructorBounds() {
    expectIllegalArg("startOffset > length", () -> new PacketReader(new byte[4], 10));
    expectIllegalArg("startOffset == length + 1", () -> new PacketReader(new byte[4], 5));
    expectIllegalArg("startOffset < 0", () -> new PacketReader(new byte[4], -1));
    expectIllegalArg("null payload with startOffset > 0", () -> new PacketReader(null, 1));
    expectIllegalArg("null payload with startOffset < 0", () -> new PacketReader(null, -1));
  }

  private static void verifyScalarBounds() {
    PacketReader empty = new PacketReader(new byte[0]);
    expectIllegalArg("u8 on 0B buffer", empty::u8);
    assertEquals(0, empty.position(), "position unchanged after rejected u8()");
    assertEquals(0, empty.remaining(), "remaining unchanged after rejected u8()");

    PacketReader nullReader = new PacketReader(null);
    expectIllegalArg("u8 on null payload", nullReader::u8);
    assertEquals(0, nullReader.position(), "position unchanged on null payload u8()");

    PacketReader oneByte = new PacketReader(new byte[] {0x42});
    expectIllegalArg("u16 on 1B buffer", oneByte::u16);
    assertEquals(0, oneByte.position(), "position unchanged after rejected u16()");
    assertEquals(1, oneByte.remaining(), "remaining unchanged after rejected u16()");

    PacketReader threeBytes = new PacketReader(new byte[] {1, 2, 3});
    expectIllegalArg("u32 on 3B buffer", threeBytes::u32);
    assertEquals(0, threeBytes.position(), "position unchanged after rejected u32()");
    assertEquals(3, threeBytes.remaining(), "remaining unchanged after rejected u32()");

    PacketReader sevenBytes = new PacketReader(new byte[] {1, 2, 3, 4, 5, 6, 7});
    expectIllegalArg("u64 on 7B buffer", sevenBytes::u64);
    assertEquals(0, sevenBytes.position(), "position unchanged after rejected u64()");
    assertEquals(7, sevenBytes.remaining(), "remaining unchanged after rejected u64()");

    PacketReader midCursor = new PacketReader(new byte[] {1, 2, 3, 4, 5});
    assertEquals(1, midCursor.u8(), "advance cursor to 1");
    expectIllegalArg("u64 at mid cursor", midCursor::u64);
    assertEquals(1, midCursor.position(), "mid-cursor position unchanged after rejected u64()");
    assertEquals(4, midCursor.remaining(), "mid-cursor remaining unchanged after rejected u64()");
  }

  private static void verifyTruncatedCodecRegressions() {
    PacketWriter mailPayload = new PacketWriter();
    mailPayload.u32(0).u32(0).u16(19);
    for (int i = 0; i < 18; i++) {
      mailPayload.u16('a');
    }
    mailPayload.u16(0);
    byte[] rawMailPayload = mailPayload.toByteArray();
    assertEquals(48, rawMailPayload.length, "truncated 0x59D4 payload length");

    byte[] framedMailBody = withValidNativeTrailer(0x59D4, rawMailPayload);
    assertEquals(51, framedMailBody.length, "truncated 0x59D4 body length with trailer");
    Packet truncatedMailSend = new Packet(0x59D4, framedMailBody);
    assertEquals(
        48,
        NativeRequestEnvelope.payload(truncatedMailSend, 48, 8192).length,
        "truncated 0x59D4 passes NativeRequestEnvelope CRC");
    expectIllegalArg(
        "51B valid-CRC truncated 0x59D4 readMailSend",
        () -> Phase8EconomyCodec.readMailSend(truncatedMailSend));

    byte[] truncatedLogonBody = new byte[] {0x01, 0x00, 0x00, 0x00, 0x01, 0x00, 0x00, 0x00};
    assertEquals(8, truncatedLogonBody.length, "truncated 0x712B body length");
    Packet truncatedLogon = new Packet(0x712B, truncatedLogonBody);
    expectIllegalArg(
        "8B truncated 0x712B ClientLogon.read", () -> ClientLogon.read(truncatedLogon));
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

  private static void verifyBytesBounds() {
    PacketReader reader = new PacketReader(new byte[] {1, 2, 3, 4});
    expectIllegalArg("bytes(-1)", () -> reader.bytes(-1));
    expectIllegalArg("bytes(Integer.MIN_VALUE)", () -> reader.bytes(Integer.MIN_VALUE));
    expectIllegalArg("bytes(remaining + 1)", () -> reader.bytes(reader.remaining() + 1));
    expectIllegalArg("bytes(Integer.MAX_VALUE)", () -> reader.bytes(Integer.MAX_VALUE));
    assertEquals(0, reader.position(), "position unchanged after rejected bytes()");
    assertEquals(4, reader.remaining(), "remaining unchanged after rejected bytes()");

    PacketReader empty = new PacketReader(new byte[0]);
    expectIllegalArg("empty bytes(-1)", () -> empty.bytes(-1));
    expectIllegalArg("empty bytes(1)", () -> empty.bytes(1));
  }

  private static void verifyLenPrefixedUtf8Bounds() {
    PacketReader truncated = new PacketReader(new byte[] {0x10, 0x00, 'a', 'b'});
    expectIllegalArg("lenPrefixedUtf8 declared length exceeds remaining", truncated::lenPrefixedUtf8);
    assertEquals(0, truncated.position(), "position unchanged after truncated lenPrefixedUtf8");
    assertEquals(4, truncated.remaining(), "remaining unchanged after truncated lenPrefixedUtf8");

    PacketReader hugeDeclared = new PacketReader(new byte[] {(byte) 0xFF, (byte) 0xFF, 'x'});
    expectIllegalArg("lenPrefixedUtf8 max u16 on short buffer", hugeDeclared::lenPrefixedUtf8);
    assertEquals(0, hugeDeclared.position(), "position unchanged after max u16 lenPrefixedUtf8");
    assertEquals(3, hugeDeclared.remaining(), "remaining unchanged after max u16 lenPrefixedUtf8");

    PacketReader midCursor = new PacketReader(new byte[] {0x7F, 0x05, 0x00, 'a', 'b'});
    assertEquals(0x7F, midCursor.u8(), "advance midCursor to 1");
    expectIllegalArg("lenPrefixedUtf8 truncated at mid cursor", midCursor::lenPrefixedUtf8);
    assertEquals(1, midCursor.position(), "mid-cursor position unchanged after truncated utf8");
    assertEquals(4, midCursor.remaining(), "mid-cursor remaining unchanged after truncated utf8");

    PacketReader embeddedNul = new PacketReader(new byte[] {0x03, 0x00, 'a', 0x00, 'b'});
    expectIllegalArg("lenPrefixedUtf8 embedded NUL rejected", embeddedNul::lenPrefixedUtf8);
    assertEquals(0, embeddedNul.position(), "position unchanged after embedded NUL utf8");
    assertEquals(5, embeddedNul.remaining(), "remaining unchanged after embedded NUL utf8");

    PacketReader empty = new PacketReader(new byte[0]);
    expectIllegalArg("lenPrefixedUtf8 on empty buffer", empty::lenPrefixedUtf8);
    assertEquals(0, empty.position(), "position unchanged on empty lenPrefixedUtf8");

    PacketReader oneByte = new PacketReader(new byte[] {0x01});
    expectIllegalArg("lenPrefixedUtf8 on 1-byte buffer", oneByte::lenPrefixedUtf8);
    assertEquals(0, oneByte.position(), "position unchanged on 1-byte lenPrefixedUtf8");
    assertEquals(1, oneByte.remaining(), "remaining unchanged on 1-byte lenPrefixedUtf8");
  }

  private static void verifyLenPrefixedUtf8StrictDecoding() {
    verifyLenPrefixedUtf8MalformedRejected();
    verifyLenPrefixedUtf8ValidUnicodeRoundTrip();
  }

  private static void verifyLenPrefixedUtf8MalformedRejected() {
    PacketReader overlongNul =
        new PacketReader(new byte[] {0x02, 0x00, (byte) 0xC0, (byte) 0x80});
    expectIllegalArg("lenPrefixedUtf8 overlong NUL rejected", overlongNul::lenPrefixedUtf8);
    assertEquals(0, overlongNul.position(), "position unchanged after overlong NUL");
    assertEquals(4, overlongNul.remaining(), "remaining unchanged after overlong NUL");

    PacketReader surrogate =
        new PacketReader(new byte[] {0x03, 0x00, (byte) 0xED, (byte) 0xA0, (byte) 0x80});
    expectIllegalArg("lenPrefixedUtf8 UTF-8 surrogate rejected", surrogate::lenPrefixedUtf8);
    assertEquals(0, surrogate.position(), "position unchanged after UTF-8 surrogate");
    assertEquals(5, surrogate.remaining(), "remaining unchanged after UTF-8 surrogate");

    PacketReader truncatedMultiByte =
        new PacketReader(new byte[] {0x02, 0x00, (byte) 0xE4, (byte) 0xB8});
    expectIllegalArg(
        "lenPrefixedUtf8 truncated multi-byte rejected", truncatedMultiByte::lenPrefixedUtf8);
    assertEquals(0, truncatedMultiByte.position(), "position unchanged after truncated multi-byte");
    assertEquals(
        4, truncatedMultiByte.remaining(), "remaining unchanged after truncated multi-byte");

    PacketReader loneInvalidByte = new PacketReader(new byte[] {0x01, 0x00, (byte) 0xFF});
    expectIllegalArg("lenPrefixedUtf8 lone 0xFF rejected", loneInvalidByte::lenPrefixedUtf8);
    assertEquals(0, loneInvalidByte.position(), "position unchanged after lone 0xFF");
    assertEquals(3, loneInvalidByte.remaining(), "remaining unchanged after lone 0xFF");

    PacketReader midCursorMalformed =
        new PacketReader(new byte[] {0x5A, 0x02, 0x00, (byte) 0xC0, (byte) 0x80});
    assertEquals(0x5A, midCursorMalformed.u8(), "advance midCursorMalformed to 1");
    expectIllegalArg(
        "lenPrefixedUtf8 malformed at mid cursor", midCursorMalformed::lenPrefixedUtf8);
    assertEquals(1, midCursorMalformed.position(), "mid-cursor position unchanged after malformed");
    assertEquals(
        4, midCursorMalformed.remaining(), "mid-cursor remaining unchanged after malformed");
  }

  private static void verifyLenPrefixedUtf8ValidUnicodeRoundTrip() {
    String chinese = "中文测试";
    String emoji = "\uD83D\uDE00\uD83D\uDD25";
    String maxMultiByte = "中".repeat(21845);
    assertEquals(65535, maxMultiByte.getBytes(StandardCharsets.UTF_8).length, "65535B UTF-8 size");
    byte[] validEncoded =
        new PacketWriter()
            .lenPrefixedUtf8(chinese)
            .lenPrefixedUtf8(emoji)
            .lenPrefixedUtf8(maxMultiByte)
            .toByteArray();
    PacketReader validReader = new PacketReader(validEncoded);
    if (!chinese.equals(validReader.lenPrefixedUtf8())) {
      throw new AssertionError("Chinese lenPrefixedUtf8 round-trip mismatch");
    }
    if (!emoji.equals(validReader.lenPrefixedUtf8())) {
      throw new AssertionError("Emoji surrogate pair lenPrefixedUtf8 round-trip mismatch");
    }
    if (!maxMultiByte.equals(validReader.lenPrefixedUtf8()) || validReader.remaining() != 0) {
      throw new AssertionError("65535B multi-byte lenPrefixedUtf8 round-trip mismatch");
    }
  }

  private static void verifyWriterBoundsAndOverflow() {
    PacketWriter guarded = new PacketWriter().u8(0x5A);
    expectIllegalArg(
        "lenPrefixedUtf8 65536 bytes overflow", () -> guarded.lenPrefixedUtf8("a".repeat(65536)));
    assertEquals(1, guarded.size(), "writer size unchanged after 65536B lenPrefixedUtf8");

    expectIllegalArg("lenPrefixedUtf8 embedded NUL", () -> guarded.lenPrefixedUtf8("a\0b"));
    assertEquals(1, guarded.size(), "writer size unchanged after embedded NUL lenPrefixedUtf8");

    expectIllegalArg("fixedBytes(-1)", () -> guarded.fixedBytes(new byte[4], -1));
    assertEquals(1, guarded.size(), "writer size unchanged after fixedBytes(-1)");

    expectIllegalArg(
        "fixedBytes(Integer.MIN_VALUE)",
        () -> guarded.fixedBytes(new byte[4], Integer.MIN_VALUE));
    assertEquals(1, guarded.size(), "writer size unchanged after fixedBytes(MIN_VALUE)");

    expectIllegalArg("fixedUtf16(-10)", () -> guarded.fixedUtf16("abc", -10));
    assertEquals(1, guarded.size(), "writer size unchanged after fixedUtf16(-10)");

    expectIllegalArg("fixedUtf16(0x40000001)", () -> guarded.fixedUtf16("abc", 0x40000001));
    assertEquals(1, guarded.size(), "writer size unchanged after fixedUtf16(0x40000001)");

    expectIllegalArg(
        "fixedUtf16(Integer.MAX_VALUE)", () -> guarded.fixedUtf16("abc", Integer.MAX_VALUE));
    assertEquals(1, guarded.size(), "writer size unchanged after fixedUtf16(MAX_VALUE)");

    guarded.fixedBytes(new byte[4], 0).fixedUtf16("abc", 0);
    assertEquals(1, guarded.size(), "zero-length fixedBytes/fixedUtf16 write 0 bytes");

    String maxUtf8 = "a".repeat(65535);
    byte[] maxEncoded = new PacketWriter().lenPrefixedUtf8(maxUtf8).toByteArray();
    assertEquals(65537, maxEncoded.length, "65535B lenPrefixedUtf8 total length");
    assertEquals(0xFF, maxEncoded[0] & 0xFF, "65535B lenPrefixedUtf8 prefix low byte");
    assertEquals(0xFF, maxEncoded[1] & 0xFF, "65535B lenPrefixedUtf8 prefix high byte");
    PacketReader maxReader = new PacketReader(maxEncoded);
    if (!maxUtf8.equals(maxReader.lenPrefixedUtf8()) || maxReader.remaining() != 0) {
      throw new AssertionError("65535B lenPrefixedUtf8 round-trip mismatch");
    }

    byte[] nullEncoded = new PacketWriter().lenPrefixedUtf8(null).toByteArray();
    if (!Arrays.equals(new byte[] {0x00, 0x00}, nullEncoded)) {
      throw new AssertionError("null lenPrefixedUtf8 should write two zero bytes");
    }

    byte[] fixedWide = new PacketWriter().fixedUtf16("AB", 4).toByteArray();
    if (!Arrays.equals(new byte[] {'A', 0, 'B', 0, 0, 0, 0, 0}, fixedWide)) {
      throw new AssertionError("fixedUtf16(\"AB\", 4) zero-padding mismatch");
    }
  }

  private static void verifyValidReadsAndBoundaries() {
    PacketReader atEnd = new PacketReader(new byte[4], 4);
    assertEquals(4, atEnd.position(), "startOffset == length position");
    assertEquals(0, atEnd.remaining(), "startOffset == length remaining");
    assertEquals(0, atEnd.bytes(0).length, "bytes(0) when remaining == 0");
    assertEquals(0, atEnd.rest().length, "rest() when remaining == 0");

    PacketReader nullReader = new PacketReader(null);
    assertEquals(0, nullReader.remaining(), "null payload remaining");
    assertEquals(0, nullReader.bytes(0).length, "null payload bytes(0)");
    assertEquals(0, nullReader.rest().length, "null payload rest()");

    byte[] utf8 = "hello".getBytes(StandardCharsets.UTF_8);
    PacketWriter writer = new PacketWriter();
    writer.u8(0xAB).u16(0x1234).u32(0x11223344L).u64(0x0102030405060708L);
    writer.lenPrefixedUtf8("hello").lenPrefixedUtf8("").bytes(new byte[] {9, 8, 7});
    PacketReader reader = new PacketReader(writer.toByteArray());

    assertEquals(0xAB, reader.u8(), "u8");
    assertEquals(0x1234, reader.u16(), "u16");
    if (reader.u32() != 0x11223344L) {
      throw new AssertionError("u32 mismatch");
    }
    if (reader.u64() != 0x0102030405060708L) {
      throw new AssertionError("u64 mismatch");
    }
    if (!"hello".equals(reader.lenPrefixedUtf8())) {
      throw new AssertionError("lenPrefixedUtf8 mismatch");
    }
    if (!"".equals(reader.lenPrefixedUtf8())) {
      throw new AssertionError("empty lenPrefixedUtf8 mismatch");
    }
    if (!Arrays.equals(new byte[] {9, 8}, reader.bytes(2))) {
      throw new AssertionError("bytes(2) mismatch");
    }
    if (!Arrays.equals(new byte[] {7}, reader.rest())) {
      throw new AssertionError("rest() mismatch");
    }
    assertEquals(0, reader.remaining(), "final remaining");
    assertEquals(0, reader.bytes(0).length, "final bytes(0)");
    assertEquals(utf8.length, 5, "utf8 sanity");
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
}
