// 【模块职责】只读解析 SQLite 规则表（IntrusionInfo/EventIntrusion/SectorSpecificEventInfo/ItemInfo）与 Stage XML 彩蛋规则。
// 【上游入口与下游输出】L016StageEasterEggCatalog.load 委托本类执行一次性加载；输出各分类不可变规则列表与来源统计。
// 【线程模型与不变量】无共享可变状态，每次加载使用局部集合；严禁写库，XML 解析复用 L016LenientXmlReader 防护 XXE。
// 【安全修改指南（供人类与轻量 AI 阅读）】调整表列映射或 XML 转换后运行 L016SecretRoomEngineTest 核对真值加载断言。

package org.jfzr.expansion.l016;

import static org.jfzr.expansion.l016.L016EasterEggDropLoader.firstColumn;
import static org.jfzr.expansion.l016.L016EasterEggDropLoader.loadExternalDropMap;
import static org.jfzr.expansion.l016.L016EasterEggDropLoader.loadItemDurabilities;
import static org.jfzr.expansion.l016.L016EasterEggDropLoader.optionalSelect;
import static org.jfzr.expansion.l016.L016EasterEggDropLoader.quote;
import static org.jfzr.expansion.l016.L016EasterEggDropLoader.readTableColumns;
import static org.jfzr.expansion.l016.L016EasterEggDropLoader.safeString;
import static org.jfzr.expansion.l016.L016EasterEggDropLoader.tableExistsSafe;
import static org.jfzr.expansion.l016.L016EasterEggDropLoader.trimOrNull;

import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.attribute.BasicFileAttributes;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import org.jfzr.expansion.l016.L016LocationEventSpec.SectorKey;
import org.jfzr.expansion.l016.L016LocationEventSpec.ZoneRule;
import org.jfzr.expansion.l016.L016StageEasterEggCatalog.ChestRule;
import org.jfzr.expansion.l016.L016StageEasterEggCatalog.IntrusionRule;
import org.jfzr.expansion.l016.L016StageEasterEggCatalog.LootEntry;
import org.jfzr.expansion.l016.L016StageEasterEggCatalog.PressurePlateRule;
import org.jfzr.expansion.l016.L016StageEasterEggCatalog.Rect2D;
import org.jfzr.expansion.l016.L016StageEasterEggCatalog.StatueGateRule;
import org.jfzr.physics.SweptColliderCCD;
import org.jfzr.physics.Vec;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/** Package-private read-only loader for L016 easter egg rules from SQLite and Stage XML. */
final class L016EasterEggDataLoader {
  private static final Logger log = LoggerFactory.getLogger(L016EasterEggDataLoader.class);
  private static final int INTRUSION_SERIAL_BASE = 92_100;
  private static final int PLATE_GATE_ID_BASE = 41_000;

  record LoadedData(
      List<PressurePlateRule> pressurePlates,
      List<StatueGateRule> statueGates,
      List<IntrusionRule> intrusions,
      List<ChestRule> chests,
      boolean loadedFromDatabase,
      boolean loadedFromXml,
      Set<String> loadedCategories) {}

  private L016EasterEggDataLoader() {}

  static LoadedData loadAll(Connection conn, Path resourceRoot) {
    List<PressurePlateRule> plates = new ArrayList<>();
    List<StatueGateRule> statues = new ArrayList<>();
    List<IntrusionRule> intrusions = new ArrayList<>();
    List<ChestRule> chests = new ArrayList<>();
    Set<String> plateKeys = new HashSet<>();
    Set<String> intrusionKeys = new HashSet<>();
    boolean dbLoaded = false;
    boolean xmlLoaded = false;

    if (conn != null) {
      dbLoaded = loadFromSqlite(conn, plates, intrusions, plateKeys, intrusionKeys);
    }
    if (resourceRoot != null) {
      xmlLoaded = loadFromStageXml(resourceRoot, plates, plateKeys);
    }
    Set<String> categories = buildCategories(plates, statues, intrusions, chests);
    return new LoadedData(
        List.copyOf(plates),
        List.copyOf(statues),
        List.copyOf(intrusions),
        List.copyOf(chests),
        dbLoaded,
        xmlLoaded,
        Set.copyOf(categories));
  }

