/*
 * 【模块职责】为结算与怪物掉落逐条读取 ItemDropRule 子树。
 * 【上游入口与下游输出】依据现有清单读本地 XML，按原文顺序交给批量写入者。
 * 【线程模型与不变量】一次只持一棵规则子树，遇到无效 XML 时由外层事务回滚。
 * 【安全修改指南（供人类与轻量 AI 阅读）】保留所有用于 DOM 序列化的节点和禁 DTD 约束。
 */
package org.jfzr.data;

import java.nio.file.Files;
import java.nio.file.Path;
import javax.xml.XMLConstants;
import javax.xml.parsers.DocumentBuilderFactory;
import javax.xml.stream.XMLInputFactory;
import javax.xml.stream.XMLStreamConstants;
import javax.xml.stream.XMLStreamReader;
import org.w3c.dom.Document;
import org.w3c.dom.Element;
import org.w3c.dom.Node;

final class RuleSubtrees {
  private static final String TYPE = "Apple::Sdb::ItemDropRule";

  private RuleSubtrees() {}

  interface Consumer {
    void accept(Element rule) throws Exception;
  }

  static void read(Path path, Consumer consumer) throws Exception {
    XMLInputFactory factory = XMLInputFactory.newDefaultFactory();
    factory.setProperty(XMLInputFactory.IS_NAMESPACE_AWARE, false);
    factory.setProperty(XMLInputFactory.SUPPORT_DTD, false);
    factory.setProperty(XMLInputFactory.IS_SUPPORTING_EXTERNAL_ENTITIES, false);
    factory.setProperty(XMLConstants.ACCESS_EXTERNAL_DTD, "");
    factory.setProperty("http://java.sun.com/xml/stream/properties/report-cdata-event", true);
    try (var input = Files.newInputStream(path)) {
      XMLStreamReader reader = factory.createXMLStreamReader(input);
      try {
        scan(reader, consumer);
      } finally {
        reader.close();
      }
    }
  }

  private static void scan(XMLStreamReader reader, Consumer consumer) throws Exception {
    var builder = DocumentBuilderFactory.newDefaultInstance().newDocumentBuilder();
    while (reader.hasNext()) {
      int event = next(reader);
      if (event == XMLStreamConstants.START_ELEMENT && matches(reader)) {
        Document document = builder.newDocument();
        Element root = copy(reader, document);
        consumer.accept(root);
        var nested = root.getElementsByTagName("item");
        for (int index = 0; index < nested.getLength(); index++) {
          Element child = (Element) nested.item(index);
          if (TYPE.equals(child.getAttribute("type"))) {
            consumer.accept(child);
          }
        }
      }
    }
  }

  private static int next(XMLStreamReader reader) throws Exception {
    int event = reader.next();
    if (event == XMLStreamConstants.DTD || event == XMLStreamConstants.ENTITY_REFERENCE) {
      throw new IllegalArgumentException("Unexpected DTD or entity in loot rules");
    }
    return event;
  }

  private static boolean matches(XMLStreamReader reader) {
    return reader.getLocalName().equals("item") && TYPE.equals(reader.getAttributeValue(null, "type"));
  }

  private static Element copy(XMLStreamReader reader, Document document) throws Exception {
    Element root = element(reader, document);
    document.appendChild(root);
    Node current = root;
    while (current != document && reader.hasNext()) {
      int event = next(reader);
      if (event == XMLStreamConstants.START_ELEMENT) {
        Element child = element(reader, document);
        current.appendChild(child);
        current = child;
      } else if (event == XMLStreamConstants.END_ELEMENT) {
        current = current.getParentNode();
      } else {
        append(event, current, document, reader);
      }
    }
    return root;
  }

  private static Element element(XMLStreamReader reader, Document document) {
    Element result = document.createElement(name(reader.getPrefix(), reader.getLocalName()));
    for (int i = 0; i < reader.getAttributeCount(); i++) {
      String name = name(reader.getAttributePrefix(i), reader.getAttributeLocalName(i));
      result.setAttribute(name, reader.getAttributeValue(i));
    }
    return result;
  }

  private static String name(String prefix, String local) {
    if (prefix == null || prefix.isEmpty() || local.indexOf(':') >= 0) {
      return local;
    }
    return prefix + ":" + local;
  }

  private static void append(int event, Node node, Document document, XMLStreamReader reader) {
    switch (event) {
      case XMLStreamConstants.CHARACTERS, XMLStreamConstants.SPACE ->
          node.appendChild(document.createTextNode(reader.getText()));
      case XMLStreamConstants.CDATA -> node.appendChild(document.createCDATASection(reader.getText()));
      case XMLStreamConstants.COMMENT -> node.appendChild(document.createComment(reader.getText()));
      case XMLStreamConstants.PROCESSING_INSTRUCTION ->
          node.appendChild(document.createProcessingInstruction(reader.getPITarget(), reader.getPIData()));
      default -> { }
    }
  }
}
