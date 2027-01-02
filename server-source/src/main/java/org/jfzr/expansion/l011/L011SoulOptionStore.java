// 【模块职责】管理 L011 灵魂鉴定词条表 l011_soul_options 的建表、按品阶抽取、持久化与已装备灵魂查询。
// 【上游入口与下游输出】0x632F 鉴定流程调用本存储落库 1–3 条词条，L011SoulWireCodec 读取生成真实 IdentifiedOptions。
// 【线程模型与不变量】无静态可变业务缓存，写操作全部在 SQLite 事务内原子提交；同一灵魂词条键不重复。
// 【安全修改指南（供人类与轻量 AI 阅读）】勿改表结构主键 (owner, oid, opt_index)；修改后运行 L011SoulProtocolWireTest。
package org.jfzr.expansion.l011;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Random;
import java.util.concurrent.ThreadLocalRandom;
import org.jfzr.data.Database;
import org.jfzr.feature.WriteTxn;

/**
 * Persistence store for {@code l011_soul_options} supporting {@code 0x632F} ({@code IdentifySoul})
 * option generation (1–3 grade-scaled options) and equipped soul projection for {@code 0xE61A} /
 * {@code 0x08E5}.
 */
public final class L011SoulOptionStore {
  public static final String TABLE_DDL =
      "CREATE TABLE IF NOT EXISTS l011_soul_options("
          + "owner INTEGER,"
          + "oid INTEGER,"
          + "opt_index INTEGER,"
          + "stat_key TEXT NOT NULL,"
          + "stat_value REAL NOT NULL,"
          + "PRIMARY KEY(owner, oid, opt_index))";

  public static final String INDEX_DDL =
      "CREATE INDEX IF NOT EXISTS idx_l011_soul_options_owner ON l011_soul_options(owner, oid)";

  public static final int MIN_OPTIONS = 1;
  public static final int MAX_OPTIONS = 3;

  private record StatPoolEntry(String statKey, double minBase, double maxBase) {}

  private record GradeRollRule(int minCount, int maxCount, double scale) {}

  private static final List<StatPoolEntry> STAT_POOL =
      List.of(
          new StatPoolEntry("AttackPower", 12.0, 36.0),
          new StatPoolEntry("MagicPower", 12.0, 36.0),
          new StatPoolEntry("CritRate", 1.0, 4.5),
          new StatPoolEntry("CriticalDamage", 3.0, 12.0),
          new StatPoolEntry("MaxHp", 120.0, 480.0),
          new StatPoolEntry("Defense", 15.0, 60.0),
          new StatPoolEntry("AttackSpeed", 1.0, 3.5),
          new StatPoolEntry("ElementalDamage", 2.0, 8.0));

  private L011SoulOptionStore() {}

  public record SoulOption(int optIndex, String statKey, double statValue) {
    public SoulOption {
      if (optIndex < 0) {
        throw new IllegalArgumentException("optIndex must be >= 0: " + optIndex);
      }
      if (statKey == null || statKey.isBlank()) {
        throw new IllegalArgumentException("statKey must not be blank");
      }
      if (!Double.isFinite(statValue)) {
        throw new IllegalArgumentException("statValue must be finite: " + statValue);
      }
    }
  }

  public record PersistedSoul(
      long oid,
      long owner,
      String kind,
      int level,
      boolean identified,
      boolean equipped,
      List<SoulOption> options) {
    public PersistedSoul {
      options = options == null ? List.of() : List.copyOf(options);
    }
  }

  public static void install(Database db) throws SQLException {
    if (db == null) {
      throw new IllegalArgumentException("Database must not be null");
    }
    try (Connection conn = db.open()) {
      install(conn);
    }
  }

  public static void install(Connection conn) throws SQLException {
    if (conn == null) {
      throw new IllegalArgumentException("Connection must not be null");
    }
    try (Statement st = conn.createStatement()) {
      st.execute(TABLE_DDL);
      st.execute(INDEX_DDL);
    }
  }

