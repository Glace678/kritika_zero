// 【模块职责】集中提供 org.jfzr.feature 包内共享的小端 4 字节整数与 UTF-16LE 宽字符解码方法。
// 【上游入口与下游输出】供 P12 服务类及同包请求解析器调用，按原协议字节序与边界契约返回解码值或失败哨兵。
// 【线程模型与不变量】纯无状态静态方法；保持既有空值、越界、长度与末尾宽字符终止符契约不变。
// 【安全修改指南（供人类与轻量 AI 阅读）】调整边界或编码逻辑后运行 P12AllWavesRegression、P12DeepeningRegression 与 TradeCurrencyOfferRegression。

package org.jfzr.feature;

import java.nio.charset.StandardCharsets;

final class P12WireDecoders {
  private P12WireDecoders() {}

  static int readIntAt(byte[] body, int offset) {
    return (body[offset] & 0xFF)
        | ((body[offset + 1] & 0xFF) << 8)
        | ((body[offset + 2] & 0xFF) << 16)
        | ((body[offset + 3] & 0xFF) << 24);
  }

  private static int readU16(byte[] body, int offset) {
    return (body[offset] & 0xFF) | ((body[offset + 1] & 0xFF) << 8);
  }

  static String tryReadWideString(byte[] body) {
    return tryReadWideStringAt(body, 0);
  }

  static String tryReadWideStringAt(byte[] body, int offset) {
    if (body == null || offset < 0 || offset + 4 > body.length) {
      return "";
    }
    int codeUnits = readU16(body, offset);
    if (codeUnits < 1 || offset + 2 + codeUnits * 2 > body.length) {
      return "";
    }
    return new String(body, offset + 2, (codeUnits - 1) * 2, StandardCharsets.UTF_16LE);
  }

  static int nextWideStringOffset(byte[] body, int offset) {
    if (body == null || offset < 0 || offset + 2 > body.length) {
      return -1;
    }
    int codeUnits = readU16(body, offset);
    int next = offset + 2 + codeUnits * 2;
    return codeUnits >= 1 && next <= body.length ? next : -1;
  }
}
