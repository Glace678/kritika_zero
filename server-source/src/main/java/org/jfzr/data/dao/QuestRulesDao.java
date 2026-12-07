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
  private static final java.util.concurrent.ConcurrentHashMap<String, QuestRulesDao.Value> PARSED_VALUES = new java.util.concurrent.ConcurrentHashMap<>(2560);
  private static final ThreadLocal<javax.xml.parsers.DocumentBuilder> BUILDERS = ThreadLocal.withInitial(() -> {
    try {
      return factory().newDocumentBuilder();
    } catch (Exception e) {
      throw new IllegalStateException("Cannot initialize XML builder", e);
    }
  });

  public QuestRulesDao(Database var1) {
    this.db = var1;
  }

  public QuestRulesDao.Rule find(String var1) {
    try {
      QuestRulesDao.Rule var3;
      try (Connection var2 = this.db.open()) {
        var3 = find(var2, var1);
      }

      return var3;
    } catch (Exception var7) {
      throw new IllegalStateException("Read quest rule failed: " + var1, var7);
    }
  }

  public static QuestRulesDao.Rule find(Connection var0, String var1) throws Exception {
    QuestRulesDao.Rule var5;
    try (PreparedStatement var2 = var0.prepareStatement("SELECT category,level,definition_xml FROM quest_rule_definition WHERE quest_id=?")) {
      var2.setString(1, var1);

      try (ResultSet var3 = var2.executeQuery()) {
        if (!var3.next()) {
          return null;
        }

        var5 = new QuestRulesDao.Rule(var1, var3.getString(1), var3.getInt(2), parse(var3.getString(3)));
      }
    }

    return var5;
  }

  public List<String> ids() {
    try {
      ArrayList var5;
      try (
        Connection var1 = this.db.open();
        Statement var2 = var1.createStatement();
        ResultSet var3 = var2.executeQuery("SELECT quest_id FROM quest_rule_definition ORDER BY level,quest_id");
      ) {
        ArrayList var4 = new ArrayList();

        while (var3.next()) {
          var4.add(var3.getString(1));
        }

        var5 = var4;
      }

      return var5;
    } catch (Exception var12) {
      throw new IllegalStateException("Read quest ids failed", var12);
    }
  }

  public static QuestRulesDao.Value read(Element var0) {
    ArrayList var1 = new ArrayList();

    for (Node var3 = var0.getFirstChild(); var3 != null; var3 = var3.getNextSibling()) {
      if (var3 instanceof Element var2) {
        var1.add(read(var2));
      }
    }

    return new QuestRulesDao.Value(var0.getTagName(), var0.getAttribute("type"), var0.getAttribute("value"), List.copyOf(var1));
  }

  public static Document document(Path var0) throws Exception {
    return factory().newDocumentBuilder().parse(var0.toFile());
  }

  public static Document documentText(String var0) throws Exception {
    return factory().newDocumentBuilder().parse(new InputSource(new StringReader(var0)));
  }

  public static QuestRulesDao.Value parse(String var0) throws Exception {
    if (PARSED_VALUES.size() > 8192) {
      PARSED_VALUES.clear();
    }
    try {
      return PARSED_VALUES.computeIfAbsent(var0, xml -> {
        try {
          javax.xml.parsers.DocumentBuilder builder = BUILDERS.get();
          builder.reset();
          return read(builder.parse(new InputSource(new StringReader(xml))).getDocumentElement());
        } catch (Exception e) {
          throw new IllegalStateException(e);
        }
      });
    } catch (IllegalStateException wrapped) {
      if (wrapped.getCause() instanceof Exception cause) {
        throw cause;
      }
      throw wrapped;
    }
  }

  public static String xml(Element var0) throws Exception {
    TransformerFactory var1 = TransformerFactory.newInstance();
    var1.setAttribute("http://javax.xml.XMLConstants/property/accessExternalDTD", "");
    var1.setAttribute("http://javax.xml.XMLConstants/property/accessExternalStylesheet", "");
    Transformer var2 = var1.newTransformer();
    var2.setOutputProperty("omit-xml-declaration", "yes");
    StringWriter var3 = new StringWriter();
    var2.transform(new DOMSource(var0), new StreamResult(var3));
    return var3.toString();
  }

  private static DocumentBuilderFactory factory() throws Exception {
    DocumentBuilderFactory var0 = DocumentBuilderFactory.newInstance();
    var0.setFeature("http://apache.org/xml/features/disallow-doctype-decl", true);
    var0.setAttribute("http://javax.xml.XMLConstants/property/accessExternalDTD", "");
    var0.setAttribute("http://javax.xml.XMLConstants/property/accessExternalSchema", "");
    return var0;
  }

  public static record Rule(String id, String category, int level, QuestRulesDao.Value root) {
    public QuestRulesDao.Value accept() {
      return this.root.child("AcceptCondition");
    }

    public QuestRulesDao.Value complete() {
      return this.root.child("CompleteCondition");
    }

    public QuestRulesDao.Value reward(String var1) {
      return this.root.child(var1.equals("ACCEPT") ? "AcceptReward" : "CompleteReward");
    }
  }

  public static record Value(String name, String type, String text, List<QuestRulesDao.Value> children) {
    public QuestRulesDao.Value child(String var1) {
      return this.children.stream().filter(var1x -> var1x.name.equals(var1)).findFirst().orElse(QuestRulesDao.EMPTY);
    }

    public String value(String var1) {
      return this.child(var1).text;
    }

    public List<String> strings() {
      return this.children.stream().map(QuestRulesDao.Value::text).filter(var0 -> !var0.isBlank()).toList();
    }

    public Map<String, String> pairs() {
      LinkedHashMap var1 = new LinkedHashMap();

      for (QuestRulesDao.Value var3 : this.children) {
        if (var3.type.equals("pair")) {
          var1.put(var3.value("key"), var3.value("value"));
        }
      }

      return var1;
    }

    public boolean empty() {
      return this.text.isBlank() && this.children.isEmpty();
    }

    public long number(String var1, long var2) {
      String var4 = this.value(var1);
      return var4.isBlank() ? var2 : Long.parseLong(var4);
    }
  }
}
