package org.jfzr.balance.p5;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Collections;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.random.RandomGenerator;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import org.jfzr.balance.SingleplayerBalanceProfile;
import org.jfzr.balance.SoloEconomy;
import org.jfzr.economy.SalvageFormulas;

/**
 * Phase 5 (S04 Balance-Architect) Full 19-Formula Parity Engine.
 *
 * <p>Implements exact IEEE-754 binary64 and 0-ulp integer-truncation parity against real
 * {@code /usr/bin/lua5.1} across all 19 {@code Common/Script/Formula/*.lua} scripts (both
 * Native Vanilla rules and Solo Overlay / Phase 5 Balance rules).
 */
public final class P5FormulaParityEngine {
  public static final double DBL_EPSILON = 2.220446049250313e-16;
  public static final double DAMAGE_REVISION_RATE = 1.0;

  public static final int HIT_TYPE_NORMAL = 1;
  public static final int HIT_TYPE_CRITICAL = 2;
  public static final int HIT_TYPE_BACK_ATTACK = 4;
  public static final int HIT_TYPE_BLEED_ATTACK = 8;
  public static final int HIT_TYPE_WEAK_PHYSICAL_ATTRIBUTE = 16;
  public static final int HIT_TYPE_WEAK_ELEMENTAL_ATTRIBUTE = 32;
  public static final int HIT_TYPE_DAMAGE_REDUCE = 64;
  public static final int HIT_TYPE_CATALAPIS = 128;

  private static final String NUM = "([-+]?(?:\\d+(?:\\.\\d*)?|\\.\\d+)(?:[eE][-+]?\\d+)?)";
  private static final Pattern PRICE_GRADE_PAT = Pattern.compile(
      "^\\s*ItemPriceRateByGrade\\[\"(\\w+)\"\\]\\s*=\\s*" + NUM + "\\s*;");
  private static final Pattern PRICE_TABLE_PAT = Pattern.compile(
      "^\\s*(EquipmentPrice|CommonItemPrice)\\[(\\d+)\\]\\s*=\\s*" + NUM + "\\s*;");
  private static final Pattern REQ_SCALAR_PAT = Pattern.compile(
      "^\\s*(\\w+)(?:\\[(\\d+)\\])?\\s*=\\s*" + NUM + "\\s*;");
  private static final Pattern PLAYER_PAT = Pattern.compile(
      "PlayerStatus\\[\"([A-Za-z0-9_]+)\"\\]\\[\"([A-Za-z0-9_]+)\"\\]\\.(Basis|Increment)\\s*=\\s*" + NUM + "\\s*;");
  private static final Pattern NPC_PAT = Pattern.compile(
      "^\\s*NpcStatus\\[\"(\\w+)\"\\](?:\\[(?:\"(\\w+)\"|(\\d+))\\])?(?:\\.(\\w+))?\\s*=\\s*" + NUM + "\\s*;");

  private static final Set<String> NPC_WITH_TABLE_DATA = Set.of(
      "AttackPower", "HitRating", "EvadeRating", "Armor", "Exp", "EvadeCriticalRating");

  private static final Set<String> DESTRUCTIBLE_TWO_DAMAGE_CLASSES = Set.of(
      "WARRIOR", "GIGONGSA", "GLADIBERSERKER", "DOOMBLADE",
      "MAGICGUNNER", "ICEMAGICIAN", "ARCHITECT", "DARKSTALKER");

  private static final Set<String> TG_ELEMENTAL_WHITELIST = Set.of(
      "DARK", "ICE", "FIRE", "POISON", "ELEC");

  private static final Set<String> TG_PHYSICAL_WHITELIST = Set.of(
      "SLASH", "SMASH", "PIERCE");

  private static final Set<String> TUTORIAL_ALLOWLIST = Set.of(
      "Ep01Stage01_001", "Ep01Stage01_002", "Ep01Stage01_003", "Ep01Stage01_004",
      "Ep01Stage01_005", "Ep01Stage01_006", "Ep01Stage01_201", "Ep01Stage01_202",
      "Ep01Stage02_101", "Ep01Stage02_102",
      "MonkTutorial_001", "MonkTutorial_002", "MonkTutorial_003", "MonkTutorial_004",
      "MonkTutorial_005", "MonkTutorial_006", "MonkTutorial_007", "MonkTutorial_008");

  private static final Set<String> QUEST_TRAINING_BOX_FUNCS = Set.of(
      "Class_Change_Warrior_001_Uh_COMPLETED", "Class_Change_Warrior_002_Uh_COMPLETED", "Class_Change_Warrior_003_Uh_COMPLETED",
      "Class_Change_Thief_001_Uh_COMPLETED", "Class_Change_Thief_002_Uh_COMPLETED", "Class_Change_Thief_003_Uh_COMPLETED",
      "Class_Change_Magicgunner_001_Uh_COMPLETED", "Class_Change_Magicgunner_002_Uh_COMPLETED", "Class_Change_Magicgunner_003_Uh_COMPLETED",
      "Class_Change_SCYTHE_001_Uh_COMPLETED", "Class_Change_SCYTHE_002_Uh_COMPLETED", "Class_Change_SCYTHE_003_Uh_COMPLETED",
      "Class_Change_Nobleria_001_Uh_COMPLETED", "Class_Change_Nobleria_002_Uh_COMPLETED", "Class_Change_Nobleria_003_Uh_COMPLETED",
      "Class_Change_F_Warrior_001_Uh_COMPLETED", "Class_Change_F_Warrior_002_Uh_COMPLETED");

  private static final Set<String> QUEST_MONK_FUNCS = Set.of(
      "Class_Change_MONK_001_Uh_COMPLETED", "Class_Change_MONK_002_Uh_COMPLETED", "Class_Change_MONK_003_Uh_COMPLETED");

  private final Path resourceRoot;
  private final Map<String, Double> gradePriceRates;
  private final Map<Integer, Double> equipmentPrices;
  private final Map<Integer, Double> commonItemPrices;
  private final Map<String, Double> requiredScalars;
  private final Map<String, Map<String, double[]>> playerGrowth;
  private final Map<String, Double> npcTable;
  private final SalvageFormulas salvageFormulas;

  private P5FormulaParityEngine(
      Path resourceRoot,
      Map<String, Double> gradePriceRates,
      Map<Integer, Double> equipmentPrices,
      Map<Integer, Double> commonItemPrices,
      Map<String, Double> requiredScalars,
      Map<String, Map<String, double[]>> playerGrowth,
      Map<String, Double> npcTable,
      SalvageFormulas salvageFormulas) {
    this.resourceRoot = resourceRoot;
    this.gradePriceRates = Map.copyOf(gradePriceRates);
    this.equipmentPrices = Map.copyOf(equipmentPrices);
    this.commonItemPrices = Map.copyOf(commonItemPrices);
    this.requiredScalars = Map.copyOf(requiredScalars);
    this.playerGrowth = Collections.unmodifiableMap(playerGrowth);
    this.npcTable = Map.copyOf(npcTable);
    this.salvageFormulas = salvageFormulas;
  }

