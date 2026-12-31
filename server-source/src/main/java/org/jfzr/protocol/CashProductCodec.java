/* 【模块职责】编解码商城商品和礼包列表的原生容器。
 * 【上游入口与下游输出】FeaturePackets 与 FeatureHandler 生成商城列表时调用，产品列表使用标签 7344。
 * 【线程模型与不变量】只映射已选商品与价格；不扣余额或发商品，容器计数与实际项目一致。
 * 【安全修改指南（供人类与轻量 AI 阅读）】改列表结构后跑 p4_feature_completion_e2e.py 的购买列表快照。
 */

package org.jfzr.protocol;

import java.io.ByteArrayOutputStream;
import java.nio.charset.StandardCharsets;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.format.DateTimeParseException;
import java.time.format.DateTimeFormatter;
import java.time.temporal.ChronoUnit;
import java.util.List;
import org.jfzr.feature.FeatureConfig;

public final class CashProductCodec {
  public static final int TAG_PRODUCT_LIST = 7344;
  public static final int TAG_ARRAY = 14652;
  public static final int TAG_ITEM_PREFIX = 21346;
  public static final int TAG_CASH_PRODUCT = 39297;
  public static final int TAG_PACKAGE_LIST = 135;
  public static final int TAG_RELATION_LIST = 1308;
  public static final int TAG_SALE_PERIOD = hash16("SalePeriod");
  public static final int TAG_ITEM_INDEX = hash16("item_");
  public static final int TAG_APPLE_DATETIME = hash16("Apple::DateTime");
  public static final long SALE_PERIOD_NONE = 271389657600000000L;
  public static final int MAX_PRODUCT_LIST_SIZE = 4096;

  private static final org.slf4j.Logger LOG = org.slf4j.LoggerFactory.getLogger(CashProductCodec.class);
  private static final DateTimeFormatter SALE_TIME = DateTimeFormatter.ofPattern("uuuu-MM-dd HH:mm:ss")
      .withResolverStyle(java.time.format.ResolverStyle.STRICT);

  public CashProductCodec() {}

  public static int hash16(String index) {
    if (index == null) {
      throw new IllegalArgumentException("hash16Key must not be null");
    }
    int number = 0;

    for (int currentIndex = 0; currentIndex < index.length(); currentIndex++) {
      number = (index.charAt(currentIndex) % 31 + number * 31) % 64000000;
    }

    return number & 65535;
  }

  public static CashProductCodec.Element decode(byte[] payload, int decodeIndex, int[] numbers) {
    if (payload == null) {
      throw new IllegalArgumentException("CashProduct payload must not be null");
    }
    if (decodeIndex < 0 || decodeIndex > payload.length) {
      throw new IllegalArgumentException("CashProduct decodeIndex out of range: " + decodeIndex);
    }
    if (numbers != null && numbers.length < 1) {
      throw new IllegalArgumentException("CashProduct numbers output array length must be >= 1");
    }
    CashProductCodec.Element element = new CashProductCodec.Element();
    int pos = expectTag(payload, decodeIndex, TAG_CASH_PRODUCT, "CashProduct");
    element.oidProduct = (long) readI32(payload, pos) & 4294967295L;
    pos += 4;
    pos = readWstrStrict(payload, pos, decodeKey -> element.productId = decodeKey);
    pos = readWstrStrict(payload, pos, inputDecodeKey -> element.productName = inputDecodeKey);
    element.count = readI32(payload, pos);
    pos += 4;
    element.usableClass = readI32(payload, pos);
    pos += 4;
    element.price = readI32(payload, pos);
    pos += 4;
    element.discountPrice = readI32(payload, pos);
    pos += 4;
    element.category = readI32(payload, pos);
    pos += 4;
    pos = readEmptyContainer(payload, pos, TAG_PACKAGE_LIST, "PackageList");
    element.packageCount = 0;
    pos = readEmptyContainer(payload, pos, TAG_RELATION_LIST, "RelationList");
    element.relationCount = 0;
    element.expireProduct = readI32(payload, pos);
    pos += 4;
    element.kpointLimit = readI32(payload, pos);
    pos += 4;
    element.accountMaxQuantity = readI32(payload, pos);
    pos += 4;
    element.purchaseInterval = readI32(payload, pos);
    pos += 4;
    pos = expectTag(payload, pos, TAG_SALE_PERIOD, "SalePeriod");
    pos = expectTag(payload, pos, TAG_APPLE_DATETIME, "Apple::DateTime");
    element.salePeriodMicros = readI64(payload, pos);
    pos += 8;
    pos = readFlagsAndTail(payload, pos, element);
    validateElement(element);
    if (numbers != null) {
      numbers[0] = pos - decodeIndex;
    }
    return element;
  }

