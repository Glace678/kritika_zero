// 【模块职责】提供 L120 证据包的规范化 JSON 序列化、无第三方依赖解析及 SHA-256/HMAC 校验原语。
// 【上游入口与下游输出】L120EvidenceBundleExporter 与 Verifier 调用本类完成序列化、解析与摘要计算。
// 【线程模型与不变量】所有方法无状态且线程安全；规范化序列化按键字典序输出，拒绝非有限浮点数。
// 【安全修改指南（供人类与轻量 AI 阅读）】修改转义或数字格式后需运行 L120EvidenceBundleExporterTest 验证摘要一致性。

package org.jfzr.forensics;

import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.TreeMap;
import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;

/** 规范化 JSON（Canonical JSON）编解码与哈希工具，不依赖外部 JSON 库。 */
final class L120EvidenceBundleCanonicalJson {
  private static final int MAX_DEPTH = 32;

  private L120EvidenceBundleCanonicalJson() {}

  /** 将 Map/List/String/Number/Boolean/null 编码为确定性 Canonical JSON。 */
  static String encode(Object value) {
    StringBuilder sb = new StringBuilder(256);
    writeValue(sb, value);
    return sb.toString();
  }

  private static void writeValue(StringBuilder sb, Object value) {
    if (value == null) {
      sb.append("null");
    } else if (value instanceof Boolean b) {
      sb.append(b ? "true" : "false");
    } else if (value instanceof Integer || value instanceof Long) {
      sb.append(value);
    } else if (value instanceof Number n) {
      double d = n.doubleValue();
      if (!Double.isFinite(d)) {
        throw new IllegalArgumentException("non-finite number");
      }
      sb.append(d == 0.0 ? "0.0" : Double.toString(d));
    } else if (value instanceof String s) {
      writeString(sb, s);
    } else if (value instanceof Map<?, ?> map) {
      writeMap(sb, map);
    } else if (value instanceof Iterable<?> list) {
      writeList(sb, list);
    } else {
      throw new IllegalArgumentException("unsupported type: " + value.getClass().getName());
    }
  }

  private static void writeMap(StringBuilder sb, Map<?, ?> map) {
    TreeMap<String, Object> sorted = new TreeMap<>();
    for (Map.Entry<?, ?> entry : map.entrySet()) {
      sorted.put(String.valueOf(entry.getKey()), entry.getValue());
    }
    sb.append('{');
    boolean first = true;
    for (Map.Entry<String, Object> entry : sorted.entrySet()) {
      if (!first) {
        sb.append(',');
      }
      first = false;
      writeString(sb, entry.getKey());
      sb.append(':');
      writeValue(sb, entry.getValue());
    }
    sb.append('}');
  }

  private static void writeList(StringBuilder sb, Iterable<?> list) {
    sb.append('[');
    boolean first = true;
    for (Object item : list) {
      if (!first) {
        sb.append(',');
      }
      first = false;
      writeValue(sb, item);
    }
    sb.append(']');
  }

  private static void writeString(StringBuilder sb, String s) {
    sb.append('"');
    for (int i = 0; i < s.length(); i++) {
      char c = s.charAt(i);
      if (c == '"' || c == '\\') {
        sb.append('\\').append(c);
      } else if (c == '\b') {
        sb.append("\\b");
      } else if (c == '\f') {
        sb.append("\\f");
      } else if (c == '\n') {
        sb.append("\\n");
      } else if (c == '\r') {
        sb.append("\\r");
      } else if (c == '\t') {
        sb.append("\\t");
      } else if (c < 0x20) {
        sb.append(String.format(Locale.ROOT, "\\u%04x", (int) c));
      } else {
        sb.append(c);
      }
    }
    sb.append('"');
  }

  /** 计算 UTF-8 字符串的 SHA-256 小写十六进制摘要。 */
  static String sha256Hex(String input) {
    try {
      MessageDigest md = MessageDigest.getInstance("SHA-256");
      return HexFormat.of().formatHex(md.digest(input.getBytes(StandardCharsets.UTF_8)));
    } catch (GeneralSecurityException ex) {
      throw new IllegalStateException("SHA-256 unavailable", ex);
    }
  }

  /** 计算 HmacSHA256 小写十六进制摘要。 */
  static String hmacSha256Hex(byte[] key, String input) {
    try {
      Mac mac = Mac.getInstance("HmacSHA256");
      mac.init(new SecretKeySpec(key, "HmacSHA256"));
      return HexFormat.of().formatHex(mac.doFinal(input.getBytes(StandardCharsets.UTF_8)));
    } catch (GeneralSecurityException ex) {
      throw new IllegalStateException("HmacSHA256 unavailable", ex);
    }
  }

  /** 恒定时间摘要比对，避免时序侧信道。 */
  static boolean constantTimeEquals(String a, String b) {
    if (a == null || b == null) {
      return false;
    }
    return MessageDigest.isEqual(
        a.getBytes(StandardCharsets.UTF_8), b.getBytes(StandardCharsets.UTF_8));
  }

  /** 严格解析 JSON 文本，拒绝尾随垃圾字符。 */
  static Object parse(String text) {
    if (text == null || text.isBlank()) {
      throw new IllegalArgumentException("empty json");
    }
    Parser parser = new Parser(text);
    Object value = parser.parseValue(0);
    parser.skipWhitespace();
    if (!parser.isEnd()) {
      throw new IllegalArgumentException("trailing json tokens at " + parser.pos);
    }
    return value;
  }

  private static final class Parser {
    private final String text;
    private int pos;

