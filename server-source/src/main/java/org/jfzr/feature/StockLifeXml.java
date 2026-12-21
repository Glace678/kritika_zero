// 【模块职责】从机主给定的小型明文原表核实登记、原字节和直接子项。
// 【上下游】真正的 Resource 根、表和 DBList 的独立摘要；输出只读 DOM，不解析外部文件。
// 【不变量】只读在用的三个固定名字，根内普通文件，无大小写修补、无原版资源包展开。
// 【修改指南】不得凭旧服务的估值猜单位，须保存已核实的原表注释或明确格式。
package org.jfzr.feature;

import java.io.ByteArrayInputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.List;
import javax.xml.XMLConstants;
import javax.xml.parsers.DocumentBuilderFactory;
import org.w3c.dom.Element;
import org.w3c.dom.Node;

final class StockLifeXml {
  static final String REG = "DBList.xml";
  static final String PET = "PetExplorationInfo.xml";

  static final String PLANT = "PlantInfo_CN.xml";

  private StockLifeXml() {}

  static Element read(Path database, String filename, String expected) throws Exception {
    if (!java.util.Set.of(REG, PET, PLANT).contains(filename)) {
      throw new IllegalArgumentException("only named original life tables");
    }
    Path file = database.resolve(filename);
    if (Files.isSymbolicLink(file) || !Files.isRegularFile(file) || Files.size(file) > 512_000) {
      throw new IllegalArgumentException("expected small authorized life/DBList source");
    }
    byte[] raw = Files.readAllBytes(file);
    if (!HexFormat.of()
        .formatHex(MessageDigest.getInstance("SHA-256").digest(raw))
        .equals(expected)) {
      throw new IllegalArgumentException("original source digest differs: " + filename);
    }
    var factory = DocumentBuilderFactory.newInstance();
    factory.setFeature("http://apache.org/xml/features/disallow-doctype-decl", true);
    factory.setAttribute(XMLConstants.ACCESS_EXTERNAL_DTD, "");
    factory.setAttribute(XMLConstants.ACCESS_EXTERNAL_SCHEMA, "");
    return factory.newDocumentBuilder().parse(new ByteArrayInputStream(raw)).getDocumentElement();
  }

  static List<Element> children(Element parent, String tag) {
    List<Element> result = new ArrayList<>();
    for (Node n = parent.getFirstChild(); n != null; n = n.getNextSibling()) {
      if (n instanceof Element e && tag.equals(e.getTagName())) {
        result.add(e);
      }
    }
    return result;
  }

  static Element child(Element parent, String tag) {
    List<Element> values = children(parent, tag);
    if (values.size() != 1) {
      throw new IllegalArgumentException("expected exactly one " + tag);
    }
    return values.getFirst();
  }

  static String field(Element parent, String tag) {
    String value = child(parent, tag).getAttribute("value");
    if (value.isEmpty()) {
      throw new IllegalArgumentException("empty " + tag);
    }
    return value;
  }

  static boolean minuteUnit(Element duration) {
    for (Node n = duration.getNextSibling(); n != null; n = n.getNextSibling()) {
      if (n.getNodeType() == Node.ELEMENT_NODE) {
        return false;
      }
      if (n.getNodeType() == Node.COMMENT_NODE && "분".equals(n.getNodeValue().strip())) {
        return true;
      }
    }
    return false;
  }
}
