// 【模块职责】计算 L011 当前激活灵魂装备页的单石品阶强化属性、鉴定词条与 2/4/6 件套装共鸣汇总。
// 【上下游】被 PlayerStatusCalculator（经 L011_wiring 注册）与战力校验只读调用；读取 l011_soul_*、p9_souls 与 SoulInfo。
// 【线程模型与不变量】纯只读无写副作用；单石与套装共鸣同页按 oid/series_key 去重、同档位共鸣仅生效一次；支持特性开关秒级回滚。
// 【安全修改指南】属性键必须对齐 DefaultStatusData 原生键名；修改公式后运行 L011SoulEquipResonanceAndCombatPowerTest。
package org.jfzr.expansion.l011;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.atomic.AtomicBoolean;
import org.jfzr.data.Database;
import org.jfzr.feature.SoulInventorySlotSupport;

public final class L011SoulPassiveBonusEngine {
  public static final String FEATURE_FLAG_PROPERTY = "jfzr.l011.soul.enabled";
  public static final double ENHANCE_STEP_RATE = 0.10;
  private static final int[] RESONANCE_THRESHOLDS = {2, 4, 6};

  private static final AtomicBoolean ENABLED =
      new AtomicBoolean(Boolean.parseBoolean(System.getProperty(FEATURE_FLAG_PROPERTY, "true")));

  private record ActiveSoulRow(
      int equipSlot, long oid, String seriesKey, String kind, int level, String grade, String setKey) {}

  public record Breakdown(
      int activePage,
      int equippedCount,
      Map<String, Double> stoneBonuses,
      Map<String, Double> optionBonuses,
      Map<String, Double> resonanceBonuses,
      Map<String, Double> totalBonuses,
      Set<String> activeResonanceTiers) {}

  private L011SoulPassiveBonusEngine() {}

  public static boolean isEnabled() {
    return ENABLED.get();
  }

  public static void setEnabled(boolean enabled) {
    ENABLED.set(enabled);
  }

  public static Map<String, Double> bonuses(Database db, long characterId) {
    if (!ENABLED.get() || db == null || characterId <= 0) {
      return Map.of();
    }
    return L011SoulBonusCache.getOrCompute(
        db, characterId, (conn, owner, page) -> computeBreakdownInConn(conn, owner, page).totalBonuses());
  }

  public static Map<String, Double> computeUncachedBonuses(Database db, long characterId) {
    if (!ENABLED.get() || db == null || characterId <= 0) {
      return Map.of();
    }
    return computeBreakdown(db, characterId).totalBonuses();
  }

  public static Breakdown computeBreakdown(Database db, long characterId) {
    if (!ENABLED.get() || db == null || characterId <= 0) {
      return emptyBreakdown(0);
    }
    try (Connection connection = db.open()) {
      if (!L011SoulBonusCache.tableExists(connection, "l011_soul_equip_slot")
          || !L011SoulBonusCache.tableExists(connection, "p9_souls")) {
        return emptyBreakdown(0);
      }
      int activePage = L011SoulEquipSetStore.activePage(connection, characterId);
      return computeBreakdownInConn(connection, characterId, activePage);
    } catch (SQLException ex) {
      throw new IllegalStateException(
          "Compute L011 soul breakdown failed for character=" + characterId, ex);
    }
  }

  public static Map<String, Double> applyBonuses(
      Map<String, Double> baseStats, Map<String, Double> soulBonuses) {
    Map<String, Double> merged = new LinkedHashMap<>();
    if (baseStats != null) {
      merged.putAll(baseStats);
    }
    if (soulBonuses != null) {
      for (Map.Entry<String, Double> entry : soulBonuses.entrySet()) {
        double delta = requireFinite(entry.getValue(), entry.getKey());
        if (delta != 0.0) {
          merged.merge(entry.getKey(), delta, L011SoulPassiveBonusEngine::finiteSum);
        }
      }
    }
    return Collections.unmodifiableMap(merged);
  }

  public static double enhanceMultiplier(int level) {
    int clamped = Math.max(0, Math.min(SoulInventorySlotSupport.MAX_SOUL_LEVEL, level));
    return 1.0 + ENHANCE_STEP_RATE * clamped;
  }

