// 【模块职责】提供确定性规范化 JSON 序列化与最小解析器，保障字节级一致的哈希封签与离线验签。
// 【上游入口与下游输出】L120EvidenceBundleExporter 与 L120BundleIntegrity_PR1443 调用；输出键序稳定的 UTF-8 JSON 或结构化对象。
// 【线程模型与不变量】无共享可变状态，线程安全；拒绝 NaN/Infinity，所有 Map 按字典序键排序输出。
// 【安全修改指南（供人类与轻量 AI 阅读）】保持数字与转义往返一致；修改后运行 L120EvidenceBundleExporterTest_PR1443 验证。

package org.jfzr.forensics;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.TreeMap;

/** Deterministic Canonical JSON serializer and parser for L120 forensic bundles. */
public final class L120CanonicalJson_PR1443 {
  private L120CanonicalJson_PR1443() {}

  public static String toJson(Object value) {
    StringBuilder out = new StringBuilder();
    writeValue(out, value);
    return out.toString();
  }

  public static Object parse(String json) {
    if (json == null) {
      throw new IllegalArgumentException("json must not be null");
    }
    Parser parser = new Parser(json);
    Object value = parser.readValue();
    parser.skipWhitespace();
    if (!parser.isEnd()) {
      throw new IllegalArgumentException("unexpected trailing JSON content at " + parser.pos);
    }
    return value;
  }

  @SuppressWarnings("unchecked")
  public static Map<String, Object> parseObject(String json) {
    Object parsed = parse(json);
    if (!(parsed instanceof Map<?, ?>)) {
      throw new IllegalArgumentException("expected JSON object");
    }
    return (Map<String, Object>) parsed;
  }

  private static void writeValue(StringBuilder out, Object value) {
    if (value == null) {
      out.append("null");
      return;
    }
    if (value instanceof Boolean bool) {
      out.append(bool.booleanValue() ? "true" : "false");
      return;
    }
    if (value instanceof Number num) {
      writeNumber(out, num);
      return;
    }
    if (value instanceof String str) {
      writeString(out, str);
      return;
    }
    if (value instanceof Map<?, ?> map) {
      writeMap(out, map);
      return;
    }
    if (value instanceof Iterable<?> seq) {
      writeList(out, seq);
      return;
    }
    writeString(out, value.toString());
  }

  private static void writeNumber(StringBuilder out, Number num) {
    if (num instanceof Double d) {
      if (!Double.isFinite(d)) {
        throw new IllegalArgumentException("non-finite double in canonical JSON");
      }
      double normalized = d == 0.0 ? 0.0 : d;
      out.append(Double.toString(normalized));
      return;
    }
    if (num instanceof Float f) {
      if (!Float.isFinite(f)) {
        throw new IllegalArgumentException("non-finite float in canonical JSON");
      }
      double normalized = f == 0.0f ? 0.0 : f.doubleValue();
      out.append(Double.toString(normalized));
      return;
    }
    out.append(num.longValue());
  }

  private static void writeMap(StringBuilder out, Map<?, ?> map) {
    TreeMap<String, Object> sorted = new TreeMap<>();
    for (Map.Entry<?, ?> entry : map.entrySet()) {
      sorted.put(String.valueOf(entry.getKey()), entry.getValue());
    }
    out.append('{');
    boolean first = true;
    for (Map.Entry<String, Object> entry : sorted.entrySet()) {
      if (!first) {
        out.append(',');
      }
      first = false;
      writeString(out, entry.getKey());
      out.append(':');
      writeValue(out, entry.getValue());
    }
    out.append('}');
  }

  private static void writeList(StringBuilder out, Iterable<?> seq) {
    out.append('[');
    boolean first = true;
    for (Object item : seq) {
      if (!first) {
        out.append(',');
      }
      first = false;
      writeValue(out, item);
    }
    out.append(']');
  }

  private static void writeString(StringBuilder out, String text) {
    out.append('"');
    for (int i = 0; i < text.length(); i++) {
      appendEscapedChar(out, text.charAt(i));
    }
    out.append('"');
  }

