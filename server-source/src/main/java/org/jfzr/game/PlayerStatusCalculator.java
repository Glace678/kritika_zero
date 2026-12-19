// 【模块职责】汇总角色基础、成长与装备等数值，用于属性状态投影。
// 【上游入口与下游输出】GameContext 与 ActorEquipmentStatusSync 调用；从 DefaultStatusData 等来源读取属性规则。
// 【线程模型与不变量】计算入口同步，输出当前计算的数值和修订标识，不作为发奖入口。
// 【安全修改指南（供人类与轻量 AI 阅读）】扩属性键时先核对规则单位和来源，验证穿脱装备的状态差异。

package org.jfzr.game;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Map.Entry;
import java.util.Set;
import java.util.TreeMap;
import java.util.TreeSet;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import org.jfzr.data.Database;
import org.jfzr.data.dao.CharacterPromotionDao;
import org.jfzr.data.dao.EquipmentSnapshot;
import org.jfzr.data.dao.QuestAuxiliaryDao;
import org.jfzr.data.dao.VipEffectsDao;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

public final class PlayerStatusCalculator {
  private static final Logger log = LoggerFactory.getLogger(PlayerStatusCalculator.class);
  private static final String NUMBER =
      "[-+]?(?:[0-9]+(?:\\.[0-9]*)?|\\.[0-9]+)(?:[eE][-+]?[0-9]+)?";
  private static final Pattern GROWTH =
      Pattern.compile(
          "PlayerStatus\\[\"([A-Za-z0-9_]+)\"\\]\\[\"([A-Za-z0-9_]+)\"\\]\\.(Basis|Increment)"
              + "\\s*=\\s*([-+]?(?:[0-9]+(?:\\.[0-9]*)?|\\.[0-9]+)(?:[eE][-+]?[0-9]+)?)\\s*;");
  private static final Pattern SETTER =
      Pattern.compile(
          "actor:Set(Int64|Int|Float)\\(\\s*\"([^\"]+)\"\\s*,\\s*([-+]?(?:[0-9]+(?:\\.[0-9]*)?|\\.[0-9]+)"
              + "(?:[eE][-+]?[0-9]+)?)\\s*\\)\\s*;?");
  private static final Pattern RANGE =
      Pattern.compile(
          "\\(\\s*([-+]?(?:[0-9]+(?:\\.[0-9]*)?|\\.[0-9]+)(?:[eE][-+]?[0-9]+)?)"
              + "\\s*,\\s*([-+]?(?:[0-9]+(?:\\.[0-9]*)?|\\.[0-9]+)(?:[eE][-+]?[0-9]+)?)\\s*\\)");
  private static final Set<String> COMBAT_DEFAULTS =
      Set.of(
          "CriticalDamageRate",
          "DamagePlusRate",
          "DamagePlus",
          "DamageMinusRate",
          "DamageMinus",
          "TierAttackPower",
          "CriticalDamageRatePlusToMonster");
  private final Database db;
  private final String resourceRoot;
  private final Path formulaRoot;
  private final Map<Long, Set<String>> equipmentKeys = new HashMap<>();
  private final Set<String> enhancementWarnings = new HashSet<>();
  private PlayerStatusCalculator.Formula formula;
  private String fileStamp;

  private record CacheKey(
      String cls,
      int level,
      String equipment,
      String formula,
      int honorSteps,
      boolean zenithGrowth,
      org.jfzr.feature.Phase3Gear.Revision state) {}

  private record Cached(CacheKey key, Result result) {}

  private final java.util.LinkedHashMap<Long, Cached> cached =
      new java.util.LinkedHashMap<>(32, .75f, true);
  private Map<String, Metadata> catalogMetadata;

  public PlayerStatusCalculator(Database inputDb, String text) {
    this.db = inputDb;
    Path path =
        text != null && !text.isBlank()
            ? Path.of(text).toAbsolutePath().normalize()
            : inputDb.file().getParent().resolve("../../Resource").normalize();
    this.resourceRoot = path.toString();
    this.formulaRoot = path.resolve("Common/Script/Formula");
  }

