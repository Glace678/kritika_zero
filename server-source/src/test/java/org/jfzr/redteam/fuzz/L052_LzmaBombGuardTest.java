// 【模块职责】红队自动化验证套件，校验 L052_LzmaBombGuard 对高膨胀炸弹、伪造超大字典、属性矩阵与损坏流的毫秒级低内存拦截。
// 【上游入口与下游输出】独立 main 入口直接调用 L052_LzmaBombGuard 与 RawLzmaCodec，不依赖外部数据库或网络服务。
// 【线程模型与不变量】单线程预热后使用 ThreadMXBean.getThreadAllocatedBytes 与 System.nanoTime 校验所有恶意样本 <50ms 且 <=4 MiB 堆增量。
// 【安全修改指南（供人类与轻量 AI 阅读）】构建后运行本类并检查全项 PASS；不要放宽时间或内存红线断言。

package org.jfzr.redteam.fuzz;

import com.sun.management.ThreadMXBean;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.lang.management.ManagementFactory;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.Random;
import org.jfzr.protocol.RawLzmaCodec;
import org.jfzr.redteam.guards.L052_LzmaBombGuard;
import org.tukaani.xz.LZMA2Options;
import org.tukaani.xz.LZMAOutputStream;

public final class L052_LzmaBombGuardTest {
  private static final RawLzmaCodec.Properties PROD_PROPS =
      new RawLzmaCodec.Properties(3, 0, 2, 16384);
  private static final long MAX_MALICIOUS_NANOS = 50_000_000L;
  private static final long MAX_MALICIOUS_ALLOC_BYTES = 4L * 1024L * 1024L;
  private static final ThreadMXBean THREAD_BEAN = resolveThreadBean();

  private L052_LzmaBombGuardTest() {}

  public static void main(String[] args) throws Exception {
    warmup();
    testHighExpansionDeterministicBombs();
    testForgedOversizedDictionaries();
    testFourMiBDictionaryAnd64KBoundaryVectors();
    testFullPropertyByteMatrix0To255();
    testTruncatedAndCorruptedRangeCoderStreams();
    testLegitimateRoundTripsAndEdgeCases();
    System.out.println("PASS: L052_LzmaBombGuard red-team verification suite passed");
  }

  private static ThreadMXBean resolveThreadBean() {
    var bean = ManagementFactory.getThreadMXBean();
    if (!(bean instanceof ThreadMXBean sunBean) || !sunBean.isThreadAllocatedMemorySupported()) {
      throw new AssertionError("com.sun.management.ThreadMXBean allocation tracking is required");
    }
    if (!sunBean.isThreadAllocatedMemoryEnabled()) {
      sunBean.setThreadAllocatedMemoryEnabled(true);
    }
    return sunBean;
  }

  private static void warmup() {
    byte[] sample = "{\"Ver\":1,\"Warmup\":true}".getBytes(StandardCharsets.UTF_16LE);
    var eos = RawLzmaCodec.compress(sample, PROD_PROPS, true);
    var sized = RawLzmaCodec.compress(sample, PROD_PROPS, false);
    for (int i = 0; i < 20; i++) {
      byte[] a = L052_LzmaBombGuard.decompressBounded(eos.bytes(), PROD_PROPS, 65536);
      byte[] b = L052_LzmaBombGuard.decompressSizedBounded(sized.bytes(), PROD_PROPS, sample.length);
      require(Arrays.equals(sample, a) && Arrays.equals(sample, b), "Warmup round-trip failed");
    }
  }