  /**
   * Rolls 1–3 distinct identified options according to soul grade.
   *
   * <ul>
   *   <li>{@code LOW} / {@code NORMAL} / {@code COMMON}: 1 option (1.0x)
   *   <li>{@code MIDDLE} / {@code UNCOMMON} / {@code MAGIC}: 1–2 options (1.25x)
   *   <li>{@code HIGH} / {@code RARE} / {@code UNIQUE}: 2–3 options (1.6x)
   *   <li>{@code LEGEND} / {@code LEGENDARY} / {@code MYTH} / {@code MYTHIC} / {@code EPIC}: 3
   *       options (2.0x)
   * </ul>
   */
  public static List<SoulOption> rollOptionsForGrade(String grade) {
    return rollOptionsForGrade(grade, ThreadLocalRandom.current());
  }

  public static List<SoulOption> rollOptionsForGrade(String grade, Random rng) {
    Random random = rng == null ? ThreadLocalRandom.current() : rng;
    GradeRollRule rule = resolveGradeRule(grade);
    int count =
        rule.minCount == rule.maxCount
            ? rule.minCount
            : rule.minCount + random.nextInt(rule.maxCount - rule.minCount + 1);
    count = Math.max(MIN_OPTIONS, Math.min(MAX_OPTIONS, count));

    List<StatPoolEntry> candidates = new ArrayList<>(STAT_POOL);
    List<SoulOption> rolled = new ArrayList<>(count);
    for (int i = 0; i < count; i++) {
      int pick = random.nextInt(candidates.size());
      StatPoolEntry entry = candidates.remove(pick);
      double raw = entry.minBase + random.nextDouble() * (entry.maxBase - entry.minBase);
      double scaled = Math.round(raw * rule.scale * 10.0) / 10.0;
      rolled.add(new SoulOption(i, entry.statKey, scaled));
    }
    return List.copyOf(rolled);
  }

  private static String normalizeGrade(String grade) {
    return grade == null ? "" : grade.trim().toUpperCase(Locale.ROOT);
  }

  private static GradeRollRule resolveGradeRule(String grade) {
    return switch (normalizeGrade(grade)) {
      case "LOW", "NORMAL", "COMMON" -> new GradeRollRule(1, 1, 1.0);
      case "MIDDLE", "UNCOMMON", "MAGIC" -> new GradeRollRule(1, 2, 1.25);
      case "HIGH", "RARE", "UNIQUE" -> new GradeRollRule(2, 3, 1.6);
      case "LEGEND", "LEGENDARY", "MYTH", "MYTHIC", "EPIC" -> new GradeRollRule(3, 3, 2.0);
      default -> new GradeRollRule(1, 2, 1.0);
    };
  }

  /**
   * Idempotently rolls and persists 1–3 identified options for {@code (owner, oid)}. If options
   * already exist for that soul, returns the existing rows without overwriting.
   */
  public static List<SoulOption> identifyAndPersistOptions(
      Database db, long owner, long oid, String grade, Random rng) throws SQLException {
    if (db == null) {
      throw new IllegalArgumentException("Database must not be null");
    }
    validateOwnerAndOid(owner, oid);
    try (Connection conn = db.open();
        WriteTxn tx = WriteTxn.withFiveSecondWait(conn)) {
      List<SoulOption> result = identifyAndPersistOptions(conn, owner, oid, grade, rng);
      tx.commit();
      return result;
    }
  }

  public static List<SoulOption> identifyAndPersistOptions(
      Connection conn, long owner, long oid, String grade, Random rng) throws SQLException {
    validateConnection(conn);
    validateOwnerAndOid(owner, oid);
    requireSoulOwnership(conn, owner, oid);
    install(conn);
    List<SoulOption> existing = loadOptions(conn, owner, oid);
    if (!existing.isEmpty()) {
      return existing;
    }
    String resolvedGrade =
        (grade != null && !grade.isBlank()) ? grade : resolveGradeFromCatalog(conn, owner, oid);
    List<SoulOption> rolled = rollOptionsForGrade(resolvedGrade, rng);
    saveOptions(conn, owner, oid, rolled);
    return rolled;
  }

