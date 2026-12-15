// 【模块职责】编码商店、会员及现金仓库的本地协议结构。
// 【上游入口与下游输出】FeatureHandler 组织已核实的业务数据后调用，输出二进制正文。
// 【线程模型与不变量】编解码不发货、不改钱包；过期时间与列表类型按调用所需。
// 【安全修改指南（供人类与轻量 AI 阅读）】改包字段需核对空列表、满结构及时间单位。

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

  private FeaturePackets() {}

  public static byte[] emptyProductList() {
    ByteArrayOutputStream payloadStream = new ByteArrayOutputStream(8);
    writeU16(payloadStream, 7344);
    writeU16(payloadStream, 14652);
    writeU32(payloadStream, 0);
    return payloadStream.toByteArray();
  }

  public static LocalDateTime parseExpire(String expireKey) {
    if (expireKey == null) {
      return null;
    } else {
      String text = expireKey.trim().replace(' ', 'T');
      if (text.length() >= 19) {
        return LocalDateTime.parse(text.substring(0, 19));
      } else if (text.length() >= 16) {
        return LocalDateTime.parse(text.substring(0, 16) + ":00");
      } else {
        return text.length() >= 10 ? LocalDate.parse(text.substring(0, 10)).atStartOfDay() : null;
      }
    }
  }

  public static byte[] membership(
      int membershipIndex, boolean enabled, LocalDateTime localDateTime) {
    ByteArrayOutputStream payloadStream = new ByteArrayOutputStream(24);
    writeU32(payloadStream, membershipIndex);
    payloadStream.write(enabled ? 1 : 0);
    writeU16(payloadStream, 20336);
    LocalDateTime currentLocalDateTime =
        localDateTime == null ? LocalDateTime.of(1400, 1, 1, 0, 0) : localDateTime;
    long between = ChronoUnit.MICROS.between(FeatureConfig.MEMBERSHIP_EPOCH, currentLocalDateTime);
    writeU16(payloadStream, 8);

    for (int index = 0; index < 8; index++) {
      payloadStream.write((int) (between >>> 8 * index & 255L));
    }

    return payloadStream.toByteArray();
  }

  private static void writeU16(ByteArrayOutputStream payloadStream, int offset) {
    payloadStream.write(offset & 0xFF);
    payloadStream.write(offset >>> 8 & 0xFF);
  }

  public static byte[] storageList(int storageListIndex, LocalDateTime localDateTime) {
    ByteArrayOutputStream payloadStream = new ByteArrayOutputStream(128);
    writeU32(payloadStream, storageListIndex);
    payloadStream.write(0);
    writeU32(payloadStream, 0);
    writeU16(payloadStream, 17825);
    writeU16(payloadStream, 14652);
    writeU32(payloadStream, 0);

    for (int index = 0; index < 8; index++) {
      payloadStream.write(0);
    }

    writeU16(payloadStream, 17281);
    writeU16(payloadStream, 8);
    LocalDateTime currentLocalDateTime =
        localDateTime == null ? LocalDateTime.now() : localDateTime;
    long between = ChronoUnit.MICROS.between(FeatureConfig.MEMBERSHIP_EPOCH, currentLocalDateTime);

    for (int currentIndex = 0; currentIndex < 8; currentIndex++) {
      payloadStream.write((int) (between >>> 8 * currentIndex & 255L));
    }

    for (int localIndex = 0; localIndex < 64; localIndex++) {
      payloadStream.write(0);
    }

    return payloadStream.toByteArray();
  }

  public static byte[] storageListFull(
      int storageListFullIndex,
      boolean enabled,
      int inputStorageListFullIndex,
      int localStorageListFullIndex,
      int storageListFullIndex2,
      List<FeaturePackets.PurchaseEntry> purchaseEntryList,
      long storageListFullId) {
    ByteArrayOutputStream payloadStream = new ByteArrayOutputStream(256);
    writeU32(payloadStream, storageListFullIndex);
    payloadStream.write(enabled ? 1 : 0);
    writeU32(payloadStream, inputStorageListFullIndex);
    int number = purchaseEntryList == null ? 0 : purchaseEntryList.size();
    writeU16(payloadStream, 17825);
    writeU16(payloadStream, 14652);
    writeU32(payloadStream, number);

    for (int index = 0; index < number; index++) {
      FeaturePackets.PurchaseEntry purchaseEntry =
          (FeaturePackets.PurchaseEntry) purchaseEntryList.get(index);
      writeU16(payloadStream, CashProductCodec.hash16("item_" + index));
      writeU16(payloadStream, 55156);
      writeU32(payloadStream, (int) purchaseEntry.oidProduct);
      writeU64(payloadStream, purchaseEntry.orderNumber);
      storageWstr(payloadStream, purchaseEntry.productId);
      storageWstr(payloadStream, purchaseEntry.productName);
      writeU32(payloadStream, purchaseEntry.count);
      writeU32(payloadStream, purchaseEntry.price);
      writeU16(payloadStream, 135);
      writeU16(payloadStream, 14652);
      writeU32(payloadStream, 0);
      writeU32(payloadStream, purchaseEntry.expireProduct);
      writeU32(payloadStream, purchaseEntry.usedCash);
      storageDateTime(payloadStream, 58207, purchaseEntry.purchaseMicros);
      payloadStream.write(purchaseEntry.isPresent ? 1 : 0);
    }

    writeU32(payloadStream, localStorageListFullIndex);
    writeU32(payloadStream, storageListFullIndex2);
    storageDateTime(payloadStream, 17281, storageListFullId);
    return payloadStream.toByteArray();
  }

  private static void storageWstr(ByteArrayOutputStream payloadStream, String storageWstrKey) {
    String text = storageWstrKey == null ? "" : storageWstrKey;
    if (text.indexOf(0) < 0 && text.length() < 65535) {
      writeU16(payloadStream, text.length() + 1);
      payloadStream.writeBytes(text.getBytes(StandardCharsets.UTF_16LE));
      writeU16(payloadStream, 0);
    } else {
      throw new IllegalArgumentException("Invalid storage string");
    }
  }

  private static void storageDateTime(
      ByteArrayOutputStream payloadStream, int storageDateTimeIndex, long storageDateTimeId) {
    writeU16(payloadStream, storageDateTimeIndex);
    writeU16(payloadStream, CashProductCodec.TAG_APPLE_DATETIME);
    writeU64(payloadStream, storageDateTimeId);
  }

  private static void writeU64(ByteArrayOutputStream payloadStream, long writeU64Id) {
    for (int index = 0; index < 8; index++) {
      payloadStream.write((int) (writeU64Id >>> 8 * index & 255L));
    }
  }

  public static byte[] moveToInventoryResult(
      int moveToInventoryResultIndex, long moveToInventoryResultId) {
    ByteArrayOutputStream payloadStream = new ByteArrayOutputStream(16);
    writeU32(payloadStream, moveToInventoryResultIndex);
    writeU16(payloadStream, 38047);
    writeU16(payloadStream, CashProductCodec.TAG_APPLE_DATETIME);
    writeU64(payloadStream, moveToInventoryResultId);
    return payloadStream.toByteArray();
  }

  public static byte[] purchaseResult(
      int purchaseResultIndex,
      int inputPurchaseResultIndex,
      boolean enabled,
      long purchaseResultId) {
    ByteArrayOutputStream payloadStream = new ByteArrayOutputStream(24);
    writeU32(payloadStream, purchaseResultIndex);
    writeU32(payloadStream, inputPurchaseResultIndex);
    payloadStream.write(enabled ? 1 : 0);
    writeU16(payloadStream, 38047);
    writeU16(payloadStream, 8);

    for (int index = 0; index < 8; index++) {
      payloadStream.write((int) (purchaseResultId >>> 8 * index & 255L));
    }

    return payloadStream.toByteArray();
  }

  public static byte[] cashInfo(int cashInfoIndex) {
    return cashInfo(cashInfoIndex, 0);
  }

  public static byte[] cashInfo(int cashInfoIndex, int inputCashInfoIndex) {
    ByteArrayOutputStream payloadStream = new ByteArrayOutputStream(12);
    writeU32(payloadStream, 0);
    writeU32(payloadStream, Math.max(0, inputCashInfoIndex));
    writeU32(payloadStream, Math.max(0, cashInfoIndex));
    return payloadStream.toByteArray();
  }

  private static void writeU32(ByteArrayOutputStream payloadStream, int offset) {
    payloadStream.write(offset & 0xFF);
    payloadStream.write(offset >>> 8 & 0xFF);
    payloadStream.write(offset >>> 16 & 0xFF);
    payloadStream.write(offset >>> 24 & 0xFF);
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

    public PurchaseEntry() {}
  }
}
