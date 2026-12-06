package org.jfzr.feature;

import java.io.ByteArrayOutputStream;
import java.nio.charset.StandardCharsets;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.temporal.ChronoUnit;
import java.util.List;
import org.jfzr.protocol.CashProductCodec;

public final class FeaturePackets {
  public static final int OP_CASH_INFO = 61256;
  public static final int OP_PRODUCT_LIST = 64256;
  public static final int TAG_PRODUCT_LIST = 7344;
  public static final int TAG_ARRAY = 14652;
  public static final int OP_MEMBERSHIP = 17975;
  public static final int OP_STORAGE_LIST = 14931;
  public static final int OP_PURCHASE_RESULT = 1425;
  public static final int OP_MOVE_TO_INVENTORY_RESULT = 35415;
  public static final int TAG_BLOCK_EXPIRATION = 38047;
  public static final int TAG_PURCHASE_LIST = 17825;
  public static final int TAG_PURCHASED_CASH_PRODUCT = 55156;
  public static final int TAG_CASH_PACKAGE_PRODUCT = 3161;
  public static final int TAG_PURCHASE_DATE_TIME = 58207;
  public static final int TAG_SERVER_DATE_TIME = 17281;
  public static final int TAG_PACKAGE_LIST = 135;
  public static final int TAG_GRADE = CashProductCodec.hash16("Grade");

  private FeaturePackets() {
  }

  public static byte[] emptyProductList() {
    ByteArrayOutputStream var0 = new ByteArrayOutputStream(8);
    writeU16(var0, 7344);
    writeU16(var0, 14652);
    writeU32(var0, 0);
    return var0.toByteArray();
  }

  public static LocalDateTime parseExpire(String var0) {
    if (var0 == null) {
      return null;
    } else {
      String var1 = var0.trim().replace(' ', 'T');
      if (var1.length() >= 19) {
        return LocalDateTime.parse(var1.substring(0, 19));
      } else if (var1.length() >= 16) {
        return LocalDateTime.parse(var1.substring(0, 16) + ":00");
      } else {
        return var1.length() >= 10 ? LocalDate.parse(var1.substring(0, 10)).atStartOfDay() : null;
      }
    }
  }

  public static byte[] membership(int var0, boolean var1, LocalDateTime var2) {
    ByteArrayOutputStream var3 = new ByteArrayOutputStream(24);
    writeU32(var3, var0);
    var3.write(var1 ? 1 : 0);
    writeU16(var3, 20336);
    LocalDateTime var4 = var2 == null ? LocalDateTime.of(1400, 1, 1, 0, 0) : var2;
    long var5 = ChronoUnit.MICROS.between(FeatureConfig.MEMBERSHIP_EPOCH, var4);
    writeU16(var3, 8);

    for (int var7 = 0; var7 < 8; var7++) {
      var3.write((int)(var5 >>> 8 * var7 & 255L));
    }

    return var3.toByteArray();
  }

  private static void writeU16(ByteArrayOutputStream var0, int var1) {
    var0.write(var1 & 0xFF);
    var0.write(var1 >>> 8 & 0xFF);
  }

  public static byte[] storageList(int var0, LocalDateTime var1) {
    ByteArrayOutputStream var2 = new ByteArrayOutputStream(128);
    writeU32(var2, var0);
    var2.write(0);
    writeU32(var2, 0);
    writeU16(var2, 17825);
    writeU16(var2, 14652);
    writeU32(var2, 0);

    for (int var3 = 0; var3 < 8; var3++) {
      var2.write(0);
    }

    writeU16(var2, 17281);
    writeU16(var2, 8);
    LocalDateTime var7 = var1 == null ? LocalDateTime.now() : var1;
    long var4 = ChronoUnit.MICROS.between(FeatureConfig.MEMBERSHIP_EPOCH, var7);

    for (int var6 = 0; var6 < 8; var6++) {
      var2.write((int)(var4 >>> 8 * var6 & 255L));
    }

    for (int var8 = 0; var8 < 64; var8++) {
      var2.write(0);
    }

    return var2.toByteArray();
  }

