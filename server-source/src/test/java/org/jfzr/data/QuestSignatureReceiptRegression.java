/* 【模块职责】核对静态任务目录摘要的真实 JDBC 文本、旧编码与热迁移成本。
 * 【上下游】QuestCatalogMigration 原语、已有 QuestRulesMigration 入口、原静态目录及只读零玩家种子。
 * 【不变量】原有摘要逐字一致；非法UTF-8/NUL/UTF16 仍按原 JDBC 字符串语义，不读玩家表。
 * 【修改指南】真实性能含正常源校验与热迁移，不把摘要微测当整机启动。
 */
package org.jfzr.data;

import java.lang.management.ManagementFactory;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.sql.Connection;
import java.sql.DriverManager;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.List;
import java.util.Random;
import java.util.concurrent.Callable;

public final class QuestSignatureReceiptRegression {
  private static final Method SIGNATURE = signatureMethod();

  private static Method signatureMethod() {
    try {
      var method = QuestCatalogMigration.class.getDeclaredMethod("signature", Connection.class);
      method.setAccessible(true);
      return method;
    } catch (ReflectiveOperationException failure) {
      throw new IllegalStateException("missing exact owned migration helper", failure);
    }
  }

  private static String signature(Connection db) throws Exception {
    try {
      return (String) SIGNATURE.invoke(null, db);
    } catch (InvocationTargetException transport) {
      if (transport.getCause() instanceof Exception original) {
        throw original;
      }
      throw transport;
    }
  }

  private static String legacy(Connection db) throws Exception {
    var digest = MessageDigest.getInstance("SHA-256");
    String sql = "SELECT quest_id,category,level,source,definition_xml FROM quest_rule_definition ORDER BY quest_id";
    try (var query = db.createStatement();
        var rows = query.executeQuery(sql)) {
      while (rows.next()) {
        for (int column = 1; column <= 5; column++) {
          digest.update(rows.getString(column).getBytes(StandardCharsets.UTF_8));
          digest.update((byte) 0);
        }
      }
    }
    return HexFormat.of().formatHex(digest.digest());
  }

  private record Outcome(String digest, String error) {}

  private static Outcome capture(Callable<String> action) {
    try {
      return new Outcome(action.call(), "");
    } catch (Exception failure) {
      return new Outcome("", failure.getClass().getName());
    }
  }

  private static void require(boolean valid, String message) {
    if (!valid) {
      throw new AssertionError(message);
    }
  }

  private static List<byte[]> cases() {
    var values = new ArrayList<byte[]>();
    for (String text : List.of("", "<item/>", "普通𠀋文本", String.valueOf((char) 0),
        "a" + (char) 0 + "b", String.valueOf((char) 0xfeff), String.valueOf((char) 0xfffe))) {
      values.add(text.getBytes(StandardCharsets.UTF_8));
    }
    for (String hex : List.of("80", "c0af", "c2", "e08080", "eda080", "f4908080", "f5808080",
        "f0908080", "f48fbfbf", "c280", "dfbf", "e0a080", "ed9fbf", "efbfbf", "61620063")) {
      values.add(HexFormat.of().parseHex(hex));
    }
    for (int offset = 0; offset < 24; offset++) {
      for (String hex : List.of("00", "80", "c280", "e08080", "e4b8ad", "f0908080", "f4908080", "617f")) {
        byte[] word = HexFormat.of().parseHex(hex);
        byte[] text = new byte[32 + word.length];
        java.util.Arrays.fill(text, (byte) 'A');
        System.arraycopy(word, 0, text, offset, word.length);
        values.add(text);
      }
    }
    var random = new Random(20261230);
    for (int index = 0; index < 256; index++) {
      byte[] data = new byte[index % 19];
      random.nextBytes(data);
      values.add(data);
    }
    return values;
  }

  private static void boundaryDatabase(Path file, String encoding) throws Exception {
    try (var db = DriverManager.getConnection("jdbc:sqlite:" + file);
        var sql = db.createStatement()) {
      sql.execute("PRAGMA encoding='" + encoding + "'");
      sql.execute("CREATE TABLE quest_rule_definition(quest_id TEXT,category TEXT,level INTEGER,"
          + "definition_xml TEXT,source TEXT)");
      try (var insert = db.prepareStatement("INSERT INTO quest_rule_definition"
          + " VALUES('Fixture','MAIN',75,CAST(? AS TEXT),'owned')")) {
        checkCases(db, sql, insert);
      }
    }
  }

