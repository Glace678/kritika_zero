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
    verifyTrailingPaddingBombRejectedEarly();
    verifyDictionarySizeLimits();
    verifyDictionaryClamping();
    verifySizedLimitsAndInputBounds();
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

  private static void verifyTrailingPaddingBombRejectedEarly() {
    int fourMiB = RawLzmaCodec.DEFAULT_MAX_DECOMPRESS_BYTES;
    byte[] zero4M = new byte[fourMiB];

    // 4 MiB 全零压缩块（约 668B）附加 64 KiB 尾部垃圾，使 payload.length * 64 > 4 MiB
    var eosBomb = RawLzmaCodec.compress(zero4M, DEFAULT_PROPERTIES, true);
    byte[] eosPadded = Arrays.copyOf(eosBomb.bytes(), eosBomb.bytes().length + 65_536);
    Arrays.fill(eosPadded, eosBomb.bytes().length, eosPadded.length, (byte) 0x5A);
    require(
        (long) eosPadded.length * (long) RawLzmaCodec.DEFAULT_MAX_EXPANSION_RATIO > fourMiB,
        "尾填充后总长度 * 64 必须超过 4 MiB 以复现静态比例绕过");
    rejectsWithMessage(
        () -> RawLzmaCodec.decompress(eosPadded, DEFAULT_PROPERTIES, fourMiB),
        "expansion ratio",
        "decompress 尾填充炸弹必须在流式早期被膨胀比拦截");

    var sizedBomb = RawLzmaCodec.compress(zero4M, DEFAULT_PROPERTIES, false);
    byte[] sizedPadded = Arrays.copyOf(sizedBomb.bytes(), sizedBomb.bytes().length + 65_536);
    Arrays.fill(sizedPadded, sizedBomb.bytes().length, sizedPadded.length, (byte) 0x5A);
    require(
        (long) sizedPadded.length * (long) RawLzmaCodec.DEFAULT_MAX_EXPANSION_RATIO > fourMiB,
        "decompressSized 尾填充后总长度 * 64 必须超过 4 MiB");
    rejectsWithMessage(
        () -> RawLzmaCodec.decompressSized(sizedPadded, DEFAULT_PROPERTIES, fourMiB),
        "expansion ratio",
        "decompressSized 尾填充炸弹必须在流式早期被膨胀比拦截");
  }

  private static void verifyDictionaryClamping() {
    int fourMiB = RawLzmaCodec.DEFAULT_MAX_DICTIONARY_BYTES;
    require(
        RawLzmaCodec.clampedDictionarySize(fourMiB, 0) == 4096,
        "输出预算为 0 时字典下限应保持 4096");
    require(
        RawLzmaCodec.clampedDictionarySize(fourMiB, 256) == 4096,
        "输出预算小于 4096 时字典下限应保持 4096");
    require(
        RawLzmaCodec.clampedDictionarySize(fourMiB, 16384) == 16384,
        "输出预算 16 KiB 时 4 MiB 字典应裁剪为 16 KiB");
    require(
        RawLzmaCodec.clampedDictionarySize(16384, fourMiB) == 16384,
        "声明字典小于输出预算时应保持声明字典大小");

    RawLzmaCodec.Properties maxDictProps = new RawLzmaCodec.Properties(3, 0, 2, fourMiB);
    var emptyEos = RawLzmaCodec.compress(new byte[0], maxDictProps, true);
    require(
        RawLzmaCodec.decompress(emptyEos.bytes(), maxDictProps, 0).length == 0,
        "4 MiB 声明字典的空流 decompress 往返应正常");
    var emptySized = RawLzmaCodec.compress(new byte[0], maxDictProps, false);
    require(
        RawLzmaCodec.decompressSized(emptySized.bytes(), maxDictProps, 0).length == 0,
        "4 MiB 声明字典的空流 decompressSized 往返应正常");

    byte[] small256 = new byte[256];
    new Random(20270101L).nextBytes(small256);
    var small256Eos = RawLzmaCodec.compress(small256, maxDictProps, true);
    require(
        Arrays.equals(
            small256, RawLzmaCodec.decompress(small256Eos.bytes(), maxDictProps, small256.length)),
        "4 MiB 声明字典的 256B 载荷 decompress 往返应正常");
    var small256Sized = RawLzmaCodec.compress(small256, maxDictProps, false);
    require(
        Arrays.equals(
            small256,
            RawLzmaCodec.decompressSized(small256Sized.bytes(), maxDictProps, small256.length)),
        "4 MiB 声明字典的 256B 载荷 decompressSized 往返应正常");

    byte[] medium16K = new byte[16 * 1024];
    new Random(20270102L).nextBytes(medium16K);
    var medium16KSized = RawLzmaCodec.compress(medium16K, maxDictProps, false);
    require(
        Arrays.equals(
            medium16K,
            RawLzmaCodec.decompressSized(medium16KSized.bytes(), maxDictProps, medium16K.length)),
        "4 MiB 声明字典的 16 KiB 载荷 decompressSized 往返应正常");
  }

  private static void verifySizedLimitsAndInputBounds() {
    byte[] small256 = new byte[256];
    new Random(20270103L).nextBytes(small256);
    var small256Sized = RawLzmaCodec.compress(small256, DEFAULT_PROPERTIES, false);

    rejectsWithMessage(
        () ->
            RawLzmaCodec.decompressSized(
                small256Sized.bytes(),
                DEFAULT_PROPERTIES,
                small256.length,
                RawLzmaCodec.DEFAULT_MAX_DECOMPRESS_BYTES + 1,
                RawLzmaCodec.DEFAULT_MAX_EXPANSION_RATIO),
        "Invalid LZMA output limit",
        "5 参 decompressSized 必须拒绝超过 4 MiB 的 maxOutputBytes");

    byte[] oversizedInput = new byte[RawLzmaCodec.DEFAULT_MAX_DECOMPRESS_BYTES + 1];
    rejects(
        () -> RawLzmaCodec.decompress(oversizedInput, DEFAULT_PROPERTIES, 1024),
        "decompress 必须拒绝超过 4 MiB 的压缩输入");
    rejects(
        () ->
            RawLzmaCodec.decompressSized(
                oversizedInput,
                DEFAULT_PROPERTIES,
                1024,
                RawLzmaCodec.DEFAULT_MAX_DECOMPRESS_BYTES,
                RawLzmaCodec.DEFAULT_MAX_EXPANSION_RATIO),
        "decompressSized 必须拒绝超过 4 MiB 的压缩输入");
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
