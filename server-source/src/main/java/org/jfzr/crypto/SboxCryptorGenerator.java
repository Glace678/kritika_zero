package org.jfzr.crypto;

import java.util.Arrays;

public final class SboxCryptorGenerator {
  public static final int SEED = 20;
  public static final int MULT = 73;
  public static final int XOR = 21;
  public static final int TABLE_BYTES = 65536;

  private SboxCryptorGenerator() {
  }

  public static byte[] generateEncodeTable() {
    byte[] var0 = new byte[65536];
    byte[] var1 = new byte[65536];
    generate(var0, var1);
    return var0;
  }

  public static byte[] generateDecodeTable() {
    byte[] var0 = new byte[65536];
    byte[] var1 = new byte[65536];
    generate(var0, var1);
    return var1;
  }

  private static void generate(byte[] var0, byte[] var1) {
    for (int var2 = 0; var2 < 256; var2++) {
      int var3 = var2 * 73 & 0xFF ^ 21;
      int var4 = var3 * 73 & 0xFF ^ 21;

      for (int var5 = 0; var5 < 256; var5++) {
        int var6 = var5 * 73 & 0xFF ^ 21;
        int var7 = (var6 + var4 ^ 20) & 0xFF;
        var0[var3 * 256 + var5] = (byte)var7;
        var1[var3 * 256 + var7] = (byte)var5;
      }
    }
  }

  public static void verify() {
    byte[] var0 = generateEncodeTable();
    byte[] var1 = generateDecodeTable();
    byte[] var2 = SboxCryptor.encodeTable();
    byte[] var3 = SboxCryptor.decodeTable();
    if (!Arrays.equals(var0, var2)) {
      throw new IllegalStateException("spec \u516c\u5f0f\u751f\u6210\u7684 ENC \u8868\u4e0e sbox_encode.bin \u4e0d\u4e00\u81f4");
    } else if (!Arrays.equals(var1, var3)) {
      throw new IllegalStateException("spec \u516c\u5f0f\u751f\u6210\u7684 DEC \u8868\u4e0e sbox_decode.bin \u4e0d\u4e00\u81f4");
    }
  }
}
