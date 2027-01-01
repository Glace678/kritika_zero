// 【模块职责】从标准 DOM 元素读取活动日期、对象、列表、映射和数字。
// 【上游入口与下游输出】EventConfigurationCodec 对已解析 XML 调用；缺少字段沿用调用方提供的默认值。
// 【线程模型与不变量】只读输入 DOM，沿用原类型检查与有序集合，不接触账号或存档。
// 【安全修改指南（供人类与轻量 AI 阅读）】优先用空与非空的正常活动目录比对，检查日期、小数和列表顺序。

package org.jfzr.protocol;

import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.Collection;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.TreeSet;
import org.jfzr.feature.FeaturePackets;
import org.w3c.dom.Element;
import org.w3c.dom.Node;
import static org.jfzr.protocol.EventConfigurationCodec.Field;
import static org.jfzr.protocol.EventConfigurationCodec.Shape;
import static org.jfzr.protocol.EventConfigurationCodec.ValueType;
import static org.jfzr.protocol.EventConfigurationCodec.XmlDefaults;
import static org.jfzr.protocol.EventConfigurationCodec.array;
import static org.jfzr.protocol.EventConfigurationCodec.conditional;
import static org.jfzr.protocol.EventConfigurationCodec.integer;
import static org.jfzr.protocol.EventConfigurationCodec.invalid;
import static org.jfzr.protocol.EventConfigurationCodec.map;
import static org.jfzr.protocol.EventConfigurationCodec.object;
import static org.jfzr.protocol.EventConfigurationCodec.values;
import static org.jfzr.protocol.EventConfigurationCodec.vector;
import static org.jfzr.protocol.EventConfigSchema.BOOL;
import static org.jfzr.protocol.EventConfigSchema.lookup;
import static org.jfzr.protocol.EventConfigSchema.shape;

final class EventConfigXmlReader {
  private EventConfigXmlReader() {}

  static void normalizeDate(Map<String, Object> lookup, String normalizeDateKey) {
    if (lookup.get(normalizeDateKey) instanceof String text) {
      LocalDateTime localDateTime = FeaturePackets.parseExpire(text);
      if (localDateTime == null) {
        throw invalid("parsable DateTime");
      } else {
        lookup.put(
            normalizeDateKey,
            localDateTime.format(DateTimeFormatter.ofPattern("yyyy-MM-dd'T'HH:mm:ss")));
      }
    } else {
      throw invalid("date string");
    }
  }

  static void normalizeNestedDateTimes(Object inputValue) {
    if (inputValue instanceof Map lookup) {
      if (lookup.containsKey("ExpiredDateTime")) {
        normalizeDate(lookup, "ExpiredDateTime");
      }

      for (Object currentValue : lookup.values()) {
        normalizeNestedDateTimes(currentValue);
      }
    } else if (inputValue instanceof Collection) {
      for (Object localValue : (Collection) inputValue) {
        normalizeNestedDateTimes(localValue);
      }
    }
  }

  static Object fromXml(
      ValueType valueType, Element element, String fromXmlKey, XmlDefaults xmlDefaults) {
    Shape currentShape = EventConfigSchema.lookup(valueType);
    if (currentShape == null) {
      throw invalid("registered XML shape");
    }
    String currentKind = currentShape.kind();
    return switch (currentKind) {
      case "object", "conditional" ->
          readXmlObject(currentShape, currentKind, element, fromXmlKey, xmlDefaults);
      case "array", "set" ->
          readXmlCollection(currentShape, currentKind, element, fromXmlKey, xmlDefaults);
      case "map" -> readXmlMap(currentShape, element, fromXmlKey, xmlDefaults);
      case "vector" -> readXmlVector(currentShape, element, fromXmlKey, xmlDefaults);
      default -> readXmlScalar(currentKind, element, fromXmlKey, xmlDefaults);
    };
  }

  private static Object readXmlObject(
      Shape currentShape,
      String currentKind,
      Element element,
      String fromXmlKey,
      XmlDefaults xmlDefaults) {
    LinkedHashMap orderedLookup = new LinkedHashMap();
    if (currentKind.equals("conditional")) {
      boolean currentFromXml =
          (Boolean)
              fromXml(
                  BOOL,
                  child(element, currentShape.flag()),
                  join(fromXmlKey, currentShape.flag()),
                  xmlDefaults);
      orderedLookup.put(currentShape.flag(), Boolean.valueOf(currentFromXml));
      if (currentFromXml) {
        for (EventConfigurationCodec.Field currentField : currentShape.conditionalFields()) {
          orderedLookup.put(
              currentField.name(),
              fromXml(
                  currentField.type(),
                  child(element, currentField.name()),
                  join(fromXmlKey, currentField.name()),
                  xmlDefaults));
        }
      }
    }

    for (EventConfigurationCodec.Field localField : currentShape.fields()) {
      orderedLookup.put(
          localField.name(),
          fromXml(
              localField.type(),
              child(element, localField.name()),
              join(fromXmlKey, localField.name()),
              xmlDefaults));
    }

    return orderedLookup;
  }

