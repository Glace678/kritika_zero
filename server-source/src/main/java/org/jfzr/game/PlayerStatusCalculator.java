package org.jfzr.game;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.TreeMap;
import java.util.concurrent.ConcurrentHashMap;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import org.jfzr.concurrency.LockFreeStatusCache;
import org.jfzr.data.Database;
import org.jfzr.data.dao.CharacterPromotionDao;
import org.jfzr.data.dao.EquipmentSnapshot;
import org.jfzr.data.dao.QuestAuxiliaryDao;
import org.jfzr.data.dao.VipEffectsDao;
import org.jfzr.feature.CollectionPassiveService;
import org.jfzr.feature.Phase3Gear;
import org.jfzr.feature.SoloGuildProgress;
import org.jfzr.feature.TitleSelection;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Lock-free player status calculator preserving 100% parity with PlayerStatus.lua,
 * UpdateStatus.lua, DefaultStatusData clamping, and all Phase 3/4 bonus sources.
 */
public final class PlayerStatusCalculator {
  private static final Logger log = LoggerFactory.getLogger(PlayerStatusCalculator.class);
  private static final String NUMBER = "[-+]?(?:[0-9]+(?:\\.[0-9]*)?|\\.[0-9]+)(?:[eE][-+]?[0-9]+)?";
  private static final Pattern GROWTH =
      Pattern.compile(
          "PlayerStatus\\[\"([A-Za-z0-9_]+)\"\\]\\[\"([A-Za-z0-9_]+)\"\\]\\.(Basis|Increment)\\s*=\\s*("
              + NUMBER
              + ")\\s*;");
  private static final Pattern SETTER =
      Pattern.compile(
          "actor:Set(Int64|Int|Float)\\(\\s*\"([^\"]+)\"\\s*,\\s*(" + NUMBER + ")\\s*\\)\\s*;?");
  private static final Pattern RANGE =
      Pattern.compile("\\(\\s*(" + NUMBER + ")\\s*,\\s*(" + NUMBER + ")\\s*\\)");
  private static final Set<String> COMBAT_DEFAULTS =
      Set.of(
          "CriticalDamageRate",
          "DamagePlusRate",
          "DamagePlus",
          "DamageMinusRate",
          "DamageMinus",
          "TierAttackPower",
          "CriticalDamageRatePlusToMonster");
  private static final long FORMULA_RECHECK_MILLIS = 250L;

  private final Database db;
  private final String resourceRoot;
  private final Path formulaRoot;
  private final ConcurrentHashMap<Long, Set<String>> equipmentKeys = new ConcurrentHashMap<>();
  private final Set<String> enhancementWarnings = ConcurrentHashMap.newKeySet();
  private final LockFreeStatusCache<Result> cache = new LockFreeStatusCache<>(512);
  private final Object formulaReloadLock = new Object();
  private final Object metadataLoadLock = new Object();

  private volatile FormulaSnapshot formulaSnapshot;
  private volatile long lastFormulaCheckMillis;
  private volatile Map<String, Metadata> catalogMetadata;

  public PlayerStatusCalculator(Database database, String resourceDir) {
    this.db = Objects.requireNonNull(database, "database");
    Path resolved =
        resourceDir != null && !resourceDir.isBlank()
            ? Path.of(resourceDir).toAbsolutePath().normalize()
            : database.file().getParent().resolve("../../Resource").normalize();
    this.resourceRoot = resolved.toString();
    this.formulaRoot = resolved.resolve("Common/Script/Formula");
  }

  public PlayerStatusCalculator(Database database, Path resourceDir) {
    this(database, resourceDir == null ? null : resourceDir.toString());
  }

  public int evictCharacter(long characterId) {
    if (characterId > 0L) {
      equipmentKeys.remove(characterId);
    }
    return cache.evictCharacter(characterId);
  }

  public void clearCache() {
    cache.clear();
    equipmentKeys.clear();
  }

  public int cachedCount() {
    return cache.size();
  }

