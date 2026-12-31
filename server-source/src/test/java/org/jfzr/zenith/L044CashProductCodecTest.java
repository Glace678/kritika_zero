/* 【模块职责】定向验证 CashProductCodec 编解码器的边界、协议标签、容器计数、UTF-16 NUL 与布尔严格校验。
 * 【上游入口与下游输出】直接驱动 CashProductCodec.writeElement/decode/productList，校验畸形输入拒绝与合法回环逐字节一致。
 * 【线程模型与不变量】纯内存单线程断言；所有非法输入统一抛出 IllegalArgumentException，合法全量元素回环零漂移。
 * 【安全修改指南（供人类与轻量 AI 阅读）】调整 CashProductCodec 协议字段或校验规则后，同步更新本回归测试并运行验证。
 */

package org.jfzr.zenith;

import java.io.ByteArrayOutputStream;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import java.util.function.Consumer;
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

  private static void assertWriteElementZeroBytes(
      CashProductCodec.Element element, String label) {
    ByteArrayOutputStream out = new ByteArrayOutputStream();
    expectIae(() -> CashProductCodec.writeElement(out, element), label);
    check(out.size() == 0, label + ": payloadStream must remain empty on failure");
  }

  private static void assertWriteElementMutatedFails(
      Consumer<CashProductCodec.Element> mutator, String label) {
    CashProductCodec.Element el = sampleElement();
    mutator.accept(el);
    assertWriteElementZeroBytes(el, label);
  }

  private static void assertWriteProductListZeroBytes(
      List<CashProductCodec.Element> list, String label) {
    ByteArrayOutputStream out = new ByteArrayOutputStream();
    expectIae(() -> CashProductCodec.writeProductList(out, list), label);
    check(out.size() == 0, label + ": payloadStream must remain empty on failure");
  }

  private static void assertDecodeMutatedFails(
      byte[] baseWire, int offset, int badValue, String label) {
    byte[] mutated = baseWire.clone();
    writeI32(mutated, offset, badValue);
    int[] consumed = new int[] {-1};
    expectIae(() -> CashProductCodec.decode(mutated, 0, consumed), label);
    check(consumed[0] == -1, label + ": consumed output unchanged on failure");
  }

  private static void testEconomicBoundariesAndListHeaders() {
    // Free item: price == 0 && discountPrice == 0
    CashProductCodec.Element freeItem = sampleElement();
    freeItem.price = 0;
    freeItem.discountPrice = 0;
    byte[] freeWire = encode(freeItem);
    check(Arrays.equals(freeWire, encode(CashProductCodec.decode(freeWire, 0, new int[1]))),
        "free item round-trip matches");

    // No discount: price > 0 && discountPrice == 0
    CashProductCodec.Element noDiscount = sampleElement();
    noDiscount.price = 500;
    noDiscount.discountPrice = 0;
    byte[] noDiscountWire = encode(noDiscount);
    check(Arrays.equals(noDiscountWire, encode(CashProductCodec.decode(noDiscountWire, 0, new int[1]))),
        "no-discount item round-trip matches");

    // Full discount: discountPrice == price
    CashProductCodec.Element fullDiscount = sampleElement();
    fullDiscount.price = 500;
    fullDiscount.discountPrice = 500;
    byte[] fullDiscountWire = encode(fullDiscount);
    check(Arrays.equals(fullDiscountWire, encode(CashProductCodec.decode(fullDiscountWire, 0, new int[1]))),
        "discountPrice == price round-trip matches");

    // Unsigned 32-bit oidProduct boundaries: 0L and 0xFFFFFFFFL
    CashProductCodec.Element minOid = sampleElement();
    minOid.oidProduct = 0L;
    byte[] minOidWire = encode(minOid);
    check(CashProductCodec.decode(minOidWire, 0, new int[1]).oidProduct == 0L,
        "oidProduct == 0L preserved");

    CashProductCodec.Element maxOid = sampleElement();
    maxOid.oidProduct = 0xFFFFFFFFL;
    byte[] maxOidWire = encode(maxOid);
    check(CashProductCodec.decode(maxOidWire, 0, new int[1]).oidProduct == 0xFFFFFFFFL,
        "oidProduct == 0xFFFFFFFFL preserved");

    // Null optional string fields remain compatible with wstr() (treated as "")
    CashProductCodec.Element nullStrings = sampleElement();
    nullStrings.productId = null;
    nullStrings.productName = null;
    nullStrings.limitWeek = null;
    nullStrings.limitTime = null;
    byte[] nullStrWire = encode(nullStrings);
    CashProductCodec.Element nullStrDecoded = CashProductCodec.decode(nullStrWire, 0, new int[1]);
    check("".equals(nullStrDecoded.productId)
            && "".equals(nullStrDecoded.productName)
            && "".equals(nullStrDecoded.limitWeek)
            && "".equals(nullStrDecoded.limitTime),
        "null wide-string fields round-trip as empty strings");

    // writeProductList with null, empty, and valid list
    ByteArrayOutputStream nullOut = new ByteArrayOutputStream();
    CashProductCodec.writeProductList(nullOut, null);
    check(nullOut.size() == 8, "writeProductList(null) writes 8-byte empty header");

    ByteArrayOutputStream emptyOut = new ByteArrayOutputStream();
    CashProductCodec.writeProductList(emptyOut, Collections.emptyList());
    check(emptyOut.size() == 8, "writeProductList(empty) writes 8-byte empty header");

    ByteArrayOutputStream listOut = new ByteArrayOutputStream();
    CashProductCodec.writeProductList(listOut, List.of(sampleElement(), freeItem));
    check(listOut.size() > 8, "writeProductList(valid) writes elements");
  }

  private static void testWriteAndDecodeEconomicRejections() {
    // writeElement economic & container rejections (atomic: 0 bytes written)
    assertWriteElementZeroBytes(null, "writeElement null element");
    assertWriteElementMutatedFails(el -> el.oidProduct = -1L, "oidProduct=-1L");
    assertWriteElementMutatedFails(el -> el.oidProduct = 0x1_0000_0000L, "oidProduct=0x1_0000_0000L");
    assertWriteElementMutatedFails(el -> el.count = 0, "count=0");
    assertWriteElementMutatedFails(el -> el.count = -1, "count=-1");
    assertWriteElementMutatedFails(el -> el.price = -1, "price=-1");
    assertWriteElementMutatedFails(el -> el.discountPrice = -1, "discountPrice=-1");
    assertWriteElementMutatedFails(
        el -> {
          el.price = 100;
          el.discountPrice = 101;
        },
        "discountPrice > price");
    assertWriteElementMutatedFails(
        el -> {
          el.price = 0;
          el.discountPrice = 1;
        },
        "free item with discountPrice=1");
    assertWriteElementMutatedFails(el -> el.expireProduct = -1, "expireProduct=-1");
    assertWriteElementMutatedFails(el -> el.kpointLimit = -1, "kpointLimit=-1");
    assertWriteElementMutatedFails(el -> el.accountMaxQuantity = -1, "accountMaxQuantity=-1");
    assertWriteElementMutatedFails(el -> el.purchaseInterval = -1, "purchaseInterval=-1");
    assertWriteElementMutatedFails(el -> el.limitProductCount = -1, "limitProductCount=-1");
    assertWriteElementMutatedFails(el -> el.soldCount = -1, "soldCount=-1");
    assertWriteElementMutatedFails(el -> el.packageCount = 1, "packageCount=1");
    assertWriteElementMutatedFails(el -> el.packageCount = -1, "packageCount=-1");
    assertWriteElementMutatedFails(el -> el.relationCount = 1, "relationCount=1");
    assertWriteElementMutatedFails(el -> el.relationCount = -1, "relationCount=-1");

    // writeProductList rejections (atomic: 0 bytes written)
    List<CashProductCodec.Element> withNull = new ArrayList<>();
    withNull.add(sampleElement());
    withNull.add(null);
    assertWriteProductListZeroBytes(withNull, "writeProductList containing null");

    CashProductCodec.Element badPrice = sampleElement();
    badPrice.price = -5;
    assertWriteProductListZeroBytes(
        List.of(sampleElement(), badPrice), "writeProductList containing negative price");

    List<CashProductCodec.Element> oversized =
        new ArrayList<>(CashProductCodec.MAX_PRODUCT_LIST_SIZE + 1);
    CashProductCodec.Element ok = sampleElement();
    for (int i = 0; i <= CashProductCodec.MAX_PRODUCT_LIST_SIZE; i++) {
      oversized.add(ok);
    }
    assertWriteProductListZeroBytes(oversized, "writeProductList exceeding MAX_PRODUCT_LIST_SIZE");

    // decode economic & container rejections (consumed unchanged)
    CashProductCodec.Element base = sampleElement();
    base.productId = "ID";
    base.productName = "NM";
    byte[] wire = encode(base);
    int countOff = 22;
    int priceOff = countOff + 8;
    int discountOff = priceOff + 4;
    int packageCountOff = discountOff + 8 + 4;
    int relationCountOff = packageCountOff + 4 + 4;
    int expireOff = relationCountOff + 4;
    int kpointLimitOff = expireOff + 4;
    int accountMaxOff = kpointLimitOff + 4;
    int purchaseIntervalOff = accountMaxOff + 4;
    int limitProductCountOff = purchaseIntervalOff + 4 + 2 + 2 + 8 + 7 + 8;
    int soldCountOff = limitProductCountOff + 4;

    assertDecodeMutatedFails(wire, countOff, 0, "decode count=0");
    assertDecodeMutatedFails(wire, countOff, -1, "decode count=-1");
    assertDecodeMutatedFails(wire, priceOff, -1, "decode price=-1");
    assertDecodeMutatedFails(wire, discountOff, -1, "decode discountPrice=-1");
    assertDecodeMutatedFails(wire, discountOff, base.price + 1, "decode discountPrice>price");
    assertDecodeMutatedFails(wire, packageCountOff, 1, "decode non-zero PackageList count");
    assertDecodeMutatedFails(wire, relationCountOff, 1, "decode non-zero RelationList count");
    assertDecodeMutatedFails(wire, expireOff, -1, "decode expireProduct=-1");
    assertDecodeMutatedFails(wire, kpointLimitOff, -1, "decode kpointLimit=-1");
    assertDecodeMutatedFails(wire, accountMaxOff, -1, "decode accountMaxQuantity=-1");
    assertDecodeMutatedFails(wire, purchaseIntervalOff, -1, "decode purchaseInterval=-1");
    assertDecodeMutatedFails(wire, limitProductCountOff, -1, "decode limitProductCount=-1");
    assertDecodeMutatedFails(wire, soldCountOff, -1, "decode soldCount=-1");
  }

  private static void testAtomicWstrPreValidationAndEntryGuards() {
    // D6: all 4 wide-string fields are pre-validated before any bytes are written
    String embeddedNul = "bad\u0000val";
    String tooLong = "X".repeat(32767);
    List<Consumer<CashProductCodec.Element>> badWstrMutators =
        List.of(
            el -> el.productId = embeddedNul,
            el -> el.productName = embeddedNul,
            el -> el.limitWeek = embeddedNul,
            el -> el.limitTime = embeddedNul,
            el -> el.productId = tooLong,
            el -> el.productName = tooLong,
            el -> el.limitWeek = tooLong,
            el -> el.limitTime = tooLong);
    String[] badWstrLabels = {
      "productId embedded NUL",
      "productName embedded NUL",
      "limitWeek embedded NUL",
      "limitTime embedded NUL",
      "productId length 32767",
      "productName length 32767",
      "limitWeek length 32767",
      "limitTime length 32767",
    };

    for (int i = 0; i < badWstrMutators.size(); i++) {
      CashProductCodec.Element bad = sampleElement();
      badWstrMutators.get(i).accept(bad);
      assertWriteElementZeroBytes(bad, "writeElement " + badWstrLabels[i]);
      assertWriteProductListZeroBytes(
          List.of(sampleElement(), bad), "writeProductList 2nd element " + badWstrLabels[i]);
    }

    // D7: null payloadStream guard in writeElement and writeProductList
    expectIae(
        () -> CashProductCodec.writeElement(null, sampleElement()),
        "writeElement null payloadStream");
    expectIae(
        () -> CashProductCodec.writeProductList(null, Collections.emptyList()),
        "writeProductList null payloadStream (empty list)");
    expectIae(
        () -> CashProductCodec.writeProductList(null, List.of(sampleElement())),
        "writeProductList null payloadStream (non-empty list)");

    // D8: null key guard in hash16
    expectIae(() -> CashProductCodec.hash16(null), "hash16 null key");

    // D9: negative totalCount guard in productList and newProductList
    expectIae(
        () -> CashProductCodec.productList(0, Collections.emptyList(), "cat", -1),
        "productList negative totalCount");
    expectIae(
        () -> CashProductCodec.newProductList(0, Collections.emptyList(), -1),
        "newProductList negative totalCount");
    check(
        CashProductCodec.productList(0, List.of(sampleElement()), "cat", 0).length > 0,
        "productList accepts totalCount=0");
    check(
        CashProductCodec.newProductList(0, List.of(sampleElement()), 0).length > 0,
        "newProductList accepts totalCount=0");
  }

  public static void main(String[] args) {
    testValidRoundTripAndOffsetSlicing();
    testEntryAndTruncationBounds();
    testTagsAndContainerCounts();
    testStrictUtf16Strings();
    testStrictBooleans();
    testEconomicBoundariesAndListHeaders();
    testWriteAndDecodeEconomicRejections();
    testAtomicWstrPreValidationAndEntryGuards();
    System.out.println("PASS: L044CashProductCodecTest (all round-trip and malformed input checks)");
  }
}
