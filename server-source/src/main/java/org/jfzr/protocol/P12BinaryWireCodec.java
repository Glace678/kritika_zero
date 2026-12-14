package org.jfzr.protocol;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * Binary-authoritative wire codec for Phase 12 Waves 1-5 C2S->S2C routes and full S2C catalog.
 *
 * <p>Symbol table:
 * C2S = client-to-server opcode; S2C = server-to-client opcode;
 * array tag = 14652 (hash16("array")); map tag = 52878 (hash16("associative_array"));
 * DateTime tag = 30425 (hash16("Apple::DateTime")).
 *
 * <p>All schemas are loaded from {@code /p12_wire_schemas.tsv} and {@code /p12_s2c_catalog.tsv},
 * extracted directly from {@code bin32/JFZR.exe} Serialize machine code and RTTI vtables.
 */
public final class P12BinaryWireCodec {
  public static final int ARRAY_TYPE_TAG = 14652;
  public static final int MAP_TYPE_TAG = 52878;
  public static final int DATETIME_TYPE_TAG = 30425;
  private static final int EXPECTED_ROUTE_COLUMNS = 10;
  private static final int EXPECTED_S2C_COLUMNS = 8;
  private static final Map<Integer, RouteSchema> ROUTES = loadRoutes();
  private static final Map<Integer, S2cSchema> S2C_CATALOG = loadS2cCatalog();

  private P12BinaryWireCodec() {}

  public record FieldSpec(String name, String type, int tag16, int type16) {}

  /**
   * Optional typed payload for emitting non-empty binary array or associative-array containers.
   * Each element carries its already-encoded binary body matching JFZR item_N / item_first_N wire.
   */
  public record ContainerPayload(
      List<byte[]> arrayItems, List<Map.Entry<byte[], byte[]>> mapEntries, int elemType16) {
    public static ContainerPayload arrayOf(List<byte[]> items, int elementType16) {
      return new ContainerPayload(List.copyOf(items), List.of(), elementType16);
    }

    public static ContainerPayload mapOf(List<Map.Entry<byte[], byte[]>> entries) {
      return new ContainerPayload(List.of(), List.copyOf(entries), 0);
    }
  }

  public record RouteSchema(
      int c2sOpcode,
      int s2cOpcode,
      int wave,
      String systemName,
      String c2sMessage,
      String s2cMessage,
      String routeMode,
      String serializeVa,
      String onPacketVa,
      List<FieldSpec> fields) {
    public boolean emitsReply() {
      return "reply".equals(this.routeMode) && this.s2cOpcode > 0;
    }
  }

  public record S2cSchema(
      int s2cOpcode,
      int wave,
      String systemName,
      String s2cMessage,
      String triggerKind,
      String serializeVa,
      String onPacketVa,
      List<FieldSpec> fields) {}

  public static boolean supportsC2s(int c2sOpcode) {
    return ROUTES.containsKey(c2sOpcode);
  }

  public static RouteSchema route(int c2sOpcode) {
    return ROUTES.get(c2sOpcode);
  }

  public static Map<Integer, RouteSchema> allRoutes() {
    return ROUTES;
  }

  public static Set<Integer> c2sOpcodes() {
    return ROUTES.keySet();
  }

  public static boolean supportsS2c(int s2cOpcode) {
    return S2C_CATALOG.containsKey(s2cOpcode);
  }

  public static S2cSchema s2cSchema(int s2cOpcode) {
    return S2C_CATALOG.get(s2cOpcode);
  }

  public static Map<Integer, S2cSchema> allS2cSchemas() {
    return S2C_CATALOG;
  }

  public static Packet encodeReply(RouteSchema routeSchema, Map<String, Object> overrides) {
    if (routeSchema == null || !routeSchema.emitsReply()) {
      throw new IllegalArgumentException("Route schema does not emit an S2C reply");
    }
    return encodeFields(routeSchema.s2cOpcode(), routeSchema.fields(), overrides);
  }

  public static Packet encodeS2c(int s2cOpcode, Map<String, Object> overrides) {
    S2cSchema schema = S2C_CATALOG.get(s2cOpcode);
    if (schema == null) {
      throw new IllegalArgumentException("Unknown P12 S2C catalog opcode: " + s2cOpcode);
    }
    return encodeFields(schema.s2cOpcode(), schema.fields(), overrides);
  }

