/* 【模块职责】定向验证 CashProductCodec 编解码器的边界、协议标签、容器计数、UTF-16 NUL 与布尔严格校验。
 * 【上游入口与下游输出】直接驱动 CashProductCodec.writeElement/decode/productList，校验畸形输入拒绝与合法回环逐字节一致。
 * 【线程模型与不变量】纯内存单线程断言；所有非法输入统一抛出 IllegalArgumentException，合法全量元素回环零漂移。
 * 【安全修改指南（供人类与轻量 AI 阅读）】调整 CashProductCodec 协议字段或校验规则后，同步更新本回归测试并运行验证。
 */

package org.jfzr.zenith;

import java.io.ByteArrayOutputStream;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.Collections;
import org.jfzr.protocol.CashProductCodec;

public final class L044CashProductCodecTest {
  private static void check(boolean condition, String message) {
    if (!condition) {
      throw new AssertionError("FAIL: " + message);
    }
  }

  private static void expectIae(Runnable action, String label) {
    try {
      action.run();
    } catch (IllegalArgumentException expected) {
      return;
    } catch (Throwable other) {
      throw new AssertionError(
          "FAIL [" + label + "]: expected IllegalArgumentException, got " + other, other);
    }
    throw new AssertionError("FAIL [" + label + "]: expected IllegalArgumentException, but succeeded");
  }

  private static CashProductCodec.Element sampleElement() {
    CashProductCodec.Element el = new CashProductCodec.Element();
    el.oidProduct = 0x9000_1234L;
    el.productId = "CASH_ITEM_001";
    el.productName = "疾风礼包★Alpha";
    el.count = 5;
    el.usableClass = 7;
    el.price = 12800;
    el.discountPrice = 9600;
    el.category = 203;
    el.packageCount = 0;
    el.relationCount = 0;
    el.expireProduct = 30;
    el.kpointLimit = 500;
    el.accountMaxQuantity = 3;
    el.purchaseInterval = 86400;
    el.salePeriodMicros = CashProductCodec.SALE_PERIOD_NONE;
    el.refundable = true;
    el.presentable = false;
    el.cashUsable = true;
    el.kpointUsable = false;
    el.mileageUsable = true;
    el.goldUsable = false;
    el.relationSortDesc = true;
    el.productType = 2;
    el.productTag = 9;
    el.limitProductCount = 100;
    el.soldCount = 17;
    el.orderCategory = 4;
    el.limitWeek = "1,3,5";
    el.limitTime = "09:00-23:59";
    el.buyableVip = true;
    return el;
  }

  private static byte[] encode(CashProductCodec.Element element) {
    ByteArrayOutputStream out = new ByteArrayOutputStream(256);
    CashProductCodec.writeElement(out, element);
    return out.toByteArray();
  }

  private static void writeU16(byte[] buf, int pos, int value) {
    buf[pos] = (byte) (value & 0xFF);
    buf[pos + 1] = (byte) ((value >>> 8) & 0xFF);
  }

  private static void writeI32(byte[] buf, int pos, int value) {
    buf[pos] = (byte) (value & 0xFF);
    buf[pos + 1] = (byte) ((value >>> 8) & 0xFF);
    buf[pos + 2] = (byte) ((value >>> 16) & 0xFF);
    buf[pos + 3] = (byte) ((value >>> 24) & 0xFF);
  }

  private static int wstrWireSize(String s) {
    return 2 + (s.length() + 1) * 2;
  }

