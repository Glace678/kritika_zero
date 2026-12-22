/* 【模块职责】按房间的难度和数据库绑定权威韧性定义，仅共享字节一致的韧性和 NPC 静态表。
 * 【上游入口与下游输出】ToughnessEngine.configure 新建房间视图，注册 NPC 时先查本库身份和覆盖表。
 * 【线程模型与不变量】弱键对应当前资源根，值不反向引用数据库；全局锁内不访问文件或数据库。
 * 【安全修改指南（供人类与轻量 AI 阅读）】别共享角色、目标或查询结果。切换库、根或内容后跑 StageGaugeRegression。
 */

package org.jfzr.combat;

import java.nio.file.*;
import java.sql.*;
import java.util.*;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicReference;
import org.jfzr.data.Database;
import org.jfzr.data.StaticSdbTables;
import org.w3c.dom.Element;

/** Read-only SDB definitions. UI gauge icons are NOT evidence of combat damage coefficients. */
final class ToughnessCatalog {
  private record Definition(String digest, Map<String, Map<String, String>> statuses) {}

  /** Three small files form a single generation. Size and modification time do not identify content. */
  private record Source(byte[] levels, byte[] types, byte[] icons) {
    static Source read(Path root) throws java.io.IOException {
      return new Source(
          Files.readAllBytes(root.resolve("NpcGaugeUnitValueByLevelInfo.xml")),
          Files.readAllBytes(root.resolve("ArmorGaugeInfo.xml")),
          Files.readAllBytes(root.resolve("ToughnessGaugeInfo.xml")));
    }

    boolean matches(Source other) {
      return Arrays.equals(levels, other.levels)
          && Arrays.equals(types, other.types)
          && Arrays.equals(icons, other.icons);
    }
  }

  private record Tables(
      Source content,
      Map<Integer, Double> units,
      Set<String> armorTypes,
      Map<String, List<Double>> iconBounds) {}

  private record Shared(
      Path root,
      ConcurrentHashMap<Path, Definition> definitions,
      AtomicReference<Tables> last) {
    Shared(Path root) {
      this(root, new ConcurrentHashMap<>(), new AtomicReference<>());
    }

    Tables current() throws Exception {
      var bytes = Source.read(root);
      var cached = last.get();
      if (cached != null && cached.content().matches(bytes)) {
        return cached;
      }
      // Parse exact bytes outside ACTIVE's lock. Never publish failed or partially parsed rows.
      var parsed = parseTables(bytes);
      last.compareAndSet(cached, parsed);
      return parsed;
    }
  }

  private static final Map<Database, Shared> ACTIVE = new WeakHashMap<>();
  private final Shared shared;
  private final Database owner;
  private final Path root;
  private final Map<Integer, Double> units;
  private final Set<String> armorTypes;
  private final Map<String, List<Double>> iconBounds;
  private final Map<Path, Map<String, Map<String, String>>> files = new ConcurrentHashMap<>();
  private final Map<String, Map<String, String>> npcs = new ConcurrentHashMap<>();

  ToughnessCatalog(Path resource) {
    this(null, resource);
  }

  ToughnessCatalog(Database db, Path resource) {
    owner = db;
    try {
      Path base = resource.toRealPath();
      root = base.resolve("Common/Database").toRealPath();
      if (!root.startsWith(base)) {
        throw new IllegalArgumentException("Toughness definitions escape resource root");
      }
      shared = bind(db, root);
      Tables tables = shared.current();
      units = tables.units();
      armorTypes = tables.armorTypes();
      iconBounds = tables.iconBounds();
    } catch (Exception ex) {
      throw new IllegalStateException("Invalid toughness SDB", ex);
    }
  }

