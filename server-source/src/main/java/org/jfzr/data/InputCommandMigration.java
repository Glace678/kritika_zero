/*
 * 【模块职责】解析默认输入指令与按需补齐帐号选项结构。
 * 【上游入口与下游输出】GameplayMigration 导入 InputCommand.xml，LoginBusinessFrames 用 ensureAccount 准备账号选项。
 * 【线程模型与不变量】导入和缺省归一化在同一事务，更新约束到原默认来源及缺失指令。
 * 【安全修改指南（供人类与轻量 AI 阅读）】回归不支持的组合键和已有自定义值，不能用迁移清空自定义设置。
 */
package org.jfzr.data;

import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.List;
import javax.xml.parsers.DocumentBuilderFactory;
import org.w3c.dom.Document;
import org.w3c.dom.Element;
import org.w3c.dom.Node;

public final class InputCommandMigration {
  private static final String LEGACY_SOURCE =
      "native 00B977A0 + OptionController SetDefaultCommands";
  private static final String SOURCE = "InputCommand.xml normalized defaults";

  private InputCommandMigration() {}

  public static List<InputCommandMigration.Binding> read(Path path) throws Exception {
    DocumentBuilderFactory documentBuilderFactory = DocumentBuilderFactory.newInstance();
    documentBuilderFactory.setFeature("http://apache.org/xml/features/disallow-doctype-decl", true);
    documentBuilderFactory.setAttribute(
        "http://javax.xml.XMLConstants/property/accessExternalDTD", "");
    documentBuilderFactory.setAttribute(
        "http://javax.xml.XMLConstants/property/accessExternalSchema", "");
    Document document = documentBuilderFactory.newDocumentBuilder().parse(path.toFile());
    Element element = document.getDocumentElement();
    if (!element.getTagName().equals("commands")) {
      throw new IllegalArgumentException("Unexpected input command root");
    }

    ArrayList entries = new ArrayList();

    for (Node node = element.getFirstChild(); node != null; node = node.getNextSibling()) {
      if (!(node instanceof Element currentElement && currentElement.getTagName().equals("item"))) {
        continue;
      }

      String attribute = currentElement.getAttribute("id");
      String text = null;
      ArrayList currentEntries = new ArrayList();

      for (Node currentNode = currentElement.getFirstChild();
          currentNode != null;
          currentNode = currentNode.getNextSibling()) {
        if (currentNode instanceof Element) {
          Element localElement = (Element) currentNode;
          if (localElement.getTagName().equals("defaultKey")) {
            text = localElement.getAttribute("value");
          }

          if (localElement.getTagName().equals("func")) {
            currentEntries.add(localElement);
          }
        }
      }

      if (attribute.isBlank() || text == null) {
        throw new IllegalArgumentException("Incomplete input binding: " + attribute);
      }

      String[] split = text.split("\\+", -1);
      if (split.length > 2) {
        throw new IllegalArgumentException("Unsupported key combination: " + text);
      }

      for (Element element2 :
          (java.lang.Iterable<Element>) (java.lang.Iterable<?>) (currentEntries)) {
        String currentAttribute = element2.getAttribute("name");
        String localAttribute = element2.getAttribute("state");
        if (currentAttribute.isBlank() || localAttribute.isBlank()) {
          throw new IllegalArgumentException("Incomplete input function: " + attribute);
        }

        entries.add(
            new InputCommandMigration.Binding(
                entries.size(),
                attribute,
                split[0],
                currentAttribute,
                localAttribute,
                "",
                split.length == 2 ? split[1] : ""));
      }
    }

    if (entries.isEmpty()) {
      throw new IllegalArgumentException("No default input commands");
    } else {
      return List.copyOf(entries);
    }
  }

  private static void normalizeMissingCommands(Connection connection, String defaults)
      throws java.sql.SQLException {
    String field = "'$.IC.Commands'";
    String sql =
        "UPDATE account_protocol_option SET json_value=json_set(json_value,"
            + field
            + ",json(?)),source=?,updated_at=CURRENT_TIMESTAMP WHERE source=? AND CASE WHEN"
            + " json_valid(json_value) THEN json_type(json_value)='object' AND"
            + " (json_type(json_value,'$.IC') IS NULL OR json_type(json_value,'$.IC')='object') AND"
            + " (json_type(json_value,"
            + field
            + ") IS NULL "
            + "OR (json_type(json_value,"
            + field
            + ")='array' AND json_array_length(json_value,"
            + field
            + ")=0)) ELSE 0 END";
    try (PreparedStatement update = connection.prepareStatement(sql)) {
      update.setString(1, defaults);
      update.setString(2, "InputCommand.xml normalized defaults");
      update.setString(3, "native 00B977A0 + OptionController SetDefaultCommands");
      update.executeUpdate();
    }
  }

