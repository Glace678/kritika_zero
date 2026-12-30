// 【模块职责】用自造商城条目核对普通编解码字段、偏移及数值范围。
// 【上下游】调用现役 CashProductCodec；不读取原游戏流量或账户。
// 【不变量】价格/标志/计数/UTF16 与消费字节数旧新一致。
// 【修改指南】变更字段编码必须运行此独立真实 JDK 回归。
package org.jfzr.protocol;

import java.io.ByteArrayOutputStream;
import java.security.MessageDigest;
import java.util.Arrays;
import java.util.HexFormat;

public final class CashProductDecodeRegression {
  private CashProductDecodeRegression() {}

  public static void main(String[] args) throws Exception {
    var digest = MessageDigest.getInstance("SHA-256");
    for (int i = 0; i < 128; i++) {
      var item = fixture(i);
      var encoded = new ByteArrayOutputStream();
      CashProductCodec.writeElement(encoded, item);
      byte[] bytes = encoded.toByteArray();
      byte[] prefixed = new byte[bytes.length + 5];
      System.arraycopy(bytes, 0, prefixed, 3, bytes.length);
      int[] consumed = new int[1];
      var decoded = CashProductCodec.decode(prefixed, 3, consumed);
      if (consumed[0] != bytes.length || decoded.oidProduct != (item.oidProduct & 0xffffffffL)
          || decoded.packageCount != 0 || decoded.relationCount != 0) {
        throw new AssertionError("product framing or unsigned identity");
      }
      // Decoder intentionally leaves the list descriptor counts to its container reader.
      decoded.packageCount = item.packageCount;
      decoded.relationCount = item.relationCount;
      var roundtrip = new ByteArrayOutputStream();
      CashProductCodec.writeElement(roundtrip, decoded);
      if (!Arrays.equals(bytes, roundtrip.toByteArray())) {
        throw new AssertionError("product exact bytes " + i);
      }
      digest.update(bytes);
    }
    System.out.println("OWNED_CASH_128_EXACT " + HexFormat.of().formatHex(digest.digest()));
  }

  private static CashProductCodec.Element fixture(int i) {
    var item = new CashProductCodec.Element();
    item.oidProduct = 0x80ff0000L + i;
    item.productId = "Owned商品" + i;
    item.productName = i % 2 == 0 ? "普通礼包" + i : "";
    item.count = i;
    item.usableClass = -i;
    item.price = i * 9876;
    item.discountPrice = i;
    item.category = 101 + i;
    item.packageCount = i % 8;
    item.relationCount = i % 3;
    item.expireProduct = Integer.MAX_VALUE - i;
    item.kpointLimit = -i;
    item.accountMaxQuantity = i * 2;
    item.purchaseInterval = i * 3;
    item.salePeriodMicros = Long.MIN_VALUE + (1L << (i % 63));
    item.refundable = (i & 1) != 0;
    item.presentable = (i & 2) != 0;
    item.cashUsable = (i & 4) != 0;
    item.kpointUsable = (i & 8) != 0;
    item.mileageUsable = (i & 16) != 0;
    item.goldUsable = (i & 32) != 0;
    item.relationSortDesc = (i & 64) != 0;
    item.productType = i * 11;
    item.productTag = -i * 13;
    item.limitProductCount = i * 17;
    item.soldCount = i * 5;
    item.orderCategory = 12 + i;
    item.limitWeek = i % 4 == 0 ? "周一" : "";
    item.limitTime = "10:00:" + (i % 60);
    item.buyableVip = (i & 3) != 0;
    return item;
  }
}
