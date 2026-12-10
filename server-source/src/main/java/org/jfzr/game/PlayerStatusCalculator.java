package org.jfzr.game;

import java.io.IOException;
import java.lang.invoke.MethodHandle;
import java.lang.invoke.MethodHandles;
import java.lang.reflect.Method;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.TreeMap;
import java.util.concurrent.ConcurrentHashMap;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import org.jfzr.concurrency.LockFreeStatusCache;
import org.jfzr.data.Database;
import org.jfzr.data.dao.EquipmentSnapshot;
import org.jfzr.feature.SoloGuildProgress;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Lock-free player attribute calculator backed by immutable precompiled Lua formula snapshots,
 * pre-formatted metadata digests, bounded ConcurrentHashMap caching, and ThreadLocal SHA-256.
 */
public final class PlayerStatusCalculator {
  private static final Logger log = LoggerFactory.getLogger(PlayerStatusCalculator.class);
  private static final long STAT_COALESCE_NANOS = 250_000_000L;
  private static final int MAX_CACHE_ENTRIES = 1024;

  private static final Pattern BASIS_PATTERN =
      Pattern.compile(
          "PlayerStatus\\[\"([^\"]+)\"\\]\\[\"([^\"]+)\"\\]\\.Basis\\s*=\\s*([-+]?[0-9]*\\.?[0-9]+)");
  private static final Pattern INCREMENT_PATTERN =
      Pattern.compile(
          "PlayerStatus\\[\"([^\"]+)\"\\]\\[\"([^\"]+)\"\\]\\.Increment\\s*=\\s*([-+]?[0-9]*\\.?[0-9]+)");
  private static final Pattern LIST_NAME_PATTERN = Pattern.compile("\"([^\"]+)\"");
  private static final Pattern TABLE_DECL_PATTERN =
      Pattern.compile("local\\s+(PlayerStatusList|hasFloatStatusList)\\s*=\\s*\\{([^}]*)\\}");
  private static final Pattern ACTOR_SET_NUM_PATTERN =
      Pattern.compile(
          "actor:Set(Int64|Int|Float)\\(\"([^\"]+)\"\\s*,\\s*([-+]?[0-9]*\\.?[0-9]+)\\s*\\)");

  public record StatGrowth(double basis, double increment) {
    public double atLevel(int level) {
      int clamped = Math.max(1, level);
      return basis + increment * (clamped - 1);
    }
  }

  public record Result(
      Map<String, Double> values,
      String revision,
      String classCode,
      int level,
      String equipmentRevision) {
    public Result(Map<String, Double> values, String revision) {
      this(values, revision, "", 1, "");
    }

    public double value(String key) {
      return values.getOrDefault(key, 0.0);
    }
  }

  private record FormulaSnapshot(
      long playerStatusMtime,
      long updateStatusMtime,
      long enhanceMtime,
      long lastStatCheckNs,
      List<String> playerStatusList,
      Set<String> floatStatusSet,
      Map<String, Double> commonNumericDefaults,
      Map<String, Map<String, StatGrowth>> classGrowth,
      boolean enhanceHasStatScaling,
      String digestSeed) {}

  private record MetadataSnapshot(
      Map<String, String> statusValueTypes,
      Map<String, Double> roleDefaults,
      Map<String, Map<String, Double>> classDefaults,
      Map<String, String> promotionBaseClass,
      Set<String> vipStatusKeys,
      String formattedSummary) {}

  private static final class ItemAccessor {
    final MethodHandle itemIdHandle;
    final MethodHandle enhanceLevelHandle;
    final MethodHandle statusesHandle;

    ItemAccessor(Class<?> itemClass) {
      MethodHandles.Lookup lookup = MethodHandles.publicLookup();
      this.itemIdHandle = findFirst(lookup, itemClass, "itemId", "itemDefId", "id");
      this.enhanceLevelHandle = findFirst(lookup, itemClass, "enhanceLevel", "enhancementLevel");
      this.statusesHandle = findFirst(lookup, itemClass, "statuses", "statusValues", "status", "attributes");
    }

