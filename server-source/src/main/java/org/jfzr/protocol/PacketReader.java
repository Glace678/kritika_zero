/* 【模块职责】按游标顺序读小端数值、定长字节和带前缀字符串。
 * 【上游入口与下游输出】NativeWireCodec 与各业务解析器按自身布局调用，不查表或决定消息类型。
 * 【线程模型与不变量】实例只在一次解析中使用；游标单位是字节，不能跨线程共用。
 * 【安全修改指南（供人类与轻量 AI 阅读）】调整读数或字符串时跑 Phase8PlayabilityRegression 与 WorldBossWireRegression。
 */

package org.jfzr.protocol;

import java.nio.ByteBuffer;
import java.nio.charset.CharacterCodingException;
import java.nio.charset.CodingErrorAction;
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
    if (startOffset < 0 || startOffset > this.data.length) {
      throw new IllegalArgumentException(
          "startOffset out of bounds: " + startOffset + " (length=" + this.data.length + ")");
    }
    this.pos = startOffset;
  }

  public int position() {
    return this.pos;
  }

  public int remaining() {
    return this.data.length - this.pos;
  }

  private void requireRemaining(int needed) {
    if (this.remaining() < needed) {
      throw new IllegalArgumentException(
          "Not enough bytes remaining: need " + needed + " (remaining=" + this.remaining() + ")");
    }
  }

  public int u8() {
    this.requireRemaining(1);
    return this.data[this.pos++] & 0xFF;
  }

  public int u16() {
    this.requireRemaining(2);
    int number = this.data[this.pos] & 255 | (this.data[this.pos + 1] & 255) << 8;
    this.pos += 2;
    return number;
  }

  public long u32() {
    this.requireRemaining(4);
    long unsignedValue =
        (long) this.data[this.pos] & 255L
            | ((long) this.data[this.pos + 1] & 255L) << 8
            | ((long) this.data[this.pos + 2] & 255L) << 16
            | ((long) this.data[this.pos + 3] & 255L) << 24;
    this.pos += 4;
    return unsignedValue;
  }

  public long u64() {
    this.requireRemaining(8);
    long unsignedValue = 0L;

    for (int index = 0; index < 8; index++) {
      unsignedValue |= ((long) this.data[this.pos + index] & 255L) << 8 * index;
    }

    this.pos += 8;
    return unsignedValue;
  }

  public byte[] bytes(int byteCount) {
    if (byteCount < 0 || byteCount > this.remaining()) {
      throw new IllegalArgumentException(
          "byteCount out of bounds: " + byteCount + " (remaining=" + this.remaining() + ")");
    }
    byte[] buffer = new byte[byteCount];
    System.arraycopy(this.data, this.pos, buffer, 0, byteCount);
    this.pos += byteCount;
    return buffer;
  }

  public String lenPrefixedUtf8() {
    if (this.remaining() < 2) {
      throw new IllegalArgumentException(
          "lenPrefixedUtf8 requires 2-byte length prefix (remaining=" + this.remaining() + ")");
    }
    int utf8Length = (this.data[this.pos] & 0xFF) | ((this.data[this.pos + 1] & 0xFF) << 8);
    if (utf8Length > this.remaining() - 2) {
      throw new IllegalArgumentException(
          "lenPrefixedUtf8 length out of bounds: "
              + utf8Length
              + " (remaining="
              + (this.remaining() - 2)
              + ")");
    }
    int payloadStart = this.pos + 2;
    for (int i = 0; i < utf8Length; i++) {
      if (this.data[payloadStart + i] == 0) {
        throw new IllegalArgumentException(
            "lenPrefixedUtf8 payload contains embedded NUL at offset " + i);
      }
    }
    String text;
    try {
      text =
          StandardCharsets.UTF_8
              .newDecoder()
              .onMalformedInput(CodingErrorAction.REPORT)
              .onUnmappableCharacter(CodingErrorAction.REPORT)
              .decode(ByteBuffer.wrap(this.data, payloadStart, utf8Length))
              .toString();
    } catch (CharacterCodingException failure) {
      throw new IllegalArgumentException("lenPrefixedUtf8 payload contains malformed UTF-8", failure);
    }
    this.pos = payloadStart + utf8Length;
    return text;
  }

  public byte[] rest() {
    return this.bytes(this.remaining());
  }
}