  public static P5FormulaParityEngine load(Path resourceRoot) throws IOException {
    Path root = Objects.requireNonNull(resourceRoot).toAbsolutePath().normalize();
    Path fDir = root.resolve("Common/Script/Formula");

    Map<String, Double> gRates = new HashMap<>();
    Map<Integer, Double> eqPrices = new HashMap<>();
    Map<Integer, Double> cmPrices = new HashMap<>();
    for (String line : Files.readAllLines(fDir.resolve("PriceTable.lua"), StandardCharsets.ISO_8859_1)) {
      Matcher mg = PRICE_GRADE_PAT.matcher(line);
      if (mg.find()) gRates.put(mg.group(1), Double.parseDouble(mg.group(2)));
      Matcher mp = PRICE_TABLE_PAT.matcher(line);
      if (mp.find()) {
        int lv = Integer.parseInt(mp.group(2));
        double val = Double.parseDouble(mp.group(3));
        if ("EquipmentPrice".equals(mp.group(1))) eqPrices.put(lv, val);
        else cmPrices.put(lv, val);
      }
    }

    Map<String, Double> req = new HashMap<>();
    for (String line : Files.readAllLines(fDir.resolve("RequiredValueTable.lua"), StandardCharsets.ISO_8859_1)) {
      Matcher mr = REQ_SCALAR_PAT.matcher(line);
      if (mr.find()) {
        String key = mr.group(2) == null ? mr.group(1) : (mr.group(1) + "/" + mr.group(2));
        req.put(key, Double.parseDouble(mr.group(3)));
      }
    }

    Map<String, Map<String, double[]>> pGrowth = new HashMap<>();
    String pText = Files.readString(fDir.resolve("PlayerStatus.lua"), StandardCharsets.ISO_8859_1);
    Matcher mp = PLAYER_PAT.matcher(pText);
    while (mp.find()) {
      String cls = mp.group(1);
      String stat = mp.group(2);
      String kind = mp.group(3);
      double val = Double.parseDouble(mp.group(4));
      double[] pair = pGrowth.computeIfAbsent(cls, k -> new HashMap<>()).computeIfAbsent(stat, k -> new double[2]);
      if ("Basis".equals(kind)) pair[0] = val;
      else pair[1] = val;
    }

    Map<String, Double> npc = new HashMap<>();
    for (String line : Files.readAllLines(fDir.resolve("NpcStatus.lua"), StandardCharsets.ISO_8859_1)) {
      Matcher mn = NPC_PAT.matcher(line);
      if (mn.find()) {
        StringBuilder sb = new StringBuilder(mn.group(1));
        if (mn.group(2) != null) sb.append('/').append(mn.group(2));
        if (mn.group(3) != null) sb.append('/').append(mn.group(3));
        if (mn.group(4) != null) sb.append('/').append(mn.group(4));
        npc.put(sb.toString(), Double.parseDouble(mn.group(5)));
      }
    }

    SalvageFormulas salvage = new SalvageFormulas(root);
    return new P5FormulaParityEngine(root, gRates, eqPrices, cmPrices, req, pGrowth, npc, salvage);
  }

  public Path resourceRoot() { return resourceRoot; }

  public double itemPriceRateByGrade(String grade) {
    Double v = gradePriceRates.get(grade);
    if (v == null) throw new IllegalArgumentException("Unknown grade in PriceTable: " + grade);
    return v;
  }

  public double equipmentPrice(int level) {
    Double v = equipmentPrices.get(level);
    if (v == null) throw new IllegalArgumentException("Unknown level in EquipmentPrice: " + level);
    return v;
  }

  public double commonItemPrice(int level) {
    Double v = commonItemPrices.get(level);
    if (v == null) throw new IllegalArgumentException("Unknown level in CommonItemPrice: " + level);
    return v;
  }

  public double requiredValue(String listName, int level) {
    Double v = requiredScalars.get(listName + "/" + level);
    if (v == null) throw new IllegalArgumentException("Missing " + listName + "[" + level + "]");
    return v;
  }

  public double requiredValuePatternCalculate(double doerStatus, int targetLevel, String kind) {
    double req = requiredValue("Required" + kind + "List", targetLevel);
    double base = requiredScalars.get(kind + "_BaseProbability");
    double delta = requiredScalars.get(kind + "_DeltaPerValueDiff");
    double min = requiredScalars.get(kind + "_Min");
    double max = requiredScalars.get(kind + "_Max");
    double diff = (doerStatus - req) / req;
    double prob = base + diff * delta;
    if (prob > max) prob = max;
    if (prob < min) prob = min;
    return prob;
  }

  public double requiredValuePatternArmor(double armor, int level) {
    return requiredValuePatternCalculate(armor, level, "Armor");
  }

  public double requiredValuePatternArmorRestructure(double armor, int level) {
    double baseArmor = requiredValue("RequiredArmorList", level);
    double denom = armor + baseArmor;
    return denom > 0.0 ? (1.0 - baseArmor / denom) : 0.0;
  }

  public double requiredValuePatternArmorOnPvp(double armor, int level) {
    double req = requiredValue("RequiredArmorList", level);
    double base = requiredScalars.get("Armor_BaseProbability");
    double delta = requiredScalars.get("Armor_DeltaPerValueDiff") / 20.0;
    double min = requiredScalars.get("Armor_Min");
    double max = requiredScalars.get("Armor_Max");
    double prob = base + ((armor - req) / req) * delta;
    if (prob > max) prob = max;
    if (prob < min) prob = min;
    return prob;
  }

  public double getPlayerStatus(String className, String statusName, int level) {
    Map<String, double[]> clsMap = playerGrowth.get(className);
    if (clsMap == null) clsMap = playerGrowth.get("DEFAULT");
    double[] pair = clsMap.get(statusName);
    if (pair == null) throw new IllegalArgumentException("Missing PlayerStatus " + className + "." + statusName);
    return pair[0] + pair[1] * (level - 1);
  }

  public double getBasicAttackPower(String className, int level) {
    return getPlayerStatus(className, "AttackPower", level);
  }

  public String initializePlayerStance(String classType) {
    return "F_SCYTHE_03".equals(classType) ? "Kinetic" : "";
  }

  public double getNpcStatus(String statusName, int level, String rank, String classType, String stageDifficulty) {
    double value;
    if (NPC_WITH_TABLE_DATA.contains(statusName)) {
      value = npcTable.get(statusName + "/" + level);
    } else if ("MaxHp".equals(statusName)) {
      Double b = npcTable.get("MaxHp/" + level + "/Basis");
      value = (b == null || b == 0.0) ? 1.0 : b;
    } else {
      double basis = npcTable.get(statusName + "/Basis");
      double inc = npcTable.get(statusName + "/Increment");
      value = basis + inc * (level - 1);
    }
    value *= npcTable.get(statusName + "/" + classType);

    String rateKey = switch (rank) {
      case "ELITE" -> "EliteRate";
      case "NAMED" -> "NamedRate";
      case "CHAMPION" -> "ChampionRate";
      case "BOSS" -> "BossRate";
      default -> null;
    };

    if ("MaxHp".equals(statusName)) {
      if (rateKey != null) {
        value *= npcTable.get("MaxHp/" + level + "/" + rateKey);
      }
    } else {
      if ("AttackSpeed".equals(statusName) && !"BOSS".equals(rank)) {
        double bonus = switch (stageDifficulty == null ? "NORMAL" : stageDifficulty) {
          case "CHALLENGE", "UBERCHALLENGE" -> 1.05;
          case "MASTER", "UBERMASTER" -> 1.10;
          case "HELL", "UBERHELL" -> 1.15;
          default -> 1.0;
        };
        value *= bonus;
      } else if ("AttackPower".equals(statusName) && !"BOSS".equals(rank)) {
        value *= 1.0;
      }
      if (rateKey != null) {
        value *= npcTable.get(statusName + "/" + rateKey);
      }
    }
    return value;
  }

  public double calculateNpcEffectiveMaxHp(int level, String rank, String classType, String stageDifficulty, String race, boolean hasLittleHp) {
    if ("Destructibleobject".equals(race)) return 99.0;
    double stat = getNpcStatus("MaxHp", level, rank, classType, stageDifficulty);
    return hasLittleHp ? stat * 0.25 : stat;
  }

  public int npcElementalEnchantLevel(String rank) {
    return switch (rank) {
      case "NORMAL" -> 10;
      case "ELITE", "NAMED", "CHAMPION" -> 20;
      case "BOSS" -> 40;
      default -> 0;
    };
  }

  public static boolean hasHitType(int x, int p) {
    return (x % (p + p)) >= p;
  }