  public static Map<String, Object> decodeReply(RouteSchema routeSchema, byte[] body) {
    if (routeSchema == null || !routeSchema.emitsReply()) {
      throw new IllegalArgumentException("Route schema does not emit an S2C reply");
    }
    return decodeFields(routeSchema.s2cOpcode(), routeSchema.fields(), body);
  }

  public static Map<String, Object> decodeS2c(int s2cOpcode, byte[] body) {
    S2cSchema schema = S2C_CATALOG.get(s2cOpcode);
    if (schema == null) {
      throw new IllegalArgumentException("Unknown P12 S2C catalog opcode: " + s2cOpcode);
    }
    return decodeFields(schema.s2cOpcode(), schema.fields(), body);
  }

  private static Packet encodeFields(
      int s2cOpcode, List<FieldSpec> fields, Map<String, Object> overrides) {
    PacketWriter writer = new PacketWriter();
    Map<String, Object> values = overrides == null ? Collections.emptyMap() : overrides;
    int fieldIndex = 0;
    for (FieldSpec fieldSpec : fields) {
      String indexedKey = fieldSpec.name() + "_" + fieldIndex;
      Object supplied =
          values.containsKey(indexedKey) ? values.get(indexedKey) : values.get(fieldSpec.name());
      writeField(writer, fieldSpec, supplied);
      fieldIndex++;
    }
    return new Packet(s2cOpcode, writer.toByteArray());
  }

  private static Map<String, Object> decodeFields(
      int s2cOpcode, List<FieldSpec> fields, byte[] body) {
    PacketReader reader = new PacketReader(body);
    LinkedHashMap<String, Object> decoded = new LinkedHashMap<>();
    int fieldIndex = 0;
    for (FieldSpec fieldSpec : fields) {
      Object value = readField(reader, fieldSpec);
      String key = decoded.containsKey(fieldSpec.name())
          ? fieldSpec.name() + "_" + fieldIndex
          : fieldSpec.name();
      decoded.put(key, value);
      fieldIndex++;
    }
    if (reader.remaining() != 0) {
      throw new IllegalArgumentException(
          "Unread reply bytes remaining=" + reader.remaining() + " op=" + s2cOpcode);
    }
    return Collections.unmodifiableMap(decoded);
  }

  private static void writeField(PacketWriter writer, FieldSpec fieldSpec, Object supplied) {
    String fieldType = fieldSpec.type();
    switch (fieldType) {
      case "bool" -> writer.u8(asBoolean(supplied) ? 1 : 0);
      case "u8", "i8" -> writer.u8((int) asLong(supplied));
      case "u16", "i16" -> writer.u16((int) asLong(supplied));
      case "u32", "i32" -> writer.u32(asLong(supplied));
      case "u64", "i64" -> writer.u64(asLong(supplied));
      case "f32" -> writer.f32(asFloat(supplied));
      case "f64" -> writer.f64(asDouble(supplied));
      case "wstring" -> writer.bytes(RoleListBuilder.wstr(asString(supplied)));
      case "string" -> writeNarrowString(writer, asString(supplied));
      case "vec2f" -> writeVec(writer, 2, supplied);
      case "vec3f" -> writeVec(writer, 3, supplied);
      case "vec4f" -> writeVec(writer, 4, supplied);
      case "date_time" -> writer.u16(fieldSpec.tag16()).u16(DATETIME_TYPE_TAG).u64(asLong(supplied));
      case "array" -> writeArrayField(writer, fieldSpec, supplied);
      case "map" -> writeMapField(writer, fieldSpec, supplied);
      case "struct_hdr" -> writer.u16(fieldSpec.tag16()).u16(fieldSpec.type16());
      default -> throw new IllegalArgumentException("Unsupported P12 wire type: " + fieldType);
    }
  }

  private static void writeArrayField(PacketWriter writer, FieldSpec fieldSpec, Object supplied) {
    writer.u16(fieldSpec.tag16()).u16(ARRAY_TYPE_TAG);
    if (supplied instanceof ContainerPayload payload && !payload.arrayItems().isEmpty()) {
      List<byte[]> items = payload.arrayItems();
      writer.u32(items.size());
      for (int index = 0; index < items.size(); index++) {
        writer.u16(OpcodeHash.hash16("item_" + index));
        if (payload.elemType16() > 0) {
          writer.u16(payload.elemType16());
        }
        writer.bytes(items.get(index));
      }
      return;
    }
    writer.u32(0L);
  }

