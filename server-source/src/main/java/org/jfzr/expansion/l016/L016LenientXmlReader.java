// 【模块职责】提供禁用 DTD 与外部实体的只读 AllM Stage XML 与 SQLite 位置事件解析器。
// 【上游入口与下游输出】L016LenientEventCatalog 调用本类加载配置；输出按 SectorKey 分组的 L016LocationEventSpec 映射。
// 【线程模型与不变量】无共享可变状态，每次解析独立构造 SAX 解析器与节点树；严禁解析外部实体或执行写库操作。
// 【安全修改指南（供人类与轻量 AI 阅读）】变更 XML/SQLite 字段提取规则后运行 L016LocationEventEngineTest 校验 XXE 与宽容解析。
package org.jfzr.expansion.l016;

import java.io.ByteArrayInputStream;
import java.nio.charset.Charset;
import java.nio.charset.StandardCharsets;
import java.sql.Connection;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import javax.xml.XMLConstants;
import javax.xml.parsers.SAXParser;
import javax.xml.parsers.SAXParserFactory;
import org.jfzr.expansion.l016.L016LocationEventSpec.BuffSpec;
import org.jfzr.expansion.l016.L016LocationEventSpec.SectorKey;
import org.jfzr.expansion.l016.L016LocationEventSpec.SpawnSpec;
import org.jfzr.expansion.l016.L016LocationEventSpec.ZoneRule;
import org.xml.sax.Attributes;
import org.xml.sax.InputSource;
import org.xml.sax.helpers.DefaultHandler;

/** 包级私有只读解析器：负责 XXE 防护 XML 解析与 SQLite 只读提取。 */
final class L016LenientXmlReader {
  private L016LenientXmlReader() {}

  static void parseStageXmlInto(
      String sourceName, byte[] data, Map<SectorKey, Map<String, L016LocationEventSpec>> out)
      throws Exception {
    if (data == null || data.length == 0) {
      return;
    }
    XmlNode root = parseXmlSecure(data);
    if (root == null || !"allm".equals(root.tag)) {
      throw new IllegalArgumentException("非 AllM 文档: " + sourceName);
    }
    XmlNode stageContainer = root.child("Stage");
    if (stageContainer == null) {
      return;
    }
    for (XmlNode stageNode : stageContainer.children("item")) {
      parseStageNode(stageNode, out);
    }
  }

  static void readSqliteInto(
      Connection conn, Map<SectorKey, Map<String, L016LocationEventSpec>> out) throws SQLException {
    if (conn == null || !tableExists(conn, "SectorSpecificEventInfo")) {
      return;
    }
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
        readSqliteEventRow(conn, rs, out);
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
      Connection conn, ResultSet rs, Map<SectorKey, Map<String, L016LocationEventSpec>> out)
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
            List.of());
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
      source.setEncoding(enc.charset().name());
      XmlTreeHandler handler = new XmlTreeHandler();
      parser.parse(source, handler);
      return handler.root;
    }
  }

  private record DetectedEncoding(Charset charset, int prefix) {}

  private static DetectedEncoding detectEncoding(byte[] data) {
    if (data.length >= 3
        && (data[0] & 0xFF) == 0xEF
        && (data[1] & 0xFF) == 0xBB
        && (data[2] & 0xFF) == 0xBF) {
      return new DetectedEncoding(StandardCharsets.UTF_8, 3);
    }
    if (data.length >= 2 && (data[0] & 0xFF) == 0xFF && (data[1] & 0xFF) == 0xFE) {
      return new DetectedEncoding(StandardCharsets.UTF_16LE, 2);
    }
    if (data.length >= 2 && (data[0] & 0xFF) == 0xFE && (data[1] & 0xFF) == 0xFF) {
      return new DetectedEncoding(StandardCharsets.UTF_16BE, 2);
    }
    return new DetectedEncoding(StandardCharsets.UTF_8, 0);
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
    final String value;
    final List<XmlNode> children = new ArrayList<>();

    XmlNode(String tag, String value) {
      this.tag = tag;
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
      XmlNode node = new XmlNode(qName, attrs.getValue("value"));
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
