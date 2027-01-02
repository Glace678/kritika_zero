// 【模块职责】提供禁用 DTD 与外部实体的只读 AllM Stage XML 与 SQLite 位置事件解析器。
// 【上游入口与下游输出】L016LenientEventCatalog 调用本类加载配置；输出按 SectorKey 分组的 L016LocationEventSpec 映射。
// 【线程模型与不变量】无共享可变状态，每次解析独立构造 SAX 解析器与节点树；严禁解析外部实体或执行写库操作。
// 【安全修改指南（供人类与轻量 AI 阅读）】变更 XML/SQLite 字段提取规则后运行 L016LocationEventEngineTest 校验 XXE 与宽容解析。
package org.jfzr.expansion.l016;

import java.io.ByteArrayInputStream;
import java.io.InputStreamReader;
import java.nio.charset.Charset;
import java.nio.charset.StandardCharsets;
import java.sql.Connection;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import javax.xml.XMLConstants;
import javax.xml.parsers.SAXParser;
import javax.xml.parsers.SAXParserFactory;
import org.jfzr.expansion.l016.L016LocationEventSpec.BuffSpec;
import org.jfzr.expansion.l016.L016LocationEventSpec.SectorKey;
import org.jfzr.expansion.l016.L016LocationEventSpec.SpawnSpec;
import org.jfzr.expansion.l016.L016LocationEventSpec.ZoneRule;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.xml.sax.Attributes;
import org.xml.sax.InputSource;
import org.xml.sax.helpers.DefaultHandler;

/** 包级私有只读解析器：负责 XXE 防护 XML 解析与 SQLite 只读提取。 */
final class L016LenientXmlReader {
  private static final Logger log = LoggerFactory.getLogger(L016LenientXmlReader.class);
  private static final List<String> BUFF_TABLE_CANDIDATES =
      List.of("SectorSpecificEventBuffInfo", "BuffInfo", "SectorSpecificEventBuff", "Buff");
  private static final List<String> PARAM_TABLE_CANDIDATES =
      List.of("BuffParamInfo", "StatusDeltaInfo", "BuffParams", "Params");
  private static final DetectedEncoding UTF8 = new DetectedEncoding(StandardCharsets.UTF_8, 0, false);
  private static final DetectedEncoding UTF8_BOM = new DetectedEncoding(StandardCharsets.UTF_8, 3, false);
  private static final DetectedEncoding UTF16_LE = new DetectedEncoding(StandardCharsets.UTF_16LE, 2, false);
  private static final DetectedEncoding UTF16_BE = new DetectedEncoding(StandardCharsets.UTF_16BE, 2, false);
  private static final DetectedEncoding UTF16_LE_XML = new DetectedEncoding(StandardCharsets.UTF_16LE, 0, true);
  private static final DetectedEncoding UTF16_BE_XML = new DetectedEncoding(StandardCharsets.UTF_16BE, 0, true);
  private static final DetectedEncoding UTF32_LE = new DetectedEncoding(Charset.forName("UTF-32LE"), 4, false);
  private static final DetectedEncoding UTF32_BE = new DetectedEncoding(Charset.forName("UTF-32BE"), 4, false);
  private static final DetectedEncoding UTF32_LE_XML = new DetectedEncoding(UTF32_LE.charset(), 0, false);
  private static final DetectedEncoding UTF32_BE_XML = new DetectedEncoding(UTF32_BE.charset(), 0, false);
  private static final byte[] LE_DECL = "<?xml".getBytes(StandardCharsets.UTF_16LE);
  private static final byte[] BE_DECL = "<?xml".getBytes(StandardCharsets.UTF_16BE);

  record ParsedStage(
      String stageId, String sourcePath, Map<SectorKey, Map<String, L016LocationEventSpec>> events) {}

  private L016LenientXmlReader() {}

  static void parseStageXmlInto(
      String sourceName, byte[] data, Map<SectorKey, Map<String, L016LocationEventSpec>> out)
      throws Exception {
    for (ParsedStage stage : parseStageRecords(sourceName, data)) {
      mergeEvents(stage.events(), out);
    }
  }

