// 【职责】单次顺序解析任务明文，直接构建原有不可变 Value 树，避免先生成一整份 DOM。
// 【上下游】QuestRulesDao.parse 按线程复用本地读取器；资格、奖励和完整原规则都在返回之前读完。
// 【不变量】节点名、属性和子节点原序同 DOM；不读外部文件、不保留半个任务或前次异常的节点。
// 【验证】用原任务库整树比对，并覆盖空字段、转义文本、重名元素及失败后的下一次正常读取。
package org.jfzr.data.dao;

import java.io.StringReader;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import javax.xml.XMLConstants;
import javax.xml.parsers.SAXParser;
import javax.xml.parsers.SAXParserFactory;
import org.xml.sax.Attributes;
import org.xml.sax.InputSource;
import org.xml.sax.SAXParseException;
import org.xml.sax.helpers.DefaultHandler;

final class QuestValueReader extends DefaultHandler {
  private final SAXParser parser;
  private final ArrayDeque<Branch> parents = new ArrayDeque<>();
  // Most rules repeat a small vocabulary of immutable, short, childless fields.
  private final QuestRulesDao.Value[] leaves = new QuestRulesDao.Value[1024];
  private QuestRulesDao.Value root;
  private String selectedChild;
  private int depth;
  // Consecutive siblings can reuse the just-closed frame; published Values stay immutable.
  private Branch closedFrame;

  QuestValueReader() {
    try {
      var factory = SAXParserFactory.newDefaultInstance();
      factory.setNamespaceAware(false);
      factory.setXIncludeAware(false);
      factory.setFeature(XMLConstants.FEATURE_SECURE_PROCESSING, true);
      factory.setFeature("http://apache.org/xml/features/disallow-doctype-decl", true);
      parser = factory.newSAXParser();
      parser.setProperty(XMLConstants.ACCESS_EXTERNAL_DTD, "");
      parser.setProperty(XMLConstants.ACCESS_EXTERNAL_SCHEMA, "");
    } catch (Exception failure) {
      throw new IllegalStateException("Cannot initialize the quest value reader", failure);
    }
  }

  QuestRulesDao.Value parse(String xml) throws Exception {
    return parse(xml, null);
  }

  QuestRulesDao.Value parse(String xml, String child) throws Exception {
    selectedChild = child;
    root = child == null ? null : QuestRulesDao.EMPTY;
    try {
      parser.parse(new InputSource(new StringReader(xml)), this);
      return root;
    } catch (Exception failure) {
      Arrays.fill(leaves, null);
      throw failure;
    } finally {
      parents.clear();
      root = null;
      closedFrame = null;
      selectedChild = null;
      depth = 0;
    }
  }

  @Override
  public void startElement(String uri, String local, String name, Attributes attributes) {
    depth++;
    // The parser still visits and validates every element. Only the requested first direct subtree
    // is retained when building the startup eligibility projection.
    if (selectedChild != null && parents.isEmpty()
        && (depth != 2 || root != QuestRulesDao.EMPTY || !selectedChild.equals(name))) {
      return;
    }
    var frame = closedFrame == null ? new Branch() : closedFrame;
    closedFrame = null;
    frame.open(name, attributes);
    parents.push(frame);
  }

  @Override
  public void endElement(String uri, String local, String name) {
    depth--;
    if (selectedChild != null && parents.isEmpty()) {
      return;
    }
    var branch = parents.pop();
    var node = completed(branch);
    closedFrame = branch;
    if (parents.isEmpty()) {
      root = node;
    } else {
      parents.peek().add(node);
    }
  }

  private QuestRulesDao.Value completed(Branch branch) {
    if (branch.children != null || branch.name.length() + branch.type.length() + branch.value.length() > 160) {
      return branch.freeze();
    }
    int hash = (31 * branch.name.hashCode() + branch.type.hashCode()) * 31 + branch.value.hashCode();
    int slot = (hash ^ (hash >>> 16)) & (leaves.length - 1);
    var earlier = leaves[slot];
    if (earlier != null && earlier.name().equals(branch.name)
        && earlier.type().equals(branch.type) && earlier.text().equals(branch.value)) {
      return earlier;
    }
    var node = branch.freeze();
    leaves[slot] = node;
    return node;
  }

  @Override
  public void error(SAXParseException failure) throws SAXParseException {
    throw failure;
  }

  @Override
  public void fatalError(SAXParseException failure) throws SAXParseException {
    throw failure;
  }

  private static final class Branch {
    String name;
    String type;
    String value;
    List<QuestRulesDao.Value> children;

    void open(String name, Attributes attributes) {
      children = null;
      this.name = name;
      this.type = present(attributes, "type");
      this.value = present(attributes, "value");
    }

    private static String present(Attributes attributes, String key) {
      String text = attributes.getValue(key);
      return text == null ? "" : text;
    }

    void add(QuestRulesDao.Value child) {
      if (children == null) {
        children = new ArrayList<>();
      }
      children.add(child);
    }

    QuestRulesDao.Value freeze() {
      return new QuestRulesDao.Value(name, type, value, children == null ? List.of() : List.copyOf(children));
    }
  }
}
