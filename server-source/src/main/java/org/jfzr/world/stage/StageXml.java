/* 【模块职责】按物理 BOM 和 XML 直属父子关系读取关卡；不靠文件名猜测 ID，不把嵌套节点误认作同级标量。
 * 【上游入口与下游输出】UniversalStageCatalog 读取 Resource/Common/Database；产出单文件 DOM、源哈希及有限标量。
 * 【线程模型与不变量】仅在加载线程使用；禁用外部实体、DTD 和网络；逐文件释放 DOM，保留精确的纳秒表示。
 * 【安全修改指南（供人类与轻量 AI 阅读）】改变编码或数值范围时同步覆盖 BOM、损坏文件和重复变换字段回归。
 */

package org.jfzr.world.stage;

import java.io.ByteArrayInputStream;
import java.io.InputStreamReader;
import java.math.BigDecimal;
import java.nio.charset.Charset;
import java.nio.charset.CodingErrorAction;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;
import javax.xml.XMLConstants;
import javax.xml.parsers.DocumentBuilder;
import javax.xml.parsers.DocumentBuilderFactory;
import org.w3c.dom.Element;
import org.w3c.dom.Node;
import org.xml.sax.InputSource;

final class StageXml {
  private final DocumentBuilder builder;

  StageXml() throws Exception {
    var factory = DocumentBuilderFactory.newInstance();
    factory.setFeature(XMLConstants.FEATURE_SECURE_PROCESSING, true);
    factory.setFeature("http://apache.org/xml/features/disallow-doctype-decl", true);
    factory.setAttribute(XMLConstants.ACCESS_EXTERNAL_DTD, "");
    factory.setAttribute(XMLConstants.ACCESS_EXTERNAL_SCHEMA, "");
    factory.setXIncludeAware(false);
    factory.setExpandEntityReferences(false);
    builder = factory.newDocumentBuilder();
  }

  static StageXml newReader() {
    try {
      return new StageXml();
    } catch (Exception unavailable) {
      throw new IllegalStateException("Cannot initialize the stage XML parser", unavailable);
    }
  }

  record Parsed(Element root, String codec, String digest) {}

  Parsed parse(Path file) throws Exception {
    byte[] data = Files.readAllBytes(file);
    Charset encoding = StandardCharsets.UTF_8;
    int prefix = 0;
    if (data.length >= 2 && data[0] == (byte) 0xff && data[1] == (byte) 0xfe) {
      encoding = StandardCharsets.UTF_16LE;
      prefix = 2;
    } else if (data.length >= 2 && data[0] == (byte) 0xfe && data[1] == (byte) 0xff) {
      encoding = StandardCharsets.UTF_16BE;
      prefix = 2;
    } else if (data.length >= 3 && data[0] == (byte) 0xef
        && data[1] == (byte) 0xbb && data[2] == (byte) 0xbf) {
      prefix = 3;
    }
    var decoder = encoding.newDecoder().onMalformedInput(CodingErrorAction.REPORT);
    try (var bytes = new ByteArrayInputStream(data, prefix, data.length - prefix);
        var input = new InputStreamReader(bytes, decoder)) {
      var root = builder.parse(new InputSource(input)).getDocumentElement();
      if (!"allm".equals(root.getTagName())) {
        throw new IllegalArgumentException("Not an AllM document: " + file);
      }
      var containers = children(root, null);
      if (containers.size() != 1) {
        throw new IllegalArgumentException("Expected exactly one top-level definition: " + file);
      }
      var digest = HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(data));
      return new Parsed(containers.getFirst(), encoding.name(), digest);
    }
  }

  static List<Element> children(Element parent, String tag) {
    var items = new ArrayList<Element>();
    if (parent != null) {
      for (Node node = parent.getFirstChild(); node != null; node = node.getNextSibling()) {
        if (node instanceof Element child && (tag == null || tag.equals(child.getTagName()))) {
          items.add(child);
        }
      }
    }
    return items;
  }

  static Element child(Element parent, String tag) {
    if (parent != null) {
      for (Node node = parent.getFirstChild(); node != null; node = node.getNextSibling()) {
        if (node instanceof Element child && tag.equals(child.getTagName())) {
          return child;
        }
      }
    }
    return null;
  }

  static List<Element> rows(Element parent, String tag) {
    return children(child(parent, tag), "item");
  }

  static String field(Element parent, String tag) {
    Element item = child(parent, tag);
    return item == null ? "" : item.getAttribute("value").strip();
  }

  static String required(Element parent, String tag) {
    String value = field(parent, tag);
    if (value.isEmpty()) {
      throw new IllegalArgumentException("Missing or blank " + tag);
    }
    return value;
  }

  static Set<String> strings(Element parent, String tag) {
    Set<String> result = new LinkedHashSet<>();
    for (var entry : rows(parent, tag)) {
      var value = entry.getAttribute("value").strip();
      if (!value.isEmpty()) {
        result.add(value);
      }
    }
    return result;
  }

  static boolean flag(Element parent, String tag) {
    return switch (field(parent, tag).toLowerCase(java.util.Locale.ROOT)) {
      case "true", "1" -> true;
      case "", "false", "0" -> false;
      default -> throw new IllegalArgumentException("Not a boolean: " + tag);
    };
  }

  static int number(Element parent, String tag, int absent) {
    String raw = field(parent, tag);
    return raw.isEmpty() ? absent : Integer.parseInt(raw);
  }

  static double decimal(String text) {
    double value = Double.parseDouble(text);
    if (!Double.isFinite(value) || !Float.isFinite((float) value)) {
      throw new IllegalArgumentException("Non-finite stage scalar");
    }
    return value;
  }

  static long nanos(Element parent, String tag, boolean disabledAllowed) {
    String value = field(parent, tag);
    if (value.isEmpty()) {
      return 0;
    }
    BigDecimal seconds = new BigDecimal(value);
    if (disabledAllowed && seconds.compareTo(BigDecimal.ONE.negate()) == 0) {
      return 0;
    }
    if (seconds.signum() < 0) {
      throw new IllegalArgumentException("Negative duration: " + tag);
    }
    return seconds.movePointRight(9).longValueExact();
  }

  static double[] components(String text) {
    if (!text.startsWith("(") || !text.endsWith(")")) {
      throw new IllegalArgumentException("Malformed stage vector: " + text);
    }
    String[] parts = text.substring(1, text.length() - 1).split(",", -1);
    double[] values = new double[parts.length];
    for (int index = 0; index < parts.length; index++) {
      values[index] = decimal(parts[index].strip());
    }
    return values;
  }

  static StageGraph.Point point(String text) {
    var values = components(text);
    if (values.length != 2) {
      throw new IllegalArgumentException("Not a float2: " + text);
    }
    return new StageGraph.Point(values[0], values[1]);
  }

  static StageGraph.Vector vector(String text) {
    var values = components(text);
    if (values.length != 3) {
      throw new IllegalArgumentException("Not a float3: " + text);
    }
    return new StageGraph.Vector(values[0], values[1], values[2]);
  }
}