  private static int readFlagsAndTail(byte[] payload, int pos, CashProductCodec.Element element) {
    element.refundable = readBoolStrict(payload, pos++);
    element.presentable = readBoolStrict(payload, pos++);
    element.cashUsable = readBoolStrict(payload, pos++);
    element.kpointUsable = readBoolStrict(payload, pos++);
    element.mileageUsable = readBoolStrict(payload, pos++);
    element.goldUsable = readBoolStrict(payload, pos++);
    element.relationSortDesc = readBoolStrict(payload, pos++);
    element.productType = readI32(payload, pos);
    pos += 4;
    element.productTag = readI32(payload, pos);
    pos += 4;
    element.limitProductCount = readI32(payload, pos);
    pos += 4;
    element.soldCount = readI32(payload, pos);
    pos += 4;
    element.orderCategory = readI32(payload, pos);
    pos += 4;
    pos = readWstrStrict(payload, pos, localDecodeKey -> element.limitWeek = localDecodeKey);
    pos = readWstrStrict(payload, pos, decodeKey2 -> element.limitTime = decodeKey2);
    element.buyableVip = readBoolStrict(payload, pos++);
    return pos;
  }

  private static void requireBytes(byte[] payload, int pos, int needed) {
    if (needed < 0 || pos < 0 || pos > payload.length || needed > payload.length - pos) {
      throw new IllegalArgumentException(
          "Truncated CashProduct payload at offset " + pos + " (needed " + needed + " bytes)");
    }
  }

  private static int readU16(byte[] payload, int pos) {
    requireBytes(payload, pos, 2);
    return (payload[pos] & 0xFF) | ((payload[pos + 1] & 0xFF) << 8);
  }

  private static int readI32(byte[] payload, int pos) {
    requireBytes(payload, pos, 4);
    return (payload[pos] & 0xFF)
        | ((payload[pos + 1] & 0xFF) << 8)
        | ((payload[pos + 2] & 0xFF) << 16)
        | ((payload[pos + 3] & 0xFF) << 24);
  }

  private static long readI64(byte[] payload, int pos) {
    requireBytes(payload, pos, 8);
    long value = 0L;
    for (int index = 7; index >= 0; index--) {
      value = (value << 8) | ((long) payload[pos + index] & 0xFFL);
    }
    return value;
  }

  private static boolean readBoolStrict(byte[] payload, int pos) {
    requireBytes(payload, pos, 1);
    int value = payload[pos] & 0xFF;
    if (value > 1) {
      throw new IllegalArgumentException("Invalid native bool byte at offset " + pos + ": " + value);
    }
    return value == 1;
  }

  private static int expectTag(byte[] payload, int pos, int expectedTag, String label) {
    int actual = readU16(payload, pos);
    if (actual != expectedTag) {
      throw new IllegalArgumentException(
          "Unexpected " + label + " tag: expected " + expectedTag + ", got " + actual);
    }
    return pos + 2;
  }

  private static int readEmptyContainer(byte[] payload, int pos, int fieldTag, String label) {
    pos = expectTag(payload, pos, fieldTag, label);
    pos = expectTag(payload, pos, TAG_ARRAY, label + " array");
    int count = readI32(payload, pos);
    if (count != 0) {
      throw new IllegalArgumentException("Unsupported non-zero " + label + " count: " + count);
    }
    return pos + 4;
  }

