package org.jfzr.combat.p5;

import java.io.StringReader;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Properties;
import java.util.TreeMap;
import javax.xml.XMLConstants;
import javax.xml.parsers.DocumentBuilderFactory;
import org.w3c.dom.Document;
import org.w3c.dom.Element;
import org.w3c.dom.NodeList;
import org.xml.sax.InputSource;

/**
 * Strictly read-only SDB + XML bridge opening {@code jfzr.db} via {@code file:...?mode=ro}
 * without WAL writes, schema mutation, or database cloning.
 */
public final class P5ReadOnlySdbBridge {

  public record NpcToughnessSpec(
      String npcId,
      String rank,
      int level,
      String sourceXml,
      Map<String, String> defaultStatuses) {}

  private final Path resourceDbRoot;
  private final String readOnlyJdbcUri;
  private final Map<Integer, Double> levelGaugeUnits;
  private final List<Double> armorIconThresholds;

  public P5ReadOnlySdbBridge(Path resourceRoot, Path sqliteDbPath) {
    this.resourceDbRoot = resourceRoot.toAbsolutePath().normalize().resolve("Common/Database");
    Path normalizedDb = sqliteDbPath.toAbsolutePath().normalize();
    if (!Files.isRegularFile(normalizedDb)) {
      throw new IllegalArgumentException("SQLite DB not found: " + normalizedDb);
    }
    this.readOnlyJdbcUri = "jdbc:sqlite:" + normalizedDb.toUri() + "?mode=ro";
    try {
      Class.forName("org.sqlite.JDBC");
    } catch (ClassNotFoundException ex) {
      throw new IllegalStateException("Missing org.sqlite.JDBC driver", ex);
    }
    this.levelGaugeUnits = loadLevelGaugeUnits(this.resourceDbRoot.resolve("NpcGaugeUnitValueByLevelInfo.xml"));
    this.armorIconThresholds = loadArmorIconThresholds(this.resourceDbRoot.resolve("ToughnessGaugeInfo.xml"));
  }

  public int levelUnitCount() {
    return levelGaugeUnits.size();
  }

  public double levelUnit(int level) {
    Double val = levelGaugeUnits.get(level);
    if (val == null) {
      throw new IllegalArgumentException("No gauge unit for level " + level);
    }
    return val;
  }

  public List<Double> armorIconThresholds() {
    return armorIconThresholds;
  }

  /** Resolves authoritative NPC / NamedNpc metadata and XML DefaultStatus map strictly read-only. */
  public NpcToughnessSpec resolveNpc(String npcId) {
    String sql = """
        SELECT Id, COALESCE(Rank, 'NORMAL'), COALESCE(CAST(Level AS INTEGER), 1), src_file, NULL AS overlay_id, NULL AS overlay_src, 0 AS prio
          FROM Npc WHERE Id=? AND COALESCE(_parent_type, '')=''
        UNION ALL
        SELECT n.Id, COALESCE(NULLIF(a.Rank, ''), n.Rank, 'NAMED'), COALESCE(CAST(n.Level AS INTEGER), 1), n.src_file, a.Id, a.src_file, 1 AS prio
          FROM NamedNpc a JOIN Npc n ON n.Id=a.BaseNpcId
         WHERE a.Id=? AND COALESCE(n._parent_type, '')=''
        ORDER BY prio LIMIT 1
        """;
    Properties props = new Properties();
    props.setProperty("open_mode", "1"); // SQLITE_OPEN_READONLY
    String baseId = null;
    String rank = "NORMAL";
    int level = 1;
    String baseSrc = null;
    String overlayId = null;
    String overlaySrc = null;

    try (Connection conn = DriverManager.getConnection(readOnlyJdbcUri, props);
         PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setString(1, npcId);
      ps.setString(2, npcId);
      try (ResultSet rs = ps.executeQuery()) {
        if (rs.next()) {
          baseId = rs.getString(1);
          rank = rs.getString(2);
          level = Math.max(1, rs.getInt(3));
          baseSrc = rs.getString(4);
          overlayId = rs.getString(5);
          overlaySrc = rs.getString(6);
        }
      }
    } catch (Exception ex) {
      throw new IllegalStateException("Read-only NPC lookup failed for " + npcId, ex);
    }

    if (baseId == null || baseSrc == null) {
      return null;
    }
    Map<String, String> merged = new LinkedHashMap<>(readNpcStatuses(resolveSafe(baseSrc), baseId));
    if (overlayId != null && overlaySrc != null) {
      merged.putAll(readNpcStatuses(resolveSafe(overlaySrc), overlayId));
    }
    return new NpcToughnessSpec(
        npcId,
        rank,
        level,
        overlaySrc != null ? overlaySrc : baseSrc,
        Collections.unmodifiableMap(merged));
  }