  /**
   * 战斗域使用同一面板快照。旧数据只有 AttackPower；仅两条明确的分项都存在时合并。
   * 百分比只叠在主面板，固定追加与阶位值放在百分比之后。不增删任何客户端面板字段。
   */
  public static double zenithPower(Map<String, Double> stats) {
    double base = finiteStat(stats, "AttackPower", 0);
    double physical = finiteStat(stats, "PhysicalAttackPower", 0);
    double magical = finiteStat(stats, "MagicAttackPower", 0);
    if (physical > 0 && magical > 0) {
      base = Math.max(physical, magical) + 0.15 * Math.min(physical, magical);
    }
    double rate = finiteStat(stats, "DamagePlusRate", 0);
    double tier = finiteStat(stats, "TierAttackPower", 0) * finiteStat(stats, "TierAdjustmentRate", 1);
    double effective = base * (1 + rate) + tier + finiteStat(stats, "DamagePlus", 0);
    if (!Double.isFinite(effective) || effective <= 0) {
      throw new ArithmeticException("Zenith effective attack power");
    }
    return effective;
  }

  private static double finiteStat(Map<String, Double> stats, String key, double fallback) {
    double value = stats.getOrDefault(key, fallback);
    if (!Double.isFinite(value)) {
      throw new IllegalArgumentException("Non-finite player attribute " + key);
    }
    return value;
  }

  public synchronized PlayerStatusCalculator.Result calculate(
      String calculateKey, int calculateIndex, EquipmentSnapshot equipmentSnapshot) {
    if (calculateIndex < 1 || equipmentSnapshot == null) {
      throw new IllegalArgumentException("Invalid player status input");
    }
    try {
      PlayerStatusCalculator.Formula currentFormula = this.loadFormula();
      boolean available = org.jfzr.feature.SoloGuildProgress.catalog(db) != null;
      var rev =
          available
              ? org.jfzr.feature.Phase3Gear.revision(db, equipmentSnapshot.characterId())
              : null;
      int honorSteps = ZenithWeaponCurve.steps(db.solo(), equipmentSnapshot);
      boolean growth = ZenithGrowth.enabled(db.solo());
      var ck =
          new CacheKey(
              calculateKey,
              calculateIndex,
              equipmentSnapshot.revision(),
              currentFormula.version(),
              honorSteps,
              growth,
              rev);
      var last = cached.get(equipmentSnapshot.characterId());
      if (rev != null && last != null && last.key.equals(ck)) {
        return last.result;
      }
      var answer =
          assembleStatus(
              calculateKey, calculateIndex, equipmentSnapshot, currentFormula, available, honorSteps, growth);
      if (rev != null
          && rev.equals(
              org.jfzr.feature.Phase3Gear.revision(db, equipmentSnapshot.characterId()))) {
        cached.put(equipmentSnapshot.characterId(), new Cached(ck, answer));
        if (cached.size() > 256) {
          cached.remove(cached.keySet().iterator().next());
        }
      }
      return answer;
    } catch (Exception failure) {
      throw new IllegalStateException(
          "Calculate player status failed for " + calculateKey + " level " + calculateIndex,
          failure);
    }
  }