  private static boolean loadFromSqlite(
      Connection conn,
      List<PressurePlateRule> plates,
      List<IntrusionRule> intrusions,
      Set<String> plateKeys,
      Set<String> intrusionKeys) {
    int beforeCount = plates.size() + intrusions.size();
    Map<String, Float> durabilities = loadItemDurabilities(conn);
    Map<String, List<LootEntry>> tableDrops = loadExternalDropMap(conn, durabilities);
    int serialCursor = INTRUSION_SERIAL_BASE;
    serialCursor =
        loadIntrusionTable(
            conn, "IntrusionInfo", durabilities, tableDrops, serialCursor, intrusions, intrusionKeys);
    loadIntrusionTable(
        conn, "EventIntrusion", durabilities, tableDrops, serialCursor, intrusions, intrusionKeys);
    loadSectorEventsFromSqlite(conn, plates, plateKeys);
    return (plates.size() + intrusions.size()) > beforeCount;
  }

  private static boolean loadFromStageXml(
      Path resourceRoot, List<PressurePlateRule> plates, Set<String> plateKeys) {
    Path stageDir = resourceRoot.toAbsolutePath().normalize().resolve("Common/Database/Stage");
    if (!Files.isDirectory(stageDir, LinkOption.NOFOLLOW_LINKS)) {
      return false;
    }
    Map<SectorKey, Map<String, L016LocationEventSpec>> parsed = new LinkedHashMap<>();
    try (var walk = Files.find(stageDir, Integer.MAX_VALUE, L016EasterEggDataLoader::isStageXml)) {
      for (Path file : walk.sorted().toList()) {
        parseXmlSafely(file, parsed);
      }
    } catch (Exception ex) {
      log.warn("[l016] Failed to scan Stage XML directory {}: {}", stageDir, ex.getMessage());
      return false;
    }
    int added = appendLocationEventsAsPlates(parsed, plates, plateKeys);
    return added > 0;
  }

  private static void parseXmlSafely(
      Path file, Map<SectorKey, Map<String, L016LocationEventSpec>> out) {
    try {
      byte[] bytes = Files.readAllBytes(file);
      L016LenientXmlReader.parseStageXmlInto(file.getFileName().toString(), bytes, out);
    } catch (Exception ex) {
      log.debug("[l016] Skipped unreadable Stage XML {}: {}", file.getFileName(), ex.getMessage());
    }
  }

  private static boolean isStageXml(Path path, BasicFileAttributes attrs) {
    if (attrs.isSymbolicLink() || attrs.isDirectory()) {
      return false;
    }
    return path.getFileName().toString().toLowerCase(Locale.ROOT).endsWith(".xml");
  }

  private static void loadSectorEventsFromSqlite(
      Connection conn, List<PressurePlateRule> plates, Set<String> plateKeys) {
    if (!tableExistsSafe(conn, "SectorSpecificEventInfo")) {
      return;
    }
    Map<String, String> cols = readTableColumns(conn, "SectorSpecificEventInfo");
    if (hasParentJoinSchema(conn, cols)) {
      loadHierarchicalSectorEvents(conn, plates, plateKeys);
      return;
    }
    loadFlatSectorEvents(conn, cols, plates, plateKeys);
  }

  private static boolean hasParentJoinSchema(Connection conn, Map<String, String> cols) {
    return cols.containsKey("_parent_table")
        && cols.containsKey("_parent_row_id")
        && tableExistsSafe(conn, "Sector")
        && tableExistsSafe(conn, "StageInfo");
  }

  private static void loadHierarchicalSectorEvents(
      Connection conn, List<PressurePlateRule> plates, Set<String> plateKeys) {
    Map<SectorKey, Map<String, L016LocationEventSpec>> parsed = new LinkedHashMap<>();
    try {
      L016LenientXmlReader.readSqliteInto(conn, parsed);
    } catch (SQLException ex) {
      log.warn("[l016] Failed to read SectorSpecificEventInfo hierarchy: {}", ex.getMessage());
      return;
    }
    appendLocationEventsAsPlates(parsed, plates, plateKeys);
  }

