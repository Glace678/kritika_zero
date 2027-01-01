// 【模块职责】校验变身/坐骑外观的白名单与职业性别兼容性、解析 ItemInfo 真实外观与时长配置，并过滤幽灵与过期 p3_worn 外观投影。
// 【上下游】由同包 L015AppearanceCollectionHandler 调用；只读查询 game_character、ClassInfo、ItemInfo 与 character_inventory。
// 【线程模型与不变量】所有方法纯只读无副作用；缺省时长配置时告警并回退显式常量，畸形时间按 fail-closed 判为过期。
// 【验证入口】执行 L015AppearanceCollectionTest 与 L015AppearanceValidatorTest 覆盖白名单、驼峰跨职业、VehicleId 与过期过滤。

package org.jfzr.expansion.l015;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.time.format.DateTimeParseException;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.regex.Pattern;
import org.jfzr.feature.Phase3Gear;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

public final class L015AppearanceValidator {
  private static final Logger LOG = LoggerFactory.getLogger(L015AppearanceValidator.class);

  private static final List<String> APPEARANCE_PARAM_KEYS =
      List.of("TransformId", "AppearanceId", "AppearanceChangeId", "CollectionId", "VehicleId");
  private static final List<String> DURATION_PARAM_KEYS =
      List.of("Duration", "DurationSec", "DurationSeconds", "ExpireSeconds", "PeriodSec", "TimeSec");
  private static final List<String> CLASS_PARAM_KEYS =
      List.of("ClassType", "LimitClass", "RequiredClass");
  private static final List<String> GENDER_PARAM_KEYS =
      List.of("Gender", "LimitGender", "RequiredGender");
  private static final Set<String> FORBIDDEN_SKELETON_TOKENS =
      Set.of("NPC", "MONSTER", "BOSS", "MOB", "ENEMY");
  private static final Pattern SAFE_APPEARANCE_ID = Pattern.compile("[A-Za-z0-9_\\-]{1,128}");
  private static final Pattern CAMEL_AND_DELIM_SPLIT =
      Pattern.compile(
          "[^A-Za-z0-9]+|(?<=[a-z])(?=[A-Z])|(?<=[A-Z])(?=[A-Z][a-z])"
              + "|(?<=[A-Za-z])(?=[0-9])|(?<=[0-9])(?=[A-Za-z])");

  public record CharacterProfile(
      long owner, long accountId, int classId, int gender,
      String classCode, String baseClass, Set<String> equipCategories) {}

  public record ResolvedTransformItem(
      String itemId, String appearanceId, long durationSeconds, int registerType) {}

  private L015AppearanceValidator() {}