  private static Object readXmlCollection(
      Shape currentShape,
      String currentKind,
      Element element,
      String fromXmlKey,
      XmlDefaults xmlDefaults) {
    ArrayList entries = new ArrayList();

    for (Element currentElement : children(element)) {
      entries.add(fromXml(currentShape.value(), currentElement, fromXmlKey + "[]", xmlDefaults));
    }

    if (!currentKind.equals("set")) {
      return entries;
    } else {
      TreeSet sortedMembers = new TreeSet();

      for (Object currentValue : entries) {
        sortedMembers.add((String) currentValue);
      }

      return new ArrayList(sortedMembers);
    }
  }

  private static Object readXmlMap(
      Shape currentShape, Element element, String fromXmlKey, XmlDefaults xmlDefaults) {
    LinkedHashMap currentOrderedLookup = new LinkedHashMap();

    for (Element localElement : children(element)) {
      Element element2 = child(localElement, "key");
      Element element3 = child(localElement, "value");
      if (element2 == null || element3 == null) {
        throw invalid("XML map pair at " + fromXmlKey);
      }

      Object localFromXml =
          fromXml(currentShape.key(), element2, fromXmlKey + "[].key", xmlDefaults);
      Object fromXml2 =
          fromXml(currentShape.value(), element3, fromXmlKey + "[].value", xmlDefaults);
      if (currentOrderedLookup.put(localFromXml, fromXml2) != null) {
        throw invalid("unique XML map key at " + fromXmlKey);
      }
    }

    return currentOrderedLookup;
  }

  private static Object readXmlVector(
      Shape currentShape, Element element, String fromXmlKey, XmlDefaults xmlDefaults) {
    if (element == null || !element.hasAttribute("value")) {
      return xmlDefaults.missing(fromXmlKey, "int2");
    }
    String text = element.getAttribute("value").trim();
    if (!text.startsWith("(") || !text.endsWith(")")) {
      throw invalid("XML int2");
    }
    List<Long> components =
        EventConfigLiterals.integerVector(text.substring(1, text.length() - 1), currentShape.size());
    for (Long component : components) {
      integer(component);
    }
    return components;
  }

  private static Object readXmlScalar(
      String currentKind, Element element, String fromXmlKey, XmlDefaults xmlDefaults) {
    if (element == null
        || !element.hasAttribute("value")
        || (!currentKind.equals("string") && element.getAttribute("value").isBlank())) {
      return xmlDefaults.missing(fromXmlKey, currentKind);
    }
    String attribute = element.getAttribute("value");

    return switch (currentKind) {
      case "string" -> attribute;
      case "int" -> integer(Long.parseLong(attribute));
      case "float" -> {
        double value = Double.parseDouble(attribute);
        if (!Float.isFinite((float) value)) {
          throw invalid("finite float");
        }
        yield value;
      }
      case "double" -> {
        double value = Double.parseDouble(attribute);
        if (!Double.isFinite(value)) {
          throw invalid("finite double");
        }
        yield value;
      }
      case "bool" -> EventConfigLiterals.bool(attribute);
      default -> throw invalid("known XML scalar");
    };
  }

  private static String join(String joinKey, String inputJoinKey) {
    return joinKey.isEmpty() ? inputJoinKey : joinKey + "." + inputJoinKey;
  }

  static Element child(Element element, String inputKey) {
    if (element == null) {
      return null;
    }
    Element match = namedChild(element, inputKey);
    if (match != null || !element.getAttribute("type").equals("pair")) {
      return match;
    }
    String alias =
        switch (inputKey) {
          case "first" -> "key";
          case "second" -> "value";
          default -> null;
        };
    return alias == null ? null : namedChild(element, alias);
  }

  private static Element namedChild(Element element, String tagName) {
    for (Element currentElement : children(element)) {
      if (currentElement.getTagName().equals(tagName)) {
        return currentElement;
      }
    }
    return null;
  }

  private static List<Element> children(Element element) {
    ArrayList entries = new ArrayList();
    if (element != null) {
      for (Node node = element.getFirstChild(); node != null; node = node.getNextSibling()) {
        if (node instanceof Element currentElement) {
          entries.add(currentElement);
        }
      }
    }

    return entries;
  }
}