  static List<ParsedStage> parseStageRecords(String sourcePath, byte[] data) throws Exception {
    if (data == null || data.length == 0) {
      return List.of();
    }
    XmlNode root = parseXmlSecure(data);
    if (root == null || !"allm".equals(root.tag)) {
      throw new IllegalArgumentException("非 AllM 文档: " + sourcePath);
    }
    XmlNode stageContainer = root.child("Stage");
    if (stageContainer == null) {
      return List.of();
    }
    List<ParsedStage> stages = new ArrayList<>();
    for (XmlNode stageNode : stageContainer.children("item")) {
      String stageId = stageNode.field("Id");
      if (stageId.isEmpty()) {
        continue;
      }
      Map<SectorKey, Map<String, L016LocationEventSpec>> events = new LinkedHashMap<>();
      parseStageNode(stageNode, events);
      stages.add(new ParsedStage(stageId, sourcePath, events));
    }
    return stages;
  }

  static List<String> parseStageListPaths(byte[] data) throws Exception {
    if (data == null || data.length == 0) {
      return List.of();
    }
    XmlNode root = parseXmlSecure(data);
    if (root == null || !"allm".equals(root.tag)) {
      throw new IllegalArgumentException("非 AllM StageList 文档");
    }
    XmlNode container = root.child("StageList");
    if (container == null) {
      throw new IllegalArgumentException("缺少 StageList 根节点");
    }
    List<String> paths = new ArrayList<>();
    for (XmlNode item : container.children("item")) {
      if ("resource".equals(item.type) && !item.value.isBlank()) {
        String normalized = item.value.strip().replace('\\', '/').toLowerCase(Locale.ROOT);
        paths.add(normalized.startsWith("/") ? normalized : "/" + normalized);
      }
    }
    return paths;
  }

  static void mergeEvents(
      Map<SectorKey, Map<String, L016LocationEventSpec>> from,
      Map<SectorKey, Map<String, L016LocationEventSpec>> into) {
    for (var entry : from.entrySet()) {
      Map<String, L016LocationEventSpec> target =
          into.computeIfAbsent(entry.getKey(), ignored -> new LinkedHashMap<>());
      for (var ev : entry.getValue().entrySet()) {
        target.putIfAbsent(ev.getKey(), ev.getValue());
      }
    }
  }

  static void readSqliteInto(
      Connection conn, Map<SectorKey, Map<String, L016LocationEventSpec>> out) throws SQLException {
    if (conn == null || !tableExists(conn, "SectorSpecificEventInfo")) {
      return;
    }
    SqliteBuffSchema buffSchema = probeSqliteBuffSchema(conn);
    String sql =
        """
        SELECT st.Id, sec.Id, e.row_id, e.Id,
               coalesce(e.Condition_SpecificConditionType, 'ENTER_LOCATION'),
               coalesce(e.Condition_MonsterCount, '-1')
        FROM SectorSpecificEventInfo e
        JOIN Sector sec ON e._parent_table='Sector' AND CAST(e._parent_row_id AS INTEGER)=sec.row_id
        JOIN StageInfo st ON sec._parent_table='StageInfo' AND CAST(sec._parent_row_id AS INTEGER)=st.row_id
        """;
    try (var stmt = conn.prepareStatement(sql);
        var rs = stmt.executeQuery()) {
      while (rs.next()) {
        readSqliteEventRow(conn, rs, buffSchema, out);
      }
    }
  }

  private static void parseStageNode(
      XmlNode stageNode, Map<SectorKey, Map<String, L016LocationEventSpec>> out) {
    String stageId = stageNode.field("Id");
    if (stageId.isEmpty()) {
      return;
    }
    for (XmlNode sectorNode : stageNode.rows("Sectors")) {
      String sectorId = sectorNode.field("Id");
      if (!sectorId.isEmpty()) {
        parseSectorEvents(new SectorKey(stageId, sectorId), sectorNode, out);
      }
    }
  }

