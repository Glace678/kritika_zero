/*
 * 【模块职责】按游标顺序读小端数值、定长字节和带前缀字符串。
 * 【上游入口与下游输出】NativeWireCodec 与各业务解析器按自身布局调用，不查表或决定消息类型。
 * 【线程模型与不变量】实例只在一次解析中使用；游标单位是字节，不能跨线程共用。
 * 【安全修改指南（供人类与轻量 AI 阅读）】调整读数或字符串时跑 Phase8PlayabilityRegression 与 WorldBossWireRegression。
 */
package org.jfzr.protocol;

import java.nio.charset.StandardCharsets;

/**
 * Sequential little-endian field reader. The cursor and string prefix are measured in bytes.
 * Keep field order in the per-message codec; this reader does not infer payload boundaries.
 */
public final class PacketReader {
  private final byte[] data;
  private int pos;

  public PacketReader(byte[] payload) {
    this(payload, 0);
  }

  public PacketReader(byte[] payload, int startOffset) {
    this.data = payload == null ? new byte[0] : payload;
    this.pos = startOffset;
  }

  public int position() {
    return this.pos;
  }

  public int remaining() {
    return this.data.length - this.pos;
  }

  public int u8() {
    return this.data[this.pos++] & 0xFF;
  }

  public int u16() {
    int number = this.data[this.pos] & 255 | (this.data[this.pos + 1] & 255) << 8;
    this.pos += 2;
    return number;
  }

  public long u32() {
    long unsignedValue =
        (long) this.data[this.pos] & 255L
            | ((long) this.data[this.pos + 1] & 255L) << 8
            | ((long) this.data[this.pos + 2] & 255L) << 16
            | ((long) this.data[this.pos + 3] & 255L) << 24;
    this.pos += 4;
    return unsignedValue;
  }

  public long u64() {
    long unsignedValue = 0L;

    for (int index = 0; index < 8; index++) {
      unsignedValue |= ((long) this.data[this.pos + index] & 255L) << 8 * index;
    }

    this.pos += 8;
    return unsignedValue;
  }

  public byte[] bytes(int byteCount) {
    byte[] buffer = new byte[byteCount];
    System.arraycopy(this.data, this.pos, buffer, 0, byteCount);
    this.pos += byteCount;
    return buffer;
  }

  public String lenPrefixedUtf8() {
    int utf8Length = this.u16();
    return new String(this.bytes(utf8Length), StandardCharsets.UTF_8);
  }

  public byte[] rest() {
    return this.bytes(this.remaining());
  }
}