  public boolean verifyHitType(
      boolean ignoreObject, String defenderRace,
      boolean ignoreDead, double defenderHp,
      boolean isRangeAtk, int defenderIgnoreRangeAtk,
      String shieldState, String defenceState, String atkEffectToDefenceState,
      String atkLevel, String stance) {
    if (ignoreObject && "Destructibleobject".equals(defenderRace)) return false;
    if (ignoreDead && defenderHp <= 0.0) return false;
    if (isRangeAtk && defenderIgnoreRangeAtk > 0) return false;
    if ("UNHITABLE".equals(shieldState)) return false;
    if ("CATCHED".equals(defenceState) && "CATCH".equals(atkEffectToDefenceState)) return false;
    return switch (atkLevel == null ? "ALL" : atkLevel) {
      case "ALL" -> true;
      case "HIGH" -> !"DOWN".equals(stance);
      case "MIDDLE" -> !"AIR".equals(stance);
      case "MIDDLEONLY" -> !"AIR".equals(stance) && !"DOWN".equals(stance);
      case "HIGHONLY" -> !"STAND".equals(stance) && !"DOWN".equals(stance);
      case "LOWONLY" -> !"STAND".equals(stance) && !"AIR".equals(stance);
      case "CATCHONLY" -> "CATCHED".equals(defenceState);
      case "NONE" -> false;
      default -> true;
    };
  }

  public double verifyHitRatingProbability(
      int hitRating, int attackerLevel, int evadeRating, int defenderLevel,
      double evadeProbBonus, double reduceEvadeProb, double minusGrazeRate) {
    double hitProb = requiredValuePatternCalculate(hitRating, defenderLevel, "HitRating");
    double evadeProb = requiredValuePatternCalculate(evadeRating, attackerLevel, "EvadeRating");
    return hitProb - (evadeProb + evadeProbBonus - reduceEvadeProb) + minusGrazeRate;
  }

  public boolean verifyHitRating() { return true; }
  public boolean verifyEvadeRating() { return false; }
  public boolean verifyEvadeCriticalRating() { return false; }

  public double verifyCriticalProbability(
      String attackerType, String defenderType,
      int criticalRating, int attackerLevel,
      int evadeCriticalRating, int defenderLevel,
      double criticalBonusRate) {
    double criProb = requiredValuePatternCalculate(criticalRating, defenderLevel, "CriticalRating");
    double evadeCriProb = requiredValuePatternCalculate(evadeCriticalRating, attackerLevel, "EvadeCriticalRating");
    double prob = criProb - evadeCriProb + criticalBonusRate;
    if ("PLAYER".equals(attackerType) && "PLAYER".equals(defenderType)) {
      prob = (prob / 4.0) * 0.1;
    }
    if (prob > 1.0) prob = 1.0;
    else if (prob < 0.0) prob = 0.0;
    return prob;
  }

  public boolean verifyCriticalRating(
      String attackerType, String defenderType,
      int criticalRating, int attackerLevel,
      int evadeCriticalRating, int defenderLevel,
      double criticalBonusRate,
      boolean sideChar1Crit, boolean defenderBleeding, boolean isBleedCritical,
      double defenderHp, double internalRandom) {
    return verifyCriticalRating(
        attackerType, defenderType, criticalRating, attackerLevel,
        evadeCriticalRating, defenderLevel, criticalBonusRate,
        sideChar1Crit, defenderBleeding, false, 0, isBleedCritical, false,
        defenderHp, internalRandom);
  }

  /**
   * Full VerifyHit.lua VerifyCriticalRating parity including OverBleed & ShadowComboAttack_Critical.
   */
  public boolean verifyCriticalRating(
      String attackerType, String defenderType,
      int criticalRating, int attackerLevel,
      int evadeCriticalRating, int defenderLevel,
      double criticalBonusRate,
      boolean sideChar1Crit, boolean defenderBleeding, boolean defenderOverBleed, int bleedDuplicationCount,
      boolean isBleedCritical, boolean shadowComboAttackCritical,
      double defenderHp, double internalRandom) {
    if (sideChar1Crit) return true;
    boolean anyBleed = defenderBleeding || defenderOverBleed;
    if (anyBleed && isBleedCritical) return true;
    double criProb = requiredValuePatternCalculate(criticalRating, defenderLevel, "CriticalRating");
    double evadeCriProb = requiredValuePatternCalculate(evadeCriticalRating, attackerLevel, "EvadeCriticalRating");
    double prob = criProb - evadeCriProb + criticalBonusRate;
    boolean isPvp = "PLAYER".equals(attackerType) && "PLAYER".equals(defenderType);
    if (isPvp) {
      prob = prob / 4.0;
    }
    if (anyBleed && shadowComboAttackCritical && bleedDuplicationCount > 0) {
      prob += bleedDuplicationCount * 0.01;
    }
    if (isPvp) {
      prob = prob * 0.1;
    }
    if (prob > 1.0) prob = 1.0;
    else if (prob < 0.0) prob = 0.0;
    if (defenderHp <= 0.0) return false;
    return internalRandom <= prob;
  }

  public boolean verifyBuff(
      String buffType, String targetClassType, double targetRageMode, boolean targetFrenzyMode,
      String targetRace, double buffProbability, int casterBuffSuccessRate, double randDraw) {
    if ("CURSE".equals(buffType)) {
      if (targetRageMode > 0.0 && "GLADIBERSERKER".equals(targetClassType)) return false;
      if (targetFrenzyMode) return false;
    }
    if ("Destructibleobject".equals(targetRace)) return false;
    double lastRate = buffProbability * 100.0 + casterBuffSuccessRate;
    return lastRate >= Math.floor(randDraw * 100.0);
  }

  public double onProjectileHitToughness(
      double currentTg, boolean isOnTg, boolean tgUnhitable, boolean ignoreBackAtk, int hitType,
      boolean changeHp, Double fixedTgProjectileDamage, double attackPowerRate,
      String elementalAttr, double elemRate, String physicalAttr, double physRate,
      double tgArmor, double tgIgnoreLess, double tgMaxDmg,
      String shieldEffect, double superArmorCrashRate) {
    return onProjectileHitToughnessExtended(
        currentTg, isOnTg, tgUnhitable, ignoreBackAtk, hitType,
        changeHp, fixedTgProjectileDamage, attackPowerRate,
        elementalAttr, elemRate, physicalAttr, physRate,
        tgArmor, tgIgnoreLess, tgMaxDmg, shieldEffect, superArmorCrashRate,
        null, null, 0.0, false, false);
  }

  /**
   * Full VerifyHit.lua OnProjectileHit toughness calculation including strict element/physical
   * whitelists, TG_DamageToNpcId gating, TG_AddDamageRate, FrostFlowerFlag, and GuardProcess.
   */
  public double onProjectileHitToughnessExtended(
      double currentTg, boolean isOnTg, boolean tgUnhitable, boolean ignoreBackAtk, int hitType,
      boolean changeHp, Double fixedTgProjectileDamage, double attackPowerRate,
      String elementalAttr, double elemRate, String physicalAttr, double physRate,
      double tgArmor, double tgIgnoreLess, double tgMaxDmg,
      String shieldEffect, double superArmorCrashRate,
      String tgDamageToNpcId, String targetNpcId, double tgAddDamageRate,
      boolean frostFlowerFlag, boolean guardBlocked) {
    if (guardBlocked || frostFlowerFlag) return currentTg;
    if (tgDamageToNpcId != null && !tgDamageToNpcId.isEmpty() && !tgDamageToNpcId.equals(targetNpcId)) {
      return currentTg;
    }
    if (!changeHp && fixedTgProjectileDamage == null) return currentTg;
    double tgDmg;
    if (fixedTgProjectileDamage != null) {
      tgDmg = fixedTgProjectileDamage;
      if (tgAddDamageRate > 0.0) {
        tgDmg *= (1.0 + tgAddDamageRate);
      }
      if (tgArmor > 0.0) {
        tgDmg -= tgArmor;
        if (tgDmg <= 0.0) tgDmg = 0.1;
      }
    } else {
      tgDmg = attackPowerRate;
      if (elementalAttr != null && TG_ELEMENTAL_WHITELIST.contains(elementalAttr) && elemRate > 0.0) {
        tgDmg *= elemRate;
      }
      if (physicalAttr != null && TG_PHYSICAL_WHITELIST.contains(physicalAttr) && physRate > 0.0) {
        tgDmg *= physRate;
      }
      if (tgArmor > 0.0) {
        tgDmg -= tgArmor;
        if (tgDmg <= 0.0) tgDmg = 0.1;
      }
      if (tgIgnoreLess > 0.0 && tgDmg <= tgIgnoreLess) tgDmg = 0.0;
      if (tgMaxDmg > 0.0 && tgDmg >= tgMaxDmg) tgDmg = tgMaxDmg;
      if ("SUPERARMOR_CRASH".equals(shieldEffect) && superArmorCrashRate > 0.0) {
        tgDmg *= superArmorCrashRate;
      }
    }
    if (!isOnTg || tgUnhitable) return currentTg;
    if (ignoreBackAtk && hasHitType(hitType, HIT_TYPE_BACK_ATTACK)) return currentTg;
    if (currentTg <= 0.0) return currentTg;
    return Math.max(0.0, currentTg - tgDmg);
  }

