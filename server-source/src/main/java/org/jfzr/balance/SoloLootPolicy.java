// 【模块职责】按角色、原生装备与品质条件抽取普通装备或套装候选。
// 【上游入口与下游输出】StageSettlementDao 调用；读取游戏角色属性、ItemInfo 与拥有情况，返回装备候选。
// 【线程模型与不变量】目录缓存经 volatile 发布；随机源与结算连接外传，抽中不等于入账。
// 【安全修改指南（供人类与轻量 AI 阅读）】等级、职业、已有部位过滤依据原目录；变动后跑 WorldBalanceAudit 保底及回滚子例。

package org.jfzr.balance;

import java.sql.*;
import java.util.*;
import java.util.random.RandomGenerator;

/**
 * Per-world catalog of native random equipment templates. The server's ordinary generated-gear
 * pathway uses these templates (their NoDropFromNpc flag forbids dropping the raw template). Only
 * instantiated grades with complete real stat factors leave this policy.
 */
public final class SoloLootPolicy {
  public record Ticket(String grade, boolean own, boolean guaranteed) {}

  public record Gear(
      long row, String id, int level, String grade, boolean wearable, Map<String, Double> stats) {}

  private record Entry(long row, String id, int level, String category, int min, int max) {}

  public record Owner(int level, int cls) {}

  private record Book(List<Entry> gear, Map<Integer, Set<String>> classes, Set<String> ids) {}

  private volatile Book book;

  public static int difficulty(String difficultyKey) {
    String upper = String.valueOf(difficultyKey).trim().toUpperCase(Locale.ROOT);
    return switch (upper) {
      case "CHALLENGE", "HARD" -> 1;
      case "MASTER", "VERY_HARD", "VERYHARD", "VHARD" -> 2;
      case "EXPERT",
          "HERO",
          "HEROIC",
          "EXTREME",
          "HELL",
          "UBERNORMAL",
          "UBERCHALLENGE",
          "UBERMASTER",
          "UBERHELL" ->
          3;
      default -> upper.startsWith("INFINITE_") ? 3 : 0;
    };
  }

  public static int towerDifficultyWeight(int clearedTier) {
    if (clearedTier <= 1) {
      return 0;
    }
    if (clearedTier == 2) {
      return 1;
    }
    if (clearedTier == 3) {
      return 2;
    }
    return 3;
  }

  public static int rank(String rankKey) {
    return switch (String.valueOf(rankKey).toUpperCase(Locale.ROOT)) {
      case "A" -> 1;
      case "S" -> 2;
      case "SS" -> 3;
      case "SSS" -> 4;
      default -> 0;
    };
  }

  public static boolean premium(String premiumKey) {
    if (premiumKey == null) {
      return false;
    }
    String upper = premiumKey.trim().toUpperCase(Locale.ROOT);
    return "LEGENDARY".equals(upper)
        || "MYTH".equals(upper)
        || "HEAVEN".equals(upper);
  }

  /** A guaranteed result requires both a high grade and an actual wearable item. */
  public static Ticket ticket(
      RandomGenerator rng, WorldTuning worldTuning, int d, int score, int misses, boolean boss) {
    boolean force = boss && misses >= worldTuning.pityLimit() - 1;
    long highLong = 140L + 90L * d + 45L * score;
    if (boss) {
      long delta = Math.max(0L, (long) misses - worldTuning.pityLimit() / 3);
      highLong = 550L + 210L * d + 85L * score + Math.min(delta, 100L) * 450L;
    }
    int high = (int) Math.clamp(highLong, 0L, 7500L);
    long rareLong = 4300L + 600L * d + 300L * score + (boss ? 900L : 0L);
    int rare = (int) Math.clamp(rareLong, 0L, 9600L);
    int roll = rng.nextInt(10000);
    String grade;
    if (force || roll < high) {
      grade = rng.nextInt(100) < 6L + 3L * d + score ? "MYTH" : "LEGENDARY";
    } else if (roll < rare) {
      grade = "RARE";
    } else {
      grade = "HIGH";
    }

    return new Ticket(grade, force || rng.nextInt(100) < worldTuning.smartPercent(), force);
  }

