// 【模块职责】红队验证 L052_P12ContainerAndStringGuard 对容器计数放大、整数越界与宽字符串 NUL 注入的拦截能力及合法往返对照。
// 【上游入口与下游输出】通过 main 执行全部攻击向量与正常业务对照，校验异常类型、耗时与堆分配预算并输出断言统计。
// 【线程模型与不变量】单线程隔离执行，不触碰数据库、网络或存量协议类；要求耗时 <50 ms、堆增量 <=4 MiB。
// 【安全修改指南（供人类与轻量 AI 阅读）】编译 server-source 后执行 java -ea org.jfzr.redteam.fuzz.L052_P12ContainerGuardTest 验证全部断言。

package org.jfzr.redteam.fuzz;

import java.lang.management.ManagementFactory;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;
import org.jfzr.redteam.guards.L052_P12ContainerAndStringGuard;

/**
 * Red-team verification suite for {@link L052_P12ContainerAndStringGuard}.
 */
public final class L052_P12ContainerGuardTest {
  private static final int MAX_ELEMENTS =
      L052_P12ContainerAndStringGuard.DEFAULT_MAX_CONTAINER_ELEMENTS;
  private static final long MAX_ELAPSED_MS = 50L;
  private static final long MAX_HEAP_DELTA_BYTES = 4L * 1024L * 1024L;
  private static int assertions;

  private L052_P12ContainerGuardTest() {}

  private static void check(boolean condition, String label) {
    assertions++;
    if (!condition) {
      throw new AssertionError("L052 guard check failed: " + label);
    }
  }

  private static void expectIae(Runnable action, String label) {
    boolean threw = false;
    try {
      action.run();
    } catch (IllegalArgumentException expected) {
      threw = true;
    }
    check(threw, label);
  }

  private static byte[] build8ByteHeader(int tag16, int type16, long count32) {
    ByteBuffer buf = ByteBuffer.allocate(8).order(ByteOrder.LITTLE_ENDIAN);
    buf.putShort((short) tag16);
    buf.putShort((short) type16);
    buf.putInt((int) count32);
    return buf.array();
  }

  private static byte[] encodeWideString(String text, boolean trailingNul) {
    byte[] utf16 = text.getBytes(StandardCharsets.UTF_16LE);
    int codeUnits = text.length() + (trailingNul ? 1 : 0);
    ByteBuffer buf =
        ByteBuffer.allocate(2 + codeUnits * 2).order(ByteOrder.LITTLE_ENDIAN);
    buf.putShort((short) codeUnits);
    buf.put(utf16);
    if (trailingNul) {
      buf.putShort((short) 0);
    }
    return buf.array();
  }

  private static void testContainerAmplificationVectors() {
    // V4B: 8-byte array header declaring 65,535 zero-byte elements with 0 remaining bytes.
    byte[] v4bPayload = build8ByteHeader(0x0001, 0x000B, 65535L);
    int v4bRemaining = v4bPayload.length - 8;
    expectIae(
        () ->
            L052_P12ContainerAndStringGuard.validateElementCountStrict(
                65535L, v4bRemaining, 0, MAX_ELEMENTS),
        "V4B 8-byte array declaring 65535 zero-byte elements must be rejected");

    // V4C: 8-byte map header declaring 65,535 entries with keyByteSize + valByteSize == 0.
    byte[] v4cPayload = build8ByteHeader(0x0002, 0x000C, 65535L);
    int v4cRemaining = v4cPayload.length - 8;
    expectIae(
        () ->
            L052_P12ContainerAndStringGuard.validateElementCountStrict(
                65535L, v4cRemaining, 0, MAX_ELEMENTS),
        "V4C 8-byte map declaring 65535 zero-byte entries must be rejected");

    // Additional negative / overflow / remaining-bytes boundary rejections.
    expectIae(
        () -> L052_P12ContainerAndStringGuard.validateElementCountStrict(1L, 16, 0, MAX_ELEMENTS),
        "count=1 with minBytesPerItem=0 must be rejected");
    expectIae(
        () -> L052_P12ContainerAndStringGuard.validateElementCountStrict(1L, 16, -4, MAX_ELEMENTS),
        "count=1 with negative minBytesPerItem must be rejected");
    expectIae(
        () -> L052_P12ContainerAndStringGuard.validateElementCountStrict(-1L, 16, 4, MAX_ELEMENTS),
        "negative count must be rejected");
    expectIae(
        () ->
            L052_P12ContainerAndStringGuard.validateElementCountStrict(
                MAX_ELEMENTS + 1L, 1_000_000, 1, MAX_ELEMENTS),
        "count > maxElements must be rejected");
    expectIae(
        () -> L052_P12ContainerAndStringGuard.validateElementCountStrict(0L, -1, 4, MAX_ELEMENTS),
        "negative remainingBytes must be rejected");
    expectIae(
        () -> L052_P12ContainerAndStringGuard.validateElementCountStrict(0L, 0, 0, -1),
        "negative maxElements must be rejected");
    expectIae(
        () -> L052_P12ContainerAndStringGuard.validateElementCountStrict(10L, 39, 4, MAX_ELEMENTS),
        "count * minBytesPerItem > remainingBytes must be rejected");
  }