  private static int readWstrStrict(byte[] payload, int pos, CashProductCodec.StrSink strSink) {
    int codeUnits = readU16(payload, pos);
    if (codeUnits < 1 || codeUnits > 32767) {
      throw new IllegalArgumentException("Invalid native wstring size: " + codeUnits);
    }
    int byteLen = codeUnits * 2;
    int dataStart = pos + 2;
    requireBytes(payload, dataStart, byteLen);
    int nulPos = dataStart + byteLen - 2;
    if (payload[nulPos] != 0 || payload[nulPos + 1] != 0) {
      throw new IllegalArgumentException("Unterminated native wstring at offset " + pos);
    }
    String text = new String(payload, dataStart, byteLen - 2, StandardCharsets.UTF_16LE);
    if (text.indexOf('\u0000') >= 0) {
      throw new IllegalArgumentException("Embedded NUL in native wstring at offset " + pos);
    }
    strSink.set(text);
    return dataStart + byteLen;
  }

  public static void writeElement(
      ByteArrayOutputStream payloadStream, CashProductCodec.Element element) {
    if (payloadStream == null) {
      throw new IllegalArgumentException("payloadStream must not be null");
    }
    validateElement(element);
    u16(payloadStream, 39297);
    i32(payloadStream, (int) element.oidProduct);
    wstr(payloadStream, element.productId);
    wstr(payloadStream, element.productName);
    i32(payloadStream, element.count);
    i32(payloadStream, element.usableClass);
    i32(payloadStream, element.price);
    i32(payloadStream, element.discountPrice);
    i32(payloadStream, element.category);
    u16(payloadStream, 135);
    u16(payloadStream, 14652);
    i32(payloadStream, element.packageCount);
    u16(payloadStream, 1308);
    u16(payloadStream, 14652);
    i32(payloadStream, element.relationCount);
    i32(payloadStream, element.expireProduct);
    i32(payloadStream, element.kpointLimit);
    i32(payloadStream, element.accountMaxQuantity);
    i32(payloadStream, element.purchaseInterval);
    u16(payloadStream, TAG_SALE_PERIOD);
    u16(payloadStream, TAG_APPLE_DATETIME);
    long identifier = element.salePeriodMicros;

    for (int index = 0; index < 8; index++) {
      payloadStream.write((int) (identifier >>> 8 * index & 255L));
    }

    b(payloadStream, element.refundable);
    b(payloadStream, element.presentable);
    b(payloadStream, element.cashUsable);
    b(payloadStream, element.kpointUsable);
    b(payloadStream, element.mileageUsable);
    b(payloadStream, element.goldUsable);
    b(payloadStream, element.relationSortDesc);
    i32(payloadStream, element.productType);
    i32(payloadStream, element.productTag);
    i32(payloadStream, element.limitProductCount);
    i32(payloadStream, element.soldCount);
    i32(payloadStream, element.orderCategory);
    wstr(payloadStream, element.limitWeek);
    wstr(payloadStream, element.limitTime);
    b(payloadStream, element.buyableVip);
  }

  public static void writeProductList(
      ByteArrayOutputStream payloadStream, List<CashProductCodec.Element> elementList) {
    if (payloadStream == null) {
      throw new IllegalArgumentException("payloadStream must not be null");
    }
    int size = elementList == null ? 0 : elementList.size();
    if (size > MAX_PRODUCT_LIST_SIZE) {
      throw new IllegalArgumentException(
          "elementList size out of range [0, " + MAX_PRODUCT_LIST_SIZE + "]: " + size);
    }
    if (elementList != null) {
      for (int index = 0; index < size; index++) {
        validateElement(elementList.get(index));
      }
    }
    u16(payloadStream, 7344);
    u16(payloadStream, 14652);
    i32(payloadStream, size);
    if (elementList != null) {
      for (int index = 0; index < size; index++) {
        u16(payloadStream, hash16("item_" + index));
        writeElement(payloadStream, elementList.get(index));
      }
    }
  }