  private static void parseSectorEvents(
      SectorKey key, XmlNode sectorNode, Map<SectorKey, Map<String, L016LocationEventSpec>> out) {
    List<XmlNode> eventNodes = sectorNode.rows("SectorSpecificEvents");
    if (eventNodes.isEmpty()) {
      return;
    }
    Map<String, L016LocationEventSpec> sectorMap =
        out.computeIfAbsent(key, ignored -> new LinkedHashMap<>());
    for (XmlNode eventNode : eventNodes) {
      L016LocationEventSpec spec = parseEventNode(eventNode);
      if (spec != null) {
        sectorMap.putIfAbsent(spec.eventId(), spec);
      }
    }
  }

  private static L016LocationEventSpec parseEventNode(XmlNode row) {
    String eventId = row.field("Id");
    if (eventId.isEmpty()) {
      return null;
    }
    XmlNode condition = row.child("Condition");
    String condType =
        condition == null ? "ENTER_LOCATION" : condition.field("SpecificConditionType");
    if (condType.isEmpty()) {
      condType = "ENTER_LOCATION";
    }
    int monsterCount = condition == null ? -1 : parseIntOr(condition.field("MonsterCount"), -1);
    List<ZoneRule> zones = parseZones(condition);
    XmlNode achieve = row.child("Achieve");
    return new L016LocationEventSpec(
        eventId, condType, zones, monsterCount, parseSpawns(achieve), parseBuffs(achieve));
  }

  private static List<ZoneRule> parseZones(XmlNode condition) {
    if (condition == null) {
      return List.of();
    }
    List<ZoneRule> zones = new ArrayList<>();
    for (XmlNode item : condition.rows("LocationConditions")) {
      double[] pos = parseTuple(item.field("Position"), 2);
      double[] range = parseTuple(item.field("Range"), 2);
      int users = Math.max(1, parseIntOr(item.field("UserCount"), 1));
      if (pos != null && range != null && range[0] > 0.0 && range[1] > 0.0) {
        zones.add(new ZoneRule(pos[0], pos[1], range[0], range[1], users));
      }
    }
    return List.copyOf(zones);
  }

  private static List<SpawnSpec> parseSpawns(XmlNode achieve) {
    if (achieve == null) {
      return List.of();
    }
    List<SpawnSpec> spawns = new ArrayList<>();
    for (XmlNode item : achieve.rows("CreateMonsterInfos")) {
      String npcId = item.field("NpcId");
      if (!npcId.isEmpty()) {
        spawns.add(
            buildSpawn(
                npcId,
                item.field("DefaultActionId"),
                item.field("Position"),
                item.field("Direction")));
      }
    }
    return List.copyOf(spawns);
  }

  private static SpawnSpec buildSpawn(
      String npcId, String actionId, String rawPos, String rawDir) {
    double[] pos = parseTuple(rawPos, 2);
    double[] dir = parseTuple(rawDir, 3);
    double px = pos == null ? 0.0 : pos[0];
    double pz = pos == null ? 0.0 : pos[1];
    double dx = dir == null ? 0.0 : dir[0];
    double dy = dir == null ? 0.0 : dir[1];
    double dz = dir == null ? 1.0 : dir[2];
    return new SpawnSpec(npcId, actionId, px, pz, dx, dy, dz, rawPos, rawDir);
  }

  private static List<BuffSpec> parseBuffs(XmlNode achieve) {
    if (achieve == null) {
      return List.of();
    }
    List<BuffSpec> buffs = new ArrayList<>();
    for (XmlNode item : achieve.rows("Buffs")) {
      String buffId = firstNonEmpty(item, "BuffId", "Id", "StatusId", "Name");
      if (buffId.isEmpty()) {
        buffId = item.value.strip();
      }
      if (buffId.isEmpty()) {
        continue;
      }
      int level = Math.max(1, parseIntOr(item.field("Level"), 1));
      String rawDur = firstNonEmpty(item, "Duration", "Time", "DurationSeconds");
      double duration = parseDoubleOr(rawDur, 30.0);
      buffs.add(new BuffSpec(buffId, level, duration, parseBuffDeltas(item)));
    }
    return List.copyOf(buffs);
  }

  private static Map<String, Double> parseBuffDeltas(XmlNode buffNode) {
    Map<String, Double> deltas = new LinkedHashMap<>();
    for (XmlNode param : buffNode.rows("Params")) {
      String key = param.field("key");
      double val = parseDoubleOr(param.field("value"), Double.NaN);
      if (!key.isEmpty() && Double.isFinite(val)) {
        deltas.put(key, val);
      }
    }
    return deltas;
  }