  private static void writeMapField(PacketWriter writer, FieldSpec fieldSpec, Object supplied) {
    writer.u16(fieldSpec.tag16()).u16(MAP_TYPE_TAG);
    if (supplied instanceof ContainerPayload payload && !payload.mapEntries().isEmpty()) {
      List<Map.Entry<byte[], byte[]>> entries = payload.mapEntries();
      writer.u32(entries.size());
      for (int index = 0; index < entries.size(); index++) {
        Map.Entry<byte[], byte[]> entry = entries.get(index);
        writer.u16(OpcodeHash.hash16("item_first_" + index));
        writer.bytes(entry.getKey());
        writer.u16(OpcodeHash.hash16("item_second_" + index));
        writer.bytes(entry.getValue());
      }
      return;
    }
    writer.u32(0L);
  }

  private static Object readField(PacketReader reader, FieldSpec fieldSpec) {
    String fieldType = fieldSpec.type();
    return switch (fieldType) {
      case "bool" -> readBool(reader);
      case "u8", "i8" -> reader.u8();
      case "u16", "i16" -> reader.u16();
      case "u32", "i32" -> reader.u32();
      case "u64", "i64" -> reader.u64();
      case "f32" -> Float.intBitsToFloat((int) reader.u32());
      case "f64" -> Double.longBitsToDouble(reader.u64());
      case "wstring" -> readWideString(reader);
      case "string" -> readNarrowString(reader);
      case "vec2f" -> readVec(reader, 2);
      case "vec3f" -> readVec(reader, 3);
      case "vec4f" -> readVec(reader, 4);
      case "date_time" -> readDateTime(reader, fieldSpec.tag16());
      case "array" -> readContainerHeader(reader, fieldSpec.tag16(), ARRAY_TYPE_TAG);
      case "map" -> readContainerHeader(reader, fieldSpec.tag16(), MAP_TYPE_TAG);
      case "struct_hdr" -> readStructHeader(reader, fieldSpec.tag16(), fieldSpec.type16());
      default -> throw new IllegalArgumentException("Unsupported P12 wire type: " + fieldType);
    };
  }

  private static boolean readBool(PacketReader reader) {
    int rawValue = reader.u8();
    if (rawValue > 1) {
      throw new IllegalArgumentException("Invalid bool wire byte: " + rawValue);
    }
    return rawValue == 1;
  }

  private static void writeNarrowString(PacketWriter writer, String text) {
    byte[] asciiBytes = text.getBytes(StandardCharsets.ISO_8859_1);
    writer.u16(asciiBytes.length + 1);
    writer.bytes(asciiBytes);
    writer.u8(0);
  }

  private static String readNarrowString(PacketReader reader) {
    int count = reader.u16();
    if (count < 1 || count > reader.remaining()) {
      throw new IllegalArgumentException("Invalid narrow string length: " + count);
    }
    byte[] raw = reader.bytes(count);
    if (raw[count - 1] != 0) {
      throw new IllegalArgumentException("Unterminated narrow string");
    }
    return new String(raw, 0, count - 1, StandardCharsets.ISO_8859_1);
  }

  private static String readWideString(PacketReader reader) {
    int codeUnits = reader.u16();
    if (codeUnits < 1 || codeUnits * 2 > reader.remaining()) {
      throw new IllegalArgumentException("Invalid wide string length: " + codeUnits);
    }
    byte[] raw = reader.bytes(codeUnits * 2);
    if (raw[raw.length - 1] != 0 || raw[raw.length - 2] != 0) {
      throw new IllegalArgumentException("Unterminated wide string");
    }
    return new String(raw, 0, raw.length - 2, StandardCharsets.UTF_16LE);
  }

  private static void writeVec(PacketWriter writer, int dims, Object supplied) {
    if (supplied instanceof float[] vector && vector.length == dims) {
      for (int index = 0; index < dims; index++) {
        writer.f32(vector[index]);
      }
      return;
    }
    for (int index = 0; index < dims; index++) {
      writer.f32(0.0F);
    }
  }

  private static List<Float> readVec(PacketReader reader, int dims) {
    List<Float> components = new ArrayList<>(dims);
    for (int index = 0; index < dims; index++) {
      components.add(Float.intBitsToFloat((int) reader.u32()));
    }
    return List.copyOf(components);
  }

