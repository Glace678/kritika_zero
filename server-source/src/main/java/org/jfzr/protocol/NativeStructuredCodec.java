/* 【模块职责】按结构化模式递归读写嵌套对象、容器、标量和日期。
 * 【上游入口与下游输出】读取 native_structured_schema.xml；P4 查询与 CombatFeedbackSync 使用，世界领主 0xD479 在表内。
 * 【线程模型与不变量】模式只初始化一次；每包用独立游标，空态只代表序列化默认值。
 * 【安全修改指南（供人类与轻量 AI 阅读）】新增字段需改模式并用 WorldBossWireRegression 或 ToughnessRegression 回读对应包。
 */

package org.jfzr.protocol;

import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import javax.xml.parsers.DocumentBuilderFactory;
import org.w3c.dom.Element;
import org.w3c.dom.Node;
import org.w3c.dom.NodeList;

public final class NativeStructuredCodec {
  private static final Map<Integer, List<SchemaNode>> SCHEMAS = load();

  private NativeStructuredCodec() {}

  public static Set<Integer> opcodes() {
    return SCHEMAS.keySet();
  }

  public static Map<String, Object> absentState(int opcode) {
    List<SchemaNode> fields = SCHEMAS.get(opcode);
    if (fields == null) {
      throw new IllegalArgumentException("Missing independent structured schema");
    }
    var values = new LinkedHashMap<String, Object>();
    for (SchemaNode field : fields) {
      values.put(field.name(), absent(field));
    }
    return values;
  }

  private static Object absent(SchemaNode schemaNode) {
    String currentAttribute = schemaNode.getAttribute("kind");

    return switch (currentAttribute) {
      case "scalar" -> {
        String localAttribute = schemaNode.getAttribute("type");
        switch (localAttribute) {
          case "wstring":
          case "string":
            yield "";
          case "f32":
            yield 0.0F;
          case "f64":
            yield 0.0;
          case "vec2f":
            yield new LinkedHashMap<>(Map.of("x", 0.0F, "y", 0.0F));
          case "vec3f":
            yield new LinkedHashMap<>(Map.of("x", 0.0F, "y", 0.0F, "z", 0.0F));
          default:
            yield 0L;
        }
      }
      case "date" -> 0L;
      case "list", "map" -> List.of();
      case "object" -> {
        var orderedLookup = new LinkedHashMap<String, Object>();

        for (SchemaNode currentSchemaNode : schemaNode.fields()) {
          orderedLookup.put(currentSchemaNode.getAttribute("name"), absent(currentSchemaNode));
        }

        yield orderedLookup;
      }
      default -> throw new IllegalArgumentException("An unproven entry has no absent scalar state");
    };
  }

  public static NativeWireCodec.Decoded decode(int decodeIndex, byte[] payload) {
    NativeWireCodec.Wire wire = new NativeWireCodec.Wire(Objects.requireNonNull(payload), null);
    visit(decodeIndex, wire);
    wire.finish();
    return new NativeWireCodec.Decoded(decodeIndex, wire.values, wire.fields);
  }

  public static byte[] encode(int encodeIndex, Map<String, Object> lookup) {
    NativeWireCodec.Wire wire = new NativeWireCodec.Wire(null, lookup);
    visit(encodeIndex, wire);
    wire.finish();
    return wire.out.toByteArray();
  }

  private static void visit(int opcode, NativeWireCodec.Wire wire) {
    List<SchemaNode> fields = SCHEMAS.get(opcode);
    if (fields == null) {
      throw new IllegalArgumentException("Missing independent structured schema");
    }
    for (SchemaNode field : fields) {
      visit(field, field.name(), field.name(), wire);
    }
  }

  private static void visit(
      SchemaNode schemaNode, String visitKey, String inputVisitKey, NativeWireCodec.Wire wire) {
    String currentAttribute = schemaNode.getAttribute("kind");
    switch (currentAttribute) {
      case "scalar":
        scalar(schemaNode.getAttribute("type"), visitKey, wire);
        break;
      case "date":
        wire.header(visitKey, inputVisitKey, 30425);
        wire.i64(visitKey);
        break;
      case "object":
        wire.object(
            visitKey,
            inputVisitKey,
            Integer.parseInt(schemaNode.getAttribute("typeTag")),
            inputWire -> {
              for (SchemaNode currentSchemaNode : schemaNode.fields()) {
                visit(
                    currentSchemaNode,
                    currentSchemaNode.getAttribute("name"),
                    currentSchemaNode.getAttribute("name"),
                    inputWire);
              }
            });
        break;
      case "list":
      case "map":
        boolean enabled = schemaNode.getAttribute("kind").equals("map");
        wire.list(
            visitKey,
            inputVisitKey,
            enabled ? '\uce8e' : 14652,
            localWire -> {
              if (enabled) {
                visit(schemaNode.key(), "Key", "item_first_" + localWire.index, localWire);
              }

              visit(
                  schemaNode.value(),
                  "Value",
                  (enabled ? "item_second_" : "item_") + localWire.index,
                  localWire);
            });
        break;
      case "unsupported":
        throw wire.error("Unproven native entry codec: " + schemaNode.getAttribute("nativeType"));
      default:
        throw wire.error("Invalid structured schema kind");
    }
  }

