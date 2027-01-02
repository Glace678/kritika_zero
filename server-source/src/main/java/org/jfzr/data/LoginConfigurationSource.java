/* 【模块职责】解析登录启动配置并统计 XML 属性修补。
 * 【上游入口与下游输出】LoginConfigurationMigration 按索引选 EventInfo 等，返回节点、原摘要和修补计数。
 * 【线程模型与不变量】解析器每次建立，禁止外部 DTD 和 Schema，不写源资源。
 * 【安全修改指南（供人类与轻量 AI 阅读）】验证未知索引和未闭合属性，不通过开放外部实体解决解析。
 */

package org.jfzr.data;

import java.io.StringReader;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.regex.Pattern;
import javax.xml.parsers.DocumentBuilderFactory;
import org.jfzr.protocol.EventConfigurationCodec;
import org.w3c.dom.Document;
import org.w3c.dom.Element;
import org.w3c.dom.Node;
import org.xml.sax.InputSource;

public final class LoginConfigurationSource {
  public static final Map<Integer, String> FILES =
      Map.of(
          4,
          "EventInfo.xml",
          6,
          "PeriodEventInfo.xml",
          8,
          "EventNoticeInfo.xml",
          10,
          "PopStageInfo.xml",
          11,
          "NpcRenderInfo.xml");

  private LoginConfigurationSource() {}

  public static Source read(String root, int index) throws Exception {
    String name = FILES.get(index);
    if (name == null) {
      throw new IllegalArgumentException("Unknown login XML index");
    }
    Path path = Path.of(root).resolve("Common/Database").resolve(name).toAbsolutePath().normalize();
    byte[] original = Files.readAllBytes(path);
    Repair repair = repairAttributes(ResourceXmlText.decodeText(original));
    DocumentBuilderFactory factory = DocumentBuilderFactory.newInstance();
    factory.setFeature("http://apache.org/xml/features/disallow-doctype-decl", true);
    factory.setAttribute("http://javax.xml.XMLConstants/property/accessExternalDTD", "");
    factory.setAttribute("http://javax.xml.XMLConstants/property/accessExternalSchema", "");
    Document document = factory.newDocumentBuilder().parse(new InputSource(new StringReader(repair.text())));
    var records = new ArrayList<Element>();
    for (Element group : children(document.getDocumentElement())) {
      for (Element row : children(group)) {
        if (row.getTagName().equals("item")) {
          records.add(row);
        }
      }
    }
    if (records.isEmpty()) {
      throw new IllegalStateException("Resource contains no login configuration records: " + path);
    }
    String digest = HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(original));
    return new Source(index, path.toString(), digest, repair.attributes(), List.copyOf(records));
  }

  private static final Pattern ENTITY = Pattern.compile("&(?:amp|lt|gt|quot|apos|#[0-9]+|#x[0-9a-fA-F]+);");

  private static Repair repairAttributes(String xml) {
    var entity = ENTITY.matcher(xml);
    StringBuilder repaired = null;
    char quote = 0;
    boolean inTag = false, changedAttribute = false;
    int copied = 0, count = 0;
    for (int i = 0; i < xml.length(); i++) {
      char letter = xml.charAt(i);
      if (quote == 0) {
        if (letter == '<') {
          int next = endOfNonTag(xml, i);
          if (next != i) {
            i = next - 1;
            continue;
          }
          inTag = true;
        } else if (letter == '>') {
          inTag = false;
        } else if (inTag && (letter == '"' || letter == '\'')) {
          quote = letter;
        }
        continue;
      }
      if (letter == quote) {
        quote = 0;
        if (changedAttribute) {
          count++;
          changedAttribute = false;
        }
        continue;
      }
      if (letter != '<' && (letter != '&' || entity.region(i, Math.min(xml.length(), i + 13)).lookingAt())) {
        continue;
      }
      if (repaired == null) {
        repaired = new StringBuilder(xml.length());
      }
      repaired.append(xml, copied, i).append(letter == '<' ? "&lt;" : "&amp;");
      copied = i + 1;
      changedAttribute = true;
    }
    if (quote != 0) {
      throw new IllegalArgumentException("Unclosed resource attribute");
    }
    String text = repaired == null ? xml : repaired.append(xml, copied, xml.length()).toString();
    return new Repair(text, count);
  }

  // Comments, CDATA and processing instructions may contain ordinary unmatched quotes.
  private static int endOfNonTag(String xml, int start) {
    if (xml.startsWith("<!--", start)) {
      return afterMarker(xml, start + 4, "-->", "comment");
    }
    if (xml.startsWith("<![CDATA[", start)) {
      return afterMarker(xml, start + 9, "]]>", "CDATA");
    }
    if (xml.startsWith("<?", start)) {
      return afterMarker(xml, start + 2, "?>", "processing instruction");
    }
    return start;
  }

  private static int afterMarker(String xml, int content, String marker, String kind) {
    int end = xml.indexOf(marker, content);
    if (end < 0) {
      throw new IllegalArgumentException("Unclosed resource " + kind);
    }
    return end + marker.length();
  }

  private static List<Element> children(Element element) {
    var entries = new ArrayList<Element>();

    for (Node node = element.getFirstChild(); node != null; node = node.getNextSibling()) {
      if (node instanceof Element currentElement) {
        entries.add(currentElement);
      }
    }

    return entries;
  }

  public static void main(String[] arguments) throws Exception {
    String currentText = arguments.length == 0 ? "../Resource" : arguments[0];

    for (int number : List.of(4, 6, 8, 10, 11)) {
      LoginConfigurationSource.Source source = read(currentText, number);
      TreeMap sortedLookup = new TreeMap();

      for (Element element : source.records()) {
        EventConfigurationCodec.configurationFromXml(
            number,
            element,
            (mainKey, inputMainKey) -> {
              sortedLookup.put(mainKey, inputMainKey);
              return switch (inputMainKey) {
                case "string" -> "";
                case "bool" -> false;
                case "int2" -> List.of(0L, 0L);
                case "float", "double" -> 0.0;
                default -> 0L;
              };
            });
      }

      System.out.println(
          "INDEX="
              + number
              + " records="
              + source.records().size()
              + " repaired="
              + source.repairedAttributes());
      sortedLookup.forEach((value, inputValue) -> System.out.println(value + "\t" + inputValue));
    }
  }

  private record Repair(String text, int attributes) {}

  public record Source(
      int index, String file, String sha256, int repairedAttributes, List<Element> records) {}
}
