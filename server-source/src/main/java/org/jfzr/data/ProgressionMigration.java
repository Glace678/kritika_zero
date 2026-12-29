/* 【模块职责】导入普通等级的经验曲线和等级上限。
 * 【上游入口与下游输出】GameplayMigration 结合 ExpTable.xml、GeneralInfo_CN.xml 写角色经验曲线与设置。
 * 【线程模型与不变量】规则、曲线和上限在同一事务，上限必须有曲线对应。
 * 【安全修改指南（供人类与轻量 AI 阅读）】回归空曲线和超界上限，不用真实档验证升级。
 */

package org.jfzr.data;

import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.Statement;
import java.sql.SQLException;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.Map;
import javax.xml.parsers.DocumentBuilderFactory;
import org.w3c.dom.Document;
import org.w3c.dom.Element;
import org.w3c.dom.Node;

public final class ProgressionMigration {
  private ProgressionMigration() {}

  public static void apply(Database database, String applyKey) {
    Path path =
        applyKey != null && !applyKey.isBlank()
            ? Path.of(applyKey)
            : database.file().getParent().resolve("../../Resource").normalize();

    try (Connection connection = database.open();
        Statement statement = connection.createStatement();
        InputStream input =
            ProgressionMigration.class.getResourceAsStream("/progression_defaults.sql"); ) {
      if (input == null) {
        throw new IllegalStateException("Missing progression schema");
      }

      applyTransaction(connection, statement, input, path);
    } catch (Exception currentFailure) {
      throw new IllegalStateException("Import ordinary experience curve failed", currentFailure);
    }
  }

  private static void applyTransaction(Connection connection, Statement statement, InputStream input, Path path)
      throws Exception {
    connection.setAutoCommit(false);
    try {
      for (String text : Database.splitStatements(new String(input.readAllBytes(), StandardCharsets.UTF_8))) {
        statement.execute(text);
      }
      importOrdinaryRules(connection, path);
      connection.commit();
    } catch (Exception failure) {
      org.jfzr.data.dao.TransactionRollback.connection(connection, failure);
      throw failure;
    }
  }

  private static void importOrdinaryRules(Connection connection, Path path) throws Exception {
    DocumentBuilderFactory documentBuilderFactory = DocumentBuilderFactory.newInstance();
    documentBuilderFactory.setFeature(
        "http://apache.org/xml/features/disallow-doctype-decl", true);
    documentBuilderFactory.setAttribute(
        "http://javax.xml.XMLConstants/property/accessExternalDTD", "");
    documentBuilderFactory.setAttribute(
        "http://javax.xml.XMLConstants/property/accessExternalSchema", "");
    Document document =
        documentBuilderFactory
            .newDocumentBuilder()
            .parse(path.resolve("Common/Database/ExpTable.xml").toFile());
    Element element = (Element) document.getElementsByTagName("ExpTable").item(0);
    if (element == null) {
      throw new IllegalStateException("Missing ordinary ExpTable");
    }

    int number = importExperienceCurve(connection, element);
    if (number == 0) {
      throw new IllegalStateException("Empty experience curve");
    }

    Document currentDocument =
        documentBuilderFactory
            .newDocumentBuilder()
            .parse(path.resolve("Common/Database/GeneralInfo_CN.xml").toFile());
    Element localElement = (Element) currentDocument.getElementsByTagName("MaxLevel").item(0);
    if (localElement == null) {
      throw new IllegalStateException("Missing configured maximum level");
    }

    int currentNumber = Integer.parseInt(localElement.getAttribute("value"));
    if (currentNumber < 1 || currentNumber > number) {
      throw new IllegalStateException("Maximum level outside ordinary curve");
    }

    storeMaximum(connection, currentNumber);
  }

  private static boolean hasMaximum(Connection connection) throws SQLException {
    try (var sql = connection.createStatement();
        var row = sql.executeQuery("SELECT 1 FROM gameplay_setting WHERE key='progression.max_level'")) {
      return row.next();
    }
  }

  private static void storeMaximum(Connection connection, int maximum) throws SQLException {
    if (hasMaximum(connection)) {
      return; // Preserve the existing local override and avoid an ordinary warm-start write.
    }
    try (var insert = connection.prepareStatement(
        "INSERT OR IGNORE INTO gameplay_setting(key,value,source) VALUES(?,?,?)")) {
      insert.setString(1, "progression.max_level");
      insert.setString(2, Integer.toString(maximum));
      insert.setString(3, "GeneralInfo_CN.xml#MaxLevel");
      insert.executeUpdate();
    }
    try (var query = connection.prepareStatement(
        "SELECT value,source FROM gameplay_setting WHERE key='progression.max_level'");
        var row = query.executeQuery()) {
      if (!row.next() || !Integer.toString(maximum).equals(row.getString(1))
          || !"GeneralInfo_CN.xml#MaxLevel".equals(row.getString(2))) {
        throw new SQLException("Progression maximum not persisted exactly");
      }
    }
  }

  private static HashSet<Integer> existingLevels(Connection connection) throws SQLException {
    var existing = new HashSet<Integer>();
    try (var statement = connection.createStatement();
        var rows = statement.executeQuery("SELECT level FROM character_exp_curve")) {
      while (rows.next()) {
        existing.add(rows.getInt(1));
      }
    }
    return existing;
  }

  private static int importExperienceCurve(Connection connection, Element element) throws Exception {
    var existing = existingLevels(connection);
    var pending = new LinkedHashMap<Integer, Long>();
    int number = 0;
    try (var insert = connection.prepareStatement("INSERT OR IGNORE INTO character_exp_curve VALUES(?,?,?)")) {
      for (Node node = element.getFirstChild(); node != null; node = node.getNextSibling()) {
        if (!(node instanceof Element item) || !item.getTagName().equals("item")) {
          continue;
        }
        long required = Long.parseLong(item.getAttribute("value"));
        if (required <= 0L) {
          throw new IllegalArgumentException("Invalid experience curve");
        }
        number++;
        if (existing.contains(number)) {
          continue;
        }
        addCurveRow(insert, number, required);
        pending.put(number, required);
      }
      if (!pending.isEmpty()) {
        insert.executeBatch();
        verifyNewCurveRows(connection, pending);
      }
    }
    return number;
  }

  private static void addCurveRow(PreparedStatement insert, int level, long required) throws SQLException {
    insert.setInt(1, level);
    insert.setLong(2, required);
    insert.setString(3, curveSource(level));
    insert.addBatch();
  }

  private static String curveSource(int level) {
    return "ExpTable.xml#ExpTable[" + (level - 1) + "]";
  }

  private static void verifyNewCurveRows(Connection connection, Map<Integer, Long> pending) throws SQLException {
    int matched = 0;
    String query = "SELECT level,required_exp,source FROM character_exp_curve";
    try (var statement = connection.createStatement(); var rows = statement.executeQuery(query)) {
      while (rows.next()) {
        int level = rows.getInt(1);
        Long required = pending.get(level);
        if (required == null) {
          continue;
        }
        if (!required.toString().equals(rows.getString(2)) || !curveSource(level).equals(rows.getString(3))) {
          throw new SQLException("Progression curve changed while writing level " + level);
        }
        matched++;
      }
    }
    if (matched != pending.size()) {
      throw new SQLException("Incomplete ordinary experience curve");
    }
  }
}
