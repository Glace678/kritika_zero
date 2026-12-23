// 【模块职责】依次读取导航 JSON 的符号、字符串和有限数值。
// 【上游入口与下游输出】水区目录读取器按字符推进游标；遇到格式错误保留原来的错误类型。
// 【线程模型与不变量】每个文件独立建立游标，无静态可变状态，不跨线程复用。
// 【安全修改指南】同时用长数字、复杂转义和尾随内容核对，不用近似数值替代原精度。
package org.jfzr.physics;



final class WaterZoneJsonCursor {
  final String json;

  final int length;

  int cursor;

  WaterZoneJsonCursor(String text) {
    this.json = text;
    this.length = text.length();
  }

  void ensureEof() {
    if (cursor != length) {
      throw new IllegalArgumentException("trailing content");
    }
  }

  void expect(char want) {
    if (cursor >= length || json.charAt(cursor) != want) {
      throw new IllegalArgumentException("expected " + want);
    }

    cursor++;
  }

  void skipWs() {
    while (cursor < length) {
      char c = json.charAt(cursor);
      if (c == ' ' || c == '\t' || c == '\r' || c == '\n') {
        cursor++;
      } else {
        break;
      }
    }
  }

  void skipValue() {
    skipWs();
    if (cursor >= length) {
      throw new IllegalArgumentException("unexpected eof");
    }

    char c = json.charAt(cursor);
    switch (c) {
      case '{' -> {
        cursor++;
        skipWs();
        if (cursor < length && json.charAt(cursor) == '}') {
          cursor++;
          return;
        }
        while (true) {
          skipWs();
          str();
          skipWs();
          expect(':');
          skipValue();
          skipWs();
          if (cursor >= length) {
            throw new IllegalArgumentException("unclosed obj");
          }

          char ch = json.charAt(cursor++);
          if (ch == '}') {
            return;
          }

          if (ch != ',') {
            throw new IllegalArgumentException("expected , or }");
          }
        }
      }
      case '[' -> {
        cursor++;
        skipWs();
        if (cursor < length && json.charAt(cursor) == ']') {
          cursor++;
          return;
        }
        while (true) {
          skipValue();
          skipWs();
          if (cursor >= length) {
            throw new IllegalArgumentException("unclosed arr");
          }

          char ch = json.charAt(cursor++);
          if (ch == ']') {
            return;
          }

          if (ch != ',') {
            throw new IllegalArgumentException("expected , or ]");
          }
        }
      }
      case '"' -> str();
      case 't' -> lit("true");
      case 'f' -> lit("false");
      case 'n' -> lit("null");
      default -> readDouble();
    }
  }

  String str() {
    if (cursor >= length || json.charAt(cursor) != '"') {
      throw new IllegalArgumentException("expected string");
    }

    cursor++;
    int start = cursor;
    while (cursor < length) {
      char c = json.charAt(cursor);
      if (c == '"') {
        String currentText = json.substring(start, cursor);
        cursor++;
        return currentText;
      }
      if (c == '\\') {
        break;
      }

      if (c < 0x20) {
        throw new IllegalArgumentException("control char");
      }

      cursor++;
    }
    var decoded = new StringBuilder(json.substring(start, cursor));
    while (cursor < length) {
      char c = json.charAt(cursor++);
      if (c == '"') {
        return decoded.toString();
      }

      if (c == '\\') {
        if (cursor >= length) {
          throw new IllegalArgumentException("eof in escape");
        }

        char e = json.charAt(cursor++);
        switch (e) {
          case '"', '\\', '/' -> decoded.append(e);
          case 'b' -> decoded.append('\b');
          case 'f' -> decoded.append('\f');
          case 'n' -> decoded.append('\n');
          case 'r' -> decoded.append('\r');
          case 't' -> decoded.append('\t');
          case 'u' -> {
            if (cursor + 4 > length) {
              throw new IllegalArgumentException("bad unicode");
            }

            decoded.append((char) Integer.parseInt(json, cursor, cursor + 4, 16));
            cursor += 4;
          }
          default -> throw new IllegalArgumentException("bad escape");
        }
      } else {
        if (c < 0x20) {
          throw new IllegalArgumentException("control char");
        }

        decoded.append(c);
      }
    }
    throw new IllegalArgumentException("unclosed string");
  }

  void lit(String word) {
    if (!json.regionMatches(cursor, word, 0, word.length())) {
      throw new IllegalArgumentException("bad literal");
    }

    cursor += word.length();
  }

  double readDouble() {
    int start = cursor;
    boolean neg = false;
    if (cursor < length && json.charAt(cursor) == '-') {
      neg = true;
      cursor++;
    }
    long intPart = 0;
    int digits = 0;
    while (cursor < length) {
      char c = json.charAt(cursor);
      if (c >= '0' && c <= '9') {
        intPart = intPart * 10 + (c - '0');
        digits++;
        cursor++;
      } else {
        break;
      }
    }
    if (digits == 0) {
      throw new IllegalArgumentException("bad number");
    }

    if (digits <= 15 && cursor < length && json.charAt(cursor) == '.') {
      int dot = cursor++;
      long frac = 0;
      double scale = 1.0;
      int fdigits = 0;
      while (cursor < length) {
        char c = json.charAt(cursor);
        if (c >= '0' && c <= '9') {
          if (fdigits < 15) {
            frac = frac * 10 + (c - '0');
            scale *= 10.0;
          }
          fdigits++;
          cursor++;
        } else {
          break;
        }
      }
      if (fdigits == 0) {
        throw new IllegalArgumentException("bad fraction");
      }

      if (cursor >= length || (json.charAt(cursor) != 'e' && json.charAt(cursor) != 'E')) {
        if (digits + fdigits <= 15) {
          double val = intPart + (frac / scale);
          return neg ? -val : val;
        }
        return Double.parseDouble(json.substring(start, cursor));
      }
      cursor = dot;
    } else if (digits <= 15
        && (cursor >= length
            || (json.charAt(cursor) != '.'
                && json.charAt(cursor) != 'e'
                && json.charAt(cursor) != 'E'))) {
      return neg ? -(double) intPart : (double) intPart;
    }
    return readPreciseNumber(start);
  }

  double readPreciseNumber(int start) {
    if (cursor < length && json.charAt(cursor) == '.') {
      cursor++;
      int f = 0;
      while (cursor < length && json.charAt(cursor) >= '0' && json.charAt(cursor) <= '9') {
        cursor++;
        f++;
      }
      if (f == 0) {
        throw new IllegalArgumentException("bad fraction");
      }
    }
    if (cursor < length && (json.charAt(cursor) == 'e' || json.charAt(cursor) == 'E')) {
      cursor++;
      if (cursor < length && (json.charAt(cursor) == '+' || json.charAt(cursor) == '-')) {
        cursor++;
      }

      int e = 0;
      while (cursor < length && json.charAt(cursor) >= '0' && json.charAt(cursor) <= '9') {
        cursor++;
        e++;
      }
      if (e == 0) {
        throw new IllegalArgumentException("bad exponent");
      }
    }
    return Double.parseDouble(json.substring(start, cursor));
  }
}