  private static long readDateTime(PacketReader reader, int expectedTag) {
    int actualTag = reader.u16();
    int actualType = reader.u16();
    if (actualTag != expectedTag || actualType != DATETIME_TYPE_TAG) {
      throw new IllegalArgumentException("DateTime header mismatch");
    }
    return reader.u64();
  }

  private static long readContainerHeader(PacketReader reader, int expectedTag, int expectedType) {
    int actualTag = reader.u16();
    int actualType = reader.u16();
    if (actualTag != expectedTag || actualType != expectedType) {
      throw new IllegalArgumentException("Container header mismatch");
    }
    long count = reader.u32();
    if (count > 0L) {
      throw new IllegalArgumentException(
          "Non-empty container requires typed element decoder (count=" + count + ")");
    }
    return count;
  }

  /** Decodes a single-field non-empty array S2C body with fixed-size elements. */
  public static List<byte[]> decodeFixedArrayS2c(
      int s2cOpcode, byte[] body, int elemByteSize, boolean hasElemType16) {
    S2cSchema schema = S2C_CATALOG.get(s2cOpcode);
    if (schema == null || schema.fields().size() != 1 || !"array".equals(schema.fields().get(0).type())) {
      throw new IllegalArgumentException("Opcode is not a single-array S2C: " + s2cOpcode);
    }
    FieldSpec field = schema.fields().get(0);
    PacketReader reader = new PacketReader(body);
    int actualTag = reader.u16();
    int actualType = reader.u16();
    if (actualTag != field.tag16() || actualType != ARRAY_TYPE_TAG) {
      throw new IllegalArgumentException("Array container header mismatch");
    }
    long count = reader.u32();
    List<byte[]> items = new ArrayList<>((int) count);
    for (int index = 0; index < count; index++) {
      int itemTag = reader.u16();
      if (itemTag != OpcodeHash.hash16("item_" + index)) {
        throw new IllegalArgumentException("Array item tag mismatch at index " + index);
      }
      if (hasElemType16) {
        reader.u16();
      }
      items.add(reader.bytes(elemByteSize));
    }
    if (reader.remaining() != 0) {
      throw new IllegalArgumentException("Unread array bytes remaining=" + reader.remaining());
    }
    return List.copyOf(items);
  }

  /** Decodes a single-field non-empty map S2C body with fixed-size key and value entries. */
  public static List<Map.Entry<byte[], byte[]>> decodeFixedMapS2c(
      int s2cOpcode, byte[] body, int keyByteSize, int valByteSize) {
    S2cSchema schema = S2C_CATALOG.get(s2cOpcode);
    if (schema == null || schema.fields().size() != 1 || !"map".equals(schema.fields().get(0).type())) {
      throw new IllegalArgumentException("Opcode is not a single-map S2C: " + s2cOpcode);
    }
    FieldSpec field = schema.fields().get(0);
    PacketReader reader = new PacketReader(body);
    int actualTag = reader.u16();
    int actualType = reader.u16();
    if (actualTag != field.tag16() || actualType != MAP_TYPE_TAG) {
      throw new IllegalArgumentException("Map container header mismatch");
    }
    long count = reader.u32();
    List<Map.Entry<byte[], byte[]>> entries = new ArrayList<>((int) count);
    for (int index = 0; index < count; index++) {
      if (reader.u16() != OpcodeHash.hash16("item_first_" + index)) {
        throw new IllegalArgumentException("Map key tag mismatch at index " + index);
      }
      byte[] key = reader.bytes(keyByteSize);
      if (reader.u16() != OpcodeHash.hash16("item_second_" + index)) {
        throw new IllegalArgumentException("Map value tag mismatch at index " + index);
      }
      byte[] value = reader.bytes(valByteSize);
      entries.add(Map.entry(key, value));
    }
    if (reader.remaining() != 0) {
      throw new IllegalArgumentException("Unread map bytes remaining=" + reader.remaining());
    }
    return List.copyOf(entries);
  }

  private static String readStructHeader(PacketReader reader, int expectedTag, int expectedType) {
    int actualTag = reader.u16();
    int actualType = reader.u16();
    if (actualTag != expectedTag || actualType != expectedType) {
      throw new IllegalArgumentException("Struct header mismatch");
    }
    return actualTag + ":" + actualType;
  }