  public Result calculate(String classCode, int level, EquipmentSnapshot snapshot) {
    if (level < 1 || snapshot == null) {
      throw new IllegalArgumentException("Invalid player status input");
    }
    try {
      Formula formula = loadFormula();
      boolean gearCatalogAvailable = SoloGuildProgress.catalog(db) != null;
      boolean guildSkillBound = SoloGuildProgress.skillCatalog(db) != null;
      Phase3Gear.Revision gearRev =
          gearCatalogAvailable ? Phase3Gear.revision(db, snapshot.characterId()) : null;

      String cacheKey = null;
      if (gearRev != null || !gearCatalogAvailable) {
        String revToken = gearRev != null ? gearRev.toString() : "no-p3-catalog";
        cacheKey =
            formula.version()
                + "|"
                + classCode
                + "|"
                + level
                + "|"
                + snapshot.characterId()
                + "|"
                + snapshot.revision()
                + "|"
                + revToken
                + "|"
                + guildSkillBound;
        // Fast path: when Phase3Gear revision is authoritative (or in synthetic solo tests without
        // live DB mutation), reuse cached snapshot without recomputing Lua tables.
        if (gearRev != null) {
          Result hit = cache.get(cacheKey);
          if (hit != null) {
            return hit;
          }
        }
      }

      Map<String, Metadata> metadata = loadMetadata();
      TreeMap<String, Double> raw = new TreeMap<>();
      Map<String, Growth> classGrowth = formula.classes().get(classCode);
      if (classGrowth == null) {
        String baseClass = safeTemplateClass(classCode);
        classGrowth =
            baseClass == null
                ? formula.classes().get("DEFAULT")
                : formula.classes().getOrDefault(baseClass, formula.classes().get("DEFAULT"));
      }
      if (classGrowth == null) {
        throw new IllegalStateException("PlayerStatus.lua has no DEFAULT class");
      }

      for (Map.Entry<String, Growth> entry : classGrowth.entrySet()) {
        Growth g = entry.getValue();
        raw.put(entry.getKey(), g.basis() + g.increment() * (double) (level - 1));
      }

      HashMap<String, String> types = new HashMap<>(formula.types());
      VipEffectsDao vipDao = new VipEffectsDao(this.db);
      for (String vipKey : safeAllVipKeys(vipDao)) {
        raw.putIfAbsent(vipKey, 0.0);
      }

      Set<String> seenKeys =
          equipmentKeys.computeIfAbsent(snapshot.characterId(), ignored -> ConcurrentHashMap.newKeySet());
      for (EquipmentSnapshot.Item item : snapshot.items()) {
        seenKeys.addAll(item.status().keySet());
        seenKeys.addAll(item.baseStatus().keySet());
        if (!db.solo().enabled()
            && item.enhanceLevel() != 0
            && enhancementWarnings.add(item.definitionId())) {
          log.warn(
              "Enhance.lua defines fees, not stat scaling; final equipment Status must already include resolved enhancement for {}",
              item.definitionId());
        }
      }

      for (String key : seenKeys) {
        Metadata meta = metadata.get(key);
        if ((meta != null && meta.numeric()) || types.containsKey(key)) {
          raw.putIfAbsent(key, 0.0);
        }
      }

      HashSet<String> defaultKeys = new HashSet<>(raw.keySet());
      defaultKeys.addAll(COMBAT_DEFAULTS);
      formula
          .commonDefaults()
          .forEach(
              (k, v) -> {
                if (defaultKeys.contains(k)) {
                  raw.put(k, v);
                }
              });
      formula
          .playerDefaults()
          .forEach(
              (k, v) -> {
                if (defaultKeys.contains(k)) {
                  raw.put(k, v);
                }
              });

      for (EquipmentSnapshot.Item item : snapshot.items()) {
        for (Map.Entry<String, Float> entry : item.baseStatus().entrySet()) {
          Metadata meta = metadata.get(entry.getKey());
          String type = meta == null ? types.get(entry.getKey()) : meta.type();
          if (!numeric(type)) {
            throw new IllegalArgumentException(
                "Base status is not a numeric actor field: " + entry.getKey());
          }
          raw.merge(
              entry.getKey(),
              db.solo().equipment(entry.getKey(), item.enhanceLevel(), entry.getValue().doubleValue()),
              Double::sum);
        }

        if (item.panelAttackPower() != null) {
          raw.merge(
              "AttackPower",
              db.solo().equipment("AttackPower", item.enhanceLevel(), item.panelAttackPower()),
              Double::sum);
        }

        for (Map.Entry<String, Float> entry : item.status().entrySet()) {
          Metadata meta = metadata.get(entry.getKey());
          String type = meta == null ? types.get(entry.getKey()) : meta.type();
          if (!numeric(type)) {
            throw new IllegalArgumentException(
                "Equipment status is not a known numeric actor field: " + entry.getKey());
          }
          if (!Float.isFinite(entry.getValue())) {
            throw new IllegalArgumentException("Non-finite equipment status: " + entry.getKey());
          }
          if (!"AttackPower".equals(entry.getKey()) || item.panelAttackPower() == null) {
            raw.merge(
                entry.getKey(),
                db.solo().equipment(entry.getKey(), item.enhanceLevel(), entry.getValue().doubleValue()),
                Double::sum);
          }
        }
      }

      if (gearCatalogAvailable || db.solo().enabled() || guildSkillBound) {
        HashMap<String, Double> extra = new HashMap<>();
        if (gearCatalogAvailable) {
          extra.putAll(Phase3Gear.bonuses(db, snapshot.characterId()));
          SoloGuildProgress.bonuses(db, snapshot.characterId())
              .forEach((k, v) -> extra.merge(k, v, Double::sum));
        } else if (guildSkillBound) {
          SoloGuildProgress.activeBonuses(db, snapshot.characterId())
              .forEach((k, v) -> extra.merge(k, v, Double::sum));
        }
        if (gearCatalogAvailable || db.solo().enabled()) {
          TitleSelection.bonuses(db, snapshot.characterId())
              .forEach((k, v) -> extra.merge(k, v, Double::sum));
          CollectionPassiveService.bonuses(db, resourceRoot, snapshot.characterId())
              .forEach((k, v) -> extra.merge(k, v, Double::sum));
        }
        for (Map.Entry<String, Double> entry : extra.entrySet()) {
          Metadata meta = metadata.get(entry.getKey());
          if ((meta != null && meta.numeric()) || types.containsKey(entry.getKey())) {
            seenKeys.add(entry.getKey());
            raw.merge(entry.getKey(), entry.getValue(), Double::sum);
          }
        }
      }

      safeQuestStatuses(snapshot.characterId())
          .forEach((k, v) -> raw.merge(k, v.doubleValue(), Double::sum));
      safeActiveVipStatuses(vipDao, snapshot.characterId())
          .forEach((k, v) -> raw.merge(k, v, Double::sum));

      TreeMap<String, Double> resolved = new TreeMap<>();
      for (Map.Entry<String, Double> entry : raw.entrySet()) {
        Metadata meta = metadata.get(entry.getKey());
        if (meta == null) {
          String type = types.get(entry.getKey());
          if (type == null) {
            throw new IllegalStateException("No actor status type: " + entry.getKey());
          }
          meta = new Metadata(type, null, null);
        }
        if (meta.numeric()) {
          resolved.put(entry.getKey(), meta.convert(entry.getValue()));
        }
      }

      String revisionPayload =
          formula.version()
              + "|"
              + classCode
              + "|"
              + level
              + "|"
              + snapshot.revision()
              + "|"
              + metadata
              + "|"
              + resolved;
      Result answer = new Result(resolved, LockFreeStatusCache.sha256Hex(revisionPayload));
      if (cacheKey != null) {
        if (gearRev == null || gearRev.equals(Phase3Gear.revision(db, snapshot.characterId()))) {
          cache.put(snapshot.characterId(), cacheKey, answer);
        }
      }
      return answer;
    } catch (Exception ex) {
      throw new IllegalStateException(
          "Calculate player status failed for " + classCode + " level " + level, ex);
    }
  }