  private static void readSqliteEventRow(
      Connection conn,
      ResultSet rs,
      SqliteBuffSchema buffSchema,
      Map<SectorKey, Map<String, L016LocationEventSpec>> out)
      throws SQLException {
    String eventId = rs.getString(4);
    if (eventId == null || eventId.isBlank()) {
      return;
    }
    SectorKey key = new SectorKey(rs.getString(1), rs.getString(2));
    long rowId = rs.getLong(3);
    int monsters = parseIntOr(rs.getString(6), -1);
    L016LocationEventSpec spec =
        new L016LocationEventSpec(
            eventId,
            rs.getString(5),
            querySqliteZones(conn, rowId),
            monsters,
            querySqliteSpawns(conn, rowId),
            querySqliteBuffs(conn, buffSchema, rowId));
    out.computeIfAbsent(key, ignored -> new LinkedHashMap<>()).putIfAbsent(eventId, spec);
  }

  private static List<ZoneRule> querySqliteZones(Connection conn, long eventRowId)
      throws SQLException {
    if (!tableExists(conn, "LocationConditionInfo")) {
      return List.of();
    }
    List<ZoneRule> zones = new ArrayList<>();
    String sql =
        "SELECT Position, Range, coalesce(UserCount, '1') FROM LocationConditionInfo"
            + " WHERE _parent_table='SectorSpecificEventInfo' AND CAST(_parent_row_id AS INTEGER)=?"
            + " ORDER BY CAST(_ordinal AS INTEGER), row_id";
    try (var stmt = conn.prepareStatement(sql)) {
      stmt.setLong(1, eventRowId);
      try (var rs = stmt.executeQuery()) {
        collectSqliteZones(rs, zones);
      }
    }
    return List.copyOf(zones);
  }

  private static void collectSqliteZones(ResultSet rs, List<ZoneRule> zones) throws SQLException {
    while (rs.next()) {
      double[] pos = parseTuple(rs.getString(1), 2);
      double[] range = parseTuple(rs.getString(2), 2);
      int users = Math.max(1, parseIntOr(rs.getString(3), 1));
      if (pos != null && range != null && range[0] > 0.0 && range[1] > 0.0) {
        zones.add(new ZoneRule(pos[0], pos[1], range[0], range[1], users));
      }
    }
  }

  private static List<SpawnSpec> querySqliteSpawns(Connection conn, long eventRowId)
      throws SQLException {
    if (!tableExists(conn, "CreateMonsterInfo")) {
      return List.of();
    }
    List<SpawnSpec> spawns = new ArrayList<>();
    String sql =
        "SELECT NpcId, coalesce(DefaultActionId, ''), Position, Direction FROM CreateMonsterInfo"
            + " WHERE _parent_table='SectorSpecificEventInfo' AND CAST(_parent_row_id AS INTEGER)=?"
            + " ORDER BY CAST(_ordinal AS INTEGER), row_id";
    try (var stmt = conn.prepareStatement(sql)) {
      stmt.setLong(1, eventRowId);
      try (var rs = stmt.executeQuery()) {
        collectSqliteSpawns(rs, spawns);
      }
    }
    return List.copyOf(spawns);
  }

  private static void collectSqliteSpawns(ResultSet rs, List<SpawnSpec> spawns)
      throws SQLException {
    while (rs.next()) {
      String npcId = rs.getString(1);
      if (npcId != null && !npcId.isBlank()) {
        spawns.add(buildSpawn(npcId, rs.getString(2), rs.getString(3), rs.getString(4)));
      }
    }
  }

  private record SqliteBuffSchema(
      String table,
      String rowIdCol,
      String idCol,
      String levelCol,
      String durationCol,
      String orderClause,
      String paramTable,
      String paramKeyCol,
      String paramValCol) {}

