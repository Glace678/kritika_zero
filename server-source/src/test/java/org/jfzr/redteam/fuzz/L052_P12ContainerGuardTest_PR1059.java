// 【模块职责】红队验证单测：复现 P12 零字节容器计数放大、整数越界与非法宽字符串攻击并验证守卫性能与内存预算。
// 【上游入口与下游输出】由独立 JDK 21 main 入口执行，直接调用 L052_P12ContainerAndStringGuard_PR1059 并输出耗时与堆增量断言结果。
// 【线程模型与不变量】单线程确定性执行，不依赖外部数据库或网络；所有攻击路径必须在 <50 ms、<=4 MiB 预算内被拦截。
// 【安全修改指南（供人类与轻量 AI 阅读）】变更守卫边界时同步补充正向往返与异常边界用例，禁止弱化时间与内存预算阈值。

package org.jfzr.redteam.fuzz;

import java.lang.management.ManagementFactory;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;
import org.jfzr.redteam.guards.L052_P12ContainerAndStringGuard_PR1059;

public final class L052_P12ContainerGuardTest_PR1059 {
  private static final int MAX_ELEMENTS = 65535;
  private static final long MAX_ELAPSED_MS = 50L;
  private static final long MAX_HEAP_DELTA_BYTES = 4L * 1024L * 1024L;
  private static final long SINGLE_INTERCEPT_MAX_NS = 1_000_000L;
  private static final long SINGLE_INTERCEPT_MAX_ALLOC_BYTES = 16L * 1024L;

  private L052_P12ContainerGuardTest_PR1059() {}

  public static void main(String[] args) {
    warmUp();
    long heapBefore = usedHeapBytes();
    long startNs = System.nanoTime();

    verifyContainerAmplificationBlocked();
    verifyValidContainersPass();
    verifyIntReadBoundsAndRoundTrip();
    verifyValidWideStringsRoundTrip();
    verifyMalformedWideStringsBlocked();
    verifySingleInterceptBudget();

    long elapsedMs = (System.nanoTime() - startNs) / 1_000_000L;
    long heapDelta = Math.max(0L, usedHeapBytes() - heapBefore);
    assertTrue(
        elapsedMs < MAX_ELAPSED_MS,
        "总耗时超出预算: elapsedMs=" + elapsedMs + ", limit=" + MAX_ELAPSED_MS);
    assertTrue(
        heapDelta <= MAX_HEAP_DELTA_BYTES,
        "堆增量超出预算: heapDelta=" + heapDelta + ", limit=" + MAX_HEAP_DELTA_BYTES);

    System.out.println(
        "PASS L052_P12ContainerGuardTest_PR1059 (elapsedMs="
            + elapsedMs
            + ", heapDeltaBytes="
            + heapDelta
            + ")");
  }

  private static void warmUp() {
    currentThreadAllocatedBytes();
    byte[] validWide = encodeWideString("warmup");
    byte[] validInt = intBytes(0x12345678);
    byte[] truncated = new byte[3];
    byte[] embeddedNul = encodeWideString("a\0b");
    for (int i = 0; i < 256; i++) {
      L052_P12ContainerAndStringGuard_PR1059.validateElementCountStrict(1L, 8, 4, MAX_ELEMENTS);
      L052_P12ContainerAndStringGuard_PR1059.readIntAtChecked(validInt, 0);
      L052_P12ContainerAndStringGuard_PR1059.readWideStringStrict(validWide, 0);
      interceptSilently(
          () -> L052_P12ContainerAndStringGuard_PR1059.validateElementCountStrict(
              65535L, 0, 0, MAX_ELEMENTS));
      interceptSilently(() -> L052_P12ContainerAndStringGuard_PR1059.readIntAtChecked(truncated, 0));
      interceptSilently(
          () -> L052_P12ContainerAndStringGuard_PR1059.readWideStringStrict(embeddedNul, 0));
    }
  }

  private static void interceptSilently(Runnable action) {
    try {
      action.run();
    } catch (IllegalArgumentException expected) {
      assertTrue(expected.getMessage() != null, "warmup exception message");
    }
  }

