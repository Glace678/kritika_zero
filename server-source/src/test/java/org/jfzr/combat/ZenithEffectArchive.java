// 【模块职责】以正式配置读取器逐行还原效果、等级和增量；封存所有类型化字段的规范摘要。
// 【上游入口与下游输出】zenith_effect_observations 用验证过的原始静态库运行，不输出游戏内容和路径。
// 【线程模型与不变量】单线程、索引严格递增、首尾校验；独立的 Python 实现必须能复算同样的字段序列。
// 【安全修改指南（供人类与轻量 AI 阅读）】反射只遍历本测试内已解出的只读记录，不可移至房间热路径。
package org.jfzr.combat;

import java.io.DataOutputStream;
import java.io.OutputStream;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.DigestOutputStream;
import java.security.MessageDigest;
import java.sql.DriverManager;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;

public final class ZenithEffectArchive {
  private ZenithEffectArchive() {}

  public static void main(String[] args) throws Exception {
    require(args.length == 1);
    Path folder = Path.of(args[0]).toAbsolutePath().normalize();
    for (String table : List.of("BuffList", "StatusDeltaInfo")) {
      collect(folder.resolve(table + ".db"), table);
    }
    System.out.println("pid=" + ProcessHandle.current().pid());
  }

  private static void collect(Path file, String table) throws Exception {
    require(file.equals(file.toRealPath()) && Files.isRegularFile(file));
    for (String suffix : new String[] {"-wal", "-shm", "-journal"}) {
      require(!Files.exists(Path.of(file.toString() + suffix)));
    }
    MessageDigest hash = MessageDigest.getInstance("SHA-256");
    String uri = "jdbc:sqlite:" + file.toUri().toASCIIString() + "?mode=ro&immutable=1";
    try (var sink = new DigestOutputStream(OutputStream.nullOutputStream(), hash);
        var output = new DataOutputStream(sink);
        var db = DriverManager.getConnection(uri);
        var statement = db.createStatement()) {
      statement.execute("PRAGMA query_only=ON");
      statement.execute("PRAGMA trusted_schema=OFF");
      String query = "SELECT Hash, length(SerializedBinary), substr(SerializedBinary,1,65537) "
          + "FROM " + table + " ORDER BY Hash";
      try (var rows = statement.executeQuery(query)) {
        entries(rows, output, table);
      }
    }
    System.out.println(table + ".sha256=" + HexFormat.of().formatHex(hash.digest()));
  }

  private static void entries(java.sql.ResultSet rows, DataOutputStream out, String table) throws Exception {
    long last = Long.MIN_VALUE;
    int count = 0;
    int rejected = 0;
    long total = 0;
    long used = 0;
    while (rows.next()) {
      long key = rows.getLong(1);
      require(!rows.wasNull() && key > last && key == (int) key);
      last = key;
      byte[] bytes = rows.getBytes(3);
      require(bytes != null && bytes.length == rows.getInt(2));
      var raw = ByteBuffer.wrap(bytes);
      out.writeInt((int) key);
      out.writeInt(bytes.length);
      if (table.equals("BuffList")) {
        var buff = NativeBuff.decode(raw, (int) key);
        write(out, buff);
        used += buff.used();
      } else {
        var delta = NativeDelta.decode(raw, (int) key);
        write(out, delta);
        used += delta.used();
      }
      require(raw.position() == 0);
      rejected += checkBoundaries(table, bytes, (int) key);
      count++;
      total += bytes.length;
    }
    require(count > 0 && used > 0 && used <= total);
    System.out.println(table + ".rows=" + count);
    System.out.println(table + ".total=" + total);
    System.out.println(table + ".controls=" + rejected);
    System.out.println(table + ".used=" + used);
  }

  private static int checkBoundaries(String table, byte[] bytes, int key) {
    // Original buffers stay intact; use distinct copies for local decoder contract checks.
    int failed = rejected(table, ByteBuffer.wrap(bytes), key ^ 1);
    failed += rejected(table, ByteBuffer.wrap(bytes, 0, bytes.length - 1), key);
    var copy = ByteBuffer.allocate(bytes.length + 1024).put(bytes);
    copy.put((byte) 1).rewind();
    return failed + rejected(table, copy, key);
  }

  private static int rejected(String table, ByteBuffer raw, int key) {
    try {
      if (table.equals("BuffList")) {
        NativeBuff.decode(raw, key);
      } else {
        NativeDelta.decode(raw, key);
      }
    } catch (IllegalArgumentException expected) {
      return 1;
    }
    throw new AssertionError("An invalid local record was accepted");
  }

  private static void write(DataOutputStream out, Object value) throws Exception {
    switch (value) {
      case String text -> {
        byte[] bytes = text.getBytes(StandardCharsets.UTF_8);
        out.writeInt(bytes.length);
        out.write(bytes);
      }
      case Integer number -> out.writeInt(number);
      case Boolean enabled -> out.writeBoolean(enabled);
      case Float single -> out.writeFloat(single);
      case Double precise -> out.writeDouble(precise);
      case List<?> values -> {
        out.writeInt(values.size());
        for (Object item : values) {
          write(out, item);
        }
      }
      case Map<?, ?> values -> {
        out.writeInt(values.size());
        var keys = values.keySet().stream().map(String.class::cast).sorted().toList();
        for (String key : keys) {
          write(out, key);
          write(out, values.get(key));
        }
      }
      case Record record -> {
        for (var field : record.getClass().getRecordComponents()) {
          write(out, field.getAccessor().invoke(record));
        }
      }
      default -> throw new AssertionError("unhandled archive field");
    }
  }

  private static void require(boolean valid) {
    if (!valid) {
      throw new IllegalArgumentException("invalid static archive input");
    }
  }
}
