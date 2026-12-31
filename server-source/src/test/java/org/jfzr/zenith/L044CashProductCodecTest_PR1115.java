package org.jfzr.zenith;

import java.io.ByteArrayOutputStream;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.function.Consumer;
import org.jfzr.protocol.CashProductCodec;

/**
 * Regression test for L044: bidirectional validation of CashProductCodec economic fields,
 * unsigned 32-bit product IDs, stack counts, and container header consistency.
 */
public final class L044CashProductCodecTest_PR1115 {
  private static int passed = 0;

  public static void main(String[] args) {
    testValidBoundariesAndRoundTrip();
    testWriteElementRejections();
    testWriteProductListRejections();
    testDecodeRejections();
    System.out.println("PASS: L044CashProductCodecTest_PR1115 (" + passed + " checks)");
  }

  private static CashProductCodec.Element validElement() {
    CashProductCodec.Element el = new CashProductCodec.Element();
    el.oidProduct = 10001L;
    el.productId = "P_TEST_001";
    el.productName = "Test Cash Item";
    el.count = 1;
    el.usableClass = 0;
    el.price = 1000;
    el.discountPrice = 800;
    el.category = 101;
    el.packageCount = 0;
    el.relationCount = 0;
    el.expireProduct = 0;
    el.kpointLimit = 0;
    el.accountMaxQuantity = 0;
    el.purchaseInterval = 0;
    el.limitProductCount = 0;
    el.soldCount = 0;
    el.salePeriodMicros = CashProductCodec.SALE_PERIOD_NONE;
    return el;
  }

  private static void testValidBoundariesAndRoundTrip() {
    // Standard discounted item
    assertRoundTrip(validElement(), "standard discounted product");

    // Free item: price == 0 && discountPrice == 0
    CashProductCodec.Element freeItem = validElement();
    freeItem.price = 0;
    freeItem.discountPrice = 0;
    assertRoundTrip(freeItem, "free item (price=0, discountPrice=0)");

    // No discount item: price > 0 && discountPrice == 0
    CashProductCodec.Element noDiscount = validElement();
    noDiscount.price = 500;
    noDiscount.discountPrice = 0;
    assertRoundTrip(noDiscount, "no-discount item (discountPrice=0)");

    // Equal discount and price: discountPrice == price
    CashProductCodec.Element fullDiscount = validElement();
    fullDiscount.price = 500;
    fullDiscount.discountPrice = 500;
    assertRoundTrip(fullDiscount, "discountPrice == price");

    // Unsigned 32-bit oidProduct boundaries: 0L and 0xFFFFFFFFL
    CashProductCodec.Element minOid = validElement();
    minOid.oidProduct = 0L;
    assertRoundTrip(minOid, "oidProduct == 0L");

    CashProductCodec.Element maxOid = validElement();
    maxOid.oidProduct = 0xFFFFFFFFL;
    assertRoundTrip(maxOid, "oidProduct == 0xFFFFFFFFL");

    // Non-zero limit/quota fields
    CashProductCodec.Element limited = validElement();
    limited.count = 10;
    limited.expireProduct = 86400;
    limited.kpointLimit = 500;
    limited.accountMaxQuantity = 3;
    limited.purchaseInterval = 60;
    limited.limitProductCount = 100;
    limited.soldCount = 42;
    assertRoundTrip(limited, "positive limits and counts");

    // writeProductList with null, empty, and valid list
    ByteArrayOutputStream nullOut = new ByteArrayOutputStream();
    CashProductCodec.writeProductList(nullOut, null);
    check(nullOut.size() == 8, "writeProductList(null) writes 8-byte empty header");

    ByteArrayOutputStream emptyOut = new ByteArrayOutputStream();
    CashProductCodec.writeProductList(emptyOut, Collections.emptyList());
    check(emptyOut.size() == 8, "writeProductList(empty) writes 8-byte empty header");

    ByteArrayOutputStream listOut = new ByteArrayOutputStream();
    CashProductCodec.writeProductList(listOut, List.of(validElement(), freeItem));
    check(listOut.size() > 8, "writeProductList(valid) writes elements");
  }