  private static void loadFlatSectorEvents(
      Connection conn,
      Map<String, String> cols,
      List<PressurePlateRule> plates,
      Set<String> plateKeys) {
    String idCol = firstColumn(cols, "id", "eventid", "event_id");
    String stageCol = firstColumn(cols, "stageid", "stage_id");
    String sectorCol = firstColumn(cols, "sectorid", "sector_id");
    if (idCol == null || stageCol == null || sectorCol == null) {
      return;
    }
    String posCol = firstColumn(cols, "position", "pos");
    String rangeCol = firstColumn(cols, "range", "trigger_range");
    String gateCol = firstColumn(cols, "warpgateid", "warp_gate_id", "gate_id");
    String sql =
        "SELECT "
            + quote(idCol) + ", " + quote(stageCol) + ", " + quote(sectorCol)
            + optionalSelect(posCol, "''")
            + optionalSelect(rangeCol, "''")
            + optionalSelect(gateCol, "0")
            + " FROM SectorSpecificEventInfo";
    try (PreparedStatement ps = conn.prepareStatement(sql);
        ResultSet rs = ps.executeQuery()) {
      while (rs.next()) {
        addFlatPlateRow(rs, plates, plateKeys);
      }
    } catch (SQLException ex) {
      log.warn("[l016] Failed to query flat SectorSpecificEventInfo: {}", ex.getMessage());
    }
  }

  private static void addFlatPlateRow(
      ResultSet rs, List<PressurePlateRule> plates, Set<String> plateKeys) throws SQLException {
    String eventId = trimOrNull(rs.getString(1));
    String stageId = trimOrNull(rs.getString(2));
    String sectorId = trimOrNull(rs.getString(3));
    if (eventId == null || stageId == null || sectorId == null) {
      return;
    }
    String dedupKey = stageId + "|" + sectorId + "|" + eventId;
    if (!plateKeys.add(dedupKey)) {
      return;
    }
    double[] pos = parsePair(rs.getString(4));
    double[] range = parsePair(rs.getString(5));
    int gateId = rs.getInt(6);
    if (gateId <= 0) {
      gateId = derivePlateGateId(stageId, sectorId, eventId);
    }
    Rect2D rect = buildRect(pos, range);
    plates.add(new PressurePlateRule(stageId, sectorId, eventId, rect, gateId, buildDoorBox(gateId, rect)));
  }

  private static int appendLocationEventsAsPlates(
      Map<SectorKey, Map<String, L016LocationEventSpec>> parsed,
      List<PressurePlateRule> plates,
      Set<String> plateKeys) {
    int added = 0;
    for (var entry : parsed.entrySet()) {
      SectorKey key = entry.getKey();
      for (L016LocationEventSpec spec : entry.getValue().values()) {
        String dedupKey = key.stageId() + "|" + key.sectorId() + "|" + spec.eventId();
        if (!plateKeys.add(dedupKey)) {
          continue;
        }
        Rect2D rect = rectFromZones(spec.zones());
        int gateId = derivePlateGateId(key.stageId(), key.sectorId(), spec.eventId());
        plates.add(
            new PressurePlateRule(
                key.stageId(),
                key.sectorId(),
                spec.eventId(),
                rect,
                gateId,
                buildDoorBox(gateId, rect)));
        added++;
      }
    }
    return added;
  }

