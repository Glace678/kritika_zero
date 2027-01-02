// 【模块职责】汇总角色基础、成长与装备等数值，用于属性状态投影。
// 【上游入口与下游输出】GameContext 与 ActorEquipmentStatusSync 调用；从 DefaultStatusData 等来源读取属性规则。
// 【线程模型与不变量】计算入口同步，输出当前计算的数值和修订标识，不作为发奖入口。
// 【安全修改指南（供人类与轻量 AI 阅读）】扩属性键时先核对规则单位和来源，验证穿脱装备的状态差异。

package org.jfzr.game;

import org.jfzr.game.StatusFormulaSource.Formula;
import org.jfzr.game.StatusFormulaSource.Growth;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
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

public final class PlayerStatusCalculator {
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
  private final StatusFormulaSource formulas;
  private final StatusItemProjection gear;

  private record CacheKey(
      String cls,
      int level,
      String equipment,
      String formula,
      int honorSteps,
      boolean zenithGrowth,
      org.jfzr.feature.Phase3Gear.Revision state,
      String p12Revision,
      String guildSkillRevision) {}

  private record Cached(CacheKey key, Result result, long expiresAtEpochMs) {}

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
    this.formulas = new StatusFormulaSource(path.resolve("Common/Script/Formula"));
    this.gear = new StatusItemProjection(db);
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
      Formula currentFormula = formulas.load();
      boolean available = org.jfzr.feature.SoloGuildProgress.catalog(db) != null;
      var rev = available
          ? org.jfzr.feature.Phase3Gear.revision(db, equipmentSnapshot.characterId())
          : null;
      int honorSteps = ZenithWeaponCurve.steps(db.solo(), equipmentSnapshot);
      boolean growth = ZenithGrowth.enabled(db.solo());
      String p12Rev = gear.p12Revision(equipmentSnapshot.characterId());
      String guildSkillRev = available
          ? gear.guildSkillRevision(equipmentSnapshot.characterId())
          : "0";
      var ck = new CacheKey(calculateKey, calculateIndex, equipmentSnapshot.revision(),
          currentFormula.version(), honorSteps, growth, rev, p12Rev, guildSkillRev);
      long nowMs = System.currentTimeMillis();
      var last = cached.get(equipmentSnapshot.characterId());
      if (rev != null && last != null && last.key.equals(ck) && nowMs < last.expiresAtEpochMs()) {
        return last.result;
      }
      var activeTitles = new ArrayList<org.jfzr.feature.TitleSelection.SelectedDetail>();
      var answer = assembleStatus(calculateKey, calculateIndex, equipmentSnapshot,
          currentFormula, available, honorSteps, growth, activeTitles);
      if (rev != null
          && rev.equals(org.jfzr.feature.Phase3Gear.revision(db, equipmentSnapshot.characterId()))
          && p12Rev.equals(gear.p12Revision(equipmentSnapshot.characterId()))
          && guildSkillRev.equals(gear.guildSkillRevision(equipmentSnapshot.characterId()))) {
        long expiresAt = StatusItemProjection.nextExpiryEpochMs(
            db, equipmentSnapshot.characterId(), rev, activeTitles, nowMs);
        cached.put(equipmentSnapshot.characterId(), new Cached(ck, answer, expiresAt));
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

  public Result freshStatus(
      String classCode,
      int level,
      EquipmentSnapshot equipmentSnapshot,
      String sessionPublishedRevision,
      Map<String, Double> sessionValues) {
    Result authoritative = calculate(classCode, level, equipmentSnapshot);
    if (sessionPublishedRevision != null
        && !sessionPublishedRevision.isBlank()
        && sessionPublishedRevision.equals(authoritative.revision())
        && sessionValues != null
        && !sessionValues.isEmpty()) {
      return new Result(sessionValues, sessionPublishedRevision);
    }
    return authoritative;
  }

  private Result assembleStatus(String calculateKey, int calculateIndex,
      EquipmentSnapshot equipmentSnapshot, Formula currentFormula, boolean available,
      int honorSteps, boolean zenithGrowth,
      List<org.jfzr.feature.TitleSelection.SelectedDetail> activeTitles) throws Exception {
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
    var p12 = gear.loadP12Context(equipmentSnapshot.characterId());

    Set members =
        gear.initializeStatusKeys(sortedLookup, lookup, localLookup, vipEffectsDao, equipmentSnapshot, p12);

    applyFormulaDefaults(sortedLookup, currentFormula);
    if (zenithGrowth) {
      applyZenithBase(sortedLookup, currentFormula, calculateIndex);
    }

    Set<Long> seenInstanceIds = new HashSet<>();
    for (EquipmentSnapshot.Item currentItem : equipmentSnapshot.items()) {
      if (currentItem.inventoryId() > 0L && !seenInstanceIds.add(currentItem.inventoryId())) {
        continue;
      }
      int primaryRank = ZenithWeaponCurve.primaryRank(currentItem, honorSteps);
      gear.apply(
          equipmentSnapshot.characterId(), sortedLookup, lookup, localLookup, currentItem, primaryRank, p12);
    }

    applyCharacterBonuses(sortedLookup, lookup, localLookup, members, equipmentSnapshot,
        vipEffectsDao, available, activeTitles);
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
        currentSortedLookup, StatusFormulaSource.digest(text5.getBytes(StandardCharsets.UTF_8)));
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
    double published = metadata.convert("AttackPower", projection.attack());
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
    stats.put("DamagePlusRate", percentage.convert("DamagePlusRate", projection.correctedRate(prior)));
  }