    private static MethodHandle findFirst(MethodHandles.Lookup lookup, Class<?> cls, String... names) {
      for (String name : names) {
        try {
          Method m = cls.getMethod(name);
          return lookup.unreflect(m);
        } catch (NoSuchMethodException | IllegalAccessException ignored) {
        }
      }
      return null;
    }

    String itemId(Object item) {
      if (itemIdHandle == null || item == null) return "";
      try {
        Object res = itemIdHandle.invoke(item);
        return res != null ? res.toString() : "";
      } catch (Throwable ignored) {
        return "";
      }
    }

    int enhanceLevel(Object item) {
      if (enhanceLevelHandle == null || item == null) return 0;
      try {
        Object res = enhanceLevelHandle.invoke(item);
        return res instanceof Number num ? num.intValue() : 0;
      } catch (Throwable ignored) {
        return 0;
      }
    }

    Map<String, Double> statuses(Object item) {
      if (statusesHandle == null || item == null) return Map.of();
      try {
        Object res = statusesHandle.invoke(item);
        if (res instanceof Map<?, ?> rawMap && !rawMap.isEmpty()) {
          Map<String, Double> out = new LinkedHashMap<>(rawMap.size());
          for (Map.Entry<?, ?> entry : rawMap.entrySet()) {
            if (entry.getKey() != null && entry.getValue() instanceof Number num) {
              out.put(entry.getKey().toString(), num.doubleValue());
            }
          }
          return out;
        }
      } catch (Throwable ignored) {
      }
      return Map.of();
    }
  }

  private static final ClassValue<ItemAccessor> ITEM_ACCESSORS =
      new ClassValue<>() {
        @Override
        protected ItemAccessor computeValue(Class<?> type) {
          return new ItemAccessor(type);
        }
      };

  private final Database db;
  private final Path formulaDir;
  private final LockFreeStatusCache<Result> cached = new LockFreeStatusCache<>(MAX_CACHE_ENTRIES);
  private final Set<String> enhancementWarnings = ConcurrentHashMap.newKeySet();
  private volatile FormulaSnapshot formulaSnapshot;
  private volatile MetadataSnapshot metadataSnapshot;

  public PlayerStatusCalculator(Database db, String resourceRoot) {
    this(
        db,
        resourceRoot == null || resourceRoot.isBlank()
            ? db.file().getParent().resolve("../../Resource").normalize()
            : Path.of(resourceRoot));
  }

  public PlayerStatusCalculator(Database db, Path resourceRoot) {
    this.db = Objects.requireNonNull(db, "db");
    Path resolvedRoot =
        resourceRoot != null
            ? resourceRoot.toAbsolutePath().normalize()
            : db.file().getParent().resolve("../../Resource").normalize();
    this.formulaDir = resolvedRoot.resolve("Common/Script/Formula");
  }

  public Result calculate(String classCode, int level) {
    return calculate(classCode, level, null);
  }

