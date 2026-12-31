// 【模块职责】集中定义 SDB 标量语义类型修正、哈希键保留与表证据等级元数据。
// 【上游入口与下游输出】供 SdbImporter 与战斗/技能/事件服务读取修正后的 f32、u32 及证据等级。
// 【线程模型与不变量】所有目录与方法均为不可变静态函数；不修改原始 SDB 二进制文件。
// 【安全修改指南（供人类与轻量 AI 阅读）】新增修正须附带逆向地址与样本验证，禁止把哈希键误解为浮点。
package org.jfzr.data.sdb;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;

public final class SdbScalarOverrides {
  public static final String TIER_A = "A";
  public static final String TIER_B = "B";
  private static final long SMALL_XML_NEG_INT_MIN = -1_000_000L;

  public static final FieldOverride OVERRIDE_SKILL_EXTRA0 =
      new FieldOverride(
          "SkillList.db",
          "OverrideSkillInfo",
          "SkillDetailInfo.OverrideSkillInfoList[].Extra0",
          "i32",
          "f32",
          TIER_A,
          "IEEE-754 f32 bits in i32 (1166518272 -> 4341.0f); DB drift absent from 0x0059EFA0");

  public static final FieldOverride OVERRIDE_SKILL_EXTRA1 =
      new FieldOverride(
          "SkillList.db",
          "OverrideSkillInfo",
          "SkillDetailInfo.OverrideSkillInfoList[].Extra1",
          "i32",
          "i32",
          TIER_A,
          "Keep as i32 (always 0 in verified SkillList.db)");

  public static final FieldOverride OVERRIDE_SKILL_EXTRA2 =
      new FieldOverride(
          "SkillList.db",
          "OverrideSkillInfo",
          "SkillDetailInfo.OverrideSkillInfoList[].Extra2",
          "i32",
          "i32",
          TIER_A,
          "Keep as i32 (0 or 10000 in verified SkillList.db)");

  public static final FieldOverride EVENT_OPTION_BLOOD_DELTA =
      new FieldOverride(
          "EventOptionInfoList.db",
          "SkillBounsEffectInfo",
          "PassiveEffect.SkillBounsInfos[].BloodDeltaValue",
          "i32",
          "f32",
          TIER_A,
          "IEEE-754 f32 raw bits in i32 (1058642330 -> 0.6f); native 0x00593DE0/0x0059E920");

  public static final FieldOverride PROJECTILE_DEFAULT_STATUS_HASH_KEY =
      new FieldOverride(
          "ProjectileList.db",
          "Projectile",
          "DefaultStatusHash[].key",
          "u32",
          "u32",
          TIER_A,
          "32-bit SDBM hash key; keep unsigned u32 (do not reinterpret as f32)");

  public static final TableEvidence EVENT_OPTION_GROUP_EVIDENCE =
      new TableEvidence(
          "EventOptionGroupInfoList.db",
          "EventOptionGroupInfoList",
          TIER_B,
          "binary_reverse_engineered_zero_tail_gate",
          "836/836 rows zero-tail; server_only_no_client_rtti");

  private static final List<FieldOverride> FIELD_LIST =
      List.of(
          OVERRIDE_SKILL_EXTRA0,
          OVERRIDE_SKILL_EXTRA1,
          OVERRIDE_SKILL_EXTRA2,
          EVENT_OPTION_BLOOD_DELTA,
          PROJECTILE_DEFAULT_STATUS_HASH_KEY);

  private static final Map<String, TableEvidence> TABLE_EVIDENCE = buildTableEvidence();

  private SdbScalarOverrides() {}

  private static Map<String, TableEvidence> buildTableEvidence() {
    Map<String, TableEvidence> map = new LinkedHashMap<>();
    map.put(
        "skilllist",
        new TableEvidence(
            "SkillList.db",
            "Skill",
            TIER_A,
            "native_serialize_with_verified_db_drift_zero_tail_gate",
            "OverrideSkillInfoList[].Extra0 decoded as IEEE-754 f32; Extra1/Extra2 remain i32"));
    map.put(
        "eventoptioninfolist",
        new TableEvidence(
            "EventOptionInfoList.db",
            "EventOptionInfo",
            TIER_A,
            "native_serialize_vtable_zero_tail_gate",
            "PassiveEffect.SkillBounsInfos[].BloodDeltaValue decoded as IEEE-754 f32 raw bits"));
    map.put(
        "projectilelist",
        new TableEvidence(
            "ProjectileList.db",
            "Projectile",
            TIER_A,
            "native_serialize_with_verified_db_drift_zero_tail_gate",
            "DefaultStatusHash[].key remains unsigned u32 SDBM hash"));
    map.put("eventoptiongroupinfolist", EVENT_OPTION_GROUP_EVIDENCE);
    return Map.copyOf(map);
  }

