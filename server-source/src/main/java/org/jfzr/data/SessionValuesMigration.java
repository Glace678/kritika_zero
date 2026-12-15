/*
 * 【模块职责】建立体力、账号状态及染色点相关规则和记录表。
 * 【上游入口与下游输出】GameplayMigration 读 GeneralInfo_CN.xml 等配置，供 SessionValuesDao 查体力和产品。
 * 【线程模型与不变量】单连接事务写规则和来源标记，缺基础体力或非法值回滚。
 * 【安全修改指南（供人类与轻量 AI 阅读）】用静态假源覆盖无 MaxFatigue、重复启动和默认不修改账面余额。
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

public final class SessionValuesMigration {
  private SessionValuesMigration() {}

  public static void apply(Database database, String applyKey) {
    Path path =
        applyKey != null && !applyKey.isBlank()
            ? Path.of(applyKey)
            : database.file().getParent().resolve("../../Resource");

    try (Connection connection = database.open();
        Statement statement = connection.createStatement(); ) {
      connection.setAutoCommit(false);

      try {
        statement.execute(
            "CREATE TABLE IF NOT EXISTS fatigue_rule(id INTEGER PRIMARY KEY CHECK(id=1),base_max"
                + " INTEGER NOT NULL CHECK(base_max>=0),source TEXT NOT NULL)");
        statement.execute(
            "CREATE TABLE IF NOT EXISTS vip_fatigue_rule(vip_step TEXT NOT NULL,step_level INTEGER"
                + " NOT NULL,bonus INTEGER NOT NULL CHECK(bonus>=0),source TEXT NOT NULL,PRIMARY"
                + " KEY(vip_step,step_level))");
        statement.execute(
            "CREATE TABLE IF NOT EXISTS character_fatigue(character_id INTEGER PRIMARY"
                + " KEY,business_day TEXT NOT NULL,base_spent INTEGER NOT NULL DEFAULT 0"
                + " CHECK(base_spent>=0),membership_spent INTEGER NOT NULL DEFAULT 0"
                + " CHECK(membership_spent>=0))");
        statement.execute(
            "CREATE TABLE IF NOT EXISTS account_secondary_password_state(account_id INTEGER PRIMARY"
                + " KEY,is_configured INTEGER NOT NULL DEFAULT 0 CHECK(is_configured IN(0,1)))");
        statement.execute(
            "CREATE TABLE IF NOT EXISTS account_dye_point(account_id INTEGER PRIMARY KEY,points"
                + " INTEGER NOT NULL DEFAULT 0 CHECK(points BETWEEN 0 AND 2147483647))");
        statement.execute(
            "CREATE TABLE IF NOT EXISTS dye_point_product(oid_product INTEGER PRIMARY KEY,points"
                + " INTEGER NOT NULL CHECK(points>0),source TEXT NOT NULL)");
        statement.execute(
            "CREATE TABLE IF NOT EXISTS dye_point_purchase(id INTEGER PRIMARY KEY"
                + " AUTOINCREMENT,account_id INTEGER NOT NULL,oid_product INTEGER NOT"
                + " NULL,cash_cost INTEGER NOT NULL,points_added INTEGER NOT NULL,old_points"
                + " INTEGER NOT NULL,new_points INTEGER NOT NULL,created_at TEXT NOT NULL DEFAULT"
                + " CURRENT_TIMESTAMP)");
        statement.execute(
            "CREATE TABLE IF NOT EXISTS session_value_import(source TEXT PRIMARY KEY,imported_at"
                + " TEXT NOT NULL DEFAULT CURRENT_TIMESTAMP)");

        boolean enabled;
        try (ResultSet rows =
            statement.executeQuery(
                "SELECT 1 FROM session_value_import WHERE source='China session business values"
                    + " v1'")) {
          enabled = rows.next();
        }

        if (!enabled) {
          importSessionValues(connection, statement, path);
        }

        connection.commit();
      } catch (Exception failure) {
        connection.rollback();
        throw failure;
      }
    } catch (Exception currentFailure) {
      throw new IllegalStateException("Migrate session business values failed", currentFailure);
    }
  }

  private static Document read(Path path) throws Exception {
    DocumentBuilderFactory documentBuilderFactory = DocumentBuilderFactory.newInstance();
    documentBuilderFactory.setFeature("http://apache.org/xml/features/disallow-doctype-decl", true);
    documentBuilderFactory.setAttribute(
        "http://javax.xml.XMLConstants/property/accessExternalDTD", "");
    documentBuilderFactory.setAttribute(
        "http://javax.xml.XMLConstants/property/accessExternalSchema", "");
    return documentBuilderFactory.newDocumentBuilder().parse(path.toFile());
  }

  private static Element child(Element element, String childKey) {
    if (element == null) {
      return null;
    } else {
      for (Node node = element.getFirstChild(); node != null; node = node.getNextSibling()) {
        if (node instanceof Element currentElement
            && currentElement.getTagName().equals(childKey)) {
          return currentElement;
        }
      }

      return null;
    }
  }

  private static String required(Element element, String requiredKey) {
    Element currentElement = child(element, requiredKey);
    if (currentElement != null && currentElement.hasAttribute("value")) {
      return currentElement.getAttribute("value");
    } else {
      throw new IllegalStateException("Missing " + requiredKey);
    }
  }

  private static void importSessionValues(Connection connection, Statement statement, Path path)
      throws Exception {
    importBaseFatigue(connection, path);
    importVipFatigue(connection, path);
    importDyePointProducts(connection, path);
    statement.execute(
        "INSERT INTO session_value_import(source) VALUES('China session business values" + " v1')");
  }

  private static void importBaseFatigue(Connection connection, Path path) throws Exception {
    Document document = read(path.resolve("Common/Database/GeneralInfo_CN.xml"));
    NodeList nodeList = document.getElementsByTagName("MaxFatigue");
    if (nodeList.getLength() != 1) {
      throw new IllegalStateException("Missing China MaxFatigue");
    }

    double doubleValue = Double.parseDouble(((Element) nodeList.item(0)).getAttribute("value"));
    if (!Double.isFinite(doubleValue)
        || doubleValue < 0.0
        || doubleValue != Math.rint(doubleValue)
        || doubleValue > 2.147483647E9) {
      throw new IllegalStateException("Invalid base fatigue");
    }

    try (PreparedStatement insertFatigueRule =
        connection.prepareStatement(
            "INSERT OR IGNORE INTO fatigue_rule"
                + " VALUES(1,?,'GeneralInfo_CN.xml/MaxFatigue')")) {
      insertFatigueRule.setInt(1, (int) doubleValue);
      insertFatigueRule.executeUpdate();
    }
  }

  private static void importVipFatigue(Connection connection, Path path) throws Exception {
    NodeList currentNodeList =
        read(path.resolve("Common/Database/VipInfo.xml")).getElementsByTagName("VipInfos");
    if (currentNodeList.getLength() != 1) {
      throw new IllegalStateException("Missing VipInfos");
    }

    try (PreparedStatement insertVipFatigueRule =
        connection.prepareStatement(
            "INSERT OR IGNORE INTO vip_fatigue_rule"
                + " VALUES(?,?,?,'VipInfo.xml/BonusFatigue')")) {
      for (Node node = currentNodeList.item(0).getFirstChild();
          node != null;
          node = node.getNextSibling()) {
        if (!(node instanceof Element)) {
          continue;
        }

        Element element = (Element) node;
        if (element.getTagName().equals("item")) {
          batchVipFatigue(insertVipFatigueRule, element);
        }
      }

      insertVipFatigueRule.executeBatch();
    }
  }

  private static void importDyePointProducts(Connection connection, Path path) throws Exception {
    NodeList localNodeList =
        read(path.resolve("Common/Database/DirectPurchaseProductInfo.xml"))
            .getElementsByTagName("AvatarDyeInfos");
    if (localNodeList.getLength() != 1) {
      throw new IllegalStateException("Missing AvatarDyeInfos");
    }

    try (PreparedStatement insertDyePointProduct =
        connection.prepareStatement(
            "INSERT OR IGNORE INTO dye_point_product"
                + " VALUES(?,?,'DirectPurchaseProductInfo.xml/AvatarDyeInfos')")) {
      for (Node currentNode = localNodeList.item(0).getFirstChild();
          currentNode != null;
          currentNode = currentNode.getNextSibling()) {
        if (!(currentNode instanceof Element)) {
          continue;
        }

        Element localElement = (Element) currentNode;
        if (localElement.getTagName().equals("item")) {
          insertDyePointProduct.setLong(
              1, Long.parseLong(required(child(localElement, "Info"), "OidProduct")));
          insertDyePointProduct.setInt(2, Integer.parseInt(required(localElement, "DyePoint")));
          insertDyePointProduct.addBatch();
        }
      }

      insertDyePointProduct.executeBatch();
    }
  }

  private static void batchVipFatigue(PreparedStatement insertVipFatigueRule, Element element)
      throws Exception {
    Element currentElement = child(element, "value");
    if (currentElement != null) {
      insertVipFatigueRule.setString(1, required(currentElement, "VipStepType"));
      insertVipFatigueRule.setInt(2, Integer.parseInt(required(currentElement, "StepLevel")));
      insertVipFatigueRule.setInt(3, Integer.parseInt(required(currentElement, "BonusFatigue")));
      insertVipFatigueRule.addBatch();
    }
  }
}