  private static void checkCases(Connection db, java.sql.Statement sql,
      java.sql.PreparedStatement insert) throws Exception {
    int count = 0;
    for (byte[] raw : cases()) {
      sql.execute("DELETE FROM quest_rule_definition");
      insert.setBytes(1, raw);
      insert.executeUpdate();
      var expected = capture(() -> legacy(db));
      var actual = capture(() -> signature(db));
      require(expected.equals(actual), "JDBC boundary differs: " + HexFormat.of().formatHex(raw));
      count++;
    }
    System.out.println("UTF8_SIGNATURE_BOUNDARY " + count);
  }

  private static Connection staticSource(Path seed) throws Exception {
    return DriverManager.getConnection("jdbc:sqlite:" + seed.toUri().toASCIIString() + "?mode=ro&immutable=1");
  }

  private static void measurement(String label, Callable<String> action, int repeats) throws Exception {
    var bean = ManagementFactory.getPlatformMXBean(com.sun.management.ThreadMXBean.class);
    long id = Thread.currentThread().threadId();
    String expected = action.call();
    for (int warm = 0; warm < 3; warm++) {
      require(expected.equals(action.call()), "warm digest differs");
    }
    for (int sample = 0; sample < 5; sample++) {
      long allocated = bean.getThreadAllocatedBytes(id);
      long cpu = bean.getCurrentThreadCpuTime();
      long start = System.nanoTime();
      String current = "";
      for (int repeat = 0; repeat < repeats; repeat++) {
        current = action.call();
      }
      long elapsed = System.nanoTime() - start;
      require(expected.equals(current), "timed exact digest differs");
      System.out.printf("%s_SAMPLE %d %d %d%n", label, elapsed, bean.getCurrentThreadCpuTime() - cpu,
          bean.getThreadAllocatedBytes(id) - allocated);
    }
  }

  private static void staticBenchmark(Path seed) throws Exception {
    try (var db = staticSource(seed);
        var sql = db.createStatement()) {
      try (var rows = sql.executeQuery("SELECT count(*) FROM quest_rule_definition")) {
        require(rows.next() && rows.getInt(1) == 2067, "unexpected static rule count");
      }
      String expected = legacy(db);
      require(expected.equals(signature(db)), "actual full static digest differs");
      System.out.println("ACTUAL_STATIC_QUEST_SHA " + expected);
      measurement("SIGNATURE", () -> signature(db), 12);
    }
  }

  private static void seedProjection(Database db, Path seed) throws Exception {
    try (var connection = db.open();
        var sql = connection.createStatement()) {
      sql.execute("CREATE TABLE Quest(Id TEXT,Category TEXT,Level TEXT,src_file TEXT)");
      sql.execute("CREATE TABLE gameplay_import_state(source TEXT PRIMARY KEY,stamp TEXT)");
      sql.execute("CREATE TABLE gameplay_setting(key TEXT PRIMARY KEY,value TEXT,source TEXT)");
      copyQuestRows(connection, seed);
    }
  }

  private static void copyQuestRows(Connection db, Path seed) throws Exception {
    try (var reference = staticSource(seed);
        var query = reference.createStatement();
        var rows = query.executeQuery("SELECT Id,Category,Level,src_file FROM Quest ORDER BY row_id");
        var insert = db.prepareStatement("INSERT INTO Quest VALUES(?,?,?,?)")) {
      while (rows.next()) {
        for (int column = 1; column <= 4; column++) {
          insert.setString(column, rows.getString(column));
        }
        insert.addBatch();
      }
      insert.executeBatch();
    }
  }

  private static String marker(Database db) throws Exception {
    try (var connection = db.open()) {
      String marker = QuestCatalogMigration.stamp(connection, "quest-enabled-catalog-v2");
      require(marker != null, "missing actual warm receipt");
      return marker;
    }
  }

  private static void migrationBenchmark(Path file, Path seed, Path resource) throws Exception {
    try (var db = new Database(file.toString())) {
      seedProjection(db, seed);
      QuestRulesMigration.apply(db, resource.toString());
      String expected = marker(db);
      try (var connection = db.open()) {
        require(expected.endsWith(legacy(connection)), "original receipt digest differs");
      }
      measurement("MIGRATION", () -> {
        QuestRulesMigration.apply(db, resource.toString());
        return marker(db);
      }, 4);
      System.out.println("ACTUAL_WARM_QUEST_MARKER " + expected);
    }
  }

  public static void main(String[] args) throws Exception {
    Path output = Files.createDirectory(Path.of(args[0]));
    String mode = args[1];
    if (mode.equals("boundary")) {
      boundaryDatabase(output.resolve("utf8.db"), "UTF-8");
      boundaryDatabase(output.resolve("utf16.db"), "UTF-16le");
      return;
    }
    Path seed = Path.of(args[2]);
    staticBenchmark(seed);
    migrationBenchmark(output.resolve("static-projection.db"), seed, Path.of(args[3]));
  }
}