    Parser(String text) {
      this.text = text;
    }

    boolean isEnd() {
      return pos >= text.length();
    }

    void skipWhitespace() {
      while (pos < text.length() && Character.isWhitespace(text.charAt(pos))) {
        pos++;
      }
    }

    Object parseValue(int depth) {
      if (depth > MAX_DEPTH) {
        throw new IllegalArgumentException("json depth exceeded");
      }
      skipWhitespace();
      if (isEnd()) {
        throw new IllegalArgumentException("unexpected eof");
      }
      char c = text.charAt(pos);
      if (c == '{') {
        return parseObject(depth + 1);
      } else if (c == '[') {
        return parseArray(depth + 1);
      } else if (c == '"') {
        return parseString();
      } else if (c == 't' || c == 'f') {
        return parseBoolean();
      } else if (c == 'n') {
        return parseNull();
      } else if (c == '-' || (c >= '0' && c <= '9')) {
        return parseNumber();
      }
      throw new IllegalArgumentException("unexpected char '" + c + "' at " + pos);
    }

    private Map<String, Object> parseObject(int depth) {
      pos++;
      Map<String, Object> map = new LinkedHashMap<>();
      skipWhitespace();
      if (!isEnd() && text.charAt(pos) == '}') {
        pos++;
        return map;
      }
      while (true) {
        skipWhitespace();
        if (isEnd() || text.charAt(pos) != '"') {
          throw new IllegalArgumentException("expected key at " + pos);
        }
        String key = parseString();
        skipWhitespace();
        expect(':');
        map.put(key, parseValue(depth));
        skipWhitespace();
        if (consumeIf('}')) {
          return map;
        }
        expect(',');
      }
    }

    private List<Object> parseArray(int depth) {
      pos++;
      List<Object> list = new ArrayList<>();
      skipWhitespace();
      if (!isEnd() && text.charAt(pos) == ']') {
        pos++;
        return list;
      }
      while (true) {
        list.add(parseValue(depth));
        skipWhitespace();
        if (consumeIf(']')) {
          return list;
        }
        expect(',');
      }
    }

    private String parseString() {
      expect('"');
      StringBuilder sb = new StringBuilder();
      while (!isEnd()) {
        char c = text.charAt(pos++);
        if (c == '"') {
          return sb.toString();
        }
        if (c == '\\') {
          sb.append(parseEscape());
        } else if (c < 0x20) {
          throw new IllegalArgumentException("unescaped control char at " + pos);
        } else {
          sb.append(c);
        }
      }
      throw new IllegalArgumentException("unterminated string");
    }

    private char parseEscape() {
      if (isEnd()) {
        throw new IllegalArgumentException("unterminated escape");
      }
      char esc = text.charAt(pos++);
      return switch (esc) {
        case '"', '\\', '/' -> esc;
        case 'b' -> '\b';
        case 'f' -> '\f';
        case 'n' -> '\n';
        case 'r' -> '\r';
        case 't' -> '\t';
        case 'u' -> parseUnicodeEscape();
        default -> throw new IllegalArgumentException("invalid escape \\" + esc);
      };
    }

    private char parseUnicodeEscape() {
      if (pos + 4 > text.length()) {
        throw new IllegalArgumentException("truncated unicode escape");
      }
      String hex = text.substring(pos, pos + 4);
      pos += 4;
      return (char) Integer.parseInt(hex, 16);
    }

    private Boolean parseBoolean() {
      if (text.startsWith("true", pos)) {
        pos += 4;
        return Boolean.TRUE;
      }
      if (text.startsWith("false", pos)) {
        pos += 5;
        return Boolean.FALSE;
      }
      throw new IllegalArgumentException("invalid boolean at " + pos);
    }

    private Object parseNull() {
      if (text.startsWith("null", pos)) {
        pos += 4;
        return null;
      }
      throw new IllegalArgumentException("invalid null at " + pos);
    }

    private Number parseNumber() {
      int start = pos;
      if (text.charAt(pos) == '-') {
        pos++;
      }
      boolean isFloat = scanDigitsAndFraction();
      String raw = text.substring(start, pos);
      if (isFloat) {
        double d = Double.parseDouble(raw);
        if (!Double.isFinite(d)) {
          throw new IllegalArgumentException("non-finite number: " + raw);
        }
        return d;
      }
      return Long.parseLong(raw);
    }

    private boolean scanDigitsAndFraction() {
      boolean isFloat = false;
      while (!isEnd() && isDigit(text.charAt(pos))) {
        pos++;
      }
      if (!isEnd() && text.charAt(pos) == '.') {
        isFloat = true;
        pos++;
        while (!isEnd() && isDigit(text.charAt(pos))) {
          pos++;
        }
      }
      if (!isEnd() && (text.charAt(pos) == 'e' || text.charAt(pos) == 'E')) {
        isFloat = true;
        pos++;
        if (!isEnd() && (text.charAt(pos) == '+' || text.charAt(pos) == '-')) {
          pos++;
        }
        while (!isEnd() && isDigit(text.charAt(pos))) {
          pos++;
        }
      }
      return isFloat;
    }

    private boolean isDigit(char c) {
      return c >= '0' && c <= '9';
    }

    private void expect(char expected) {
      if (isEnd() || text.charAt(pos) != expected) {
        throw new IllegalArgumentException("expected '" + expected + "' at " + pos);
      }
      pos++;
    }

    private boolean consumeIf(char expected) {
      if (!isEnd() && text.charAt(pos) == expected) {
        pos++;
        return true;
      }
      return false;
    }
  }
}
