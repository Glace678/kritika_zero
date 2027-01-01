// 【模块职责】为单条连接维护固定容量的密文指纹滑动窗口，检测会话内原样重放。
// 【上游入口与下游输出】由 SboxCryptor.decodeFrameChecked 调用，按 (startRow, length, hash) 判重并记录。
// 【线程模型与不变量】每连接独占，固定数组环形缓冲（≤1 KiB），拒绝时不污染窗口状态。
// 【安全修改指南（供人类与轻量 AI 阅读）】修改容量或最小长度阈值后运行 L045SboxReplayAndBoundsTest。
package org.jfzr.crypto;

import java.util.Arrays;
import java.util.Objects;

public final class ReplayWindow {
  public static final int DEFAULT_CAPACITY = 64;
  public static final int MAX_CAPACITY = 64;
  public static final int DEFAULT_MIN_TRACKED_BYTES = 4;
  private static final long FNV_OFFSET_BASIS = 0xcbf29ce484222325L;
  private static final long FNV_PRIME = 0x100000001b3L;

  private final long[] hashes;
  private final int[] meta;
  private final int minTrackedBytes;
  private int cursor;
  private int count;
  private long rejectedCount;

  public ReplayWindow() {
    this(DEFAULT_CAPACITY, DEFAULT_MIN_TRACKED_BYTES);
  }

  public ReplayWindow(int capacity, int minTrackedBytes) {
    if (capacity < 1 || capacity > MAX_CAPACITY) {
      throw new IllegalArgumentException(
          "capacity must be in [1, " + MAX_CAPACITY + "], got " + capacity);
    }
    if (minTrackedBytes < 1 || minTrackedBytes > SboxCryptor.MAX_CHUNK_BYTES) {
      throw new IllegalArgumentException(
          "minTrackedBytes must be in [1, "
              + SboxCryptor.MAX_CHUNK_BYTES
              + "], got "
              + minTrackedBytes);
    }
    this.hashes = new long[capacity];
    this.meta = new int[capacity];
    this.minTrackedBytes = minTrackedBytes;
  }

  public static ReplayWindow defaultWindow() {
    return new ReplayWindow();
  }

  public static long fingerprint(byte[] data, int offset, int length) {
    Objects.requireNonNull(data, "data");
    Objects.checkFromIndexSize(offset, length, data.length);
    long hash = FNV_OFFSET_BASIS;
    for (int i = offset, end = offset + length; i < end; i++) {
      hash ^= (data[i] & 0xFFL);
      hash *= FNV_PRIME;
    }
    return hash;
  }

  public boolean contains(int startRow, byte[] ciphertext, int offset, int length) {
    Objects.requireNonNull(ciphertext, "ciphertext");
    Objects.checkFromIndexSize(offset, length, ciphertext.length);
    if (length < this.minTrackedBytes || length > SboxCryptor.MAX_CHUNK_BYTES) {
      return false;
    }
    int metaKey = packMeta(startRow, length);
    long hash = fingerprint(ciphertext, offset, length);
    return matchesExisting(metaKey, hash);
  }

  public boolean checkAndRecord(int startRow, byte[] ciphertext, int offset, int length) {
    Objects.requireNonNull(ciphertext, "ciphertext");
    Objects.checkFromIndexSize(offset, length, ciphertext.length);
    if (length > SboxCryptor.MAX_CHUNK_BYTES) {
      throw new IllegalArgumentException(
          "chunk length exceeds MAX_CHUNK_BYTES (" + SboxCryptor.MAX_CHUNK_BYTES + "): " + length);
    }
    if (length < this.minTrackedBytes) {
      return true;
    }
    int metaKey = packMeta(startRow, length);
    long hash = fingerprint(ciphertext, offset, length);
    if (matchesExisting(metaKey, hash)) {
      this.rejectedCount++;
      return false;
    }
    this.hashes[this.cursor] = hash;
    this.meta[this.cursor] = metaKey;
    this.cursor = (this.cursor + 1) % this.hashes.length;
    if (this.count < this.hashes.length) {
      this.count++;
    }
    return true;
  }

  private boolean matchesExisting(int metaKey, long hash) {
    for (int i = 0; i < this.count; i++) {
      if (this.meta[i] == metaKey && this.hashes[i] == hash) {
        return true;
      }
    }
    return false;
  }

  private static int packMeta(int startRow, int length) {
    return (length << 8) | (startRow & 0xFF);
  }

  public void reset() {
    this.cursor = 0;
    this.count = 0;
    this.rejectedCount = 0;
    Arrays.fill(this.hashes, 0L);
    Arrays.fill(this.meta, 0);
  }

  private ReplayWindow(ReplayWindow source) {
    this.hashes = source.hashes.clone();
    this.meta = source.meta.clone();
    this.minTrackedBytes = source.minTrackedBytes;
    this.cursor = source.cursor;
    this.count = source.count;
    this.rejectedCount = source.rejectedCount;
  }

  public ReplayWindow fresh() {
    return new ReplayWindow(this.hashes.length, this.minTrackedBytes);
  }

  ReplayWindow copy() {
    return new ReplayWindow(this);
  }

  public int capacity() {
    return this.hashes.length;
  }

  public int size() {
    return this.count;
  }

  public int minTrackedBytes() {
    return this.minTrackedBytes;
  }

  public long rejectedCount() {
    return this.rejectedCount;
  }
}
