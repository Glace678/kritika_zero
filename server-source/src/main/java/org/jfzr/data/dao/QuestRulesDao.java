/* 【模块职责】读取任务规则并提供原始静态 XML 的值模型。
 * 【上游入口与下游输出】多个启动迁移和 QuestRuntimeDao 用规则查找、DOM 解码和序列化。
 * 【线程模型与不变量】XML 构建器按线程隔离；缺任务返回 null，与空值节点 EMPTY 区别。
 * 【安全修改指南（供人类与轻量 AI 阅读）】测试缺任务、缺嵌套节点以及外部 XML 被拒，不把解析等同于完成任务。
 */

package org.jfzr.data.dao;

import java.io.StringReader;
import java.io.StringWriter;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import javax.xml.parsers.DocumentBuilderFactory;
import javax.xml.transform.Transformer;
import javax.xml.transform.TransformerFactory;
import javax.xml.transform.dom.DOMSource;
import javax.xml.transform.stream.StreamResult;
import org.jfzr.data.Database;
import org.w3c.dom.Document;
import org.w3c.dom.Element;
import org.w3c.dom.Node;
import org.xml.sax.InputSource;

public final class QuestRulesDao {
  private final Database db;
  public static final QuestRulesDao.Value EMPTY = new QuestRulesDao.Value("", "", "", List.of());
  private static final java.util.concurrent.ConcurrentHashMap<String, QuestRulesDao.Value>
      PARSED_VALUES = new java.util.concurrent.ConcurrentHashMap<>(2560);
  private static final ThreadLocal<javax.xml.parsers.DocumentBuilder> BUILDERS =
      ThreadLocal.withInitial(
          () -> {
            try {
              return factory().newDocumentBuilder();
            } catch (Exception failure) {
              throw new IllegalStateException("Cannot initialize XML builder", failure);
            }
          });

  public QuestRulesDao(Database inputDb) {
    this.db = inputDb;
  }

  public boolean isPromotion(String questId) {
    Rule rule = find(questId);
    return rule != null && !rule.reward("COMPLETE").value("ChangeClass").isBlank();
  }

  public QuestRulesDao.Rule find(String findKey) {
    try {
      QuestRulesDao.Rule currentRule;
      try (Connection connection = this.db.open()) {
        currentRule = find(connection, findKey);
      }

      return currentRule;
    } catch (Exception failure) {
      throw new IllegalStateException("Read quest rule failed: " + findKey, failure);
    }
  }

  public static QuestRulesDao.Rule find(Connection connection, String findKey) throws Exception {
    QuestRulesDao.Rule currentRule;
    try (PreparedStatement findQuestRuleDefinition =
        connection.prepareStatement(
            "SELECT category,level,definition_xml FROM quest_rule_definition WHERE quest_id=?")) {
      findQuestRuleDefinition.setString(1, findKey);

      try (ResultSet rows = findQuestRuleDefinition.executeQuery()) {
        if (!rows.next()) {
          return null;
        }

        currentRule =
            new QuestRulesDao.Rule(
                findKey, rows.getString(1), rows.getInt(2), parse(rows.getString(3)));
      }
    }

    return currentRule;
  }

  public List<String> ids() {
    try {
      ArrayList entries;
      try (Connection connection = this.db.open();
          Statement statement = connection.createStatement();
          ResultSet rows =
              statement.executeQuery(
                  "SELECT quest_id FROM quest_rule_definition ORDER BY level,quest_id"); ) {
        ArrayList currentEntries = new ArrayList();

        while (rows.next()) {
          currentEntries.add(rows.getString(1));
        }

        entries = currentEntries;
      }

      return entries;
    } catch (Exception failure) {
      throw new IllegalStateException("Read quest ids failed", failure);
    }
  }

  public static QuestRulesDao.Value read(Element element) {
    ArrayList entries = new ArrayList();

    for (Node node = element.getFirstChild(); node != null; node = node.getNextSibling()) {
      if (node instanceof Element currentElement) {
        entries.add(read(currentElement));
      }
    }

    return new QuestRulesDao.Value(
        element.getTagName(),
        element.getAttribute("type"),
        element.getAttribute("value"),
        List.copyOf(entries));
  }

  public static Document document(Path path) throws Exception {
    return factory().newDocumentBuilder().parse(path.toFile());
  }

  public static Document documentText(String documentTextKey) throws Exception {
    return factory().newDocumentBuilder().parse(new InputSource(new StringReader(documentTextKey)));
  }

  public static QuestRulesDao.Value parse(String parseKey) throws Exception {
    if (PARSED_VALUES.size() > 8192) {
      PARSED_VALUES.clear();
    }
    try {
      return PARSED_VALUES.computeIfAbsent(
          parseKey,
          xml -> {
            try {
              javax.xml.parsers.DocumentBuilder builder = BUILDERS.get();
              builder.reset();
              return read(
                  builder.parse(new InputSource(new StringReader(xml))).getDocumentElement());
            } catch (Exception failure) {
              throw new IllegalStateException(failure);
            }
          });
    } catch (IllegalStateException wrapped) {
      if (wrapped.getCause() instanceof Exception cause) {
        throw cause;
      }
      throw wrapped;
    }
  }

  public static String xml(Element element) throws Exception {
    TransformerFactory transformerFactory = TransformerFactory.newInstance();
    transformerFactory.setAttribute("http://javax.xml.XMLConstants/property/accessExternalDTD", "");
    transformerFactory.setAttribute(
        "http://javax.xml.XMLConstants/property/accessExternalStylesheet", "");
    Transformer transformer = transformerFactory.newTransformer();
    transformer.setOutputProperty("omit-xml-declaration", "yes");
    StringWriter stringWriter = new StringWriter();
    transformer.transform(new DOMSource(element), new StreamResult(stringWriter));
    return stringWriter.toString();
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

  public static record Rule(String id, String category, int level, QuestRulesDao.Value root) {
    public QuestRulesDao.Value accept() {
      return this.root.child("AcceptCondition");
    }

    public QuestRulesDao.Value complete() {
      return this.root.child("CompleteCondition");
    }

    public QuestRulesDao.Value reward(String inputKey) {
      return this.root.child(inputKey.equals("ACCEPT") ? "AcceptReward" : "CompleteReward");
    }
  }

  public static record Value(
      String name, String type, String text, List<QuestRulesDao.Value> children) {
    public QuestRulesDao.Value child(String childKey) {
      return this.children.stream()
          .filter(inputValue -> inputValue.name.equals(childKey))
          .findFirst()
          .orElse(QuestRulesDao.EMPTY);
    }

    public String value(String valueKey) {
      return this.child(valueKey).text;
    }

    public List<String> strings() {
      return this.children.stream()
          .map(QuestRulesDao.Value::text)
          .filter(stringsKey -> !stringsKey.isBlank())
          .toList();
    }

    public Map<String, String> pairs() {
      LinkedHashMap orderedLookup = new LinkedHashMap();

      for (QuestRulesDao.Value currentValue : this.children) {
        if (currentValue.type.equals("pair")) {
          orderedLookup.put(currentValue.value("key"), currentValue.value("value"));
        }
      }

      return orderedLookup;
    }

    public boolean empty() {
      return this.text.isBlank() && this.children.isEmpty();
    }

    public long number(String numberKey, long numberId) {
      String currentValue = this.value(numberKey);
      return currentValue.isBlank() ? numberId : Long.parseLong(currentValue);
    }
  }
}