  private static SqliteBuffSchema probeSqliteBuffSchema(Connection conn) {
    try {
      String table = firstExistingTable(conn, BUFF_TABLE_CANDIDATES);
      if (table == null) {
        log.info("[l016] SQLite 静态库未发现 Buff 子表，本次仅加载无 Buff 的位置事件");
        return null;
      }
      Map<String, String> cols = tableColumns(conn, table);
      if (!cols.containsKey("_parent_table") || !cols.containsKey("_parent_row_id")) {
        log.warn("[l016] SQLite Buff 子表 {} 缺少父表关联列，已跳过", table);
        return null;
      }
      String idCol = firstColumn(cols, "buffid", "id", "statusid", "name");
      if (idCol == null) {
        log.warn("[l016] SQLite Buff 子表 {} 缺少 BuffId 列，已跳过", table);
        return null;
      }
      String rowIdCol = firstColumn(cols, "row_id");
      String levelCol = firstColumn(cols, "level");
      String durCol = firstColumn(cols, "duration", "time", "durationseconds");
      String order = cols.containsKey("_ordinal") ? "CAST(_ordinal AS INTEGER), " : "";
      order += rowIdCol != null ? rowIdCol : "rowid";
      String paramTable = firstExistingTable(conn, PARAM_TABLE_CANDIDATES);
      String pKey = null;
      String pVal = null;
      if (paramTable != null) {
        Map<String, String> pCols = tableColumns(conn, paramTable);
        if (pCols.containsKey("_parent_table") && pCols.containsKey("_parent_row_id")) {
          pKey = firstColumn(pCols, "key", "paramkey", "statuskey", "name");
          pVal = firstColumn(pCols, "value", "paramvalue", "statusvalue", "delta");
        }
      }
      return new SqliteBuffSchema(
          table, rowIdCol == null ? "rowid" : rowIdCol, idCol, levelCol, durCol, order,
          pKey != null && pVal != null ? paramTable : null, pKey, pVal);
    } catch (SQLException ex) {
      log.warn("[l016] 探测 SQLite Buff 表结构失败: {}", ex.getMessage());
      return null;
    }
  }

  private static List<BuffSpec> querySqliteBuffs(
      Connection conn, SqliteBuffSchema schema, long eventRowId) {
    if (schema == null) {
      return List.of();
    }
    String levelExpr = schema.levelCol() == null ? "'1'" : "coalesce(" + schema.levelCol() + ", '1')";
    String durExpr = schema.durationCol() == null ? "'30'" : "coalesce(" + schema.durationCol() + ", '30')";
    String sql =
        "SELECT " + schema.rowIdCol() + ", " + schema.idCol() + ", " + levelExpr + ", " + durExpr
            + " FROM " + schema.table()
            + " WHERE _parent_table='SectorSpecificEventInfo' AND CAST(_parent_row_id AS INTEGER)=?"
            + " ORDER BY " + schema.orderClause();
    List<BuffSpec> buffs = new ArrayList<>();
    try (var stmt = conn.prepareStatement(sql)) {
      stmt.setLong(1, eventRowId);
      try (var rs = stmt.executeQuery()) {
        while (rs.next()) {
          String buffId = rs.getString(2);
          if (buffId == null || buffId.isBlank()) {
            continue;
          }
          long buffRowId = rs.getLong(1);
          int level = Math.max(1, parseIntOr(rs.getString(3), 1));
          double duration = parseDoubleOr(rs.getString(4), 30.0);
          Map<String, Double> deltas = querySqliteBuffParams(conn, schema, buffRowId);
          buffs.add(new BuffSpec(buffId.strip(), level, duration, deltas));
        }
      }
    } catch (SQLException ex) {
      log.warn("[l016] 读取 SQLite 事件 {} 的 Buff 失败: {}", eventRowId, ex.getMessage());
      return List.of();
    }
    return List.copyOf(buffs);
  }