  private static void testValidContainers() {
    // Edge case: empty array/map (count == 0) must pass even when minBytesPerItem == 0.
    int emptyZeroMin =
        L052_P12ContainerAndStringGuard.validateElementCountStrict(0L, 0, 0, MAX_ELEMENTS);
    check(emptyZeroMin == 0, "empty container with minBytesPerItem=0 must return 0");

    int emptyPositiveMin =
        L052_P12ContainerAndStringGuard.validateElementCountStrict(0L, 0, 8, MAX_ELEMENTS);
    check(emptyPositiveMin == 0, "empty container with minBytesPerItem=8 must return 0");

    // Legitimate non-empty containers (exact fit and surplus remaining bytes).
    int exactFit =
        L052_P12ContainerAndStringGuard.validateElementCountStrict(4L, 32, 8, MAX_ELEMENTS);
    check(exactFit == 4, "exact-fit non-empty array must return 4");

    int mapExactFit =
        L052_P12ContainerAndStringGuard.validateElementCountStrict(3L, 36, 12, MAX_ELEMENTS);
    check(mapExactFit == 3, "exact-fit non-empty map must return 3");
  }

  private static void testReadIntAtChecked() {
    // EXT4A: truncated / null / negative / overflow offsets must throw IAE (not AIOOBE).
    expectIae(
        () -> L052_P12ContainerAndStringGuard.readIntAtChecked(null, 0),
        "null body must throw IAE");
    expectIae(
        () -> L052_P12ContainerAndStringGuard.readIntAtChecked(new byte[0], 0),
        "empty body must throw IAE");
    expectIae(
        () -> L052_P12ContainerAndStringGuard.readIntAtChecked(new byte[] {1, 2, 3}, 0),
        "3-byte truncated body must throw IAE");
    expectIae(
        () -> L052_P12ContainerAndStringGuard.readIntAtChecked(new byte[] {1, 2, 3, 4}, -1),
        "negative offset must throw IAE");
    expectIae(
        () -> L052_P12ContainerAndStringGuard.readIntAtChecked(new byte[] {1, 2, 3, 4}, 1),
        "offset leaving <4 bytes must throw IAE");
    expectIae(
        () ->
            L052_P12ContainerAndStringGuard.readIntAtChecked(
                new byte[] {1, 2, 3, 4}, Integer.MAX_VALUE),
        "Integer.MAX_VALUE offset must throw IAE without overflow");

    // Valid little-endian roundtrip at offset 0 and non-zero offset.
    ByteBuffer buf = ByteBuffer.allocate(12).order(ByteOrder.LITTLE_ENDIAN);
    buf.putInt(0x12345678);
    buf.putInt(-42);
    buf.putInt(Integer.MIN_VALUE);
    byte[] wire = buf.array();
    check(
        L052_P12ContainerAndStringGuard.readIntAtChecked(wire, 0) == 0x12345678,
        "valid int32 at offset 0");
    check(
        L052_P12ContainerAndStringGuard.readIntAtChecked(wire, 4) == -42,
        "valid negative int32 at offset 4");
    check(
        L052_P12ContainerAndStringGuard.readIntAtChecked(wire, 8) == Integer.MIN_VALUE,
        "valid MIN_VALUE int32 at offset 8");
  }