  private static int loadIntrusionTable(
      Connection conn,
      String tableName,
      Map<String, Float> durabilities,
      Map<String, List<LootEntry>> tableDrops,
      int serialStart,
      List<IntrusionRule> out,
      Set<String> seenKeys) {
    if (!tableExistsSafe(conn, tableName)) {
      return serialStart;
    }
    Map<String, String> cols = readTableColumns(conn, tableName);
    String idCol = firstColumn(cols, "id", "intrusionid", "intrusion_id", "eventid", "event_id");
    String stageCol = firstColumn(cols, "stageid", "stage_id", "stage");
    String npcCol = firstColumn(cols, "npcid", "npc_id", "monsternpcid", "monster_npc_id");
    if (idCol == null || stageCol == null || npcCol == null) {
      return serialStart;
    }
    String sql = buildIntrusionSelectSql(tableName, cols, idCol, stageCol, npcCol);
    int serialCursor = serialStart;
    try (PreparedStatement ps = conn.prepareStatement(sql);
        ResultSet rs = ps.executeQuery()) {
      while (rs.next()) {
        IntrusionRule rule =
            parseIntrusionRow(rs, durabilities, tableDrops, serialCursor, seenKeys);
        if (rule != null) {
          out.add(rule);
          serialCursor++;
        }
      }
    } catch (SQLException ex) {
      log.warn("[l016] Failed to load {}: {}", tableName, ex.getMessage());
    }
    return serialCursor;
  }

  private static String buildIntrusionSelectSql(
      String tableName,
      Map<String, String> cols,
      String idCol,
      String stageCol,
      String npcCol) {
    String sectorCol = firstColumn(cols, "sectorid", "sector_id", "sector");
    String xCol = firstColumn(cols, "spawnx", "spawn_x", "posx", "pos_x", "x");
    String zCol = firstColumn(cols, "spawnz", "spawn_z", "posz", "pos_z", "z");
    String hpCol = firstColumn(cols, "maxhp", "max_hp", "hp");
    String lvCol = firstColumn(cols, "level", "lv");
    String itemCol = firstColumn(cols, "dropitemid", "drop_item_id", "itemid", "item_id");
    String countCol = firstColumn(cols, "dropcount", "drop_count", "quantity", "count");
    String goldCol = firstColumn(cols, "dropgold", "drop_gold", "gold");
    String gradeCol = firstColumn(cols, "dropgrade", "drop_grade", "grade");
    String enhCol = firstColumn(cols, "enhancelevel", "enhance_level");
    String rankCol = firstColumn(cols, "npcrank", "npc_rank", "rank");
    return "SELECT "
        + quote(idCol) + ", " + quote(stageCol) + ", " + quote(npcCol)
        + optionalSelect(sectorCol, "''")
        + optionalSelect(xCol, "0.0")
        + optionalSelect(zCol, "0.0")
        + optionalSelect(hpCol, "10000")
        + optionalSelect(lvCol, "1")
        + optionalSelect(itemCol, "''")
        + optionalSelect(countCol, "0")
        + optionalSelect(goldCol, "0")
        + optionalSelect(gradeCol, "'COMMON'")
        + optionalSelect(enhCol, "0")
        + optionalSelect(rankCol, "1")
        + " FROM " + quote(tableName);
  }

  private static IntrusionRule parseIntrusionRow(
      ResultSet rs,
      Map<String, Float> durabilities,
      Map<String, List<LootEntry>> tableDrops,
      int serial,
      Set<String> seenKeys)
      throws SQLException {
    String id = trimOrNull(rs.getString(1));
    String stageId = trimOrNull(rs.getString(2));
    String npcId = trimOrNull(rs.getString(3));
    if (id == null || stageId == null || npcId == null) {
      return null;
    }
    if (!seenKeys.add(stageId + "|" + id)) {
      return null;
    }
    String sectorId = safeString(rs.getString(4));
    float spawnX = rs.getFloat(5);
    float spawnZ = rs.getFloat(6);
    long maxHp = Math.max(1L, rs.getLong(7));
    int level = Math.max(1, rs.getInt(8));
    List<LootEntry> drops = resolveIntrusionDrops(rs, id, npcId, durabilities, tableDrops);
    return new IntrusionRule(
        stageId, sectorId, id, npcId, serial, spawnX, spawnZ, maxHp, level, List.copyOf(drops));
  }

