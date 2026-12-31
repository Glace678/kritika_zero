// 【模块职责】提供 P12 容器元素计数防放大与小端整数/UTF-16LE 宽字符串严格边界校验守卫。
// 【上游入口与下游输出】供 P12ValueFields 与 P12WireDecoders 接线调用，合法输入返回原值，畸形输入抛出 IllegalArgumentException。
// 【线程模型与不变量】纯无状态静态工具类，零共享可变状态；允许空容器与仅含尾 NUL 的空宽字符串通过，零字节非空容器与越界/非法 NUL 必拦截。
// 【安全修改指南（供人类与轻量 AI 阅读）】修改边界校验后运行 org.jfzr.redteam.fuzz.L052_P12ContainerGuardTest_PR1059 与服务端全量编译验证。

package org.jfzr.redteam.guards;

import java.nio.charset.StandardCharsets;

public final class L052_P12ContainerAndStringGuard_PR1059 {
  public static final int DEFAULT_MAX_CONTAINER_ELEMENTS = 65535;

  private L052_P12ContainerAndStringGuard_PR1059() {}

  /**
   * 严格校验 P12 容器元素数量，使用默认元素上限（65,535）。
   */
  public static int validateElementCountStrict(
      long count, int remainingBytes, int minBytesPerItem) {
    return validateElementCountStrict(
        count, remainingBytes, minBytesPerItem, DEFAULT_MAX_CONTAINER_ELEMENTS);
  }

  /**
   * 严格校验 P12 容器元素数量，拦截零字节元素计数放大、负数/超限计数及剩余字节不足。
   */
  public static int validateElementCountStrict(
      long count, int remainingBytes, int minBytesPerItem, int maxElements) {
    if (maxElements < 0) {
      throw new IllegalArgumentException("Negative maxElements: " + maxElements);
    }
    if (remainingBytes < 0) {
      throw new IllegalArgumentException("Negative remainingBytes: " + remainingBytes);
    }
    if (minBytesPerItem < 0) {
      throw new IllegalArgumentException("Negative minBytesPerItem: " + minBytesPerItem);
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
    long maxFit = (long) remainingBytes / (long) minBytesPerItem;
    if (count > maxFit) {
      throw new IllegalArgumentException(
          "Container element count exceeds remaining bytes: count="
              + count
              + ", remainingBytes="
              + remainingBytes
              + ", minBytesPerItem="
              + minBytesPerItem);
    }
    return (int) count;
  }

  /**
   * 带空指针与防溢出越界检查的小端 32 位整数读取，拒绝非法偏移而非抛出 AIOOBE。
   */
  public static int readIntAtChecked(byte[] body, int offset) {
    if (body == null || offset < 0 || offset > body.length - 4) {
      throw new IllegalArgumentException(
          "Invalid int32 read bounds: offset="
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
   * 严格读取 UTF-16LE 宽字符串：校验码元长度 >= 1、无偏移溢出、尾 2 字节为 NUL 且正文不含内嵌 NUL。
   */
  public static String readWideStringStrict(byte[] body, int offset) {
    int endOffset = validateWideStringBounds(body, offset);
    int charBytes = endOffset - offset - 4;
    if (charBytes == 0) {
      return "";
    }
    return new String(body, offset + 2, charBytes, StandardCharsets.UTF_16LE);
  }

  /**
   * 严格计算紧随当前宽字符串之后的字节偏移，复用相同的边界与 NUL 完整性校验。
   */
  public static int nextWideStringOffsetStrict(byte[] body, int offset) {
    return validateWideStringBounds(body, offset);
  }

  private static int validateWideStringBounds(byte[] body, int offset) {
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
    long endOffset = (long) offset + 2L + (long) codeUnits * 2L;
    if (endOffset > body.length) {
      throw new IllegalArgumentException(
          "Wide string exceeds buffer bounds: offset="
              + offset
              + ", codeUnits="
              + codeUnits
              + ", length="
              + body.length);
    }
    int nulOffset = (int) (endOffset - 2L);
    if (body[nulOffset] != 0 || body[nulOffset + 1] != 0) {
      throw new IllegalArgumentException(
          "Wide string missing trailing UTF-16LE NUL terminator at offset=" + nulOffset);
    }
    for (int i = offset + 2; i < nulOffset; i += 2) {
      if (body[i] == 0 && body[i + 1] == 0) {
        throw new IllegalArgumentException(
            "Wide string contains embedded UTF-16LE NUL at offset=" + i);
      }
    }
    return (int) endOffset;
  }
}