  private static void validateElement(CashProductCodec.Element element) {
    if (element == null) {
      throw new IllegalArgumentException("element must not be null");
    }
    if (element.oidProduct < 0L || element.oidProduct > 0xFFFFFFFFL) {
      throw new IllegalArgumentException(
          "oidProduct out of u32 range [0, 4294967295]: " + element.oidProduct);
    }
    if (element.count < 1) {
      throw new IllegalArgumentException("count must be >= 1: " + element.count);
    }
    requireNonNegative("price", element.price);
    if (element.discountPrice < 0 || element.discountPrice > element.price) {
      throw new IllegalArgumentException(
          "discountPrice out of range [0, " + element.price + "]: " + element.discountPrice);
    }
    requireNonNegative("expireProduct", element.expireProduct);
    requireNonNegative("kpointLimit", element.kpointLimit);
    requireNonNegative("accountMaxQuantity", element.accountMaxQuantity);
    requireNonNegative("purchaseInterval", element.purchaseInterval);
    requireNonNegative("limitProductCount", element.limitProductCount);
    requireNonNegative("soldCount", element.soldCount);
    if (element.packageCount != 0) {
      throw new IllegalArgumentException("packageCount must be 0: " + element.packageCount);
    }
    if (element.relationCount != 0) {
      throw new IllegalArgumentException("relationCount must be 0: " + element.relationCount);
    }
    validateWstr("productId", element.productId);
    validateWstr("productName", element.productName);
    validateWstr("limitWeek", element.limitWeek);
    validateWstr("limitTime", element.limitTime);
  }

  private static void validateWstr(String fieldName, String value) {
    if (value == null) {
      return;
    }
    if (value.indexOf('\u0000') >= 0) {
      throw new IllegalArgumentException("Embedded NUL in " + fieldName);
    }
    if (value.length() > 32766) {
      throw new IllegalArgumentException(
          fieldName + " length exceeds 32766 code units: " + value.length());
    }
  }

  private static void requireNonNegative(String fieldName, int value) {
    if (value < 0) {
      throw new IllegalArgumentException(fieldName + " must be >= 0: " + value);
    }
  }

  public static byte[] productList(
      int productListIndex,
      List<CashProductCodec.Element> elementList,
      String productListKey,
      int inputProductListIndex) {
    requireNonNegative("totalCount", inputProductListIndex);
    ByteArrayOutputStream payloadStream = new ByteArrayOutputStream(256);
    i32(payloadStream, productListIndex);
    writeProductList(payloadStream, elementList);
    wstr(payloadStream, productListKey);
    i32(payloadStream, inputProductListIndex);
    return payloadStream.toByteArray();
  }

  public static byte[] newProductList(
      int newProductListIndex,
      List<CashProductCodec.Element> elementList,
      int inputNewProductListIndex) {
    requireNonNegative("totalCount", inputNewProductListIndex);
    ByteArrayOutputStream payloadStream = new ByteArrayOutputStream(256);
    i32(payloadStream, newProductListIndex);
    writeProductList(payloadStream, elementList);
    i32(payloadStream, inputNewProductListIndex);
    return payloadStream.toByteArray();
  }

  public static long salePeriodFromDb(String basePeriod, String overridePeriod) {
    String period = overridePeriod;
    if (period == null || period.isBlank()) {
      period = basePeriod;
    }
    if (period == null || period.isBlank()) {
      return SALE_PERIOD_NONE;
    }
    String value = period.trim();
    try {
      var end = value.length() == 10
          ? LocalDate.parse(value).atStartOfDay()
          : LocalDateTime.parse(value, SALE_TIME);
      return ChronoUnit.MICROS.between(FeatureConfig.MEMBERSHIP_EPOCH, end);
    } catch (DateTimeParseException malformed) {
      LOG.warn("Malformed catalog sale period, using the existing no-period marker");
      return SALE_PERIOD_NONE;
    }
  }

  private static void u16(ByteArrayOutputStream payloadStream, int u16Index) {
    payloadStream.write(u16Index & 0xFF);
    payloadStream.write(u16Index >>> 8 & 0xFF);
  }

  private static void i32(ByteArrayOutputStream payloadStream, int i32Index) {
    payloadStream.write(i32Index & 0xFF);
    payloadStream.write(i32Index >>> 8 & 0xFF);
    payloadStream.write(i32Index >>> 16 & 0xFF);
    payloadStream.write(i32Index >>> 24 & 0xFF);
  }

