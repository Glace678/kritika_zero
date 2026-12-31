// 【模块职责】将固定次序的匿名角色帧编码为可独立读取的五秒整数差分块。
// 【上下游】十一通道采样进入，整块交给标准 Zstd；不含账户或原始网络包。
// 【不变量】首帧完整，之后只写改变的轨道与通道；最小 int 表示未知，不伪造为零。
// 【修改指南】通道改动须升级文件版本；局部解码不依赖更早压缩块。
package org.jfzr.feature.replay;

import java.io.ByteArrayOutputStream;

final class ReplayBlockEncoder {
  static final int CHANNELS = 11;
  static final int MIN_TRACKS = 1;
  static final int MAX_TRACKS = 16;
  static final int MAX_BLOCK_BYTES = ReplayCompression.MAX_RAW_BLOCK_BYTES;
  private final int tracks;
  private final int[][] previous;
  private final int[] changed;
  private final ByteArrayOutputStream out = new ByteArrayOutputStream();
  private int count;

  ReplayBlockEncoder(int tracks) {
    if (tracks < MIN_TRACKS || tracks > MAX_TRACKS) {
      throw new IllegalArgumentException("replay tracks out of range: " + tracks);
    }
    this.tracks = tracks;
    previous = new int[tracks][CHANNELS];
    changed = new int[tracks];
  }

  private void writeBoundedByte(int value) {
    if (out.size() >= MAX_BLOCK_BYTES) {
      throw new IllegalStateException("replay block raw byte limit exceeded");
    }
    out.write(value);
  }

  private void varint(long v) {
    while ((v & ~127L) != 0) {
      writeBoundedByte((int) (v & 127) | 128);
      v >>>= 7;
    }
    writeBoundedByte((int) v);
  }

  void add(int[][] sample) {
    if (sample == null || sample.length != tracks) {
      throw new IllegalArgumentException("replay track count changed");
    }
    long mask = 0L;
    for (int t = 0; t < tracks; t++) {
      if (sample[t] == null || sample[t].length != CHANNELS) {
        throw new IllegalArgumentException("invalid replay channels");
      }
      changed[t] = channelMask(sample[t], previous[t], count == 0);
      if (changed[t] != 0) {
        mask |= 1L << t;
      }
    }
    varint(mask & 0xFFFFFFFFL);
    for (int t = 0; t < tracks; t++) {
      if (changed[t] != 0) {
        emitTrack(t, sample[t]);
      }
    }
    count++;
  }

  private static int channelMask(int[] row, int[] before, boolean isKey) {
    if (isKey) {
      return (1 << CHANNELS) - 1;
    }
    int mask = 0;
    for (int i = 0; i < CHANNELS; i++) {
      if (row[i] != before[i]) {
        mask |= 1 << i;
      }
    }
    return mask;
  }

  private void emitTrack(int t, int[] row) {
    varint(changed[t]);
    for (int i = 0; i < CHANNELS; i++) {
      if ((changed[t] & (1 << i)) == 0) {
        continue;
      }
      long d = (long) row[i] - (count == 0 ? 0 : previous[t][i]);
      varint((d << 1) ^ (d >> 63));
      previous[t][i] = row[i];
    }
  }

  int count() {
    return count;
  }

  byte[] bytes() {
    return out.toByteArray();
  }

  void reset() {
    out.reset();
    count = 0;
  }
}
