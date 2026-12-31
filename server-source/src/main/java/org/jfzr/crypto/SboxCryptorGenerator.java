// 【模块职责】离线构造和核验自有转换器使用的表结构。
// 【上游入口与下游输出】供本地工具入口生成转换资料并检查其内部一致性。
// 【线程模型与不变量】离线生成过程与监听服务分离；同样输入应可重复核验。
// 【安全修改指南（供人类与轻量 AI 阅读）】调整数据布局后仅复验自有生成夹具的一致性。
package org.jfzr.crypto;

import java.util.Arrays;

public final class SboxCryptorGenerator {
  public static final int SEED = 20;
  public static final int MULT = 73;
  public static final int XOR = 21;
  public static final int TABLE_BYTES = 65536;

  private SboxCryptorGenerator() {}

  public static byte[] generateEncodeTable() {
    byte[] buffer = new byte[65536];
    byte[] currentBuffer = new byte[65536];
    generate(buffer, currentBuffer);
    return buffer;
  }

  public static byte[] generateDecodeTable() {
    byte[] buffer = new byte[65536];
    byte[] currentBuffer = new byte[65536];
    generate(buffer, currentBuffer);
    return currentBuffer;
  }

  private static void generate(byte[] payload, byte[] inputPayload) {
    for (int index = 0; index < 256; index++) {
      int number = index * 73 & 0xFF ^ 21;
      int currentNumber = number * 73 & 0xFF ^ 21;

      for (int currentIndex = 0; currentIndex < 256; currentIndex++) {
        int localNumber = currentIndex * 73 & 0xFF ^ 21;
        int number2 = (localNumber + currentNumber ^ 20) & 0xFF;
        payload[number * 256 + currentIndex] = (byte) number2;
        inputPayload[number * 256 + number2] = (byte) currentIndex;
      }
    }
  }

  static void validateLoadedTable(byte[] table, boolean encode, String sourceName) {
    if (table == null || table.length != TABLE_BYTES) {
      int actual = table == null ? -1 : table.length;
      throw new IllegalStateException(
          sourceName + " \u5e94\u4e3a 65536 \u5b57\u8282\uff0c\u5b9e\u9645 " + actual);
    }
    if (isAllZero(table)) {
      throw new IllegalStateException(sourceName + " \u4e3a\u5168\u96f6\u9000\u5316\u7f6e\u6362\u8868");
    }
    validateBijection(table, sourceName);
    byte[] expected = encode ? generateEncodeTable() : generateDecodeTable();
    String kind = encode ? "ENC" : "DEC";
    if (!Arrays.equals(expected, table)) {
      throw new IllegalStateException(
          "spec \u516c\u5f0f\u751f\u6210\u7684 " + kind + " \u8868\u4e0e " + sourceName + " \u4e0d\u4e00\u81f4");
    }
  }

  private static boolean isAllZero(byte[] table) {
    for (byte value : table) {
      if (value != 0) {
        return false;
      }
    }
    return true;
  }

  private static void validateBijection(byte[] table, String sourceName) {
    for (int row = 0; row < 256; row++) {
      boolean[] seen = new boolean[256];
      int base = row * 256;
      for (int col = 0; col < 256; col++) {
        int value = table[base + col] & 0xFF;
        if (seen[value]) {
          throw new IllegalStateException(
              sourceName
                  + " \u7b2c "
                  + row
                  + " \u884c\u5b58\u5728\u91cd\u590d\u6620\u5c04\u503c "
                  + value
                  + "\uff0c\u4e0d\u6ee1\u8db3\u53cc\u5c04\u8981\u6c42");
        }
        seen[value] = true;
      }
    }
  }

  public static void verify() {
    validateLoadedTable(SboxCryptor.encodeTable(), true, "sbox_encode.bin");
    validateLoadedTable(SboxCryptor.decodeTable(), false, "sbox_decode.bin");
  }
}
