// 【模块职责】按角色、原生装备与品质条件抽取普通装备或套装候选。
// 【上游入口与下游输出】StageSettlementDao 调用；读取游戏角色属性、ItemInfo 与拥有情况，返回装备候选。
// 【线程模型与不变量】目录缓存经 volatile 发布；随机源与结算连接外传，抽中不等于入账。
// 【安全修改指南（供人类与轻量 AI 阅读）】等级、职业、已有部位过滤依据原目录；变动后跑 WorldBalanceAudit 保底及回滚子例。

package org.jfzr.balance;

import java.sql.*;
import java.util.*;
import java.util.random.RandomGenerator;
import java.util.regex.Pattern;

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
  private static final Pattern LEVELS =
      Pattern.compile("\\s*\\(\\s*(\\d+)\\s*,\\s*(\\d+)\\s*\\)\\s*");

  public static int difficulty(String difficultyKey) {
    return switch (String.valueOf(difficultyKey).toUpperCase(Locale.ROOT)) {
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
      default -> String.valueOf(difficultyKey).startsWith("INFINITE_") ? 3 : 0;
    };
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
    return "LEGENDARY".equals(premiumKey)
        || "MYTH".equals(premiumKey)
        || "HEAVEN".equals(premiumKey);
  }

  /** A guaranteed result requires both a high grade and an actual wearable item. */
  public static Ticket ticket(
      RandomGenerator rng, WorldTuning worldTuning, int d, int score, int misses, boolean boss) {
    boolean force = boss && misses >= worldTuning.pityLimit() - 1;
    int high =
        550
            + 210 * d
            + 85 * score
            + (boss ? Math.max(0, misses - worldTuning.pityLimit() / 3) * 450 : 0);
    if (!boss) {
      high = 140 + 90 * d + 45 * score;
    }

    int r = rng.nextInt(10000);
    String grade;
    if (force || r < Math.min(high, 7500)) {
      if (rng.nextInt(100) < 6 + d * 3 + score) {
        grade = "MYTH";
      } else {
        grade = "LEGENDARY";
      }

    } else {
      if (r < Math.min(9600, 4300 + 600 * d + 300 * score + (boss ? 900 : 0))) {
        grade = "RARE";
      } else {
        grade = "HIGH";
      }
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
      if (book != null) {
        return book;
      }

      var all = new ArrayList<Entry>();
      var ids = new HashSet<String>();
      var cls = new HashMap<Integer, Set<String>>();
      try (var statement = connection.createStatement();
          var rows =
              statement.executeQuery(
                  """
        SELECT row_id,Id,CAST(ItemLevel AS INTEGER),EquipInfo_EquipCategory,EquipInfo_LimitLevel
        FROM ItemInfo WHERE src_file='Item/Equipment_Random.xml' AND COALESCE(trim(StatusCondition_key),'')=''
        AND EXISTS(SELECT 1 FROM stage_settlement_template_status st WHERE st.item_id=ItemInfo.Id) ORDER BY row_id
        """)) {
        while (rows.next()) {
          var matcher = LEVELS.matcher(rows.getString(5) == null ? "" : rows.getString(5));
          if (!matcher.matches()) {
            continue;
          }

          String code = rows.getString(4);
          if (code == null || code.isBlank()) {
            continue;
          }

          var entry =
              new Entry(
                  rows.getLong(1),
                  rows.getString(2),
                  rows.getInt(3),
                  code,
                  Integer.parseInt(matcher.group(1)),
                  Integer.parseInt(matcher.group(2)));
          if (ids.add(entry.id)) {
            all.add(entry);
          }
        }
      }
      try (var currentStatement = connection.createStatement();
          var currentRows =
              currentStatement.executeQuery(
                  "SELECT CAST(class_type AS INTEGER),category FROM class_equip_category")) {
        while (currentRows.next()) {
          cls.computeIfAbsent(currentRows.getInt(1), x -> new HashSet<>())
              .add(currentRows.getString(2));
        }
      }
      cls.replaceAll((k, members) -> Set.copyOf(members));
      return book = new Book(List.copyOf(all), Map.copyOf(cls), Set.copyOf(ids));
    }
  }

  public boolean template(Connection connection, String id) throws SQLException {
    return book(connection).ids.contains(id);
  }

  public boolean nativeWearable(Connection connection, Owner owner, String id) throws SQLException {
    if (!book(connection).classes.containsKey(owner.cls)) {
      return false;
    }

    try (var findItemInfo =
        connection.prepareStatement(
            "SELECT EquipInfo_EquipPart,EquipInfo_EquipCategory,EquipInfo_LimitLevel,StatusCondition_key FROM ItemInfo WHERE Id=? ORDER BY row_id LIMIT 1")) {
      findItemInfo.setString(1, id);
      try (var rows = findItemInfo.executeQuery()) {
        if (!rows.next()
            || rows.getString(1) == null
            || rows.getString(1).isBlank()
            || (rows.getString(4) != null && !rows.getString(4).isBlank())) {
          return false;
        }

        String rule = rows.getString(3);
        if (rule != null && !rule.isBlank()) {
          var matcher = LEVELS.matcher(rule);
          if (!matcher.matches()
              || owner.level < Integer.parseInt(matcher.group(1))
              || owner.level > Integer.parseInt(matcher.group(2))) {
            return false;
          }
        }
        String cat = rows.getString(2);
        return cat == null
            || cat.isBlank()
            || book(connection).classes.get(owner.cls).contains(cat);
      }
    }
  }

  public Gear pick(
      Connection connection, Owner owner, int stageLevel, Ticket inputTicket, RandomGenerator rng)
      throws SQLException {
    Book currentBook = book(connection);
    Set<String> allowed = currentBook.classes.get(owner.cls);
    if (allowed == null || allowed.isEmpty()) {
      return null;
    }
    // Unmapped classes never spend the guarantee on unknown gear.
    int target = Math.max(1, Math.min(stageLevel, owner.level));
    var own = new ArrayList<Entry>();
    var other = new ArrayList<Entry>();
    int bestOwn = -1, bestOther = -1;
    for (var entry : currentBook.gear) {
      if (entry.min > owner.level || entry.max < owner.level || entry.level > target) {
        continue;
      }

      if (allowed.contains(entry.category)) {
        if (entry.level > bestOwn) {
          own.clear();
          bestOwn = entry.level;
        }
        if (entry.level == bestOwn) {
          own.add(entry);
        }

      } else {
        if (entry.level > bestOther) {
          other.clear();
          bestOther = entry.level;
        }
        if (entry.level == bestOther) {
          other.add(entry);
        }
      }
    }
    var pool = inputTicket.own ? own : other;
    if (pool.isEmpty() && !inputTicket.guaranteed) {
      pool = inputTicket.own ? other : own;
    }

    if (pool.isEmpty()) {
      return null;
    }

    Entry selectedEntry = pool.get(rng.nextInt(pool.size()));
    var stats = new TreeMap<String, Double>();
    try (var findStageSettlementTemplateStatus =
        connection.prepareStatement(
            """
      SELECT s.status_key,s.weight,l.factor FROM stage_settlement_template_status s
      JOIN ItemGrade g ON g.Id=? AND g.src_file='Item/ItemGrade.xml'
      LEFT JOIN equipment_level_status l ON l.status_key=s.status_key AND l.level=?+CAST(g.BonusItemLevel AS INTEGER)
      WHERE s.item_id=? ORDER BY s.status_key
      """)) {
      findStageSettlementTemplateStatus.setString(1, inputTicket.grade);
      findStageSettlementTemplateStatus.setInt(2, selectedEntry.level);
      findStageSettlementTemplateStatus.setString(3, selectedEntry.id);
      try (var rows = findStageSettlementTemplateStatus.executeQuery()) {
        while (rows.next()) {
          double weight = rows.getDouble(2), factor = rows.getDouble(3);
          if (rows.wasNull() || !Double.isFinite(weight * factor)) {
            return null;
          }

          stats.put(rows.getString(1), weight * factor);
        }
      }
    }
    if (stats.isEmpty()) {
      return null;
    }

    return new Gear(
        selectedEntry.row,
        selectedEntry.id,
        selectedEntry.level,
        inputTicket.grade,
        allowed.contains(selectedEntry.category),
        Map.copyOf(stats));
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

  private record Piece(long row, String id, String set, String part, int level, boolean owned) {}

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
    var chosen = setPool(connection, role, owner, floor, top, legendary ? "LEGENDARY" : "RARE");
    String grade = legendary ? "LEGENDARY" : "RARE";
    if (chosen.isEmpty() && legendary) {
      grade = "RARE";
      chosen = setPool(connection, role, owner, floor, top, grade);
    }
    if (chosen.isEmpty()) {
      return null;
    }

    var options = preferIncompleteSets(chosen);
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

  private static Map<String, Map<String, List<Piece>>> preferIncompleteSets(
      Map<String, Map<String, List<Piece>>> chosen) {
    // Prioritise completion of an already owned, still incomplete set, without selecting a set
    // by its number of contributing item variants. Within the chosen set draw *parts* first.
    var partial = new TreeMap<String, Map<String, List<Piece>>>();
    var fresh = new TreeMap<String, Map<String, List<Piece>>>();
    var complete = new TreeMap<String, Map<String, List<Piece>>>();
    for (var set : chosen.entrySet()) {
      long have =
          set.getValue().values().stream()
              .filter(pieceList -> pieceList.getFirst().owned())
              .count();
      TreeMap<String, Map<String, List<Piece>>> setGroup;
      if (have == 0) {
        setGroup = fresh;
      } else {
        if (have == set.getValue().size()) {
          setGroup = complete;
        } else {
          setGroup = partial;
        }
      }
      (setGroup).put(set.getKey(), set.getValue());
    }
    TreeMap<String, Map<String, List<Piece>>> options;
    if (!partial.isEmpty()) {
      options = partial;
    } else {
      if (!fresh.isEmpty()) {
        options = fresh;
      } else {
        options = complete;
      }
    }
    return options;
  }

  private static boolean wearableSetLevel(String limits, int ownerLevel) {
    if (limits == null || limits.isBlank()) {
      return true;
    }
    var matcher = LEVELS.matcher(limits);
    return matcher.matches()
        && ownerLevel >= Integer.parseInt(matcher.group(1))
        && ownerLevel <= Integer.parseInt(matcher.group(2));
  }

  private Map<String, Map<String, List<Piece>>> setPool(
      Connection connection, long role, Owner owner, int floor, int ceiling, String grade)
      throws SQLException {
    var owned = new HashSet<String>();
    try (var findItemInfo =
        connection.prepareStatement(
            """
      SELECT i.EquipInfo_EquipmentSetInfoId,i.EquipInfo_EquipPart FROM ItemInfo i JOIN
      (SELECT item_row_id AS rid FROM character_inventory WHERE character_id=? AND stack_count>0
       UNION SELECT equip_id FROM character_equipment WHERE character_id=?) o ON o.rid=i.row_id
      WHERE i.EquipInfo_EquipmentSetInfoId IS NOT NULL
      """)) {
      findItemInfo.setLong(1, role);
      findItemInfo.setLong(2, role);
      try (var rows = findItemInfo.executeQuery()) {
        while (rows.next()) {
          owned.add(rows.getString(1) + "/" + rows.getString(2));
        }
      }
    }
    var out = new TreeMap<String, Map<String, List<Piece>>>();
    // These are statically defined equipment, not random templates that need generated stats.
    try (var statement =
        connection.prepareStatement(
            """
      SELECT i.row_id,i.Id,i.EquipInfo_EquipmentSetInfoId,i.EquipInfo_EquipPart,CAST(i.ItemLevel AS INTEGER),i.EquipInfo_LimitLevel
      FROM ItemInfo i JOIN EquipmentSetInfo e ON e.Id=i.EquipInfo_EquipmentSetInfoId AND e.src_file='Item/EquipmentSetInfo.xml'
      WHERE i.InventoryTab='EQUIPMENT_TAB' AND i.Grade=? AND CAST(i.ItemLevel AS INTEGER) BETWEEN ? AND ?
      AND COALESCE(i.EquipInfo_EquipPart,'')<>'' AND COALESCE(i.StatusCondition_key,'')=''
      AND lower(COALESCE(i.NoDropFromStageClear,'')) NOT IN ('true','1')
      AND lower(COALESCE(i.EquipInfo_IsTemplateItem,'')) NOT IN ('true','1')
      AND (COALESCE(i.EquipInfo_EquipCategory,'')='' OR EXISTS
      (SELECT 1 FROM class_equip_category ce WHERE ce.class_type=? AND ce.category=i.EquipInfo_EquipCategory))
      ORDER BY CAST(i.ItemLevel AS INTEGER) DESC,i.row_id
      """)) {
      statement.setString(1, grade);
      statement.setInt(2, floor);
      statement.setInt(3, ceiling);
      statement.setInt(4, owner.cls());
      int best = -1;
      try (var currentRows = statement.executeQuery()) {
        while (currentRows.next()) {
          int lv = currentRows.getInt(5);
          if (best >= 0 && lv < best) {
            break;
          }

          if (!wearableSetLevel(currentRows.getString(6), owner.level())) {
            continue;
          }
          String set = currentRows.getString(3), part = currentRows.getString(4);
          best = lv;
          var piece =
              new Piece(
                  currentRows.getLong(1),
                  currentRows.getString(2),
                  set,
                  part,
                  lv,
                  owned.contains(set + "/" + part));
          out.computeIfAbsent(set, ignoredSet -> new TreeMap<>())
              .computeIfAbsent(part, ignoredPart -> new ArrayList<>())
              .add(piece);
        }
      }
    }
    return out;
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
    try (var insertSoloLootPity =
        connection.prepareStatement(
            "INSERT INTO solo_loot_pity(character_id,misses) VALUES(?,?) ON CONFLICT(character_id) DO UPDATE SET misses=excluded.misses")) {
      insertSoloLootPity.setLong(1, role);
      insertSoloLootPity.setInt(2, success ? 0 : Math.min(ceiling - 1, old + 1));
      insertSoloLootPity.executeUpdate();
    }
  }
}
