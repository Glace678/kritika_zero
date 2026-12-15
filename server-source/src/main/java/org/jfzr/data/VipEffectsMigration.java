/*
 * 【模块职责】导入 VIP 各阶段和等级的状态修正。
 * 【上游入口与下游输出】GameplayMigration 读取 VipInfo.xml，输出 vip_effect_status，供 VipEffectsDao 查询。
 * 【线程模型与不变量】表、状态与导入标记事务化，已存在标记走提交后返回。
 * 【安全修改指南（供人类与轻量 AI 阅读）】用缺 VipInfos、缺 StepLevel 或坏状态验证，不改变角色 VIP。
 */
package org.jfzr.data;

import java.nio.file.Path;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.Statement;
import javax.xml.parsers.DocumentBuilderFactory;
import org.w3c.dom.Document;
import org.w3c.dom.Element;
import org.w3c.dom.Node;
import org.w3c.dom.NodeList;

public final class VipEffectsMigration {
  private static final String SOURCE = "VipInfo.xml";

  private VipEffectsMigration() {}

  public static void apply(Database database, String applyKey) {
    Path path =
        (applyKey != null && !applyKey.isBlank()
                ? Path.of(applyKey)
                : database.file().getParent().resolve("../../Resource"))
            .toAbsolutePath()
            .normalize();
    Path currentPath = path.resolve("Common/Database/VipInfo.xml").normalize();

    try (Connection connection = database.open()) {
      connection.setAutoCommit(false);

      try {
        if (createTablesAndCommitImportedEffects(connection)) {
          return;
        }

        importVipStatuses(connection, currentPath);
        try (Statement currentStatement = connection.createStatement()) {
          currentStatement.execute(
              "INSERT INTO vip_effect_import_state(source) VALUES('VipInfo.xml')");
        }

        connection.commit();
      } catch (Exception failure) {
        connection.rollback();
        throw failure;
      }
    } catch (Exception currentFailure) {
      throw new IllegalStateException("Import VIP effects failed", currentFailure);
    }
  }

  private static Element child(Element element, String childKey) {
    for (Node node = element.getFirstChild(); node != null; node = node.getNextSibling()) {
      if (node instanceof Element currentElement && currentElement.getTagName().equals(childKey)) {
        return currentElement;
      }
    }

    return null;
  }

  private static DocumentBuilderFactory factory() throws Exception {
    DocumentBuilderFactory documentBuilderFactory = DocumentBuilderFactory.newInstance();
    documentBuilderFactory.setFeature("http://apache.org/xml/features/disallow-doctype-decl", true);
    documentBuilderFactory.setAttribute(
        "http://javax.xml.XMLConstants/property/accessExternalDTD", "");
    documentBuilderFactory.setAttribute(
        "http://javax.xml.XMLConstants/property/accessExternalSchema", "");
    return documentBuilderFactory;
  }

  private static void importVipStatuses(Connection connection, Path currentPath) throws Exception {
    Document document = factory().newDocumentBuilder().parse(currentPath.toFile());
    NodeList nodeList = document.getElementsByTagName("VipInfos");
    if (nodeList.getLength() != 1) {
      throw new IllegalStateException("VipInfo.xml missing VipInfos");
    }

    Element element = (Element) nodeList.item(0);

    try (PreparedStatement insertVipEffectStatus =
        connection.prepareStatement(
            "INSERT OR IGNORE INTO"
                + " vip_effect_status(vip_step,step_level,source_min_point,status_key,status_value,source)"
                + " VALUES(?,?,?,?,?,?)")) {
      for (Node node = element.getFirstChild(); node != null; node = node.getNextSibling()) {
        if (node instanceof Element currentElement && currentElement.getTagName().equals("item")) {
          batchVipStep(insertVipEffectStatus, currentElement);
        }
      }

      insertVipEffectStatus.executeBatch();
    }
  }

  private static void batchVipStep(PreparedStatement insertVipEffectStatus, Element currentElement)
      throws Exception {
    Element localElement = child(currentElement, "key");
    Element element2 = child(currentElement, "value");
    if (localElement != null && element2 != null) {
      int number = Integer.parseInt(localElement.getAttribute("value"));
      Element element3 = child(element2, "VipStepType");
      if (element3 != null) {
        Element element4 = child(element2, "StepLevel");
        if (element4 == null) {
          throw new IllegalStateException("Missing VIP StepLevel");
        }

        Element element5 = child(element2, "Status");
        if (element5 != null) {
          batchVipValues(insertVipEffectStatus, element3, element4, element5, number);
        }
      }
    }
  }

  private static void batchVipValues(
      PreparedStatement insertVipEffectStatus,
      Element element3,
      Element element4,
      Element element5,
      int number)
      throws Exception {
    NodeList currentNodeList = element5.getElementsByTagName("item");

    for (int index = 0; index < currentNodeList.getLength(); index++) {
      Element element6 = (Element) currentNodeList.item(index);
      Element element7 = child(element6, "key");
      Element element8 = child(element6, "value");
      if (element7 != null && element8 != null) {
        insertVipEffectStatus.setString(1, element3.getAttribute("value"));
        insertVipEffectStatus.setInt(2, Integer.parseInt(element4.getAttribute("value")));
        insertVipEffectStatus.setInt(3, number);
        insertVipEffectStatus.setString(4, element7.getAttribute("value"));
        double doubleValue = Double.parseDouble(element8.getAttribute("value"));
        if (!Double.isFinite(doubleValue) || element7.getAttribute("value").isBlank()) {
          throw new IllegalArgumentException("Invalid VIP Status");
        }

        insertVipEffectStatus.setDouble(5, doubleValue);
        insertVipEffectStatus.setString(6, "VipInfo.xml");
        insertVipEffectStatus.addBatch();
      }
    }
  }

  private static boolean createTablesAndCommitImportedEffects(Connection connection)
      throws Exception {
    try (Statement statement = connection.createStatement()) {
      statement.execute(
          "CREATE TABLE IF NOT EXISTS vip_effect_status (vip_step TEXT NOT NULL, step_level"
              + " INTEGER NOT NULL, source_min_point INTEGER NOT NULL, status_key TEXT NOT"
              + " NULL, status_value REAL NOT NULL, source TEXT NOT NULL, PRIMARY"
              + " KEY(vip_step,step_level,status_key))");
      statement.execute(
          "CREATE TABLE IF NOT EXISTS vip_effect_import_state(source TEXT PRIMARY KEY,"
              + " imported_at TEXT NOT NULL DEFAULT CURRENT_TIMESTAMP)");

      try (ResultSet rows =
          statement.executeQuery(
              "SELECT 1 FROM vip_effect_import_state WHERE source='VipInfo.xml'")) {
        if (rows.next()) {
          connection.commit();
          return true;
        }
      }
    }
    return false;
  }
}
