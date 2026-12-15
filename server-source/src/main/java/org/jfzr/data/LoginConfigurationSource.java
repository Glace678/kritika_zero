/*
 * 【模块职责】解析登录启动配置并统计 XML 属性修补。
 * 【上游入口与下游输出】LoginConfigurationMigration 按索引选 EventInfo 等，返回节点、原摘要和修补计数。
 * 【线程模型与不变量】解析器每次建立，禁止外部 DTD 和 Schema，不写源资源。
 * 【安全修改指南（供人类与轻量 AI 阅读）】验证未知索引和未闭合属性，不通过开放外部实体解决解析。
 */
package org.jfzr.data;

import java.io.StringReader;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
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

  public static LoginConfigurationSource.Source read(String readKey, int offset) throws Exception {
    String currentText = FILES.get(offset);
    if (currentText == null) {
      throw new IllegalArgumentException("Unknown login XML index");
    } else {
      Path path =
          Path.of(readKey)
              .resolve("Common/Database")
              .resolve(currentText)
              .toAbsolutePath()
              .normalize();
      byte[] allBytes = Files.readAllBytes(path);
      String localText;
      if (allBytes.length >= 2 && allBytes[0] == -1 && allBytes[1] == -2) {
        localText = new String(allBytes, 2, allBytes.length - 2, StandardCharsets.UTF_16LE);
      } else if (allBytes.length >= 2 && allBytes[0] == -2 && allBytes[1] == -1) {
        localText = new String(allBytes, 2, allBytes.length - 2, StandardCharsets.UTF_16BE);
      } else {
        localText = new String(allBytes, StandardCharsets.UTF_8).replaceFirst("^\\uFEFF", "");
      }

      LoginConfigurationSource.Repair repair = repairAttributes(localText);
      DocumentBuilderFactory documentBuilderFactory = DocumentBuilderFactory.newInstance();
      documentBuilderFactory.setFeature(
          "http://apache.org/xml/features/disallow-doctype-decl", true);
      documentBuilderFactory.setAttribute(
          "http://javax.xml.XMLConstants/property/accessExternalDTD", "");
      documentBuilderFactory.setAttribute(
          "http://javax.xml.XMLConstants/property/accessExternalSchema", "");
      Document document =
          documentBuilderFactory
              .newDocumentBuilder()
              .parse(new InputSource(new StringReader(repair.text())));
      ArrayList entries = new ArrayList();

      for (Element element : children(document.getDocumentElement())) {
        for (Element currentElement : children(element)) {
          if (currentElement.getTagName().equals("item")) {
            entries.add(currentElement);
          }
        }
      }

      if (entries.isEmpty()) {
        throw new IllegalStateException(
            "Resource contains no login configuration records: " + path);
      } else {
        return new LoginConfigurationSource.Source(
            offset,
            path.toString(),
            HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(allBytes)),
            repair.attributes(),
            List.copyOf(entries));
      }
    }
  }

  private static LoginConfigurationSource.Repair repairAttributes(String repairAttributesKey) {
    StringBuilder textBuilder = new StringBuilder(repairAttributesKey.length());
    boolean enabled = false;
    char character = 0;
    int number = 0;
    boolean currentEnabled = false;

    for (int currentIndex = 0; currentIndex < repairAttributesKey.length(); currentIndex++) {
      if (character == 0 && repairAttributesKey.startsWith("<!--", currentIndex)) {
        int indexOf = repairAttributesKey.indexOf("-->", currentIndex + 4);
        if (indexOf < 0) {
          throw new IllegalArgumentException("Unclosed resource comment");
        }

        textBuilder.append(repairAttributesKey, currentIndex, indexOf + 3);
        currentIndex = indexOf + 2;

        continue;
      }
      char currentCharacter = repairAttributesKey.charAt(currentIndex);
      if (character == 0) {
        if (currentCharacter == '<') {
          enabled = true;
        } else if (currentCharacter == '>') {
          enabled = false;
        } else if (enabled && (currentCharacter == '"' || currentCharacter == '\'')) {
          character = currentCharacter;
        }

        textBuilder.append(currentCharacter);
        continue;
      }
      if (currentCharacter == character) {
        character = 0;
        if (currentEnabled) {
          number++;
        }

        currentEnabled = false;
        textBuilder.append(currentCharacter);
      } else if (currentCharacter == '<') {
        textBuilder.append("&lt;");
        currentEnabled = true;
      } else if (currentCharacter == '&') {
        int currentIndexOf = repairAttributesKey.indexOf(59, currentIndex + 1);
        String currentText =
            currentIndexOf > currentIndex && currentIndexOf - currentIndex <= 12
                ? repairAttributesKey.substring(currentIndex, currentIndexOf + 1)
                : "";
        if (currentText.matches("&(?:amp|lt|gt|quot|apos|#[0-9]+|#x[0-9a-fA-F]+);")) {
          textBuilder.append(currentCharacter);
        } else {
          textBuilder.append("&amp;");
          currentEnabled = true;
        }
      } else {
        textBuilder.append(currentCharacter);
      }
    }

    if (character != 0) {
      throw new IllegalArgumentException("Unclosed resource attribute");
    } else {
      return new LoginConfigurationSource.Repair(textBuilder.toString(), number);
    }
  }

  private static List<Element> children(Element element) {
    ArrayList entries = new ArrayList();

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

  private static record Repair(String text, int attributes) {}

  public static record Source(
      int index, String file, String sha256, int repairedAttributes, List<Element> records) {}
}