  private Result assembleStatus(
      String calculateKey,
      int calculateIndex,
      EquipmentSnapshot equipmentSnapshot,
      Formula currentFormula,
      boolean available,
      int honorSteps,
      boolean zenithGrowth)
      throws Exception {
    if (catalogMetadata == null) {
      catalogMetadata = java.util.Collections.unmodifiableMap(this.readMetadata());
    }

    Map lookup = catalogMetadata;
    TreeMap<String, Double> sortedLookup = new TreeMap<>();
    Map currentLookup = resolveClassGrowth(currentFormula, calculateKey);

    if (currentLookup == null) {
      throw new IllegalStateException("PlayerStatus.lua has no DEFAULT class");
    }
    applyClassGrowth(sortedLookup, currentLookup, calculateIndex);

    HashMap localLookup = new HashMap<>(currentFormula.types());
    VipEffectsDao vipEffectsDao = new VipEffectsDao(this.db);

    Set members =
        initializeStatusKeys(sortedLookup, lookup, localLookup, vipEffectsDao, equipmentSnapshot);

    applyFormulaDefaults(sortedLookup, currentFormula);
    if (zenithGrowth) {
      applyZenithBase(sortedLookup, currentFormula, calculateIndex);
    }

    for (EquipmentSnapshot.Item currentItem : equipmentSnapshot.items()) {
      int primaryRank = ZenithWeaponCurve.primaryRank(currentItem, honorSteps);
      applyBaseEquipmentStats(sortedLookup, lookup, localLookup, currentItem, primaryRank);
      applyAdditionalEquipmentStats(sortedLookup, lookup, localLookup, currentItem, primaryRank);
    }

    applyCharacterBonuses(
        sortedLookup, lookup, localLookup, members, equipmentSnapshot, vipEffectsDao, available);
    TreeMap currentSortedLookup = convertStatusWireTypes(sortedLookup, lookup, localLookup);
    applyHonorBand(currentSortedLookup, honorSteps);

    String text5 =
        currentFormula.version()
            + "|"
            + calculateKey
            + "|"
            + calculateIndex
            + "|"
            + equipmentSnapshot.revision()
            + "|"
            + lookup
            + "|"
            + currentSortedLookup;
    return new PlayerStatusCalculator.Result(
        currentSortedLookup, digest(text5.getBytes(StandardCharsets.UTF_8)));
  }

  private static void applyZenithBase(Map<String, Double> stats, Formula formula, int level) {
    Map<String, Growth> standard = formula.classes().get("DEFAULT");
    if (standard == null) {
      throw new IllegalStateException("Zenith growth requires the original DEFAULT anchors");
    }
    var baseline = ZenithGrowth.at(level);
    replaceStandardBase(stats, standard, "AttackPower", baseline.attack(), level);
    replaceStandardBase(stats, standard, "MaxHp", baseline.hp(), level);
  }

  private static void replaceStandardBase(
      Map<String, Double> stats, Map<String, Growth> standard, String key, long anchor, int level) {
    Growth legacyBase = standard.get(key);
    Double playerBase = stats.get(key);
    if (legacyBase == null || playerBase == null) {
      throw new IllegalStateException("Missing original growth entry " + key);
    }
    double original = legacyBase.basis() + legacyBase.increment() * (double) (level - 1);
    double shifted = anchor + (playerBase - original);
    if (!Double.isFinite(shifted) || shifted <= 0) {
      throw new IllegalStateException("Invalid shifted growth entry " + key);
    }
    stats.put(key, shifted);
  }

  private void applyHonorBand(Map<String, Double> stats, int steps) {
    if (steps == 0) {
      return;
    }
    var metadata = catalogMetadata.get("AttackPower");
    if (metadata == null || !"Int".equalsIgnoreCase(metadata.type())) {
      throw new IllegalStateException("Expected integral AttackPower metadata for the weapon curve");
    }
    double power = stats.getOrDefault("AttackPower", 0.0);
    var projection = ZenithWeaponCurve.promote(power, steps);
    double published = metadata.convert(projection.attack());
    stats.put("AttackPower", published);
    if (published >= projection.exact() || published != projection.attack()) {
      return;
    }
    if (metadata.max() != null && projection.exact() > metadata.max()) {
      return;
    }
    var percentage = catalogMetadata.get("DamagePlusRate");
    if (percentage == null || !"Float".equalsIgnoreCase(percentage.type())) {
      throw new IllegalStateException("Expected native DamagePlusRate for fractional attack");
    }
    double prior = stats.getOrDefault("DamagePlusRate", 0.0);
    stats.put("DamagePlusRate", percentage.convert(projection.correctedRate(prior)));
  }

  private Map resolveClassGrowth(
      PlayerStatusCalculator.Formula currentFormula, String calculateKey) {
    Map currentLookup = currentFormula.classes().get(calculateKey);
    if (currentLookup == null) {
      String text = new CharacterPromotionDao(this.db).templateClass(calculateKey);
      currentLookup =
          text == null
              ? currentFormula.classes().get("DEFAULT")
              : currentFormula
                  .classes()
                  .getOrDefault(text, currentFormula.classes().get("DEFAULT"));
    }
    return currentLookup;
  }

