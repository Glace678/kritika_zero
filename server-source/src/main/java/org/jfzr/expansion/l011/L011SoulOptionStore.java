// 【模块职责】管理 L011 灵魂鉴定词条表 l011_soul_options 的权威建表、自动列迁移、按品阶抽取、持久化与已装备灵魂查询。
// 【上游入口与下游输出】0x632F 鉴定与 L011SoulEquipSetStore 共用本存储，L011SoulWireCodec 与 L011SoulPassiveBonusEngine 读取生效词条。
// 【线程模型与不变量】无静态可变业务缓存，写操作在事务内原子提交；单灵魂最多 3 条词条且 stat_key 唯一，属性键对齐原生词典。
// 【安全修改指南（供人类与轻量 AI 阅读）】勿改权威主键 (owner, oid, option_index) 与 UNIQUE(owner, oid, stat_key)；改后跑 L011 全部测试。
package org.jfzr.expansion.l011;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Random;
import java.util.Set;
import java.util.concurrent.ThreadLocalRandom;
import org.jfzr.data.Database;

/**
 * Authoritative persistence store for {@code l011_soul_options} supporting {@code 0x632F} ({@code
 * IdentifySoul}) option generation (1–3 grade-scaled native-stat options), automatic legacy schema
 * migration, and equipped soul projection for {@code 0xE61A} / {@code 0x08E5}.
 */
public final class L011SoulOptionStore {
  public static final int MIN_OPTIONS = 1;
  public static final int MAX_OPTIONS = 3;

  private static final String TABLE_COLUMNS_DDL =
      "(owner INTEGER NOT NULL,"
          + "oid INTEGER NOT NULL,"
          + "option_index INTEGER NOT NULL CHECK(option_index >= 0 AND option_index < "
          + MAX_OPTIONS
          + "),"
          + "stat_key TEXT NOT NULL,"
          + "stat_value REAL NOT NULL,"
          + "active INTEGER NOT NULL DEFAULT 1 CHECK(active IN (0, 1)),"
          + "PRIMARY KEY(owner, oid, option_index),"
          + "UNIQUE(owner, oid, stat_key))";

  public static final String TABLE_DDL =
      "CREATE TABLE IF NOT EXISTS l011_soul_options" + TABLE_COLUMNS_DDL;

  public static final String INDEX_DDL =
      "CREATE INDEX IF NOT EXISTS idx_l011_soul_options_owner ON l011_soul_options(owner, oid)";

  private record StatPoolEntry(
      String statKey, double minBase, double maxBase, double precisionFactor) {}

  private static final List<StatPoolEntry> STAT_POOL =
      List.of(
          new StatPoolEntry("AttackPower", 12.0, 36.0, 1.0),
          new StatPoolEntry("MagicAttackPower", 12.0, 36.0, 1.0),
          new StatPoolEntry("CriticalRating", 20.0, 80.0, 1.0),
          new StatPoolEntry("CriticalDamageRate", 0.010, 0.040, 10000.0),
          new StatPoolEntry("MaxHp", 120.0, 480.0, 1.0),
          new StatPoolEntry("Armor", 15.0, 60.0, 1.0),
          new StatPoolEntry("AttackSpeed", 0.010, 0.035, 10000.0),
          new StatPoolEntry("DamagePlusRate", 0.010, 0.035, 10000.0));

  private static final Set<String> SUPPORTED_STAT_KEYS = buildSupportedStatKeys();

  private L011SoulOptionStore() {}

  private static Set<String> buildSupportedStatKeys() {
    Set<String> keys = new LinkedHashSet<>(STAT_POOL.size() * 2);
    for (StatPoolEntry entry : STAT_POOL) {
      keys.add(entry.statKey());
    }
    return Collections.unmodifiableSet(keys);
  }

  public static Set<String> supportedStatKeys() {
    return SUPPORTED_STAT_KEYS;
  }

  public static boolean isSupportedStatKey(String statKey) {
    return statKey != null && SUPPORTED_STAT_KEYS.contains(statKey.trim());
  }