  private static void testValidRoundTripAndOffsetSlicing() {
    CashProductCodec.Element original = sampleElement();
    byte[] wire = encode(original);
    int[] consumed = new int[1];
    CashProductCodec.Element decoded = CashProductCodec.decode(wire, 0, consumed);
    check(consumed[0] == wire.length, "consumed length matches exact wire size");
    byte[] reencoded = encode(decoded);
    check(Arrays.equals(wire, reencoded), "full-field round-trip must match byte-for-byte");

    // Verify slicing with non-zero offset and trailing garbage bytes.
    byte[] framed = new byte[7 + wire.length + 5];
    Arrays.fill(framed, (byte) 0xCC);
    System.arraycopy(wire, 0, framed, 7, wire.length);
    int[] sliceConsumed = new int[1];
    CashProductCodec.Element sliced = CashProductCodec.decode(framed, 7, sliceConsumed);
    check(sliceConsumed[0] == wire.length, "sliced decode consumed length matches");
    check(Arrays.equals(wire, encode(sliced)), "sliced decode re-encodes identically");

    // Verify numbers == null is accepted.
    CashProductCodec.Element noCursor = CashProductCodec.decode(wire, 0, null);
    check(Arrays.equals(wire, encode(noCursor)), "decode with null numbers succeeds");

    // Verify empty strings ("") encoded as codeUnits=1 with single NUL terminator are accepted.
    CashProductCodec.Element emptyStrings = sampleElement();
    emptyStrings.productId = "";
    emptyStrings.productName = "";
    emptyStrings.limitWeek = "";
    emptyStrings.limitTime = "";
    byte[] emptyWire = encode(emptyStrings);
    CashProductCodec.Element emptyDecoded = CashProductCodec.decode(emptyWire, 0, consumed);
    check(consumed[0] == emptyWire.length, "empty-string element consumed length matches");
    check("".equals(emptyDecoded.productId) && "".equals(emptyDecoded.productName),
        "empty productId/productName decoded as empty string");
    check("".equals(emptyDecoded.limitWeek) && "".equals(emptyDecoded.limitTime),
        "empty limitWeek/limitTime decoded as empty string");
    check(Arrays.equals(emptyWire, encode(emptyDecoded)), "empty-string round-trip matches");

    // Verify max valid wstring length (32766 code units -> 32767 including NUL) round-trips.
    CashProductCodec.Element maxStrEl = sampleElement();
    maxStrEl.productName = "A".repeat(32766);
    byte[] maxWire = encode(maxStrEl);
    CashProductCodec.Element maxDecoded = CashProductCodec.decode(maxWire, 0, consumed);
    check(consumed[0] == maxWire.length, "max-length wstring consumed length matches");
    check(maxStrEl.productName.equals(maxDecoded.productName), "max-length wstring preserved");
  }

  private static void testEntryAndTruncationBounds() {
    byte[] valid = encode(sampleElement());
    expectIae(() -> CashProductCodec.decode(null, 0, new int[1]), "null payload");
    expectIae(() -> CashProductCodec.decode(valid, -1, new int[1]), "negative decodeIndex");
    expectIae(() -> CashProductCodec.decode(valid, valid.length + 1, new int[1]), "decodeIndex > len");
    expectIae(() -> CashProductCodec.decode(valid, valid.length, new int[1]), "decodeIndex == len");
    expectIae(() -> CashProductCodec.decode(valid, 0, new int[0]), "empty numbers output array");

    for (int len = 0; len < valid.length; len++) {
      byte[] truncated = Arrays.copyOf(valid, len);
      int cut = len;
      expectIae(() -> CashProductCodec.decode(truncated, 0, new int[1]), "truncated len=" + cut);
    }
  }

