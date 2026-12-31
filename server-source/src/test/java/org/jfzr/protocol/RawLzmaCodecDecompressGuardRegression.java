// 【模块职责】回归验证 RawLzmaCodec.decompress 的流式膨胀比防线、4 MiB 输出上限与 Properties 字典上限。
// 【上游入口与下游输出】直接调用 RawLzmaCodec.compress、decompress 与 Properties 编解码，不触碰数据库或业务模块。
// 【线程模型与不变量】单线程纯内存执行，断言合法载荷精确还原，同时拦截压缩炸弹、超大字典与非法边界输入。
// 【安全修改指南（供人类与轻量 AI 阅读）】修改 RawLzmaCodec 限额、字典或流式读取后，编译并运行本类确认全部断言通过。

package org.jfzr.protocol;

import java.util.Arrays;
import java.util.Random;

public final class RawLzmaCodecDecompressGuardRegression {
  private static final RawLzmaCodec.Properties DEFAULT_PROPERTIES =
      new RawLzmaCodec.Properties(3, 0, 2, 16384);

  private RawLzmaCodecDecompressGuardRegression() {}

  public static void main(String[] args) {
    verifyValidRoundTrips();
    verifyZeroLengthBoundary();
    verifyDecompressionBombsRejected();
    verifyDictionarySizeLimits();
    verifyInputAndStreamBoundaryRejections();
    System.out.println("PASS: RawLzmaCodec.decompress guards and dictionary limits verified");
  }

  private static void verifyValidRoundTrips() {
    byte[] small256 = new byte[256];
    for (int i = 0; i < small256.length; i++) {
      small256[i] = (byte) (i * 31 + 7);
    }
    var compressed256 = RawLzmaCodec.compress(small256, DEFAULT_PROPERTIES, true);
    byte[] decoded256 =
        RawLzmaCodec.decompress(compressed256.bytes(), DEFAULT_PROPERTIES, small256.length);
    require(Arrays.equals(small256, decoded256), "256 B payload must round-trip exactly");

    byte[] repetitive4096 = new byte[RawLzmaCodec.MIN_RATIO_CHECK_BYTES];
    Arrays.fill(repetitive4096, (byte) 'Z');
    var compressed4096 = RawLzmaCodec.compress(repetitive4096, DEFAULT_PROPERTIES, true);
    require(
        repetitive4096.length
            > (long) compressed4096.bytes().length * (long) RawLzmaCodec.DEFAULT_MAX_EXPANSION_RATIO,
        "4096 B repetitive payload must exceed 64x ratio to verify <= 4096 B exemption");
    byte[] decoded4096 =
        RawLzmaCodec.decompress(
            compressed4096.bytes(), DEFAULT_PROPERTIES, RawLzmaCodec.DEFAULT_MAX_DECOMPRESS_BYTES);
    require(
        Arrays.equals(repetitive4096, decoded4096),
        "4096 B repetitive payload must be exempted from 64x ratio rejection");

    byte[] random32K = new byte[32 * 1024];
    new Random(20261229L).nextBytes(random32K);
    var compressed32K = RawLzmaCodec.compress(random32K, DEFAULT_PROPERTIES, true);
    byte[] decoded32K =
        RawLzmaCodec.decompress(
            compressed32K.bytes(), DEFAULT_PROPERTIES, RawLzmaCodec.DEFAULT_MAX_DECOMPRESS_BYTES);
    require(Arrays.equals(random32K, decoded32K), "32 KiB random payload must round-trip exactly");
  }

  private static void verifyZeroLengthBoundary() {
    var compressedEmpty = RawLzmaCodec.compress(new byte[0], DEFAULT_PROPERTIES, true);
    byte[] decodedEmpty = RawLzmaCodec.decompress(compressedEmpty.bytes(), DEFAULT_PROPERTIES, 0);
    require(decodedEmpty.length == 0, "Zero-length stream with decompressIndex=0 must return empty");

    var compressedOneByte = RawLzmaCodec.compress(new byte[] {0x42}, DEFAULT_PROPERTIES, true);
    rejects(
        () -> RawLzmaCodec.decompress(compressedOneByte.bytes(), DEFAULT_PROPERTIES, 0),
        "non-empty stream when decompressIndex=0");
  }

  private static void verifyDecompressionBombsRejected() {
    byte[] zero64K = new byte[64 * 1024];
    var bomb64K = RawLzmaCodec.compress(zero64K, DEFAULT_PROPERTIES, true);
    require(
        zero64K.length
            > (long) bomb64K.bytes().length * (long) RawLzmaCodec.DEFAULT_MAX_EXPANSION_RATIO,
        "64 KiB all-zero fixture must exceed 64x expansion ratio");
    rejectsWithMessage(
        () ->
            RawLzmaCodec.decompress(
                bomb64K.bytes(), DEFAULT_PROPERTIES, RawLzmaCodec.DEFAULT_MAX_DECOMPRESS_BYTES),
        "expansion ratio",
        "64 KiB all-zero LZMA bomb in decompress");

    int eightMiB = 8 * 1024 * 1024;
    byte[] zero8M = new byte[eightMiB];
    var bomb8M = RawLzmaCodec.compress(zero8M, DEFAULT_PROPERTIES, true);
    require(
        bomb8M.bytes().length < 4096,
        "8 MiB all-zero fixture should compress below 4 KiB, got " + bomb8M.bytes().length);
    rejects(
        () -> RawLzmaCodec.decompress(bomb8M.bytes(), DEFAULT_PROPERTIES, eightMiB),
        "8 MiB bomb with decompressIndex exceeding 4 MiB");
    rejectsWithMessage(
        () ->
            RawLzmaCodec.decompress(
                bomb8M.bytes(), DEFAULT_PROPERTIES, RawLzmaCodec.DEFAULT_MAX_DECOMPRESS_BYTES),
        "expansion ratio",
        "8 MiB bomb streamed under 4 MiB decompressIndex");
  }