  public static void saveOptions(
      Connection conn, long owner, long oid, List<SoulOption> options) throws SQLException {
    validateConnection(conn);
    validateOwnerAndOid(owner, oid);
    if (options == null || options.isEmpty() || options.size() > MAX_OPTIONS) {
      throw new IllegalArgumentException(
          "Soul options size must be in [" + MIN_OPTIONS + ", " + MAX_OPTIONS + "]");
    }
    requireSoulOwnership(conn, owner, oid);
    install(conn);
    deleteOptions(conn, owner, oid);
    try (PreparedStatement ps =
        conn.prepareStatement(
            "INSERT INTO l011_soul_options(owner, oid, opt_index, stat_key, stat_value)"
                + " VALUES(?, ?, ?, ?, ?)")) {
      for (int i = 0; i < options.size(); i++) {
        SoulOption opt = options.get(i);
        if (opt == null) {
          throw new IllegalArgumentException("Soul option must not be null");
        }
        ps.setLong(1, owner);
        ps.setLong(2, oid);
        ps.setInt(3, i);
        ps.setString(4, opt.statKey());
        ps.setDouble(5, opt.statValue());
        ps.addBatch();
      }
      ps.executeBatch();
    }
  }

  public static int deleteOptions(Connection conn, long owner, long oid) throws SQLException {
    validateOwnerAndOid(owner, oid);
    if (!tableExists(conn, "l011_soul_options")) {
      return 0;
    }
    try (PreparedStatement ps =
        conn.prepareStatement("DELETE FROM l011_soul_options WHERE owner=? AND oid=?")) {
      ps.setLong(1, owner);
      ps.setLong(2, oid);
      return ps.executeUpdate();
    }
  }

  public static List<SoulOption> loadOptions(Database db, long owner, long oid)
      throws SQLException {
    try (Connection conn = db.open()) {
      return loadOptions(conn, owner, oid);
    }
  }

  public static List<SoulOption> loadOptions(Connection conn, long owner, long oid)
      throws SQLException {
    validateOwnerAndOid(owner, oid);
    if (!tableExists(conn, "l011_soul_options")) {
      return List.of();
    }
    List<SoulOption> out = new ArrayList<>();
    try (PreparedStatement ps =
        conn.prepareStatement(
            "SELECT opt_index, stat_key, stat_value FROM l011_soul_options"
                + " WHERE owner=? AND oid=? ORDER BY opt_index ASC")) {
      ps.setLong(1, owner);
      ps.setLong(2, oid);
      try (ResultSet rs = ps.executeQuery()) {
        while (rs.next()) {
          out.add(new SoulOption(rs.getInt(1), rs.getString(2), rs.getDouble(3)));
        }
      }
    }
    return List.copyOf(out);
  }

  public static Map<Long, List<SoulOption>> loadOptionsByOwner(Connection conn, long owner)
      throws SQLException {
    if (owner <= 0) {
      throw new IllegalArgumentException("owner must be > 0: " + owner);
    }
    if (!tableExists(conn, "l011_soul_options")) {
      return Map.of();
    }
    Map<Long, List<SoulOption>> grouped = new LinkedHashMap<>();
    try (PreparedStatement ps =
        conn.prepareStatement(
            "SELECT oid, opt_index, stat_key, stat_value FROM l011_soul_options"
                + " WHERE owner=? ORDER BY oid ASC, opt_index ASC")) {
      ps.setLong(1, owner);
      try (ResultSet rs = ps.executeQuery()) {
        while (rs.next()) {
          long oid = rs.getLong(1);
          grouped
              .computeIfAbsent(oid, ignored -> new ArrayList<>())
              .add(new SoulOption(rs.getInt(2), rs.getString(3), rs.getDouble(4)));
        }
      }
    }
    Map<Long, List<SoulOption>> immutable = new LinkedHashMap<>(grouped.size() * 2);
    for (Map.Entry<Long, List<SoulOption>> e : grouped.entrySet()) {
      immutable.put(e.getKey(), List.copyOf(e.getValue()));
    }
    return Map.copyOf(immutable);
  }

  public static List<PersistedSoul> loadEquippedSouls(Database db, long owner) throws SQLException {
    try (Connection conn = db.open()) {
      return loadEquippedSouls(conn, owner);
    }
  }