  private static void applyClassGrowth(
      Map<String, Double> sortedLookup, Map currentLookup, int calculateIndex) {
    for (Entry entry :
        (java.lang.Iterable<Entry>) (java.lang.Iterable<?>) (currentLookup.entrySet())) {
      PlayerStatusCalculator.Growth currentGrowth =
          (PlayerStatusCalculator.Growth) entry.getValue();
      sortedLookup.put(
          (String) entry.getKey(),
          currentGrowth.basis() + currentGrowth.increment() * (double) (calculateIndex - 1));
    }
  }

  private Set initializeStatusKeys(
      Map<String, Double> sortedLookup,
      Map lookup,
      Map localLookup,
      VipEffectsDao vipEffectsDao,
      EquipmentSnapshot equipmentSnapshot) {
    for (String currentText : vipEffectsDao.allStatusKeys()) {
      sortedLookup.putIfAbsent(currentText, 0.0);
    }

    Set members =
        this.equipmentKeys.computeIfAbsent(
            equipmentSnapshot.characterId(), identifier -> new TreeSet<>());

    for (EquipmentSnapshot.Item item : equipmentSnapshot.items()) {
      members.addAll(item.status().keySet());
      members.addAll(item.baseStatus().keySet());
      if (!db.solo().enabled()
          && item.enhanceLevel() != 0
          && this.enhancementWarnings.add(item.definitionId())) {
        log.warn(
            "Enhance.lua defines fees, not stat scaling; final equipment Status must already"
                + " include resolved enhancement for {}",
            item.definitionId());
      }
    }

    for (String localText : (java.lang.Iterable<String>) (java.lang.Iterable<?>) (members)) {
      PlayerStatusCalculator.Metadata metadata =
          (PlayerStatusCalculator.Metadata) lookup.get(localText);
      if (metadata != null && metadata.numeric() || localLookup.containsKey(localText)) {
        sortedLookup.putIfAbsent(localText, 0.0);
      }
    }
    return members;
  }

  private static void applyFormulaDefaults(
      Map<String, Double> sortedLookup, PlayerStatusCalculator.Formula currentFormula) {
    HashSet currentMembers = new HashSet(sortedLookup.keySet());
    currentMembers.addAll(COMBAT_DEFAULTS);
    currentFormula
        .commonDefaults()
        .forEach(
            (inputCalculateKey, doubleValue) -> {
              if (currentMembers.contains(inputCalculateKey)) {
                sortedLookup.put(inputCalculateKey, doubleValue);
              }
            });
    currentFormula
        .playerDefaults()
        .forEach(
            (localCalculateKey, inputDoubleValue) -> {
              if (currentMembers.contains(localCalculateKey)) {
                sortedLookup.put(localCalculateKey, inputDoubleValue);
              }
            });
  }

  private void applyBaseEquipmentStats(
      Map<String, Double> sortedLookup,
      Map lookup,
      Map localLookup,
      EquipmentSnapshot.Item currentItem,
      int primaryRank) {
    for (Entry currentEntry : currentItem.baseStatus().entrySet()) {
      PlayerStatusCalculator.Metadata currentMetadata =
          (PlayerStatusCalculator.Metadata) lookup.get(currentEntry.getKey());
      String baseStatusType =
          currentMetadata == null
              ? (String) localLookup.get(currentEntry.getKey())
              : currentMetadata.type();
      if (!numeric(baseStatusType)) {
        throw new IllegalArgumentException(
            "Base status is not a numeric actor field: " + (String) currentEntry.getKey());
      }

      sortedLookup.merge(
          (String) currentEntry.getKey(),
          db.solo()
              .equipment(
                  (String) currentEntry.getKey(),
                  ZenithWeaponCurve.statRank(currentItem, currentEntry.getKey(), primaryRank),
                  ((Float) currentEntry.getValue()).doubleValue()),
          Double::sum);
    }

    if (currentItem.panelAttackPower() != null) {
      sortedLookup.merge(
          "AttackPower",
          db.solo()
              .equipment("AttackPower", primaryRank, currentItem.panelAttackPower()),
          Double::sum);
    }
  }