  private static void testTagsAndContainerCounts() {
    CashProductCodec.Element sample = sampleElement();
    byte[] base = encode(sample);
    int afterStrings = 2 + 4 + wstrWireSize(sample.productId) + wstrWireSize(sample.productName);
    int pkgTagOffset = afterStrings + 20;
    int pkgArrayTagOffset = pkgTagOffset + 2;
    int pkgCountOffset = pkgTagOffset + 4;
    int relTagOffset = pkgTagOffset + 8;
    int relArrayTagOffset = relTagOffset + 2;
    int relCountOffset = relTagOffset + 4;
    int saleTagOffset = relTagOffset + 8 + 16;
    int dateTimeTagOffset = saleTagOffset + 2;

    int[][] tagMutations = {
      {0, CashProductCodec.TAG_CASH_PRODUCT ^ 1},
      {pkgTagOffset, CashProductCodec.TAG_PACKAGE_LIST ^ 1},
      {pkgArrayTagOffset, CashProductCodec.TAG_ARRAY ^ 1},
      {relTagOffset, CashProductCodec.TAG_RELATION_LIST ^ 1},
      {relArrayTagOffset, CashProductCodec.TAG_ARRAY ^ 1},
      {saleTagOffset, CashProductCodec.TAG_SALE_PERIOD ^ 1},
      {dateTimeTagOffset, CashProductCodec.TAG_APPLE_DATETIME ^ 1},
    };
    for (int[] mutation : tagMutations) {
      byte[] bad = base.clone();
      writeU16(bad, mutation[0], mutation[1]);
      int off = mutation[0];
      expectIae(() -> CashProductCodec.decode(bad, 0, new int[1]), "bad tag at offset " + off);
    }

    int[][] countMutations = {
      {pkgCountOffset, 1},
      {pkgCountOffset, -1},
      {relCountOffset, 2},
      {relCountOffset, -1},
    };
    for (int[] mutation : countMutations) {
      byte[] bad = base.clone();
      writeI32(bad, mutation[0], mutation[1]);
      int off = mutation[0];
      int val = mutation[1];
      expectIae(
          () -> CashProductCodec.decode(bad, 0, new int[1]),
          "non-zero container count " + val + " at offset " + off);
    }
  }

  private static void testStrictUtf16Strings() {
    CashProductCodec.Element sample = sampleElement();
    byte[] base = encode(sample);
    int productIdOffset = 2 + 4;

    // 1. codeUnits == 0
    byte[] zeroLen = base.clone();
    writeU16(zeroLen, productIdOffset, 0);
    expectIae(() -> CashProductCodec.decode(zeroLen, 0, new int[1]), "wstr codeUnits=0");

    // 2. codeUnits == 32768 (> 32767)
    byte[] hugeBuf = new byte[base.length + 70000];
    System.arraycopy(base, 0, hugeBuf, 0, base.length);
    writeU16(hugeBuf, productIdOffset, 32768);
    expectIae(() -> CashProductCodec.decode(hugeBuf, 0, new int[1]), "wstr codeUnits=32768");

    // 3. codeUnits exceeds remaining bytes
    byte[] overflowLen = base.clone();
    writeU16(overflowLen, productIdOffset, 2000);
    expectIae(() -> CashProductCodec.decode(overflowLen, 0, new int[1]), "wstr exceeds remaining");

    // 4. Missing trailing NUL terminator
    byte[] noNul = base.clone();
    int nulPos = productIdOffset + 2 + sample.productId.length() * 2;
    noNul[nulPos] = 0x41;
    noNul[nulPos + 1] = 0x00;
    expectIae(() -> CashProductCodec.decode(noNul, 0, new int[1]), "wstr missing trailing NUL");

    byte[] halfNul = base.clone();
    halfNul[nulPos] = 0x00;
    halfNul[nulPos + 1] = 0x01;
    expectIae(() -> CashProductCodec.decode(halfNul, 0, new int[1]), "wstr non-zero high NUL byte");

    // 5. Embedded NUL inside body (raw UTF-16LE bytes with 0x00, 0x00 before trailing NUL)
    byte[] embeddedNul = base.clone();
    byte[] bodyBytes = "AB\u0000CD".getBytes(StandardCharsets.UTF_16LE);
    System.arraycopy(bodyBytes, 0, embeddedNul, productIdOffset + 2, bodyBytes.length);
    expectIae(() -> CashProductCodec.decode(embeddedNul, 0, new int[1]), "wstr embedded NUL decode");

    // 6. wstr() encoder rejects embedded NUL and > 32766 code units (including u16 wraparound)
    CashProductCodec.Element badNulEl = sampleElement();
    badNulEl.productName = "bad\u0000name";
    expectIae(() -> encode(badNulEl), "wstr encode embedded NUL");

    CashProductCodec.Element tooLongEl = sampleElement();
    tooLongEl.productId = "X".repeat(32767);
    expectIae(() -> encode(tooLongEl), "wstr encode length 32767");

    CashProductCodec.Element wrapEl = sampleElement();
    wrapEl.limitWeek = "Y".repeat(65535);
    expectIae(() -> encode(wrapEl), "wstr encode length 65535 u16 wraparound");

    expectIae(
        () -> CashProductCodec.productList(0, Collections.emptyList(), "bad\u0000key", 0),
        "productList key embedded NUL");
  }