  private static void scalar(String type, String key, NativeWireCodec.Wire wire) {
    switch (type) {
      case "wstring" -> wire.string(key);
      case "string" -> narrow(key, wire);
      case "u8" -> wire.integer(key, 1, false);
      case "i8" -> wire.integer(key, 1, true);
      case "u16" -> wire.u16(key);
      case "i16" -> wire.i16(key);
      case "u32" -> wire.u32(key);
      case "i32" -> wire.i32(key);
      case "u64" -> wire.u64(key);
      case "i64" -> wire.i64(key);
      case "bool8" -> wire.bool8(key);
      case "f32" -> wire.f32(key);
      case "f64" -> wire.f64(key);
      case "vec2f", "vec3f" -> wire.node(key, node -> vector(type, node));
      default -> throw wire.error("Unsupported structured scalar " + type);
    }
  }

  private static void vector(String type, NativeWireCodec.Wire node) {
    node.f32("x");
    node.f32("y");
    if (type.equals("vec3f")) {
      node.f32("z");
    }
  }

  private static void narrow(String narrowKey, NativeWireCodec.Wire wire) {
    String text;
    int position = wire.position();
    if (wire.reading) {
      int raw = (int) wire.raw(2, 0L);
      if (raw < 1) {
        throw wire.error("Missing narrow string terminator");
      }

      wire.need(raw);
      if (wire.body[wire.root.pos + raw - 1] != 0) {
        throw wire.error("Unterminated narrow string");
      }

      text = new String(wire.body, wire.root.pos, raw - 1, StandardCharsets.ISO_8859_1);
      wire.root.pos += raw;
      if (text.indexOf(0) >= 0) {
        throw wire.error("Embedded narrow string terminator");
      }

      wire.values.put(narrowKey, text);
    } else {
      if (!(wire.input(narrowKey) instanceof String)) {
        throw wire.error("Expected narrow string");
      }
      text = (String) wire.input(narrowKey);

      if (text.length() > 65534
          || text.indexOf(0) >= 0
          || text.chars().anyMatch(narrowIndex -> narrowIndex > 255)) {
        throw wire.error("Invalid narrow string");
      }

      wire.raw(2, (long) (text.length() + 1));
      wire.out.writeBytes(text.getBytes(StandardCharsets.ISO_8859_1));
      wire.raw(1, 0L);
    }

    wire.field(narrowKey, "string", position, text);
  }

  /**
   * Parse the DOM exactly once. JDK deferred DOM nodes are mutable even on attribute reads and
   * previously produced intermittent empty field kinds/types in simultaneous stage loads.
   */
  private record SchemaNode(
      String name,
      String kind,
      String type,
      String typeTag,
      String nativeType,
      List<SchemaNode> fields,
      SchemaNode key,
      SchemaNode value) {
    String getAttribute(String attr) {
      return switch (attr) {
        case "name" -> name;
        case "kind" -> kind;
        case "type" -> type;
        case "typeTag" -> typeTag;
        case "nativeType" -> nativeType;
        default -> throw new IllegalArgumentException(attr);
      };
    }

    static SchemaNode of(Element element) {
      List<SchemaNode> fields = new ArrayList<>();
      SchemaNode key = null, value = null;
      for (Node node = element.getFirstChild(); node != null; node = node.getNextSibling()) {
        if (!(node instanceof Element child)) {
          continue;
        }
        switch (child.getTagName()) {
          case "field" -> fields.add(of(child));
          case "key" -> {
            if (key != null) {
              throw new IllegalArgumentException("Duplicate key");
            }
            key = of(child);
          }
          case "value" -> {
            if (value != null) {
              throw new IllegalArgumentException("Duplicate value");
            }
            value = of(child);
          }
          default -> throw new IllegalArgumentException("Unknown native-schema child");
        }
      }

      String kind = element.getAttribute("kind");
      if (("map".equals(kind) && key == null)
          || (("map".equals(kind) || "list".equals(kind)) && value == null)) {
        throw new IllegalArgumentException("Missing native child schema");
      }

      return new SchemaNode(
          element.getAttribute("name"),
          kind,
          element.getAttribute("type"),
          element.getAttribute("typeTag"),
          element.getAttribute("nativeType"),
          List.copyOf(fields),
          key,
          value);
    }
  }

  private static List<Element> children(Element parent, String tag) {
    List<Element> children = new ArrayList<>();
    for (Node node = parent.getFirstChild(); node != null; node = node.getNextSibling()) {
      if (node instanceof Element element && element.getTagName().equals(tag)) {
        children.add(element);
      }
    }

    return children;
  }

  private static Map<Integer, List<SchemaNode>> load() {
    try (InputStream input =
        NativeStructuredCodec.class.getResourceAsStream("/native_structured_schema.xml")) {
      if (input == null) {
        throw new IllegalStateException("Missing native structured field definitions");
      }
      DocumentBuilderFactory factory = DocumentBuilderFactory.newInstance();
      factory.setFeature("http://apache.org/xml/features/disallow-doctype-decl", true);
      factory.setFeature("http://xml.org/sax/features/external-general-entities", false);
      factory.setFeature("http://xml.org/sax/features/external-parameter-entities", false);
      Element root = factory.newDocumentBuilder().parse(input).getDocumentElement();
      return readSchemas(root);
    } catch (Exception failure) {
      throw new IllegalStateException("Cannot load native structured schema", failure);
    }
  }

  private static Map<Integer, List<SchemaNode>> readSchemas(Element root) {
    var schemas = new LinkedHashMap<Integer, List<SchemaNode>>();
    for (Element protocol : children(root, "protocol")) {
      int opcode = Integer.parseInt(protocol.getAttribute("opcode"));
      var fields = children(protocol, "field").stream().map(SchemaNode::of).toList();
      if (schemas.put(opcode, fields) != null) {
        throw new IllegalStateException("Duplicate native structured opcode");
      }
    }
    return Collections.unmodifiableMap(schemas);
  }
}
