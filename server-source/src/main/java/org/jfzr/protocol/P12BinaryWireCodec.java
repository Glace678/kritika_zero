/* 【模块职责】装载 P12 原生请求与下行模式并编解码已登记布局。
 * 【上游入口与下游输出】P12WaveRouter 查 p12_wire_schemas.tsv 与 p12_s2c_catalog.tsv；AutoBattle 0xCE20 回 0x0B5A。
 * 【线程模型与不变量】初始化后走索引数组；编解码不授权路由，容器标记及元素类型必须一致。
 * 【安全修改指南（供人类与轻量 AI 阅读）】扩展布局后跑 P12AllWavesRegression、P12DeepeningRegression、ZenithSocialRegression。
 */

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
 * O(1) zero-boxing opcode tables and precomputed indexed field keys avoid hot-path allocations.
 */
public final class P12BinaryWireCodec {
  public static final int ARRAY_TYPE_TAG = 14652;
  public static final int MAP_TYPE_TAG = 52878;
  public static final int DATETIME_TYPE_TAG = 30425;
  private static final int MAX_OPCODE_SLOTS = 65536;
  private static final int CACHED_ITEM_TAGS = 64;
  private static final int EXPECTED_ROUTE_COLUMNS = 10;
  private static final int EXPECTED_S2C_COLUMNS = 8;

  private static final int[] ITEM_TAG_CACHE = buildItemTagCache("item_");
  private static final int[] MAP_KEY_TAG_CACHE = buildItemTagCache("item_first_");
  private static final int[] MAP_VAL_TAG_CACHE = buildItemTagCache("item_second_");

  private static final Map<Integer, RouteSchema> ROUTES = loadRoutes();
  private static final Map<Integer, S2cSchema> S2C_CATALOG = loadS2cCatalog();
  private static final RouteSchema[] ROUTE_TABLE = buildRouteTable(ROUTES);
  private static final S2cSchema[] S2C_TABLE = buildS2cTable(S2C_CATALOG);

  private P12BinaryWireCodec() {}

  public record FieldSpec(String name, String type, int tag16, int type16, String indexedKey) {
    public FieldSpec(String name, String type, int tag16, int type16) {
      this(name, type, tag16, type16, name + "_0");
    }
  }