  private static void verifyContainerAmplificationBlocked() {
    // 复现 V4B（8 字节数组包声明 65,535 个 0 字节元素）与 V4C（8 字节映射包声明 65,535 个 0+0 字节键值）
    byte[] eightByteBomb = buildEightByteContainerBomb(0x0001, 0x000D, 65535);
    long declaredCount = Integer.toUnsignedLong(
        L052_P12ContainerAndStringGuard_PR1059.readIntAtChecked(eightByteBomb, 4));
    int remaining = eightByteBomb.length - 8;
    assertEquals(65535L, declaredCount, "8 字节畸形包声明元素数应为 65535");
    assertEquals(0, remaining, "8 字节畸形包剩余负载应为 0");

    assertThrowsIae(
        "V4B 零字节数组放大",
        () -> L052_P12ContainerAndStringGuard_PR1059.validateElementCountStrict(
            declaredCount, remaining, 0, MAX_ELEMENTS));
    assertThrowsIae(
        "V4C 零字节映射放大（即使有富余字节）",
        () -> L052_P12ContainerAndStringGuard_PR1059.validateElementCountStrict(
            declaredCount, 1024, 0, MAX_ELEMENTS));
    assertThrowsIae(
        "超出最大元素上限",
        () -> L052_P12ContainerAndStringGuard_PR1059.validateElementCountStrict(
            65536L, 65536 * 4, 4, MAX_ELEMENTS));
    assertThrowsIae(
        "负元素计数",
        () -> L052_P12ContainerAndStringGuard_PR1059.validateElementCountStrict(-1L, 16, 4, MAX_ELEMENTS));
    assertThrowsIae(
        "负剩余字节",
        () -> L052_P12ContainerAndStringGuard_PR1059.validateElementCountStrict(0L, -1, 4, MAX_ELEMENTS));
    assertThrowsIae(
        "负单元素字节数",
        () -> L052_P12ContainerAndStringGuard_PR1059.validateElementCountStrict(0L, 0, -1, MAX_ELEMENTS));
    assertThrowsIae(
        "负最大元素上限",
        () -> L052_P12ContainerAndStringGuard_PR1059.validateElementCountStrict(0L, 0, 4, -1));
    assertThrowsIae(
        "剩余字节不足以容纳声明元素",
        () -> L052_P12ContainerAndStringGuard_PR1059.validateElementCountStrict(10L, 39, 4, MAX_ELEMENTS));
    assertThrowsIae(
        "极大 count 乘法防溢出",
        () -> L052_P12ContainerAndStringGuard_PR1059.validateElementCountStrict(
            Integer.MAX_VALUE, 100, Integer.MAX_VALUE, Integer.MAX_VALUE));
  }

  private static void verifyValidContainersPass() {
    // 合法空数组/空映射（即便 minBytesPerItem == 0）必须放行
    assertEquals(
        0,
        L052_P12ContainerAndStringGuard_PR1059.validateElementCountStrict(0L, 0, 0, MAX_ELEMENTS),
        "空容器 minBytesPerItem=0 应放行");
    assertEquals(
        0,
        L052_P12ContainerAndStringGuard_PR1059.validateElementCountStrict(0L, 12, 0, MAX_ELEMENTS),
        "空容器带剩余字节应放行");
    // 合法非空数组与映射精确边界与富余字节
    assertEquals(
        4,
        L052_P12ContainerAndStringGuard_PR1059.validateElementCountStrict(4L, 16, 4, MAX_ELEMENTS),
        "4 个 4 字节数组元素精确匹配");
    assertEquals(
        3,
        L052_P12ContainerAndStringGuard_PR1059.validateElementCountStrict(3L, 48, 12, MAX_ELEMENTS),
        "3 个 12 字节映射条目富余字节匹配");
    assertEquals(
        65535,
        L052_P12ContainerAndStringGuard_PR1059.validateElementCountStrict(65535L, 65535, 1),
        "默认 3 参重载上限精确匹配");
  }