  private static void testReadWideStringStrict() {
    // Bounds / null / zero codeUnits / integer overflow rejections.
    expectIae(
        () -> L052_P12ContainerAndStringGuard.readWideStringStrict(null, 0),
        "null wide string body must throw IAE");
    expectIae(
        () -> L052_P12ContainerAndStringGuard.readWideStringStrict(new byte[] {1, 0, 0}, 0),
        "3-byte wide string body must throw IAE");
    expectIae(
        () -> L052_P12ContainerAndStringGuard.readWideStringStrict(new byte[] {0, 0, 0, 0}, 0),
        "codeUnits==0 must throw IAE");
    expectIae(
        () -> L052_P12ContainerAndStringGuard.readWideStringStrict(new byte[] {1, 0, 0, 0}, -1),
        "negative wide string offset must throw IAE");
    expectIae(
        () ->
            L052_P12ContainerAndStringGuard.readWideStringStrict(
                new byte[] {1, 0, 0, 0}, Integer.MAX_VALUE - 2),
        "overflowing offset must throw IAE");
    expectIae(
        () -> L052_P12ContainerAndStringGuard.readWideStringStrict(new byte[] {10, 0, 0, 0}, 0),
        "truncated wide string payload must throw IAE");

    // Missing trailing NUL terminator.
    byte[] missingNul = encodeWideString("AB", false);
    expectIae(
        () -> L052_P12ContainerAndStringGuard.readWideStringStrict(missingNul, 0),
        "wide string missing trailing NUL must throw IAE");

    // Single non-NUL code unit.
    byte[] singleNonNul = new byte[] {1, 0, 0x41, 0x00};
    expectIae(
        () -> L052_P12ContainerAndStringGuard.readWideStringStrict(singleNonNul, 0),
        "codeUnits=1 without trailing NUL must throw IAE");

    // EXT4B: embedded NUL inside body.
    byte[] embeddedNul = encodeWideString("A\0B", true);
    expectIae(
        () -> L052_P12ContainerAndStringGuard.readWideStringStrict(embeddedNul, 0),
        "EXT4B wide string with embedded NUL must throw IAE");

    // Edge case: codeUnits == 1 with trailing 0x00 0x00 must return "".
    byte[] emptyWide = new byte[] {1, 0, 0, 0};
    check(
        "".equals(L052_P12ContainerAndStringGuard.readWideStringStrict(emptyWide, 0)),
        "codeUnits==1 trailing NUL must decode to empty string");

    // Legitimate UTF-16LE roundtrip (ASCII + CJK + non-zero offset).
    String sample = "Kritika_英雄_123";
    byte[] encoded = encodeWideString(sample, true);
    byte[] prefixed = new byte[4 + encoded.length];
    System.arraycopy(encoded, 0, prefixed, 4, encoded.length);
    check(
        sample.equals(L052_P12ContainerAndStringGuard.readWideStringStrict(encoded, 0)),
        "valid UTF-16LE string at offset 0 must roundtrip");
    check(
        sample.equals(L052_P12ContainerAndStringGuard.readWideStringStrict(prefixed, 4)),
        "valid UTF-16LE string at non-zero offset must roundtrip");
  }

  private static long currentThreadAllocatedBytes() {
    var bean = ManagementFactory.getThreadMXBean();
    if (bean instanceof com.sun.management.ThreadMXBean sunBean
        && sunBean.isThreadAllocatedMemorySupported()) {
      return sunBean.getCurrentThreadAllocatedBytes();
    }
    Runtime rt = Runtime.getRuntime();
    return rt.totalMemory() - rt.freeMemory();
  }

  public static void main(String[] args) {
    // Warm up classes once before timing and allocation measurement.
    testContainerAmplificationVectors();
    testValidContainers();
    testReadIntAtChecked();
    testReadWideStringStrict();

    long allocBefore = currentThreadAllocatedBytes();
    long startNanos = System.nanoTime();

    testContainerAmplificationVectors();
    testValidContainers();
    testReadIntAtChecked();
    testReadWideStringStrict();

    long elapsedMs = (System.nanoTime() - startNanos) / 1_000_000L;
    long allocDelta = Math.max(0L, currentThreadAllocatedBytes() - allocBefore);

    check(
        elapsedMs < MAX_ELAPSED_MS,
        "elapsedMs=" + elapsedMs + " must be < " + MAX_ELAPSED_MS + " ms");
    check(
        allocDelta <= MAX_HEAP_DELTA_BYTES,
        "allocDelta=" + allocDelta + " bytes must be <= " + MAX_HEAP_DELTA_BYTES + " bytes");

    System.out.println(
        "PASS: L052_P12ContainerGuardTest ("
            + assertions
            + " assertions, elapsedMs="
            + elapsedMs
            + ", allocBytes="
            + allocDelta
            + ")");
  }
}