  private static void testWriteElementRejections() {
    assertWriteElementFails(null, "element", "null element");
    assertWriteFailsMutated(el -> el.oidProduct = -1L, "oidProduct", "oidProduct=-1L");
    assertWriteFailsMutated(
        el -> el.oidProduct = 0x1_0000_0000L, "oidProduct", "oidProduct=0x1_0000_0000L");
    assertWriteFailsMutated(el -> el.count = 0, "count", "count=0");
    assertWriteFailsMutated(el -> el.count = -1, "count", "count=-1");
    assertWriteFailsMutated(el -> el.price = -1, "price", "price=-1");
    assertWriteFailsMutated(el -> el.discountPrice = -1, "discountPrice", "discountPrice=-1");
    assertWriteFailsMutated(
        el -> {
          el.price = 100;
          el.discountPrice = 101;
        },
        "discountPrice",
        "discountPrice > price");
    assertWriteFailsMutated(
        el -> {
          el.price = 0;
          el.discountPrice = 1;
        },
        "discountPrice",
        "free item with discountPrice=1");
    assertWriteFailsMutated(el -> el.expireProduct = -1, "expireProduct", "expireProduct=-1");
    assertWriteFailsMutated(el -> el.kpointLimit = -1, "kpointLimit", "kpointLimit=-1");
    assertWriteFailsMutated(
        el -> el.accountMaxQuantity = -1, "accountMaxQuantity", "accountMaxQuantity=-1");
    assertWriteFailsMutated(
        el -> el.purchaseInterval = -1, "purchaseInterval", "purchaseInterval=-1");
    assertWriteFailsMutated(
        el -> el.limitProductCount = -1, "limitProductCount", "limitProductCount=-1");
    assertWriteFailsMutated(el -> el.soldCount = -1, "soldCount", "soldCount=-1");
    assertWriteFailsMutated(el -> el.packageCount = 1, "packageCount", "packageCount=1");
    assertWriteFailsMutated(el -> el.packageCount = -1, "packageCount", "packageCount=-1");
    assertWriteFailsMutated(el -> el.relationCount = 1, "relationCount", "relationCount=1");
    assertWriteFailsMutated(el -> el.relationCount = -1, "relationCount", "relationCount=-1");
  }

  private static void testWriteProductListRejections() {
    List<CashProductCodec.Element> withNull = new ArrayList<>();
    withNull.add(validElement());
    withNull.add(null);
    assertWriteListFails(withNull, "element", "writeProductList containing null");

    CashProductCodec.Element badPrice = validElement();
    badPrice.price = -5;
    assertWriteListFails(
        List.of(validElement(), badPrice), "price", "writeProductList containing negative price");

    List<CashProductCodec.Element> oversized =
        new ArrayList<>(CashProductCodec.MAX_PRODUCT_LIST_SIZE + 1);
    CashProductCodec.Element ok = validElement();
    for (int i = 0; i <= CashProductCodec.MAX_PRODUCT_LIST_SIZE; i++) {
      oversized.add(ok);
    }
    assertWriteListFails(oversized, "elementList", "writeProductList exceeding MAX_PRODUCT_LIST_SIZE");
  }

  private static void testDecodeRejections() {
    // Encode a valid baseline element with fixed-length ASCII productId/productName
    // so byte offsets of all numeric fields are deterministic.
    CashProductCodec.Element base = validElement();
    base.productId = "ID";
    base.productName = "NM";
    ByteArrayOutputStream out = new ByteArrayOutputStream();
    CashProductCodec.writeElement(out, base);
    byte[] wire = out.toByteArray();

    // Verify wire layout offsets:
    // 0..1: u16 TAG_CASH_PRODUCT
    // 2..5: i32 oidProduct
    // 6..13: wstr("ID") = u16(3) + 6 bytes
    // 14..21: wstr("NM") = u16(3) + 6 bytes
    int countOff = 22;
    int priceOff = countOff + 8;
    int discountOff = priceOff + 4;
    int packageCountOff = discountOff + 8 + 4;
    int relationCountOff = packageCountOff + 4 + 4;
    int expireOff = relationCountOff + 4;
    int kpointLimitOff = expireOff + 4;
    int accountMaxOff = kpointLimitOff + 4;
    int purchaseIntervalOff = accountMaxOff + 4;
    // After purchaseInterval: u16 salePeriod + u16 appleDateTime + 8B micros + 7B bools + 8B type/tag
    int limitProductCountOff = purchaseIntervalOff + 4 + 2 + 2 + 8 + 7 + 8;
    int soldCountOff = limitProductCountOff + 4;

    assertDecodeFailsMutated(wire, countOff, 0, "count", "decode count=0");
    assertDecodeFailsMutated(wire, countOff, -1, "count", "decode count=-1");
    assertDecodeFailsMutated(wire, priceOff, -1, "price", "decode price=-1");
    assertDecodeFailsMutated(wire, discountOff, -1, "discountPrice", "decode discountPrice=-1");
    assertDecodeFailsMutated(wire, discountOff, 1001, "discountPrice", "decode discountPrice>price");
    assertDecodeFailsMutated(wire, packageCountOff, 1, "packageCount", "decode packageCount=1");
    assertDecodeFailsMutated(wire, relationCountOff, 1, "relationCount", "decode relationCount=1");
    assertDecodeFailsMutated(wire, expireOff, -1, "expireProduct", "decode expireProduct=-1");
    assertDecodeFailsMutated(wire, kpointLimitOff, -1, "kpointLimit", "decode kpointLimit=-1");
    assertDecodeFailsMutated(
        wire, accountMaxOff, -1, "accountMaxQuantity", "decode accountMaxQuantity=-1");
    assertDecodeFailsMutated(
        wire, purchaseIntervalOff, -1, "purchaseInterval", "decode purchaseInterval=-1");
    assertDecodeFailsMutated(
        wire, limitProductCountOff, -1, "limitProductCount", "decode limitProductCount=-1");
    assertDecodeFailsMutated(wire, soldCountOff, -1, "soldCount", "decode soldCount=-1");
  }