  public record FieldOverride(
      String sdbFile,
      String tableName,
      String fieldPath,
      String rawType,
      String semanticType,
      String evidenceTier,
      String note) {}

  public record TableEvidence(
      String sdbFile,
      String tableName,
      String evidenceTier,
      String provenance,
      String note) {}

  private static float requireFiniteF32(float value, String source) {
    if (!Float.isFinite(value)) {
      throw new IllegalArgumentException("Non-finite f32 value from " + source + ": " + value);
    }
    return value;
  }

  public static float intBitsToF32(int rawBits) {
    return requireFiniteF32(Float.intBitsToFloat(rawBits), "0x" + Integer.toHexString(rawBits));
  }

  public static float decodeF32FromIntBits(String raw) {
    if (raw == null || raw.isBlank()) {
      throw new IllegalArgumentException("Blank raw f32 bit string");
    }
    long parsed = Long.parseLong(raw.trim());
    if (parsed < Integer.MIN_VALUE || parsed > 0xFFFFFFFFL) {
      throw new IllegalArgumentException("Out-of-range 32-bit float bits: " + raw);
    }
    return intBitsToF32((int) parsed);
  }

  public static float decodeSkillOverrideExtra0(int rawBits) {
    return intBitsToF32(rawBits);
  }

  public static float decodeSkillOverrideExtra0(String raw) {
    return decodeF32FromIntBits(raw);
  }

  public static int decodeSkillOverrideExtra1(int rawValue) {
    return rawValue;
  }

  public static int decodeSkillOverrideExtra2(int rawValue) {
    return rawValue;
  }

  public static int decodeSkillOverrideExtraInt(String raw, int fallback) {
    if (raw == null || raw.isBlank()) {
      return fallback;
    }
    return Integer.parseInt(raw.trim());
  }

  public static float decodeBloodDeltaValue(int rawBits) {
    return intBitsToF32(rawBits);
  }

  public static float decodeBloodDeltaValue(String raw) {
    return decodeF32FromIntBits(raw);
  }

  public static long decodeProjectileStatusHashKey(int rawHash) {
    return Integer.toUnsignedLong(rawHash);
  }

  public static long decodeProjectileStatusHashKey(String raw) {
    if (raw == null || raw.isBlank()) {
      throw new IllegalArgumentException("Blank Projectile DefaultStatusHash key");
    }
    String trimmed = raw.trim();
    if (trimmed.startsWith("-")) {
      return Integer.toUnsignedLong(Integer.parseInt(trimmed));
    }
    long parsed = Long.parseLong(trimmed);
    if (parsed < 0L || parsed > 0xFFFFFFFFL) {
      throw new IllegalArgumentException("Out-of-range u32 hash key: " + raw);
    }
    return parsed;
  }

  public static float readSkillOverrideExtra0(ResultSet rs, String column) throws SQLException {
    String raw = rs.getString(column);
    if (raw == null || raw.isBlank()) {
      return 0.0f;
    }
    return parseFloatOrBits(raw, false);
  }

  public static float readBloodDeltaValue(ResultSet rs, String column) throws SQLException {
    String raw = rs.getString(column);
    if (raw == null || raw.isBlank()) {
      return 0.0f;
    }
    return parseFloatOrBits(raw, true);
  }

  public static long readProjectileStatusHashKey(ResultSet rs, String column) throws SQLException {
    String raw = rs.getString(column);
    if (raw == null || raw.isBlank()) {
      return 0L;
    }
    return decodeProjectileStatusHashKey(raw);
  }

