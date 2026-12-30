// 【模块职责】集中提供 org.jfzr.feature 包内共享的小端 4 字节整数与 UTF-16LE 宽字符解码方法。
// 【上游入口与下游输出】供 P12 服务类及同包请求解析器调用，按原协议字节序与边界契约返回解码值或失败哨兵。
// 【线程模型与不变量】纯无状态静态方法；保持既有空值、越界、长度与末尾宽字符终止符契约不变。
// 【安全修改指南（供人类与轻量 AI 阅读）】调整边界或编码逻辑后运行 P12WireDecodersHardeningRegression、P12AllWavesRegression、P12DeepeningRegression 与 TradeCurrencyOfferRegression。

package org.jfzr.feature;

import java.nio.charset.StandardCharsets;

final class P12WireDecoders {
  private P12WireDecoders() {}

  static int readIntAt(byte[] body, int offset) {
    if (body == null || offset < 0 || (long) offset + 4L > body.length) {
      int length = body == null ? -1 : body.length;
      throw new IllegalArgumentException(
          "readIntAt out of bounds: offset=" + offset + ", length=" + length);
    }
    return (body[offset] & 0xFF)
        | ((body[offset + 1] & 0xFF) << 8)
        | ((body[offset + 2] & 0xFF) << 16)
        | ((body[offset + 3] & 0xFF) << 24);
  }

  private static int readU16(byte[] body, int offset) {
    return (body[offset] & 0xFF) | ((body[offset + 1] & 0xFF) << 8);
  }

  private static int validatedWideStringEnd(byte[] body, int offset) {
    if (body == null || offset < 0 || (long) offset + 4L > body.length) {
      return -1;
    }
    int codeUnits = readU16(body, offset);
    if (codeUnits < 1) {
      return -1;
    }
    long end = (long) offset + 2L + (long) codeUnits * 2L;
    if (end > body.length) {
      return -1;
    }
    int endOffset = (int) end;
    if (body[endOffset - 2] != 0 || body[endOffset - 1] != 0) {
      return -1;
    }
    int payloadStart = offset + 2;
    int payloadEnd = endOffset - 2;
    for (int pos = payloadStart; pos < payloadEnd; pos += 2) {
      if (body[pos] == 0 && body[pos + 1] == 0) {
        return -1;
      }
    }
    return endOffset;
  }

  static String tryReadWideString(byte[] body) {
    return tryReadWideStringAt(body, 0);
  }

  static String tryReadWideStringAt(byte[] body, int offset) {
    int end = validatedWideStringEnd(body, offset);
    if (end < 0) {
      return "";
    }
    return new String(body, offset + 2, end - offset - 4, StandardCharsets.UTF_16LE);
  }

  static int nextWideStringOffset(byte[] body, int offset) {
    return validatedWideStringEnd(body, offset);
  }
}