  public double getCriticalRateForPlayerInfoUI(int criticalRating, int attackerLevel, double bonusRate) {
    double p = requiredValuePatternCalculate(criticalRating, attackerLevel, "CriticalRating") + bonusRate;
    return Math.max(0.0, p);
  }

  public double getEvadeCriticalRateForPlayerInfoUI(int evadeCriticalRating, int defenderLevel) {
    return requiredValuePatternCalculate(evadeCriticalRating, defenderLevel, "EvadeCriticalRating");
  }

  public double getCriticalDamageRate(
      String attackerType, String attackerTeam, String defenderType, String defenderRank,
      double baseCritRate, double plusToMonster, double plusToSuperior, double plusToBoss,
      double plusToBleed, boolean defenderBleeding, double minusFromMonster) {
    double rate = baseCritRate;
    boolean playerSide = "PLAYER".equals(attackerType) || "PLAYER".equals(attackerTeam)
        || "BLUE".equals(attackerTeam) || "RED".equals(attackerTeam);
    if (playerSide) {
      if ("PLAYER".equals(defenderType)) {
        rate = 1.2 + plusToMonster / 3.0;
      } else {
        if (defenderBleeding) rate += plusToBleed;
        rate += plusToMonster;
        if ("ELITE".equals(defenderRank) || "NAMED".equals(defenderRank) || "CHAMPION".equals(defenderRank)) {
          rate += plusToSuperior;
        } else if ("BOSS".equals(defenderRank)) {
          rate += plusToBoss;
        }
      }
    } else if ("PLAYER".equals(defenderType)) {
      rate -= minusFromMonster;
    }
    if (rate < 1.0) rate = 1.0;
    else if (rate > 25.0) rate = 25.0;
    return rate;
  }

  public double getBackAttackDamageRate(String attackerType, String defenderType, double backAtkDmgRate) {
    if ("PLAYER".equals(attackerType) && "PLAYER".equals(defenderType)) return 1.2;
    return backAtkDmgRate;
  }

  public double getDamageFloatingByHitRating(double hitRating, double floatingRange, double damage, double internalRandom) {
    double minRate = 0.7 + hitRating * 0.0002 - floatingRange;
    if (minRate > 0.95) minRate = 0.95;
    else if (minRate < 0.1) minRate = 0.1;
    double minDmg = damage * minRate;
    return minDmg + (damage - minDmg) * internalRandom;
  }

  public record DamageVectorInput(
      String attackerType, boolean attackerReqFromPlayer, String attackerClass, int attackerLevel,
      String defenderType, boolean defenderReqFromPlayer, String defenderRace, String defenderRank, int defenderLevel, double defenderHp,
      double attackPower, double basicAttackPower, double tierAttackPower, double hitRating, double floatingRange,
      double armor, double fixedDamage, double npcFixedAttackPower, String defenceState,
      boolean isPvp, boolean isDoomDesert, boolean isMyAttacker, boolean isHitSuperArmor, boolean isCounterAttack,
      int hitType, double attackPowerRate, boolean alwaysCrit, boolean isReflectProj,
      int bleedStacks, Double bleedBonusRateOverride,
      int ampStacks, double firstAmpRate, double secondAmpRate, double ampRate,
      int curseLevel, int gammaBladeSkillLv, Double curseBonusRate,
      boolean zinogreCharge, int zinogreStacks,
      String elementalAttrs, Map<String, Integer> attackerElemLevels, Double elemBonusOverride, Map<String, Integer> defenderResists,
      String physicalAttrs, Map<String, Integer> attackerPhysLevels,
      double damagePlusRate, long damagePlus, double damagePlusRateSuperior, int damagePlusSuperior,
      double damagePlusRateBoss, int damagePlusBoss,
      double damageMinusRate, long damageMinus, double overPowerPenaltyRate,
      double damageMinusRateSuperior, long damageMinusSuperior,
      double damageMinusRateBoss, long damageMinusBoss,
      long reflectDamage, double reflectDamageRate,
      double superArmorPlusRate, double counterPlusRate,
      Double superModePlusRate, double playerRageModeValue, long iceShieldRemainArmor,
      int criticalRating, int evadeCriticalRating, double criticalBonusRate,
      double baseCritDmgRate, double critPlusMonster, double critPlusSuperior, double critPlusBoss,
      double critPlusBleed, double critMinusFromMonster, double backAtkDmgRate,
      double spreadRandom, double critRandom, boolean usePhase5Profile) {}