  /**
   * Single persisted identified option row ({@code optIndex} maps to column {@code option_index}
   * in {@code [0, MAX_OPTIONS)}).
   */
  public record SoulOption(int optIndex, String statKey, double statValue) {
    public SoulOption {
      if (optIndex < 0 || optIndex >= MAX_OPTIONS) {
        throw new IllegalArgumentException(
            "optIndex must be in [0, " + MAX_OPTIONS + "): " + optIndex);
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
    Set<String> columns = readTableColumnsLower(conn, "l011_soul_options");
    if (needsSchemaMigration(conn, columns)) {
      migrateLegacyTable(conn, columns);
    }
  }

  private static Set<String> readTableColumnsLower(Connection conn, String tableName)
      throws SQLException {
    Set<String> cols = new HashSet<>();
    for (String col : L011SoulEquipSetStore.readColumns(conn, tableName)) {
      if (col != null) {
        cols.add(col.toLowerCase(Locale.ROOT));
      }
    }
    return cols;
  }

  private static boolean needsSchemaMigration(Connection conn, Set<String> columns)
      throws SQLException {
    if (columns.contains("opt_index")
        || !columns.contains("option_index")
        || !columns.contains("active")) {
      return true;
    }
    return !hasUniqueStatKeyIndex(conn);
  }

  private static boolean hasUniqueStatKeyIndex(Connection conn) throws SQLException {
    List<String> uniqueIndexes = new ArrayList<>();
    try (Statement st = conn.createStatement();
        ResultSet rs = st.executeQuery("PRAGMA index_list(l011_soul_options)")) {
      while (rs.next()) {
        if (rs.getInt("unique") == 1) {
          uniqueIndexes.add(rs.getString("name"));
        }
      }
    }
    for (String idxName : uniqueIndexes) {
      if (indexColumnsEqual(conn, idxName, List.of("owner", "oid", "stat_key"))) {
        return true;
      }
    }
    return false;
  }

  private static boolean indexColumnsEqual(
      Connection conn, String indexName, List<String> expected) throws SQLException {
    List<String> actual = new ArrayList<>();
    String escaped = indexName.replace("\"", "\"\"");
    try (Statement st = conn.createStatement();
        ResultSet rs = st.executeQuery("PRAGMA index_info(\"" + escaped + "\")")) {
      while (rs.next()) {
        String col = rs.getString("name");
        actual.add(col == null ? "" : col.toLowerCase(Locale.ROOT));
      }
    }
    return actual.equals(expected);
  }

  private static void migrateLegacyTable(Connection conn, Set<String> columns) throws SQLException {
    boolean outerTxn = !conn.getAutoCommit();
    if (!outerTxn) {
      conn.setAutoCommit(false);
    }
    try {
      try (Statement st = conn.createStatement()) {
        st.execute("DROP TABLE IF EXISTS l011_soul_options_v2");
        st.execute("CREATE TABLE l011_soul_options_v2" + TABLE_COLUMNS_DDL);
      }
      copyLegacyRows(conn, columns);
      try (Statement st = conn.createStatement()) {
        st.execute("DROP TABLE l011_soul_options");
        st.execute("ALTER TABLE l011_soul_options_v2 RENAME TO l011_soul_options");
        st.execute(INDEX_DDL);
      }
      L011SoulEquipSetStore.installOptionRevisionTriggers(conn);
      if (!outerTxn) {
        conn.commit();
      }
    } catch (SQLException | RuntimeException ex) {
      if (!outerTxn) {
        rollbackQuietly(conn, ex);
      }
      throw ex;
    } finally {
      if (!outerTxn) {
        conn.setAutoCommit(true);
      }
    }
  }

  private static void copyLegacyRows(Connection conn, Set<String> columns) throws SQLException {
    String orderExpr = resolveLegacyOrderExpr(columns);
    String activeExpr = columns.contains("active") ? "COALESCE(active, 1)" : "1";
    String selectSql =
        "SELECT owner, oid, stat_key, stat_value, " + activeExpr
            + " FROM l011_soul_options ORDER BY owner ASC, oid ASC, " + orderExpr + " ASC, rowid ASC";
    String insertSql =
        "INSERT INTO l011_soul_options_v2(owner, oid, option_index, stat_key, stat_value, active)"
            + " VALUES(?, ?, ?, ?, ?, ?)";
    long curOwner = Long.MIN_VALUE;
    long curOid = Long.MIN_VALUE;
    int nextIndex = 0;
    Set<String> seenKeys = new HashSet<>();
    try (Statement st = conn.createStatement();
        ResultSet rs = st.executeQuery(selectSql);
        PreparedStatement ins = conn.prepareStatement(insertSql)) {
      while (rs.next()) {
        long owner = rs.getLong(1);
        long oid = rs.getLong(2);
        String rawKey = rs.getString(3);
        double value = rs.getDouble(4);
        int active = rs.getInt(5) == 0 ? 0 : 1;
        if (owner != curOwner || oid != curOid) {
          curOwner = owner;
          curOid = oid;
          nextIndex = 0;
          seenKeys.clear();
        }
        if (rawKey == null || rawKey.isBlank() || !Double.isFinite(value)) {
          continue;
        }
        String key = rawKey.trim();
        if (nextIndex >= MAX_OPTIONS || !seenKeys.add(key)) {
          continue;
        }
        ins.setLong(1, owner);
        ins.setLong(2, oid);
        ins.setInt(3, nextIndex++);
        ins.setString(4, key);
        ins.setDouble(5, value);
        ins.setInt(6, active);
        ins.addBatch();
      }
      ins.executeBatch();
    }
  }

  private static String resolveLegacyOrderExpr(Set<String> columns) {
    boolean hasOptIdx = columns.contains("opt_index");
    boolean hasOptionIdx = columns.contains("option_index");
    if (hasOptionIdx && hasOptIdx) {
      return "COALESCE(option_index, opt_index)";
    }
    if (hasOptionIdx) {
      return "option_index";
    }
    if (hasOptIdx) {
      return "opt_index";
    }
    return "rowid";
  }

  private static void rollbackQuietly(Connection conn, Throwable primary) {
    try {
      conn.rollback();
    } catch (SQLException rollbackEx) {
      primary.addSuppressed(rollbackEx);
    }
  }

  private record GradeRollSpec(int minCount, int maxCount, double scale) {}

  private static GradeRollSpec gradeRollSpec(String grade) {
    String normalized = grade == null ? "" : grade.trim().toUpperCase(Locale.ROOT);
    return switch (normalized) {
      case "LOW", "NORMAL", "COMMON" -> new GradeRollSpec(1, 1, 1.0);
      case "MIDDLE", "UNCOMMON", "MAGIC" -> new GradeRollSpec(1, 2, 1.25);
      case "HIGH", "RARE", "UNIQUE" -> new GradeRollSpec(2, 3, 1.6);
      case "LEGEND", "MYTH", "EPIC" -> new GradeRollSpec(3, 3, 2.0);
      default -> new GradeRollSpec(1, 2, 1.0);
    };
  }

  /** Rolls 1–3 distinct identified options according to soul grade using native stat keys. */
  public static List<SoulOption> rollOptionsForGrade(String grade) {
    return rollOptionsForGrade(grade, ThreadLocalRandom.current());
  }

  public static List<SoulOption> rollOptionsForGrade(String grade, Random rng) {
    Random random = rng == null ? ThreadLocalRandom.current() : rng;
    GradeRollSpec spec = gradeRollSpec(grade);
    int span = spec.maxCount() - spec.minCount() + 1;
    int count = spec.minCount() + (span > 1 ? random.nextInt(span) : 0);
    count = Math.max(MIN_OPTIONS, Math.min(MAX_OPTIONS, count));

    List<StatPoolEntry> candidates = new ArrayList<>(STAT_POOL);
    List<SoulOption> rolled = new ArrayList<>(count);
    for (int i = 0; i < count; i++) {
      StatPoolEntry entry = candidates.remove(random.nextInt(candidates.size()));
      double raw = entry.minBase + random.nextDouble() * (entry.maxBase - entry.minBase);
      double scaled = Math.round(raw * spec.scale() * entry.precisionFactor) / entry.precisionFactor;
      double minPositive = 1.0 / entry.precisionFactor;
      rolled.add(new SoulOption(i, entry.statKey, Math.max(scaled, minPositive)));
    }
    return List.copyOf(rolled);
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
    List<SoulOption> result;
    try (Connection conn = db.open()) {
      boolean prevAutoCommit = conn.getAutoCommit();
      conn.setAutoCommit(false);
      try {
        result = identifyAndPersistOptions(conn, owner, oid, grade, rng);
        conn.commit();
      } catch (SQLException | RuntimeException ex) {
        rollbackQuietly(conn, ex);
        throw ex;
      } finally {
        conn.setAutoCommit(prevAutoCommit);
      }
    }
    L011SoulBonusCache.invalidateForCharacter(db, owner);
    return result;
  }

  public static List<SoulOption> identifyAndPersistOptions(
      Connection conn, long owner, long oid, String grade, Random rng) throws SQLException {
    validateOwnerAndOid(owner, oid);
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
    validateOwnerAndOid(owner, oid);
    if (options == null || options.isEmpty() || options.size() > MAX_OPTIONS) {
      throw new IllegalArgumentException(
          "Soul options size must be in [" + MIN_OPTIONS + ", " + MAX_OPTIONS + "]");
    }
    List<String> normalizedKeys = validateDistinctStatKeys(options);
    install(conn);
    deleteOptions(conn, owner, oid);
    String sql =
        "INSERT INTO l011_soul_options(owner, oid, option_index, stat_key, stat_value, active)"
            + " VALUES(?, ?, ?, ?, ?, 1)";
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      for (int i = 0; i < options.size(); i++) {
        ps.setLong(1, owner);
        ps.setLong(2, oid);
        ps.setInt(3, i);
        ps.setString(4, normalizedKeys.get(i));
        ps.setDouble(5, options.get(i).statValue());
        ps.addBatch();
      }
      ps.executeBatch();
    }
  }