  private static boolean asBoolean(Object value) {
    if (value instanceof Boolean flag) {
      return flag;
    }
    if (value instanceof Number number) {
      return number.longValue() != 0L;
    }
    return false;
  }

  private static long asLong(Object value) {
    if (value instanceof Number number) {
      return number.longValue();
    }
    return 0L;
  }

  private static float asFloat(Object value) {
    if (value instanceof Number number && Float.isFinite(number.floatValue())) {
      return number.floatValue();
    }
    return 0.0F;
  }

  private static double asDouble(Object value) {
    if (value instanceof Number number && Double.isFinite(number.doubleValue())) {
      return number.doubleValue();
    }
    return 0.0;
  }

  private static String asString(Object value) {
    if (value instanceof String text) {
      return text;
    }
    return "";
  }

  private static Map<Integer, RouteSchema> loadRoutes() {
    LinkedHashMap<Integer, RouteSchema> routeMap = new LinkedHashMap<>();
    for (String line : readResourceLines("/p12_wire_schemas.tsv")) {
      RouteSchema parsed = parseRouteLine(line);
      routeMap.put(parsed.c2sOpcode(), parsed);
    }
    return Collections.unmodifiableMap(routeMap);
  }

  private static Map<Integer, S2cSchema> loadS2cCatalog() {
    LinkedHashMap<Integer, S2cSchema> catalogMap = new LinkedHashMap<>();
    for (String line : readResourceLines("/p12_s2c_catalog.tsv")) {
      S2cSchema parsed = parseS2cLine(line);
      catalogMap.put(parsed.s2cOpcode(), parsed);
    }
    return Collections.unmodifiableMap(catalogMap);
  }

  private static List<String> readResourceLines(String resourcePath) {
    List<String> lines = new ArrayList<>();
    try (InputStream stream = P12BinaryWireCodec.class.getResourceAsStream(resourcePath)) {
      if (stream == null) {
        throw new IllegalStateException("Missing resource: " + resourcePath);
      }
      try (BufferedReader reader =
          new BufferedReader(new InputStreamReader(stream, StandardCharsets.UTF_8))) {
        String line;
        while ((line = reader.readLine()) != null) {
          if (!line.isBlank() && !line.startsWith("#")) {
            lines.add(line);
          }
        }
      }
    } catch (IOException failure) {
      throw new IllegalStateException("Failed to load " + resourcePath, failure);
    }
    return lines;
  }

  private static RouteSchema parseRouteLine(String line) {
    String[] columns = line.split("\t", -1);
    if (columns.length != EXPECTED_ROUTE_COLUMNS) {
      throw new IllegalArgumentException("Malformed P12 wire schema line: " + line);
    }
    return new RouteSchema(
        Integer.parseInt(columns[0]),
        Integer.parseInt(columns[1]),
        Integer.parseInt(columns[2]),
        columns[3],
        columns[4],
        columns[5],
        columns[6],
        columns[7],
        columns[8],
        parseFieldSpecs(columns[9]));
  }

  private static S2cSchema parseS2cLine(String line) {
    String[] columns = line.split("\t", -1);
    if (columns.length != EXPECTED_S2C_COLUMNS) {
      throw new IllegalArgumentException("Malformed P12 S2C catalog line: " + line);
    }
    return new S2cSchema(
        Integer.parseInt(columns[0]),
        Integer.parseInt(columns[1]),
        columns[2],
        columns[3],
        columns[4],
        columns[5],
        columns[6],
        parseFieldSpecs(columns[7]));
  }

  private static List<FieldSpec> parseFieldSpecs(String rawSpec) {
    if (rawSpec == null || rawSpec.isEmpty() || "EMPTY".equals(rawSpec) || "NONE".equals(rawSpec)) {
      return List.of();
    }
    String[] tokens = rawSpec.split(";");
    List<FieldSpec> list = new ArrayList<>(tokens.length);
    for (String token : tokens) {
      String[] parts = token.split("\\|", -1);
      if (parts.length != 4) {
        throw new IllegalArgumentException("Malformed P12 field spec: " + token);
      }
      list.add(
          new FieldSpec(
              parts[0], parts[1], Integer.parseInt(parts[2]), Integer.parseInt(parts[3])));
    }
    return List.copyOf(list);
  }
}