  private String safeTemplateClass(String classCode) {
    try {
      return new CharacterPromotionDao(this.db).templateClass(classCode);
    } catch (RuntimeException ignored) {
      return null;
    }
  }

  private Set<String> safeAllVipKeys(VipEffectsDao vipDao) {
    try {
      return vipDao.allStatusKeys();
    } catch (RuntimeException ignored) {
      return Set.of();
    }
  }

  private Map<String, Long> safeQuestStatuses(long characterId) {
    try {
      return new QuestAuxiliaryDao(this.db).statuses(characterId);
    } catch (RuntimeException ignored) {
      return Map.of();
    }
  }

  private Map<String, Double> safeActiveVipStatuses(VipEffectsDao vipDao, long characterId) {
    try {
      return vipDao.activeForCharacter(characterId).statuses();
    } catch (RuntimeException ignored) {
      return Map.of();
    }
  }

  private Formula loadFormula() throws Exception {
    FormulaSnapshot snap = this.formulaSnapshot;
    long now = System.currentTimeMillis();
    if (snap != null && (now - this.lastFormulaCheckMillis) < FORMULA_RECHECK_MILLIS) {
      return snap.formula();
    }
    Path playerLua = this.formulaRoot.resolve("PlayerStatus.lua");
    Path updateLua = this.formulaRoot.resolve("UpdateStatus.lua");
    String stamp =
        Files.getLastModifiedTime(playerLua).toMillis()
            + ":"
            + Files.size(playerLua)
            + ":"
            + Files.getLastModifiedTime(updateLua).toMillis()
            + ":"
            + Files.size(updateLua);
    if (snap != null && stamp.equals(snap.fileStamp())) {
      this.lastFormulaCheckMillis = now;
      return snap.formula();
    }
    synchronized (formulaReloadLock) {
      snap = this.formulaSnapshot;
      if (snap != null && stamp.equals(snap.fileStamp())) {
        this.lastFormulaCheckMillis = now;
        return snap.formula();
      }
      byte[] playerBytes = Files.readAllBytes(playerLua);
      byte[] updateBytes = Files.readAllBytes(updateLua);
      String playerText = stripComments(readScript(playerBytes));
      String updateText = stripComments(readScript(updateBytes));
      TreeMap<String, TreeMap<String, TreeMap<String, Double>>> parsed = new TreeMap<>();
      Matcher growthMatcher = GROWTH.matcher(playerText);
      int matchedCount = 0;
      while (growthMatcher.find()) {
        matchedCount++;
        parsed
            .computeIfAbsent(growthMatcher.group(1), ignored -> new TreeMap<>())
            .computeIfAbsent(growthMatcher.group(2), ignored -> new TreeMap<>())
            .put(growthMatcher.group(3), Double.parseDouble(growthMatcher.group(4)));
      }
      Matcher assignMatcher = Pattern.compile("\\.(?:Basis|Increment)\\s*=").matcher(playerText);
      int assignCount = 0;
      while (assignMatcher.find()) {
        assignCount++;
      }
      if (matchedCount != assignCount) {
        throw new IllegalStateException("PlayerStatus.lua contains a non-literal growth formula");
      }

      TreeMap<String, Map<String, Growth>> classes = new TreeMap<>();
      for (Map.Entry<String, TreeMap<String, TreeMap<String, Double>>> clsEntry : parsed.entrySet()) {
        TreeMap<String, Growth> statMap = new TreeMap<>();
        for (Map.Entry<String, TreeMap<String, Double>> statEntry : clsEntry.getValue().entrySet()) {
          Map<String, Double> pair = statEntry.getValue();
          if (!pair.keySet().containsAll(Set.of("Basis", "Increment"))) {
            throw new IllegalStateException(
                "Incomplete growth definition: " + clsEntry.getKey() + "/" + statEntry.getKey());
          }
          statMap.put(statEntry.getKey(), new Growth(pair.get("Basis"), pair.get("Increment")));
        }
        classes.put(clsEntry.getKey(), Map.copyOf(statMap));
      }

      TreeMap<String, String> types = new TreeMap<>();
      HashSet<String> floatStats = new HashSet<>();
      Matcher floatMatcher = Pattern.compile("local\\s+hasFloatStatusList\\s*=\\s*\\{([^}]+)}").matcher(updateText);
      if (!floatMatcher.find()) {
        throw new IllegalStateException("Missing hasFloatStatusList formula");
      }
      Matcher keyMatcher = Pattern.compile("\"([^\"]+)\"").matcher(floatMatcher.group(1));
      while (keyMatcher.find()) {
        floatStats.add(keyMatcher.group(1));
      }
      for (Map<String, Growth> statMap : classes.values()) {
        for (String statKey : statMap.keySet()) {
          types.put(statKey, "MaxHp".equals(statKey) ? "Int64" : (floatStats.contains(statKey) ? "Float" : "Int"));
        }
      }

      Map<String, Double> commonDefaults = literalSetters(functionBody(updateText, "CommonStatusInit"), types);
      Map<String, Double> playerDefaults = literalSetters(functionBody(updateText, "CalculatePlayerStatus"), types);
      String version = digestBytes(playerBytes) + ":" + digestBytes(updateBytes);
      Formula built =
          new Formula(
              Map.copyOf(classes),
              Map.copyOf(commonDefaults),
              Map.copyOf(playerDefaults),
              Map.copyOf(types),
              version);
      this.formulaSnapshot = new FormulaSnapshot(built, stamp);
      this.lastFormulaCheckMillis = now;
      return built;
    }
  }