  public static String normalizeImportedValue(String tableName, String columnName, String rawValue) {
    if (rawValue == null || rawValue.isBlank() || tableName == null || columnName == null) {
      return rawValue;
    }
    String table = normalizeKey(tableName);
    String col = columnName.trim().toLowerCase(Locale.ROOT);
    if (isOverrideSkillTable(table) && col.endsWith("extra0")) {
      return Float.toString(parseFloatOrBits(rawValue, false));
    }
    if (isBloodDeltaTable(table) && col.endsWith("blooddeltavalue")) {
      return Float.toString(parseFloatOrBits(rawValue, true));
    }
    if (isProjectileTable(table) && col.contains("defaultstatushash") && col.endsWith("key")) {
      return Long.toUnsignedString(decodeProjectileStatusHashKey(rawValue));
    }
    return rawValue;
  }

  private static float parseFloatOrBits(String raw, boolean keepSmallXmlInt) {
    String trimmed = raw.trim();
    if (trimmed.indexOf('.') >= 0
        || trimmed.indexOf('e') >= 0
        || trimmed.indexOf('E') >= 0
        || trimmed.endsWith("f")
        || trimmed.endsWith("F")) {
      String numeric = trimmed.replaceAll("[fF]$", "");
      return requireFiniteF32(Float.parseFloat(numeric), raw);
    }
    long parsed = Long.parseLong(trimmed);
    if (parsed < Integer.MIN_VALUE || parsed > 0xFFFFFFFFL) {
      throw new IllegalArgumentException("Out-of-range 32-bit scalar: " + raw);
    }
    int bits = (int) parsed;
    if (bits == 0) {
      return 0.0f;
    }
    int exponent = (bits >>> 23) & 0xFF;
    boolean positiveSmallXmlInt = parsed > 0L && parsed <= Integer.MAX_VALUE && exponent == 0;
    boolean negativeSmallXmlInt = parsed < 0L && parsed >= SMALL_XML_NEG_INT_MIN;
    if (keepSmallXmlInt && (positiveSmallXmlInt || negativeSmallXmlInt)) {
      return (float) parsed;
    }
    return intBitsToF32(bits);
  }

  public static String evidenceTierOf(String sdbOrTable) {
    Optional<TableEvidence> evidence = tableEvidence(sdbOrTable);
    if (evidence.isPresent()) {
      return evidence.get().evidenceTier();
    }
    return "UNKNOWN";
  }

  public static Optional<TableEvidence> tableEvidence(String sdbOrTable) {
    if (sdbOrTable == null || sdbOrTable.isBlank()) {
      return Optional.empty();
    }
    String key = normalizeKey(sdbOrTable);
    TableEvidence direct = TABLE_EVIDENCE.get(key);
    if (direct != null) {
      return Optional.of(direct);
    }
    for (TableEvidence item : TABLE_EVIDENCE.values()) {
      if (normalizeKey(item.tableName()).equals(key)) {
        return Optional.of(item);
      }
    }
    return Optional.empty();
  }

  public static Optional<FieldOverride> fieldOverride(String tableOrDb, String fieldOrColumn) {
    if (tableOrDb == null || fieldOrColumn == null) {
      return Optional.empty();
    }
    String table = normalizeKey(tableOrDb);
    String field = fieldOrColumn.trim().toLowerCase(Locale.ROOT);
    for (FieldOverride item : FIELD_LIST) {
      boolean sameTable =
          normalizeKey(item.sdbFile()).equals(table) || normalizeKey(item.tableName()).equals(table);
      String leaf = item.fieldPath().substring(item.fieldPath().lastIndexOf('.') + 1).toLowerCase(Locale.ROOT);
      if (sameTable && (item.fieldPath().toLowerCase(Locale.ROOT).equals(field) || leaf.equals(field))) {
        return Optional.of(item);
      }
    }
    return Optional.empty();
  }

  public static String semanticTypeOf(String tableOrDb, String fieldOrColumn, String defaultType) {
    Optional<FieldOverride> override = fieldOverride(tableOrDb, fieldOrColumn);
    if (override.isPresent()) {
      return override.get().semanticType();
    }
    return defaultType;
  }

  public static boolean isF32BitsInI32(String tableOrDb, String fieldOrColumn) {
    Optional<FieldOverride> override = fieldOverride(tableOrDb, fieldOrColumn);
    return override.isPresent()
        && "i32".equals(override.get().rawType())
        && "f32".equals(override.get().semanticType());
  }