  private static Tables parseTables(Source source) throws Exception {
    Map<Integer, Double> levels = new TreeMap<>();
    var table = CombatXml.parseBytes(source.levels());
    var list = table.getElementsByTagName("item");
    for (int i = 0; i < list.getLength(); i++) {
      Element row = (Element) list.item(i);
      String key = CombatXml.val(row, "key"), value = CombatXml.val(row, "value");
      if (!key.isEmpty() && !value.isEmpty()) {
        levels.put(Integer.parseInt(key), positive(value));
      }
    }
    if (levels.isEmpty()) {
      throw new IllegalArgumentException("No NPC gauge unit levels");
    }

    Set<String> types = new TreeSet<>();
    var armor = CombatXml.parseBytes(source.types()).getElementsByTagName("Id");
    for (int i = 0; i < armor.getLength(); i++) {
      types.add(((Element) armor.item(i)).getAttribute("value"));
    }

    Map<String, List<Double>> icons = new TreeMap<>();
    var tg =
        CombatXml.child(
            CombatXml.parseBytes(source.icons()), "ToughnessGaugeInfo");
    for (Element row : CombatXml.children(tg, "item")) {
      List<Double> thresholds = new ArrayList<>();
      for (Element icon : CombatXml.children(CombatXml.child(row, "ArmorIcons"), "item")) {
        thresholds.add(positive(CombatXml.val(icon, "MaxToughnessGaugeValue")));
      }

      if (!thresholds.isEmpty()) {
        icons.put(CombatXml.val(row, "Id"), List.copyOf(thresholds));
      }
    }
    return new Tables(source, Map.copyOf(levels), Set.copyOf(types), Map.copyOf(icons));
  }

  private static Shared bind(Database db, Path root) {
    if (db == null) {
      return new Shared(root);
    }
    synchronized (ACTIVE) {
      Shared current = ACTIVE.get(db);
      if (current == null || !current.root().equals(root)) {
        current = new Shared(root);
        ACTIVE.put(db, current);
      }
      return current;
    }
  }

  boolean hasUnit(int level) {
    return units.containsKey(level);
  }

  int unitCount() {
    return units.size();
  }

  int armorCount() {
    return armorTypes.size();
  }

  int gaugeCount() {
    return iconBounds.size();
  }

  double unit(int level) {
    Double unit = units.get(level);
    if (unit == null) {
      throw new IllegalArgumentException("Missing native NPC gauge level " + level);
    }

    return unit;
  }

  Map<String, String> npc(Database db, String id) {
    if (owner == null) {
      return loadNpc(db, id);
    }
    if (db != owner) {
      throw new IllegalArgumentException("Toughness catalog belongs to another database");
    }
    return npcs.computeIfAbsent(id, key -> loadNpc(db, key));
  }

  private record NpcOrigin(String base, String source, String variant, String variantSource) {}

  private static final String BASE_ORIGIN = """
      SELECT Id,src_file,NULL,NULL FROM Npc WHERE Id=? AND COALESCE(_parent_type,'')='' LIMIT 1
      """;
  private static final String NAMED_ORIGIN = """
      SELECT n.Id,n.src_file,a.Id,a.src_file FROM NamedNpc a JOIN Npc n ON n.Id=a.BaseNpcId
      WHERE a.Id=? AND COALESCE(n._parent_type,'')='' LIMIT 1
      """;

  private static NpcOrigin origin(Connection connection, String sql, String id) throws SQLException {
    try (var query = connection.prepareStatement(sql)) {
      query.setString(1, id);
      try (var row = query.executeQuery()) {
        if (!row.next()) {
          return null;
        }
        return new NpcOrigin(row.getString(1), row.getString(2), row.getString(3), row.getString(4));
      }
    }
  }

  private static NpcOrigin origin(Database db, String id) {
    try (var connection = db.open()) {
      var base = origin(connection, BASE_ORIGIN, id);
      if (base != null || !StaticSdbTables.contains(connection, "NamedNpc")) {
        return base;
      }
      return origin(connection, NAMED_ORIGIN, id);
    } catch (SQLException ex) {
      throw new IllegalStateException("Cannot read authoritative NPC identity", ex);
    }
  }