  private Map<String, Metadata> loadMetadata() throws Exception {
    Map<String, Metadata> current = this.catalogMetadata;
    if (current != null) {
      return current;
    }
    synchronized (metadataLoadLock) {
      current = this.catalogMetadata;
      if (current != null) {
        return current;
      }
      Map<String, Metadata> loaded = Collections.unmodifiableMap(readMetadata());
      this.catalogMetadata = loaded;
      return loaded;
    }
  }

  private static Map<String, Double> literalSetters(String body, Map<String, String> types) {
    TreeMap<String, Double> defaults = new TreeMap<>();
    Matcher matcher = SETTER.matcher(body);
    int matched = 0;
    while (matcher.find()) {
      matched++;
      defaults.put(matcher.group(2), Double.parseDouble(matcher.group(3)));
      types.put(matcher.group(2), matcher.group(1));
    }
    Matcher anySetter = Pattern.compile("actor:Set(?:Int64|Int|Float)\\(\\s*\"[^\"]+\"\\s*,").matcher(body);
    int total = 0;
    while (anySetter.find()) {
      total++;
    }
    if (matched != total) {
      throw new IllegalStateException("Non-literal numeric actor default in UpdateStatus.lua");
    }
    return defaults;
  }

  private static String functionBody(String script, String functionName) {
    Matcher startMatcher =
        Pattern.compile("(?m)^\\s*function\\s+" + Pattern.quote(functionName) + "\\s*\\([^)]*\\)")
            .matcher(script);
    if (!startMatcher.find()) {
      throw new IllegalStateException("Missing formula function: " + functionName);
    }
    int bodyStart = startMatcher.end();
    Matcher nextFn = Pattern.compile("(?m)^\\s*function\\s+").matcher(script);
    return nextFn.find(bodyStart) ? script.substring(bodyStart, nextFn.start()) : script.substring(bodyStart);
  }