  private static void testStrictBooleans() {
    CashProductCodec.Element sample = sampleElement();
    byte[] base = encode(sample);
    int afterStrings = 2 + 4 + wstrWireSize(sample.productId) + wstrWireSize(sample.productName);
    // 20 (5*i32) + 16 (pkg+rel) + 16 (4*i32) + 12 (salePeriod tags + i64) = 64
    int firstBoolOffset = afterStrings + 64;
    int buyableVipOffset = base.length - 1;

    int[] boolOffsets = {
      firstBoolOffset,
      firstBoolOffset + 1,
      firstBoolOffset + 2,
      firstBoolOffset + 3,
      firstBoolOffset + 4,
      firstBoolOffset + 5,
      firstBoolOffset + 6,
      buyableVipOffset,
    };

    for (int offset : boolOffsets) {
      for (int badByte : new int[] {2, 0xFF}) {
        byte[] bad = base.clone();
        bad[offset] = (byte) badByte;
        int off = offset;
        int val = badByte;
        expectIae(
            () -> CashProductCodec.decode(bad, 0, new int[1]),
            "non-0/1 bool byte " + val + " at offset " + off);
      }
    }
  }

  private static void verifyOrdinaryCatalog() {
    var digest = new java.util.zip.CRC32C();
    for (int i = 0; i < 128; i++) {
      var product = sampleElement();
      product.oidProduct += i;
      product.productId = "套装" + i;
      product.productName = i % 2 == 0 ? "普通礼包" + i : "";
      product.count = i + 1;
      product.price = 9876 * i;
      product.discountPrice = i;
      product.usableClass = -i;
      product.category = 101 + i;
      product.expireProduct = Integer.MAX_VALUE - i;
      product.kpointLimit = i;
      product.accountMaxQuantity = i * 2;
      product.purchaseInterval = i * 3;
      product.salePeriodMicros = Long.MIN_VALUE + (1L << (i % 63));
      product.refundable = (i & 1) != 0;
      product.presentable = (i & 2) != 0;
      product.cashUsable = (i & 4) != 0;
      product.kpointUsable = (i & 8) != 0;
      product.mileageUsable = (i & 16) != 0;
      product.goldUsable = (i & 32) != 0;
      product.relationSortDesc = (i & 64) != 0;
      product.productType = i * 11;
      product.productTag = -i * 13;
      product.limitProductCount = i * 17;
      product.soldCount = i * 5;
      product.orderCategory = 12 + i;
      product.limitWeek = i % 4 == 0 ? "周一" : "";
      product.limitTime = "10:00:" + (i % 60);
      product.buyableVip = (i & 3) != 0;
      byte[] wire = encode(product);
      int[] consumed = {0};
      var restored = CashProductCodec.decode(wire, 0, consumed);
      check(consumed[0] == wire.length && restored.oidProduct == product.oidProduct,
          "price list consumes one complete product");
      check(Arrays.equals(wire, encode(restored)), "all public product bytes round-trip");
      digest.update(wire, 0, wire.length);
    }
    check(digest.getValue() == 0xec569456L, "128-entry catalog matches frozen pre-refactor wire bytes");
    System.out.printf("OWNED_CASH_128_EXACT %08x%n", digest.getValue());
  }

  public static void main(String[] args) {
    if (args.length == 1 && args[0].equals("--ordinary-catalog")) {
      testValidRoundTripAndOffsetSlicing();
      verifyOrdinaryCatalog();
      return;
    }
    verifyOrdinaryCatalog();
    testValidRoundTripAndOffsetSlicing();
    testEntryAndTruncationBounds();
    testTagsAndContainerCounts();
    testStrictUtf16Strings();
    testStrictBooleans();
    System.out.println("PASS: L044CashProductCodecTest (all round-trip and malformed input checks)");
  }
}