  private static void testHighExpansionDeterministicBombs() throws IOException {
    byte[] bomb64MiBEos = buildZeroBomb(64L * 1024L * 1024L, true);
    byte[] bomb64MiBSized = buildZeroBomb(64L * 1024L * 1024L, false);
    byte[] bomb256MiBEos = buildZeroBomb(256L * 1024L * 1024L, true);
    byte[] bomb1GiBEos = buildZeroBomb(1024L * 1024L * 1024L, true);

    require(bomb64MiBEos.length < 32_768, "64 MiB bomb should stay compact, got " + bomb64MiBEos.length);
    require(bomb1GiBEos.length < 512_000, "1 GiB bomb should stay compact, got " + bomb1GiBEos.length);

    assertRejectedWithinBudget(
        "64MiB-EOS-bomb (decompressBounded)",
        () ->
            L052_LzmaBombGuard.decompressBounded(
                bomb64MiBEos, PROD_PROPS, L052_LzmaBombGuard.DEFAULT_MAX_OUTPUT_BYTES));
    assertRejectedWithinBudget(
        "64MiB-sized-bomb (decompressSizedBounded 4MiB)",
        () ->
            L052_LzmaBombGuard.decompressSizedBounded(
                bomb64MiBSized, PROD_PROPS, 4 * 1024 * 1024));
    assertRejectedWithinBudget(
        "V1C-256MiB-EOS-bomb (decompressBounded)",
        () ->
            L052_LzmaBombGuard.decompressBounded(
                bomb256MiBEos, PROD_PROPS, L052_LzmaBombGuard.DEFAULT_MAX_OUTPUT_BYTES));
    assertRejectedWithinBudget(
        "V1C-256MiB-EOS-bomb-1MiB-dict (decompressBounded)",
        () ->
            L052_LzmaBombGuard.decompressBounded(
                bomb256MiBEos,
                new RawLzmaCodec.Properties(3, 0, 2, L052_LzmaBombGuard.DEFAULT_MAX_DICT_BYTES),
                L052_LzmaBombGuard.DEFAULT_MAX_OUTPUT_BYTES));
    assertRejectedWithinBudget(
        "1GiB-EOS-bomb (decompressBounded)",
        () ->
            L052_LzmaBombGuard.decompressBounded(
                bomb1GiBEos, PROD_PROPS, L052_LzmaBombGuard.DEFAULT_MAX_OUTPUT_BYTES));
    assertRejectedWithinBudget(
        "1GiB-EOS-bomb-1MiB-dict (decompressBounded)",
        () ->
            L052_LzmaBombGuard.decompressBounded(
                bomb1GiBEos,
                new RawLzmaCodec.Properties(3, 0, 2, L052_LzmaBombGuard.DEFAULT_MAX_DICT_BYTES),
                L052_LzmaBombGuard.DEFAULT_MAX_OUTPUT_BYTES));
  }

  private static void testForgedOversizedDictionaries() {
    long[] forgedDicts = {
      0L,
      4095L,
      L052_LzmaBombGuard.DEFAULT_MAX_DICT_BYTES + 1L,
      64L * 1024L * 1024L,
      512L * 1024L * 1024L,
      1024L * 1024L * 1024L,
      2048L * 1024L * 1024L,
      0xFFFF_FFFFL
    };
    for (long dict : forgedDicts) {
      byte[] rawProps = encodeRawProps(0x5D, dict);
      assertRejectedWithinBudget(
          "forged-raw-props-dict=" + dict,
          () -> L052_LzmaBombGuard.validateAndClampProperties(rawProps));
    }

    assertRejectedWithinBudget(
        "forged-64MiB-dict-constructor",
        () -> new RawLzmaCodec.Properties(3, 0, 2, 64 * 1024 * 1024));

    RawLzmaCodec.Properties dict4MiB =
        new RawLzmaCodec.Properties(3, 0, 2, L052_LzmaBombGuard.DEFAULT_MAX_OUTPUT_BYTES);
    byte[] tinyPayload = new byte[16];
    assertRejectedWithinBudget(
        "forged-4MiB-dict-16B-payload (decompressBounded)",
        () -> L052_LzmaBombGuard.decompressBounded(tinyPayload, dict4MiB, 4096));
    assertRejectedWithinBudget(
        "forged-4MiB-dict-16B-payload (decompressSized)",
        () -> L052_LzmaBombGuard.decompressSizedBounded(tinyPayload, dict4MiB, 16));
  }