  private static void appendEscapedChar(StringBuilder out, char ch) {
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
          out.append(String.format(Locale.ROOT, "\\u%04x", (int) ch));
        } else {
          out.append(ch);
        }
      }
    }
  }

  private static final class Parser {
    private final String src;
    private int pos;

    Parser(String src) {
      this.src = src;
    }

    boolean isEnd() {
      return pos >= src.length();
    }

    void skipWhitespace() {
      while (pos < src.length() && isWs(src.charAt(pos))) {
        pos++;
      }
    }

    private static boolean isWs(char c) {
      return c == ' ' || c == '\t' || c == '\r' || c == '\n';
    }

    Object readValue() {
      skipWhitespace();
      if (isEnd()) {
        throw new IllegalArgumentException("unexpected end of JSON");
      }
      char c = src.charAt(pos);
      return switch (c) {
        case '{' -> readObject();
        case '[' -> readArray();
        case '"' -> readString();
        case 't' -> readLiteral("true", Boolean.TRUE);
        case 'f' -> readLiteral("false", Boolean.FALSE);
        case 'n' -> readLiteral("null", null);
        default -> readNumber();
      };
    }

    private Map<String, Object> readObject() {
      pos++;
      Map<String, Object> map = new LinkedHashMap<>();
      skipWhitespace();
      if (!isEnd() && src.charAt(pos) == '}') {
        pos++;
        return map;
      }
      while (true) {
        skipWhitespace();
        String key = readString();
        skipWhitespace();
        expect(':');
        map.put(key, readValue());
        skipWhitespace();
        if (consumeIf('}')) {
          return map;
        }
        expect(',');
      }
    }

    private List<Object> readArray() {
      pos++;
      List<Object> list = new ArrayList<>();
      skipWhitespace();
      if (!isEnd() && src.charAt(pos) == ']') {
        pos++;
        return list;
      }
      while (true) {
        list.add(readValue());
        skipWhitespace();
        if (consumeIf(']')) {
          return list;
        }
        expect(',');
      }
    }

    private String readString() {
      expect('"');
      StringBuilder out = new StringBuilder();
      while (!isEnd()) {
        char c = src.charAt(pos++);
        if (c == '"') {
          return out.toString();
        }
        if (c == '\\') {
          out.append(readEscape());
        } else {
          out.append(c);
        }
      }
      throw new IllegalArgumentException("unterminated JSON string");
    }

    private char readEscape() {
      if (isEnd()) {
        throw new IllegalArgumentException("unterminated escape sequence");
      }
      char c = src.charAt(pos++);
      return switch (c) {
        case '"', '\\', '/' -> c;
        case 'b' -> '\b';
        case 'f' -> '\f';
        case 'n' -> '\n';
        case 'r' -> '\r';
        case 't' -> '\t';
        case 'u' -> readUnicodeEscape();
        default -> throw new IllegalArgumentException("invalid escape: \\" + c);
      };
    }

    private char readUnicodeEscape() {
      if (pos + 4 > src.length()) {
        throw new IllegalArgumentException("incomplete unicode escape");
      }
      String hex = src.substring(pos, pos + 4);
      pos += 4;
      return (char) Integer.parseInt(hex, 16);
    }

    private Object readLiteral(String literal, Object value) {
      if (!src.startsWith(literal, pos)) {
        throw new IllegalArgumentException("expected " + literal + " at " + pos);
      }
      pos += literal.length();
      return value;
    }

    private Number readNumber() {
      int start = pos;
      boolean isFloat = false;
      while (!isEnd()) {
        char c = src.charAt(pos);
        if (c == '.' || c == 'e' || c == 'E') {
          isFloat = true;
        }
        if (!isNumberChar(c)) {
          break;
        }
        pos++;
      }
      String token = src.substring(start, pos);
      if (token.isEmpty()) {
        throw new IllegalArgumentException("expected number at " + start);
      }
      if (isFloat) {
        return Double.parseDouble(token);
      }
      return Long.parseLong(token);
    }

    private static boolean isNumberChar(char c) {
      return (c >= '0' && c <= '9') || c == '-' || c == '+' || c == '.' || c == 'e' || c == 'E';
    }

    private void expect(char expected) {
      if (isEnd() || src.charAt(pos) != expected) {
        throw new IllegalArgumentException("expected '" + expected + "' at " + pos);
      }
      pos++;
    }

    private boolean consumeIf(char expected) {
      if (!isEnd() && src.charAt(pos) == expected) {
        pos++;
        return true;
      }
      return false;
    }
  }
}
