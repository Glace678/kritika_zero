// 【模块职责】把数据库回执中的单个文本值按 JSON 字符串规则写入现有缓冲。
// 【上游入口与下游输出】供银行快照和赛季结算共用；只写一个带引号的值，不重排其余字段。
// 【线程模型与不变量】无共享状态；空文本按既有回执规则写空串；保留 Unicode，转义引号、反斜杠及 U+0000 至 U+001F。
// 【安全修改指南】验证有控制字符的名字可往返，普通回执和原银行快照逐字节不变。
package org.jfzr.util;

public final class JsonStrings {
  private JsonStrings() {}

  public static void appendQuoted(StringBuilder output, String value) {
    output.append('"');
    if (value != null) {
      for (int offset = 0; offset < value.length(); offset++) {
        appendCharacter(output, value.charAt(offset));
      }
    }
    output.append('"');
  }

  private static void appendCharacter(StringBuilder output, char character) {
    switch (character) {
      case '"' -> output.append("\\\"");
      case '\\' -> output.append("\\\\");
      case '\b' -> output.append("\\b");
      case '\f' -> output.append("\\f");
      case '\n' -> output.append("\\n");
      case '\r' -> output.append("\\r");
      case '\t' -> output.append("\\t");
      default -> {
        if (character >= 0x20) {
          output.append(character);
          return;
        }
        output.append("\\u00")
            .append(Character.forDigit(character >>> 4, 16))
            .append(Character.forDigit(character & 15, 16));
      }
    }
  }
}