  private static void testFourMiBDictionaryAnd64KBoundaryVectors() throws IOException {
    int fourMiB = L052_LzmaBombGuard.DEFAULT_MAX_OUTPUT_BYTES;
    int oneMiB = L052_LzmaBombGuard.DEFAULT_MAX_DICT_BYTES;
    RawLzmaCodec.Properties dict4MiB = new RawLzmaCodec.Properties(3, 0, 2, fourMiB);
    RawLzmaCodec.Properties dict1MiB = new RawLzmaCodec.Properties(3, 0, 2, oneMiB);

    require(
        L052_LzmaBombGuard.clampDictionarySize(dict4MiB, fourMiB, 4096) == 4096,
        "4 MiB dict with 4096 B effective limit must clamp to 4096 B");
    require(
        L052_LzmaBombGuard.clampDictionarySize(dict4MiB, fourMiB, 16) == 4096,
        "4 MiB dict with 16 B budget must clamp to MIN_DICT_BYTES");

    byte[] tiny16B = new byte[16];
    assertRejectedWithinBudget(
        "NEW_4MIB_DICT_ON_16B_PAYLOAD_DECOMPRESS (default)",
        () -> L052_LzmaBombGuard.decompressBounded(tiny16B, dict4MiB, fourMiB));
    assertRejectedWithinBudget(
        "NEW_4MIB_DICT_ON_16B_PAYLOAD_DECOMPRESS (4MiB cap)",
        () ->
            L052_LzmaBombGuard.decompressBounded(
                tiny16B, dict4MiB, fourMiB, L052_LzmaBombGuard.DEFAULT_MAX_EXPANSION_RATIO, fourMiB));

    byte[] paddedBomb64K = Arrays.copyOf(buildZeroBomb(64L * 1024L * 1024L, false), 65_536);
    byte[] paddedEosBomb64K = Arrays.copyOf(buildZeroBomb(64L * 1024L * 1024L, true), 65_536);

    assertRejectedWithinBudget(
        "NEW_4MIB_DICT_64K_PAYLOAD_4MIB_CLAIM_SIZED (4MiB)",
        () -> L052_LzmaBombGuard.decompressSizedBounded(paddedBomb64K, dict4MiB, fourMiB));
    assertRejectedWithinBudget(
        "NEW_4MIB_DICT_64K_PAYLOAD_4MIB_CLAIM_SIZED (1MiB)",
        () -> L052_LzmaBombGuard.decompressSizedBounded(paddedBomb64K, dict1MiB, fourMiB));
    assertRejectedWithinBudget(
        "NEW_4MIB_DICT_64K_PAYLOAD_4MIB_CLAIM_SIZED (16K)",
        () -> L052_LzmaBombGuard.decompressSizedBounded(paddedBomb64K, PROD_PROPS, fourMiB));

    assertRejectedWithinBudget(
        "NEW_DECOMPRESS_64K_PAYLOAD_4MIB_BOUNDARY (1MiB)",
        () -> L052_LzmaBombGuard.decompressBounded(paddedEosBomb64K, dict1MiB, fourMiB));
    assertRejectedWithinBudget(
        "NEW_DECOMPRESS_64K_PAYLOAD_4MIB_BOUNDARY (16K)",
        () -> L052_LzmaBombGuard.decompressBounded(paddedEosBomb64K, PROD_PROPS, fourMiB));
  }

  private static void testFullPropertyByteMatrix0To255() {
    int accepted = 0;
    int rejected = 0;
    for (int propByte = 0; propByte <= 255; propByte++) {
      byte[] raw = encodeRawProps(propByte, 16384L);
      int lc = propByte % 9;
      int lp = (propByte / 9) % 5;
      int pb = propByte / 45;
      boolean expectedValid = propByte < 225 && (lc + lp <= 4) && (pb <= 4);
      if (expectedValid) {
        RawLzmaCodec.Properties decoded = L052_LzmaBombGuard.validateAndClampProperties(raw);
        require(
            decoded.lc() == lc
                && decoded.lp() == lp
                && decoded.pb() == pb
                && decoded.dictionarySize() == 16384,
            "Decoded properties mismatch for propByte=" + propByte);
        accepted++;
      } else {
        final int current = propByte;
        assertRejectedWithinBudget(
            "invalid-propByte=" + current,
            () -> L052_LzmaBombGuard.validateAndClampProperties(raw));
        rejected++;
      }
    }
    require(accepted == 75 && rejected == 181, "Unexpected matrix split: " + accepted + "/" + rejected);
    assertRejectedWithinBudget(
        "null-props", () -> L052_LzmaBombGuard.validateAndClampProperties(null));
    assertRejectedWithinBudget(
        "short-props-4B", () -> L052_LzmaBombGuard.validateAndClampProperties(new byte[4]));
    assertRejectedWithinBudget(
        "long-props-6B", () -> L052_LzmaBombGuard.validateAndClampProperties(new byte[6]));
  }

