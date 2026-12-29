/* 【模块职责】导入职业初始状态与来源摘要。
 * 【上游入口与下游输出】GameplayMigration 从 ClassInfo.src_file 读 DefaultStatus，写 class_actor_status_default。
 * 【线程模型与不变量】默认值与来源标记一次提交，已有路径不重导，未知类型保留 String。
 * 【安全修改指南（供人类与轻量 AI 阅读）】用合成 XML 检查二次导入和路径越界，路径标记不是热更新。
 */

package org.jfzr.data;

import java.io.ByteArrayInputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.List;
import org.jfzr.data.dao.QuestRulesDao;
import org.jfzr.data.dao.TransactionRollback;
import org.w3c.dom.Element;

public final class ClassActorStatusMigration {
  private ClassActorStatusMigration() {}

  public static void apply(Database database, String resourcePath) {
    Path resource = (resourcePath != null && !resourcePath.isBlank()
        ? Path.of(resourcePath) : database.file().getParent().resolve("../../Resource"))
        .toAbsolutePath().normalize().resolve("Common/Database");

    try (var connection = database.open()) {
      connection.setAutoCommit(false);
      try {
        ensureTables(connection);
        for (String source : sourcePaths(connection)) {
          importActorSource(connection, resource, source);
        }
        connection.commit();
      } catch (Exception failure) {
        TransactionRollback.connection(connection, failure);
        throw failure;
      }
    } catch (Exception failure) {
      throw new IllegalStateException("Import class-specific actor defaults failed", failure);
    }
  }

  private static void ensureTables(Connection connection) throws SQLException {
    boolean hadDefaults = defaultTableExists(connection);
    try (var statement = connection.createStatement()) {
      statement.execute("""
          CREATE TABLE IF NOT EXISTS class_actor_status_default(
            class_id TEXT NOT NULL,status_key TEXT NOT NULL,status_type TEXT NOT NULL,
            value TEXT NOT NULL,source TEXT NOT NULL,PRIMARY KEY(class_id,status_key))
          """);
      statement.execute("""
          CREATE TABLE IF NOT EXISTS class_actor_status_source(
            source_file TEXT PRIMARY KEY,sha256 TEXT NOT NULL,
            imported_at TEXT NOT NULL DEFAULT CURRENT_TIMESTAMP)
          """);
      if (!hadDefaults) {
        statement.executeUpdate("DELETE FROM class_actor_status_source");
      }
    }
  }

  private static boolean defaultTableExists(Connection connection) throws SQLException {
    try (var statement = connection.createStatement();
        var row = statement.executeQuery("""
            SELECT 1 FROM sqlite_schema WHERE type='table'
            AND name='class_actor_status_default' COLLATE NOCASE
            """)) {
      return row.next();
    }
  }

  private static List<String> sourcePaths(Connection connection) throws SQLException {
    var paths = new ArrayList<String>();
    try (var statement = connection.createStatement();
        var rows = statement.executeQuery("""
            SELECT DISTINCT c.src_file FROM ClassInfo c
            WHERE c.src_file IS NOT NULL AND NOT EXISTS (
              SELECT 1 FROM class_actor_status_source s WHERE s.source_file=c.src_file)
            ORDER BY c.src_file
            """)) {
      while (rows.next()) {
        paths.add(rows.getString(1));
      }
    }
    return paths;
  }

  private static void importActorSource(Connection connection, Path resource, String source)
      throws Exception {
    Path localPath = resource.resolve(source).normalize();
    if (!localPath.startsWith(resource)) {
      throw new IllegalArgumentException("Invalid class source path");
    }
    // Parse and fingerprint the same snapshot rather than reopening a mutable source file.
    byte[] bytes = Files.readAllBytes(localPath);
    var nodes = QuestRulesDao.document(new ByteArrayInputStream(bytes)).getElementsByTagName("item");
    for (int index = 0; index < nodes.getLength(); index++) {
      Element element = (Element) nodes.item(index);
      if (element.getAttribute("type").equals("Apple::Sdb::ClassInfo")) {
        importDefaultStatuses(connection, source, QuestRulesDao.read(element));
      }
    }
    String digest = HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes));
    writeSource(connection, source, digest);
  }

  private static String sourceDigest(Connection connection, String source) throws SQLException {
    try (var query = connection.prepareStatement(
        "SELECT sha256 FROM class_actor_status_source WHERE source_file=?")) {
      query.setString(1, source);
      try (var rows = query.executeQuery()) {
        return rows.next() ? rows.getString(1) : null;
      }
    }
  }

  private static void writeSource(Connection connection, String source, String digest)
      throws SQLException {
    try (var insert = connection.prepareStatement(
        "INSERT INTO class_actor_status_source(source_file,sha256) VALUES(?,?)")) {
      insert.setString(1, source);
      insert.setString(2, digest);
      if (insert.executeUpdate() != 1 || !digest.equals(sourceDigest(connection, source))) {
        throw new SQLException("Class actor source fingerprint was not persisted: " + source);
      }
    }
  }

  private static void importDefaultStatuses(
      Connection connection, String source, QuestRulesDao.Value owner) throws SQLException {
    var entries = owner.child("DefaultStatus").pairs();
    if (entries.isEmpty()) {
      return;
    }
    String classId = owner.value("Id");
    String origin = source + "/DefaultStatus";
    try (var types = connection.prepareStatement(
            "SELECT status_type FROM role_protocol_status_type WHERE status_key=?");
        var insert = connection.prepareStatement(
            "INSERT OR IGNORE INTO class_actor_status_default VALUES(?,?,?,?,?)");
        var read = connection.prepareStatement("""
            SELECT status_type,value,source FROM class_actor_status_default
            WHERE class_id=? AND status_key=?
            """)) {
      for (var entry : entries.entrySet()) {
        writeDefault(types, insert, read, classId, entry.getKey(), entry.getValue(), origin);
      }
    }
  }

  private static void writeDefault(PreparedStatement types, PreparedStatement insert,
      PreparedStatement read, String classId, String key, String value, String source)
      throws SQLException {
    String statusType = statusType(types, key);
    insert.setString(1, classId);
    insert.setString(2, key);
    insert.setString(3, statusType);
    insert.setString(4, value);
    insert.setString(5, source);
    boolean inserted = insert.executeUpdate() == 1;
    read.setString(1, classId);
    read.setString(2, key);
    try (var row = read.executeQuery()) {
      if (!row.next()) {
        throw new SQLException("Class actor default was not persisted: " + classId + "/" + key);
      }
      // Existing authored keys can have local overrides. Only new writes need exact values.
      if (inserted && (!statusType.equals(row.getString(1)) || !value.equals(row.getString(2))
          || !source.equals(row.getString(3)))) {
        throw new SQLException("Class actor default changed while writing: " + classId + "/" + key);
      }
    }
  }

  private static String statusType(PreparedStatement query, String key) throws SQLException {
    query.setString(1, key);
    try (var row = query.executeQuery()) {
      return row.next() ? row.getString(1) : "String";
    }
  }
}