  public static byte[] storageListFull(int var0, boolean var1, int var2, int var3, int var4, List<FeaturePackets.PurchaseEntry> var5, long var6) {
    ByteArrayOutputStream var8 = new ByteArrayOutputStream(256);
    writeU32(var8, var0);
    var8.write(var1 ? 1 : 0);
    writeU32(var8, var2);
    int var9 = var5 == null ? 0 : var5.size();
    writeU16(var8, 17825);
    writeU16(var8, 14652);
    writeU32(var8, var9);

    for (int var10 = 0; var10 < var9; var10++) {
      FeaturePackets.PurchaseEntry var11 = (FeaturePackets.PurchaseEntry)var5.get(var10);
      writeU16(var8, CashProductCodec.hash16("item_" + var10));
      writeU16(var8, 55156);
      writeU32(var8, (int)var11.oidProduct);
      writeU64(var8, var11.orderNumber);
      storageWstr(var8, var11.productId);
      storageWstr(var8, var11.productName);
      writeU32(var8, var11.count);
      writeU32(var8, var11.price);
      writeU16(var8, 135);
      writeU16(var8, 14652);
      writeU32(var8, 0);
      writeU32(var8, var11.expireProduct);
      writeU32(var8, var11.usedCash);
      storageDateTime(var8, 58207, var11.purchaseMicros);
      var8.write(var11.isPresent ? 1 : 0);
    }

    writeU32(var8, var3);
    writeU32(var8, var4);
    storageDateTime(var8, 17281, var6);
    return var8.toByteArray();
  }

  private static void storageWstr(ByteArrayOutputStream var0, String var1) {
    String var2 = var1 == null ? "" : var1;
    if (var2.indexOf(0) < 0 && var2.length() < 65535) {
      writeU16(var0, var2.length() + 1);
      var0.writeBytes(var2.getBytes(StandardCharsets.UTF_16LE));
      writeU16(var0, 0);
    } else {
      throw new IllegalArgumentException("Invalid storage string");
    }
  }

  private static void storageDateTime(ByteArrayOutputStream var0, int var1, long var2) {
    writeU16(var0, var1);
    writeU16(var0, CashProductCodec.TAG_APPLE_DATETIME);
    writeU64(var0, var2);
  }

  private static void writeU64(ByteArrayOutputStream var0, long var1) {
    for (int var3 = 0; var3 < 8; var3++) {
      var0.write((int)(var1 >>> 8 * var3 & 255L));
    }
  }

  public static byte[] moveToInventoryResult(int var0, long var1) {
    ByteArrayOutputStream var3 = new ByteArrayOutputStream(16);
    writeU32(var3, var0);
    writeU16(var3, 38047);
    writeU16(var3, CashProductCodec.TAG_APPLE_DATETIME);
    writeU64(var3, var1);
    return var3.toByteArray();
  }

  public static byte[] purchaseResult(int var0, int var1, boolean var2, long var3) {
    ByteArrayOutputStream var5 = new ByteArrayOutputStream(24);
    writeU32(var5, var0);
    writeU32(var5, var1);
    var5.write(var2 ? 1 : 0);
    writeU16(var5, 38047);
    writeU16(var5, 8);

    for (int var6 = 0; var6 < 8; var6++) {
      var5.write((int)(var3 >>> 8 * var6 & 255L));
    }

    return var5.toByteArray();
  }

  public static byte[] cashInfo(int var0) {
    return cashInfo(var0, 0);
  }

  public static byte[] cashInfo(int var0, int var1) {
    ByteArrayOutputStream var2 = new ByteArrayOutputStream(12);
    writeU32(var2, 0);
    writeU32(var2, Math.max(0, var1));
    writeU32(var2, Math.max(0, var0));
    return var2.toByteArray();
  }

  private static void writeU32(ByteArrayOutputStream var0, int var1) {
    var0.write(var1 & 0xFF);
    var0.write(var1 >>> 8 & 0xFF);
    var0.write(var1 >>> 16 & 0xFF);
    var0.write(var1 >>> 24 & 0xFF);
  }

  public static final class PurchaseEntry {
    public long oidProduct;
    public long orderNumber;
    public String productId = "";
    public String productName = "";
    public int count = 1;
    public int price;
    public int expireProduct;
    public int usedCash;
    public long purchaseMicros;
    public boolean isPresent;
    public long pkgOidProduct;
    public String pkgProductId = "";
    public String pkgProductName = "";
    public String pkgGrade = "";
    public int pkgExpireProduct;
    public int pkgCount = 1;

    public PurchaseEntry() {
    }
  }
}