  public Result calculate(String classCode, int level, EquipmentSnapshot equipment) {
    String normalizedClass =
        classCode == null || classCode.isBlank() ? "DEFAULT" : classCode.trim().toUpperCase(Locale.ROOT);
    int clampedLevel = Math.max(1, level);
    long characterId = equipment != null ? equipment.characterId() : 0L;
    String equipRev = equipment != null && equipment.revision() != null ? equipment.revision() : "none";

    FormulaSnapshot formulas = currentFormulas();
    MetadataSnapshot metadata = currentMetadata();

    Map<String, Double> charExtras = loadCharacterExtraStatuses(characterId);
    String extraSig = charExtras.isEmpty() ? "" : charExtras.toString();

    String cacheKey =
        normalizedClass + "|" + clampedLevel + "|" + characterId + "|" + equipRev + "|" + formulas.digestSeed() + "|" + extraSig;

    Result hit = cached.get(cacheKey);
    if (hit != null) {
      return hit;
    }

    Map<String, Double> computed = new LinkedHashMap<>(96);
    computed.putAll(formulas.commonNumericDefaults());
    computed.putAll(metadata.roleDefaults());

    String resolvedFormulaClass = resolveFormulaClass(normalizedClass, formulas, metadata);
    Map<String, StatGrowth> growthMap =
        formulas.classGrowth().getOrDefault(
            resolvedFormulaClass, formulas.classGrowth().getOrDefault("DEFAULT", Map.of()));

    for (String statKey : formulas.playerStatusList()) {
      StatGrowth growth = growthMap.get(statKey);
      if (growth == null) {
        Map<String, StatGrowth> defMap = formulas.classGrowth().get("DEFAULT");
        if (defMap != null) growth = defMap.get(statKey);
      }
      if (growth != null) {
        double raw = growth.atLevel(clampedLevel);
        boolean keepFloat =
            "MaxHp".equals(statKey) || "MaxMp".equals(statKey) || formulas.floatStatusSet().contains(statKey);
        computed.put(statKey, keepFloat ? raw : Math.floor(raw));
      }
    }

    Map<String, Double> clsDefaults = metadata.classDefaults().get(normalizedClass);
    if (clsDefaults != null) {
      for (Map.Entry<String, Double> entry : clsDefaults.entrySet()) {
        computed.putIfAbsent(entry.getKey(), entry.getValue());
      }
    }

    if (equipment != null && equipment.items() != null) {
      for (Object item : equipment.items()) {
        if (item == null) continue;
        ItemAccessor accessor = ITEM_ACCESSORS.get(item.getClass());
        int enhanceLv = accessor.enhanceLevel(item);
        if (enhanceLv > 0 && !formulas.enhanceHasStatScaling()) {
          String itemId = accessor.itemId(item);
          String warnKey = itemId.isEmpty() ? item.toString() : itemId;
          if (enhancementWarnings.add(warnKey)) {
            log.warn(
                "Enhance.lua defines fees, not stat scaling; final equipment Status must already include resolved enhancement for {}",
                warnKey);
          }
        }
        for (Map.Entry<String, Double> bonus : accessor.statuses(item).entrySet()) {
          computed.merge(bonus.getKey(), bonus.getValue(), Double::sum);
        }
      }
    }

    for (Map.Entry<String, Double> extra : charExtras.entrySet()) {
      computed.merge(extra.getKey(), extra.getValue(), Double::sum);
    }

    TreeMap<String, Double> sorted = new TreeMap<>(computed);
    Map<String, Double> immutableValues = Collections.unmodifiableMap(new LinkedHashMap<>(sorted));

    StringBuilder revPayload = new StringBuilder(512);
    revPayload
        .append(normalizedClass).append('|')
        .append(clampedLevel).append('|')
        .append(equipRev).append('|')
        .append(metadata.formattedSummary()).append('|');
    for (Map.Entry<String, Double> entry : sorted.entrySet()) {
      revPayload.append(entry.getKey()).append('=').append(entry.getValue()).append(';');
    }
    String revision = LockFreeStatusCache.sha256Hex(revPayload.toString());

    Result fresh = new Result(immutableValues, revision, normalizedClass, clampedLevel, equipRev);
    cached.put(characterId, cacheKey, fresh);
    return fresh;
  }

  public int evictCharacter(long characterId) { return cached.evictCharacter(characterId); }
  public void clearCache() { cached.clear(); }
  public int cachedCount() { return cached.size(); }

  private static String resolveFormulaClass(
      String normalizedClass, FormulaSnapshot formulas, MetadataSnapshot metadata) {
    if (formulas.classGrowth().containsKey(normalizedClass)) return normalizedClass;
    String strippedUnderscore = normalizedClass.replace("_", "");
    if (formulas.classGrowth().containsKey(strippedUnderscore)) return strippedUnderscore;
    String base = metadata.promotionBaseClass().get(normalizedClass);
    if (base != null && formulas.classGrowth().containsKey(base)) return base;
    return "DEFAULT";
  }