  private static List<String> validateDistinctStatKeys(List<SoulOption> options) {
    Set<String> seen = new HashSet<>(options.size() * 2);
    List<String> normalizedKeys = new ArrayList<>(options.size());
    for (SoulOption opt : options) {
      if (opt == null) {
        throw new IllegalArgumentException("Soul option must not be null");
      }
      String key = opt.statKey().trim();
      if (!seen.add(key)) {
        throw new IllegalArgumentException("Duplicate stat_key in soul options: " + key);
      }
      normalizedKeys.add(key);
    }
    return normalizedKeys;
  }

  public static int deleteOptions(Connection conn, long owner, long oid) throws SQLException {
    validateOwnerAndOid(owner, oid);
    if (!L011SoulBonusCache.tableExists(conn, "l011_soul_options")) {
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
    if (!L011SoulBonusCache.tableExists(conn, "l011_soul_options")) {
      return List.of();
    }
    List<SoulOption> out = new ArrayList<>();
    String sql =
        "SELECT option_index, stat_key, stat_value FROM l011_soul_options"
            + " WHERE owner=? AND oid=? AND active=1 ORDER BY option_index ASC";
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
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
    if (!L011SoulBonusCache.tableExists(conn, "l011_soul_options")) {
      return Map.of();
    }
    Map<Long, List<SoulOption>> grouped = new LinkedHashMap<>();
    String sql =
        "SELECT oid, option_index, stat_key, stat_value FROM l011_soul_options"
            + " WHERE owner=? AND active=1 ORDER BY oid ASC, option_index ASC";
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setLong(1, owner);
      try (ResultSet rs = ps.executeQuery()) {
        while (rs.next()) {
          grouped
              .computeIfAbsent(rs.getLong(1), ignored -> new ArrayList<>())
              .add(new SoulOption(rs.getInt(2), rs.getString(3), rs.getDouble(4)));
        }
      }
    }
    Map<Long, List<SoulOption>> immutable = new LinkedHashMap<>(grouped.size() * 2);
    grouped.forEach((k, v) -> immutable.put(k, List.copyOf(v)));
    return Map.copyOf(immutable);
  }

