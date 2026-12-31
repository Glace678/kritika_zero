// 【模块职责】提供 P12 容器计数防放大校验、受控小端整数读取与严格 UTF-16LE 宽字符串边界守卫。
// 【上游入口与下游输出】供 P12ValueFields 与 P12WireDecoders 接线调用，拒绝零字节非空容器、越界偏移及非法 NUL 宽字符串。
// 【线程模型与不变量】纯无状态静态工具类，零全局状态；允许 count==0 空容器与 codeUnits==1 空宽字符串 ""，所有非法输入以 IllegalArgumentException 快速拦截。
// 【安全修改指南（供人类与轻量 AI 阅读）】修改边界校验后运行 server-source/build.py 与 org.jfzr.redteam.fuzz.L052_P12ContainerGuardTest。

package org.jfzr.redteam.guards;

import java.nio.charset.StandardCharsets;

/**
 * L052 standalone defense capsule for P12 container count amplification and wire decoder bounds.
 */
public final class L052_P12ContainerAndStringGuard {
  public static final int DEFAULT_MAX_CONTAINER_ELEMENTS = 65535;

  private L052_P12ContainerAndStringGuard() {}

  /**
   * Strictly validates a P12 container element count against remaining payload bytes.
   *
   * <p>Allows {@code count == 0} (even when {@code minBytesPerItem == 0}) so legitimate empty
   * arrays and maps pass. Rejects any non-empty container with {@code minBytesPerItem <= 0} to
   * prevent zero-byte element count amplification.
   */
  public static int validateElementCountStrict(
      long count, int remainingBytes, int minBytesPerItem, int maxElements) {
    if (maxElements < 0) {
      throw new IllegalArgumentException("Negative maxElements: " + maxElements);
    }
    if (remainingBytes < 0) {
      throw new IllegalArgumentException("Negative remainingBytes: " + remainingBytes);
    }
    if (count < 0L || count > maxElements) {
      throw new IllegalArgumentException("Container element count out of bounds: " + count);
    }
    if (count == 0L) {
      return 0;
    }
    if (minBytesPerItem <= 0) {
      throw new IllegalArgumentException(
          "Non-empty container requires positive minBytesPerItem: count="
              + count
              + ", minBytesPerItem="
              + minBytesPerItem);
    }
    if (count * (long) minBytesPerItem > remainingBytes) {
      throw new IllegalArgumentException(
          "Container element count exceeds remaining bytes: count="
              + count
              + ", minBytesPerItem="
              + minBytesPerItem
              + ", remainingBytes="
              + remainingBytes);
    }
    return (int) count;
  }

  /**
   * Reads a little-endian 32-bit integer at {@code offset} with overflow-safe bounds checking.
   *
   * <p>Rejects null buffers, negative offsets, or offsets where fewer than 4 bytes remain with
   * {@link IllegalArgumentException} instead of throwing {@link ArrayIndexOutOfBoundsException}.
   */
  public static int readIntAtChecked(byte[] body, int offset) {
    if (body == null || offset < 0 || offset > body.length - 4) {
      throw new IllegalArgumentException(
          "Invalid int32 wire bounds: offset="
              + offset
              + ", length="
              + (body == null ? -1 : body.length));
    }
    return (body[offset] & 0xFF)
        | ((body[offset + 1] & 0xFF) << 8)
        | ((body[offset + 2] & 0xFF) << 16)
        | ((body[offset + 3] & 0xFF) << 24);
  }

  /**
   * Strictly decodes a length-prefixed UTF-16LE wide string at {@code offset}.
   *
   * <p>Enforces {@code codeUnits >= 1}, overflow-safe bounds ({@code offset + 2 + codeUnits * 2 <=
   * body.length}), a trailing {@code 0x00 0x00} UTF-16LE NUL terminator, and no embedded NUL code
   * units in the body. {@code codeUnits == 1} with trailing {@code 0x00 0x00} returns {@code ""}.
   */
  public static String readWideStringStrict(byte[] body, int offset) {
    if (body == null || offset < 0 || offset > body.length - 4) {
      throw new IllegalArgumentException(
          "Invalid wide string header bounds: offset="
              + offset
              + ", length="
              + (body == null ? -1 : body.length));
    }
    int codeUnits = (body[offset] & 0xFF) | ((body[offset + 1] & 0xFF) << 8);
    if (codeUnits < 1) {
      throw new IllegalArgumentException("Wide string codeUnits must be >= 1: " + codeUnits);
    }
    long end = (long) offset + 2L + ((long) codeUnits << 1);
    if (end > body.length) {
      throw new IllegalArgumentException(
          "Wide string exceeds buffer bounds: offset="
              + offset
              + ", codeUnits="
              + codeUnits
              + ", length="
              + body.length);
    }
    int nulPos = (int) (end - 2L);
    if (body[nulPos] != 0 || body[nulPos + 1] != 0) {
      throw new IllegalArgumentException("Wide string missing trailing UTF-16LE NUL terminator");
    }
    if (codeUnits == 1) {
      return "";
    }
    for (int pos = offset + 2; pos < nulPos; pos += 2) {
      if (body[pos] == 0 && body[pos + 1] == 0) {
        throw new IllegalArgumentException(
            "Wide string contains embedded NUL at codeUnit=" + ((pos - offset - 2) >> 1));
      }
    }
    return new String(body, offset + 2, (codeUnits - 1) * 2, StandardCharsets.UTF_16LE);
  }
}
