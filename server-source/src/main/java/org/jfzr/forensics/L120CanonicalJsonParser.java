// 【模块职责】严格 RFC 8259 递归下降 JSON 解析器，防重复键、尾随垃圾与超深嵌套。
// 【上游入口与下游输出】仅由 L120CanonicalJson 构造并调用；返回 TreeMap、ArrayList、标量或抛出 JsonSyntaxException。
// 【线程模型与不变量】每次解析创建独立实例，不跨线程共享；嵌套深度严格受 maxDepth 限制。
// 【安全修改指南（供人类与轻量 AI 阅读）】调整数字或转义语法时须同步运行 L120EvidenceBundleExporterTest 验证畸形输入拒绝。
package org.jfzr.forensics;

import java.math.BigDecimal;
import java.math.BigInteger;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import org.jfzr.forensics.L120CanonicalJson.JsonSyntaxException;

/** Strict RFC 8259 recursive-descent JSON parser. */
final class L120CanonicalJsonParser {
  private final String input;
  private final int length;
  private final int maxDepth;
  private int pos;

  L120CanonicalJsonParser(String input, int maxDepth) {
    this.input = input;
    this.length = input.length();
    this.maxDepth = maxDepth;
    this.pos = 0;
  }

  Object parseRoot() {
    skipWhitespace();
    if (pos >= length) {
      throw new JsonSyntaxException("empty_json");
    }
    Object value = parseValue(0);
    skipWhitespace();
    if (pos != length) {
      throw new JsonSyntaxException("trailing_characters_at:" + pos);
    }
    return value;
  }

  private Object parseValue(int depth) {
    skipWhitespace();
    if (pos >= length) {
      throw new JsonSyntaxException("unexpected_eof_at:" + pos);
    }
    char ch = input.charAt(pos);
    return switch (ch) {
      case '{' -> parseObject(depth);
      case '[' -> parseArray(depth);
      case '"' -> parseString();
      case 't' -> parseLiteral("true", Boolean.TRUE);
      case 'f' -> parseLiteral("false", Boolean.FALSE);
      case 'n' -> parseLiteral("null", null);
      default -> {
        if (ch == '-' || (ch >= '0' && ch <= '9')) {
          yield parseNumber();
        }
        throw new JsonSyntaxException("unexpected_char_at:" + pos);
      }
    };
  }

  private Map<String, Object> parseObject(int depth) {
    ensureDepth(depth);
    pos++;
    skipWhitespace();
    TreeMap<String, Object> map = new TreeMap<>();
    if (peek('}')) {
      pos++;
      return map;
    }
    while (true) {
      parseObjectEntry(map, depth + 1);
      skipWhitespace();
      if (peek('}')) {
        pos++;
        return map;
      }
      expect(',');
      skipWhitespace();
    }
  }

  private void parseObjectEntry(TreeMap<String, Object> map, int nextDepth) {
    if (!peek('"')) {
      throw new JsonSyntaxException("expected_object_key_at:" + pos);
    }
    String key = parseString();
    if (map.containsKey(key)) {
      throw new JsonSyntaxException("duplicate_object_key:" + key);
    }
    skipWhitespace();
    expect(':');
    Object value = parseValue(nextDepth);
    map.put(key, value);
  }

  private List<Object> parseArray(int depth) {
    ensureDepth(depth);
    pos++;
    skipWhitespace();
    List<Object> list = new ArrayList<>();
    if (peek(']')) {
      pos++;
      return list;
    }
    while (true) {
      list.add(parseValue(depth + 1));
      skipWhitespace();
      if (peek(']')) {
        pos++;
        return list;
      }
      expect(',');
      skipWhitespace();
    }
  }

  private String parseString() {
    expect('"');
    StringBuilder out = new StringBuilder();
    while (pos < length) {
      char ch = input.charAt(pos++);
      if (ch == '"') {
        return out.toString();
      }
      if (ch == '\\') {
        out.append(parseEscape());
        continue;
      }
      if (ch < 0x20) {
        throw new JsonSyntaxException("unescaped_control_char_at:" + (pos - 1));
      }
      out.append(ch);
    }
    throw new JsonSyntaxException("unterminated_string");
  }

