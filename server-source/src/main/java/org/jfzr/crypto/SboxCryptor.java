// 【模块职责】实现自有协议使用的表驱动字节转换。
// 【上游入口与下游输出】工厂按方向构造对象，连接通过 ICryptor 消费结果。
// 【线程模型与不变量】对象随连接使用，读取共享资料不应改写其他会话。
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
  private final byte[] table;
  private final String label;
  private final int keyInit;
  private final boolean decodeDirection;
  private ReplayWindow replayWindow;
  private int counter;
  private long frameCount;

  private SboxCryptor(
      byte[] inputTable,
      String inputLabel,
      int inputKeyInit,
      boolean decodeDirection,
      ReplayWindow replayWindow) {
    this.table = inputTable;
    this.label = inputLabel;
    this.keyInit = inputKeyInit;
    this.decodeDirection = decodeDirection;
    this.replayWindow = replayWindow;
    this.counter = inputKeyInit;
    this.frameCount = 0L;
  }

  public static byte[] encodeTable() {
    byte[] payload = TABLE_ENCODE;
    if (payload == null) {
      synchronized (SboxCryptor.class) {
        payload = TABLE_ENCODE;
        if (payload == null) {
          TABLE_ENCODE = payload = load("/sbox_encode.bin");
        }
      }
    }

    return payload;
  }

  public static byte[] decodeTable() {
    byte[] payload = TABLE_DECODE;
    if (payload == null) {
      synchronized (SboxCryptor.class) {
        payload = TABLE_DECODE;
        if (payload == null) {
          TABLE_DECODE = payload = load("/sbox_decode.bin");
        }
      }
    }

    return payload;
  }

  public static SboxCryptor forClientUplink(int forClientUplinkIndex) {
    return new SboxCryptor(
        decodeTable(), "DefaultCryptor/dec-uplink", forClientUplinkIndex, true, null);
  }

  public static SboxCryptor forClientUplinkWithReplayWindow(int forClientUplinkIndex) {
    return forClientUplink(forClientUplinkIndex, ReplayWindow.defaultWindow());
  }

  public static SboxCryptor forClientUplink(int forClientUplinkIndex, ReplayWindow window) {
    return new SboxCryptor(
        decodeTable(), "DefaultCryptor/dec-uplink", forClientUplinkIndex, true, window);
  }

  public static SboxCryptor forServerDownlink(int forServerDownlinkIndex) {
    return new SboxCryptor(
        encodeTable(), "DefaultCryptor/enc-downlink", forServerDownlinkIndex, false, null);
  }

  private static byte[] load(String loadKey) {
    try {
      byte[] payload;
      try (InputStream input = SboxCryptor.class.getResourceAsStream(loadKey)) {
        if (input == null) {
          throw new IllegalStateException("classpath \u7f3a\u5c11 " + loadKey);
        }

        byte[] allBytes = input.readAllBytes();
        if (allBytes.length != 65536) {
          throw new IllegalStateException(
              loadKey + " \u5e94\u4e3a 65536 \u5b57\u8282\uff0c\u5b9e\u9645 " + allBytes.length);
        }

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

  private void requireDecodeDirection(String opName) {
    if (!this.decodeDirection) {
      throw new IllegalStateException(
          opName + " requires uplink decode cryptor, got " + this.label);
    }
  }

  private byte[] crypt(byte[] payload, int cryptIndex, int inputCryptIndex) {
    checkBounds(payload, cryptIndex, inputCryptIndex);
    byte[] result = Arrays.copyOfRange(payload, cryptIndex, cryptIndex + inputCryptIndex);
    transform(result, 0, inputCryptIndex);
    return result;
  }

  private void transform(byte[] data, int offset, int length) {
    checkBounds(data, offset, length);
    int k = counter;
    for (int i = offset, end = offset + length; i < end; ) {
      int span = Math.min(end - i, 256 - (k & 255)), row = rowOf(k);
      for (int stop = i + span; i < stop; i++, k++, row++) {
        data[i] = table[((row & 255) << 8) | (data[i] & 255)];
      }
    }
    counter = k;
    frameCount++;
  }

  public byte[] decodeFrameChecked(byte[] payload, int offset, int length) {
    requireDecodeDirection("decodeFrameChecked");
    checkBounds(payload, offset, length);
    ReplayWindow window = ensureReplayWindow();
    int startRow = rowOf(this.counter);
    if (!window.checkAndRecord(startRow, payload, offset, length)) {
      throw new ReplayDetectedException(startRow, length, this.counter);
    }
    byte[] result = Arrays.copyOfRange(payload, offset, offset + length);
    transform(result, 0, length);
    return result;
  }

  public void decodeFrameCheckedInPlace(byte[] frame, int offset, int length) {
    requireDecodeDirection("decodeFrameCheckedInPlace");
    checkBounds(frame, offset, length);
    ReplayWindow window = ensureReplayWindow();
    int startRow = rowOf(this.counter);
    if (!window.checkAndRecord(startRow, frame, offset, length)) {
      throw new ReplayDetectedException(startRow, length, this.counter);
    }
    transform(frame, offset, length);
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
    ReplayWindow freshWindow = this.replayWindow == null ? null : this.replayWindow.fresh();
    return new SboxCryptor(this.table, this.label, this.keyInit, this.decodeDirection, freshWindow);
  }

  public int counter() {
    return this.counter;
  }

  public int keyInit() {
    return this.keyInit;
  }

  public long frameCount() {
    return this.frameCount;
  }

  public boolean isDecodeDirection() {
    return this.decodeDirection;
  }

  public ReplayWindow replayWindow() {
    return this.replayWindow;
  }
}
