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

  public static void verify() {
    byte[] currentGenerateEncodeTable = generateEncodeTable();
    byte[] currentGenerateDecodeTable = generateDecodeTable();
    byte[] encodeTable = SboxCryptor.encodeTable();
    byte[] decodeTable = SboxCryptor.decodeTable();
    if (!Arrays.equals(currentGenerateEncodeTable, encodeTable)) {
      throw new IllegalStateException(
          "spec \u516c\u5f0f\u751f\u6210\u7684 ENC \u8868\u4e0e sbox_encode.bin \u4e0d\u4e00\u81f4");
    } else if (!Arrays.equals(currentGenerateDecodeTable, decodeTable)) {
      throw new IllegalStateException(
          "spec \u516c\u5f0f\u751f\u6210\u7684 DEC \u8868\u4e0e sbox_decode.bin \u4e0d\u4e00\u81f4");
    }
  }
}
