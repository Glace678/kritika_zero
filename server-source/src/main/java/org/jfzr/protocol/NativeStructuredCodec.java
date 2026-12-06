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

  private NativeStructuredCodec() {
  }

  public static Set<Integer> opcodes() {
    return SCHEMAS.keySet();
  }

  public static Map<String, Object> absentState(int var0) {
    List var1 = SCHEMAS.get(var0);
    if (var1 == null) {
      throw new IllegalArgumentException("Missing independent structured schema");
    } else {
      LinkedHashMap var2 = new LinkedHashMap();

      for (SchemaNode var4 : (java.lang.Iterable<SchemaNode>)(java.lang.Iterable<?>)(var1)) {
        var2.put(var4.getAttribute("name"), absent(var4));
      }

      return var2;
    }
  }

  private static Object absent(SchemaNode var0) {
    String var1 = var0.getAttribute("kind");

    return switch (var1) {
      case "scalar" -> {
        String var6 = var0.getAttribute("type");
        switch (var6) {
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
        LinkedHashMap var3 = new LinkedHashMap();

        for (SchemaNode var5 : var0.fields()) {
          var3.put(var5.getAttribute("name"), absent(var5));
        }

        yield var3;
      }
      default -> throw new IllegalArgumentException("An unproven entry has no absent scalar state");
    };
  }

  public static NativeWireCodec.Decoded decode(int var0, byte[] var1) {
    NativeWireCodec.Wire var2 = new NativeWireCodec.Wire(Objects.requireNonNull(var1), null);
    visit(var0, var2);
    var2.finish();
    return new NativeWireCodec.Decoded(var0, var2.values, var2.fields);
  }

  public static byte[] encode(int var0, Map<String, Object> var1) {
    NativeWireCodec.Wire var2 = new NativeWireCodec.Wire(null, var1);
    visit(var0, var2);
    var2.finish();
    return var2.out.toByteArray();
  }

  private static void visit(int var0, NativeWireCodec.Wire var1) {
    List var2 = SCHEMAS.get(var0);
    if (var2 == null) {
      throw new IllegalArgumentException("Missing independent structured schema");
    } else {
      for (SchemaNode var4 : (java.lang.Iterable<SchemaNode>)(java.lang.Iterable<?>)(var2)) {
        visit(var4, var4.getAttribute("name"), var4.getAttribute("name"), var1);
      }
    }
  }

  private static void visit(SchemaNode var0, String var1, String var2, NativeWireCodec.Wire var3) {
    String var4 = var0.getAttribute("kind");
    switch (var4) {
      case "scalar":
        scalar(var0.getAttribute("type"), var1, var3);
        break;
      case "date":
        var3.header(var1, var2, 30425);
        var3.i64(var1);
        break;
      case "object":
        var3.object(var1, var2, Integer.parseInt(var0.getAttribute("typeTag")), var1x -> {
          for (SchemaNode var3x : var0.fields()) {
            visit(var3x, var3x.getAttribute("name"), var3x.getAttribute("name"), var1x);
          }
        });
        break;
      case "list":
      case "map":
        boolean var6 = var0.getAttribute("kind").equals("map");
        var3.list(var1, var2, var6 ? '\uce8e' : 14652, var2x -> {
          if (var6) {
            visit(var0.key(), "Key", "item_first_" + var2x.index, var2x);
          }

          visit(var0.value(), "Value", (var6 ? "item_second_" : "item_") + var2x.index, var2x);
        });
        break;
      case "unsupported":
        throw var3.error("Unproven native entry codec: " + var0.getAttribute("nativeType"));
      default:
        throw var3.error("Invalid structured schema kind");
    }
  }

  private static void scalar(String var0, String var1, NativeWireCodec.Wire var2) {
    switch (var0) {
      case "wstring":
        var2.string(var1);
        break;
      case "string":
        narrow(var1, var2);
        break;
      case "u8":
        var2.integer(var1, 1, false);
        break;
      case "i8":
        var2.integer(var1, 1, true);
        break;
      case "u16":
        var2.u16(var1);
        break;
      case "i16":
        var2.i16(var1);
        break;
      case "u32":
        var2.u32(var1);
        break;
      case "i32":
        var2.i32(var1);
        break;
      case "u64":
        var2.u64(var1);
        break;
      case "i64":
        var2.i64(var1);
        break;
      case "bool8":
        var2.bool8(var1);
        break;
      case "f32":
        var2.f32(var1);
        break;
      case "f64":
        var2.f64(var1);
        break;
      case "vec2f":
      case "vec3f":
        var2.node(var1, var1x -> {
          var1x.f32("x");
          var1x.f32("y");
          if (var0.equals("vec3f")) {
            var1x.f32("z");
          }
        });
        break;
      default:
        throw var2.error("Unsupported structured scalar " + var0);
    }
  }

  private static void narrow(String var0, NativeWireCodec.Wire var1) {
    String var3;
    int var2 = var1.position();
    if (var1.reading) {
      int var4 = (int)var1.raw(2, 0L);
      if (var4 < 1) {
        throw var1.error("Missing narrow string terminator");
      }

      var1.need(var4);
      if (var1.body[var1.root.pos + var4 - 1] != 0) {
        throw var1.error("Unterminated narrow string");
      }

      var3 = new String(var1.body, var1.root.pos, var4 - 1, StandardCharsets.ISO_8859_1);
      var1.root.pos += var4;
      if (var3.indexOf(0) >= 0) {
        throw var1.error("Embedded narrow string terminator");
      }

      var1.values.put(var0, var3);
    } else {
      if (!(var1.input(var0) instanceof String)) {
        throw var1.error("Expected narrow string");
      }
      var3 = (String)var1.input(var0);

      if (var3.length() > 65534 || var3.indexOf(0) >= 0 || var3.chars().anyMatch(var0x -> var0x > 255)) {
        throw var1.error("Invalid narrow string");
      }

      var1.raw(2, (long)(var3.length() + 1));
      var1.out.writeBytes(var3.getBytes(StandardCharsets.ISO_8859_1));
      var1.raw(1, 0L);
    }

    var1.field(var0, "string", var2, var3);
  }

  /** Parse the DOM exactly once. JDK deferred DOM nodes are mutable even on attribute reads and
   * previously produced intermittent empty field kinds/types in simultaneous stage loads. */
  private record SchemaNode(String name,String kind,String type,String typeTag,String nativeType,List<SchemaNode> fields,SchemaNode key,SchemaNode value) {
    String getAttribute(String attr) {return switch(attr){ case "name"->name; case "kind"->kind; case "type"->type; case "typeTag"->typeTag; case "nativeType"->nativeType; default->throw new IllegalArgumentException(attr);};}
    static SchemaNode of(Element e) {
      List<SchemaNode> fields=new ArrayList<>();SchemaNode key=null,value=null;
      for(Node n=e.getFirstChild();n!=null;n=n.getNextSibling())if(n instanceof Element child) {
        switch(child.getTagName()){case "field"->fields.add(of(child));case "key"->{if(key!=null)throw new IllegalArgumentException("Duplicate key");key=of(child);}case "value"->{if(value!=null)throw new IllegalArgumentException("Duplicate value");value=of(child);}default->throw new IllegalArgumentException("Unknown native-schema child");}
      }
      String kind=e.getAttribute("kind");
      if(("map".equals(kind) && key==null)||(("map".equals(kind)||"list".equals(kind)) && value==null))throw new IllegalArgumentException("Missing native child schema");
      return new SchemaNode(e.getAttribute("name"),kind,e.getAttribute("type"),e.getAttribute("typeTag"),e.getAttribute("nativeType"),List.copyOf(fields),key,value);
    }
  }
  private static List<Element> children(Element parent,String tag) {
    List<Element> children=new ArrayList<>();
    for(Node n=parent.getFirstChild();n!=null;n=n.getNextSibling()) if(n instanceof Element e && e.getTagName().equals(tag))children.add(e);
    return children;
  }

  private static Map<Integer, List<SchemaNode>> load() {
    try {
      Map var9;
      try (InputStream var0 = NativeStructuredCodec.class.getResourceAsStream("/native_structured_schema.xml")) {
        if (var0 == null) {
          throw new IllegalStateException("Missing native structured field definitions");
        }

        DocumentBuilderFactory var1 = DocumentBuilderFactory.newInstance();
        var1.setFeature("http://apache.org/xml/features/disallow-doctype-decl", true);
        var1.setFeature("http://xml.org/sax/features/external-general-entities", false);
        var1.setFeature("http://xml.org/sax/features/external-parameter-entities", false);
        Element var2 = var1.newDocumentBuilder().parse(var0).getDocumentElement();
        LinkedHashMap var3 = new LinkedHashMap();

        for (Element var5 : children(var2, "protocol")) {
          if (var3.put(Integer.valueOf(Integer.parseInt(var5.getAttribute("opcode"))), children(var5, "field").stream().map(SchemaNode::of).toList()) != null) {
            throw new IllegalStateException("Duplicate native structured opcode");
          }
        }

        var9 = Collections.unmodifiableMap(var3);
      }

      return var9;
    } catch (Exception var8) {
      throw new IllegalStateException("Cannot load native structured schema", var8);
    }
  }
}