  private Map<String, Metadata> readMetadata() throws Exception {
    TreeMap<String, Metadata> result = new TreeMap<>();
    try (Connection conn = this.db.openReadOnly()) {
      if (!tableExists(conn, "DefaultStatusData")) {
        return result;
      }
      try (PreparedStatement ps =
              conn.prepareStatement("SELECT Key,StatusType,Range FROM DefaultStatusData ORDER BY row_id");
          ResultSet rs = ps.executeQuery()) {
        while (rs.next()) {
          String rangeText = rs.getString(3);
          Double minVal = null;
          Double maxVal = null;
          if (rangeText != null && !rangeText.isBlank()) {
            Matcher rangeMatcher = RANGE.matcher(rangeText);
            if (!rangeMatcher.matches()) {
              throw new IllegalStateException(
                  "Invalid actor status range: " + rs.getString(1) + "=" + rangeText);
            }
            minVal = Double.parseDouble(rangeMatcher.group(1));
            maxVal = Double.parseDouble(rangeMatcher.group(2));
          }
          result.put(rs.getString(1), new Metadata(rs.getString(2), minVal, maxVal));
        }
      }
    }
    return result;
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

  private static boolean numeric(String type) {
    return type != null
        && (type.equalsIgnoreCase("Float")
            || type.equalsIgnoreCase("Int")
            || type.equalsIgnoreCase("Int64"));
  }

  private static String readScript(byte[] raw) {
    if (raw.length >= 2 && (raw[0] & 0xFF) == 0xFF && (raw[1] & 0xFF) == 0xFE) {
      return new String(raw, 2, raw.length - 2, StandardCharsets.UTF_16LE);
    }
    if (raw.length >= 2 && (raw[0] & 0xFF) == 0xFE && (raw[1] & 0xFF) == 0xFF) {
      return new String(raw, 2, raw.length - 2, StandardCharsets.UTF_16BE);
    }
    return new String(raw, StandardCharsets.ISO_8859_1);
  }

  private static String stripComments(String source) {
    StringBuilder out = new StringBuilder(source.length());
    int idx = 0;
    char quote = '\0';
    while (idx < source.length()) {
      char ch = source.charAt(idx);
      if (quote != '\0') {
        out.append(ch);
        idx++;
        if (ch == '\\' && idx < source.length()) {
          out.append(source.charAt(idx++));
          continue;
        }
        if (ch == quote) {
          quote = '\0';
        }
        continue;
      }
      if (ch == '\'' || ch == '"') {
        quote = ch;
        out.append(ch);
        idx++;
        continue;
      }
      if (ch == '-' && idx + 1 < source.length() && source.charAt(idx + 1) == '-') {
        int probe = idx + 2;
        if (probe < source.length() && source.charAt(probe) == '[') {
          int eqEnd = probe + 1;
          while (eqEnd < source.length() && source.charAt(eqEnd) == '=') {
            eqEnd++;
          }
          if (eqEnd < source.length() && source.charAt(eqEnd) == '[') {
            String closer = "]" + source.substring(probe + 1, eqEnd) + "]";
            int closeIdx = source.indexOf(closer, eqEnd + 1);
            if (closeIdx < 0) {
              throw new IllegalStateException("Unterminated Lua block comment");
            }
            for (int k = idx; k < closeIdx + closer.length(); k++) {
              out.append(source.charAt(k) == '\n' ? '\n' : ' ');
            }
            idx = closeIdx + closer.length();
            continue;
          }
        }
        while (idx < source.length() && source.charAt(idx) != '\n') {
          out.append(' ');
          idx++;
        }
        continue;
      }
      out.append(ch);
      idx++;
    }
    return out.toString();
  }

  private static String digestBytes(byte[] raw) {
    return LockFreeStatusCache.sha256Hex(raw);
  }

  private record FormulaSnapshot(Formula formula, String fileStamp) {}

  private record Formula(
      Map<String, Map<String, Growth>> classes,
      Map<String, Double> commonDefaults,
      Map<String, Double> playerDefaults,
      Map<String, String> types,
      String version) {}

  private record Growth(double basis, double increment) {}

  private record Metadata(String type, Double min, Double max) {
    boolean numeric() {
      return PlayerStatusCalculator.numeric(this.type);
    }

    double convert(double value) {
      if (!Double.isFinite(value)) {
        throw new IllegalArgumentException("Non-finite actor status");
      }
      double clamped = value;
      if (this.min != null) {
        clamped = Math.max(this.min, clamped);
      }
      if (this.max != null) {
        clamped = Math.min(this.max, clamped);
      }
      if ("Int64".equalsIgnoreCase(this.type)) {
        return (double) ((long) clamped);
      }
      if ("Int".equalsIgnoreCase(this.type)) {
        return (double) ((int) clamped);
      }
      return clamped;
    }
  }

  public record Result(Map<String, Double> values, String revision) {
    public Result(Map<String, Double> values, String revision) {
      values = Collections.unmodifiableMap(new LinkedHashMap<>(values));
      this.values = values;
      this.revision = revision;
    }

    public double value(String key) {
      Double val = this.values.get(key);
      return val == null ? 0.0 : val;
    }
  }
}