  private static void verifyIntReadBoundsAndRoundTrip() {
    // EXT4A: 截断包、空指针、负偏移、越界与整数溢出偏移均抛 IAE（而非 AIOOBE/NPE）
    assertThrowsIae("null body", () -> L052_P12ContainerAndStringGuard_PR1059.readIntAtChecked(null, 0));
    assertThrowsIae(
        "空字节数组", () -> L052_P12ContainerAndStringGuard_PR1059.readIntAtChecked(new byte[0], 0));
    assertThrowsIae(
        "3 字节截断包", () -> L052_P12ContainerAndStringGuard_PR1059.readIntAtChecked(new byte[3], 0));
    assertThrowsIae(
        "负偏移", () -> L052_P12ContainerAndStringGuard_PR1059.readIntAtChecked(new byte[8], -1));
    assertThrowsIae(
        "尾部越界偏移", () -> L052_P12ContainerAndStringGuard_PR1059.readIntAtChecked(new byte[8], 5));
    assertThrowsIae(
        "Integer.MAX_VALUE 防 offset+4 溢出",
        () -> L052_P12ContainerAndStringGuard_PR1059.readIntAtChecked(new byte[8], Integer.MAX_VALUE));

    // 合法小端整数往返对照
    int[] samples = {0, 1, -1, 0x01020304, Integer.MAX_VALUE, Integer.MIN_VALUE};
    for (int sample : samples) {
      byte[] encoded = intBytes(sample);
      assertEquals(
          sample,
          L052_P12ContainerAndStringGuard_PR1059.readIntAtChecked(encoded, 0),
          "小端 int 往返不一致: " + sample);
    }
    byte[] padded = new byte[10];
    byte[] mid = intBytes(0x76543210);
    System.arraycopy(mid, 0, padded, 6, 4);
    assertEquals(
        0x76543210,
        L052_P12ContainerAndStringGuard_PR1059.readIntAtChecked(padded, 6),
        "尾部精确偏移读取失败");
  }

  private static void verifyValidWideStringsRoundTrip() {
    // 合法空宽字符串：codeUnits == 1 且尾 2 字节为 0x00 0x00
    byte[] emptyWide = new byte[] {0x01, 0x00, 0x00, 0x00};
    assertEquals(
        "",
        L052_P12ContainerAndStringGuard_PR1059.readWideStringStrict(emptyWide, 0),
        "codeUnits=1 空宽字符串应返回空串");
    assertEquals(
        4,
        L052_P12ContainerAndStringGuard_PR1059.nextWideStringOffsetStrict(emptyWide, 0),
        "空宽字符串下一偏移应为 4");

    // 合法 ASCII 与中文 UTF-16LE 往返（含非零偏移）
    String[] validStrings = {"KritikaZero", "疾风之刃-P12测试", "A"};
    for (String text : validStrings) {
      byte[] encoded = encodeWideString(text);
      byte[] prefixed = new byte[4 + encoded.length];
      System.arraycopy(encoded, 0, prefixed, 4, encoded.length);
      assertEquals(
          text,
          L052_P12ContainerAndStringGuard_PR1059.readWideStringStrict(prefixed, 4),
          "宽字符串往返不一致: " + text);
      assertEquals(
          prefixed.length,
          L052_P12ContainerAndStringGuard_PR1059.nextWideStringOffsetStrict(prefixed, 4),
          "宽字符串下一偏移不一致: " + text);
    }
  }

  private static void verifyMalformedWideStringsBlocked() {
    byte[] emptyWide = new byte[] {0x01, 0x00, 0x00, 0x00};
    assertThrowsIae(
        "null body", () -> L052_P12ContainerAndStringGuard_PR1059.readWideStringStrict(null, 0));
    assertThrowsIae(
        "短于 4 字节", () -> L052_P12ContainerAndStringGuard_PR1059.readWideStringStrict(new byte[3], 0));
    assertThrowsIae(
        "负偏移", () -> L052_P12ContainerAndStringGuard_PR1059.readWideStringStrict(emptyWide, -1));
    assertThrowsIae(
        "codeUnits == 0",
        () -> L052_P12ContainerAndStringGuard_PR1059.readWideStringStrict(
            new byte[] {0x00, 0x00, 0x00, 0x00}, 0));
    assertThrowsIae(
        "声明长度越界",
        () -> L052_P12ContainerAndStringGuard_PR1059.readWideStringStrict(
            new byte[] {0x05, 0x00, 0x41, 0x00, 0x00, 0x00}, 0));
    assertThrowsIae(
        "缺少尾部 UTF-16LE NUL",
        () -> L052_P12ContainerAndStringGuard_PR1059.readWideStringStrict(
            new byte[] {0x02, 0x00, 0x41, 0x00, 0x42, 0x00}, 0));
    assertThrowsIae(
        "EXT4B 含内嵌 UTF-16LE NUL",
        () -> L052_P12ContainerAndStringGuard_PR1059.readWideStringStrict(
            encodeWideString("ab\0cd"), 0));
    assertThrowsIae(
        "防 offset+2+codeUnits*2 整数溢出",
        () -> L052_P12ContainerAndStringGuard_PR1059.readWideStringStrict(
            emptyWide, Integer.MAX_VALUE - 2));
  }

