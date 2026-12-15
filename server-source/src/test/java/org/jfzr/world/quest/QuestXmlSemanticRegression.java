/*
 * 【模块职责】只在内存中复核异常 XML 的编码和标记，逐条统计元素、行、属性和注释，保留独立尾段。
 * 【上游入口与下游输出】zenith_quest_xml_compat.py 对照原件词法记录；此处用 JDK StAX 输出规范化事件摘要。
 * 【线程模型与不变量】单线程只读，不回写 XML、不入库；根外条目不与根内或其他版本合并。
 * 【安全修改指南（供人类与轻量 AI 阅读）】扩充兼容视图时先验证损坏位置，保留独立词法及重复、缺行、属性变更反证。
 */
package org.jfzr.world.quest;

import java.io.StringReader;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.util.HashSet;
import java.util.HexFormat;
import java.util.Set;
import java.util.TreeMap;
import javax.xml.stream.XMLInputFactory;
import javax.xml.stream.XMLStreamConstants;
import javax.xml.stream.XMLStreamReader;

public final class QuestXmlSemanticRegression {
  private static final Set<String> CASES = Set.of(
      "EmeGeneralInfo.xml", "GuidePopupInfo.xml", "ItemCollectionInfo_CN.xml", "ParallelMazeInfo.xml",
      "PartyMiniGameInfo.xml", "Title/TitleInfo_CN.xml", "TransformCollectionInfo.xml", "Item/EnchantInfo.xml",
      "ItemDisassemblyInfo_CN.xml", "EventInfo.xml", "PeriodEventInfo.xml", "ReturneeInfo.xml");
  private final MessageDigest digest;
  private int depth;
  private int elements;
  private int attributes;
  private int comments;
  private int items;
  private int typed;
  private int roots;

  private QuestXmlSemanticRegression() throws Exception {
    digest = MessageDigest.getInstance("SHA-256");
  }

  public static void main(String[] args) throws Exception {
    check(args.length == CASES.size() + 1, "Expected twelve XML cases");
    var visited = new HashSet<String>();
    Path root = Path.of(args[0]).toRealPath();
    for (int index = 1; index < args.length; index++) {
      String[] pair = args[index].split("=", -1);
      check(pair.length == 2 && CASES.contains(pair[0]) && visited.add(pair[0]), "Unexpected source");
      Path path = root.resolve(pair[0]);
      check(path.toRealPath().equals(path) && !Files.isWritable(path), "Not a direct read-only file");
      byte[] input = Files.readAllBytes(path);
      byte[] hash = MessageDigest.getInstance("SHA-256").digest(input);
      check(pair[1].equals(HexFormat.of().formatHex(hash)), "Changed source");
      inspect(pair[0], decode(input));
    }
    check(visited.equals(CASES), "Incomplete candidate set");
  }

  private static String decode(byte[] input) throws Exception {
    var data = ByteBuffer.wrap(input);
    if (input.length >= 2 && data.getShort(0) == (short) 0xfffe) {
      return StandardCharsets.UTF_16.newDecoder().decode(data).toString();
    }
    check(input.length >= 3 && data.getShort(0) == (short) 0xefbb && data.get(2) == (byte) 0xbf,
        "Expected BOM");
    data.position(3);
    return StandardCharsets.UTF_8.newDecoder().decode(data).toString();
  }

  private static void inspect(String name, String input) throws Exception {
    if (name.equals("Item/EnchantInfo.xml")) {
      int close = input.indexOf("</allm>");
      check(close > 0 && close == input.lastIndexOf("</allm>"), "Unexpected root boundary");
      int split = close + "</allm>".length();
      run(name + "#closedRoot", input.substring(0, split), false);
      String trailing = "<isolatedFragment>" + input.substring(split) + "</isolatedFragment>";
      run(name + "#outsideRoot", trailing, true);
      return;
    }
    String output = switch (name) {
      case "EventInfo.xml" -> input.replace("<br />", "&lt;br />");
      case "PeriodEventInfo.xml" -> input.replace("<br>", "&lt;br>");
      case "ReturneeInfo.xml" -> input.replace("<<!--", "<!--");
      case "ItemDisassemblyInfo_CN.xml" -> moveHeader(input);
      default -> input;
    };
    check(lines(input) == lines(output), "Unexpected line loss");
    run(name, output, false);
  }