  private void applyAdditionalEquipmentStats(
      Map<String, Double> sortedLookup,
      Map lookup,
      Map localLookup,
      EquipmentSnapshot.Item currentItem,
      int primaryRank) {
    for (Entry localEntry : currentItem.status().entrySet()) {
      PlayerStatusCalculator.Metadata localMetadata =
          (PlayerStatusCalculator.Metadata) lookup.get(localEntry.getKey());
      String equipmentStatusType =
          localMetadata == null
              ? (String) localLookup.get(localEntry.getKey())
              : localMetadata.type();
      if (!numeric(equipmentStatusType)) {
        throw new IllegalArgumentException(
            "Equipment status is not a known numeric actor field: " + (String) localEntry.getKey());
      }

      if (!Float.isFinite((Float) localEntry.getValue())) {
        throw new IllegalArgumentException(
            "Non-finite equipment status: " + (String) localEntry.getKey());
      }

      String key = (String) localEntry.getKey();
      if (usesItemStatus(currentItem, key)) {
        double contribution =
            effectiveItemStatus(db, currentItem, primaryRank, key, (Float) localEntry.getValue());
        sortedLookup.merge(key, contribution, Double::sum);
      }
    }
  }

  static boolean usesItemStatus(EquipmentSnapshot.Item item, String key) {
    // A separately sourced primary AttackPower overrides the generic option map.
    return !"AttackPower".equals(key) || item.panelAttackPower() == null;
  }

  static double effectiveItemStatus(
      Database db, EquipmentSnapshot.Item item, int primaryRank, String key, float input) {
    return db.solo().equipment(key, ZenithWeaponCurve.statRank(item, key, primaryRank), input);
  }

  private void applyCharacterBonuses(
      Map<String, Double> sortedLookup,
      Map lookup,
      Map localLookup,
      Set members,
      EquipmentSnapshot equipmentSnapshot,
      VipEffectsDao vipEffectsDao,
      boolean available) {
    if (available || db.solo().enabled()) {
      var extra = new java.util.HashMap<String, Double>();
      if (available) {
        extra.putAll(org.jfzr.feature.Phase3Gear.bonuses(db, equipmentSnapshot.characterId()));
        org.jfzr.feature.SoloGuildProgress.bonuses(db, equipmentSnapshot.characterId())
            .forEach((calculateKey2, v) -> extra.merge(calculateKey2, v, Double::sum));
      }
      org.jfzr.feature.TitleSelection.bonuses(db, equipmentSnapshot.characterId())
          .forEach((calculateKey3, v) -> extra.merge(calculateKey3, v, Double::sum));
      org.jfzr.feature.CollectionPassiveService.bonuses(
              db, resourceRoot, equipmentSnapshot.characterId())
          .forEach((calculateKey4, v) -> extra.merge(calculateKey4, v, Double::sum));
      for (var entry2 : extra.entrySet()) {
        var meta = (Metadata) lookup.get(entry2.getKey());
        if ((meta != null && meta.numeric()) || localLookup.containsKey(entry2.getKey())) {
          members.add(entry2.getKey());
          sortedLookup.merge(entry2.getKey(), entry2.getValue(), Double::sum);
        }
      }
    }
    new QuestAuxiliaryDao(this.db)
        .statuses(equipmentSnapshot.characterId())
        .forEach(
            (calculateKey5, inputIdentifier) ->
                sortedLookup.merge(calculateKey5, inputIdentifier.doubleValue(), Double::sum));
    vipEffectsDao
        .activeForCharacter(equipmentSnapshot.characterId())
        .statuses()
        .forEach(
            (calculateKey6, localDoubleValue) ->
                sortedLookup.merge(calculateKey6, localDoubleValue, Double::sum));
  }

  private static TreeMap convertStatusWireTypes(
      Map<String, Double> sortedLookup, Map lookup, Map localLookup) {
    TreeMap currentSortedLookup = new TreeMap();

    for (Entry entry3 :
        (java.lang.Iterable<Entry>) (java.lang.Iterable<?>) (sortedLookup.entrySet())) {
      PlayerStatusCalculator.Metadata metadata2 =
          (PlayerStatusCalculator.Metadata) lookup.get(entry3.getKey());
      if (metadata2 == null) {
        String text4 = (String) localLookup.get(entry3.getKey());
        if (text4 == null) {
          throw new IllegalStateException("No actor status type: " + (String) entry3.getKey());
        }

        metadata2 = new PlayerStatusCalculator.Metadata(text4, null, null);
      }

      if (metadata2.numeric()) {
        currentSortedLookup.put(
            (String) entry3.getKey(), metadata2.convert((Double) entry3.getValue()));
      }
    }
    return currentSortedLookup;
  }

