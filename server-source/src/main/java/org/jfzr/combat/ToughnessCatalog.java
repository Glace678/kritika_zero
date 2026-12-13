package org.jfzr.combat;

import java.nio.file.*;
import java.sql.*;
import java.util.*;
import java.util.concurrent.ConcurrentHashMap;
import org.jfzr.data.Database;
import org.w3c.dom.Element;

/** Read-only SDB definitions. UI gauge icons are NOT evidence of combat damage coefficients. */
final class ToughnessCatalog {
  private final Path root;
  private final Map<Integer, Double> units;
  private final Set<String> armorTypes;
  private final Map<String, List<Double>> iconBounds;
  private final Map<Path, Map<String, Map<String, String>>> files = new ConcurrentHashMap<>();
  private final Map<String, Map<String, String>> npcs = new ConcurrentHashMap<>();

  ToughnessCatalog(Path resource) {
    root = resource.toAbsolutePath().normalize().resolve("Common/Database");
    try {
      Map<Integer, Double> levels = new TreeMap<>();
      var table = CombatXml.load(root.resolve("NpcGaugeUnitValueByLevelInfo.xml"));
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

      units = Map.copyOf(levels);
      Set<String> types = new TreeSet<>();
      var armor = CombatXml.load(root.resolve("ArmorGaugeInfo.xml")).getElementsByTagName("Id");
      for (int i = 0; i < armor.getLength(); i++) {
        types.add(((Element) armor.item(i)).getAttribute("value"));
      }

      armorTypes = Set.copyOf(types);
      Map<String, List<Double>> icons = new TreeMap<>();
      var tg =
          CombatXml.child(
              CombatXml.load(root.resolve("ToughnessGaugeInfo.xml")), "ToughnessGaugeInfo");
      for (Element row : CombatXml.children(tg, "item")) {
        List<Double> thresholds = new ArrayList<>();
        for (Element icon : CombatXml.children(CombatXml.child(row, "ArmorIcons"), "item")) {
          thresholds.add(positive(CombatXml.val(icon, "MaxToughnessGaugeValue")));
        }

        if (!thresholds.isEmpty()) {
          icons.put(CombatXml.val(row, "Id"), List.copyOf(thresholds));
        }
      }
      iconBounds = Map.copyOf(icons);
    } catch (Exception ex) {
      throw new IllegalStateException("Invalid toughness SDB", ex);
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
    return npcs.computeIfAbsent(id, key -> loadNpc(db, key));
  }

  private Map<String, String> loadNpc(Database db, String id) {
    String sql =
        """
            SELECT Id,src_file,NULL AS variant,NULL AS overlay,0 AS priority FROM Npc WHERE Id=? AND COALESCE(_parent_type,'')=''
            UNION ALL
            SELECT n.Id,n.src_file,a.Id,a.src_file,1 FROM NamedNpc a JOIN Npc n ON n.Id=a.BaseNpcId
            WHERE a.Id=? AND COALESCE(n._parent_type,'')='' ORDER BY priority LIMIT 1
            """;
    String base = null, source = null, variant = null, variantSource = null;
    try (Connection connection = db.open();
        PreparedStatement statement = connection.prepareStatement(sql)) {
      statement.setString(1, id);
      statement.setString(2, id);
      try (ResultSet rows = statement.executeQuery()) {
        if (rows.next()) {
          base = rows.getString(1);
          source = rows.getString(2);
          variant = rows.getString(3);
          variantSource = rows.getString(4);
        }
      }
    } catch (SQLException ex) {
      throw new IllegalStateException("Cannot read authoritative NPC identity", ex);
    }
    if (base == null || source == null) {
      return Map.of();
    }

    Path path = root.resolve(source).normalize();
    if (!path.startsWith(root)) {
      throw new IllegalArgumentException("NPC path escapes Resource");
    }

    Map<String, String> result =
        new LinkedHashMap<>(
            files
                .computeIfAbsent(path, ToughnessCatalog::readStatuses)
                .getOrDefault(base, Map.of()));
    if (variant != null && variantSource != null) {
      Path overlay = root.resolve(variantSource).normalize();
      if (!overlay.startsWith(root)) {
        throw new IllegalArgumentException("Named NPC path escapes Resource");
      }

      result.putAll(
          files
              .computeIfAbsent(overlay, ToughnessCatalog::readStatuses)
              .getOrDefault(variant, Map.of()));
    }
    return Map.copyOf(result);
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

        Map<String, String> values = new LinkedHashMap<>();
        for (Element pair : CombatXml.children(CombatXml.child(element, "DefaultStatus"), "item")) {
          String val = CombatXml.val(pair, "key"), currentVal = CombatXml.val(pair, "value");
          if (!val.isBlank()) {
            values.put(val, currentVal);
          }
        }
        definitions.put(id, Map.copyOf(values));
      }
      return Map.copyOf(definitions);
    } catch (Exception ex) {
      throw new IllegalStateException("Cannot read NPC default statuses", ex);
    }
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