  public static boolean isUnsignedHashKey(String tableOrDb, String fieldOrColumn) {
    Optional<FieldOverride> override = fieldOverride(tableOrDb, fieldOrColumn);
    return override.isPresent() && "u32".equals(override.get().semanticType());
  }

  public static Map<String, TableEvidence> allTableEvidence() {
    return TABLE_EVIDENCE;
  }

  public static List<FieldOverride> allFieldOverrides() {
    return FIELD_LIST;
  }

  public static void ensureMetadataTable(Connection connection) throws SQLException {
    try (Statement stmt = connection.createStatement()) {
      stmt.execute(
          "CREATE TABLE IF NOT EXISTS sdb_loader_metadata ("
              + "table_name TEXT PRIMARY KEY, sdb_file TEXT NOT NULL, "
              + "evidence_tier TEXT NOT NULL, provenance TEXT NOT NULL, note TEXT NOT NULL)");
      stmt.execute(
          "CREATE TABLE IF NOT EXISTS sdb_field_type_override ("
              + "table_name TEXT NOT NULL, field_path TEXT NOT NULL, sdb_file TEXT NOT NULL, "
              + "raw_type TEXT NOT NULL, semantic_type TEXT NOT NULL, "
              + "evidence_tier TEXT NOT NULL, note TEXT NOT NULL, "
              + "PRIMARY KEY(table_name, field_path))");
    }
    upsertTableEvidence(connection);
    upsertFieldOverrides(connection);
  }

  private static void upsertTableEvidence(Connection connection) throws SQLException {
    String sql =
        "INSERT INTO sdb_loader_metadata(table_name,sdb_file,evidence_tier,provenance,note) "
            + "VALUES(?,?,?,?,?) ON CONFLICT(table_name) DO UPDATE SET "
            + "sdb_file=excluded.sdb_file, evidence_tier=excluded.evidence_tier, "
            + "provenance=excluded.provenance, note=excluded.note";
    try (PreparedStatement ps = connection.prepareStatement(sql)) {
      for (TableEvidence item : TABLE_EVIDENCE.values()) {
        ps.setString(1, item.tableName());
        ps.setString(2, item.sdbFile());
        ps.setString(3, item.evidenceTier());
        ps.setString(4, item.provenance());
        ps.setString(5, item.note());
        ps.addBatch();
      }
      ps.executeBatch();
    }
  }

  private static void upsertFieldOverrides(Connection connection) throws SQLException {
    String sql =
        "INSERT INTO sdb_field_type_override(table_name,field_path,sdb_file,raw_type,semantic_type,evidence_tier,note) "
            + "VALUES(?,?,?,?,?,?,?) ON CONFLICT(table_name,field_path) DO UPDATE SET "
            + "sdb_file=excluded.sdb_file, raw_type=excluded.raw_type, "
            + "semantic_type=excluded.semantic_type, evidence_tier=excluded.evidence_tier, "
            + "note=excluded.note";
    try (PreparedStatement ps = connection.prepareStatement(sql)) {
      for (FieldOverride item : FIELD_LIST) {
        ps.setString(1, item.tableName());
        ps.setString(2, item.fieldPath());
        ps.setString(3, item.sdbFile());
        ps.setString(4, item.rawType());
        ps.setString(5, item.semanticType());
        ps.setString(6, item.evidenceTier());
        ps.setString(7, item.note());
        ps.addBatch();
      }
      ps.executeBatch();
    }
  }

  private static String normalizeKey(String name) {
    String lower = name.trim().toLowerCase(Locale.ROOT);
    int slash = Math.max(lower.lastIndexOf('/'), lower.lastIndexOf('\\'));
    if (slash >= 0) {
      lower = lower.substring(slash + 1);
    }
    if (lower.endsWith(".db")) {
      lower = lower.substring(0, lower.length() - 3);
    }
    return lower;
  }

  private static boolean isOverrideSkillTable(String key) {
    return "overrideskillinfo".equals(key) || "skilllist".equals(key);
  }

  private static boolean isBloodDeltaTable(String key) {
    return "skillbounseffectinfo".equals(key)
        || "eventoptioninfolist".equals(key)
        || "eventoptioninfo".equals(key);
  }

  private static boolean isProjectileTable(String key) {
    return "projectile".equals(key) || "projectilelist".equals(key);
  }
}
