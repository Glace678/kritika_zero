/*
 * 【模块职责】导入普通等级的经验曲线和等级上限。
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

      connection.setAutoCommit(false);

      try {
        for (String text :
            Database.splitStatements(new String(input.readAllBytes(), StandardCharsets.UTF_8))) {
          statement.execute(text);
        }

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

        try (PreparedStatement insertGameplaySetting =
            connection.prepareStatement(
                "INSERT OR IGNORE INTO gameplay_setting(key,value,source) VALUES(?,?,?)")) {
          insertGameplaySetting.setString(1, "progression.max_level");
          insertGameplaySetting.setString(2, Integer.toString(currentNumber));
          insertGameplaySetting.setString(3, "GeneralInfo_CN.xml#MaxLevel");
          insertGameplaySetting.executeUpdate();
        }

        connection.commit();
      } catch (Exception failure) {
        connection.rollback();
        throw failure;
      }
    } catch (Exception currentFailure) {
      throw new IllegalStateException("Import ordinary experience curve failed", currentFailure);
    }
  }

  private static int importExperienceCurve(Connection connection, Element element)
      throws Exception {
    int number = 0;

    try (PreparedStatement insertCharacterExpCurve =
        connection.prepareStatement("INSERT OR IGNORE INTO character_exp_curve VALUES(?,?,?)")) {
      for (Node node = element.getFirstChild(); node != null; node = node.getNextSibling()) {
        if (!(node instanceof Element)) {
          continue;
        }

        Element currentElement = (Element) node;
        if (currentElement.getTagName().equals("item")) {
          long identifier = Long.parseLong(currentElement.getAttribute("value"));
          if (identifier <= 0L) {
            throw new IllegalArgumentException("Invalid experience curve");
          }

          insertCharacterExpCurve.setInt(1, ++number);
          insertCharacterExpCurve.setLong(2, identifier);
          insertCharacterExpCurve.setString(3, "ExpTable.xml#ExpTable[" + (number - 1) + "]");
          insertCharacterExpCurve.addBatch();
        }
      }

      insertCharacterExpCurve.executeBatch();
    }

    return number;
  }
}