  private PlayerStatusCalculator.Formula loadFormula() throws Exception {
    Path path = this.formulaRoot.resolve("PlayerStatus.lua");
    Path currentPath = this.formulaRoot.resolve("UpdateStatus.lua");
    String toMillis =
        Files.getLastModifiedTime(path).toMillis()
            + ":"
            + Files.size(path)
            + ":"
            + Files.getLastModifiedTime(currentPath).toMillis()
            + ":"
            + Files.size(currentPath);
    if (this.formula != null && toMillis.equals(this.fileStamp)) {
      return this.formula;
    } else {
      byte[] allBytes = Files.readAllBytes(path);
      byte[] currentAllBytes = Files.readAllBytes(currentPath);
      String currentStripComments = stripComments(readScript(allBytes));
      String localStripComments = stripComments(readScript(currentAllBytes));
      TreeMap<String, TreeMap<String, TreeMap<String, Double>>> sortedLookup =
          readGrowthLiterals(currentStripComments);
      {
        TreeMap currentSortedLookup = defineGrowthClasses(sortedLookup);

        TreeMap sortedLookup2 = deriveStatusTypes(currentSortedLookup, localStripComments);
        {
          Map currentLookup =
              literalSetters(functionBody(localStripComments, "CommonStatusInit"), sortedLookup2);
          Map localLookup =
              literalSetters(
                  functionBody(localStripComments, "CalculatePlayerStatus"), sortedLookup2);
          String currentDigest = digest(allBytes) + ":" + digest(currentAllBytes);
          this.formula =
              new PlayerStatusCalculator.Formula(
                  Map.copyOf(currentSortedLookup),
                  Map.copyOf(currentLookup),
                  Map.copyOf(localLookup),
                  Map.copyOf(sortedLookup2),
                  currentDigest);
          this.fileStamp = toMillis;
          return this.formula;
        }
      }
    }
  }

  private static TreeMap<String, TreeMap<String, TreeMap<String, Double>>> readGrowthLiterals(
      String currentStripComments) {
    TreeMap<String, TreeMap<String, TreeMap<String, Double>>> sortedLookup = new TreeMap<>();
    Matcher matcher = GROWTH.matcher(currentStripComments);
    int number = 0;

    while (matcher.find()) {
      number++;
      sortedLookup
          .computeIfAbsent(matcher.group(1), formulaKey -> new TreeMap<>())
          .computeIfAbsent(matcher.group(2), inputFormulaKey -> new TreeMap<>())
          .put(matcher.group(3), Double.parseDouble(matcher.group(4)));
    }

    Matcher currentMatcher =
        Pattern.compile("\\.(?:Basis|Increment)\\s*=").matcher(currentStripComments);
    int currentNumber = 0;

    while (currentMatcher.find()) {
      currentNumber++;
    }
    if (number != currentNumber) {
      throw new IllegalStateException("PlayerStatus.lua contains a non-literal growth formula");
    }
    return sortedLookup;
  }

  private static TreeMap defineGrowthClasses(
      Map<String, TreeMap<String, TreeMap<String, Double>>> sortedLookup) {
    TreeMap currentSortedLookup = new TreeMap();

    for (Entry entry :
        (java.lang.Iterable<Entry>) (java.lang.Iterable<?>) (sortedLookup.entrySet())) {
      TreeMap localSortedLookup = new TreeMap();

      for (Entry currentEntry :
          (java.lang.Iterable<Entry>)
              (java.lang.Iterable<?>) (((Map) entry.getValue()).entrySet())) {
        if (!((Map) currentEntry.getValue()).keySet().containsAll(Set.of("Basis", "Increment"))) {
          throw new IllegalStateException(
              "Incomplete growth definition: "
                  + (String) entry.getKey()
                  + "/"
                  + (String) currentEntry.getKey());
        }

        localSortedLookup.put(
            (String) currentEntry.getKey(),
            new PlayerStatusCalculator.Growth(
                (Double) ((Map) currentEntry.getValue()).get("Basis"),
                (Double) ((Map) currentEntry.getValue()).get("Increment")));
      }

      currentSortedLookup.put((String) entry.getKey(), Map.copyOf(localSortedLookup));
    }
    return currentSortedLookup;
  }