  public static List<PersistedSoul> loadEquippedSouls(Database db, long owner) throws SQLException {
    try (Connection conn = db.open()) {
      return loadSouls(conn, owner, true);
    }
  }

  public static List<PersistedSoul> loadEquippedSouls(Connection conn, long owner)
      throws SQLException {
    return loadSouls(conn, owner, true);
  }

  public static List<PersistedSoul> loadAllSouls(Database db, long owner) throws SQLException {
    try (Connection conn = db.open()) {
      return loadSouls(conn, owner, false);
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
    if (!L011SoulBonusCache.tableExists(conn, "p9_souls")) {
      return List.of();
    }
    Map<Long, List<SoulOption>> optionsByOid = loadOptionsByOwner(conn, owner);
    String sql =
        "SELECT oid, owner, kind, lvl, identified, equipped FROM p9_souls WHERE owner=?"
            + (equippedOnly ? " AND equipped=1" : "") + " ORDER BY oid ASC";
    List<PersistedSoul> souls = new ArrayList<>();
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setLong(1, owner);
      try (ResultSet rs = ps.executeQuery()) {
        while (rs.next()) {
          long oid = rs.getLong(1);
          souls.add(
              new PersistedSoul(
                  oid, rs.getLong(2), rs.getString(3), rs.getInt(4),
                  rs.getInt(5) == 1, rs.getInt(6) == 1,
                  optionsByOid.getOrDefault(oid, List.of())));
        }
      }
    }
    return List.copyOf(souls);
  }

  private static String resolveGradeFromCatalog(Connection conn, long owner, long oid)
      throws SQLException {
    if (!L011SoulBonusCache.tableExists(conn, "p9_souls")
        || !L011SoulBonusCache.tableExists(conn, "SoulInfo")) {
      return "MIDDLE";
    }
    String sql =
        "SELECT si.Grade FROM p9_souls s JOIN SoulInfo si ON si.Id = s.kind"
            + " WHERE s.owner=? AND s.oid=? LIMIT 1";
    String grade = L011SoulEquipSetStore.queryText(conn, sql, owner, oid);
    return (grade != null && !grade.isBlank()) ? grade : "MIDDLE";
  }

  private static void validateOwnerAndOid(long owner, long oid) {
    if (owner <= 0 || oid <= 0) {
      throw new IllegalArgumentException("owner and oid must be > 0: owner=" + owner + ", oid=" + oid);
    }
  }
}