  private static long lines(String text) {
    return text.chars().filter(ch -> ch == '\n').count();
  }

  private static String moveHeader(String text) {
    int offset = text.indexOf("<?xml");
    int end = text.indexOf("?>", offset);
    check(offset > 0 && end > offset && offset == text.lastIndexOf("<?xml"), "Bad declaration");
    String prefix = text.substring(0, offset);
    check(prefix.replaceAll("(?s)<!--.*?-->", "").isBlank(), "Non-comment text before declaration");
    return text.substring(offset, end + 2) + prefix + text.substring(end + 2);
  }

  private static void run(String label, String view, boolean fragment) throws Exception {
    XMLInputFactory factory = XMLInputFactory.newInstance();
    factory.setProperty(XMLInputFactory.IS_COALESCING, Boolean.TRUE);
    factory.setProperty(XMLInputFactory.SUPPORT_DTD, Boolean.FALSE);
    factory.setProperty(XMLInputFactory.IS_SUPPORTING_EXTERNAL_ENTITIES, Boolean.FALSE);
    XMLStreamReader reader = factory.createXMLStreamReader(new StringReader(view));
    var record = new QuestXmlSemanticRegression();
    try {
      while (reader.hasNext()) {
        record.visit(reader.next(), reader, fragment);
      }
    } finally {
      reader.close();
    }
    check(record.depth == 0 && record.roots > 0, "Incomplete stream");
    System.out.printf("semantic=%s roots=%d elements=%d attributes=%d comments=%d items=%d typed=%d sha256=%s%n",
        label, record.roots, record.elements, record.attributes, record.comments, record.items,
        record.typed, HexFormat.of().formatHex(record.digest.digest()));
  }

  private void visit(int event, XMLStreamReader reader, boolean fragment) {
    switch (event) {
      case XMLStreamConstants.START_ELEMENT -> {
        depth++;
        if (fragment && depth == 1) {
          check(reader.getLocalName().equals("isolatedFragment"), "Unexpected wrapper");
        } else {
          if (depth == (fragment ? 2 : 1)) {
            roots++;
          }
          start(reader);
        }
      }
      case XMLStreamConstants.END_ELEMENT -> {
        if (!fragment || depth > 1) {
          emit("end", reader.getLocalName());
        }
        depth--;
      }
      case XMLStreamConstants.COMMENT -> {
        comments++;
        emit("comment", reader.getText());
      }
      case XMLStreamConstants.CHARACTERS, XMLStreamConstants.SPACE ->
          check(reader.getText().isBlank(), "Unexpected free text");
      case XMLStreamConstants.END_DOCUMENT -> check(depth == 0, "Unclosed element");
      default -> throw new IllegalArgumentException("Unsupported event " + event);
    }
  }

  private void start(XMLStreamReader reader) {
    String name = reader.getLocalName();
    check(reader.getNamespaceCount() == 0 && reader.getPrefix().isEmpty(), "Unexpected namespace");
    emit("start", name);
    elements++;
    attributes += reader.getAttributeCount();
    var fields = new TreeMap<String, String>();
    for (int i = 0; i < reader.getAttributeCount(); i++) {
      String key = reader.getAttributeLocalName(i);
      check(fields.put(key, reader.getAttributeValue(i)) == null, "Repeated key");
    }
    for (var field : fields.entrySet()) {
      emit("attr", field.getKey(), field.getValue());
    }
    if (name.equals("item")) {
      items++;
      if (fields.getOrDefault("type", "").contains("::")) {
        typed++;
      }
    }
  }

  private void emit(String... tokens) {
    for (String token : tokens) {
      byte[] bytes = token.getBytes(StandardCharsets.UTF_8);
      digest.update(ByteBuffer.allocate(4).putInt(bytes.length).array());
      digest.update(bytes);
    }
  }

  private static void check(boolean condition, String message) {
    if (!condition) {
      throw new AssertionError(message);
    }
  }
}