  private static TreeMap deriveStatusTypes(TreeMap currentSortedLookup, String localStripComments) {
    TreeMap sortedLookup2 = new TreeMap();
    HashSet members = new HashSet();
    Matcher localMatcher =
        Pattern.compile("local\\s+hasFloatStatusList\\s*=\\s*\\{([^}]+)}")
            .matcher(localStripComments);
    if (!localMatcher.find()) {
      throw new IllegalStateException("Missing hasFloatStatusList formula");
    }
    Matcher matcher2 = Pattern.compile("\"([^\"]+)\"").matcher(localMatcher.group(1));

    while (matcher2.find()) {
      members.add(matcher2.group(1));
    }

    for (Map lookup :
        (java.lang.Iterable<Map>) (java.lang.Iterable<?>) (currentSortedLookup.values())) {
      for (String text : (java.lang.Iterable<String>) (java.lang.Iterable<?>) (lookup.keySet())) {
        String wireType;
        if ("MaxHp".equals(text)) {
          wireType = "Int64";
        } else {
          if (members.contains(text)) {
            wireType = "Float";
          } else {
            wireType = "Int";
          }
        }
        sortedLookup2.put(text, wireType);
      }
    }
    return sortedLookup2;
  }

  private static Map<String, Double> literalSetters(
      String literalSettersKey, Map<String, String> lookup) {
    TreeMap sortedLookup = new TreeMap();
    Matcher matcher = SETTER.matcher(literalSettersKey);
    int number = 0;

    while (matcher.find()) {
      number++;
      sortedLookup.put(matcher.group(2), Double.parseDouble(matcher.group(3)));
      lookup.put(matcher.group(2), matcher.group(1));
    }

    Matcher currentMatcher =
        Pattern.compile("actor:Set(?:Int64|Int|Float)\\(\\s*\"[^\"]+\"\\s*,")
            .matcher(literalSettersKey);
    int currentNumber = 0;

    while (currentMatcher.find()) {
      currentNumber++;
    }

    if (number != currentNumber) {
      throw new IllegalStateException("Non-literal numeric actor default in UpdateStatus.lua");
    } else {
      return sortedLookup;
    }
  }

  private static String functionBody(String functionBodyKey, String inputFunctionBodyKey) {
    Matcher matcher =
        Pattern.compile(
                "(?m)^\\s*function\\s+" + Pattern.quote(inputFunctionBodyKey) + "\\s*\\([^)]*\\)")
            .matcher(functionBodyKey);
    if (!matcher.find()) {
      throw new IllegalStateException("Missing formula function: " + inputFunctionBodyKey);
    } else {
      int end = matcher.end();
      Matcher currentMatcher = Pattern.compile("(?m)^\\s*function\\s+").matcher(functionBodyKey);
      return currentMatcher.find(end)
          ? functionBodyKey.substring(end, currentMatcher.start())
          : functionBodyKey.substring(end);
    }
  }

  private Map<String, PlayerStatusCalculator.Metadata> readMetadata() throws Exception {
    TreeMap sortedLookup = new TreeMap();

    try (Connection connection = this.db.open();
        PreparedStatement findDefaultStatusData =
            connection.prepareStatement(
                "SELECT Key,StatusType,Range FROM DefaultStatusData ORDER BY row_id");
        ResultSet rows = findDefaultStatusData.executeQuery(); ) {
      while (rows.next()) {
        String text = rows.getString(3);
        Double doubleValue = null;
        Double currentDoubleValue = null;
        if (text != null && !text.isBlank()) {
          Matcher matcher = RANGE.matcher(text);
          if (!matcher.matches()) {
            throw new IllegalStateException(
                "Invalid actor status range: " + rows.getString(1) + "=" + text);
          }

          doubleValue = Double.parseDouble(matcher.group(1));
          currentDoubleValue = Double.parseDouble(matcher.group(2));
        }

        sortedLookup.put(
            rows.getString(1),
            new PlayerStatusCalculator.Metadata(
                rows.getString(2), doubleValue, currentDoubleValue));
      }
    }

    return sortedLookup;
  }

