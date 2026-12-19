// 【模块职责】按原配方和装备配置的元素边界读取 SDB XML。
// 【上游入口与下游输出】CraftingService 与 RepairAndOptionService 使用直接子元素和键值字段。
// 【线程模型与不变量】解析器每次构建；真实路径必须在 Database 根内，禁止外部文档。
// 【安全修改指南（供人类与轻量 AI 阅读）】不要扁平化重复 item；改后覆核非法重复字段和有效配方。

package org.jfzr.economy;

import java.nio.file.*;
import java.io.IOException;
import java.io.InputStream;
import java.util.*;
import java.util.regex.*;
import javax.xml.XMLConstants;
import javax.xml.parsers.*;
import org.w3c.dom.*;

/** Read only direct children: a flattened associative array loses recipe boundaries. */
final class SdbEconomyXml {
  private static final Pattern PAIR =
      Pattern.compile("\\(\\s*(-?[\\d.]+)\\s*,\\s*(-?[\\d.]+)\\s*\\)");

  static Element read(Path db, String file) throws Exception {
    Path root = db.toRealPath(), currentPath = root.resolve(file).normalize().toRealPath();
    if (!currentPath.startsWith(root)) {
      throw new IOException("SDB path escapes Database");
    }

    try (var in = Files.newInputStream(currentPath)) {
      return read(in);
    }
  }

  static Element read(InputStream in) throws Exception {
    var documentBuilderFactory = DocumentBuilderFactory.newInstance();
    documentBuilderFactory.setXIncludeAware(false);
    documentBuilderFactory.setExpandEntityReferences(false);
    documentBuilderFactory.setFeature("http://apache.org/xml/features/disallow-doctype-decl", true);
    documentBuilderFactory.setAttribute(XMLConstants.ACCESS_EXTERNAL_DTD, "");
    documentBuilderFactory.setAttribute(XMLConstants.ACCESS_EXTERNAL_SCHEMA, "");
    return documentBuilderFactory.newDocumentBuilder().parse(in).getDocumentElement();
  }

  static List<Element> kids(Element parent, String name) {
    var out = new ArrayList<Element>();
    if (parent == null) {
      return out;
    }

    for (Node node = parent.getFirstChild(); node != null; node = node.getNextSibling()) {
      if (node instanceof Element element && (name == null || element.getTagName().equals(name))) {
        out.add(element);
      }
    }

    return out;
  }

  static Element child(Element element, String childKey) {
    var nodes = kids(element, childKey);
    if (nodes.size() > 1) {
      throw new IllegalArgumentException("Repeated field " + childKey);
    }
    return nodes.isEmpty() ? null : nodes.get(0);
  }

  static Element only(Element root) {
    var elementList = kids(root, null);
    if (elementList.size() != 1) {
      throw new IllegalArgumentException("Invalid SDB root");
    }
    return elementList.get(0);
  }

  static String value(Element element, String name) {
    var currentElement = child(element, name);
    return currentElement == null ? "" : currentElement.getAttribute("value").trim();
  }

  static String file(Element element) {
    var attribute = element.getAttribute("value");
    if (!attribute.startsWith("/Database/")) {
      throw new IllegalArgumentException("Invalid resource reference");
    }
    return attribute.substring(10);
  }

  static double[] pair(String pairKey) {
    var matcher = PAIR.matcher(pairKey);
    if (!matcher.matches()) {
      throw new IllegalArgumentException("Invalid SDB range: " + pairKey);
    }
    double a = Double.parseDouble(matcher.group(1)), b = Double.parseDouble(matcher.group(2));
    if (a > b || !Double.isFinite(a) || !Double.isFinite(b)) {
      throw new IllegalArgumentException("Invalid range");
    }
    return new double[] {a, b};
  }

  record Range(int lo, int hi) {
    boolean has(double n) {
      return n >= lo && n <= hi;
    }
  }

  static Range ints(String intsKey) {
    var amounts = pair(intsKey);
    if (amounts[0] != (int) amounts[0] || amounts[1] != (int) amounts[1] || amounts[0] < 0) {
      throw new IllegalArgumentException("Invalid integer range");
    }
    return new Range((int) amounts[0], (int) amounts[1]);
  }

  static int positive(String positiveKey) {
    int x = Integer.parseInt(positiveKey);
    if (x <= 0) {
      throw new IllegalArgumentException("Expected positive SDB count");
    }
    return x;
  }

  private SdbEconomyXml() {}
}