  public static CharacterProfile loadCharacterProfile(Connection conn, long owner)
      throws SQLException {
    String sql =
        "SELECT account_id"
            + (hasColumn(conn, "game_character", "class_id") ? ", coalesce(class_id, 0)" : ", 0")
            + (hasColumn(conn, "game_character", "gender") ? ", coalesce(gender, 0)" : ", 0")
            + " FROM game_character WHERE id=?";
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setLong(1, owner);
      try (ResultSet rs = ps.executeQuery()) {
        if (!rs.next()) {
          throw new IllegalArgumentException("Character not found: " + owner);
        }
        long accountId = rs.getLong(1);
        if (accountId <= 0L) {
          throw new IllegalArgumentException("Invalid account for character: " + owner);
        }
        return enrichWithClassInfo(conn, owner, accountId, rs.getInt(2), rs.getInt(3));
      }
    }
  }

  public static void verifyClassAndGenderCompatibility(
      Connection conn, CharacterProfile profile, String appearanceId, String sourceItemId)
      throws SQLException {
    if (appearanceId == null || !SAFE_APPEARANCE_ID.matcher(appearanceId).matches()) {
      LOG.warn("Rejected invalid appearanceId '{}' for owner={}", appearanceId, profile.owner());
      throw new IllegalArgumentException("Invalid appearance id: " + appearanceId);
    }
    List<String> tokens = splitAppearanceTokens(appearanceId);
    verifyNotForbiddenSkeleton(profile.owner(), appearanceId, tokens);
    verifyWhitelistedAppearance(conn, profile, appearanceId, sourceItemId, tokens);
    if (L015AppearanceCollectionStore.tableExists(conn, "ItemInfo")) {
      verifyItemInfoRestrictions(conn, profile, appearanceId);
      if (sourceItemId != null && !sourceItemId.equals(appearanceId)) {
        verifyItemInfoRestrictions(conn, profile, sourceItemId);
      }
    }
    verifyTokenRestrictions(conn, profile, appearanceId, tokens);
  }

  public static ResolvedTransformItem resolveTransformItem(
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
      if ("1".equals(rawType)
          || "VEHICLE".equalsIgnoreCase(rawType)
          || (rawType == null && params.containsKey("VehicleId"))) {
        registerType = L015AppearanceCollectionStore.REGISTER_TYPE_VEHICLE;
      }
    }
    if (appearanceId == null || appearanceId.isBlank()) {
      LOG.warn("ItemInfo lacks transform appearance mapping for {}; using itemId fallback", consumedItemId);
      appearanceId = consumedItemId;
    }
    if (requireDuration && durationSec <= 0L) {
      durationSec = L015AppearanceCollectionStore.DEFAULT_TEMP_DURATION_SECONDS;
      LOG.warn("ItemInfo lacks valid duration for {}; falling back to {}s (never permanent)",
          consumedItemId, durationSec);
    }
    return new ResolvedTransformItem(consumedItemId, appearanceId, durationSec, registerType);
  }

  public static List<Phase3Gear.Worn> filterActiveWornVisuals(
      Connection conn, long owner, List<Phase3Gear.Worn> wornItems, long nowEpochSec)
      throws SQLException {
    if (wornItems == null || wornItems.isEmpty()) {
      return List.of();
    }
    if (!L015AppearanceCollectionStore.tableExists(conn, "character_inventory")
        || !hasColumn(conn, "character_inventory", "equipped")) {
      return List.copyOf(wornItems);
    }
    Map<Long, String> expireByInstance = loadEquippedExpireTimes(conn, owner);
    List<Phase3Gear.Worn> active = new ArrayList<>(wornItems.size());
    for (Phase3Gear.Worn item : wornItems) {
      if (expireByInstance.containsKey(item.instance())
          && !isTimestampExpired(expireByInstance.get(item.instance()), nowEpochSec)) {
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
    String sql =
        "SELECT coalesce(Id,'')"
            + (hasColumn(conn, "ClassInfo", "BaseClass") ? ", coalesce(BaseClass,'')" : ", ''")
            + (hasColumn(conn, "ClassInfo", "EquipCategories") ? ", coalesce(EquipCategories,'')" : ", ''")
            + " FROM ClassInfo WHERE CAST(ClassType AS INTEGER)=? LIMIT 1";
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setInt(1, classId);
      try (ResultSet rs = ps.executeQuery()) {
        if (!rs.next()) {
          return new CharacterProfile(owner, accountId, classId, gender, "", "", Set.of());
        }
        return new CharacterProfile(
            owner, accountId, classId, gender, rs.getString(1), rs.getString(2), splitPipeTokens(rs.getString(3)));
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
    verifyEquipCategoryRestriction(conn, profile, itemKey);
  }

  private static void verifyEquipCategoryRestriction(
      Connection conn, CharacterProfile profile, String itemKey) throws SQLException {
    if (profile.equipCategories().isEmpty() || !hasColumn(conn, "ItemInfo", "EquipInfo_EquipCategory")) {
      return;
    }
    try (PreparedStatement ps =
        conn.prepareStatement("SELECT EquipInfo_EquipCategory FROM ItemInfo WHERE Id=? LIMIT 1")) {
      ps.setString(1, itemKey);
      try (ResultSet rs = ps.executeQuery()) {
        if (!rs.next()) {
          return;
        }
        String cat = rs.getString(1);
        if (cat != null && !cat.isBlank() && !profile.equipCategories().contains(cat)) {
          throw new IllegalArgumentException("Appearance equip category mismatch: " + cat);
        }
      }
    }
  }

  private static void verifyNotForbiddenSkeleton(
      long owner, String appearanceId, List<String> tokens) {
    for (String token : tokens) {
      if (FORBIDDEN_SKELETON_TOKENS.contains(token)) {
        LOG.warn("Rejected non-player skeleton '{}' (token={}) for owner={}", appearanceId, token, owner);
        throw new IllegalArgumentException("Non-player skeleton appearance rejected: " + appearanceId);
      }
    }
  }

  private static void verifyWhitelistedAppearance(
      Connection conn, CharacterProfile profile, String appearanceId, String sourceItemId, List<String> tokens)
      throws SQLException {
    boolean hasItemInfo = L015AppearanceCollectionStore.tableExists(conn, "ItemInfo");
    if (hasItemInfo && isWhitelistedInItemInfo(conn, appearanceId)) {
      return;
    }
    if (profile.accountId() > 0L
        && (L015AppearanceCollectionStore.hasOwnedAppearance(
                conn, profile.accountId(), L015AppearanceCollectionStore.REGISTER_TYPE_TRANSFORM, appearanceId)
            || L015AppearanceCollectionStore.hasOwnedAppearance(
                conn, profile.accountId(), L015AppearanceCollectionStore.REGISTER_TYPE_VEHICLE, appearanceId))) {
      return;
    }
    if (sourceItemId != null
        && sourceItemId.equals(appearanceId)
        && tokens.contains("TRANSFORM")
        && (!hasItemInfo
            || !hasColumn(conn, "ItemInfo", "Id")
            || !existsOne(conn, "SELECT 1 FROM ItemInfo WHERE Id=? LIMIT 1", sourceItemId))) {
      return;
    }
    LOG.warn("Rejected uncataloged appearance '{}' for owner={} account={}",
        appearanceId, profile.owner(), profile.accountId());
    throw new IllegalArgumentException("Appearance not in player catalog whitelist: " + appearanceId);
  }

  private static boolean isWhitelistedInItemInfo(Connection conn, String appearanceId)
      throws SQLException {
    if (hasColumn(conn, "ItemInfo", "UsableInfo_Params_key")
        && hasColumn(conn, "ItemInfo", "UsableInfo_Params_value")) {
      String paramSql =
          "SELECT 1 FROM ItemInfo WHERE UsableInfo_Params_value=? AND UsableInfo_Params_key IN "
              + "('TransformId','AppearanceId','AppearanceChangeId','CollectionId','VehicleId') LIMIT 1";
      if (existsOne(conn, paramSql, appearanceId)) {
        return true;
      }
    }
    return hasColumn(conn, "ItemInfo", "Id")
        && existsOne(conn, "SELECT 1 FROM ItemInfo WHERE Id=? LIMIT 1", appearanceId);
  }

  private static boolean existsOne(Connection conn, String sql, String param) throws SQLException {
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setString(1, param);
      try (ResultSet rs = ps.executeQuery()) {
        return rs.next();
      }
    }
  }

  private static void verifyTokenRestrictions(
      Connection conn, CharacterProfile profile, String appearanceId, List<String> tokens)
      throws SQLException {
    if (profile.gender() == 1 && tokens.contains("FEMALE")) {
      LOG.warn("Rejected female-only appearance '{}' for male owner={}", appearanceId, profile.owner());
      throw new IllegalArgumentException("Female-only appearance rejected for male character");
    }
    if (profile.gender() == 2 && tokens.contains("MALE")) {
      LOG.warn("Rejected male-only appearance '{}' for female owner={}", appearanceId, profile.owner());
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
        LOG.warn("Rejected cross-class appearance '{}' (token={}) for owner={} class={}",
            appearanceId, token, profile.owner(), myClass);
        throw new IllegalArgumentException("Cross-class appearance rejected: " + token);
      }
    }
  }

  static List<String> splitAppearanceTokens(String appearanceId) {
    String[] rawParts = CAMEL_AND_DELIM_SPLIT.split(appearanceId);
    List<String> tokens = new ArrayList<>(rawParts.length);
    for (String part : rawParts) {
      if (!part.isBlank()) {
        tokens.add(part.toUpperCase(Locale.ROOT));
      }
    }
    return List.copyOf(tokens);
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
    boolean hasBase = hasColumn(conn, "ClassInfo", "BaseClass");
    String sql =
        "SELECT Id" + (hasBase ? ", coalesce(BaseClass,'')" : ", ''") + " FROM ClassInfo";
    try (PreparedStatement ps = conn.prepareStatement(sql);
        ResultSet rs = ps.executeQuery()) {
      while (rs.next()) {
        addUpperIfPresent(codes, rs.getString(1));
        addUpperIfPresent(codes, rs.getString(2));
      }
    }
    return codes;
  }

  private static void addUpperIfPresent(Set<String> target, String value) {
    if (value != null && !value.isBlank()) {
      target.add(value.trim().toUpperCase(Locale.ROOT));
    }
  }

  private static Map<Long, String> loadEquippedExpireTimes(Connection conn, long owner)
      throws SQLException {
    Map<Long, String> map = new HashMap<>();
    boolean hasExpire = hasColumn(conn, "character_inventory", "expire_time");
    String sql =
        "SELECT id, "
            + (hasExpire ? "coalesce(expire_time, '')" : "''")
            + " FROM character_inventory WHERE character_id=? AND equipped=1";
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

  public static boolean isTimestampExpired(String raw, long nowEpochSec) {
    if (raw == null || raw.isBlank()) {
      return false;
    }
    String normalized = raw.trim().replace(' ', 'T').replace('t', 'T').replace('z', 'Z');
    try {
      Instant expireAt = parseTimestampInstant(normalized);
      return !expireAt.isAfter(Instant.ofEpochSecond(nowEpochSec));
    } catch (DateTimeParseException ex) {
      LOG.warn("Malformed expire_time '{}' on worn item; treating as expired", raw);
      return true;
    }
  }

  private static Instant parseTimestampInstant(String normalized) {
    if (normalized.endsWith("Z")) {
      return Instant.parse(normalized);
    }
    int timeIndex = normalized.indexOf('T');
    if (timeIndex > 0
        && (normalized.indexOf('+', timeIndex + 1) > 0 || normalized.indexOf('-', timeIndex + 1) > 0)) {
      return OffsetDateTime.parse(normalized).toInstant();
    }
    return LocalDateTime.parse(normalized).toInstant(ZoneOffset.UTC);
  }

  private static String firstMatchingParam(Map<String, String> params, List<String> keys) {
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