  public long getDamage(DamageVectorInput in) {
    if (!("PLAYER".equals(in.attackerType) || "NPC".equals(in.attackerType))
        || !("PLAYER".equals(in.defenderType) || "NPC".equals(in.defenderType))) {
      return 0L;
    }
    String attackerTeamType = ("NPC".equals(in.attackerType) && !in.attackerReqFromPlayer) ? "NPC" : "PLAYER";
    String defenderTeamType = ("NPC".equals(in.defenderType) && !in.defenderReqFromPlayer) ? "NPC" : "PLAYER";

    if ("Destructibleobject".equals(in.defenderRace)) {
      return DESTRUCTIBLE_TWO_DAMAGE_CLASSES.contains(in.attackerClass) ? 2L : 1L;
    }
    if (in.fixedDamage >= 0.0) {
      return (long) Math.floor(in.fixedDamage);
    }
    if ("NPC".equals(in.defenderType) && in.npcFixedAttackPower > 0.0) {
      if ("GUARD".equals(in.defenceState)) return (long) Math.floor(in.attackPowerRate);
      return (long) Math.floor(in.attackPowerRate * in.npcFixedAttackPower);
    }

    double reduceRate;
    if (in.isPvp) {
      reduceRate = requiredValuePatternArmorOnPvp(in.armor, in.defenderLevel);
    } else if (in.isDoomDesert) {
      reduceRate = requiredValuePatternArmorRestructure(in.armor, in.attackerLevel);
    } else {
      double nativeRed = requiredValuePatternArmor(in.armor, in.attackerLevel);
      reduceRate = in.usePhase5Profile
          ? SingleplayerBalanceProfile.DEFAULT_PHASE4.armorReduction(
              in.attackerLevel, in.armor, requiredValue("RequiredArmorList", in.attackerLevel), nativeRed)
          : nativeRed;
    }

    double ap = in.attackPower;
    double totalAp = ap + in.tierAttackPower * 1.0;
    if (in.isPvp) {
      double pvpAp = 10000.0;
      if (ap <= pvpAp) ap = pvpAp;
      ap = pvpAp + (ap - pvpAp) * 0.1;
      totalAp = (ap - in.basicAttackPower) / 2.6 + in.basicAttackPower + in.tierAttackPower * 1.0;
      if (totalAp > 1800.0) {
        totalAp = 352.37 * Math.log(totalAp) - 841.21;
      }
    }

    double damage = (1.0 - reduceRate) * in.attackPowerRate * totalAp;
    damage = getDamageFloatingByHitRating(in.hitRating, in.floatingRange, damage, in.spreadRandom);

    int hitType = in.hitType;
    if (hasHitType(hitType, HIT_TYPE_BLEED_ATTACK)) {
      double rate = in.bleedBonusRateOverride != null ? in.bleedBonusRateOverride : 0.1;
      damage += damage * (rate * in.bleedStacks);
    }

    if (in.ampStacks > 0) {
      double addRate;
      if (in.ampStacks == 1) addRate = in.firstAmpRate;
      else if (in.ampStacks == 2) addRate = in.firstAmpRate + in.secondAmpRate;
      else addRate = in.firstAmpRate + in.secondAmpRate + (in.ampStacks - 2) * in.ampRate;
      damage += damage * addRate;
    }

    if (in.isMyAttacker && in.curseBonusRate != null && in.curseLevel > 0) {
      double skillVal = in.curseLevel == 3 ? 0.3 : (in.curseLevel == 2 ? 0.2 : 0.1);
      if (in.gammaBladeSkillLv > 0) skillVal += (in.gammaBladeSkillLv - 1) * 0.03;
      damage += damage * (in.curseBonusRate + skillVal);
    }

    if (in.zinogreCharge && in.zinogreStacks > 0) {
      damage += damage * (in.zinogreStacks * 0.1);
    }

    if (!in.isPvp) {
      if (in.elementalAttrs != null && !in.elementalAttrs.isEmpty()) {
        for (String attr : in.elementalAttrs.split(" ")) {
          if (attr.isEmpty()) continue;
          int enchLv = "PLAYER".equals(attackerTeamType)
              ? in.attackerElemLevels.getOrDefault(attr, 0)
              : in.attackerElemLevels.getOrDefault("NPC_DEFAULT", 0);
          double bonusRate = in.elemBonusOverride != null ? Math.min(in.elemBonusOverride, 0.1) : 0.003;
          int resist = in.defenderResists.getOrDefault(attr, 0);
          double elemDmg = damage * (enchLv - resist) * bonusRate;
          if (elemDmg > 0.0) damage += elemDmg;
        }
      }
      if (in.physicalAttrs != null && !in.physicalAttrs.isEmpty()) {
        for (String attr : in.physicalAttrs.split(" ")) {
          if (attr.isEmpty()) continue;
          int physLv = "NPC".equals(in.defenderType) ? in.attackerPhysLevels.getOrDefault(attr, 0) : 0;
          int resist = in.defenderResists.getOrDefault(attr, 0);
          double physDmg = damage * (physLv - resist) * 0.003;
          if (physDmg > 0.0) damage += physDmg;
        }
      }
    }

    damage *= DAMAGE_REVISION_RATE;

    if ("PLAYER".equals(attackerTeamType)) {
      double dpr = in.isPvp ? (in.damagePlusRate / 8.0) : in.damagePlusRate;
      damage *= (1.0 + dpr);
      if ("PLAYER".equals(defenderTeamType)) {
        double dmr = in.isPvp ? (in.damageMinusRate / 10.0) : in.damageMinusRate;
        damage *= (1.0 - dmr);
        damage -= in.damageMinus;
      } else {
        if (Math.abs(in.damageMinusRate) > DBL_EPSILON) {
          damage *= (1.0 - in.damageMinusRate);
        }
        String rank = "NPC".equals(in.defenderType) ? in.defenderRank : "";
        if ("ELITE".equals(rank) || "NAMED".equals(rank) || "CHAMPION".equals(rank)) {
          damage = damage * (1.0 + in.damagePlusRateSuperior) + in.damagePlusSuperior;
        } else if ("BOSS".equals(rank)) {
          damage = damage * (1.0 + in.damagePlusRateBoss) + in.damagePlusBoss;
        }
      }
      damage += in.damagePlus;
      if (in.isReflectProj) {
        damage += in.reflectDamage * (1.0 + in.reflectDamageRate);
      }
      if (in.isHitSuperArmor) damage *= (1.0 + in.superArmorPlusRate);
      if (in.isCounterAttack) damage *= (1.0 + in.counterPlusRate);
    } else {
      if ("PLAYER".equals(defenderTeamType)) {
        double dmr = in.damageMinusRate;
        String attRank = in.attackerClass;
        if ("NORMAL".equals(attRank)) dmr += in.overPowerPenaltyRate;
        if (in.isPvp) dmr /= 2.0;
        damage *= (1.0 - dmr);
        if ("ELITE".equals(attRank) || "NAMED".equals(attRank) || "CHAMPION".equals(attRank)) {
          damage = damage * (1.0 - in.damageMinusRateSuperior) - in.damageMinusSuperior;
        } else if ("BOSS".equals(attRank)) {
          damage = damage * (1.0 - in.damageMinusRateBoss) - in.damageMinusBoss;
        }
        double dm = in.damageMinus;
        if (in.isDoomDesert) dm += in.armor * 0.01;
        damage -= dm;
      }
    }

    if (in.isPvp && in.superModePlusRate != null) {
      damage *= in.superModePlusRate;
    }
    if ("PLAYER".equals(attackerTeamType) && "PLAYER".equals(defenderTeamType)) {
      damage = damage / in.attackerLevel * 1.75;
    }
    if (in.playerRageModeValue > 0.0) {
      damage *= in.playerRageModeValue;
    }
    if ("PLAYER".equals(in.defenderType)) {
      if (Math.floor(damage) < 1.0) {
        damage = 1.0;
      } else if (in.iceShieldRemainArmor >= (Math.floor(damage) - 1.0)) {
        damage = 1.0;
      } else {
        damage -= in.iceShieldRemainArmor;
      }
    }

    boolean isCrit = in.alwaysCrit || verifyCriticalRating(
        in.attackerType, in.defenderType,
        in.criticalRating, in.attackerLevel,
        in.evadeCriticalRating, in.defenderLevel,
        in.criticalBonusRate, false, in.bleedStacks > 0, false, in.defenderHp, in.critRandom);

    double damageRate = 1.0;
    if (isCrit) {
      hitType += HIT_TYPE_CRITICAL;
      double critRate = getCriticalDamageRate(
          in.attackerType, attackerTeamType, in.defenderType, in.defenderRank,
          in.baseCritDmgRate, in.critPlusMonster, in.critPlusSuperior, in.critPlusBoss,
          in.critPlusBleed, in.bleedStacks > 0, in.critMinusFromMonster);
      if (in.usePhase5Profile) {
        critRate = SingleplayerBalanceProfile.DEFAULT_PHASE4.effectiveCriticalRate(critRate);
      }
      damageRate += (critRate - 1.0);
    }
    if (hasHitType(hitType, HIT_TYPE_BACK_ATTACK)) {
      double backRate = getBackAttackDamageRate(in.attackerType, in.defenderType, in.backAtkDmgRate);
      if (in.usePhase5Profile) {
        backRate = SingleplayerBalanceProfile.DEFAULT_PHASE4.effectiveBackAttackRate(backRate);
      }
      damageRate += (backRate - 1.0);
    }
    if (hasHitType(hitType, HIT_TYPE_DAMAGE_REDUCE)) {
      damageRate *= 0.1;
    }
    damage *= damageRate;
    if (damage < 1.0) damage = 1.0;
    if ("GUARD".equals(in.defenceState)) damage *= 0.01;
    return (long) Math.floor(damage);
  }

  public double nativeGetIncreaseLightEnhanceSuccessRate() { return 0.2; }
  public double nativeGetLightEnhanceFee() { return 400.0; }