  private char parseEscape() {
    if (pos >= length) {
      throw new JsonSyntaxException("unterminated_escape");
    }
    char esc = input.charAt(pos++);
    return switch (esc) {
      case '"' -> '"';
      case '\\' -> '\\';
      case '/' -> '/';
      case 'b' -> '\b';
      case 'f' -> '\f';
      case 'n' -> '\n';
      case 'r' -> '\r';
      case 't' -> '\t';
      case 'u' -> parseUnicodeEscape();
      default -> throw new JsonSyntaxException("invalid_escape_at:" + (pos - 1));
    };
  }

  private char parseUnicodeEscape() {
    if (pos + 4 > length) {
      throw new JsonSyntaxException("short_unicode_escape_at:" + pos);
    }
    int code = 0;
    for (int i = 0; i < 4; i++) {
      int digit = Character.digit(input.charAt(pos++), 16);
      if (digit < 0) {
        throw new JsonSyntaxException("invalid_hex_digit_at:" + (pos - 1));
      }
      code = (code << 4) | digit;
    }
    return (char) code;
  }

  private Number parseNumber() {
    int start = pos;
    if (peek('-')) {
      pos++;
    }
    scanIntegerPart();
    boolean isDecimal = scanFractionPart();
    if (scanExponentPart()) {
      isDecimal = true;
    }
    String token = input.substring(start, pos);
    return isDecimal ? parseDecimalToken(token) : parseIntegerToken(token);
  }

  private void scanIntegerPart() {
    if (pos >= length) {
      throw new JsonSyntaxException("invalid_number_at:" + pos);
    }
    char first = input.charAt(pos);
    if (first == '0') {
      pos++;
      if (pos < length && isDigit(input.charAt(pos))) {
        throw new JsonSyntaxException("leading_zero_in_number_at:" + pos);
      }
      return;
    }
    if (first < '1' || first > '9') {
      throw new JsonSyntaxException("invalid_number_digit_at:" + pos);
    }
    while (pos < length && isDigit(input.charAt(pos))) {
      pos++;
    }
  }

  private boolean scanFractionPart() {
    if (!peek('.')) {
      return false;
    }
    pos++;
    int digitsStart = pos;
    while (pos < length && isDigit(input.charAt(pos))) {
      pos++;
    }
    if (pos == digitsStart) {
      throw new JsonSyntaxException("missing_fraction_digits_at:" + pos);
    }
    return true;
  }

  private boolean scanExponentPart() {
    if (!peek('e') && !peek('E')) {
      return false;
    }
    pos++;
    if (peek('+') || peek('-')) {
      pos++;
    }
    int digitsStart = pos;
    while (pos < length && isDigit(input.charAt(pos))) {
      pos++;
    }
    if (pos == digitsStart) {
      throw new JsonSyntaxException("missing_exponent_digits_at:" + pos);
    }
    return true;
  }

  private Number parseIntegerToken(String token) {
    try {
      return Long.parseLong(token);
    } catch (NumberFormatException overflow) {
      return new BigInteger(token);
    }
  }

  private Number parseDecimalToken(String token) {
    try {
      BigDecimal bd = new BigDecimal(token);
      L120CanonicalJson.formatDecimal(bd);
      return bd;
    } catch (NumberFormatException ex) {
      throw new JsonSyntaxException("invalid_decimal:" + token, ex);
    }
  }

  private Object parseLiteral(String expected, Object result) {
    if (!input.startsWith(expected, pos)) {
      throw new JsonSyntaxException("invalid_literal_at:" + pos);
    }
    pos += expected.length();
    return result;
  }

  private void ensureDepth(int depth) {
    if (depth >= maxDepth) {
      throw new JsonSyntaxException("max_nesting_depth_exceeded:" + maxDepth);
    }
  }

  private void skipWhitespace() {
    while (pos < length) {
      char ch = input.charAt(pos);
      if (ch == ' ' || ch == '\t' || ch == '\r' || ch == '\n') {
        pos++;
      } else {
        return;
      }
    }
  }

  private boolean peek(char expected) {
    return pos < length && input.charAt(pos) == expected;
  }

  private void expect(char expected) {
    if (pos >= length || input.charAt(pos) != expected) {
      throw new JsonSyntaxException("expected_" + expected + "_at:" + pos);
    }
    pos++;
  }

  private static boolean isDigit(char ch) {
    return ch >= '0' && ch <= '9';
  }
}
