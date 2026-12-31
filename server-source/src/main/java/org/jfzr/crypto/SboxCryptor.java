// 【模块职责】实现自有协议使用的表驱动字节转换。
// 【上游入口与下游输出】工厂按方向构造对象，连接通过 ICryptor 消费结果。
// 【线程模型与不变量】按实例方向隔离并用实例锁串行化 counter 推进，读取共享代换表不影响其他会话。
// 【安全修改指南（供人类与轻量 AI 阅读）】只以隔离合成输入复核正向记录和正常往返。
package org.jfzr.crypto;

import java.io.InputStream;

public final class SboxCryptor implements ICryptor {
  public static final int TABLE_SIZE = 65536;
  private static final int MULT = 73;
  private static volatile byte[] TABLE_ENCODE;
  private static volatile byte[] TABLE_DECODE;
  private enum Direction {
    ENCODE_DOWNLINK,
    DECODE_UPLINK
  }

  private final byte[] table;
  private final String label;
  private final int keyInit;
  private final Direction direction;
  private final Object stateLock = new Object();
  private int counter;

  private SboxCryptor(
      byte[] inputTable, String inputLabel, int inputKeyInit, Direction inputDirection) {
    this.table = inputTable;
    this.label = inputLabel;
    this.keyInit = inputKeyInit;
    this.direction = inputDirection;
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
        internalDecodeTable(),
        "DefaultCryptor/dec-uplink",
        forClientUplinkIndex,
        Direction.DECODE_UPLINK);
  }

  public static SboxCryptor forServerDownlink(int forServerDownlinkIndex) {
    return new SboxCryptor(
        internalEncodeTable(),
        "DefaultCryptor/enc-downlink",
        forServerDownlinkIndex,
        Direction.ENCODE_DOWNLINK);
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

  private void requireDirection(Direction expected) {
    if (this.direction != expected) {
      throw new IllegalStateException(
          "SboxCryptor \u65b9\u5411\u4e0d\u5339\u914d: \u5b9e\u4f8b\u4e3a "
              + this.direction
              + " ("
              + this.label
              + ")\uff0c\u4e0d\u5141\u8bb8\u6267\u884c "
              + expected);
    }
  }

  @Override
  public byte[] encode(byte[] payload, int encodeIndex, int inputEncodeIndex) {
    requireDirection(Direction.ENCODE_DOWNLINK);
    return this.crypt(payload, encodeIndex, inputEncodeIndex);
  }

  @Override
  public byte[] decode(byte[] payload, int decodeIndex, int inputDecodeIndex) {
    requireDirection(Direction.DECODE_UPLINK);
    return this.crypt(payload, decodeIndex, inputDecodeIndex);
  }

  private byte[] crypt(byte[] payload, int cryptIndex, int inputCryptIndex) {
    java.util.Objects.requireNonNull(payload, "payload");
    java.util.Objects.checkFromIndexSize(cryptIndex, inputCryptIndex, payload.length);
    byte[] result = java.util.Arrays.copyOfRange(payload, cryptIndex, cryptIndex + inputCryptIndex);
    transform(result, 0, inputCryptIndex);
    return result;
  }

  private void transform(byte[] data, int offset, int length) {
    java.util.Objects.requireNonNull(data, "data");
    java.util.Objects.checkFromIndexSize(offset, length, data.length);
    synchronized (this.stateLock) {
      transformLocked(data, offset, length);
    }
  }

  private void transformLocked(byte[] data, int offset, int length) {
    int k = this.counter;
    for (int i = offset, end = offset + length; i < end; ) {
      int span = Math.min(end - i, 256 - (k & 255));
      int row = rowOf(k);
      for (int stop = i + span; i < stop; i++, k++, row++) {
        data[i] = this.table[((row & 255) << 8) | (data[i] & 255)];
      }
    }
    this.counter = k;
  }

  @Override
  public void encodeInPlace(byte[] frame, int offset, int length) {
    requireDirection(Direction.ENCODE_DOWNLINK);
    transform(frame, offset, length);
  }

  @Override
  public void decodeInPlace(byte[] frame, int offset, int length) {
    requireDirection(Direction.DECODE_UPLINK);
    transform(frame, offset, length);
  }

  @Override
  public ICryptor fresh() {
    return new SboxCryptor(this.table, this.label, this.keyInit, this.direction);
  }

  public int counter() {
    synchronized (this.stateLock) {
      return this.counter;
    }
  }

  public int keyInit() {
    return this.keyInit;
  }
}
