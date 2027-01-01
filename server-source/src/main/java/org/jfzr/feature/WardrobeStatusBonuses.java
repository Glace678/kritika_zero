// 【模块职责】从已穿戴装备与满足门槛的套装部位汇总属性。
// 【上游入口与下游输出】Phase3Gear 提供同一人物快照及连接，返回不可变数值映射。
// 【线程模型与不变量】仅在调用内汇总，不写入背包、装备、角色基础数值。
// 【安全修改指南（供人类与轻量 AI 阅读）】核对外观栏不加成、有效部位去重、套装阈值与原始数值。

package org.jfzr.feature;

import static org.jfzr.feature.Phase3Gear.part;

import java.sql.Connection;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.TreeMap;
import java.util.TreeSet;
import org.jfzr.data.Database;
import org.jfzr.feature.Phase3Gear.Worn;

public final class WardrobeStatusBonuses {
  private WardrobeStatusBonuses() {}

  public record SetBonusDetail(
      String setId,
      int matchedPieces,
      Set<String> matchedParts,
      int minEquippedCount,
      String statId,
      double value) {
    public SetBonusDetail {
      matchedParts = Set.copyOf(new TreeSet<>(matchedParts));
    }
  }

  public record BonusBreakdown(
      Map<String, Double> itemBonuses,
      Map<String, Double> setBonuses,
      List<SetBonusDetail> setDetails,
      Map<String, Double> totalBonuses,
      int skippedLookCount) {
    public BonusBreakdown {
      itemBonuses = Map.copyOf(new TreeMap<>(itemBonuses));
      setBonuses = Map.copyOf(new TreeMap<>(setBonuses));
      setDetails = List.copyOf(setDetails);
      totalBonuses = Map.copyOf(new TreeMap<>(totalBonuses));
    }
  }

  private static void applyAvatarSetRows(
      java.sql.PreparedStatement findEquipmentSetInfo,
      String setId,
      Set<String> parts,
      Map<String, Double> setStats,
      List<SetBonusDetail> details)
      throws SQLException {
    try (var rows = findEquipmentSetInfo.executeQuery()) {
      while (rows.next()) {
        var eligible = eligibleParts(parts, rows.getString(5));
        int minCount = rows.getInt(1);
        String statId = rows.getString(2);
        String increaseType = rows.getString(3);
        double value = rows.getDouble(4);
        if (minCount > 0
            && eligible.size() >= minCount
            && statId != null
            && !statId.isBlank()
            && "ADD".equals(increaseType)
            && Double.isFinite(value)) {
          setStats.merge(statId, value, Double::sum);
          details.add(new SetBonusDetail(setId, eligible.size(), eligible, minCount, statId, value));
        }
      }
    }
  }

  private static Set<String> eligibleParts(Set<String> wornParts, String allowedRaw) {
    var eligible = new TreeSet<>(wornParts);
    if (allowedRaw == null || allowedRaw.isBlank()) {
      return eligible;
    }
    var allowed = new LinkedHashSet<String>();
    for (String token : allowedRaw.split("\\|")) {
      if (!token.isBlank()) {
        allowed.add(token.trim());
      }
    }
    eligible.retainAll(allowed);
    return eligible;
  }

  private static void applyAvatarSetBonuses(
      Connection connection,
      Map<String, Set<String>> counts,
      Map<String, Double> setStats,
      List<SetBonusDetail> details)
      throws SQLException {
    if (counts.isEmpty()) {
      return;
    }
    var sortedSets = new TreeMap<>(counts);
    try (var findEquipmentSetInfo =
        connection.prepareStatement(
            "SELECT e.MinEquipedCount,s.Id,s.IncreaseType,s.Value,t.EquipParts FROM"
                + " EquipmentSetInfo t JOIN EquipEffectInfo e ON"
                + " e._parent_table='EquipmentSetInfo' AND e._parent_row_id=CAST(t.row_id AS"
                + " TEXT) JOIN IncreaseStatus s ON s._parent_table='EquipEffectInfo' AND"
                + " s._parent_row_id=CAST(e.row_id AS TEXT) WHERE t.Id=? AND"
                + " t.src_file='Item/EquipmentSetAvatarInfo_CN.xml' ORDER BY"
                + " e.row_id,s.row_id")) {
      for (var ce : sortedSets.entrySet()) {
        findEquipmentSetInfo.setString(1, ce.getKey());
        applyAvatarSetRows(findEquipmentSetInfo, ce.getKey(), ce.getValue(), setStats, details);
      }
    }
  }