  public double nativeGetEnhanceFee(int lv, int enhanceLevel, String grade, int parts) {
    double artifactGrade = switch (grade) {
      case "LOW", "MIDDLE" -> 1.0;
      case "HIGH" -> 1.5;
      case "RARE" -> 2.0;
      case "LEGENDARY" -> 2.5;
      default -> 5.0;
    };
    double petGrade = switch (grade) {
      case "LOW", "MIDDLE", "HIGH" -> 1.0;
      case "RARE" -> 2.0;
      case "LEGENDARY" -> 4.0;
      default -> 8.0;
    };

    if ((parts == 15 || parts == 17 || parts == 21) && lv > 69) {
      double artEnh = switch (enhanceLevel) {
        case 1 -> 1.2; case 2 -> 1.4; case 3 -> 1.5; case 4 -> 1.7; case 5 -> 1.9;
        case 6 -> 2.0; case 7 -> 2.1; case 8 -> 2.2; case 9 -> 2.4; case 10 -> 2.6;
        case 11 -> 2.7; case 12 -> 3.7; case 13 -> 4.9; case 14 -> 6.1; case 15 -> 7.3;
        case 16 -> 9.5; case 17 -> 11.7; case 18 -> 13.9; case 19 -> 16.1; case 20 -> 18.3;
        case 21 -> 20.5; case 22 -> 22.7; case 23 -> 24.9; case 24 -> 27.0;
        default -> 1.0;
      };
      return 16000.0 * artifactGrade * artEnh;
    } else if (parts >= 27 && parts <= 32) {
      return (8000.0 + 2000.0 * (enhanceLevel + 1)) * petGrade;
    } else {
      double sell = nativeGetSellPrice(lv, grade, "EQUIPMENT");
      double rateG = itemPriceRateByGrade(grade);
      double rateLeg = itemPriceRateByGrade("LEGENDARY");
      double e = enhanceLevel;
      return sell / 1.2 * rateG / rateLeg * (e * e * e / 5.0 + 10.0) * 0.8 * 0.95 * 0.8 * 0.5;
    }
  }

  public int soloGetEnhanceFee(int lv, int enhanceLevel) { return SoloEconomy.enhanceFee(lv, enhanceLevel); }
  public int soloGetLightEnhanceFee(int lv, int enhanceLevel) { return SoloEconomy.enhanceFee(lv, enhanceLevel); }
  public int soloGetIncreaseLightEnhanceSuccessRate() { return 0; }
  public int soloEnhanceChanceBasisPoints(int enhanceLevel, int misses) { return SoloEconomy.enhanceChance(enhanceLevel, misses); }

  public long nativeGetSellPrice(int itemLevel, String itemGrade, String priceCategory) {
    double price;
    if ("EQUIPMENT".equals(priceCategory)) {
      price = equipmentPrice(itemLevel) * itemPriceRateByGrade("LEGENDARY") * 1.2;
      if (itemLevel < 65 || "RARE".equals(itemGrade)) {
        price = 1.0;
      }
    } else {
      price = commonItemPrice(itemLevel);
    }
    return (long) Math.floor(price);
  }

  public int soloGetSellPrice(int itemLevel, String itemGrade, String priceCategory) {
    return SoloEconomy.sell(itemLevel, itemGrade, priceCategory);
  }

  private static Integer halloweenUnits(String id) {
    if (!id.contains("Event_Halloween_TreasureBox_")) return null;
    String[][] table = {
        {"15_1", "290"}, {"15_2", "414"}, {"15_3", "592"}, {"15_4", "846"}, {"15_5", "1208"},
        {"30_1", "580"}, {"30_2", "828"}, {"30_3", "1182"}, {"30_4", "1690"}, {"30_5", "2414"},
        {"40_1", "772"}, {"40_2", "1104"}, {"40_3", "1576"}, {"40_4", "2252"}, {"40_5", "3218"},
        {"50_1", "966"}, {"50_2", "1380"}, {"50_3", "1970"}, {"50_4", "2816"}, {"50_5", "4022"},
        {"60_1", "2318"}, {"60_2", "3312"}, {"60_3", "4730"}, {"60_4", "6756"}, {"60_5", "9652"}
    };
    for (String[] row : table) {
      if (id.contains(row[0])) return Integer.parseInt(row[1]);
    }
    return null;
  }

  public double nativeGetDisassembleFee(String id, int level, String grade) {
    if (id.contains("Event_Halloween_TreasureBox_")) {
      Integer u = halloweenUnits(id);
      if (u != null) return nativeGetSellPrice(1, "LOW", "COMMON") * (double) u;
    } else if (id.contains("Treasure_Rg07")) {
      return 6000.0;
    } else if (id.contains("TreasureBox") || id.contains("StageBox_RgEx_St07")) {
      return nativeGetSellPrice(level, grade, "COMMON") * 10.0;
    } else if (id.contains("CraftGamble")) {
      return (double) nativeGetSellPrice(level, grade, "COMMON");
    } else if (id.contains("GoldGamble") || id.contains("LottoGamble") || id.contains("MedalGamble")) {
      return 10.0;
    }
    double fee = nativeGetSellPrice(level, grade, "EQUIPMENT") / 1.2
        * itemPriceRateByGrade(grade) / itemPriceRateByGrade("LEGENDARY") * 0.3;
    return Math.max(1.0, fee);
  }

  public long soloGetDisassembleFee(String id, int level, String grade) {
    return Math.max(1L, (long) Math.floor(nativeGetDisassembleFee(id, level, grade)));
  }

  public String getDisassembleOutputId(String itemId, int level, String grade, String tab, String part, double randDraw) {
    RandomGenerator fixedRng = new RandomGenerator() {
      @Override public long nextLong() { return 0L; }
      @Override public double nextDouble() { return randDraw; }
    };
    return salvageFormulas.quote(itemId, level, grade, tab, part, fixedRng).outputKey();
  }

  public long howMuchGold(int baseGold, double randDraw) {
    return (long) Math.floor(baseGold * (1.0 + (randDraw - 0.5) * 0.4));
  }

  public long getPartyExp(long exp, int partyCount) { return exp; }
  public int getDeltaPvpPoint(boolean isWin) { return 10; }
  public double calculateScore(double avgChainkill, double avgMultikill) { return avgChainkill * 5.0 + avgMultikill * 50.0; }
  public double calculateBonusExp(int teamRank) { return 1.0; }

  public String questCompletedAction(String functionName, String npcId) {
    if (QUEST_TRAINING_BOX_FUNCS.contains(functionName)) {
      return "TrainingBox".equals(npcId) ? "SummonTraining" : "NONE";
    }
    if (QUEST_MONK_FUNCS.contains(functionName)) {
      return "TrainingBoxClearCheck".equals(npcId) ? "MonkClassChange_DelayStand" : "NONE";
    }
    if ("CN_Event_Jumping_01_COMPLETED".equals(functionName)) {
      return "Event_Jumping_Quest".equals(npcId) ? "Event_Jumping_Quest" : "NONE";
    }
    if ("CN_Event_Jumping_02_COMPLETED".equals(functionName)) {
      return "Event_Jumping_StageClear".equals(npcId) ? "SelfDestroy" : "NONE";
    }
    return "NONE";
  }

  public String onSendTutorial(String tutorialId, String npcId) {
    if (!TUTORIAL_ALLOWLIST.contains(tutorialId)) return "";
    return "SummonBox_ClassMaster".equals(npcId) ? "true" : "";
  }

  public record ParitySummary(
      int totalVectors,
      double maxAbsError,
      double maxRelError,
      long maxIntUlpError,
      Map<String, Integer> perScriptCounts,
      Map<String, Double> perScriptMaxRelError) {}

  private static Map<String, Integer> parseKvMap(String spec) {
    if (spec == null || spec.isEmpty() || "-".equals(spec)) return Map.of();
    Map<String, Integer> m = new HashMap<>();
    for (String kv : spec.split(",")) {
      int eq = kv.indexOf('=');
      if (eq > 0) m.put(kv.substring(0, eq), Integer.parseInt(kv.substring(eq + 1)));
    }
    return m;
  }