  public static Map<String, Double> gradeBaseStats(String grade) {
    String normalized = grade == null ? "" : grade.trim().toUpperCase(Locale.ROOT);
    return switch (normalized) {
      case "MYTH" -> Map.of("AttackPower", 320.0, "CriticalRating", 160.0);
      case "LEGEND", "EPIC" -> Map.of("AttackPower", 220.0, "CriticalRating", 110.0);
      case "RARE" -> Map.of("AttackPower", 140.0, "CriticalRating", 70.0);
      case "MIDDLE", "MAGIC" -> Map.of("AttackPower", 80.0, "CriticalRating", 40.0);
      default -> Map.of("AttackPower", 40.0, "CriticalRating", 20.0);
    };
  }

  public static Map<String, Double> defaultResonanceTierBonus(int threshold) {
    return switch (threshold) {
      case 2 -> Map.of("AttackPower", 120.0, "DamagePlusRate", 0.02);
      case 4 -> Map.of("AttackPower", 260.0, "CriticalDamageRate", 0.05);
      case 6 -> Map.of("AttackPower", 480.0, "DamagePlusRate", 0.05, "CriticalDamageRate", 0.08);
      default -> Map.of();
    };
  }

  private static Breakdown computeBreakdownInConn(
      Connection connection, long owner, int activePage) throws SQLException {
    List<ActiveSoulRow> equipped = loadActiveSouls(connection, owner, activePage);
    if (equipped.isEmpty()) {
      return emptyBreakdown(activePage);
    }
    Map<String, Double> stoneBonuses = new LinkedHashMap<>();
    Map<String, Double> optionBonuses = new LinkedHashMap<>();
    Map<String, Double> resonanceBonuses = new LinkedHashMap<>();
    Set<String> activeTiers = new LinkedHashSet<>();

    accumulateStoneBonuses(equipped, stoneBonuses);
    accumulateOptionBonuses(connection, owner, equipped, optionBonuses);
    accumulateResonanceBonuses(connection, equipped, resonanceBonuses, activeTiers);

    Map<String, Double> total = new LinkedHashMap<>();
    mergeInto(total, stoneBonuses);
    mergeInto(total, optionBonuses);
    mergeInto(total, resonanceBonuses);
    return new Breakdown(
        activePage,
        equipped.size(),
        Collections.unmodifiableMap(stoneBonuses),
        Collections.unmodifiableMap(optionBonuses),
        Collections.unmodifiableMap(resonanceBonuses),
        Collections.unmodifiableMap(total),
        Collections.unmodifiableSet(activeTiers));
  }

  private static List<ActiveSoulRow> loadActiveSouls(
      Connection connection, long owner, int activePage) throws SQLException {
    boolean hasSoulInfo = L011SoulBonusCache.tableExists(connection, "SoulInfo");
    Set<String> infoCols = hasSoulInfo ? L011SoulEquipSetStore.readColumns(connection, "SoulInfo") : Set.of();
    String gradeCol = L011SoulEquipSetStore.pickColumn(infoCols, "Grade");
    String setCol = L011SoulEquipSetStore.pickColumn(infoCols, "SetId", "SoulSetId", "CategorySetId", "Category");

    List<ActiveSoulRow> out = new ArrayList<>();
    Set<Long> seenOids = new HashSet<>();
    Set<String> seenSeries = new HashSet<>();
    String sql =
        "SELECT sl.equip_slot, sl.oid, sl.series_key, s.kind, s.lvl"
            + " FROM l011_soul_equip_slot sl"
            + " JOIN p9_souls s ON s.owner = sl.owner AND s.oid = sl.oid"
            + " WHERE sl.owner = ? AND sl.page_index = ? AND s.identified = 1"
            + " ORDER BY sl.equip_slot ASC";
    try (PreparedStatement ps = connection.prepareStatement(sql)) {
      ps.setLong(1, owner);
      ps.setInt(2, activePage);
      try (ResultSet rs = ps.executeQuery()) {
        while (rs.next()) {
          long oid = rs.getLong(2);
          String seriesKey = rs.getString(3);
          if (!seenOids.add(oid) || !seenSeries.add(seriesKey)) {
            continue;
          }
          String kind = rs.getString(4);
          String grade = readInfoColumn(connection, hasSoulInfo, gradeCol, kind);
          String setKey = resolveSetKey(connection, hasSoulInfo, setCol, kind);
          out.add(new ActiveSoulRow(rs.getInt(1), oid, seriesKey, kind, rs.getInt(5), grade, setKey));
        }
      }
    }
    return out;
  }