  private Map<String, String> loadNpc(Database db, String id) {
    var record = origin(db, id);
    if (record == null || record.source() == null) {
      return Map.of();
    }

    Path path = root.resolve(record.source()).normalize();
    if (!path.startsWith(root)) {
      throw new IllegalArgumentException("NPC path escapes Resource");
    }

    Map<String, String> result =
        new LinkedHashMap<>(
            files
                .computeIfAbsent(path, this::verifiedStatuses)
                .getOrDefault(record.base(), Map.of()));
    if (record.variant() != null && record.variantSource() != null) {
      Path overlay = root.resolve(record.variantSource()).normalize();
      if (!overlay.startsWith(root)) {
        throw new IllegalArgumentException("Named NPC path escapes Resource");
      }

      result.putAll(
          files
              .computeIfAbsent(overlay, this::verifiedStatuses)
              .getOrDefault(record.variant(), Map.of()));
    }
    return Map.copyOf(result);
  }

  private Map<String, Map<String, String>> verifiedStatuses(Path path) {
    try {
      Path source = path.toRealPath();
      if (!source.startsWith(root)) {
        throw new IllegalArgumentException("Resolved NPC definition escapes resource root");
      }
      // 每房每文件只核对一次内容；即使替换后保持了原大小、时间戳，也不复用旧版。
      String stamp = digest(source);
      var prior = shared.definitions().get(source);
      if (prior != null && stamp.equals(prior.digest())) {
        return prior.statuses();
      }
      return shared.definitions().compute(source, (file, old) -> refresh(file, stamp, old)).statuses();
    } catch (java.io.IOException ex) {
      throw new IllegalStateException("Cannot resolve NPC definition", ex);
    }
  }

  private static Definition refresh(Path source, String stamp, Definition previous) {
    if (previous != null && stamp.equals(previous.digest())) {
      return previous;
    }
    var statuses = readStatuses(source);
    if (!stamp.equals(digest(source))) {
      throw new IllegalStateException("NPC definition changed during parse");
    }
    return new Definition(stamp, statuses);
  }

  private static String digest(Path source) {
    try (var stream = Files.newInputStream(source)) {
      var hash = java.security.MessageDigest.getInstance("SHA-256");
      byte[] block = new byte[16 * 1024];
      for (int size = stream.read(block); size != -1; size = stream.read(block)) {
        hash.update(block, 0, size);
      }
      return HexFormat.of().formatHex(hash.digest());
    } catch (java.io.IOException | java.security.NoSuchAlgorithmException ex) {
      throw new IllegalStateException("Cannot verify NPC definition", ex);
    }
  }

  private static Map<String, Map<String, String>> readStatuses(Path path) {
    try {
      Map<String, Map<String, String>> definitions = new HashMap<>();
      var nodes = CombatXml.load(path).getElementsByTagName("item");
      for (int i = 0; i < nodes.getLength(); i++) {
        Element element = (Element) nodes.item(i);
        String id = CombatXml.val(element, "Id");
        if (id.isEmpty()
            || !(element.getAttribute("type").endsWith("::Npc")
                || element.getAttribute("type").endsWith("::NamedNpc"))) {
          continue;
        }

        definitions.put(id, defaultStatuses(element));
      }
      return Map.copyOf(definitions);
    } catch (Exception ex) {
      throw new IllegalStateException("Cannot read NPC default statuses", ex);
    }
  }

  private static Map<String, String> defaultStatuses(Element element) {
    Map<String, String> values = new LinkedHashMap<>();
    for (Element pair : CombatXml.children(CombatXml.child(element, "DefaultStatus"), "item")) {
      String key = CombatXml.val(pair, "key");
      if (!key.isBlank()) {
        values.put(key, CombatXml.val(pair, "value"));
      }
    }
    return Map.copyOf(values);
  }

  static double number(Map<String, String> values, String key, double fallback) {
    String raw = values.get(key);
    if (raw == null || raw.isBlank()) {
      return fallback;
    }

    double v = Double.parseDouble(raw);
    if (!Double.isFinite(v)) {
      throw new IllegalArgumentException("Non-finite NPC value " + key);
    }

    return v;
  }

  private static double positive(String raw) {
    double v = Double.parseDouble(raw);
    if (!Double.isFinite(v) || v <= 0) {
      throw new IllegalArgumentException("Invalid native gauge value");
    }

    return v;
  }
}
