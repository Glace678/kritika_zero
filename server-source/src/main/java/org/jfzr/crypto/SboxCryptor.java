// 【模块职责】实现自有协议使用的表驱动字节转换。
// 【上游入口与下游输出】工厂按方向构造对象，连接通过 ICryptor 消费结果。
// 【线程模型与不变量】按实例方向隔离并用实例锁串行化 counter 推进，读取共享代换表不影响其他会话。
// 【安全修改指南（供人类与轻量 AI 阅读）】只以隔离合成输入复核正向记录和正常往返。
package org.jfzr.crypto;

import java.io.InputStream;
import java.util.Arrays;
import java.util.Objects;

public final class SboxCryptor implements ICryptor {
  public static final int TABLE_SIZE = 65536;
  public static final int MAX_CHUNK_BYTES = 1048576;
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
  private ReplayWindow replayWindow;
  private int counter;
  private long frameCount;

  private SboxCryptor(
      byte[] inputTable,
      String inputLabel,
      int inputKeyInit,
      Direction inputDirection,
      ReplayWindow replayWindow) {
    this.table = inputTable;
    this.label = inputLabel;
    this.keyInit = inputKeyInit;
    this.direction = inputDirection;
    this.replayWindow = replayWindow;
    this.counter = inputKeyInit;
    this.frameCount = 0L;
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
        Direction.DECODE_UPLINK,
        null);
  }

  public static SboxCryptor forClientUplinkWithReplayWindow(int forClientUplinkIndex) {
    return new SboxCryptor(
        internalDecodeTable(),
        "DefaultCryptor/dec-uplink",
        forClientUplinkIndex,
        Direction.DECODE_UPLINK,
        ReplayWindow.defaultWindow());
  }

  public static SboxCryptor forClientUplinkWithReplayWindow(
      int forClientUplinkIndex, int capacity, int minTrackedBytes) {
    return new SboxCryptor(
        internalDecodeTable(),
        "DefaultCryptor/dec-uplink",
        forClientUplinkIndex,
        Direction.DECODE_UPLINK,
        new ReplayWindow(capacity, minTrackedBytes));
  }

  public static SboxCryptor forClientUplink(int forClientUplinkIndex, ReplayWindow window) {
    ReplayWindow isolatedWindow = window == null ? null : window.fresh();
    return new SboxCryptor(
        internalDecodeTable(),
        "DefaultCryptor/dec-uplink",
        forClientUplinkIndex,
        Direction.DECODE_UPLINK,
        isolatedWindow);
  }

  public static SboxCryptor forServerDownlink(int forServerDownlinkIndex) {
    return new SboxCryptor(
        internalEncodeTable(),
        "DefaultCryptor/enc-downlink",
        forServerDownlinkIndex,
        Direction.ENCODE_DOWNLINK,
        null);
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

  private static void checkBounds(byte[] data, int offset, int length) {
    Objects.requireNonNull(data, "data");
    Objects.checkFromIndexSize(offset, length, data.length);
    if (length > MAX_CHUNK_BYTES) {
      throw new IllegalArgumentException(
          "chunk length exceeds MAX_CHUNK_BYTES (" + MAX_CHUNK_BYTES + "): " + length);
    }
  }

  private ReplayWindow ensureReplayWindow() {
    if (this.replayWindow == null) {
      this.replayWindow = ReplayWindow.defaultWindow();
    }
    return this.replayWindow;
  }

  private byte[] crypt(byte[] payload, int cryptIndex, int inputCryptIndex) {
    checkBounds(payload, cryptIndex, inputCryptIndex);
    byte[] result = Arrays.copyOfRange(payload, cryptIndex, cryptIndex + inputCryptIndex);
    transform(result, 0, inputCryptIndex);
    return result;
  }

  private void transform(byte[] data, int offset, int length) {
    checkBounds(data, offset, length);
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
    this.frameCount++;
  }

  public byte[] decodeFrameChecked(byte[] payload, int offset, int length) {
    requireDirection(Direction.DECODE_UPLINK);
    checkBounds(payload, offset, length);
    byte[] result = Arrays.copyOfRange(payload, offset, offset + length);
    synchronized (this.stateLock) {
      ReplayWindow window = ensureReplayWindow();
      int startRow = rowOf(this.counter);
      if (!window.checkAndRecord(startRow, payload, offset, length)) {
        throw new ReplayDetectedException(startRow, length, this.counter);
      }
      transformLocked(result, 0, length);
    }
    return result;
  }

  public void decodeFrameCheckedInPlace(byte[] frame, int offset, int length) {
    requireDirection(Direction.DECODE_UPLINK);
    checkBounds(frame, offset, length);
    synchronized (this.stateLock) {
      ReplayWindow window = ensureReplayWindow();
      int startRow = rowOf(this.counter);
      if (!window.checkAndRecord(startRow, frame, offset, length)) {
        throw new ReplayDetectedException(startRow, length, this.counter);
      }
      transformLocked(frame, offset, length);
    }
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
    synchronized (this.stateLock) {
      ReplayWindow freshWindow = this.replayWindow == null ? null : this.replayWindow.fresh();
      return new SboxCryptor(this.table, this.label, this.keyInit, this.direction, freshWindow);
    }
  }

  public int counter() {
    synchronized (this.stateLock) {
      return this.counter;
    }
  }

  public int keyInit() {
    return this.keyInit;
  }

  public long frameCount() {
    synchronized (this.stateLock) {
      return this.frameCount;
    }
  }

  public boolean isDecodeDirection() {
    return this.direction == Direction.DECODE_UPLINK;
  }

  public boolean hasReplayWindow() {
    synchronized (this.stateLock) {
      return this.replayWindow != null;
    }
  }

  public int replayWindowSize() {
    synchronized (this.stateLock) {
      return this.replayWindow == null ? 0 : this.replayWindow.size();
    }
  }

  public long replayRejectedCount() {
    synchronized (this.stateLock) {
      return this.replayWindow == null ? 0L : this.replayWindow.rejectedCount();
    }
  }

  public int replayWindowCapacity() {
    synchronized (this.stateLock) {
      return this.replayWindow == null ? 0 : this.replayWindow.capacity();
    }
  }
}