  private static String readInfoColumn(
      Connection connection, boolean hasSoulInfo, String col, String kind) throws SQLException {
    if (!hasSoulInfo || col == null) {
      return "";
    }
    String val =
        L011SoulEquipSetStore.queryText(
            connection, "SELECT " + col + " FROM SoulInfo WHERE Id=? LIMIT 1", kind);
    return val == null ? "" : val.trim();
  }

  static String resolveSetKey(Connection connection, String kind) throws SQLException {
    boolean hasSoulInfo =
        connection != null && L011SoulBonusCache.tableExists(connection, "SoulInfo");
    String setCol = null;
    if (hasSoulInfo) {
      Set<String> infoCols = L011SoulEquipSetStore.readColumns(connection, "SoulInfo");
      setCol =
          L011SoulEquipSetStore.pickColumn(
              infoCols, "SetId", "SoulSetId", "CategorySetId", "Category");
    }
    return resolveSetKey(connection, hasSoulInfo, setCol, kind);
  }

  static String resolveSetKeyFallback(String kind) {
    int idx = kind == null ? -1 : kind.lastIndexOf('_');
    if (idx > 0) {
      return kind.substring(0, idx);
    }
    return kind == null ? "" : kind.trim();
  }

  private static String resolveSetKey(
      Connection connection, boolean hasSoulInfo, String setCol, String kind) throws SQLException {
    String explicit = readInfoColumn(connection, hasSoulInfo, setCol, kind);
    if (!explicit.isBlank()) {
      return explicit;
    }
    return resolveSetKeyFallback(kind);
  }

  private static void accumulateStoneBonuses(
      List<ActiveSoulRow> equipped, Map<String, Double> stoneBonuses) {
    for (ActiveSoulRow soul : equipped) {
      double mult = enhanceMultiplier(soul.level());
      for (Map.Entry<String, Double> base : gradeBaseStats(soul.grade()).entrySet()) {
        double scaled = requireFinite(base.getValue() * mult, base.getKey());
        stoneBonuses.merge(base.getKey(), scaled, L011SoulPassiveBonusEngine::finiteSum);
      }
    }
  }

  private static void accumulateOptionBonuses(
      Connection connection,
      long owner,
      List<ActiveSoulRow> equipped,
      Map<String, Double> optionBonuses)
      throws SQLException {
    if (!L011SoulBonusCache.tableExists(connection, "l011_soul_options")) {
      return;
    }
    String sql =
        "SELECT stat_key, stat_value FROM l011_soul_options"
            + " WHERE owner = ? AND oid = ? AND active = 1 ORDER BY option_index ASC";
    try (PreparedStatement ps = connection.prepareStatement(sql)) {
      for (ActiveSoulRow soul : equipped) {
        ps.setLong(1, owner);
        ps.setLong(2, soul.oid());
        try (ResultSet rs = ps.executeQuery()) {
          while (rs.next()) {
            String key = rs.getString(1);
            double val = requireFinite(rs.getDouble(2), key);
            if (key != null && !key.isBlank() && val != 0.0) {
              optionBonuses.merge(key, val, L011SoulPassiveBonusEngine::finiteSum);
            }
          }
        }
      }
    }
  }

  private static void accumulateResonanceBonuses(
      Connection connection,
      List<ActiveSoulRow> equipped,
      Map<String, Double> resonanceBonuses,
      Set<String> activeTiers)
      throws SQLException {
    Map<String, Integer> countsBySet = new HashMap<>();
    for (ActiveSoulRow soul : equipped) {
      if (soul.setKey() != null && !soul.setKey().isBlank()) {
        countsBySet.merge(soul.setKey(), 1, Integer::sum);
      }
    }
    boolean hasCatalog = L011SoulBonusCache.tableExists(connection, "SoulCategorySetList");
    for (Map.Entry<String, Integer> entry : countsBySet.entrySet()) {
      applySetResonanceTiers(
          connection, hasCatalog, entry.getKey(), entry.getValue(), resonanceBonuses, activeTiers);
    }
  }