  public static Owner owner(Connection connection, long role) throws SQLException {
    try (var findGameCharacter =
        connection.prepareStatement("SELECT level,class_id FROM game_character WHERE id=?")) {
      findGameCharacter.setLong(1, role);
      try (var rows = findGameCharacter.executeQuery()) {
        if (!rows.next()) {
          throw new SQLException("Missing loot owner");
        }
        return new Owner(rows.getInt(1), rows.getInt(2));
      }
    }
  }

  private Book book(Connection connection) throws SQLException {
    Book currentBook = book;
    if (currentBook != null) {
      return currentBook;
    }

    synchronized (this) {
      if (book == null) {
        book = readBook(connection);
      }
      return book;
    }
  }

  private static Book readBook(Connection connection) throws SQLException {
    var gear = new ArrayList<Entry>();
    var ids = new HashSet<String>();
    String sql = """
        SELECT row_id, Id, CAST(ItemLevel AS INTEGER), EquipInfo_EquipCategory, EquipInfo_LimitLevel
        FROM ItemInfo WHERE src_file='Item/Equipment_Random.xml' AND COALESCE(trim(StatusCondition_key),'')=''
        AND EXISTS(SELECT 1 FROM stage_settlement_template_status st WHERE st.item_id=ItemInfo.Id)
        ORDER BY row_id
        """;
    try (var statement = connection.createStatement(); var rows = statement.executeQuery(sql)) {
      while (rows.next()) {
        var item = readEntry(rows);
        if (item != null && ids.add(item.id)) {
          gear.add(item);
        }
      }
    }
    return new Book(List.copyOf(gear), readClassCategories(connection), Set.copyOf(ids));
  }

  private static Entry readEntry(ResultSet row) throws SQLException {
    String rule = row.getString(5);
    var interval = SoloSetLootCatalog.levels(rule == null ? "" : rule);
    String category = row.getString(4);
    if (!interval.matches() || category == null || category.isBlank()) {
      return null;
    }
    int min = Integer.parseInt(interval.group(1));
    int max = Integer.parseInt(interval.group(2));
    return new Entry(row.getLong(1), row.getString(2), row.getInt(3), category, min, max);
  }

  private static Map<Integer, Set<String>> readClassCategories(Connection connection) throws SQLException {
    var allowed = new HashMap<Integer, Set<String>>();
    String sql = "SELECT CAST(class_type AS INTEGER), category FROM class_equip_category";
    try (var statement = connection.createStatement(); var rows = statement.executeQuery(sql)) {
      while (rows.next()) {
        allowed.computeIfAbsent(rows.getInt(1), ignored -> new HashSet<>()).add(rows.getString(2));
      }
    }
    allowed.replaceAll((classId, categories) -> Set.copyOf(categories));
    return Map.copyOf(allowed);
  }

  public boolean template(Connection connection, String id) throws SQLException {
    return book(connection).ids.contains(id);
  }

  public boolean nativeWearable(Connection connection, Owner owner, String id) throws SQLException {
    Set<String> allowed = book(connection).classes.get(owner.cls);
    if (allowed == null) {
      return false;
    }
    String sql = """
        SELECT EquipInfo_EquipPart, EquipInfo_EquipCategory, EquipInfo_LimitLevel, StatusCondition_key
        FROM ItemInfo WHERE Id=? ORDER BY row_id LIMIT 1
        """;
    try (var lookup = connection.prepareStatement(sql)) {
      lookup.setString(1, id);
      try (var item = lookup.executeQuery()) {
        return item.next() && wearableRow(item, owner.level, allowed);
      }
    }
  }