  public ParitySummary verifyVectorTsv(Path tsvPath, double maxAllowedRelErr) throws IOException {
    int total = 0;
    double maxAbs = 0.0;
    double maxRel = 0.0;
    long maxUlp = 0L;
    Map<String, Integer> counts = new LinkedHashMap<>();
    Map<String, Double> scriptRel = new LinkedHashMap<>();

    List<String> lines = Files.readAllLines(tsvPath, StandardCharsets.UTF_8);
    for (String line : lines) {
      if (line.isBlank() || line.startsWith("#")) continue;
      String[] c = line.split("\t", -1);
      String script = c[0];
      String op = c[1];
      counts.merge(script, 1, Integer::sum);

      switch (op) {
        case "PRICE_GRADE" -> checkFloat(script, op, itemPriceRateByGrade(c[2]), Double.parseDouble(c[3]), maxAllowedRelErr, scriptRel);
        case "PRICE_EQUIP" -> checkFloat(script, op, equipmentPrice(Integer.parseInt(c[2])), Double.parseDouble(c[3]), maxAllowedRelErr, scriptRel);
        case "PRICE_COMMON" -> checkFloat(script, op, commonItemPrice(Integer.parseInt(c[2])), Double.parseDouble(c[3]), maxAllowedRelErr, scriptRel);
        case "REQ_VAL" -> checkFloat(script, op, requiredValue(c[2], Integer.parseInt(c[3])), Double.parseDouble(c[4]), maxAllowedRelErr, scriptRel);
        case "REQ_CALC" -> {
          double got = requiredValuePatternCalculate(Double.parseDouble(c[2]), Integer.parseInt(c[3]), c[4]);
          double[] err = checkFloat(script, op, got, Double.parseDouble(c[5]), maxAllowedRelErr, scriptRel);
          maxAbs = Math.max(maxAbs, err[0]); maxRel = Math.max(maxRel, err[1]);
        }
        case "PLAYER_STAT" -> {
          double got = getPlayerStatus(c[2], c[3], Integer.parseInt(c[4]));
          double[] err = checkFloat(script, op, got, Double.parseDouble(c[5]), maxAllowedRelErr, scriptRel);
          maxAbs = Math.max(maxAbs, err[0]); maxRel = Math.max(maxRel, err[1]);
        }
        case "NPC_STAT" -> {
          double got = getNpcStatus(c[2], Integer.parseInt(c[3]), c[4], c[5], c[6]);
          double[] err = checkFloat(script, op, got, Double.parseDouble(c[7]), maxAllowedRelErr, scriptRel);
          maxAbs = Math.max(maxAbs, err[0]); maxRel = Math.max(maxRel, err[1]);
        }
        case "UPDATE_NPC_HP" -> {
          double got = calculateNpcEffectiveMaxHp(Integer.parseInt(c[2]), c[3], c[4], c[5], c[6], "1".equals(c[7]));
          double[] err = checkFloat(script, op, got, Double.parseDouble(c[8]), maxAllowedRelErr, scriptRel);
          maxAbs = Math.max(maxAbs, err[0]); maxRel = Math.max(maxRel, err[1]);
        }
        case "UPDATE_STANCE" -> checkStr(script, op, initializePlayerStance(c[2]), c[3]);
        case "VERIFY_HIT_TYPE" -> {
          boolean got = verifyHitType("1".equals(c[2]), c[3], "1".equals(c[4]), Double.parseDouble(c[5]),
              "1".equals(c[6]), Integer.parseInt(c[7]), c[8], c[9], c[10], c[11], c[12]);
          checkStr(script, op, got ? "1" : "0", c[13]);
        }
        case "VERIFY_HIT_PROB" -> {
          double got = verifyHitRatingProbability(Integer.parseInt(c[2]), Integer.parseInt(c[3]),
              Integer.parseInt(c[4]), Integer.parseInt(c[5]),
              Double.parseDouble(c[6]), Double.parseDouble(c[7]), Double.parseDouble(c[8]));
          double[] err = checkFloat(script, op, got, Double.parseDouble(c[9]), maxAllowedRelErr, scriptRel);
          maxAbs = Math.max(maxAbs, err[0]); maxRel = Math.max(maxRel, err[1]);
        }
        case "VERIFY_CRIT" -> {
          boolean got = verifyCriticalRating(c[2], c[3], Integer.parseInt(c[4]), Integer.parseInt(c[5]),
              Integer.parseInt(c[6]), Integer.parseInt(c[7]), Double.parseDouble(c[8]),
              "1".equals(c[9]), "1".equals(c[10]), "1".equals(c[11]),
              Double.parseDouble(c[12]), Double.parseDouble(c[13]));
          checkStr(script, op, got ? "1" : "0", c[14]);
        }
        case "VERIFY_BUFF" -> {
          boolean got = verifyBuff(c[2], c[3], Double.parseDouble(c[4]), "1".equals(c[5]),
              c[6], Double.parseDouble(c[7]), Integer.parseInt(c[8]), Double.parseDouble(c[9]));
          checkStr(script, op, got ? "1" : "0", c[10]);
        }
        case "VERIFY_TG" -> {
          Double fixedTg = "-".equals(c[8]) ? null : Double.parseDouble(c[8]);
          double got = onProjectileHitToughness(Double.parseDouble(c[2]), "1".equals(c[3]), "1".equals(c[4]),
              "1".equals(c[5]), Integer.parseInt(c[6]), "1".equals(c[7]), fixedTg, Double.parseDouble(c[9]),
              c[10], Double.parseDouble(c[11]), c[12], Double.parseDouble(c[13]),
              Double.parseDouble(c[14]), Double.parseDouble(c[15]), Double.parseDouble(c[16]),
              c[17], Double.parseDouble(c[18]));
          double[] err = checkFloat(script, op, got, Double.parseDouble(c[19]), maxAllowedRelErr, scriptRel);
          maxAbs = Math.max(maxAbs, err[0]); maxRel = Math.max(maxRel, err[1]);
        }
        case "CRIT_RATE" -> {
          double got = getCriticalDamageRate(c[2], c[3], c[4], c[5], Double.parseDouble(c[6]),
              Double.parseDouble(c[7]), Double.parseDouble(c[8]), Double.parseDouble(c[9]),
              Double.parseDouble(c[10]), "1".equals(c[11]), Double.parseDouble(c[12]));
          double[] err = checkFloat(script, op, got, Double.parseDouble(c[13]), maxAllowedRelErr, scriptRel);
          maxAbs = Math.max(maxAbs, err[0]); maxRel = Math.max(maxRel, err[1]);
        }
        case "BACK_RATE" -> {
          double got = getBackAttackDamageRate(c[2], c[3], Double.parseDouble(c[4]));
          double[] err = checkFloat(script, op, got, Double.parseDouble(c[5]), maxAllowedRelErr, scriptRel);
          maxAbs = Math.max(maxAbs, err[0]); maxRel = Math.max(maxRel, err[1]);
        }
        case "GET_DAMAGE" -> {
          DamageVectorInput in = new DamageVectorInput(
              c[2], "1".equals(c[3]), c[4], Integer.parseInt(c[5]),
              c[6], "1".equals(c[7]), c[8], c[9], Integer.parseInt(c[10]), Double.parseDouble(c[11]),
              Double.parseDouble(c[12]), Double.parseDouble(c[13]), Double.parseDouble(c[14]),
              Double.parseDouble(c[15]), Double.parseDouble(c[16]),
              Double.parseDouble(c[17]), Double.parseDouble(c[18]), Double.parseDouble(c[19]), c[20],
              "1".equals(c[21]), "1".equals(c[22]), "1".equals(c[23]), "1".equals(c[24]), "1".equals(c[25]),
              Integer.parseInt(c[26]), Double.parseDouble(c[27]), "1".equals(c[28]), "1".equals(c[29]),
              Integer.parseInt(c[30]), "-".equals(c[31]) ? null : Double.parseDouble(c[31]),
              Integer.parseInt(c[32]), Double.parseDouble(c[33]), Double.parseDouble(c[34]), Double.parseDouble(c[35]),
              Integer.parseInt(c[36]), Integer.parseInt(c[37]), "-".equals(c[38]) ? null : Double.parseDouble(c[38]),
              "1".equals(c[39]), Integer.parseInt(c[40]),
              "-".equals(c[41]) ? "" : c[41], parseKvMap(c[42]), "-".equals(c[43]) ? null : Double.parseDouble(c[43]), parseKvMap(c[44]),
              "-".equals(c[45]) ? "" : c[45], parseKvMap(c[46]),
              Double.parseDouble(c[47]), Long.parseLong(c[48]), Double.parseDouble(c[49]), Integer.parseInt(c[50]),
              Double.parseDouble(c[51]), Integer.parseInt(c[52]),
              Double.parseDouble(c[53]), Long.parseLong(c[54]), Double.parseDouble(c[55]),
              Double.parseDouble(c[56]), Long.parseLong(c[57]),
              Double.parseDouble(c[58]), Long.parseLong(c[59]),
              Long.parseLong(c[60]), Double.parseDouble(c[61]),
              Double.parseDouble(c[62]), Double.parseDouble(c[63]),
              "-".equals(c[64]) ? null : Double.parseDouble(c[64]), Double.parseDouble(c[65]), Long.parseLong(c[66]),
              Integer.parseInt(c[67]), Integer.parseInt(c[68]), Double.parseDouble(c[69]),
              Double.parseDouble(c[70]), Double.parseDouble(c[71]), Double.parseDouble(c[72]), Double.parseDouble(c[73]),
              Double.parseDouble(c[74]), Double.parseDouble(c[75]), Double.parseDouble(c[76]),
              Double.parseDouble(c[77]), Double.parseDouble(c[78]), "1".equals(c[79]));
          long got = getDamage(in);
          long want = Long.parseLong(c[80]);
          maxUlp = Math.max(maxUlp, checkInt(script, op, got, want, scriptRel));
        }
        case "ENH_NATIVE_FEE" -> {
          double got = nativeGetEnhanceFee(Integer.parseInt(c[2]), Integer.parseInt(c[3]), c[4], Integer.parseInt(c[5]));
          double[] err = checkFloat(script, op, got, Double.parseDouble(c[6]), maxAllowedRelErr, scriptRel);
          maxAbs = Math.max(maxAbs, err[0]); maxRel = Math.max(maxRel, err[1]);
        }
        case "ENH_SOLO_FEE" -> {
          long got = soloGetEnhanceFee(Integer.parseInt(c[2]), Integer.parseInt(c[3]));
          maxUlp = Math.max(maxUlp, checkInt(script, op, got, Long.parseLong(c[4]), scriptRel));
        }
        case "ENH_SOLO_CHANCE" -> {
          long got = soloEnhanceChanceBasisPoints(Integer.parseInt(c[2]), Integer.parseInt(c[3]));
          maxUlp = Math.max(maxUlp, checkInt(script, op, got, Long.parseLong(c[4]), scriptRel));
        }
        case "PRICE_NATIVE_SELL" -> {
          long got = nativeGetSellPrice(Integer.parseInt(c[2]), c[3], c[4]);
          maxUlp = Math.max(maxUlp, checkInt(script, op, got, Long.parseLong(c[5]), scriptRel));
        }
        case "PRICE_SOLO_SELL" -> {
          long got = soloGetSellPrice(Integer.parseInt(c[2]), c[3], c[4]);
          maxUlp = Math.max(maxUlp, checkInt(script, op, got, Long.parseLong(c[5]), scriptRel));
        }
        case "DIS_NATIVE_FEE" -> {
          double got = nativeGetDisassembleFee(c[2], Integer.parseInt(c[3]), c[4]);
          double[] err = checkFloat(script, op, got, Double.parseDouble(c[5]), maxAllowedRelErr, scriptRel);
          maxAbs = Math.max(maxAbs, err[0]); maxRel = Math.max(maxRel, err[1]);
        }
        case "DIS_SOLO_FEE" -> {
          long got = soloGetDisassembleFee(c[2], Integer.parseInt(c[3]), c[4]);
          maxUlp = Math.max(maxUlp, checkInt(script, op, got, Long.parseLong(c[5]), scriptRel));
        }
        case "DIS_OUTPUT_ID" -> {
          String got = getDisassembleOutputId(c[2], Integer.parseInt(c[3]), c[4], c[5], c[6], Double.parseDouble(c[7]));
          checkStr(script, op, got, c[8]);
          scriptRel.putIfAbsent(script, 0.0);
        }
        case "HOW_MUCH_GOLD" -> {
          long got = howMuchGold(Integer.parseInt(c[2]), Double.parseDouble(c[3]));
          maxUlp = Math.max(maxUlp, checkInt(script, op, got, Long.parseLong(c[4]), scriptRel));
        }
        case "PARTY_EXP" -> {
          long got = getPartyExp(Long.parseLong(c[2]), Integer.parseInt(c[3]));
          maxUlp = Math.max(maxUlp, checkInt(script, op, got, Long.parseLong(c[4]), scriptRel));
        }
        case "PVP_POINT" -> {
          long got = getDeltaPvpPoint("1".equals(c[2]));
          maxUlp = Math.max(maxUlp, checkInt(script, op, got, Long.parseLong(c[3]), scriptRel));
        }
        case "SCORE_CALC" -> {
          double got = calculateScore(Double.parseDouble(c[2]), Double.parseDouble(c[3]));
          double[] err = checkFloat(script, op, got, Double.parseDouble(c[4]), maxAllowedRelErr, scriptRel);
          maxAbs = Math.max(maxAbs, err[0]); maxRel = Math.max(maxRel, err[1]);
        }
        case "QUEST_ACTION" -> {
          checkStr(script, op, questCompletedAction(c[2], c[3]), c[4]);
          scriptRel.putIfAbsent(script, 0.0);
        }
        case "TUTORIAL_SEND" -> {
          checkStr(script, op, onSendTutorial(c[2], c[3]), c[4]);
          scriptRel.putIfAbsent(script, 0.0);
        }
        default -> throw new IllegalArgumentException("Unknown parity vector op: " + op);
      }
      scriptRel.putIfAbsent(script, 0.0);
      total++;
    }
    return new ParitySummary(total, maxAbs, maxRel, maxUlp, Map.copyOf(counts), Map.copyOf(scriptRel));
  }

