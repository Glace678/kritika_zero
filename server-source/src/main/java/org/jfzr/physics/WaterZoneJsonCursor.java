// 【模块职责】依次读取导航 JSON 的符号、字符串和有限数值。
// 【上游入口与下游输出】水区目录读取器按字符推进游标；遇到格式错误保留原来的错误类型。
// 【线程模型与不变量】每个文件独立建立游标，无静态可变状态，不跨线程复用。
// 【安全修改指南】同时用长数字、复杂转义和尾随内容核对，不用近似数值替代原精度。
package org.jfzr.physics;

final class WaterZoneJsonCursor {
  // Up to 15 decimal digits fit exactly in both a long and a double before the single division.
  private static final long[] DECIMAL_SCALE = {
    1L, 10L, 100L, 1_000L, 10_000L, 100_000L, 1_000_000L, 10_000_000L,
    100_000_000L, 1_000_000_000L, 10_000_000_000L, 100_000_000_000L,
    1_000_000_000_000L, 10_000_000_000_000L, 100_000_000_000_000L, 1_000_000_000_000_000L
  };

  private static final int MAX_SKIP_DEPTH = 64;

  final String json;
  final int length;
  int cursor;

  WaterZoneJsonCursor(String text) {
    json = text;
    length = text.length();
  }

  void ensureEof() {
    if (cursor != length) {
      throw new IllegalArgumentException("trailing content");
    }
  }

  private boolean take(char wanted) {
    if (cursor == length || json.charAt(cursor) != wanted) {
      return false;
    }
    cursor++;
    return true;
  }

  void expect(char wanted) {
    if (!take(wanted)) {
      throw new IllegalArgumentException("expected " + wanted);
    }
  }

  void skipWs() {
    while (cursor < length) {
      char next = json.charAt(cursor);
      if (next != ' ' && next != '\t' && next != '\r' && next != '\n') {
        return;
      }
      cursor++;
    }
  }

  void skipValue() {
    skipValue(0);
  }

  private void skipValue(int depth) {
    skipWs();
    if (cursor == length) {
      throw new IllegalArgumentException("unexpected eof");
    }
    switch (json.charAt(cursor)) {
      case '{' -> skipContainer('}', depth);
      case '[' -> skipContainer(']', depth);
      case '"' -> str();
      case 't' -> lit("true");
      case 'f' -> lit("false");
      case 'n' -> lit("null");
      default -> readDouble();
    }
  }

  private void skipContainer(char end, int depth) {
    if (depth >= MAX_SKIP_DEPTH) {
      throw new IllegalArgumentException("json nesting too deep");
    }
    cursor++;
    skipWs();
    if (take(end)) {
      return;
    }
    while (true) {
      if (end == '}') {
        skipWs();
        str();
        skipWs();
        expect(':');
      }
      skipValue(depth + 1);
      skipWs();
      if (cursor == length) {
        throw new IllegalArgumentException(end == '}' ? "unclosed obj" : "unclosed arr");
      }
      char delimiter = json.charAt(cursor++);
      if (delimiter == end) {
        return;
      }
      if (delimiter != ',') {
        throw new IllegalArgumentException("expected , or " + end);
      }
    }
  }

  String str() {
    if (!take('"')) {
      throw new IllegalArgumentException("expected string");
    }
    int start = cursor;
    while (cursor < length) {
      char next = json.charAt(cursor);
      if (next == '"') {
        String value = json.substring(start, cursor);
        cursor++;
        return value;
      }
      if (next == '\\') {
        return escapedString(start);
      }
      requirePrintable(next);
      cursor++;
    }
    throw new IllegalArgumentException("unclosed string");
  }

  private String escapedString(int start) {
    var result = new StringBuilder(json.substring(start, cursor));
    while (cursor < length) {
      char next = json.charAt(cursor++);
      if (next == '"') {
        return result.toString();
      }
      if (next == '\\') {
        result.append(readEscape());
      } else {
        requirePrintable(next);
        result.append(next);
      }
    }
    throw new IllegalArgumentException("unclosed string");
  }

  private static void requirePrintable(char next) {
    if (next < 0x20) {
      throw new IllegalArgumentException("control char");
    }
  }

  private char readEscape() {
    if (cursor == length) {
      throw new IllegalArgumentException("eof in escape");
    }
    char symbol = json.charAt(cursor++);
    return switch (symbol) {
      case '"', '\\', '/' -> symbol;
      case 'b' -> '\b';
      case 'f' -> '\f';
      case 'n' -> '\n';
      case 'r' -> '\r';
      case 't' -> '\t';
      case 'u' -> unicodeEscape();
      default -> throw new IllegalArgumentException("bad escape");
    };
  }

  private char unicodeEscape() {
    if (length - cursor < 4) {
      throw new IllegalArgumentException("bad unicode");
    }
    int value = 0;
    for (int i = 0; i < 4; i++) {
      char ch = json.charAt(cursor + i);
      if (!isHexDigit(ch)) {
        throw new IllegalArgumentException("bad unicode");
      }
      value = (value << 4) | Character.digit(ch, 16);
    }
    cursor += 4;
    return (char) value;
  }

  private static boolean isHexDigit(char ch) {
    return (ch >= '0' && ch <= '9')
        || (ch >= 'a' && ch <= 'f')
        || (ch >= 'A' && ch <= 'F');
  }

  void lit(String word) {
    if (!json.regionMatches(cursor, word, 0, word.length())) {
      throw new IllegalArgumentException("bad literal");
    }
    cursor += word.length();
  }

  double readDouble() {
    int start = cursor;
    boolean negative = take('-');
    int integerStart = cursor;
    long digits = decimalDigits(0);
    int integerLength = cursor - integerStart;
    if (integerLength == 0) {
      throw new IllegalArgumentException("bad number");
    }
    int fractionLength = 0;
    if (take('.')) {
      int fractionStart = cursor;
      digits = decimalDigits(digits);
      fractionLength = cursor - fractionStart;
      if (fractionLength == 0) {
        throw new IllegalArgumentException("bad fraction");
      }
    }
    if (take('e') || take('E')) {
      readExponent();
      return Double.parseDouble(json.substring(start, cursor));
    }
    if (integerLength + fractionLength >= DECIMAL_SCALE.length) {
      return Double.parseDouble(json.substring(start, cursor));
    }
    double value = (double) digits / DECIMAL_SCALE[fractionLength];
    return negative ? -value : value;
  }

  private long decimalDigits(long value) {
    while (cursor < length) {
      char next = json.charAt(cursor);
      if (next < '0' || next > '9') {
        break;
      }
      // Long inputs use Double.parseDouble from the original text, not this accumulator.
      value = value * 10 + (next - '0');
      cursor++;
    }
    return value;
  }

  private void readExponent() {
    if (!take('+')) {
      take('-');
    }
    int start = cursor;
    decimalDigits(0);
    if (cursor == start) {
      throw new IllegalArgumentException("bad exponent");
    }
  }
}
