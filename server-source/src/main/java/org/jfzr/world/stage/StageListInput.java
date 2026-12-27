/* 【模块职责】对受支持的 StageList 二进制版本实施小端有界读取、有限数检查和严格的带终止符 UTF-16LE 解码。
 * 【上游入口与下游输出】StageListReader 按声明布局顺序读取；错误携带字节偏移，不扫描字符串进行纠错。
 * 【线程模型与不变量】每个序列化记录独占游标；先检查剩余长度再读取或分配，不重复使用其它记录的上下文。
 * 【安全修改指南（供人类与轻量 AI 阅读）】调整字节上界前先核对版本，保留截断、非法编码和超界计数负对照。
 */

package org.jfzr.world.stage;

import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.CharacterCodingException;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.function.Supplier;

final class StageListInput {
  private static final int MAX_UNITS = 16384;
  private final ByteBuffer data;
  private final java.nio.charset.CharsetDecoder strings = StandardCharsets.UTF_16LE.newDecoder();

  StageListInput(byte[] source) {
    if (source == null || source.length == 0 || source.length > 16 * 1024 * 1024) {
      throw new IllegalArgumentException("Missing or oversized native stage row");
    }
    data = ByteBuffer.wrap(source).order(ByteOrder.LITTLE_ENDIAN);
  }

  int offset() {
    return data.position();
  }

  int remaining() {
    return data.remaining();
  }

  void require(boolean condition, String reason) {
    if (!condition) {
      throw new IllegalArgumentException(reason + " at StageList offset " + offset());
    }
  }

  int integer() {
    require(remaining() >= 4, "Short native integer");
    return data.getInt();
  }

  float number() {
    float value = Float.intBitsToFloat(integer());
    require(Float.isFinite(value), "Non-finite native scalar");
    return value;
  }

  boolean bool() {
    require(remaining() >= 1, "Short native flag");
    int value = data.get() & 255;
    require(value <= 1, "Invalid native flag");
    return value == 1;
  }

  String string() {
    int units = integer();
    require(units >= 1 && units <= MAX_UNITS && units <= remaining() / 2, "Invalid UTF-16 length");
    if (units == 1) {
      require(data.getShort() == 0, "Invalid UTF-16 terminator");
      return "";
    }
    int size = (units - 1) * 2;
    String value;
    try {
      value = strings.decode(data.slice(offset(), size)).toString();
    } catch (CharacterCodingException failure) {
      throw new IllegalArgumentException("Invalid UTF-16 at StageList offset " + offset(), failure);
    }
    fixed(size);
    require(data.getShort() == 0 && value.indexOf('\0') < 0, "Invalid UTF-16 terminator");
    return value;
  }

  String key() {
    String value = string();
    require(!value.isBlank(), "Empty native key");
    return value;
  }

  void fixed(int size) {
    require(size >= 0 && size <= remaining(), "Short native section");
    data.position(offset() + size);
  }

  void zero(int size) {
    require(size >= 0 && size <= remaining(), "Short native reserved block");
    for (int i = 0; i < size; i++) {
      require(data.get() == 0, "Unexpected native field in reserved block");
    }
  }

  void numbers(int size) {
    for (int i = 0; i < size; i++) {
      number();
    }
  }

  int count(int limit) {
    int n = integer();
    require(n >= 0 && n <= limit && n <= remaining(), "Invalid native array count");
    return n;
  }

  <T> List<T> array(int limit, Supplier<T> reader) {
    int n = count(limit);
    var result = new ArrayList<T>(n);
    for (int i = 0; i < n; i++) {
      result.add(reader.get());
    }
    return List.copyOf(result);
  }

  int each(int limit, Runnable reader) {
    int n = count(limit);
    for (int i = 0; i < n; i++) {
      reader.run();
    }
    return n;
  }
}