  private static void testTruncatedAndCorruptedRangeCoderStreams() {
    byte[] raw = ("range-coder-integrity-check-".repeat(40)).getBytes(StandardCharsets.UTF_16LE);
    byte[] validEos = RawLzmaCodec.compress(raw, PROD_PROPS, true).bytes();
    byte[] validSized = RawLzmaCodec.compress(raw, PROD_PROPS, false).bytes();

    int[] cutPoints = {1, 5, validEos.length / 2, validEos.length - 1};
    for (int cut : cutPoints) {
      byte[] truncatedEos = Arrays.copyOf(validEos, cut);
      assertRejectedWithinBudget(
          "truncated-EOS-" + cut + "B",
          () -> L052_LzmaBombGuard.decompressBounded(truncatedEos, PROD_PROPS, 65536));
    }

    byte[] badHeader = Arrays.copyOf(validEos, validEos.length);
    badHeader[0] = (byte) 0xFF;
    assertRejectedWithinBudget(
        "corrupted-range-header",
        () -> L052_LzmaBombGuard.decompressBounded(badHeader, PROD_PROPS, 65536));

    byte[] randomGarbage = new byte[256];
    new Random(52052L).nextBytes(randomGarbage);
    randomGarbage[0] = 0;
    assertRejectedWithinBudget(
        "random-corrupted-stream",
        () -> L052_LzmaBombGuard.decompressBounded(randomGarbage, PROD_PROPS, 65536));

    byte[] eosTrailing = Arrays.copyOf(validEos, validEos.length + 1);
    eosTrailing[eosTrailing.length - 1] = 0x42;
    assertRejectedWithinBudget(
        "EOS-trailing-unread-byte",
        () -> L052_LzmaBombGuard.decompressBounded(eosTrailing, PROD_PROPS, 65536));

    byte[] sizedTrailing = Arrays.copyOf(validSized, validSized.length + 1);
    sizedTrailing[sizedTrailing.length - 1] = 0x42;
    assertRejectedWithinBudget(
        "sized-trailing-unread-byte",
        () -> L052_LzmaBombGuard.decompressSizedBounded(sizedTrailing, PROD_PROPS, raw.length));

    byte[] sizedTruncated = Arrays.copyOf(validSized, validSized.length - 2);
    assertRejectedWithinBudget(
        "sized-truncated-stream",
        () -> L052_LzmaBombGuard.decompressSizedBounded(sizedTruncated, PROD_PROPS, raw.length));
  }

  private static void testLegitimateRoundTripsAndEdgeCases() {
    String json =
        "{\"Ver\":1,\"IC\":{\"Commands\":[{\"Key\":\"Attack\",\"Code\":65}]},"
            + "\"OP\":[{\"Name\":\"Volume\",\"Value\":80},{\"Name\":\"UiScale\",\"Value\":100}]}";
    byte[] utf16 = json.getBytes(StandardCharsets.UTF_16LE);

    byte[] eosCompressed = RawLzmaCodec.compress(utf16, PROD_PROPS, true).bytes();
    byte[] eosDecoded = L052_LzmaBombGuard.decompressBounded(eosCompressed, PROD_PROPS, 262_144);
    require(Arrays.equals(utf16, eosDecoded), "EOS 16KiB dict lossless round-trip mismatch");

    byte[] sizedCompressed = RawLzmaCodec.compress(utf16, PROD_PROPS, false).bytes();
    byte[] sizedDecoded =
        L052_LzmaBombGuard.decompressSizedBounded(
            sizedCompressed, PROD_PROPS, utf16.length, 262_144, 64);
    require(Arrays.equals(utf16, sizedDecoded), "Sized 16KiB dict lossless round-trip mismatch");

    byte[] largeValid = buildPseudoRandomJson(32_000).getBytes(StandardCharsets.UTF_16LE);
    byte[] largeEos = RawLzmaCodec.compress(largeValid, PROD_PROPS, true).bytes();
    require(
        Arrays.equals(largeValid, L052_LzmaBombGuard.decompressBounded(largeEos, PROD_PROPS, 262_144)),
        "Large valid EOS round-trip mismatch");
    byte[] largeSized = RawLzmaCodec.compress(largeValid, PROD_PROPS, false).bytes();
    require(
        Arrays.equals(
            largeValid,
            L052_LzmaBombGuard.decompressSizedBounded(
                largeSized, PROD_PROPS, largeValid.length, 262_144, 64)),
        "Large valid sized round-trip mismatch");

    byte[] small4096 = "a".repeat(2048).getBytes(StandardCharsets.UTF_16LE);
    require(small4096.length == L052_LzmaBombGuard.MIN_RATIO_CHECK_BYTES, "Expected 4096B fixture");
    byte[] smallEos = RawLzmaCodec.compress(small4096, PROD_PROPS, true).bytes();
    require(
        small4096.length > (long) smallEos.length * 64L,
        "4096B fixture should exceed 64x ratio to verify <=4096B exemption");
    require(
        Arrays.equals(small4096, L052_LzmaBombGuard.decompressBounded(smallEos, PROD_PROPS, 262_144)),
        "<=4096B high-ratio payload must remain exempted");

    byte[] overThreshold = "a".repeat(2049).getBytes(StandardCharsets.UTF_16LE);
    require(overThreshold.length == 4098, "Expected 4098B fixture");
    byte[] overEos = RawLzmaCodec.compress(overThreshold, PROD_PROPS, true).bytes();
    assertRejectedWithinBudget(
        "4098B-high-ratio-over-4096B-threshold",
        () -> L052_LzmaBombGuard.decompressBounded(overEos, PROD_PROPS, 262_144));

    RawLzmaCodec.Properties oneMiBProps =
        new RawLzmaCodec.Properties(3, 0, 2, L052_LzmaBombGuard.DEFAULT_MAX_DICT_BYTES);
    byte[] clampedData = buildPseudoRandomJson(8_000).getBytes(StandardCharsets.UTF_16LE);
    byte[] clampedEos = RawLzmaCodec.compress(clampedData, oneMiBProps, true).bytes();
    require(
        Arrays.equals(
            clampedData, L052_LzmaBombGuard.decompressBounded(clampedEos, oneMiBProps, 32_768)),
        "1MiB dict clamped to 32KiB budget must round-trip losslessly");

    assertRejectedWithinBudget(
        "sized-expected-minus-1",
        () ->
            L052_LzmaBombGuard.decompressSizedBounded(
                sizedCompressed, PROD_PROPS, utf16.length - 1, 262_144, 64));
    assertRejectedWithinBudget(
        "sized-expected-plus-1",
        () ->
            L052_LzmaBombGuard.decompressSizedBounded(
                sizedCompressed, PROD_PROPS, utf16.length + 1, 262_144, 64));
  }

