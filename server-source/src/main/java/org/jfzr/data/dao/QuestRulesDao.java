/* 【模块职责】读取任务规则并提供原始静态 XML 的值模型。
 * 【上游入口与下游输出】多个启动迁移和 QuestRuntimeDao 用规则查找、DOM 解码和序列化。
 * 【线程模型与不变量】XML 构建器按线程隔离；缺任务返回 null，与空值节点 EMPTY 区别。
 * 【安全修改指南（供人类与轻量 AI 阅读）】测试缺任务、缺嵌套节点以及外部 XML 被拒，不把解析等同于完成任务。
 */

package org.jfzr.data.dao;

import java.io.InputStream;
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
import javax.xml.XMLConstants;
import javax.xml.parsers.DocumentBuilderFactory;
import javax.xml.parsers.SAXParser;
import javax.xml.parsers.SAXParserFactory;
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
  private static final ThreadLocal<QuestValueReader> VALUE_READERS =
      ThreadLocal.withInitial(QuestValueReader::new);

  public QuestRulesDao(Database inputDb) {
    this.db = inputDb;
  }

  public boolean isPromotion(String questId) {
    Rule rule = find(questId);
    return rule != null && !rule.reward("COMPLETE").value("ChangeClass").isBlank();
  }

  public QuestRulesDao.Rule find(String findKey) {
    try (Connection connection = this.db.open()) {
      return find(connection, findKey);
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
    String query = "SELECT quest_id FROM quest_rule_definition ORDER BY level,quest_id";
    try (var connection = db.open();
        var statement = connection.createStatement();
        var rows = statement.executeQuery(query)) {
      var ids = new ArrayList<String>();
      while (rows.next()) {
        ids.add(rows.getString(1));
      }
      return ids;
    } catch (Exception failure) {
      throw new IllegalStateException("Read quest ids failed", failure);
    }
  }

  public static QuestRulesDao.Value read(Element element) {
    var entries = new ArrayList<QuestRulesDao.Value>();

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

  /** One independent streaming scanner, with the same external-resource prohibitions as task parsing. */
  public static SAXParser secureXmlScanner() {
    try {
      var factory = SAXParserFactory.newDefaultInstance();
      factory.setNamespaceAware(false);
      factory.setXIncludeAware(false);
      factory.setFeature(XMLConstants.FEATURE_SECURE_PROCESSING, true);
      factory.setFeature("http://apache.org/xml/features/disallow-doctype-decl", true);
      SAXParser parser = factory.newSAXParser();
      parser.setProperty(XMLConstants.ACCESS_EXTERNAL_DTD, "");
      parser.setProperty(XMLConstants.ACCESS_EXTERNAL_SCHEMA, "");
      return parser;
    } catch (Exception failure) {
      throw new IllegalStateException("Cannot initialize a secure XML scanner", failure);
    }
  }

  public static Document document(Path path) throws Exception {
    return factory().newDocumentBuilder().parse(path.toFile());
  }

  public static Document document(InputStream source) throws Exception {
    return factory().newDocumentBuilder().parse(source);
  }

  public static Document documentText(String documentTextKey) throws Exception {
    return document(new InputSource(new StringReader(documentTextKey)));
  }

  public static Document document(InputSource source) throws Exception {
    return factory().newDocumentBuilder().parse(source);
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
              return VALUE_READERS.get().parse(xml);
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

  // The index needs admission and completion constraints, not reward trees for every quest.
  static Value parseForAvailability(String xml) throws Exception {
    var cached = PARSED_VALUES.get(xml);
    return cached != null ? cached : VALUE_READERS.get().parse(xml, true);
  }

  static Value parseAcceptance(String xml) throws Exception {
    return parseForAvailability(xml).child("AcceptCondition");
  }

  /** One writer per serial catalog import; each row still gets its own output buffer. */
  public static final class XmlWriter {
    private final Transformer transformer;

    public XmlWriter() throws Exception {
      var factory = TransformerFactory.newInstance();
      factory.setAttribute("http://javax.xml.XMLConstants/property/accessExternalDTD", "");
      factory.setAttribute("http://javax.xml.XMLConstants/property/accessExternalStylesheet", "");
      transformer = factory.newTransformer();
      transformer.setOutputProperty("omit-xml-declaration", "yes");
    }

    public String write(Element element) throws Exception {
      var output = new StringWriter();
      transformer.transform(new DOMSource(element), new StreamResult(output));
      return output.toString();
    }
  }

  public static String xml(Element element) throws Exception {
    return new XmlWriter().write(element);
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

    public int repeatCount() {
      return QuestRulesDao.repeatCount(this.accept(), this.root);
    }
  }

  static int repeatCount(QuestRulesDao.Value accept) {
    return repeatCount(accept, null);
  }

  static int repeatCount(QuestRulesDao.Value accept, QuestRulesDao.Value root) {
    String raw = accept.value("RepeatCount");
    if (raw.isBlank() && root != null) {
      raw = root.value("RepeatCount");
    }
    return raw.isBlank() ? 0 : Integer.parseInt(raw.trim());
  }

  public static record Value(
      String name, String type, String text, List<QuestRulesDao.Value> children) {
    public QuestRulesDao.Value child(String childKey) {
      for (var child : children) {
        if (child.name.equals(childKey)) {
          return child;
        }
      }
      return QuestRulesDao.EMPTY;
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
      var pairs = new LinkedHashMap<String, String>();
      for (Value child : children) {
        if (child.type.equals("pair")) {
          pairs.put(child.value("key"), child.value("value"));
        }
      }
      return pairs;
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