  private static double[] checkFloat(String script, String op, double got, double want, double tol, Map<String, Double> scriptRel) {
    double abs = Math.abs(got - want);
    double denom = Math.max(1.0, Math.abs(want));
    double rel = abs / denom;
    scriptRel.merge(script, rel, Math::max);
    if (!Double.isFinite(got) || rel > tol) {
      throw new AssertionError(String.format(Locale.ROOT,
          "Float parity drift in %s/%s: java=%.17g lua=%.17g relErr=%.3e > %.3e",
          script, op, got, want, rel, tol));
    }
    return new double[]{abs, rel};
  }

  private static long checkInt(String script, String op, long got, long want, Map<String, Double> scriptRel) {
    long ulp = Math.abs(got - want);
    scriptRel.putIfAbsent(script, 0.0);
    if (ulp != 0L) {
      throw new AssertionError(String.format(Locale.ROOT,
          "Integer 0-ulp drift in %s/%s: java=%d lua=%d (diff=%d)", script, op, got, want, ulp));
    }
    return ulp;
  }

  private static void checkStr(String script, String op, String got, String want) {
    if (!Objects.equals(got, want)) {
      throw new AssertionError(String.format(Locale.ROOT,
          "Exact token drift in %s/%s: java='%s' lua='%s'", script, op, got, want));
    }
  }
}