  /**
   * Optional typed payload for emitting non-empty binary array or associative-array containers.
   * Matches {@code AllM::Net::StreamWriter}: object elements ({@code type16 > 0}) write
   * {@code item_N / item_first_N / item_second_N} plus {@code type16}; scalar elements
   * ({@code type16 == 0}) write raw element bytes without field/type tags.
   */
  public record ContainerPayload(
      List<byte[]> arrayItems,
      List<Map.Entry<byte[], byte[]>> mapEntries,
      int elemType16,
      int keyType16,
      int valueType16) {
    public ContainerPayload(
        List<byte[]> arrayItems, List<Map.Entry<byte[], byte[]>> mapEntries, int elemType16) {
      this(arrayItems, mapEntries, elemType16, 0, 0);
    }

    public static ContainerPayload arrayOf(List<byte[]> items, int elementType16) {
      return new ContainerPayload(List.copyOf(items), List.of(), elementType16, 0, 0);
    }

    public static ContainerPayload mapOf(List<Map.Entry<byte[], byte[]>> entries) {
      return new ContainerPayload(List.of(), List.copyOf(entries), 0, 0, 0);
    }

    public static ContainerPayload mapOf(
        List<Map.Entry<byte[], byte[]>> entries, int keyType16, int valueType16) {
      return new ContainerPayload(List.of(), List.copyOf(entries), 0, keyType16, valueType16);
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
    return c2sOpcode >= 0 && c2sOpcode < MAX_OPCODE_SLOTS && ROUTE_TABLE[c2sOpcode] != null;
  }

  public static RouteSchema route(int c2sOpcode) {
    if (c2sOpcode < 0 || c2sOpcode >= MAX_OPCODE_SLOTS) {
      return null;
    }
    return ROUTE_TABLE[c2sOpcode];
  }

  public static Map<Integer, RouteSchema> allRoutes() {
    return ROUTES;
  }

  public static Set<Integer> c2sOpcodes() {
    return ROUTES.keySet();
  }

  public static boolean supportsS2c(int s2cOpcode) {
    return s2cOpcode >= 0 && s2cOpcode < MAX_OPCODE_SLOTS && S2C_TABLE[s2cOpcode] != null;
  }

  /** Returns true if the S2C opcode is backed by either the unconditional or conditional codec. */
  public static boolean supportsAnyS2c(int s2cOpcode) {
    return supportsS2c(s2cOpcode) || P12ConditionalS2cCodec.supports(s2cOpcode);
  }

  /** Dispatches live typed S2C payloads through {@link P12ConditionalS2cCodec}. */
  @SuppressWarnings("unchecked")
  public static Packet encodeConditionalS2c(int s2cOpcode, Object payload) {
    return switch (s2cOpcode) {
      case P12ConditionalS2cCodec.OP_PASSIVE_ACTION_SYNC,
          P12ConditionalS2cCodec.OP_VILLAGE_ACTION_SYNC,
          P12ConditionalS2cCodec.OP_INTERNAL_VILLAGE_ACTION_SYNC,
          P12ConditionalS2cCodec.OP_ACTION_SYNC,
          P12ConditionalS2cCodec.OP_SKILL_ACTION_SYNC ->
          P12ConditionalS2cCodec.encodeActionSync(
              s2cOpcode, (P12ConditionalS2cCodec.ActionSyncData) payload);
      case P12ConditionalS2cCodec.OP_DROP_ITEM ->
          P12ConditionalS2cCodec.encodeDropItem((P12ConditionalS2cCodec.DropItemData) payload);
      case P12ConditionalS2cCodec.OP_CHANGE_BANK_ITEM_LOCK ->
          P12ConditionalS2cCodec.encodeChangeBankItemLock(
              (P12ConditionalS2cCodec.BankItemLockData) payload);
      case P12ConditionalS2cCodec.OP_CHANGE_EVENT_OPTION_RESULT,
          P12ConditionalS2cCodec.OP_ITEM_UNBIND_RESULT,
          P12ConditionalS2cCodec.OP_ADD_ITEM_BONUS_LEVEL_RESULT,
          P12ConditionalS2cCodec.OP_ITEM_INFO_ITEM_SERIAL,
          P12ConditionalS2cCodec.OP_REIDENTIFY_ALL_IN_ONE,
          P12ConditionalS2cCodec.OP_ADD_REBUY_LIST,
          P12ConditionalS2cCodec.OP_TRADE_PUT_ITEM ->
          P12ConditionalS2cCodec.encodeItemResult(
              s2cOpcode, (P12ConditionalS2cCodec.ItemResultData) payload);
      case P12ConditionalS2cCodec.OP_ROLL_DICE ->
          P12ConditionalS2cCodec.encodeRollDice((P12ConditionalS2cCodec.RollDiceData) payload);
      case P12ConditionalS2cCodec.OP_ITEM_COMBINE ->
          P12ConditionalS2cCodec.encodeItemCombine(
              (P12ConditionalS2cCodec.ItemCombineData) payload);
      case P12ConditionalS2cCodec.OP_CREATE_OTHER_PLAYER ->
          P12ConditionalS2cCodec.encodeCreateOtherPlayer((Map<String, Object>) payload);
      case P12ConditionalS2cCodec.OP_CREATE_PROJECTILE ->
          P12ConditionalS2cCodec.encodeCreateProjectile(
              (P12ConditionalS2cCodec.ProjectileData) payload);
      case P12ConditionalS2cCodec.OP_PROJECTILE_HIT ->
          P12ConditionalS2cCodec.encodeProjectileHit(
              (P12ConditionalS2cCodec.ProjectileHitData) payload);
      case P12ConditionalS2cCodec.OP_CHANGE_BUFF_DURATION ->
          P12ConditionalS2cCodec.encodeChangeBuffDuration(
              (P12ConditionalS2cCodec.ChangeBuffDurationData) payload);
      default -> throw new IllegalArgumentException("Unsupported conditional S2C: " + s2cOpcode);
    };
  }

  public static S2cSchema s2cSchema(int s2cOpcode) {
    if (s2cOpcode < 0 || s2cOpcode >= MAX_OPCODE_SLOTS) {
      return null;
    }
    return S2C_TABLE[s2cOpcode];
  }

  public static Map<Integer, S2cSchema> allS2cSchemas() {
    return S2C_CATALOG;
  }

  public static int itemTag16(int index) {
    return index >= 0 && index < CACHED_ITEM_TAGS
        ? ITEM_TAG_CACHE[index]
        : OpcodeHash.hash16("item_" + index);
  }

  public static int mapKeyTag16(int index) {
    return index >= 0 && index < CACHED_ITEM_TAGS
        ? MAP_KEY_TAG_CACHE[index]
        : OpcodeHash.hash16("item_first_" + index);
  }

  public static int mapValueTag16(int index) {
    return index >= 0 && index < CACHED_ITEM_TAGS
        ? MAP_VAL_TAG_CACHE[index]
        : OpcodeHash.hash16("item_second_" + index);
  }

  public static Packet encodeReply(RouteSchema routeSchema, Map<String, Object> overrides) {
    if (routeSchema == null || !routeSchema.emitsReply()) {
      throw new IllegalArgumentException("Route schema does not emit an S2C reply");
    }
    return P12ValueFields.encodeFields(routeSchema.s2cOpcode(), routeSchema.fields(), overrides);
  }

  public static Packet encodeS2c(int s2cOpcode, Map<String, Object> overrides) {
    S2cSchema schema = s2cSchema(s2cOpcode);
    if (schema == null) {
      throw new IllegalArgumentException("Unknown P12 S2C catalog opcode: " + s2cOpcode);
    }
    return P12ValueFields.encodeFields(schema.s2cOpcode(), schema.fields(), overrides);
  }

  public static Map<String, Object> decodeReply(RouteSchema routeSchema, byte[] body) {
    if (routeSchema == null || !routeSchema.emitsReply()) {
      throw new IllegalArgumentException("Route schema does not emit an S2C reply");
    }
    return P12ValueFields.decodeFields(routeSchema.s2cOpcode(), routeSchema.fields(), body);
  }

  public static Map<String, Object> decodeReply(int s2cOpcode, byte[] body) {
    return decodeS2c(s2cOpcode, body);
  }

  public static Map<String, Object> decodeS2c(int s2cOpcode, byte[] body) {
    S2cSchema schema = s2cSchema(s2cOpcode);
    if (schema == null) {
      throw new IllegalArgumentException("Unknown P12 S2C catalog opcode: " + s2cOpcode);
    }
    return P12ValueFields.decodeFields(schema.s2cOpcode(), schema.fields(), body);
  }

  public static List<byte[]> decodeFixedArrayS2c(
      int s2cOpcode, byte[] body, int elemByteSize, boolean hasElemType16) {
    return P12ValueFields.decodeFixedArrayS2c(s2cOpcode, body, elemByteSize, hasElemType16);
  }

  public static List<Map.Entry<byte[], byte[]>> decodeFixedMapS2c(
      int s2cOpcode, byte[] body, int keyByteSize, int valByteSize) {
    return P12ValueFields.decodeFixedMapS2c(s2cOpcode, body, keyByteSize, valByteSize);
  }

  public static List<Map.Entry<byte[], byte[]>> decodeFixedMapS2c(
      int s2cOpcode,
      byte[] body,
      int keyByteSize,
      int valByteSize,
      boolean hasKeyType16,
      boolean hasValType16) {
    return P12ValueFields.decodeFixedMapS2c(s2cOpcode, body, keyByteSize, valByteSize, hasKeyType16, hasValType16);
  }

  private static int[] buildItemTagCache(String prefix) {
    int[] cache = new int[CACHED_ITEM_TAGS];
    for (int index = 0; index < CACHED_ITEM_TAGS; index++) {
      cache[index] = OpcodeHash.hash16(prefix + index);
    }
    return cache;
  }

  private static RouteSchema[] buildRouteTable(Map<Integer, RouteSchema> routeMap) {
    RouteSchema[] table = new RouteSchema[MAX_OPCODE_SLOTS];
    for (RouteSchema schema : routeMap.values()) {
      int opcode = schema.c2sOpcode();
      if (opcode >= 0 && opcode < MAX_OPCODE_SLOTS) {
        table[opcode] = schema;
      }
    }
    return table;
  }

  private static S2cSchema[] buildS2cTable(Map<Integer, S2cSchema> s2cMap) {
    S2cSchema[] table = new S2cSchema[MAX_OPCODE_SLOTS];
    for (S2cSchema schema : s2cMap.values()) {
      int opcode = schema.s2cOpcode();
      if (opcode >= 0 && opcode < MAX_OPCODE_SLOTS) {
        table[opcode] = schema;
      }
    }
    return table;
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
    for (int index = 0; index < tokens.length; index++) {
      String token = tokens[index];
      String[] parts = token.split("\\|", -1);
      if (parts.length != 4) {
        throw new IllegalArgumentException("Malformed P12 field spec: " + token);
      }
      list.add(
          new FieldSpec(
              parts[0],
              parts[1],
              Integer.parseInt(parts[2]),
              Integer.parseInt(parts[3]),
              parts[0] + "_" + index));
    }
    return List.copyOf(list);
  }
}