  private static Map<String, Double> querySqliteBuffParams(
      Connection conn, SqliteBuffSchema schema, long buffRowId) throws SQLException {
    if (schema.paramTable() == null) {
      return Map.of();
    }
    String sql =
        "SELECT " + schema.paramKeyCol() + ", " + schema.paramValCol()
            + " FROM " + schema.paramTable()
            + " WHERE _parent_table=? AND CAST(_parent_row_id AS INTEGER)=?";
    Map<String, Double> deltas = new LinkedHashMap<>();
    try (var stmt = conn.prepareStatement(sql)) {
      stmt.setString(1, schema.table());
      stmt.setLong(2, buffRowId);
      try (var rs = stmt.executeQuery()) {
        while (rs.next()) {
          String key = rs.getString(1);
          double val = parseDoubleOr(rs.getString(2), Double.NaN);
          if (key != null && !key.isBlank() && Double.isFinite(val)) {
            deltas.put(key.strip(), val);
          }
        }
      }
    }
    return deltas;
  }

  private static String firstExistingTable(Connection conn, List<String> candidates)
      throws SQLException {
    for (String name : candidates) {
      if (tableExists(conn, name)) {
        return name;
      }
    }
    return null;
  }

  private static Map<String, String> tableColumns(Connection conn, String tableName)
      throws SQLException {
    Map<String, String> cols = new LinkedHashMap<>();
    try (var stmt = conn.createStatement();
        var rs = stmt.executeQuery("PRAGMA table_info(" + tableName + ")")) {
      while (rs.next()) {
        String col = rs.getString("name");
        if (col != null && !col.isBlank()) {
          cols.put(col.toLowerCase(Locale.ROOT), col);
        }
      }
    }
    return cols;
  }

  private static String firstColumn(Map<String, String> cols, String... lowerNames) {
    for (String candidate : lowerNames) {
      String actual = cols.get(candidate);
      if (actual != null) {
        return actual;
      }
    }
    return null;
  }

  private static boolean tableExists(Connection conn, String tableName) throws SQLException {
    String sql = "SELECT 1 FROM sqlite_master WHERE type='table' AND name=?";
    try (var stmt = conn.prepareStatement(sql)) {
      stmt.setString(1, tableName);
      try (var rs = stmt.executeQuery()) {
        return rs.next();
      }
    }
  }

  private static XmlNode parseXmlSecure(byte[] data) throws Exception {
    SAXParserFactory factory = SAXParserFactory.newInstance();
    factory.setFeature(XMLConstants.FEATURE_SECURE_PROCESSING, true);
    factory.setFeature("http://apache.org/xml/features/disallow-doctype-decl", true);
    factory.setFeature("http://xml.org/sax/features/external-general-entities", false);
    factory.setFeature("http://xml.org/sax/features/external-parameter-entities", false);
    factory.setXIncludeAware(false);
    SAXParser parser = factory.newSAXParser();
    parser.setProperty(XMLConstants.ACCESS_EXTERNAL_DTD, "");
    parser.setProperty(XMLConstants.ACCESS_EXTERNAL_SCHEMA, "");
    DetectedEncoding enc = detectEncoding(data);
    try (var stream = new ByteArrayInputStream(data, enc.prefix(), data.length - enc.prefix())) {
      InputSource source = new InputSource(stream);
      if (!enc.deferToSaxDeclaration()) {
        source.setEncoding(enc.charset().name());
      }
      if (enc.isUtf32()) {
        source.setCharacterStream(new InputStreamReader(stream, enc.charset().newDecoder()));
      }
      XmlTreeHandler handler = new XmlTreeHandler();
      parser.parse(source, handler);
      return handler.root;
    }
  }

  private record DetectedEncoding(Charset charset, int prefix, boolean deferToSaxDeclaration) {
    boolean isUtf32() {
      return charset.name().startsWith("UTF-32");
    }
  }

  private static boolean hasXmlDeclaration(byte[] data, byte[] tag, int characterByte) {
    if (data.length < tag.length + 2 || !Arrays.equals(data, 0, tag.length, tag, 0, tag.length)) {
      return false;
    }
    int whitespace = data[tag.length + characterByte];
    return data[tag.length + 1 - characterByte] == 0
        && (whitespace == ' ' || whitespace == '\t' || whitespace == '\n' || whitespace == '\r');
  }