  private FormulaSnapshot currentFormulas() {
    long now = System.nanoTime();
    FormulaSnapshot snap = this.formulaSnapshot;
    if (snap != null && (now - snap.lastStatCheckNs()) < STAT_COALESCE_NANOS) return snap;
    Path psFile = formulaDir.resolve("PlayerStatus.lua");
    Path usFile = formulaDir.resolve("UpdateStatus.lua");
    Path enFile = formulaDir.resolve("Enhance.lua");

    long psMtime = lastModifiedOrZero(psFile);
    long usMtime = lastModifiedOrZero(usFile);
    long enMtime = lastModifiedOrZero(enFile);

    if (snap != null
        && snap.playerStatusMtime() == psMtime
        && snap.updateStatusMtime() == usMtime
        && snap.enhanceMtime() == enMtime) {
      FormulaSnapshot refreshed =
          new FormulaSnapshot(
              psMtime, usMtime, enMtime, now,
              snap.playerStatusList(), snap.floatStatusSet(),
              snap.commonNumericDefaults(), snap.classGrowth(),
              snap.enhanceHasStatScaling(), snap.digestSeed());
      this.formulaSnapshot = refreshed;
      return refreshed;
    }

    FormulaSnapshot loaded = loadFormulasFromDisk(psFile, usFile, enFile, psMtime, usMtime, enMtime, now);
    this.formulaSnapshot = loaded;
    return loaded;
  }

  private static long lastModifiedOrZero(Path file) {
    try {
      return Files.isRegularFile(file) ? Files.getLastModifiedTime(file).toMillis() : 0L;
    } catch (IOException ignored) {
      return 0L;
    }
  }

  private static FormulaSnapshot loadFormulasFromDisk(
      Path psFile, Path usFile, Path enFile, long psMtime, long usMtime, long enMtime, long nowNs) {
    String psClean = stripComments(readIsoLatin1OrEmpty(psFile));
    String usClean = stripComments(readIsoLatin1OrEmpty(usFile));
    String enClean = stripComments(readIsoLatin1OrEmpty(enFile));

    List<String> statusList = new ArrayList<>();
    Set<String> floatSet = new LinkedHashSet<>();
    Matcher declMatcher = TABLE_DECL_PATTERN.matcher(usClean);
    while (declMatcher.find()) {
      String declName = declMatcher.group(1);
      String body = declMatcher.group(2);
      Matcher itemMatcher = LIST_NAME_PATTERN.matcher(body);
      while (itemMatcher.find()) {
        if ("PlayerStatusList".equals(declName)) {
          statusList.add(itemMatcher.group(1));
        } else {
          floatSet.add(itemMatcher.group(1));
        }
      }
    }
    if (statusList.isEmpty()) {
      Collections.addAll(
          statusList,
          "AttackPower", "HitRating", "EvadeRating", "MaxHp", "MaxMp",
          "HpRegenerateSpeed", "MpRegenerateSpeed", "Armor", "MoveSpeed", "AttackSpeed",
          "Resist_Fire", "Resist_Ice", "Resist_Poison", "Resist_Elec", "Resist_Dark",
          "CriticalRating", "EvadeCriticalRating", "DamageFloatingRange", "MaxAp", "ApRegenerateSpeed");
    }

    Map<String, Double> commonDefaults = new LinkedHashMap<>();
    int calcPlayerStart = usClean.indexOf("function CalculatePlayerStatus");
    int calcPlayerEnd = calcPlayerStart >= 0 ? usClean.indexOf("function InitializePlayer", calcPlayerStart) : -1;
    String playerBlock =
        calcPlayerStart >= 0 && calcPlayerEnd > calcPlayerStart
            ? usClean.substring(calcPlayerStart, calcPlayerEnd)
            : usClean;
    int commonStart = usClean.indexOf("function CommonStatusInit");
    String commonBlock = commonStart >= 0 ? usClean.substring(commonStart) : "";

    extractActorNumericSets(commonBlock, commonDefaults);
    extractActorNumericSets(playerBlock, commonDefaults);

    Map<String, Map<String, Double>> basisByClass = new HashMap<>();
    Matcher basisMatcher = BASIS_PATTERN.matcher(psClean);
    while (basisMatcher.find()) {
      basisByClass
          .computeIfAbsent(basisMatcher.group(1), ignored -> new HashMap<>())
          .put(basisMatcher.group(2), Double.parseDouble(basisMatcher.group(3)));
    }

    Map<String, Map<String, Double>> incByClass = new HashMap<>();
    Matcher incMatcher = INCREMENT_PATTERN.matcher(psClean);
    while (incMatcher.find()) {
      incByClass
          .computeIfAbsent(incMatcher.group(1), ignored -> new HashMap<>())
          .put(incMatcher.group(2), Double.parseDouble(incMatcher.group(3)));
    }

    Map<String, Map<String, StatGrowth>> growthByClass = new HashMap<>();
    Set<String> allClasses = new LinkedHashSet<>(basisByClass.keySet());
    allClasses.addAll(incByClass.keySet());
    for (String cls : allClasses) {
      Map<String, Double> bMap = basisByClass.getOrDefault(cls, Map.of());
      Map<String, Double> iMap = incByClass.getOrDefault(cls, Map.of());
      Set<String> keys = new LinkedHashSet<>(bMap.keySet());
      keys.addAll(iMap.keySet());
      Map<String, StatGrowth> statMap = new LinkedHashMap<>(keys.size());
      for (String key : keys) {
        statMap.put(key, new StatGrowth(bMap.getOrDefault(key, 0.0), iMap.getOrDefault(key, 0.0)));
      }
      growthByClass.put(cls, Collections.unmodifiableMap(statMap));
    }
    if (!growthByClass.containsKey("DEFAULT")) {
      Map<String, StatGrowth> fallback = new LinkedHashMap<>();
      fallback.put("AttackPower", new StatGrowth(10.0, 4.0));
      fallback.put("HitRating", new StatGrowth(10.0, 2.0));
      fallback.put("EvadeRating", new StatGrowth(10.0, 2.0));
      fallback.put("MaxHp", new StatGrowth(100.0, 50.0));
      fallback.put("MaxMp", new StatGrowth(150.0, 20.0));
      fallback.put("Armor", new StatGrowth(5.0, 1.0));
      fallback.put("MoveSpeed", new StatGrowth(1.0, 0.0));
      fallback.put("AttackSpeed", new StatGrowth(1.0, 0.0));
      fallback.put("DamageFloatingRange", new StatGrowth(0.05, 0.0));
      growthByClass.put("DEFAULT", Collections.unmodifiableMap(fallback));
    }

    boolean enhanceScalesStats = enClean.contains("GetEnhanceStatus") || enClean.contains("actor:Set");
    String seed =
        LockFreeStatusCache.sha256Hex(psMtime + ":" + usMtime + ":" + enMtime + ":" + growthByClass.size())
            .substring(0, 16);

    return new FormulaSnapshot(
        psMtime, usMtime, enMtime, nowNs,
        List.copyOf(statusList), Set.copyOf(floatSet),
        Collections.unmodifiableMap(commonDefaults),
        Collections.unmodifiableMap(growthByClass),
        enhanceScalesStats, seed);
  }