  private static void verifySingleInterceptBudget() {
    byte[] truncated = new byte[3];
    byte[] embeddedNul = encodeWideString("hero\0admin");
    long allocBefore = currentThreadAllocatedBytes();
    long t0 = System.nanoTime();

    int intercepted = 0;
    try {
      L052_P12ContainerAndStringGuard_PR1059.validateElementCountStrict(65535L, 0, 0, MAX_ELEMENTS);
    } catch (IllegalArgumentException expected) {
      intercepted++;
    }
    try {
      L052_P12ContainerAndStringGuard_PR1059.readIntAtChecked(truncated, 0);
    } catch (IllegalArgumentException expected) {
      intercepted++;
    }
    try {
      L052_P12ContainerAndStringGuard_PR1059.readWideStringStrict(embeddedNul, 0);
    } catch (IllegalArgumentException expected) {
      intercepted++;
    }

    long elapsedNs = System.nanoTime() - t0;
    long allocDelta = currentThreadAllocatedBytes() - allocBefore;
    assertEquals(3, intercepted, "3 类攻击向量均应被拦截");
    assertTrue(
        elapsedNs < SINGLE_INTERCEPT_MAX_NS,
        "单次拦截耗时应 <1 ms: elapsedNs=" + elapsedNs);
    if (allocBefore >= 0L) {
      assertTrue(
          allocDelta <= SINGLE_INTERCEPT_MAX_ALLOC_BYTES,
          "单次拦截线程分配应 <=16 KiB: allocDelta=" + allocDelta);
    }
  }

  private static byte[] buildEightByteContainerBomb(int tag16, int typeTag16, int count) {
    ByteBuffer buf = ByteBuffer.allocate(8).order(ByteOrder.LITTLE_ENDIAN);
    buf.putShort((short) tag16);
    buf.putShort((short) typeTag16);
    buf.putInt(count);
    return buf.array();
  }

  private static byte[] intBytes(int value) {
    return ByteBuffer.allocate(4).order(ByteOrder.LITTLE_ENDIAN).putInt(value).array();
  }

  private static byte[] encodeWideString(String text) {
    byte[] chars = text.getBytes(StandardCharsets.UTF_16LE);
    int codeUnits = (chars.length / 2) + 1;
    ByteBuffer buf = ByteBuffer.allocate(2 + chars.length + 2).order(ByteOrder.LITTLE_ENDIAN);
    buf.putShort((short) codeUnits);
    buf.put(chars);
    buf.putShort((short) 0);
    return buf.array();
  }

  private static long usedHeapBytes() {
    Runtime runtime = Runtime.getRuntime();
    return runtime.totalMemory() - runtime.freeMemory();
  }

  private static long currentThreadAllocatedBytes() {
    var bean = ManagementFactory.getThreadMXBean();
    if (bean instanceof com.sun.management.ThreadMXBean sunBean
        && sunBean.isThreadAllocatedMemorySupported()) {
      return sunBean.getCurrentThreadAllocatedBytes();
    }
    return -1L;
  }

  private static void assertThrowsIae(String label, Runnable action) {
    try {
      action.run();
    } catch (IllegalArgumentException expected) {
      return;
    } catch (Throwable other) {
      throw new AssertionError(
          label + " 期望抛出 IllegalArgumentException，实际抛出 " + other.getClass().getName(),
          other);
    }
    throw new AssertionError(label + " 期望抛出 IllegalArgumentException，但未抛出任何异常");
  }

  private static void assertTrue(boolean condition, String message) {
    if (!condition) {
      throw new AssertionError(message);
    }
  }

  private static void assertEquals(long expected, long actual, String message) {
    if (expected != actual) {
      throw new AssertionError(message + " (expected=" + expected + ", actual=" + actual + ")");
    }
  }

  private static void assertEquals(String expected, String actual, String message) {
    if (!expected.equals(actual)) {
      throw new AssertionError(message + " (expected=" + expected + ", actual=" + actual + ")");
    }
  }
}
