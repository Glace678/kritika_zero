// 【模块职责】实现自有协议使用的表驱动字节转换。
// 【上游入口与下游输出】工厂按方向构造对象，连接通过 ICryptor 消费结果。
// 【线程模型与不变量】对象随连接使用，读取共享资料不应改写其他会话。
// 【安全修改指南（供人类与轻量 AI 阅读）】只以隔离合成输入复核正向记录和正常往返。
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

  private SboxCryptor(byte[] inputTable, String inputLabel, int inputKeyInit) {
    this.table = inputTable;
    this.label = inputLabel;
    this.keyInit = inputKeyInit;
    this.counter = inputKeyInit;
  }

  private static byte[] internalEncodeTable() {
    byte[] payload = TABLE_ENCODE;
    if (payload == null) {
      synchronized (SboxCryptor.class) {
        payload = TABLE_ENCODE;
        if (payload == null) {
          TABLE_ENCODE = payload = load("/sbox_encode.bin", true);
        }
      }
    }

    return payload;
  }

  private static byte[] internalDecodeTable() {
    byte[] payload = TABLE_DECODE;
    if (payload == null) {
      synchronized (SboxCryptor.class) {
        payload = TABLE_DECODE;
        if (payload == null) {
          TABLE_DECODE = payload = load("/sbox_decode.bin", false);
        }
      }
    }

    return payload;
  }

  public static byte[] encodeTable() {
    return internalEncodeTable().clone();
  }

  public static byte[] decodeTable() {
    return internalDecodeTable().clone();
  }

  public static SboxCryptor forClientUplink(int forClientUplinkIndex) {
    return new SboxCryptor(
        internalDecodeTable(), "DefaultCryptor/dec-uplink", forClientUplinkIndex);
  }

  public static SboxCryptor forServerDownlink(int forServerDownlinkIndex) {
    return new SboxCryptor(
        internalEncodeTable(), "DefaultCryptor/enc-downlink", forServerDownlinkIndex);
  }

  private static byte[] load(String loadKey, boolean encode) {
    try {
      byte[] payload;
      try (InputStream input = SboxCryptor.class.getResourceAsStream(loadKey)) {
        if (input == null) {
          throw new IllegalStateException("classpath \u7f3a\u5c11 " + loadKey);
        }

        byte[] allBytes = input.readAllBytes();
        SboxCryptorGenerator.validateLoadedTable(allBytes, encode, loadKey);
        payload = allBytes;
      }

      return payload;
    } catch (Exception failure) {
      throw new IllegalStateException(
          "\u8f7d\u5165\u4ee3\u6362\u8868\u5931\u8d25 " + loadKey + ": " + failure.getMessage(),
          failure);
    }
  }

  public static int rowOf(int rowOfIndex) {
    int number = rowOfIndex >>> 8 & 0xFF;
    int currentNumber = rowOfIndex >>> 16 & 0xFF;
    int localNumber = rowOfIndex >>> 24 & 0xFF;
    int number2 = rowOfIndex + 4;
    number2 += 73 * number ^ 21;
    number2 += 73 * currentNumber ^ 21;
    number2 += 73 * localNumber ^ 21;
    return number2 & 0xFF;
  }

  @Override
  public String name() {
    return this.label;
  }

  @Override
  public byte[] encode(byte[] payload, int encodeIndex, int inputEncodeIndex) {
    return this.crypt(payload, encodeIndex, inputEncodeIndex);
  }

  @Override
  public byte[] decode(byte[] payload, int decodeIndex, int inputDecodeIndex) {
    return this.crypt(payload, decodeIndex, inputDecodeIndex);
  }

  private byte[] crypt(byte[] payload, int cryptIndex, int inputCryptIndex) {
    java.util.Objects.checkFromIndexSize(cryptIndex, inputCryptIndex, payload.length);
    byte[] result = java.util.Arrays.copyOfRange(payload, cryptIndex, cryptIndex + inputCryptIndex);
    transform(result, 0, inputCryptIndex);
    return result;
  }

  private void transform(byte[] data, int offset, int length) {
    java.util.Objects.checkFromIndexSize(offset, length, data.length);
    int k = counter;
    for (int i = offset, end = offset + length; i < end; ) {
      int span = Math.min(end - i, 256 - (k & 255)), row = rowOf(k);
      for (int stop = i + span; i < stop; i++, k++, row++) {
        data[i] = table[((row & 255) << 8) | (data[i] & 255)];
      }
    }
    counter = k;
  }

  @Override
  public void encodeInPlace(byte[] frame, int offset, int length) {
    transform(frame, offset, length);
  }

  @Override
  public void decodeInPlace(byte[] frame, int offset, int length) {
    transform(frame, offset, length);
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