  static Map<String, Double> computeSetResonanceBonuses(
      Connection connection, String setKey, int pieceCount) throws SQLException {
    if (setKey == null || setKey.isBlank() || pieceCount < RESONANCE_THRESHOLDS[0]) {
      return Map.of();
    }
    boolean hasCatalog =
        connection != null && L011SoulBonusCache.tableExists(connection, "SoulCategorySetList");
    Map<String, Double> resonanceBonuses = new LinkedHashMap<>();
    Set<String> activeTiers = new LinkedHashSet<>();
    applySetResonanceTiers(
        connection, hasCatalog, setKey, pieceCount, resonanceBonuses, activeTiers);
    return Collections.unmodifiableMap(resonanceBonuses);
  }

  static Map<String, Double> computeDefaultSetResonanceBonuses(int pieceCount) {
    if (pieceCount < RESONANCE_THRESHOLDS[0]) {
      return Map.of();
    }
    Map<String, Double> resonanceBonuses = new LinkedHashMap<>();
    for (int threshold : RESONANCE_THRESHOLDS) {
      if (pieceCount >= threshold) {
        mergeInto(resonanceBonuses, defaultResonanceTierBonus(threshold));
      }
    }
    return Collections.unmodifiableMap(resonanceBonuses);
  }

  private static void applySetResonanceTiers(
      Connection connection,
      boolean hasCatalog,
      String setKey,
      int pieceCount,
      Map<String, Double> resonanceBonuses,
      Set<String> activeTiers)
      throws SQLException {
    for (int threshold : RESONANCE_THRESHOLDS) {
      if (pieceCount < threshold) {
        continue;
      }
      String tierKey = setKey + "#" + threshold;
      if (!activeTiers.add(tierKey)) {
        continue;
      }
      Map<String, Double> tierBonus =
          hasCatalog
              ? loadCatalogTierBonus(connection, setKey, threshold)
              : defaultResonanceTierBonus(threshold);
      if (tierBonus.isEmpty()) {
        tierBonus = defaultResonanceTierBonus(threshold);
      }
      mergeInto(resonanceBonuses, tierBonus);
    }
  }

  private static Map<String, Double> loadCatalogTierBonus(
      Connection connection, String setKey, int threshold) throws SQLException {
    Set<String> cols = L011SoulEquipSetStore.readColumns(connection, "SoulCategorySetList");
    String setCol = L011SoulEquipSetStore.pickColumn(cols, "SetId", "Category", "Id");
    String countCol = L011SoulEquipSetStore.pickColumn(cols, "PieceCount", "Threshold", "Count");
    String keyCol = L011SoulEquipSetStore.pickColumn(cols, "StatKey", "StatusKey");
    String valCol = L011SoulEquipSetStore.pickColumn(cols, "StatValue", "StatusValue", "Value");
    if (setCol == null || countCol == null || keyCol == null || valCol == null) {
      return Map.of();
    }
    Map<String, Double> out = new LinkedHashMap<>();
    String sql =
        "SELECT " + keyCol + ", " + valCol + " FROM SoulCategorySetList WHERE " + setCol + "=? AND " + countCol + "=?";
    try (PreparedStatement ps = connection.prepareStatement(sql)) {
      ps.setString(1, setKey);
      ps.setInt(2, threshold);
      try (ResultSet rs = ps.executeQuery()) {
        while (rs.next()) {
          String statKey = rs.getString(1);
          double val = requireFinite(rs.getDouble(2), statKey);
          if (statKey != null && !statKey.isBlank() && val != 0.0) {
            out.merge(statKey, val, L011SoulPassiveBonusEngine::finiteSum);
          }
        }
      }
    }
    return out;
  }

  private static void mergeInto(Map<String, Double> target, Map<String, Double> source) {
    for (Map.Entry<String, Double> entry : source.entrySet()) {
      double val = requireFinite(entry.getValue(), entry.getKey());
      if (val != 0.0) {
        target.merge(entry.getKey(), val, L011SoulPassiveBonusEngine::finiteSum);
      }
    }
  }

  private static Breakdown emptyBreakdown(int activePage) {
    return new Breakdown(activePage, 0, Map.of(), Map.of(), Map.of(), Map.of(), Set.of());
  }

  private static double requireFinite(Double value, String key) {
    if (value == null || !Double.isFinite(value)) {
      throw new IllegalArgumentException("Non-finite soul bonus for stat " + key);
    }
    return value;
  }

  private static double finiteSum(double current, double next) {
    double sum = current + next;
    if (!Double.isFinite(sum)) {
      throw new IllegalArgumentException("Soul bonus sum overflowed finite range");
    }
    return sum;
  }
}
