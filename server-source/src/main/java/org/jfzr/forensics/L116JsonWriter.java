// 【模块职责】提供零外部依赖的 RFC 8259 确定性 JSON 字符流写入器。
// 【上游入口与下游输出】供 L116RiskReportExporter 内部调用，纯内存拼装标准 JSON 字符串。
// 【线程模型与不变量】单次导出独占实例，不共享可变状态，不触碰数据库、文件或网络。
// 【安全修改指南（供人类与轻量 AI 阅读）】严禁引入第三方 JSON 库；修改转义或精度逻辑后运行 L116RiskReportExporterTest。

package org.jfzr.forensics;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.util.List;
import java.util.Map;

/**
 * Package-private deterministic RFC 8259 JSON builder with zero external dependencies.
 */
final class L116JsonWriter {
  private static final char[] HEX = "0123456789abcdef".toCharArray();

  private final StringBuilder out;
  private final int decimalPlaces;

  L116JsonWriter(int initialCapacity, int decimalPlaces) {
    this.out = new StringBuilder(Math.max(64, initialCapacity));
    this.decimalPlaces = decimalPlaces;
  }

  void beginObject() {
    out.append('{');
  }

  void endObject() {
    out.append('}');
  }

  void beginArray() {
    out.append('[');
  }

  void endArray() {
    out.append(']');
  }

  void comma() {
    out.append(',');
  }

  void fieldName(String name) {
    writeString(name);
    out.append(':');
  }

  void fieldString(String name, String value, boolean first) {
    if (!first) {
      out.append(',');
    }
    fieldName(name);
    writeString(value);
  }

  void fieldLong(String name, long value, boolean first) {
    if (!first) {
      out.append(',');
    }
    fieldName(name);
    out.append(value);
  }

  void fieldInt(String name, int value, boolean first) {
    if (!first) {
      out.append(',');
    }
    fieldName(name);
    out.append(value);
  }

  void fieldBoolean(String name, boolean value, boolean first) {
    if (!first) {
      out.append(',');
    }
    fieldName(name);
    out.append(value);
  }

  void fieldDecimal(String name, double value, boolean first) {
    if (!first) {
      out.append(',');
    }
    fieldName(name);
    writeDecimal(value);
  }

  void writeStringArray(List<String> items) {
    out.append('[');
    for (int i = 0; i < items.size(); i++) {
      if (i > 0) {
        out.append(',');
      }
      writeString(items.get(i));
    }
    out.append(']');
  }

  void writeIntMap(Map<String, Integer> orderedMap) {
    out.append('{');
    boolean first = true;
    for (Map.Entry<String, Integer> entry : orderedMap.entrySet()) {
      fieldInt(entry.getKey(), entry.getValue(), first);
      first = false;
    }
    out.append('}');
  }

  void writeDecimal(double value) {
    if (!Double.isFinite(value)) {
      throw new IllegalArgumentException("Non-finite number cannot be serialized to JSON: " + value);
    }
    double normalized = value == 0.0d ? 0.0d : value;
    BigDecimal scaled =
        BigDecimal.valueOf(normalized).setScale(decimalPlaces, RoundingMode.HALF_UP);
    if (scaled.signum() == 0) {
      scaled = BigDecimal.ZERO.setScale(decimalPlaces, RoundingMode.HALF_UP);
    }
    out.append(scaled.toPlainString());
  }

  void writeString(String value) {
    if (value == null) {
      out.append("null");
      return;
    }
    out.append('"');
    int len = value.length();
    for (int i = 0; i < len; i++) {
      char ch = value.charAt(i);
      if (Character.isHighSurrogate(ch)) {
        i = appendHighSurrogate(value, i, len, ch);
      } else if (Character.isLowSurrogate(ch)) {
        appendUnicodeEscape(ch);
      } else {
        appendEscapedChar(ch);
      }
    }
    out.append('"');
  }

  private int appendHighSurrogate(String value, int index, int len, char high) {
    if (index + 1 < len && Character.isLowSurrogate(value.charAt(index + 1))) {
      out.append(high).append(value.charAt(index + 1));
      return index + 1;
    }
    appendUnicodeEscape(high);
    return index;
  }

  private void appendEscapedChar(char ch) {
    switch (ch) {
      case '"' -> out.append("\\\"");
      case '\\' -> out.append("\\\\");
      case '\b' -> out.append("\\b");
      case '\f' -> out.append("\\f");
      case '\n' -> out.append("\\n");
      case '\r' -> out.append("\\r");
      case '\t' -> out.append("\\t");
      default -> {
        if (ch < 0x20) {
          appendUnicodeEscape(ch);
        } else {
          out.append(ch);
        }
      }
    }
  }

  private void appendUnicodeEscape(char ch) {
    out.append("\\u")
        .append(HEX[(ch >>> 12) & 0x0F])
        .append(HEX[(ch >>> 8) & 0x0F])
        .append(HEX[(ch >>> 4) & 0x0F])
        .append(HEX[ch & 0x0F]);
  }

  @Override
  public String toString() {
    return out.toString();
  }
}