  private static void mergeWornStatus(Worn worn, Map<String, Double> stats) throws SQLException {
    if (worn.keys() == null || worn.keys().isBlank()) {
      return;
    }
    String[] keys = worn.keys().split("\\|");
    String[] values = Objects.toString(worn.values(), "").split("\\|");
    if (keys.length != values.length) {
      throw new SQLException("Invalid worn status map");
    }
    for (int index = 0; index < keys.length; index++) {
      double value = Double.parseDouble(values[index]);
      if (!Double.isFinite(value)) {
        throw new SQLException("Nonfinite status");
      }
      stats.merge(keys[index], value, Double::sum);
    }
  }

  record InventorySchema(boolean exists, boolean hasExpireTime) {}

  private static List<Long> collectBonusInstanceIds(List<Worn> wear) {
    var ids = new LinkedHashSet<Long>();
    for (var worn : wear) {
      if (worn != null && (worn.tab() == 1 || worn.tab() == 3) && worn.instance() > 0) {
        ids.add(worn.instance());
      }
    }
    return List.copyOf(ids);
  }

  static InventorySchema inspectInventorySchema(Connection connection) throws SQLException {
    boolean exists = false;
    boolean hasExpireTime = false;
    try (var statement = connection.prepareStatement("PRAGMA table_info(character_inventory)");
        var rows = statement.executeQuery()) {
      while (rows.next()) {
        exists = true;
        if ("expire_time".equalsIgnoreCase(rows.getString("name"))) {
          hasExpireTime = true;
        }
      }
    }
    return new InventorySchema(exists, hasExpireTime);
  }

  static String activeExpireCondition(Connection connection, String tableAlias)
      throws SQLException {
    return activeExpireCondition(inspectInventorySchema(connection).hasExpireTime(), tableAlias);
  }

  static String activeExpireCondition(boolean hasExpireTime, String tableAlias) {
    if (!hasExpireTime) {
      return "";
    }
    String column =
        tableAlias == null || tableAlias.isBlank() ? "expire_time" : tableAlias + ".expire_time";
    String trimmed =
        "trim(coalesce(" + column + ",''), ' ' || char(9) || char(10) || char(13))";
    return " AND (CASE"
        + " WHEN " + trimmed + "='' THEN 1"
        + " WHEN " + trimmed + " GLOB '-[0-9]*'"
        + " AND substr(" + trimmed + ", 2) NOT GLOB '*[^0-9]*' THEN 1"
        + " WHEN " + trimmed + " GLOB '[0-9]*'"
        + " AND " + trimmed + " NOT GLOB '*[^0-9]*' THEN"
        + " CASE"
        + " WHEN CAST(" + trimmed + " AS INTEGER) <= 0 THEN 1"
        + " WHEN CAST(" + trimmed + " AS INTEGER) >= 100000000000"
        + " THEN julianday(CAST(" + trimmed + " AS REAL) / 1000.0, 'unixepoch') > julianday('now')"
        + " ELSE julianday(CAST(" + trimmed + " AS REAL), 'unixepoch') > julianday('now')"
        + " END"
        + " ELSE julianday(" + trimmed + ") > julianday('now')"
        + " END = 1)";
  }

  private static Set<Long> queryActiveInstances(
      Connection connection, List<Long> ids, boolean hasExpireTime) throws SQLException {
    String placeholders = String.join(",", Collections.nCopies(ids.size(), "?"));
    String expireClause = activeExpireCondition(hasExpireTime, "");
    String sql =
        "SELECT id FROM character_inventory WHERE equipped=1"
            + expireClause
            + " AND id IN ("
            + placeholders
            + ")";
    var active = new HashSet<Long>(ids.size());
    try (var statement = connection.prepareStatement(sql)) {
      for (int index = 0; index < ids.size(); index++) {
        statement.setLong(index + 1, ids.get(index));
      }
      try (var rows = statement.executeQuery()) {
        while (rows.next()) {
          active.add(rows.getLong(1));
        }
      }
    }
    return active;
  }

  private static Set<Long> loadActiveWornInstances(Connection connection, List<Worn> wear)
      throws SQLException {
    if (connection == null) {
      return null;
    }
    var ids = collectBonusInstanceIds(wear);
    if (ids.isEmpty()) {
      return null;
    }
    var schema = inspectInventorySchema(connection);
    if (!schema.exists()) {
      return null;
    }
    return queryActiveInstances(connection, ids, schema.hasExpireTime());
  }

  private static boolean isInactiveInstance(Worn worn, Set<Long> activeInstances) {
    return activeInstances != null
        && worn.instance() > 0
        && !activeInstances.contains(worn.instance());
  }

