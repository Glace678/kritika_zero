// 【模块职责】仅为已核验的原始回归表投影出可读 XML，绝不回写源文件。
// 【上游入口与下游输出】ReturneeWishlistService 传入原字节；未知版本透明传给正常 XML 解析器。
// 【线程模型与不变量】无共享状态；仅修正已知摘要的注释前一个 UTF-16LE 字符，保留全部数据。
// 【安全修改指南】不得全局替换相似文本；未知坏 XML 必须失败，合法 CDATA 不得改动。
package org.jfzr.feature.zenith;

import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HexFormat;

final class ReturneeStockXml {
  private static final String OWNER_SNAPSHOT =
      "d519d66947ce1ca19c3a9523f25ecf91cf205cec0ec7f6e74a927f87b5e755b2";
  private static final int ORIGINAL_SIZE = 28536;
  private static final int EXTRA_OPEN_ANGLE = 12910;

  private ReturneeStockXml() {}

  static byte[] forParser(byte[] source) throws NoSuchAlgorithmException {
    if (source == null || source.length != ORIGINAL_SIZE) {
      return source;
    }
    String hash = HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(source));
    if (!OWNER_SNAPSHOT.equals(hash)) {
      return source;
    }
    byte[] result = new byte[source.length - 2];
    System.arraycopy(source, 0, result, 0, EXTRA_OPEN_ANGLE);
    System.arraycopy(source, EXTRA_OPEN_ANGLE + 2, result, EXTRA_OPEN_ANGLE, result.length - EXTRA_OPEN_ANGLE);
    return result;
  }
}