  public static void apply(Database database, String applyKey) {
    try (Connection connection = database.open();
        Statement statement = connection.createStatement(); ) {
      connection.setAutoCommit(false);

      try {
        statement.execute(
            "CREATE TABLE IF NOT EXISTS input_command_default(ordinal INTEGER PRIMARY"
                + " KEY,binding_id TEXT NOT NULL,key_name TEXT NOT NULL,command_name TEXT NOT"
                + " NULL,key_state TEXT NOT NULL,active_state TEXT NOT NULL,with_key TEXT NOT"
                + " NULL,enabled INTEGER NOT NULL DEFAULT 1,source TEXT NOT NULL)");
        statement.execute(
            "CREATE TABLE IF NOT EXISTS input_command_default_source(source_file TEXT PRIMARY"
                + " KEY,sha256 TEXT NOT NULL,command_count INTEGER NOT NULL,imported_at TEXT NOT"
                + " NULL DEFAULT CURRENT_TIMESTAMP)");

        boolean currentEnabled;
        try (ResultSet rows =
            statement.executeQuery(
                "SELECT 1 FROM input_command_default_source WHERE"
                    + " source_file='AppleMain/UI2/InputCommand.xml'")) {
          currentEnabled = rows.next();
        }

        if (!currentEnabled) {
          importCommandDefaults(applyKey, connection);
        }

        String currentCommands = commands(connection);

        normalizeMissingCommands(connection, currentCommands);

        connection.commit();
      } catch (Exception failure) {
        connection.rollback();
        throw failure;
      }
    } catch (Exception currentFailure) {
      throw new IllegalStateException("Input command business migration failed", currentFailure);
    }
  }

  private static void importCommandDefaults(String applyKey, Connection connection)
      throws Exception {
    Path path = Path.of(applyKey).resolve("AppleMain/UI2/InputCommand.xml");
    List entries = read(path);

    try (PreparedStatement insertInputCommandDefault =
        connection.prepareStatement(
            "INSERT OR IGNORE INTO input_command_default VALUES(?,?,?,?,?,?,?,1,?)")) {
      for (InputCommandMigration.Binding currentBinding :
          (java.lang.Iterable<InputCommandMigration.Binding>) (java.lang.Iterable<?>) (entries)) {
        insertInputCommandDefault.setInt(1, currentBinding.ordinal());
        insertInputCommandDefault.setString(2, currentBinding.id());
        insertInputCommandDefault.setString(3, currentBinding.key());
        insertInputCommandDefault.setString(4, currentBinding.name());
        insertInputCommandDefault.setString(5, currentBinding.state());
        insertInputCommandDefault.setString(6, currentBinding.activeState());
        insertInputCommandDefault.setString(7, currentBinding.withKey());
        insertInputCommandDefault.setString(8, "InputCommand.xml normalized defaults");
        insertInputCommandDefault.addBatch();
      }

      insertInputCommandDefault.executeBatch();
    }

    try (PreparedStatement insertInputCommandDefaultSource =
        connection.prepareStatement(
            "INSERT INTO input_command_default_source(source_file,sha256,command_count)"
                + " VALUES('AppleMain/UI2/InputCommand.xml',?,?)")) {
      insertInputCommandDefaultSource.setString(
          1,
          HexFormat.of()
              .formatHex(MessageDigest.getInstance("SHA-256").digest(Files.readAllBytes(path))));
      insertInputCommandDefaultSource.setInt(2, entries.size());
      insertInputCommandDefaultSource.executeUpdate();
    }
  }

  private static String commands(Connection connection) throws SQLException {
    String text;
    try (Statement statement = connection.createStatement();
        ResultSet rows =
            statement.executeQuery(
                "SELECT"
                    + (" json_group_array(json_object('activeState',active_state,'key',key_name"
                        + ",'name',command_name,'state',key_state,'withKey',with_key))")
                    + " FROM (SELECT * FROM input_command_default WHERE enabled=1 ORDER BY"
                    + " ordinal)"); ) {
      if (!rows.next()) {
        throw new IllegalStateException("Missing input binding defaults");
      }

      String currentText = rows.getString(1);
      if (currentText == null || currentText.equals("[]")) {
        throw new IllegalStateException("No enabled input binding defaults");
      }

      text = currentText;
    }

    return text;
  }

  public static void ensureAccount(Connection connection, long ensureAccountId)
      throws SQLException {
    try (PreparedStatement insertAccountProtocolOption =
        connection.prepareStatement(
            "INSERT OR IGNORE INTO account_protocol_option(account_id,json_value,source)"
                + " VALUES(?,json_object('IC',json_object('Commands',json(?)),'OP',json_array(),'Ver',1),?)")) {
      insertAccountProtocolOption.setLong(1, ensureAccountId);
      insertAccountProtocolOption.setString(2, commands(connection));
      insertAccountProtocolOption.setString(3, "InputCommand.xml normalized defaults");
      insertAccountProtocolOption.executeUpdate();
    }
  }

  public static record Binding(
      int ordinal,
      String id,
      String key,
      String name,
      String state,
      String activeState,
      String withKey) {}
}