  private static boolean wearableRow(ResultSet item, int level, Set<String> allowed) throws SQLException {
    String part = item.getString(1);
    String condition = item.getString(4);
    if (part == null || part.isBlank() || (condition != null && !condition.isBlank())) {
      return false;
    }
    String rule = item.getString(3);
    if (rule != null && !rule.isBlank()) {
      var interval = SoloSetLootCatalog.levels(rule);
      if (!interval.matches() || level < Integer.parseInt(interval.group(1))
          || level > Integer.parseInt(interval.group(2))) {
        return false;
      }
    }
    String category = item.getString(2);
    return category == null || category.isBlank() || allowed.contains(category);
  }

  public Gear pick(Connection connection, Owner owner, int stageLevel, Ticket ticket, RandomGenerator rng)
      throws SQLException {
    Book catalog = book(connection);
    Set<String> allowed = catalog.classes.get(owner.cls);
    if (allowed == null || allowed.isEmpty()) {
      return null;
    }
    int target = Math.max(1, Math.min(stageLevel, owner.level));
    var pool = bestGroup(catalog.gear, allowed, owner.level, target, ticket.own);
    if (pool.isEmpty() && !ticket.guaranteed) {
      pool = bestGroup(catalog.gear, allowed, owner.level, target, !ticket.own);
    }
    if (pool.isEmpty()) {
      return null;
    }
    Entry chosen = pool.get(rng.nextInt(pool.size()));
    return rollTemplate(connection, chosen, ticket.grade, allowed.contains(chosen.category));
  }

  private static List<Entry> bestGroup(List<Entry> gear, Set<String> allowed, int level, int target, boolean own) {
    var pool = new ArrayList<Entry>();
    int best = -1;
    for (var entry : gear) {
      if (entry.min > level || entry.max < level || entry.level > target || entry.level < best) {
        continue;
      }
      if (allowed.contains(entry.category) != own) {
        continue;
      }
      if (entry.level > best) {
        best = entry.level;
        pool.clear();
      }
      pool.add(entry);
    }
    return pool;
  }

  private static Gear rollTemplate(Connection connection, Entry chosen, String grade, boolean wearable)
      throws SQLException {
    String sql = """
        SELECT s.status_key,s.weight,l.factor FROM stage_settlement_template_status s
        JOIN ItemGrade g ON g.Id=? AND g.src_file='Item/ItemGrade.xml'
        LEFT JOIN equipment_level_status l ON l.status_key=s.status_key AND l.level=?+CAST(g.BonusItemLevel AS INTEGER)
        WHERE s.item_id=? ORDER BY s.status_key
        """;
    try (var lookup = connection.prepareStatement(sql)) {
      lookup.setString(1, grade);
      lookup.setInt(2, chosen.level);
      lookup.setString(3, chosen.id);
      var stats = readRollStats(lookup);
      if (stats.isEmpty()) {
        return null;
      }
      return new Gear(chosen.row, chosen.id, chosen.level, grade, wearable, stats);
    }
  }

  private static Map<String, Double> readRollStats(PreparedStatement lookup) throws SQLException {
    var stats = new TreeMap<String, Double>();
    try (var rows = lookup.executeQuery()) {
      while (rows.next()) {
        String key = rows.getString(1);
        if (key == null || key.isBlank()) {
          return Map.of();
        }
        double weight = rows.getDouble(2);
        if (rows.wasNull() || !Double.isFinite(weight) || weight < 0.0) {
          return Map.of();
        }
        double factor = rows.getDouble(3);
        if (rows.wasNull() || !Double.isFinite(factor) || factor < 0.0) {
          return Map.of();
        }
        double weighted = weight * factor;
        if (!Double.isFinite(weighted) || weighted < 0.0) {
          return Map.of();
        }
        stats.put(key, weighted);
      }
    }
    return Map.copyOf(stats);
  }

