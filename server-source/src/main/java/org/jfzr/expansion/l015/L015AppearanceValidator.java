// 【模块职责】校验变身外观的职业/性别兼容性、解析 ItemInfo 真实外观与时长配置，并过滤过期 p3_worn 外观投影。
// 【上下游】仅供同包 L015AppearanceCollectionHandler 调用；只读查询 game_character、ClassInfo、ItemInfo 与 character_inventory。
// 【线程模型与不变量】所有方法纯只读无副作用；缺省时长配置时告警并回退显式常量，绝不静默回退为永久有效。
// 【验证入口】执行 L015AppearanceCollectionTest 覆盖跨职业/跨性别拦截、配置解析与 p3_worn 过期过滤。

package org.jfzr.expansion.l015;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.time.format.DateTimeParseException;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import org.jfzr.feature.Phase3Gear;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

final class L015AppearanceValidator {
  private static final Logger LOG = LoggerFactory.getLogger(L015AppearanceValidator.class);

  private static final Set<String> APPEARANCE_PARAM_KEYS =
      Set.of("TransformId", "AppearanceId", "AppearanceChangeId", "CollectionId");
  private static final Set<String> DURATION_PARAM_KEYS =
      Set.of("Duration", "DurationSec", "DurationSeconds", "ExpireSeconds", "PeriodSec", "TimeSec");
  private static final Set<String> CLASS_PARAM_KEYS =
      Set.of("ClassType", "LimitClass", "RequiredClass");
  private static final Set<String> GENDER_PARAM_KEYS =
      Set.of("Gender", "LimitGender", "RequiredGender");

  record CharacterProfile(
      long owner,
      long accountId,
      int classId,
      int gender,
      String classCode,
      String baseClass,
      Set<String> equipCategories) {}

  record ResolvedTransformItem(
      String itemId, String appearanceId, long durationSeconds, int registerType) {}

  private L015AppearanceValidator() {}