  private static void verifyDictionarySizeLimits() {
    // [POC-3] 5-byte property header encoding lc=3, lp=0, pb=2 (0x5D) and dictSize=67108864 (64 MiB)
    byte[] poc3Header = new PacketWriter().u8(0x5D).u32(67108864L).toByteArray();
    rejects(() -> RawLzmaCodec.Properties.decode(poc3Header), "[POC-3] 64 MiB dictionary header");
    rejects(
        () -> new RawLzmaCodec.Properties(3, 0, 2, 67108864),
        "Properties constructor with 64 MiB dictionary");

    int overMaxDict = RawLzmaCodec.DEFAULT_MAX_DICTIONARY_BYTES + 1;
    byte[] overMaxHeader = new PacketWriter().u8(0x5D).u32((long) overMaxDict).toByteArray();
    rejects(() -> RawLzmaCodec.Properties.decode(overMaxHeader), "4 MiB + 1 dictionary header");
    rejects(
        () -> new RawLzmaCodec.Properties(3, 0, 2, overMaxDict),
        "Properties constructor with 4 MiB + 1 dictionary");

    RawLzmaCodec.Properties dict16K = new RawLzmaCodec.Properties(3, 0, 2, 16384);
    RawLzmaCodec.Properties decoded16K = RawLzmaCodec.Properties.decode(dict16K.encode());
    require(decoded16K.equals(dict16K), "16 KiB dictionary must be accepted and round-trip");

    RawLzmaCodec.Properties dict4M =
        new RawLzmaCodec.Properties(3, 0, 2, RawLzmaCodec.DEFAULT_MAX_DICTIONARY_BYTES);
    RawLzmaCodec.Properties decoded4M = RawLzmaCodec.Properties.decode(dict4M.encode());
    require(decoded4M.equals(dict4M), "4 MiB dictionary must be accepted and round-trip");
  }

  private static void verifyInputAndStreamBoundaryRejections() {
    byte[] sample = "raw-lzma-guard-boundary-test".repeat(16).getBytes();
    var compressed = RawLzmaCodec.compress(sample, DEFAULT_PROPERTIES, true);

    rejects(
        () -> RawLzmaCodec.decompress(null, DEFAULT_PROPERTIES, sample.length), "null payload");
    rejects(
        () -> RawLzmaCodec.decompress(new byte[0], DEFAULT_PROPERTIES, sample.length),
        "empty payload");
    rejects(
        () -> RawLzmaCodec.decompress(compressed.bytes(), DEFAULT_PROPERTIES, -1),
        "negative decompressIndex");
    rejects(
        () ->
            RawLzmaCodec.decompress(
                compressed.bytes(),
                DEFAULT_PROPERTIES,
                RawLzmaCodec.DEFAULT_MAX_DECOMPRESS_BYTES + 1),
        "decompressIndex exceeding 4 MiB");

    byte[] truncated = Arrays.copyOf(compressed.bytes(), compressed.bytes().length - 2);
    rejects(
        () -> RawLzmaCodec.decompress(truncated, DEFAULT_PROPERTIES, sample.length),
        "truncated compressed stream");

    byte[] withTrailing = Arrays.copyOf(compressed.bytes(), compressed.bytes().length + 1);
    withTrailing[withTrailing.length - 1] = 0x7F;
    rejects(
        () -> RawLzmaCodec.decompress(withTrailing, DEFAULT_PROPERTIES, sample.length),
        "compressed stream with trailing unread byte");
  }

  private static void require(boolean condition, String reason) {
    if (!condition) {
      throw new AssertionError(reason);
    }
  }

  private static void rejects(Runnable operation, String description) {
    try {
      operation.run();
    } catch (IllegalArgumentException expected) {
      return;
    }
    throw new AssertionError("Expected IllegalArgumentException for: " + description);
  }

  private static void rejectsWithMessage(
      Runnable operation, String expectedSubstring, String description) {
    try {
      operation.run();
    } catch (IllegalArgumentException expected) {
      String message = expected.getMessage();
      if (message != null && message.contains(expectedSubstring)) {
        return;
      }
      throw new AssertionError(
          "Expected message containing '" + expectedSubstring + "' for " + description + ", got: " + message);
    }
    throw new AssertionError("Expected IllegalArgumentException for: " + description);
  }
}