  private static void extractActorNumericSets(String luaBlock, Map<String, Double> out) {
    Matcher matcher = ACTOR_SET_NUM_PATTERN.matcher(luaBlock);
    while (matcher.find()) {
      out.put(matcher.group(2), Double.parseDouble(matcher.group(3)));
    }
  }

  private static String readIsoLatin1OrEmpty(Path file) {
    if (!Files.isRegularFile(file)) return "";
    try {
      return new String(Files.readAllBytes(file), StandardCharsets.ISO_8859_1);
    } catch (IOException ex) {
      throw new IllegalStateException("读取公式脚本失败: " + file, ex);
    }
  }

  private MetadataSnapshot currentMetadata() {
    MetadataSnapshot snap = this.metadataSnapshot;
    if (snap != null) return snap;
    MetadataSnapshot loaded = loadMetadataFromDb();
    this.metadataSnapshot = loaded;
    return loaded;
  }

  private MetadataSnapshot loadMetadataFromDb() {
    TreeMap<String, String> statusDefs = new TreeMap<>();
    Map<String, Double> roleDefaults = new LinkedHashMap<>();
    Map<String, Map<String, Double>> classDefaults = new HashMap<>();
    Map<String, String> promotionBase = new HashMap<>();
    Set<String> vipKeys = new LinkedHashSet<>();

    try (Connection conn = db.openReadOnly()) {
      if (tableExists(conn, "character_status_def")) {
        try (PreparedStatement ps =
                conn.prepareStatement("SELECT status_key, COALESCE(value_type,'Float') FROM character_status_def");
            ResultSet rs = ps.executeQuery()) {
          while (rs.next()) {
            String key = rs.getString(1);
            if (key != null && !key.isBlank()) statusDefs.put(key, rs.getString(2));
          }
        }
      }
      if (tableExists(conn, "role_protocol_actor_status_default")) {
        try (PreparedStatement ps =
                conn.prepareStatement("SELECT status_key, status_type, value FROM role_protocol_actor_status_default");
            ResultSet rs = ps.executeQuery()) {
          while (rs.next()) {
            Double parsed = parseNumericStatus(rs.getString(2), rs.getString(3));
            if (parsed != null) roleDefaults.put(rs.getString(1), parsed);
          }
        }
      }
      if (tableExists(conn, "class_actor_status_default")) {
        try (PreparedStatement ps =
                conn.prepareStatement("SELECT class_id, status_key, status_type, value FROM class_actor_status_default");
            ResultSet rs = ps.executeQuery()) {
          while (rs.next()) {
            Double parsed = parseNumericStatus(rs.getString(3), rs.getString(4));
            if (parsed != null && rs.getString(1) != null) {
              classDefaults
                  .computeIfAbsent(rs.getString(1).toUpperCase(Locale.ROOT), ignored -> new LinkedHashMap<>())
                  .put(rs.getString(2), parsed);
            }
          }
        }
      }
      if (tableExists(conn, "character_template")) {
        try (PreparedStatement ps =
                conn.prepareStatement("SELECT code, promotions FROM character_template WHERE promotions IS NOT NULL");
            ResultSet rs = ps.executeQuery()) {
          while (rs.next()) {
            String baseCode = rs.getString(1);
            String promos = rs.getString(2);
            if (baseCode != null && promos != null && !promos.isBlank()) {
              String baseUpper = baseCode.trim().toUpperCase(Locale.ROOT);
              for (String token : promos.split("[;|,]")) {
                String clean = token.trim().toUpperCase(Locale.ROOT);
                if (!clean.isEmpty()) {
                  promotionBase.put(clean, baseUpper);
                  promotionBase.put(clean.replace("_", ""), baseUpper);
                }
              }
            }
          }
        }
      }
      if (tableExists(conn, "vip_effect_status")) {
        try (PreparedStatement ps = conn.prepareStatement("SELECT DISTINCT status_key FROM vip_effect_status");
            ResultSet rs = ps.executeQuery()) {
          while (rs.next()) {
            if (rs.getString(1) != null) vipKeys.add(rs.getString(1));
          }
        }
      }
    } catch (SQLException ignored) {
    }

    String summary = LockFreeStatusCache.sha256Hex(statusDefs.toString()).substring(0, 16);
    return new MetadataSnapshot(
        Collections.unmodifiableMap(statusDefs),
        Collections.unmodifiableMap(roleDefaults),
        Collections.unmodifiableMap(classDefaults),
        Collections.unmodifiableMap(promotionBase),
        Collections.unmodifiableSet(vipKeys),
        summary);
  }

