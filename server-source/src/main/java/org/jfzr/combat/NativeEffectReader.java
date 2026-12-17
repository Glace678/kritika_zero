// 【模块职责】为效果定义和属性增量提供有界小端读取，不修改共享缓冲区，不读取玩家存档。
// 【上游入口与下游输出】仅消费已按哈希查出的静态记录；读完须验余字节为零，不能把半条记录交给结算。
// 【线程模型与不变量】每记录一实例；拒绝混淆计数、未结束字符串、非有限数、未知布尔位和错误主键。
// 【安全修改指南（供人类与轻量 AI 阅读）】新增版本单独建布局并重跑双端对账，不要丢弃未解尾段。
package org.jfzr.combat;

import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.function.Supplier;
import org.jfzr.protocol.ItemHash;

final class NativeEffectReader {
  private final ByteBuffer data;

  NativeEffectReader(ByteBuffer source) {
    require(source.position() == 0 && source.limit() > 0 && source.limit() <= 65536);
    require(source.limit() % 1024 == 0);
    data = source.asReadOnlyBuffer().order(ByteOrder.LITTLE_ENDIAN);
  }

  String id(int key) {
    var name = wide();
    require(!name.isBlank() && ItemHash.of(name) == key);
    return name;
  }

  int integer() {
    return data.getInt();
  }

  int between(int min, int max) {
    int value = integer();
    require(value >= min && value <= max);
    return value;
  }

  boolean flag() {
    byte value = data.get();
    require(value == 0 || value == 1);
    return value == 1;
  }

  float scalar() {
    float value = data.getFloat();
    require(Float.isFinite(value));
    return value;
  }

  double precise() {
    double value = data.getDouble();
    require(Double.isFinite(value));
    return value;
  }

  String wide() {
    return wide(data);
  }

  static String wide(ByteBuffer body) {
    int units = body.getInt();
    require(units >= 1 && units <= 1024);
    var result = new StringBuilder(units - 1);
    for (int i = 1; i < units; i++) {
      char c = body.getChar();
      require(c != 0 && !Character.isSurrogate(c));
      result.append(c);
    }
    require(body.getChar() == 0);
    return result.toString();
  }

  String narrow() {
    int length = between(1, 1024);
    var text = new StringBuilder(length - 1);
    for (int i = 1; i < length; i++) {
      byte value = data.get();
      require(value > 0);
      text.append((char) value);
    }
    require(data.get() == 0);
    return text.toString();
  }

  <T> List<T> sequence(int min, int max, Supplier<T> decode) {
    int size = between(min, max);
    var result = new ArrayList<T>(size);
    for (int index = 0; index < size; index++) {
      result.add(decode.get());
    }
    return List.copyOf(result);
  }

  <T> Map<String, T> dictionary(Supplier<String> key, Supplier<T> value) {
    int size = between(0, 256);
    var result = new HashMap<String, T>();
    for (int index = 0; index < size; index++) {
      String label = key.get();
      require(result.putIfAbsent(label, value.get()) == null);
    }
    return Map.copyOf(result);
  }

  int finish() {
    int used = data.position();
    while (data.hasRemaining()) {
      require(data.get() == 0);
    }
    return used;
  }

  static void require(boolean ok) {
    if (!ok) {
      throw new IllegalArgumentException("unknown native effect layout");
    }
  }
}