  private Map resolveClassGrowth(
      Formula currentFormula, String calculateKey) {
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
      Growth currentGrowth =
          (Growth) entry.getValue();
      sortedLookup.put(
          (String) entry.getKey(),
          currentGrowth.basis() + currentGrowth.increment() * (double) (calculateIndex - 1));
    }
  }

  private static void applyFormulaDefaults(
      Map<String, Double> sortedLookup, Formula currentFormula) {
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

  private void applyCharacterBonuses(Map<String, Double> sortedLookup, Map lookup,
      Map localLookup, Set members, EquipmentSnapshot equipmentSnapshot,
      VipEffectsDao vipEffectsDao, boolean available,
      List<org.jfzr.feature.TitleSelection.SelectedDetail> activeTitles) {
    if (available || db.solo().enabled()) {
      var extra = new java.util.HashMap<String, Double>();
      if (available) {
        extra.putAll(org.jfzr.feature.Phase3Gear.bonuses(db, equipmentSnapshot.characterId()));
        org.jfzr.feature.SoloGuildProgress.bonuses(db, equipmentSnapshot.characterId())
            .forEach((calculateKey2, v) -> extra.merge(calculateKey2, v, Double::sum));
      }
      var titleSummary = org.jfzr.feature.TitleSelection.bonusSummary(
          db, equipmentSnapshot.characterId(), Instant.now().getEpochSecond());
      activeTitles.addAll(titleSummary.equipped());
      titleSummary.totalBonuses()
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
        String statKey = (String) entry3.getKey();
        currentSortedLookup.put(statKey, metadata2.convert(statKey, (Double) entry3.getValue()));
      }
    }
    return currentSortedLookup;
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

  static boolean numeric(String numericKey) {
    return numericKey != null
        && (numericKey.equalsIgnoreCase("Float")
            || numericKey.equalsIgnoreCase("Int")
            || numericKey.equalsIgnoreCase("Int64"));
  }

  static record Metadata(String type, Double min, Double max) {
    boolean numeric() {
      return PlayerStatusCalculator.numeric(this.type);
    }

    double convert(double amount) {
      return this.convert("<unnamed>", amount);
    }

    double convert(String statKey, double amount) {
      return StatusStatBounds.convertPanelValue(statKey, amount, this);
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