  private Map<String, Double> loadCharacterExtraStatuses(long characterId) {
    if (characterId <= 0L) return Map.of();
    Map<String, Double> extras = new TreeMap<>();
    try (Connection conn = db.openReadOnly()) {
      if (tableExists(conn, "character_quest_permanent_stat")) {
        try (PreparedStatement ps =
            conn.prepareStatement("SELECT status_key, value FROM character_quest_permanent_stat WHERE character_id=?")) {
          ps.setLong(1, characterId);
          try (ResultSet rs = ps.executeQuery()) {
            while (rs.next()) extras.merge(rs.getString(1), rs.getDouble(2), Double::sum);
          }
        }
      }
      if (tableExists(conn, "equipment_instance_status") && tableExists(conn, "character_equipment")) {
        try (PreparedStatement ps =
            conn.prepareStatement(
                "SELECT s.status_key, SUM(s.value) FROM character_equipment e "
                    + "JOIN equipment_instance_status s ON s.instance_id = e.instance_id "
                    + "WHERE e.character_id=? AND s.kind='STATUS' GROUP BY s.status_key")) {
          ps.setLong(1, characterId);
          try (ResultSet rs = ps.executeQuery()) {
            while (rs.next()) extras.merge(rs.getString(1), rs.getDouble(2), Double::sum);
          }
        }
      }
    } catch (SQLException ignored) {
    }

    Map<String, Double> guildBonuses = SoloGuildProgress.activeBonuses(db, characterId);
    for (Map.Entry<String, Double> entry : guildBonuses.entrySet()) {
      extras.merge(entry.getKey(), entry.getValue(), Double::sum);
    }
    return extras;
  }