  private static DetectedEncoding detectEncoding(byte[] data) {
    if (data.length >= 4) {
      int sig = ((data[0] & 0xFF) << 24) | ((data[1] & 0xFF) << 16)
          | ((data[2] & 0xFF) << 8) | (data[3] & 0xFF);
      if (sig == 0x3C003F00 && hasXmlDeclaration(data, LE_DECL, 0)) {
        return UTF16_LE_XML;
      }
      if (sig == 0x003C003F && hasXmlDeclaration(data, BE_DECL, 1)) {
        return UTF16_BE_XML;
      }
      if (sig == 0x3C000000) {
        return UTF32_LE_XML;
      }
      if (sig == 0x0000003C) {
        return UTF32_BE_XML;
      }
      if (sig == 0xFFFE0000) {
        return UTF32_LE;
      }
      if (sig == 0x0000FEFF) {
        return UTF32_BE;
      }
    }
    if (data.length >= 2 && (data[0] & 0xFF) == 0xFF && (data[1] & 0xFF) == 0xFE) {
      return UTF16_LE;
    }
    if (data.length >= 2 && (data[0] & 0xFF) == 0xFE && (data[1] & 0xFF) == 0xFF) {
      return UTF16_BE;
    }
    if (data.length >= 3 && (data[0] & 0xFF) == 0xEF && (data[1] & 0xFF) == 0xBB && (data[2] & 0xFF) == 0xBF) {
      return UTF8_BOM;
    }
    return UTF8;
  }

  private static String firstNonEmpty(XmlNode node, String... tags) {
    for (String tag : tags) {
      String val = node.field(tag);
      if (!val.isEmpty()) {
        return val;
      }
    }
    return "";
  }

  private static int parseIntOr(String text, int fallback) {
    if (text == null || text.isBlank()) {
      return fallback;
    }
    try {
      return Integer.parseInt(text.strip());
    } catch (NumberFormatException invalid) {
      return fallback;
    }
  }

  private static double parseDoubleOr(String text, double fallback) {
    if (text == null || text.isBlank()) {
      return fallback;
    }
    try {
      double val = Double.parseDouble(text.strip());
      return Double.isFinite(val) ? val : fallback;
    } catch (NumberFormatException invalid) {
      return fallback;
    }
  }

  private static double[] parseTuple(String raw, int expectedLen) {
    if (raw == null) {
      return null;
    }
    String text = raw.strip();
    if (!text.startsWith("(") || !text.endsWith(")")) {
      return null;
    }
    String[] parts = text.substring(1, text.length() - 1).split(",");
    if (parts.length != expectedLen) {
      return null;
    }
    double[] values = new double[expectedLen];
    for (int i = 0; i < expectedLen; i++) {
      double parsed = parseDoubleOr(parts[i], Double.NaN);
      if (!Double.isFinite(parsed)) {
        return null;
      }
      values[i] = parsed;
    }
    return values;
  }

  private static final class XmlNode {
    final String tag;
    final String type;
    final String value;
    final List<XmlNode> children = new ArrayList<>();

    XmlNode(String tag, String type, String value) {
      this.tag = tag;
      this.type = type == null ? "" : type;
      this.value = value == null ? "" : value;
    }

    XmlNode child(String name) {
      for (XmlNode c : children) {
        if (name.equals(c.tag)) {
          return c;
        }
      }
      return null;
    }

    List<XmlNode> children(String name) {
      List<XmlNode> matched = new ArrayList<>();
      for (XmlNode c : children) {
        if (name.equals(c.tag)) {
          matched.add(c);
        }
      }
      return matched;
    }

    List<XmlNode> rows(String containerTag) {
      XmlNode container = child(containerTag);
      return container == null ? List.of() : container.children("item");
    }

    String field(String name) {
      XmlNode node = child(name);
      return node == null ? "" : node.value.strip();
    }
  }

  private static final class XmlTreeHandler extends DefaultHandler {
    private final ArrayDeque<XmlNode> stack = new ArrayDeque<>();
    XmlNode root;

    @Override
    public void startElement(String uri, String localName, String qName, Attributes attrs) {
      XmlNode node = new XmlNode(qName, attrs.getValue("type"), attrs.getValue("value"));
      XmlNode parent = stack.peek();
      if (parent == null) {
        root = node;
      } else {
        parent.children.add(node);
      }
      stack.push(node);
    }

    @Override
    public void endElement(String uri, String localName, String qName) {
      stack.pop();
    }
  }
}