  private static List<LootEntry> resolveIntrusionDrops(
      ResultSet rs,
      String intrusionId,
      String npcId,
      Map<String, Float> durabilities,
      Map<String, List<LootEntry>> tableDrops)
      throws SQLException {
    List<LootEntry> drops = new ArrayList<>();
    String itemId = trimOrNull(rs.getString(9));
    int count = rs.getInt(10);
    long gold = rs.getLong(11);
    String grade = safeString(rs.getString(12));
    if (grade.isEmpty()) {
      grade = "COMMON";
    }
    int enhance = Math.max(0, rs.getInt(13));
    int rank = Math.max(1, rs.getInt(14));
    if (itemId != null && (count > 0 || gold > 0L)) {
      float dur = durabilities.getOrDefault(itemId, 0.0F);
      drops.add(new LootEntry(itemId, Math.max(1, count), Math.max(0L, gold), grade, enhance, rank, dur));
    } else if (gold > 0L) {
      drops.add(new LootEntry("Gold", 1, gold, grade, 0, rank, 0.0F));
    }
    List<LootEntry> linkedById = tableDrops.get(intrusionId);
    if (linkedById != null) {
      drops.addAll(linkedById);
    }
    List<LootEntry> linkedByNpc = tableDrops.get(npcId);
    if (linkedByNpc != null) {
      drops.addAll(linkedByNpc);
    }
    return drops;
  }

  private static Set<String> buildCategories(
      List<PressurePlateRule> plates, List<StatueGateRule> statues,
      List<IntrusionRule> intrusions, List<ChestRule> chests) {
    Set<String> cats = new LinkedHashSet<>();
    if (!plates.isEmpty()) { cats.add("PRESSURE_PLATES"); }
    if (!statues.isEmpty()) { cats.add("STATUE_GATES"); }
    if (!intrusions.isEmpty()) { cats.add("INTRUSIONS"); }
    if (!chests.isEmpty()) { cats.add("CHESTS"); }
    return cats;
  }

  private static Rect2D rectFromZones(List<ZoneRule> zones) {
    if (zones == null || zones.isEmpty()) {
      return new Rect2D(0.0F, 0.0F, 0.0F, 0.0F);
    }
    ZoneRule first = zones.get(0);
    float hx = (float) (first.rangeX() / 2.0);
    float hz = (float) (first.rangeZ() / 2.0);
    return new Rect2D((float) first.centerX() - hx, (float) first.centerZ() - hz,
        (float) first.centerX() + hx, (float) first.centerZ() + hz);
  }

  private static Rect2D buildRect(double[] pos, double[] range) {
    double cx = pos == null ? 0.0 : pos[0];
    double cz = pos == null ? 0.0 : pos[1];
    double hx = range == null ? 5.0 : Math.max(0.5, range[0] / 2.0);
    double hz = range == null ? 5.0 : Math.max(0.5, range[1] / 2.0);
    return new Rect2D((float) (cx - hx), (float) (cz - hz), (float) (cx + hx), (float) (cz + hz));
  }

  private static SweptColliderCCD.Box buildDoorBox(int gateId, Rect2D rect) {
    return new SweptColliderCCD.Box(gateId,
        new Vec(rect.maxX() + 10.0, -10.0, rect.minZ()),
        new Vec(rect.maxX() + 20.0, 200.0, rect.maxZ()));
  }

  private static int derivePlateGateId(String stageId, String sectorId, String eventId) {
    int hash = (stageId + "|" + sectorId + "|" + eventId).hashCode() & 0x7FFF;
    return PLATE_GATE_ID_BASE + hash;
  }

  private static double[] parsePair(String raw) {
    if (raw == null || raw.isBlank()) {
      return null;
    }
    String text = raw.strip();
    if (text.startsWith("(") && text.endsWith(")")) {
      text = text.substring(1, text.length() - 1);
    }
    String[] parts = text.split(",");
    if (parts.length < 2) {
      return null;
    }
    try {
      double a = Double.parseDouble(parts[0].strip());
      double b = Double.parseDouble(parts[1].strip());
      return (Double.isFinite(a) && Double.isFinite(b)) ? new double[] {a, b} : null;
    } catch (NumberFormatException ex) {
      return null;
    }
  }
}
