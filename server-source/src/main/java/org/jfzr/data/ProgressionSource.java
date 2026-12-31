// 【模块职责】从原经验曲线与通用设置读取明确的普通等级字段。
// 【上游入口与下游输出】ProgressionMigration 传入原XML路径，返回有序经验值和原等级上限。
// 【线程模型与不变量】单次导入独立解析器，读取完整文档，选择首次目标标签；不写数据库。
// 【安全修改指南】不跳过尾部语法错误或禁用校验；对照原文件、命名空间、DTD 和重复字段。
package org.jfzr.data;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import javax.xml.XMLConstants;
import javax.xml.stream.XMLInputFactory;
import javax.xml.stream.XMLStreamConstants;
import javax.xml.stream.XMLStreamReader;

final class ProgressionSource {
  private final XMLInputFactory factory = XMLInputFactory.newDefaultFactory();

  ProgressionSource() {
    factory.setProperty(XMLInputFactory.IS_NAMESPACE_AWARE, false);
    factory.setProperty(XMLInputFactory.SUPPORT_DTD, false);
    factory.setProperty(XMLInputFactory.IS_SUPPORTING_EXTERNAL_ENTITIES, false);
    factory.setProperty(XMLConstants.ACCESS_EXTERNAL_DTD, "");
  }

  List<String> curve(Path file) throws Exception {
    return fields(file, "ExpTable", true);
  }

  int maximum(Path file) throws Exception {
    return Integer.parseInt(fields(file, "MaxLevel", false).getFirst());
  }

  private List<String> fields(Path file, String tag, boolean items) throws Exception {
    try (var input = Files.newInputStream(file)) {
      XMLStreamReader reader = factory.createXMLStreamReader(input);
      try {
        return scan(reader, tag, items);
      } finally {
        reader.close();
      }
    }
  }

  private static List<String> scan(XMLStreamReader reader, String tag, boolean items) throws Exception {
    var values = new ArrayList<String>();
    int depth = 0;
    int target = -1;
    boolean found = false;
    while (reader.hasNext()) {
      int event = reader.next();
      if (event == XMLStreamConstants.DTD || event == XMLStreamConstants.ENTITY_REFERENCE) {
        throw new IllegalArgumentException("Unexpected DTD or entity in progression rules");
      }
      if (event == XMLStreamConstants.START_ELEMENT) {
        depth++;
        if (!found && name(reader).equals(tag)) {
          found = true;
          target = depth;
        }
        boolean scalar = !items && target == depth;
        boolean curveItem = items && target > 0 && depth == target + 1 && name(reader).equals("item");
        if (scalar || curveItem) {
          values.add(value(reader));
        }
      } else if (event == XMLStreamConstants.END_ELEMENT) {
        if (depth == target) {
          target = -1;
        }
        depth--;
      }
    }
    if (!found) {
      throw new IllegalStateException("Missing ordinary progression " + tag);
    }
    return values;
  }

  private static String name(XMLStreamReader reader) {
    String local = reader.getLocalName();
    String prefix = reader.getPrefix();
    return prefix == null || prefix.isEmpty() || local.indexOf(':') >= 0 ? local : prefix + ":" + local;
  }

  private static String value(XMLStreamReader reader) {
    for (int index = 0; index < reader.getAttributeCount(); index++) {
      String prefix = reader.getAttributePrefix(index);
      if ((prefix == null || prefix.isEmpty()) && reader.getAttributeLocalName(index).equals("value")) {
        return reader.getAttributeValue(index);
      }
    }
    return "";
  }
}