  private static void assertRoundTrip(CashProductCodec.Element original, String label) {
    ByteArrayOutputStream out = new ByteArrayOutputStream();
    CashProductCodec.writeElement(out, original);
    byte[] bytes = out.toByteArray();
    int[] consumed = new int[1];
    CashProductCodec.Element decoded = CashProductCodec.decode(bytes, 0, consumed);
    check(consumed[0] == bytes.length, label + ": consumed length matches wire size");
    check(decoded.oidProduct == original.oidProduct, label + ": oidProduct preserved");
    check(decoded.count == original.count, label + ": count preserved");
    check(decoded.price == original.price, label + ": price preserved");
    check(decoded.discountPrice == original.discountPrice, label + ": discountPrice preserved");
    check(decoded.packageCount == 0 && decoded.relationCount == 0, label + ": zero container counts");
  }

  private static void assertWriteFailsMutated(
      Consumer<CashProductCodec.Element> mutator, String expectedField, String label) {
    CashProductCodec.Element el = validElement();
    mutator.accept(el);
    assertWriteElementFails(el, expectedField, label);
  }

  private static void assertWriteElementFails(
      CashProductCodec.Element el, String expectedField, String label) {
    ByteArrayOutputStream out = new ByteArrayOutputStream();
    try {
      CashProductCodec.writeElement(out, el);
      throw new AssertionError("Expected IllegalArgumentException for " + label);
    } catch (IllegalArgumentException expected) {
      check(
          expected.getMessage() != null && expected.getMessage().contains(expectedField),
          label + ": message contains '" + expectedField + "' (got: " + expected.getMessage() + ")");
      check(out.size() == 0, label + ": no bytes written on validation failure");
    }
  }

  private static void assertWriteListFails(
      List<CashProductCodec.Element> list, String expectedField, String label) {
    ByteArrayOutputStream out = new ByteArrayOutputStream();
    try {
      CashProductCodec.writeProductList(out, list);
      throw new AssertionError("Expected IllegalArgumentException for " + label);
    } catch (IllegalArgumentException expected) {
      check(
          expected.getMessage() != null && expected.getMessage().contains(expectedField),
          label + ": message contains '" + expectedField + "' (got: " + expected.getMessage() + ")");
      check(out.size() == 0, label + ": no bytes written on validation failure");
    }
  }

  private static void assertDecodeFailsMutated(
      byte[] baseWire, int offset, int badValue, String expectedField, String label) {
    byte[] mutated = baseWire.clone();
    writeI32Le(mutated, offset, badValue);
    int[] consumed = new int[] {-1};
    try {
      CashProductCodec.decode(mutated, 0, consumed);
      throw new AssertionError("Expected IllegalArgumentException for " + label);
    } catch (IllegalArgumentException expected) {
      check(
          expected.getMessage() != null && expected.getMessage().contains(expectedField),
          label + ": message contains '" + expectedField + "' (got: " + expected.getMessage() + ")");
      check(consumed[0] == -1, label + ": consumed output unchanged on validation failure");
    }
  }

  private static void writeI32Le(byte[] buf, int offset, int value) {
    buf[offset] = (byte) (value & 0xFF);
    buf[offset + 1] = (byte) ((value >>> 8) & 0xFF);
    buf[offset + 2] = (byte) ((value >>> 16) & 0xFF);
    buf[offset + 3] = (byte) ((value >>> 24) & 0xFF);
  }

  private static void check(boolean condition, String description) {
    if (!condition) {
      throw new AssertionError("FAILED: " + description);
    }
    passed++;
  }
}