  static CharacterProfile loadCharacterProfile(Connection conn, long owner) throws SQLException {
    boolean hasClassId = hasColumn(conn, "game_character", "class_id");
    boolean hasGender = hasColumn(conn, "game_character", "gender");
    String sql =
        "SELECT account_id"
            + (hasClassId ? ", coalesce(class_id, 0)" : ", 0")
            + (hasGender ? ", coalesce(gender, 0)" : ", 0")
            + " FROM game_character WHERE id=?";
    long accountId;
    int classId;
    int gender;
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setLong(1, owner);
      try (ResultSet rs = ps.executeQuery()) {
        if (!rs.next()) {
          throw new IllegalArgumentException("Character not found: " + owner);
        }
        accountId = rs.getLong(1);
        classId = rs.getInt(2);
        gender = rs.getInt(3);
      }
    }
    if (accountId <= 0L) {
      throw new IllegalArgumentException("Invalid account for character: " + owner);
    }
    return enrichWithClassInfo(conn, owner, accountId, classId, gender);
  }

  static void verifyClassAndGenderCompatibility(
      Connection conn, CharacterProfile profile, String appearanceId, String sourceItemId)
      throws SQLException {
    if (L015AppearanceCollectionStore.tableExists(conn, "ItemInfo")) {
      verifyItemInfoRestrictions(conn, profile, appearanceId);
      if (sourceItemId != null && !sourceItemId.equals(appearanceId)) {
        verifyItemInfoRestrictions(conn, profile, sourceItemId);
      }
    }
    verifyTokenRestrictions(conn, profile, appearanceId);
  }

  static ResolvedTransformItem resolveTransformItem(
      Connection conn, String consumedItemId, boolean requireDuration) throws SQLException {
    String appearanceId = null;
    long durationSec = -1L;
    int registerType = L015AppearanceCollectionStore.REGISTER_TYPE_TRANSFORM;
    if (L015AppearanceCollectionStore.tableExists(conn, "ItemInfo")
        && hasColumn(conn, "ItemInfo", "UsableInfo_Params_key")
        && hasColumn(conn, "ItemInfo", "UsableInfo_Params_value")) {
      Map<String, String> params = loadItemParams(conn, consumedItemId);
      appearanceId = firstMatchingParam(params, APPEARANCE_PARAM_KEYS);
      String rawDuration = firstMatchingParam(params, DURATION_PARAM_KEYS);
      durationSec = parsePositiveDuration(rawDuration);
      String rawType = params.get("RegisterType");
      if ("1".equals(rawType) || "VEHICLE".equalsIgnoreCase(rawType)) {
        registerType = L015AppearanceCollectionStore.REGISTER_TYPE_VEHICLE;
      }
    }
    if (appearanceId == null || appearanceId.isBlank()) {
      LOG.warn("ItemInfo lacks transform appearance mapping for {}; using itemId fallback", consumedItemId);
      appearanceId = consumedItemId;
    }
    if (requireDuration && durationSec <= 0L) {
      LOG.warn(
          "ItemInfo lacks valid duration for {}; falling back to {}s (never permanent)",
          consumedItemId,
          L015AppearanceCollectionStore.DEFAULT_TEMP_DURATION_SECONDS);
      durationSec = L015AppearanceCollectionStore.DEFAULT_TEMP_DURATION_SECONDS;
    }
    return new ResolvedTransformItem(consumedItemId, appearanceId, durationSec, registerType);
  }

  static List<Phase3Gear.Worn> filterActiveWornVisuals(
      Connection conn, long owner, List<Phase3Gear.Worn> wornItems, long nowEpochSec)
      throws SQLException {
    if (wornItems == null || wornItems.isEmpty()) {
      return List.of();
    }
    if (!L015AppearanceCollectionStore.tableExists(conn, "character_inventory")
        || !hasColumn(conn, "character_inventory", "expire_time")) {
      return List.copyOf(wornItems);
    }
    Map<Long, String> expireByInstance = loadWornExpireTimes(conn, owner);
    List<Phase3Gear.Worn> active = new ArrayList<>(wornItems.size());
    for (Phase3Gear.Worn item : wornItems) {
      String expireRaw = expireByInstance.get(item.instance());
      if (!isTimestampExpired(expireRaw, nowEpochSec)) {
        active.add(item);
      }
    }
    return List.copyOf(active);
  }

  private static CharacterProfile enrichWithClassInfo(
      Connection conn, long owner, long accountId, int classId, int gender) throws SQLException {
    if (classId <= 0 || !L015AppearanceCollectionStore.tableExists(conn, "ClassInfo")) {
      return new CharacterProfile(owner, accountId, classId, gender, "", "", Set.of());
    }
    boolean hasBase = hasColumn(conn, "ClassInfo", "BaseClass");
    boolean hasEquipCat = hasColumn(conn, "ClassInfo", "EquipCategories");
    String sql =
        "SELECT coalesce(Id,'')"
            + (hasBase ? ", coalesce(BaseClass,'')" : ", ''")
            + (hasEquipCat ? ", coalesce(EquipCategories,'')" : ", ''")
            + " FROM ClassInfo WHERE CAST(ClassType AS INTEGER)=? LIMIT 1";
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setInt(1, classId);
      try (ResultSet rs = ps.executeQuery()) {
        if (!rs.next()) {
          return new CharacterProfile(owner, accountId, classId, gender, "", "", Set.of());
        }
        String classCode = rs.getString(1);
        String baseClass = rs.getString(2);
        Set<String> cats = splitPipeTokens(rs.getString(3));
        return new CharacterProfile(owner, accountId, classId, gender, classCode, baseClass, cats);
      }
    }
  }

  private static void verifyItemInfoRestrictions(
      Connection conn, CharacterProfile profile, String itemKey) throws SQLException {
    if (hasColumn(conn, "ItemInfo", "UsableInfo_Params_key")
        && hasColumn(conn, "ItemInfo", "UsableInfo_Params_value")) {
      Map<String, String> params = loadItemParams(conn, itemKey);
      String classReq = firstMatchingParam(params, CLASS_PARAM_KEYS);
      if (classReq != null && !matchesClassRequirement(profile, classReq)) {
        throw new IllegalArgumentException("Appearance class mismatch: " + classReq);
      }
      String genderReq = firstMatchingParam(params, GENDER_PARAM_KEYS);
      if (genderReq != null && !matchesGenderRequirement(profile.gender(), genderReq)) {
        throw new IllegalArgumentException("Appearance gender mismatch: " + genderReq);
      }
    }
    if (hasColumn(conn, "ItemInfo", "EquipInfo_EquipCategory") && !profile.equipCategories().isEmpty()) {
      String sql = "SELECT EquipInfo_EquipCategory FROM ItemInfo WHERE Id=? LIMIT 1";
      try (PreparedStatement ps = conn.prepareStatement(sql)) {
        ps.setString(1, itemKey);
        try (ResultSet rs = ps.executeQuery()) {
          if (rs.next()) {
            String cat = rs.getString(1);
            if (cat != null && !cat.isBlank() && !profile.equipCategories().contains(cat)) {
              throw new IllegalArgumentException("Appearance equip category mismatch: " + cat);
            }
          }
        }
      }
    }
  }

  private static void verifyTokenRestrictions(
      Connection conn, CharacterProfile profile, String appearanceId) throws SQLException {
    String upper = appearanceId.toUpperCase(Locale.ROOT);
    List<String> tokens = Arrays.asList(upper.split("[^A-Z0-9]+"));
    if (profile.gender() == 1 && tokens.contains("FEMALE")) {
      throw new IllegalArgumentException("Female-only appearance rejected for male character");
    }
    if (profile.gender() == 2 && tokens.contains("MALE")) {
      throw new IllegalArgumentException("Male-only appearance rejected for female character");
    }
    if (profile.classCode().isBlank() || !L015AppearanceCollectionStore.tableExists(conn, "ClassInfo")) {
      return;
    }
    Set<String> knownClasses = loadKnownClassCodes(conn);
    String myClass = profile.classCode().toUpperCase(Locale.ROOT);
    String myBase = profile.baseClass().toUpperCase(Locale.ROOT);
    for (String token : tokens) {
      if (knownClasses.contains(token) && !token.equals(myClass) && !token.equals(myBase)) {
        throw new IllegalArgumentException("Cross-class appearance rejected: " + token);
      }
    }
  }

  private static boolean matchesClassRequirement(CharacterProfile profile, String required) {
    String norm = required.trim().toUpperCase(Locale.ROOT);
    if (norm.isEmpty() || "ALL".equals(norm) || "NONE".equals(norm)) {
      return true;
    }
    for (String part : norm.split("[|,]")) {
      String candidate = part.trim();
      if (candidate.equals(String.valueOf(profile.classId()))
          || candidate.equals(profile.classCode().toUpperCase(Locale.ROOT))
          || (!profile.baseClass().isBlank()
              && candidate.equals(profile.baseClass().toUpperCase(Locale.ROOT)))) {
        return true;
      }
    }
    return false;
  }

  private static boolean matchesGenderRequirement(int characterGender, String required) {
    String norm = required.trim().toUpperCase(Locale.ROOT);
    if (norm.isEmpty() || "ALL".equals(norm) || "ANY".equals(norm) || "0".equals(norm)) {
      return true;
    }
    if ("1".equals(norm) || "MALE".equals(norm)) {
      return characterGender == 1;
    }
    if ("2".equals(norm) || "FEMALE".equals(norm)) {
      return characterGender == 2;
    }
    return false;
  }

  private static Map<String, String> loadItemParams(Connection conn, String itemId)
      throws SQLException {
    Map<String, String> params = new HashMap<>();
    String sql =
        "SELECT UsableInfo_Params_key, UsableInfo_Params_value FROM ItemInfo "
            + "WHERE Id=? AND coalesce(UsableInfo_Params_key,'')!=''";
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setString(1, itemId);
      try (ResultSet rs = ps.executeQuery()) {
        while (rs.next()) {
          String k = rs.getString(1);
          String v = rs.getString(2);
          if (k != null && v != null && !v.isBlank()) {
            params.putIfAbsent(k.trim(), v.trim());
          }
        }
      }
    }
    return params;
  }

  private static Set<String> loadKnownClassCodes(Connection conn) throws SQLException {
    Set<String> codes = new HashSet<>();
    String sql = "SELECT Id FROM ClassInfo WHERE coalesce(Id,'')!=''";
    try (PreparedStatement ps = conn.prepareStatement(sql);
        ResultSet rs = ps.executeQuery()) {
      while (rs.next()) {
        String code = rs.getString(1);
        if (code != null && !code.isBlank()) {
          codes.add(code.trim().toUpperCase(Locale.ROOT));
        }
      }
    }
    return codes;
  }

  private static Map<Long, String> loadWornExpireTimes(Connection conn, long owner)
      throws SQLException {
    Map<Long, String> map = new HashMap<>();
    String sql =
        "SELECT id, expire_time FROM character_inventory "
            + "WHERE character_id=? AND equipped=1 AND trim(coalesce(expire_time,''))!=''";
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setLong(1, owner);
      try (ResultSet rs = ps.executeQuery()) {
        while (rs.next()) {
          map.put(rs.getLong(1), rs.getString(2));
        }
      }
    }
    return map;
  }

  private static boolean isTimestampExpired(String raw, long nowEpochSec) {
    if (raw == null || raw.isBlank()) {
      return false;
    }
    try {
      LocalDateTime parsed = LocalDateTime.parse(raw.trim().replace(' ', 'T'));
      return parsed.toEpochSecond(ZoneOffset.UTC) <= nowEpochSec;
    } catch (DateTimeParseException ex) {
      LOG.warn("Malformed expire_time '{}' on worn item; treating as expired", raw);
      return true;
    }
  }

  private static String firstMatchingParam(Map<String, String> params, Set<String> keys) {
    for (String key : keys) {
      String val = params.get(key);
      if (val != null && !val.isBlank()) {
        return val;
      }
    }
    return null;
  }

  private static long parsePositiveDuration(String raw) {
    if (raw == null || raw.isBlank()) {
      return -1L;
    }
    try {
      long value = Long.parseLong(raw.trim());
      return value > 0L ? value : -1L;
    } catch (NumberFormatException ex) {
      return -1L;
    }
  }

  private static Set<String> splitPipeTokens(String raw) {
    if (raw == null || raw.isBlank()) {
      return Set.of();
    }
    Set<String> out = new HashSet<>();
    for (String token : raw.split("\\|")) {
      if (!token.isBlank()) {
        out.add(token.trim());
      }
    }
    return Set.copyOf(out);
  }

  private static boolean hasColumn(Connection conn, String table, String column)
      throws SQLException {
    String sql = "PRAGMA table_info(" + table + ")";
    try (PreparedStatement ps = conn.prepareStatement(sql);
        ResultSet rs = ps.executeQuery()) {
      while (rs.next()) {
        if (column.equalsIgnoreCase(rs.getString("name"))) {
          return true;
        }
      }
    }
    return false;
  }
}