  private static boolean tableExists(Connection conn, String tableName) throws SQLException {
    try (PreparedStatement ps =
        conn.prepareStatement("SELECT 1 FROM sqlite_master WHERE type='table' AND name=? LIMIT 1")) {
      ps.setString(1, tableName);
      try (ResultSet rs = ps.executeQuery()) {
        return rs.next();
      }
    }
  }

  private static Double parseNumericStatus(String type, String rawVal) {
    if (rawVal == null || rawVal.isBlank() || "String".equalsIgnoreCase(type) || "Bool".equalsIgnoreCase(type)) {
      return null;
    }
    try { return Double.parseDouble(rawVal.trim()); }
    catch (NumberFormatException ignored) { return null; }
  }

  private static String stripComments(String source) {
    if (source == null || source.isEmpty()) return "";
    int len = source.length();
    char[] out = source.toCharArray();
    int idx = 0;
    while (idx < len) {
      char ch = out[idx];
      if (ch == '"' || ch == '\'') {
        char quote = ch;
        idx++;
        while (idx < len) {
          char cur = out[idx];
          if (cur == '\\' && idx + 1 < len) { idx += 2; continue; }
          idx++;
          if (cur == quote || cur == '\n' || cur == '\r') break;
        }
        continue;
      }
      if (ch == '[') {
        int longEq = matchLongBracketOpen(out, idx);
        if (longEq >= 0) {
          idx = skipLongBracketLiteral(out, idx + 2 + longEq, longEq, false);
          continue;
        }
      }
      if (ch == '-' && idx + 1 < len && out[idx + 1] == '-') {
        int afterDashes = idx + 2;
        int longEq = afterDashes < len && out[afterDashes] == '[' ? matchLongBracketOpen(out, afterDashes) : -1;
        if (longEq >= 0) {
          int closeEnd = skipLongBracketLiteral(out, afterDashes + 2 + longEq, longEq, true);
          blankPreserveNewlines(out, idx, afterDashes + 2 + longEq);
          idx = closeEnd;
        } else {
          int lineEnd = afterDashes;
          while (lineEnd < len && out[lineEnd] != '\n' && out[lineEnd] != '\r') lineEnd++;
          blankPreserveNewlines(out, idx, lineEnd);
          idx = lineEnd;
        }
        continue;
      }
      idx++;
    }
    return new String(out);
  }

  private static int matchLongBracketOpen(char[] buf, int openPos) {
    int len = buf.length;
    if (openPos >= len || buf[openPos] != '[') return -1;
    int pos = openPos + 1, eqCount = 0;
    while (pos < len && buf[pos] == '=') { eqCount++; pos++; }
    return (pos < len && buf[pos] == '[') ? eqCount : -1;
  }

  private static int skipLongBracketLiteral(char[] buf, int bodyStart, int eqCount, boolean eraseBody) {
    int len = buf.length, pos = bodyStart;
    while (pos < len) {
      if (buf[pos] == ']') {
        int check = pos + 1, matchedEq = 0;
        while (check < len && matchedEq < eqCount && buf[check] == '=') { matchedEq++; check++; }
        if (matchedEq == eqCount && check < len && buf[check] == ']') {
          int endExclusive = check + 1;
          if (eraseBody) blankPreserveNewlines(buf, bodyStart, endExclusive);
          return endExclusive;
        }
      }
      pos++;
    }
    if (eraseBody) blankPreserveNewlines(buf, bodyStart, len);
    return len;
  }

  private static void blankPreserveNewlines(char[] buf, int from, int to) {
    for (int i = from; i < to; i++) {
      if (buf[i] != '\n' && buf[i] != '\r') {
        buf[i] = ' ';
      }
    }
  }
}
