/* 【模块职责】只收集自有关卡读取器使用的标签、类型、原值与直属孩子，不建立通用 DOM。
 * 【上下游】SAX 完整读取每份 XML 后交给关卡图；源文件的字节校验与编码在 StageXml 统一处理。
 * 【线程模型】每个加载工作线程独占一个读取器；同胞按原文顺序串接，完整解析后只读。
 * 【修改指南】保留源属性的空值语义、内建字符转义、层级、重复项和被拒收文档的边界。 */
package org.jfzr.world.stage;

import java.util.ArrayDeque;
import javax.xml.parsers.SAXParser;
import org.jfzr.util.SecureXml;
import org.xml.sax.Attributes;
import org.xml.sax.InputSource;
import org.xml.sax.SAXException;
import org.xml.sax.helpers.DefaultHandler;

final class StageNode {
  final String tag;
  final String type;
  final String value;
  StageNode first;
  StageNode next;

  private StageNode(String tag, Attributes fields) {
    this.tag = tag;
    String rawType = fields.getValue("type");
    String rawValue = fields.getValue("value");
    type = rawType == null ? "" : rawType;
    value = rawValue == null ? "" : rawValue;
  }

  static final class Reader {
    private final SAXParser parser;
    private final int maxElementDepth;

    Reader() throws Exception {
      this(SecureXml.DEFAULT_MAX_ELEMENT_DEPTH);
    }

    Reader(int maxElementDepth) throws Exception {
      this.maxElementDepth = maxElementDepth;
      parser = SecureXml.newSaxParser(maxElementDepth);
    }

    StageNode read(InputSource input) throws Exception {
      var tree = new Tree(maxElementDepth);
      parser.parse(input, tree);
      return tree.root;
    }
  }

  private static final class Tree extends DefaultHandler {
    private final ArrayDeque<StageNode> parents = new ArrayDeque<>();
    private final int maxElementDepth;
    private StageNode root;
    private StageNode lastClosed;

    private Tree(int maxElementDepth) {
      this.maxElementDepth = maxElementDepth;
    }

    @Override
    public void startElement(String uri, String localName, String name, Attributes attributes)
        throws SAXException {
      if (parents.size() >= maxElementDepth) {
        throw new SAXException("Stage XML element depth exceeds limit: " + maxElementDepth);
      }
      var node = new StageNode(name, attributes);
      var parent = parents.peek();
      if (parent == null) {
        root = node;
      } else if (parent.first == null) {
        parent.first = node;
      } else {
        // SAX closes the preceding sibling before opening the next one at this depth.
        lastClosed.next = node;
      }
      parents.push(node);
    }

    @Override
    public void endElement(String uri, String localName, String name) {
      lastClosed = parents.pop();
    }
  }
}
