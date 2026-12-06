package org.jfzr.protocol;

import java.io.ByteArrayOutputStream;
import java.nio.charset.StandardCharsets;
import java.time.LocalDateTime;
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

  public CashProductCodec() {
  }

  public static int hash16(String var0) {
    int var1 = 0;

    for (int var2 = 0; var2 < var0.length(); var2++) {
      var1 = (var0.charAt(var2) % 31 + var1 * 31) % 64000000;
    }

    return var1 & 65535;
  }

  public static CashProductCodec.Element decode(byte[] var0, int var1, int[] var2) {
    CashProductCodec.Element var3 = new CashProductCodec.Element();
    int var4 = var1 + 2;
    var3.oidProduct = (long)i32r(var0, var4) & 4294967295L;
    var4 += 4;
    var4 = str(var0, var4, var1x -> var3.productId = var1x);
    var4 = str(var0, var4, var1x -> var3.productName = var1x);
    var3.count = i32r(var0, var4);
    var4 += 4;
    var3.usableClass = i32r(var0, var4);
    var4 += 4;
    var3.price = i32r(var0, var4);
    var4 += 4;
    var3.discountPrice = i32r(var0, var4);
    var4 += 4;
    var3.category = i32r(var0, var4);
    var4 += 4;
    var4 += 8;
    var4 += 8;
    var3.expireProduct = i32r(var0, var4);
    var4 += 4;
    var3.kpointLimit = i32r(var0, var4);
    var4 += 4;
    var3.accountMaxQuantity = i32r(var0, var4);
    var4 += 4;
    var3.purchaseInterval = i32r(var0, var4);
    var4 += 4;
    var4 += 2;
    var4 += 2;
    long var5 = 0L;

    for (int var7 = 7; var7 >= 0; var7--) {
      var5 = var5 << 8 | (long)var0[var4 + var7] & 255L;
    }

    var3.salePeriodMicros = var5;
    var4 += 8;
    var3.refundable = var0[var4++] != 0;
    var3.presentable = var0[var4++] != 0;
    var3.cashUsable = var0[var4++] != 0;
    var3.kpointUsable = var0[var4++] != 0;
    var3.mileageUsable = var0[var4++] != 0;
    var3.goldUsable = var0[var4++] != 0;
    var3.relationSortDesc = var0[var4++] != 0;
    var3.productType = i32r(var0, var4);
    var4 += 4;
    var3.productTag = i32r(var0, var4);
    var4 += 4;
    var3.limitProductCount = i32r(var0, var4);
    var4 += 4;
    var3.soldCount = i32r(var0, var4);
    var4 += 4;
    var3.orderCategory = i32r(var0, var4);
    var4 += 4;
    var4 = str(var0, var4, var1x -> var3.limitWeek = var1x);
    var4 = str(var0, var4, var1x -> var3.limitTime = var1x);
    var3.buyableVip = var0[var4++] != 0;
    if (var2 != null) {
      var2[0] = var4 - var1;
    }

    return var3;
  }

  private static int i32r(byte[] var0, int var1) {
    return var0[var1] & 0xFF | (var0[var1 + 1] & 0xFF) << 8 | (var0[var1 + 2] & 0xFF) << 16 | (var0[var1 + 3] & 0xFF) << 24;
  }

  private static int str(byte[] var0, int var1, CashProductCodec.StrSink var2) {
    int var3 = var0[var1] & 255 | (var0[var1 + 1] & 255) << 8;
    String var4 = new String(var0, var1 + 2, var3 * 2, StandardCharsets.UTF_16LE);
    var2.set(var4.replace("\u0000", ""));
    return var1 + 2 + var3 * 2;
  }

  public static void writeElement(ByteArrayOutputStream var0, CashProductCodec.Element var1) {
    u16(var0, 39297);
    i32(var0, (int)var1.oidProduct);
    wstr(var0, var1.productId);
    wstr(var0, var1.productName);
    i32(var0, var1.count);
    i32(var0, var1.usableClass);
    i32(var0, var1.price);
    i32(var0, var1.discountPrice);
    i32(var0, var1.category);
    u16(var0, 135);
    u16(var0, 14652);
    i32(var0, var1.packageCount);
    u16(var0, 1308);
    u16(var0, 14652);
    i32(var0, var1.relationCount);
    i32(var0, var1.expireProduct);
    i32(var0, var1.kpointLimit);
    i32(var0, var1.accountMaxQuantity);
    i32(var0, var1.purchaseInterval);
    u16(var0, TAG_SALE_PERIOD);
    u16(var0, TAG_APPLE_DATETIME);
    long var2 = var1.salePeriodMicros;

    for (int var4 = 0; var4 < 8; var4++) {
      var0.write((int)(var2 >>> 8 * var4 & 255L));
    }

    b(var0, var1.refundable);
    b(var0, var1.presentable);
    b(var0, var1.cashUsable);
    b(var0, var1.kpointUsable);
    b(var0, var1.mileageUsable);
    b(var0, var1.goldUsable);
    b(var0, var1.relationSortDesc);
    i32(var0, var1.productType);
    i32(var0, var1.productTag);
    i32(var0, var1.limitProductCount);
    i32(var0, var1.soldCount);
    i32(var0, var1.orderCategory);
    wstr(var0, var1.limitWeek);
    wstr(var0, var1.limitTime);
    b(var0, var1.buyableVip);
  }

  public static void writeProductList(ByteArrayOutputStream var0, List<CashProductCodec.Element> var1) {
    u16(var0, 7344);
    u16(var0, 14652);
    i32(var0, var1 == null ? 0 : var1.size());
    if (var1 != null) {
      for (int var2 = 0; var2 < var1.size(); var2++) {
        u16(var0, hash16("item_" + var2));
        writeElement(var0, (CashProductCodec.Element)var1.get(var2));
      }
    }
  }

  public static byte[] productList(int var0, List<CashProductCodec.Element> var1, String var2, int var3) {
    ByteArrayOutputStream var4 = new ByteArrayOutputStream(256);
    i32(var4, var0);
    writeProductList(var4, var1);
    wstr(var4, var2);
    i32(var4, var3);
    return var4.toByteArray();
  }

  public static byte[] newProductList(int var0, List<CashProductCodec.Element> var1, int var2) {
    ByteArrayOutputStream var3 = new ByteArrayOutputStream(256);
    i32(var3, var0);
    writeProductList(var3, var1);
    i32(var3, var2);
    return var3.toByteArray();
  }

  public static long salePeriodFromDb(String var0, String var1) {
    String var2 = var1 != null && !var1.trim().isEmpty() ? var1.trim() : (var0 != null ? var0.trim() : "");
    if (var2.isEmpty()) {
      return 271389657600000000L;
    } else {
      LocalDateTime var3 = null;

      for (String var7 : new String[]{"yyyy-MM-dd HH:mm:ss", "yyyy-MM-dd"}) {
        try {
          var3 = LocalDateTime.parse(var2, DateTimeFormatter.ofPattern(var7));
          break;
        } catch (Exception var9) {
        }
      }

      return var3 == null ? 271389657600000000L : ChronoUnit.MICROS.between(FeatureConfig.MEMBERSHIP_EPOCH, var3);
    }
  }

  private static void u16(ByteArrayOutputStream var0, int var1) {
    var0.write(var1 & 0xFF);
    var0.write(var1 >>> 8 & 0xFF);
  }

  private static void i32(ByteArrayOutputStream var0, int var1) {
    var0.write(var1 & 0xFF);
    var0.write(var1 >>> 8 & 0xFF);
    var0.write(var1 >>> 16 & 0xFF);
    var0.write(var1 >>> 24 & 0xFF);
  }

  private static void b(ByteArrayOutputStream var0, boolean var1) {
    var0.write(var1 ? 1 : 0);
  }

  private static void wstr(ByteArrayOutputStream var0, String var1) {
    if (var1 == null) {
      var1 = "";
    }

    String var2 = var1 + "\u0000";
    byte[] var3 = var2.getBytes(StandardCharsets.UTF_16LE);
    u16(var0, var2.length());
    var0.write(var3, 0, var3.length);
  }

  public static void main(String[] var0) throws Exception {
    GameBatch.Frame var1 = GameBatch.byIdx(7);
    if (var1 == null) {
      System.out.println("SKIP: \u5e27\u5e93 #7 \u7f3a\u5931");
    } else {
      byte[] var2 = var1.body();
      byte var3 = 10;
      int[] var4 = new int[1];
      CashProductCodec.Element var5 = decode(var2, var3, var4);
      System.out.println("decoded \u5143\u7d20\u957f\u5ea6=" + var4[0] + "B");
      ByteArrayOutputStream var6 = new ByteArrayOutputStream(256);
      writeElement(var6, var5);
      byte[] var7 = var6.toByteArray();
      int var8 = 0;

      for (int var9 = var3 + 4; var9 + 1 < var2.length; var9++) {
        if ((var2[var9] & 255) == 99 && (var2[var9 + 1] & 255) == 83) {
          var8 = var9 - var3;
          break;
        }
      }

      if (var8 <= 0) {
        var8 = 162 - var3;
      }

      int var13 = -1;

      for (int var10 = 0; var10 < var8 && var10 < var7.length; var10++) {
        if (var2[var3 + var10] != var7[var10]) {
          var13 = var10;
          break;
        }
      }

      System.out.println("mine=" + var7.length + "B  ref \u524d\u7f00=" + var8 + "B");
      if (var13 < 0) {
        System.out.println("PASS: \u524d " + var8 + " \u5b57\u8282\u4e0e\u5b98\u65b9 #7 \u9010\u5b57\u8282\u4e00\u81f4");
      } else {
        System.out.println("FAIL: \u9996\u4e2a\u4e0d\u4e00\u81f4\u5728\u5143\u7d20\u504f\u79fb 0x" + Integer.toHexString(var13));
        StringBuilder var14 = new StringBuilder();
        StringBuilder var11 = new StringBuilder();

        for (int var12 = Math.max(0, var13 - 8); var12 < var13 + 8 && var12 < Math.min(var8, var7.length); var12++) {
          var14.append(String.format("%02x ", var2[var3 + var12] & 255));
          var11.append(String.format("%02x ", var7[var12] & 255));
        }

        System.out.println("  ref : " + var14);
        System.out.println("  mine: " + var11);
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

    public Element() {
    }
  }

  private interface StrSink {
    void set(String var1);
  }
}
