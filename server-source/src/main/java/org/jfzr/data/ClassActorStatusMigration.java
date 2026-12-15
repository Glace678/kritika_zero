/*
 * 【模块职责】导入职业初始状态与来源摘要。
 * 【上游入口与下游输出】GameplayMigration 从 ClassInfo.src_file 读 DefaultStatus，写 class_actor_status_default。
 * 【线程模型与不变量】默认值与来源标记一次提交，已有路径不重导，未知类型保留 String。
 * 【安全修改指南（供人类与轻量 AI 阅读）】用合成 XML 检查二次导入和路径越界，路径标记不是热更新。
 */
package org.jfzr.data;

import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.Map.Entry;
import org.jfzr.data.dao.QuestRulesDao;
import org.w3c.dom.Element;
import org.w3c.dom.NodeList;

public final class ClassActorStatusMigration {
  private ClassActorStatusMigration() {}

  public static void apply(Database database, String applyKey) {
    Path currentPath =
        (applyKey != null && !applyKey.isBlank()
                ? Path.of(applyKey)
                : database.file().getParent().resolve("../../Resource"))
            .toAbsolutePath()
            .normalize()
            .resolve("Common/Database");

    try (Connection connection = database.open();
        Statement statement = connection.createStatement(); ) {
      connection.setAutoCommit(false);

      try {
        statement.execute(
            "CREATE TABLE IF NOT EXISTS class_actor_status_default(class_id TEXT NOT"
                + " NULL,status_key TEXT NOT NULL,status_type TEXT NOT NULL,value TEXT NOT"
                + " NULL,source TEXT NOT NULL,PRIMARY KEY(class_id,status_key))");
        statement.execute(
            "CREATE TABLE IF NOT EXISTS class_actor_status_source(source_file TEXT PRIMARY"
                + " KEY,sha256 TEXT NOT NULL,imported_at TEXT NOT NULL DEFAULT CURRENT_TIMESTAMP)");
        ArrayList entries = new ArrayList();

        try (ResultSet rows =
            statement.executeQuery(
                "SELECT DISTINCT src_file FROM ClassInfo WHERE src_file IS NOT NULL ORDER BY"
                    + " src_file")) {
          while (rows.next()) {
            entries.add(rows.getString(1));
          }
        }

        for (String text : (java.lang.Iterable<String>) (java.lang.Iterable<?>) (entries)) {
          importActorSource(connection, currentPath, text);
        }

        connection.commit();
      } catch (Exception failure) {
        connection.rollback();
        throw failure;
      }
    } catch (Exception currentFailure) {
      throw new IllegalStateException(
          "Import class-specific actor defaults failed", currentFailure);
    }
  }

  private static void importActorSource(Connection connection, Path currentPath, String text)
      throws Exception {
    if (alreadyImported(connection, text)) {
      return;
    }
    Path localPath = currentPath.resolve(text).normalize();
    if (!localPath.startsWith(currentPath)) {
      throw new IllegalArgumentException("Invalid class source path");
    }
    NodeList nodeList = QuestRulesDao.document(localPath).getElementsByTagName("item");
    for (int index = 0; index < nodeList.getLength(); index++) {
      Element element = (Element) nodeList.item(index);
      if (element.getAttribute("type").equals("Apple::Sdb::ClassInfo")) {
        importDefaultStatuses(connection, text, QuestRulesDao.read(element));
      }
    }
    try (PreparedStatement insertClassActorStatusSource =
        connection.prepareStatement(
            "INSERT INTO class_actor_status_source(source_file,sha256) VALUES(?,?)")) {
      insertClassActorStatusSource.setString(1, text);
      insertClassActorStatusSource.setString(
          2,
          HexFormat.of()
              .formatHex(
                  MessageDigest.getInstance("SHA-256").digest(Files.readAllBytes(localPath))));
      insertClassActorStatusSource.executeUpdate();
    }
  }

  private static boolean alreadyImported(Connection connection, String text) throws Exception {
    try (PreparedStatement findClassActorStatusSource =
        connection.prepareStatement(
            "SELECT 1 FROM class_actor_status_source WHERE source_file=?")) {
      findClassActorStatusSource.setString(1, text);
      try (ResultSet currentRows = findClassActorStatusSource.executeQuery()) {
        return currentRows.next();
      }
    }
  }

  private static void importDefaultStatuses(
      Connection connection, String text, QuestRulesDao.Value currentValue) throws Exception {
    String localValue = currentValue.value("Id");
    for (Entry entry : currentValue.child("DefaultStatus").pairs().entrySet()) {
      String currentText = findStatusType(connection, (String) entry.getKey());
      try (PreparedStatement insertClassActorStatusDefault =
          connection.prepareStatement(
              "INSERT OR IGNORE INTO class_actor_status_default VALUES(?,?,?,?,?)")) {
        insertClassActorStatusDefault.setString(1, localValue);
        insertClassActorStatusDefault.setString(2, (String) entry.getKey());
        insertClassActorStatusDefault.setString(3, currentText);
        insertClassActorStatusDefault.setString(4, (String) entry.getValue());
        insertClassActorStatusDefault.setString(5, text + "/DefaultStatus");
        insertClassActorStatusDefault.executeUpdate();
      }
    }
  }

  private static String findStatusType(Connection connection, String statusKey) throws Exception {
    try (PreparedStatement findRoleProtocolStatusType =
        connection.prepareStatement(
            "SELECT status_type FROM role_protocol_status_type WHERE status_key=?")) {
      findRoleProtocolStatusType.setString(1, statusKey);
      try (ResultSet localRows = findRoleProtocolStatusType.executeQuery()) {
        if (localRows.next()) {
          return localRows.getString(1);
        }
        return "String";
      }
    }
  }
}