  private static byte[] buildZeroBomb(long rawBytes, boolean endMarkerMode) throws IOException {
    LZMA2Options options = new LZMA2Options(1);
    options.setMode(LZMA2Options.MODE_FAST);
    options.setNiceLen(273);
    options.setLcLp(3, 0);
    options.setPb(2);
    options.setDictSize(16384);
    ByteArrayOutputStream out = new ByteArrayOutputStream();
    byte[] zeroChunk = new byte[1024 * 1024];
    long remaining = rawBytes;
    try (LZMAOutputStream lzmaOut = new LZMAOutputStream(out, options, endMarkerMode)) {
      while (remaining > 0) {
        int toWrite = (int) Math.min(zeroChunk.length, remaining);
        lzmaOut.write(zeroChunk, 0, toWrite);
        remaining -= toWrite;
      }
    }
    return out.toByteArray();
  }

  private static byte[] encodeRawProps(int propByte, long dictSize) {
    return new byte[] {
      (byte) (propByte & 0xFF),
      (byte) (dictSize & 0xFF),
      (byte) ((dictSize >>> 8) & 0xFF),
      (byte) ((dictSize >>> 16) & 0xFF),
      (byte) ((dictSize >>> 24) & 0xFF)
    };
  }

  private static String buildPseudoRandomJson(int chars) {
    StringBuilder sb = new StringBuilder(chars + 64);
    sb.append("{\"Ver\":1,\"Blob\":\"");
    Random random = new Random(20261230L);
    for (int i = 0; i < chars; i++) {
      sb.append((char) ('a' + random.nextInt(26)));
    }
    sb.append("\"}");
    return sb.toString();
  }

  private static void assertRejectedWithinBudget(String label, Runnable operation) {
    long tid = Thread.currentThread().threadId();
    long allocBefore = THREAD_BEAN.getThreadAllocatedBytes(tid);
    long startNanos = System.nanoTime();
    boolean rejected = false;
    try {
      operation.run();
    } catch (IllegalArgumentException expected) {
      rejected = true;
    }
    long elapsedNanos = System.nanoTime() - startNanos;
    long allocDelta = Math.max(0L, THREAD_BEAN.getThreadAllocatedBytes(tid) - allocBefore);

    require(rejected, "Expected IllegalArgumentException for: " + label);
    require(
        elapsedNanos < MAX_MALICIOUS_NANOS,
        label + " exceeded 50ms budget: " + String.format("%.3f ms", elapsedNanos / 1_000_000.0));
    require(
        allocDelta <= MAX_MALICIOUS_ALLOC_BYTES,
        label + " exceeded 4MiB heap budget: " + allocDelta + " bytes");
    System.out.printf(
        "  [OK] %-48s elapsed=%6.3f ms  alloc=%8d B%n",
        label, elapsedNanos / 1_000_000.0, allocDelta);
  }

  private static void require(boolean condition, String reason) {
    if (!condition) {
      throw new AssertionError(reason);
    }
  }
}
