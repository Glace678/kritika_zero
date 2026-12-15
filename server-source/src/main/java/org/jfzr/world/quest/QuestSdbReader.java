/*
 * 【模块职责】只读打开三张任务静态表，校验 SDBM 主键和小端长度边界。
 * 【上游入口与下游输出】QuestSdbRules、QuestCinematics、QuestSubMissions 传入 Sdb 目录，返回按 ID 的只读记录。
 * 【线程模型与不变量】仅启动或离线工作线程；只读静态资源，不把二进制记录当作任务授予依据。
 * 【安全修改指南（供人类与轻量 AI 阅读）】改编码或数组上限后跑 QuestSdbRegression 的截断、哈希与填充反例。
 */
package org.jfzr.world.quest;

import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.CharacterCodingException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.DriverManager;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.function.Supplier;

final class QuestSdbReader {
  enum Table {
    QuestList, CinematicDialogInfo, SubMissionInfo
  }

  @FunctionalInterface
  interface Decoder<T> {
    T decode(QuestSdbReader reader);
  }

  private final ByteBuffer buffer;

  QuestSdbReader(byte[] bytes) {
    buffer = ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN);
  }

  static <T> Map<String, T> read(Path directory, Table table, Decoder<T> decoder) throws Exception {
    Path file = directory.resolve(table.name() + ".db");
    if (!Files.isRegularFile(file) || Files.isSymbolicLink(file)) {
      throw new IllegalArgumentException("Expected static database " + table);
    }
    String url = "jdbc:sqlite:" + file.toRealPath().toUri().toASCIIString() + "?mode=ro&immutable=1";
    String sql = "SELECT Hash, SerializedBinary FROM " + table.name() + " ORDER BY Hash";
    var output = new LinkedHashMap<String, T>();
    try (var connection = DriverManager.getConnection(url);
        var query = connection.createStatement();
        var rows = query.executeQuery(sql)) {
      while (rows.next()) {
        var reader = new QuestSdbReader(rows.getBytes(2));
        String id = reader.identity(Math.toIntExact(rows.getLong(1)));
        if (output.putIfAbsent(id, decoder.decode(reader)) != null) {
          throw new IllegalArgumentException("Repeated ID in " + table + ": " + id);
        }
      }
    }
    if (output.isEmpty()) {
      throw new IllegalArgumentException("No static rows in " + table);
    }
    return Map.copyOf(output);
  }

  String identity(int expected) {
    String id = text();
    int actual = 0;
    for (int index = 0; index < id.length(); index++) {
      actual = 65599 * actual + id.charAt(index);
    }
    if (id.isBlank() || actual != expected) {
      throw new IllegalArgumentException("Mismatched SDBM identity");
    }
    return id;
  }

  int remaining() {
    return buffer.remaining();
  }

  int position() {
    return buffer.position();
  }

  void zeroes(int count) {
    require(count);
    for (int index = 0; index < count; index++) {
      if (buffer.get() != 0) {
        throw new IllegalArgumentException("Unexpected reserved field at " + (buffer.position() - 1));
      }
    }
  }

  boolean flag() {
    int value = unsignedByte();
    if (value > 1) {
      throw new IllegalArgumentException("Invalid static flag");
    }
    return value == 1;
  }

  int integer() {
    require(Integer.BYTES);
    return buffer.getInt();
  }

  int unsignedByte() {
    require(1);
    return Byte.toUnsignedInt(buffer.get());
  }

  float decimal() {
    require(Float.BYTES);
    float value = buffer.getFloat();
    if (!Float.isFinite(value)) {
      throw new IllegalArgumentException("Nonfinite static value");
    }
    return value;
  }

  String text() {
    int units = integer();
    if (units < 1 || units > remaining() / Character.BYTES) {
      throw new IllegalArgumentException("Invalid UTF-16 field length");
    }
    int bytes = (units - 1) * Character.BYTES;
    ByteBuffer view = buffer.slice(buffer.position(), bytes);
    buffer.position(buffer.position() + bytes);
    if (buffer.getChar() != 0) {
      throw new IllegalArgumentException("Unterminated UTF-16 field");
    }
    try {
      String value = StandardCharsets.UTF_16LE.newDecoder().decode(view).toString();
      if (value.indexOf(0) >= 0) {
        throw new IllegalArgumentException("Embedded null in static field");
      }
      return value;
    } catch (CharacterCodingException invalid) {
      throw new IllegalArgumentException("Invalid UTF-16 sequence", invalid);
    }
  }

  <T> List<T> array(Supplier<T> decode) {
    int entries = integer();
    if (entries < 0 || entries > remaining() / Integer.BYTES) {
      throw new IllegalArgumentException("Invalid array length");
    }
    var result = new ArrayList<T>(entries);
    for (int index = 0; index < entries; index++) {
      result.add(decode.get());
    }
    return List.copyOf(result);
  }

  void expect(int value) {
    if (integer() != value) {
      throw new IllegalArgumentException("Unexpected static format word");
    }
  }

  void endWithPadding() {
    while (buffer.hasRemaining()) {
      if (buffer.get() != 0) {
        throw new IllegalArgumentException("Unexpected data after record");
      }
    }
  }

  private void require(int bytes) {
    if (bytes > remaining()) {
      throw new IllegalArgumentException("Truncated quest resource");
    }
  }
}