  private Path resolveSafe(String rel) {
    Path resolved = resourceDbRoot.resolve(rel).normalize();
    if (!resolved.startsWith(resourceDbRoot)) {
      throw new IllegalArgumentException("Path escapes Common/Database: " + rel);
    }
    return resolved;
  }

  private static Map<String, String> readNpcStatuses(Path xmlFile, String targetId) {
    if (!Files.isRegularFile(xmlFile)) {
      return Map.of();
    }
    Document doc = parseXml(xmlFile);
    NodeList items = doc.getElementsByTagName("item");
    for (int i = 0; i < items.getLength(); i++) {
      Element item = (Element) items.item(i);
      String type = item.getAttribute("type");
      if (!(type.endsWith("::Npc") || type.endsWith("::NamedNpc"))) {
        continue;
      }
      if (!targetId.equals(attrVal(item, "Id"))) {
        continue;
      }
      Element ds = directChild(item, "DefaultStatus");
      if (ds == null) {
        return Map.of();
      }
      Map<String, String> kv = new LinkedHashMap<>();
      for (Element pair : directChildren(ds, "item")) {
        String k = attrVal(pair, "key");
        String v = attrVal(pair, "value");
        if (!k.isBlank()) {
          kv.put(k, v);
        }
      }
      return kv;
    }
    return Map.of();
  }

  private static Map<Integer, Double> loadLevelGaugeUnits(Path path) {
    Document doc = parseXml(path);
    NodeList list = doc.getElementsByTagName("item");
    Map<Integer, Double> out = new TreeMap<>();
    for (int i = 0; i < list.getLength(); i++) {
      Element row = (Element) list.item(i);
      String k = attrVal(row, "key");
      String v = attrVal(row, "value");
      if (!k.isEmpty() && !v.isEmpty()) {
        out.put(Integer.parseInt(k), Double.parseDouble(v));
      }
    }
    return Collections.unmodifiableMap(out);
  }

  private static List<Double> loadArmorIconThresholds(Path path) {
    Document doc = parseXml(path);
    Element tg = directChild(doc.getDocumentElement(), "ToughnessGaugeInfo");
    List<Double> bounds = new ArrayList<>();
    for (Element row : directChildren(tg, "item")) {
      Element icons = directChild(row, "ArmorIcons");
      for (Element icon : directChildren(icons, "item")) {
        String v = attrVal(icon, "MaxToughnessGaugeValue");
        if (!v.isEmpty()) {
          bounds.add(Double.parseDouble(v));
        }
      }
    }
    return List.copyOf(bounds);
  }

  private static Document parseXml(Path path) {
    try {
      byte[] bytes = Files.readAllBytes(path);
      boolean utf16 = bytes.length >= 2
          && ((bytes[0] == (byte) 0xFF && bytes[1] == (byte) 0xFE)
              || (bytes[0] == (byte) 0xFE && bytes[1] == (byte) 0xFF));
      String text = new String(bytes, utf16 ? StandardCharsets.UTF_16 : StandardCharsets.UTF_8);
      if (!text.isEmpty() && text.charAt(0) == '\uFEFF') {
        text = text.substring(1);
      }
      DocumentBuilderFactory dbf = DocumentBuilderFactory.newInstance();
      dbf.setFeature("http://apache.org/xml/features/disallow-doctype-decl", true);
      dbf.setFeature("http://xml.org/sax/features/external-general-entities", false);
      dbf.setFeature("http://xml.org/sax/features/external-parameter-entities", false);
      dbf.setAttribute(XMLConstants.ACCESS_EXTERNAL_DTD, "");
      dbf.setAttribute(XMLConstants.ACCESS_EXTERNAL_SCHEMA, "");
      dbf.setXIncludeAware(false);
      dbf.setExpandEntityReferences(false);
      return dbf.newDocumentBuilder().parse(new InputSource(new StringReader(text)));
    } catch (Exception ex) {
      throw new IllegalStateException("Failed to parse XML: " + path, ex);
    }
  }

  private static Element directChild(Element parent, String tag) {
    if (parent == null) {
      return null;
    }
    for (var n = parent.getFirstChild(); n != null; n = n.getNextSibling()) {
      if (n instanceof Element e && tag.equals(e.getTagName())) {
        return e;
      }
    }
    return null;
  }

  private static List<Element> directChildren(Element parent, String tag) {
    if (parent == null) {
      return List.of();
    }
    List<Element> list = new ArrayList<>();
    for (var n = parent.getFirstChild(); n != null; n = n.getNextSibling()) {
      if (n instanceof Element e && tag.equals(e.getTagName())) {
        list.add(e);
      }
    }
    return list;
  }

  private static String attrVal(Element parent, String tag) {
    Element c = directChild(parent, tag);
    return c == null ? "" : c.getAttribute("value").strip();
  }
}
