// 【模块职责】零依赖 Canonical JSON 确定性序列化器与解析入口。
// 【上游入口与下游输出】证据包封签与离线核验调用读写方法；输出无空白、键字典序的 RFC 8259 JSON 或规范化对象树。
// 【线程模型与不变量】无状态静态工具类，线程安全；写/读均强制最大嵌套深度 32 与最大输入 16 MiB，拒绝 NaN/Infinity。
// 【安全修改指南（供人类与轻量 AI 阅读）】修改数值或转义格式后必须运行 L120EvidenceBundleExporterTest 验证往返字节一致。
package org.jfzr.forensics;

import java.lang.reflect.Array;
import java.math.BigDecimal;
import java.math.BigInteger;
import java.nio.charset.StandardCharsets;
import java.util.Locale;
import java.util.Map;
import java.util.TreeMap;

/** Zero-dependency deterministic Canonical JSON writer and strict parser facade. */
public final class L120CanonicalJson {
  public static final int MAX_NESTING_DEPTH = 32;
  public static final int MAX_INPUT_BYTES = 16 * 1024 * 1024;
  static final int MAX_DECIMAL_MAGNITUDE = 1000;

  private L120CanonicalJson() {}

  /** Strict JSON syntax or canonicalization violation. */
  public static final class JsonSyntaxException extends IllegalArgumentException {
    public JsonSyntaxException(String message) {
      super(message);
    }

    public JsonSyntaxException(String message, Throwable cause) {
      super(message, cause);
    }
  }

  public static String toCanonicalJson(Object value) {
    StringBuilder out = new StringBuilder(256);
    writeValue(out, value, 0);
    return out.toString();
  }

  public static byte[] toCanonicalBytes(Object value) {
    return toCanonicalJson(value).getBytes(StandardCharsets.UTF_8);
  }

  public static Object parse(String json) {
    if (json == null) {
      throw new JsonSyntaxException("json_null");
    }
    enforceInputSize(json);
    return new L120CanonicalJsonParser(json, MAX_NESTING_DEPTH).parseRoot();
  }

  public static Object parseBytes(byte[] utf8Bytes) {
    if (utf8Bytes == null) {
      throw new JsonSyntaxException("json_bytes_null");
    }
    if (utf8Bytes.length > MAX_INPUT_BYTES) {
      throw new JsonSyntaxException("input_exceeds_max_bytes:" + utf8Bytes.length);
    }
    String json = new String(utf8Bytes, StandardCharsets.UTF_8);
    return new L120CanonicalJsonParser(json, MAX_NESTING_DEPTH).parseRoot();
  }

  @SuppressWarnings("unchecked")
  public static Map<String, Object> parseObject(String json) {
    Object parsed = parse(json);
    if (!(parsed instanceof Map<?, ?>)) {
      throw new JsonSyntaxException("root_must_be_object");
    }
    return (Map<String, Object>) parsed;
  }

  private static void enforceInputSize(String json) {
    if (json.length() > MAX_INPUT_BYTES) {
      throw new JsonSyntaxException("input_exceeds_max_bytes:" + json.length());
    }
    if (json.length() > MAX_INPUT_BYTES / 3) {
      int byteLen = json.getBytes(StandardCharsets.UTF_8).length;
      if (byteLen > MAX_INPUT_BYTES) {
        throw new JsonSyntaxException("input_exceeds_max_bytes:" + byteLen);
      }
    }
  }

  private static void writeValue(StringBuilder out, Object value, int depth) {
    if (value == null) {
      out.append("null");
      return;
    }
    if (value instanceof Boolean boolVal) {
      out.append(boolVal ? "true" : "false");
      return;
    }
    if (value instanceof String text) {
      writeString(out, text);
      return;
    }
    if (value instanceof Number number) {
      writeNumber(out, number);
      return;
    }
    writeContainer(out, value, depth);
  }

  private static void writeContainer(StringBuilder out, Object value, int depth) {
    if (depth >= MAX_NESTING_DEPTH) {
      throw new JsonSyntaxException("max_nesting_depth_exceeded:" + MAX_NESTING_DEPTH);
    }
    if (value instanceof Map<?, ?> map) {
      writeObject(out, map, depth + 1);
      return;
    }
    if (value instanceof Iterable<?> iterable) {
      writeIterable(out, iterable, depth + 1);
      return;
    }
    if (value.getClass().isArray()) {
      writeArray(out, value, depth + 1);
      return;
    }
    throw new JsonSyntaxException("unsupported_value_type:" + value.getClass().getName());
  }

  private static void writeObject(StringBuilder out, Map<?, ?> rawMap, int depth) {
    TreeMap<String, Object> sorted = new TreeMap<>();
    for (Map.Entry<?, ?> entry : rawMap.entrySet()) {
      if (!(entry.getKey() instanceof String key)) {
        throw new JsonSyntaxException("object_key_must_be_string");
      }
      sorted.put(key, entry.getValue());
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
      writeValue(out, entry.getValue(), depth);
    }
    out.append('}');
  }

  private static void writeIterable(StringBuilder out, Iterable<?> iterable, int depth) {
    out.append('[');
    boolean first = true;
    for (Object item : iterable) {
      if (!first) {
        out.append(',');
      }
      first = false;
      writeValue(out, item, depth);
    }
    out.append(']');
  }

  private static void writeArray(StringBuilder out, Object array, int depth) {
    int length = Array.getLength(array);
    out.append('[');
    for (int i = 0; i < length; i++) {
      if (i > 0) {
        out.append(',');
      }
      writeValue(out, Array.get(array, i), depth);
    }
    out.append(']');
  }

  private static void writeNumber(StringBuilder out, Number number) {
    if (number instanceof Byte
        || number instanceof Short
        || number instanceof Integer
        || number instanceof Long) {
      out.append(number.longValue());
      return;
    }
    if (number instanceof BigInteger bigInt) {
      out.append(bigInt.toString());
      return;
    }
    if (number instanceof Double d) {
      out.append(formatDouble(d));
      return;
    }
    if (number instanceof Float f) {
      out.append(formatFloat(f));
      return;
    }
    if (number instanceof BigDecimal bd) {
      out.append(formatDecimal(bd));
      return;
    }
    throw new JsonSyntaxException("unsupported_number_type:" + number.getClass().getName());
  }

  private static String formatDouble(double value) {
    if (!Double.isFinite(value)) {
      throw new JsonSyntaxException("non_finite_double:" + value);
    }
    if (value == 0.0d) {
      return "0.0";
    }
    return formatDecimal(BigDecimal.valueOf(value));
  }

  private static String formatFloat(float value) {
    if (!Float.isFinite(value)) {
      throw new JsonSyntaxException("non_finite_float:" + value);
    }
    if (value == 0.0f) {
      return "0.0";
    }
    return formatDecimal(new BigDecimal(Float.toString(value)));
  }

  static String formatDecimal(BigDecimal value) {
    if (value.compareTo(BigDecimal.ZERO) == 0) {
      return "0.0";
    }
    BigDecimal stripped = value.stripTrailingZeros();
    int magnitude = Math.max(Math.abs(stripped.scale()), Math.abs(stripped.precision() - stripped.scale()));
    if (magnitude > MAX_DECIMAL_MAGNITUDE) {
      throw new JsonSyntaxException("decimal_magnitude_exceeded:" + magnitude);
    }
    String plain = stripped.toPlainString();
    if (plain.indexOf('.') < 0) {
      return plain + ".0";
    }
    return plain;
  }

  static void writeString(StringBuilder out, String text) {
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
}