  private static boolean numeric(String numericKey) {
    return numericKey != null
        && (numericKey.equalsIgnoreCase("Float")
            || numericKey.equalsIgnoreCase("Int")
            || numericKey.equalsIgnoreCase("Int64"));
  }

  private static String readScript(byte[] payload) {
    if (payload.length >= 2 && (payload[0] & 255) == 255 && (payload[1] & 255) == 254) {
      return new String(payload, 2, payload.length - 2, StandardCharsets.UTF_16LE);
    } else {
      return payload.length >= 2 && (payload[0] & 255) == 254 && (payload[1] & 255) == 255
          ? new String(payload, 2, payload.length - 2, StandardCharsets.UTF_16BE)
          : new String(payload, StandardCharsets.ISO_8859_1);
    }
  }

  private static String stripComments(String string) {
    StringBuilder stringBuilder = new StringBuilder(string.length());
    int n = 0;
    char c = '\u0000';
    while (n < string.length()) {
      char c2 = string.charAt(n);
      if (c != '\u0000') {
        stringBuilder.append(c2);
        ++n;
        if (c2 == '\\' && n < string.length()) {
          stringBuilder.append(string.charAt(n++));
          continue;
        }
        if (c2 != c) {
          continue;
        }

        c = '\u0000';
        continue;
      }
      if (c2 == '\'' || c2 == '\"') {
        c = c2;
        stringBuilder.append(c2);
        ++n;
        continue;
      }
      if (c2 == '-' && n + 1 < string.length() && string.charAt(n + 1) == '-') {
        n = blankLuaComment(string, stringBuilder, n);
        continue;
      }
      stringBuilder.append(c2);
      ++n;
    }
    return stringBuilder.toString();
  }

  private static int blankLuaComment(String script, StringBuilder result, int start) {
    int opening = start + 2;
    if (opening < script.length() && script.charAt(opening) == '[') {
      int marks = opening + 1;
      while (marks < script.length() && script.charAt(marks) == '=') {
        marks++;
      }
      if (marks < script.length() && script.charAt(marks) == '[') {
        String terminator = "]" + script.substring(opening + 1, marks) + "]";
        int finish = script.indexOf(terminator, marks + 1);
        if (finish < 0) {
          throw new IllegalStateException("Unterminated Lua block comment");
        }
        int end = finish + terminator.length();
        for (int index = start; index < end; index++) {
          result.append(script.charAt(index) == '\n' ? '\n' : ' ');
        }
        return end;
      }
    }
    int index = start;
    while (index < script.length() && script.charAt(index) != '\n') {
      result.append(' ');
      index++;
    }
    return index;
  }

  private static String digest(byte[] payload) throws Exception {
    return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(payload));
  }

  private static record Formula(
      Map<String, Map<String, PlayerStatusCalculator.Growth>> classes,
      Map<String, Double> commonDefaults,
      Map<String, Double> playerDefaults,
      Map<String, String> types,
      String version) {}

  private static record Growth(double basis, double increment) {}

  private static record Metadata(String type, Double min, Double max) {
    boolean numeric() {
      return PlayerStatusCalculator.numeric(this.type);
    }

    double convert(double amount) {
      if (!Double.isFinite(amount)) {
        throw new IllegalArgumentException("Non-finite actor status");
      } else {
        if (this.min != null) {
          amount = Math.max(this.min, amount);
        }

        if (this.max != null) {
          amount = Math.min(this.max, amount);
        }

        if ("Int64".equalsIgnoreCase(this.type)) {
          return (double) ((long) amount);
        } else {
          return "Int".equalsIgnoreCase(this.type) ? (double) ((int) amount) : amount;
        }
      }
    }
  }

  public static record Result(Map<String, Double> values, String revision) {
    public Result(Map<String, Double> values, String revision) {
      values = Collections.unmodifiableMap(new LinkedHashMap(values));
      this.values = values;
      this.revision = revision;
    }
  }
}