  public static List<PersistedSoul> loadEquippedSouls(Connection conn, long owner)
      throws SQLException {
    return loadSouls(conn, owner, true);
  }

  public static List<PersistedSoul> loadAllSouls(Database db, long owner) throws SQLException {
    try (Connection conn = db.open()) {
      return loadAllSouls(conn, owner);
    }
  }

  public static List<PersistedSoul> loadAllSouls(Connection conn, long owner) throws SQLException {
    return loadSouls(conn, owner, false);
  }

  private static List<PersistedSoul> loadSouls(
      Connection conn, long owner, boolean equippedOnly) throws SQLException {
    if (owner <= 0) {
      throw new IllegalArgumentException("owner must be > 0: " + owner);
    }
    if (!tableExists(conn, "p9_souls")) {
      return List.of();
    }
    Map<Long, List<SoulOption>> optionsByOid = loadOptionsByOwner(conn, owner);
    String sql =
        "SELECT oid, owner, kind, lvl, identified, equipped FROM p9_souls WHERE owner=?"
            + (equippedOnly ? " AND equipped=1" : "")
            + " ORDER BY oid ASC";
    List<PersistedSoul> souls = new ArrayList<>();
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setLong(1, owner);
      try (ResultSet rs = ps.executeQuery()) {
        while (rs.next()) {
          long oid = rs.getLong(1);
          souls.add(
              new PersistedSoul(
                  oid,
                  rs.getLong(2),
                  rs.getString(3),
                  rs.getInt(4),
                  rs.getInt(5) == 1,
                  rs.getInt(6) == 1,
                  optionsByOid.getOrDefault(oid, List.of())));
        }
      }
    }
    return List.copyOf(souls);
  }

  private static String resolveGradeFromCatalog(Connection conn, long owner, long oid)
      throws SQLException {
    if (!tableExists(conn, "p9_souls") || !tableExists(conn, "SoulInfo")) {
      return "MIDDLE";
    }
    try (PreparedStatement ps =
        conn.prepareStatement(
            "SELECT si.Grade FROM p9_souls s JOIN SoulInfo si ON si.Id = s.kind"
                + " WHERE s.owner=? AND s.oid=? LIMIT 1")) {
      ps.setLong(1, owner);
      ps.setLong(2, oid);
      try (ResultSet rs = ps.executeQuery()) {
        if (rs.next()) {
          String grade = rs.getString(1);
          if (grade != null && !grade.isBlank()) {
            return grade;
          }
        }
      }
    }
    return "MIDDLE";
  }

  private static boolean tableExists(Connection conn, String tableName) throws SQLException {
    try (PreparedStatement ps =
        conn.prepareStatement(
            "SELECT 1 FROM sqlite_master WHERE type='table' AND name=? LIMIT 1")) {
      ps.setString(1, tableName);
      try (ResultSet rs = ps.executeQuery()) {
        return rs.next();
      }
    }
  }

  private static void requireSoulOwnership(Connection conn, long owner, long oid)
      throws SQLException {
    if (!hasOwnedSoul(conn, owner, oid)) {
      throw new IllegalStateException(
          "Soul ownership verification failed for owner=" + owner + ", oid=" + oid);
    }
  }

  private static boolean hasOwnedSoul(Connection conn, long owner, long oid) throws SQLException {
    if (!tableExists(conn, "p9_souls")) {
      return false;
    }
    try (PreparedStatement ps =
        conn.prepareStatement("SELECT 1 FROM p9_souls WHERE owner = ? AND oid = ? LIMIT 1")) {
      ps.setLong(1, owner);
      ps.setLong(2, oid);
      try (ResultSet rs = ps.executeQuery()) {
        return rs.next();
      }
    }
  }

  private static void validateConnection(Connection conn) {
    if (conn == null) {
      throw new IllegalArgumentException("Connection must not be null");
    }
  }

  private static void validateOwnerAndOid(long owner, long oid) {
    if (owner <= 0) {
      throw new IllegalArgumentException("owner must be > 0: " + owner);
    }
    if (oid <= 0) {
      throw new IllegalArgumentException("oid must be > 0: " + oid);
    }
  }
}