  /**
   * Supplemental solo clear-card slot, never an override of a native fixed drop. Native set
   * membership, catalogue grade, part, class and equip level all have to exist. Some early chapters
   * have no set at their item level; keep the original draw in that case.
   */
  public static int setChance(int difficulty) {
    return switch (difficulty) {
      case 1 -> 14;
      case 2 -> 24;
      case 3 -> 36;
      default -> 8;
    };
  }

  public static int legendarySetChance(int difficulty) {
    return switch (difficulty) {
      case 2 -> 18;
      case 3 -> 35;
      default -> 0;
    };
  }

  public static int partWeight(boolean alreadyOwned) {
    return alreadyOwned ? 1 : 5;
  }


  public Gear clearSet(
      Connection connection,
      long role,
      String stage,
      int floor,
      int ceiling,
      int difficulty,
      RandomGenerator rng)
      throws SQLException {
    if (stage == null
        || !stage.matches("Ep0[456]Stage[0-9A-F]{2}")
        || rng.nextInt(100) >= setChance(difficulty)) {
      return null;
    }

    var owner = owner(connection, role);
    // A HELL bonus card may reach the adjacent tier (59->60); never grant unequippable gear.
    int top = Math.min(owner.level(), Math.addExact(ceiling, difficulty == 3 ? 1 : 0));
    boolean legendary = rng.nextInt(100) < legendarySetChance(difficulty);
    var chosen = SoloSetLootCatalog.setPool(connection, role, owner, floor, top, legendary ? "LEGENDARY" : "RARE");
    String grade = legendary ? "LEGENDARY" : "RARE";
    if (chosen.isEmpty() && legendary) {
      grade = "RARE";
      chosen = SoloSetLootCatalog.setPool(connection, role, owner, floor, top, grade);
    }
    if (chosen.isEmpty()) {
      return null;
    }

    var options = SoloSetLootCatalog.preferIncompleteSets(chosen);
    var choices = new ArrayList<>(options.values());
    var parts = choices.get(rng.nextInt(choices.size()));
    int total =
        parts.values().stream()
            .mapToInt(variants -> partWeight(variants.getFirst().owned()))
            .sum();
    int roll = rng.nextInt(total);
    for (var variants : parts.values()) {
      roll -= partWeight(variants.getFirst().owned());
      if (roll < 0) {
        var selected = variants.get(rng.nextInt(variants.size()));
        return new Gear(selected.row(), selected.id(), selected.level(), grade, true, Map.of());
      }
    }
    throw new SQLException("Unreachable set-part distribution");
  }

  public static int misses(Connection connection, long role) throws SQLException {
    try (var findSoloLootPity =
        connection.prepareStatement("SELECT misses FROM solo_loot_pity WHERE character_id=?")) {
      findSoloLootPity.setLong(1, role);
      try (var rows = findSoloLootPity.executeQuery()) {
        return rows.next() ? rows.getInt(1) : 0;
      }
    }
  }

  public static void record(Connection connection, long role, int old, boolean success, int ceiling)
      throws SQLException {
    if (ceiling < 1) {
      throw new IllegalArgumentException("Pity ceiling must be positive");
    }
    long nextLong = success ? 0L : Math.min((long) ceiling - 1L, Math.max(0L, (long) old) + 1L);
    int next = (int) nextLong;
    String sql = """
        INSERT INTO solo_loot_pity(character_id,misses) VALUES(?,?)
        ON CONFLICT(character_id) DO UPDATE SET misses=excluded.misses
        """;
    try (var write = connection.prepareStatement(sql)) {
      write.setLong(1, role);
      write.setInt(2, next);
      if (write.executeUpdate() != 1) {
        throw new SQLException("Solo loot pity was not persisted");
      }
    }
    try (var query = connection.prepareStatement(
        "SELECT 1 FROM solo_loot_pity WHERE character_id=? AND misses=?")) {
      query.setLong(1, role);
      query.setInt(2, next);
      try (var rows = query.executeQuery()) {
        if (!rows.next()) {
          throw new SQLException("Solo loot pity was not persisted");
        }
      }
    }
  }
}