  private static void b(ByteArrayOutputStream payloadStream, boolean enabled) {
    payloadStream.write(enabled ? 1 : 0);
  }

  private static void wstr(ByteArrayOutputStream payloadStream, String wstrKey) {
    if (wstrKey == null) {
      wstrKey = "";
    }
    validateWstr("native wstring", wstrKey);

    String text = wstrKey + "\u0000";
    byte[] payload = text.getBytes(StandardCharsets.UTF_16LE);
    u16(payloadStream, text.length());
    payloadStream.write(payload, 0, payload.length);
  }

  public static void main(String[] arguments) throws Exception {
    GameBatch.Frame frame = GameBatch.byIdx(7);
    if (frame == null) {
      System.out.println("SKIP: \u5e27\u5e93 #7 \u7f3a\u5931");
    } else {
      byte[] body = frame.body();
      byte flag = 10;
      int[] numbers = new int[1];
      CashProductCodec.Element element = decode(body, flag, numbers);
      System.out.println("decoded \u5143\u7d20\u957f\u5ea6=" + numbers[0] + "B");
      ByteArrayOutputStream payloadStream = new ByteArrayOutputStream(256);
      writeElement(payloadStream, element);
      byte[] toByteArray = payloadStream.toByteArray();
      int number = 0;

      for (int index = flag + 4; index + 1 < body.length; index++) {
        if ((body[index] & 255) == 99 && (body[index + 1] & 255) == 83) {
          number = index - flag;
          break;
        }
      }

      if (number <= 0) {
        number = 162 - flag;
      }

      int currentNumber = -1;

      for (int currentIndex = 0;
          currentIndex < number && currentIndex < toByteArray.length;
          currentIndex++) {
        if (body[flag + currentIndex] != toByteArray[currentIndex]) {
          currentNumber = currentIndex;
          break;
        }
      }

      System.out.println("mine=" + toByteArray.length + "B  ref \u524d\u7f00=" + number + "B");
      if (currentNumber < 0) {
        System.out.println(
            "PASS: \u524d "
                + number
                + " \u5b57\u8282\u4e0e\u5b98\u65b9 #7 \u9010\u5b57\u8282\u4e00\u81f4");
      } else {
        System.out.println(
            "FAIL: \u9996\u4e2a\u4e0d\u4e00\u81f4\u5728\u5143\u7d20\u504f\u79fb 0x"
                + Integer.toHexString(currentNumber));
        StringBuilder textBuilder = new StringBuilder();
        StringBuilder currentTextBuilder = new StringBuilder();

        for (int localIndex = Math.max(0, currentNumber - 8);
            localIndex < currentNumber + 8 && localIndex < Math.min(number, toByteArray.length);
            localIndex++) {
          textBuilder.append(String.format("%02x ", body[flag + localIndex] & 255));
          currentTextBuilder.append(String.format("%02x ", toByteArray[localIndex] & 255));
        }

        System.out.println("  ref : " + textBuilder);
        System.out.println("  mine: " + currentTextBuilder);
      }
    }
  }

  public static final class Element {
    public long oidProduct;
    public String productId = "";
    public String productName = "";
    public int count = 1;
    public int usableClass;
    public int price = 1;
    public int discountPrice;
    public int category = 101;
    public int packageCount;
    public int relationCount;
    public int expireProduct;
    public int kpointLimit;
    public int accountMaxQuantity;
    public int purchaseInterval;
    public boolean refundable;
    public boolean presentable;
    public boolean cashUsable = true;
    public boolean kpointUsable = true;
    public boolean mileageUsable;
    public boolean goldUsable;
    public boolean relationSortDesc;
    public int productType;
    public int productTag;
    public int limitProductCount;
    public int soldCount;
    public int orderCategory;
    public String limitWeek = "";
    public String limitTime = "";
    public boolean buyableVip;
    public long salePeriodMicros;

    public Element() {}
  }

  private interface StrSink {
    void set(String setKey);
  }
}