  public static BonusBreakdown breakdown(Connection connection, List<Worn> wear)
      throws SQLException {
    if (wear == null || wear.isEmpty()) {
      return new BonusBreakdown(Map.of(), Map.of(), List.of(), Map.of(), 0);
    }
    var activeInstances = loadActiveWornInstances(connection, wear);
    var itemStats = new TreeMap<String, Double>();
    var setStats = new TreeMap<String, Double>();
    var details = new ArrayList<SetBonusDetail>();
    var counts = new HashMap<String, Set<String>>();
    var seenSlots = new HashSet<String>();
    var seenInstances = new HashSet<Long>();
    int skippedLookCount = 0;
    for (var currentWorn : wear) {
      if (currentWorn == null) {
        continue;
      }
      if (currentWorn.tab() == 2) {
        skippedLookCount++;
        continue;
      }
      if (currentWorn.tab() != 1 && currentWorn.tab() != 3) {
        continue;
      }
      if (isInactiveInstance(currentWorn, activeInstances)) {
        continue;
      }
      if (!recordUniqueWorn(currentWorn, seenSlots, seenInstances)) {
        continue;
      }
      mergeWornStatus(currentWorn, itemStats);
      recordSetPart(currentWorn, counts);
    }
    applyAvatarSetBonuses(connection, counts, setStats, details);
    var total = combineTotals(itemStats, setStats);
    return new BonusBreakdown(itemStats, setStats, details, total, skippedLookCount);
  }

  private static boolean recordUniqueWorn(
      Worn worn, Set<String> seenSlots, Set<Long> seenInstances) {
    String slotKey = worn.tab() + ":" + worn.slot();
    if (seenSlots.contains(slotKey)) {
      return false;
    }
    if (worn.instance() > 0 && seenInstances.contains(worn.instance())) {
      return false;
    }
    seenSlots.add(slotKey);
    if (worn.instance() > 0) {
      seenInstances.add(worn.instance());
    }
    return true;
  }

  private static void recordSetPart(Worn worn, Map<String, Set<String>> counts) {
    if (worn.tab() == 1 && worn.set() != null && !worn.set().isBlank()) {
      counts
          .computeIfAbsent(worn.set(), unused -> new HashSet<>())
          .add(part(1, worn.slot()));
    }
  }

  private static Map<String, Double> combineTotals(
      Map<String, Double> itemStats, Map<String, Double> setStats) {
    var total = new TreeMap<>(itemStats);
    setStats.forEach((stat, value) -> total.merge(stat, value, Double::sum));
    return total;
  }

  private static final String EARLIEST_ACTIVE_EXPIRY_SQL =
      "SELECT MIN(CAST((julianday(v.expire_time) - 2440587.5) * 86400000.0 AS INTEGER))"
          + " FROM p3_worn w"
          + " JOIN character_inventory v"
          + " ON v.id=w.instance AND v.character_id=w.character_id"
          + " WHERE w.character_id=?"
          + " AND w.tab IN (1, 3)"
          + " AND v.equipped=1"
          + " AND trim(coalesce(v.expire_time,''), ' ' || char(9) || char(10) || char(13))<>''"
          + " AND julianday(v.expire_time) > julianday('now')";

  private static boolean hasWornTable(Connection connection) throws SQLException {
    try (var statement = connection.prepareStatement("PRAGMA table_info(p3_worn)");
        var rows = statement.executeQuery()) {
      return rows.next();
    }
  }

  public static long earliestActiveExpiryMs(Connection connection, long characterId)
      throws SQLException {
    if (connection == null || characterId <= 0) {
      return Long.MAX_VALUE;
    }
    if (!hasWornTable(connection)) {
      return Long.MAX_VALUE;
    }
    var schema = inspectInventorySchema(connection);
    if (!schema.exists() || !schema.hasExpireTime()) {
      return Long.MAX_VALUE;
    }
    try (var statement = connection.prepareStatement(EARLIEST_ACTIVE_EXPIRY_SQL)) {
      statement.setLong(1, characterId);
      try (var rows = statement.executeQuery()) {
        if (rows.next() && rows.getObject(1) != null) {
          return rows.getLong(1);
        }
      }
    }
    return Long.MAX_VALUE;
  }

  public static long earliestActiveExpiryMs(Database db, long characterId) {
    if (db == null || characterId <= 0) {
      return Long.MAX_VALUE;
    }
    try (var connection = db.open()) {
      return earliestActiveExpiryMs(connection, characterId);
    } catch (SQLException sqlFailure) {
      throw new IllegalStateException("Read earliest active wardrobe expiry", sqlFailure);
    }
  }

  public static BonusBreakdown breakdown(Database db, long characterId) {
    if (db == null || characterId <= 0) {
      throw new IllegalArgumentException("Invalid character for wardrobe breakdown");
    }
    var worn = Phase3Gear.worn(db, characterId);
    try (var connection = db.open()) {
      return breakdown(connection, worn);
    } catch (SQLException sqlFailure) {
      throw new IllegalStateException("Read wardrobe status breakdown", sqlFailure);
    }
  }

  static Map<String, Double> bonuses(Connection connection, List<Worn> wear) throws SQLException {
    return breakdown(connection, wear).totalBonuses();
  }
}
