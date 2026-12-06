package org.jfzr.crypto;

import java.io.InputStream;

public final class SboxCryptor implements ICryptor {
  public static final int TABLE_SIZE = 65536;
  private static final int MULT = 73;
  private static volatile byte[] TABLE_ENCODE;
  private static volatile byte[] TABLE_DECODE;
  private final byte[] table;
  private final String label;
  private final int keyInit;
  private int counter;

  private SboxCryptor(byte[] var1, String var2, int var3) {
    this.table = var1;
    this.label = var2;
    this.keyInit = var3;
    this.counter = var3;
  }

  public static byte[] encodeTable() {
    byte[] var0 = TABLE_ENCODE;
    if (var0 == null) {
      synchronized (SboxCryptor.class) {
        var0 = TABLE_ENCODE;
        if (var0 == null) {
          TABLE_ENCODE = var0 = load("/sbox_encode.bin");
        }
      }
    }

    return var0;
  }

  public static byte[] decodeTable() {
    byte[] var0 = TABLE_DECODE;
    if (var0 == null) {
      synchronized (SboxCryptor.class) {
        var0 = TABLE_DECODE;
        if (var0 == null) {
          TABLE_DECODE = var0 = load("/sbox_decode.bin");
        }
      }
    }

    return var0;
  }

  public static SboxCryptor forClientUplink(int var0) {
    return new SboxCryptor(decodeTable(), "DefaultCryptor/dec-uplink", var0);
  }

  public static SboxCryptor forServerDownlink(int var0) {
    return new SboxCryptor(encodeTable(), "DefaultCryptor/enc-downlink", var0);
  }

  private static byte[] load(String var0) {
    try {
      byte[] var3;
      try (InputStream var1 = SboxCryptor.class.getResourceAsStream(var0)) {
        if (var1 == null) {
          throw new IllegalStateException("classpath \u7f3a\u5c11 " + var0);
        }

        byte[] var2 = var1.readAllBytes();
        if (var2.length != 65536) {
          throw new IllegalStateException(var0 + " \u5e94\u4e3a 65536 \u5b57\u8282\uff0c\u5b9e\u9645 " + var2.length);
        }

        var3 = var2;
      }

      return var3;
    } catch (Exception var6) {
      throw new IllegalStateException("\u8f7d\u5165\u4ee3\u6362\u8868\u5931\u8d25 " + var0 + ": " + var6.getMessage(), var6);
    }
  }

  public static int rowOf(int var0) {
    int var1 = var0 >>> 8 & 0xFF;
    int var2 = var0 >>> 16 & 0xFF;
    int var3 = var0 >>> 24 & 0xFF;
    int var4 = var0 + 4;
    var4 += 73 * var1 ^ 21;
    var4 += 73 * var2 ^ 21;
    var4 += 73 * var3 ^ 21;
    return var4 & 0xFF;
  }

  @Override
  public String name() {
    return this.label;
  }

  @Override
  public byte[] encode(byte[] var1, int var2, int var3) {
    return this.crypt(var1, var2, var3);
  }

  @Override
  public byte[] decode(byte[] var1, int var2, int var3) {
    return this.crypt(var1, var2, var3);
  }

  private byte[] crypt(byte[] var1, int var2, int var3) {
    byte[] var4 = new byte[var3];
    int var5 = this.counter;

    for (int var6 = 0; var6 < var3; var6++) {
      int var7 = rowOf(var5);
      int var8 = var1[var2 + var6] & 255;
      var4[var6] = this.table[(var7 << 8) + var8];
      var5++;
    }

    this.counter = var5;
    return var4;
  }

  @Override
  public ICryptor fresh() {
    return new SboxCryptor(this.table, this.label, this.keyInit);
  }

  public int counter() {
    return this.counter;
  }

  public int keyInit() {
    return this.keyInit;
  }
}
