/* 【模块职责】验证 PacketReader 构造偏移与 bytes()/lenPrefixedUtf8()/rest() 的分配前边界校验。
 * 【上游入口与下游输出】独立运行无资产回归测试，输出通过计数；不依赖数据库或网络。
 * 【线程模型与不变量】纯内存单线程测试；非法偏移或长度必须在分配前抛出 IllegalArgumentException。
 * 【安全修改指南（供人类与轻量 AI 阅读）】改动 PacketReader 时同步运行本测试、Phase8PlayabilityRegression 与 WorldBossWireRegression。
 */

package org.jfzr.protocol;

import java.nio.charset.StandardCharsets;
import java.util.Arrays;

public final class PacketReaderBoundsRegression {
  private PacketReaderBoundsRegression() {}

  public static void main(String[] args) {
    verifyConstructorBounds();
    verifyBytesBounds();
    verifyLenPrefixedUtf8Bounds();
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
    byte[] truncatedBody = new byte[] {0x10, 0x00, 'a', 'b'};
    expectIllegalArg(
        "lenPrefixedUtf8 declared length exceeds remaining",
        () -> new PacketReader(truncatedBody).lenPrefixedUtf8());

    byte[] hugeDeclaredLength = new byte[] {(byte) 0xFF, (byte) 0xFF, 'x'};
    expectIllegalArg(
        "lenPrefixedUtf8 max u16 on short buffer",
        () -> new PacketReader(hugeDeclaredLength).lenPrefixedUtf8());

    expectIllegalArg(
        "lenPrefixedUtf8 on empty buffer", () -> new PacketReader(new byte[0]).lenPrefixedUtf8());
    expectIllegalArg(
        "lenPrefixedUtf8 on 1-byte buffer",
        () -> new PacketReader(new byte[] {0x01}).lenPrefixedUtf8());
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
