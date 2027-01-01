/* 【模块职责】将小端标量、字符串和带标签字段写进单个包体。
 * 【上游入口与下游输出】StageLicenseCodec、Phase8EconomyCodec 等定义字段顺序，本类只负责底层写入。
 * 【线程模型与不变量】构造器内有可变缓冲；定长块用字节计数，UTF-16 长度用码元计数。
 * 【安全修改指南（供人类与轻量 AI 阅读）】变更原始浮点、宽字符串或标签写法后跑 Phase8PlayabilityRegression。
 */

package org.jfzr.protocol;

import java.io.ByteArrayOutputStream;
import java.nio.charset.StandardCharsets;

/**
 * Little-endian field writer. Fixed blobs use bytes; UTF-16 uses code units. Keep raw float bits
 * and native wire order intact; callers choose the message layout and string encoding explicitly.
 */
public final class PacketWriter {
  public static final int MAX_FIXED_BYTES = FrameCodec.MAX_FRAME_U16;
  private final ByteArrayOutputStream out = new ByteArrayOutputStream(64);

  public PacketWriter() {}

  public PacketWriter u8(int value) {
    this.out.write(value & 0xFF);
    return this;
  }

  public PacketWriter u16(int value) {
    this.out.write(value & 0xFF);
    this.out.write(value >>> 8 & 0xFF);
    return this;
  }

  public PacketWriter u32(long value) {
    this.out.write((int) (value & 255L));
    this.out.write((int) (value >>> 8 & 255L));
    this.out.write((int) (value >>> 16 & 255L));
    this.out.write((int) (value >>> 24 & 255L));
    return this;
  }

  public PacketWriter u64(long value) {
    for (int index = 0; index < 8; index++) {
      this.out.write((int) (value >>> 8 * index & 255L));
    }

    return this;
  }

  public PacketWriter fieldTag(String fieldName) {
    return this.u16(OpcodeHash.hash16(fieldName));
  }

  public PacketWriter f32(float amount) {
    if (!Float.isFinite(amount)) {
      throw new IllegalArgumentException("f32 requires finite float: " + amount);
    }
    int rawBits = Float.floatToRawIntBits(amount);

    for (int index = 0; index < 4; index++) {
      this.out.write(rawBits >>> 8 * index & 0xFF);
    }

    return this;
  }

  public PacketWriter f64(double amount) {
    if (!Double.isFinite(amount)) {
      throw new IllegalArgumentException("f64 requires finite double: " + amount);
    }
    long rawBits = Double.doubleToRawLongBits(amount);

    for (int byteOffset = 0; byteOffset < 8; byteOffset++) {
      this.out.write((int) (rawBits >>> 8 * byteOffset & 255L));
    }

    return this;
  }

  public PacketWriter bytes(byte[] payload) {
    if (payload != null) {
      this.out.writeBytes(payload);
    }

    return this;
  }

  public PacketWriter fixedBytes(byte[] payload, int byteCount) {
    if (byteCount < 0 || byteCount > MAX_FIXED_BYTES) {
      throw new IllegalArgumentException(
          "fixedBytes byteCount out of bounds (0.." + MAX_FIXED_BYTES + "): " + byteCount);
    }
    for (int byteOffset = 0; byteOffset < byteCount; byteOffset++) {
      this.out.write(
          payload != null && byteOffset < payload.length ? payload[byteOffset] & 255 : 0);
    }

    return this;
  }

  public PacketWriter lenPrefixedUtf8(String text) {
    if (text != null && text.indexOf('\0') >= 0) {
      throw new IllegalArgumentException("lenPrefixedUtf8 text must not contain NUL");
    }
    byte[] payload =
        text == null
            ? new byte[0]
            : text.getBytes(StandardCharsets.UTF_8);
    if (payload.length > 0xFFFF) {
      throw new IllegalArgumentException(
          "lenPrefixedUtf8 payload exceeds 65535 bytes: " + payload.length);
    }
    this.u16(payload.length);
    return this.bytes(payload);
  }

  public PacketWriter fixedUtf16(String text, int codeUnits) {
    int maxCodeUnits = MAX_FIXED_BYTES / 2;
    if (codeUnits < 0 || codeUnits > maxCodeUnits) {
      throw new IllegalArgumentException(
          "fixedUtf16 codeUnits out of bounds (0.." + maxCodeUnits + "): " + codeUnits);
    }
    if (text != null && text.indexOf('\0') >= 0) {
      throw new IllegalArgumentException("fixedUtf16 text must not contain NUL");
    }
    byte[] payload;
    if (text == null || codeUnits == 0) {
      payload = new byte[0];
    } else {
      String bounded = truncateUtf16Safely(text, codeUnits);
      payload = bounded.getBytes(StandardCharsets.UTF_16LE);
    }
    return this.fixedBytes(payload, codeUnits * 2);
  }

  private static String truncateUtf16Safely(String text, int codeUnits) {
    if (text.length() <= codeUnits) {
      return text;
    }
    int limit = codeUnits;
    if (Character.isHighSurrogate(text.charAt(limit - 1))) {
      limit--;
    }
    return text.substring(0, limit);
  }

  public int size() {
    return this.out.size();
  }

  public byte[] toByteArray() {
    return this.out.toByteArray();
  }
}
