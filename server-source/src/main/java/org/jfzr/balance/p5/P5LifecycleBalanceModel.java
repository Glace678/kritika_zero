package org.jfzr.balance.p5;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;

/**
 * Phase 5 (S04 Balance-Architect) Lv.1-75 All-Class x 5-Difficulty x Chaos-Tower
 * TTK & Faucet-Sink Economy Convergence Model.
 *
 * <p>Reads real tables from {@code jfzr.db} strictly via read-only SQLite URI
 * ({@code jdbc:sqlite:file:...jfzr.db?mode=ro} + {@code PRAGMA query_only=ON}) and
 * binds {@code kritika123/config/p5-balance-overlay/p5-solo-balance-curve.json}.
 */
public final class P5LifecycleBalanceModel {

  public enum EnemyTier {
    NORMAL_MOB(2.0, 5.0),
    ELITE_MOB(8.0, 18.0),
    DUNGEON_BOSS(35.0, 75.0),
    ENDGAME_RAID_TOWER_BOSS(90.0, 180.0);

    private final double minTtkSec;
    private final double maxTtkSec;

    EnemyTier(double minTtkSec, double maxTtkSec) {
      this.minTtkSec = minTtkSec;
      this.maxTtkSec = maxTtkSec;
    }

    public double minTtkSec() { return minTtkSec; }
    public double maxTtkSec() { return maxTtkSec; }
  }

  public record ClassProfile(
      String classId,
      int classType,
      String lineage,
      String archetype,
      String nameCn,
      String primaryWeapon,
      double weaponApWeight,
      double weaponAsDelta,
      double p5SkillRotationCoef) {
    public double effectiveClassDpsMultiplier() {
      return ((weaponApWeight + 0.345) / 1.545) * (1.0 + 0.75 * weaponAsDelta) * p5SkillRotationCoef;
    }
  }

  public record DifficultyProfile(
      String id,
      int order,
      int minUnlockLevel,
      double nativeHpRate,
      double nativeAtkRate,
      double nativeExpRate,
      double nativeGoldBonus,
      double p5SoloHpMult,
      double p5SoloAtkMult,
      double p5SoloGoldMult,
      double expectedGearPowerMult) {}

  public record ChaosTowerTier(
      String stageId,
      int floorStart,
      int floorEnd,
      int recommendedEnhance,
      double nativeHpRate,
      double nativeAtkRate,
      double p5SoloEffectiveHpMult,
      double p5SoloHpCompressionFactor,
      double p5SoloAtkMult,
      long clearGoldReward,
      int bindEnhanceStoneDrop) {}

  public record LevelCurvePoint(
      int level,
      long requiredExp,
      String matchedDifficulty,
      String expectedGrade,
      int expectedEnhance,
      double playerBaseAp,
      double gearApBaseline,
      double p5ArmorMitigation,
      double p5SkillCadencePerSec,
      double baselineDps,
      double nativeNpcHpBasis,
      double nativeNpcChampionRate,
      double nativeNpcBossRate,
      double nativeNpcArmor,
      double nativeNpcExp,
      double nativeNpcGold,
      double p5NormalMobHpScale,
      double p5EliteMobHpScale,
      double p5DungeonBossHpScale,
      double p5RaidTowerBossHpScale,
      double expectedGrossGoldPerRun,
      double expectedRepairCostPerRun) {}

  public record EnhancementMarkovStep(
      int fromLevel,
      int toLevel,
      int baseChanceBp,
      int pityStepBp,
      int guaranteedAtMisses,
      double expectedAttempts,
      int worstCaseAttempts,
      long effectiveFeeLv75,
      double expectedGoldCostLv75) {}

  public record FaucetSinkSnapshot(
      int level,
      String difficulty,
      double grossFaucetGold,
      double repairSinkGold,
      double salvageFeeSinkGold,
      double netOperatingGoldBeforeEnhance,
      int expectedBindStonesPerRun,
      int expectedCraftFragmentsPerRun) {}

  public record LifecycleAuditReport(
      int verifiedDbClasses,
      int verifiedExpLevels,
      long totalCumulativeExp1To75,
      int verifiedEquipmentStatusRows,
      double minNormalMobTtk,
      double maxNormalMobTtk,
      double minEliteMobTtk,
      double maxEliteMobTtk,
      double minDungeonBossTtk,
      double maxDungeonBossTtk,
      double minRaidTowerBossTtk,
      double maxRaidTowerBossTtk,
      double markovExpectedAttempts0To15,
      int worstCaseAttempts0To15,
      double markovExpectedGoldLv75,
      boolean zeroNegativeOperatingCashflow) {}

  private final Map<String, ClassProfile> classes;
  private final Map<String, DifficultyProfile> difficulties;
  private final List<ChaosTowerTier> chaosTowerTiers;
  private final Map<Integer, LevelCurvePoint> levelCurves;
  private final double toughnessBossMultiplier;
  private final double repairUpkeepShare;

  private P5LifecycleBalanceModel(
      Map<String, ClassProfile> classes,
      Map<String, DifficultyProfile> difficulties,
      List<ChaosTowerTier> chaosTowerTiers,
      Map<Integer, LevelCurvePoint> levelCurves,
      double toughnessBossMultiplier,
      double repairUpkeepShare) {
    this.classes = Collections.unmodifiableMap(classes);
    this.difficulties = Collections.unmodifiableMap(difficulties);
    this.chaosTowerTiers = List.copyOf(chaosTowerTiers);
    this.levelCurves = Collections.unmodifiableMap(levelCurves);
    this.toughnessBossMultiplier = toughnessBossMultiplier;
    this.repairUpkeepShare = repairUpkeepShare;
  }

  @SuppressWarnings("unchecked")
  public static P5LifecycleBalanceModel loadFromOverlayJson(Path jsonPath) throws IOException {
    String raw = Files.readString(Objects.requireNonNull(jsonPath), StandardCharsets.UTF_8);
    Map<String, Object> root = (Map<String, Object>) MiniJson.parse(raw);

    Map<String, Object> combat = mapOf(root.get("combat_formula_overlay"));
    double vulnMult = numOf(combat.get("toughness_vulnerable_multiplier"));
    double vulnShare = numOf(combat.get("toughness_boss_uptime_share"));
    double bossToughMult = 1.0 + vulnShare * (vulnMult - 1.0);

    Map<String, Object> econ = mapOf(root.get("economy_faucet_sink"));
    double repairShare = numOf(econ.get("repair_upkeep_share_of_gross"));

    Map<String, DifficultyProfile> diffs = new LinkedHashMap<>();
    for (var entry : mapOf(root.get("difficulties")).entrySet()) {
      Map<String, Object> d = mapOf(entry.getValue());
      diffs.put(entry.getKey(), new DifficultyProfile(
          entry.getKey(),
          intOf(d.get("order")),
          intOf(d.get("min_unlock_level")),
          numOf(d.get("native_hp_rate")),
          numOf(d.get("native_atk_rate")),
          numOf(d.get("native_exp_rate")),
          numOf(d.get("native_gold_bonus")),
          numOf(d.get("p5_solo_hp_mult")),
          numOf(d.get("p5_solo_atk_mult")),
          numOf(d.get("p5_solo_gold_mult")),
          numOf(d.get("expected_gear_power_mult"))));
    }

    List<ChaosTowerTier> tower = new ArrayList<>();
    for (Object item : listOf(root.get("chaos_tower_stages"))) {
      Map<String, Object> ct = mapOf(item);
      List<Object> fr = listOf(ct.get("floor_range"));
      tower.add(new ChaosTowerTier(
          String.valueOf(ct.get("stage_id")),
          intOf(fr.get(0)),
          intOf(fr.get(1)),
          intOf(ct.get("recommended_enhance")),
          numOf(ct.get("native_hp_rate")),
          numOf(ct.get("native_atk_rate")),
          numOf(ct.get("p5_solo_effective_hp_mult")),
          numOf(ct.get("p5_solo_hp_compression_factor")),
          numOf(ct.get("p5_solo_atk_mult")),
          longOf(ct.get("clear_gold_reward")),
          intOf(ct.get("bind_enhance_stone_drop"))));
    }

    Map<String, ClassProfile> clsMap = new LinkedHashMap<>();
    for (Object item : listOf(root.get("classes"))) {
      Map<String, Object> c = mapOf(item);
      String cid = String.valueOf(c.get("class_id"));
      clsMap.put(cid, new ClassProfile(
          cid,
          intOf(c.get("class_type")),
          String.valueOf(c.get("lineage")),
          String.valueOf(c.get("archetype")),
          String.valueOf(c.get("name_cn")),
          String.valueOf(c.get("primary_weapon")),
          numOf(c.get("weapon_ap_weight")),
          numOf(c.get("weapon_as_delta")),
          numOf(c.get("p5_skill_rotation_coef"))));
    }

    Map<Integer, LevelCurvePoint> lvMap = new LinkedHashMap<>();
    for (Object item : listOf(root.get("level_curves"))) {
      Map<String, Object> lc = mapOf(item);
      int lv = intOf(lc.get("level"));
      lvMap.put(lv, new LevelCurvePoint(
          lv,
          longOf(lc.get("required_exp")),
          String.valueOf(lc.get("matched_difficulty")),
          String.valueOf(lc.get("expected_grade")),
          intOf(lc.get("expected_enhance")),
          numOf(lc.get("player_base_ap")),
          numOf(lc.get("gear_ap_baseline")),
          numOf(lc.get("p5_armor_mitigation")),
          numOf(lc.get("p5_skill_cadence_per_sec")),
          numOf(lc.get("baseline_dps")),
          numOf(lc.get("native_npc_hp_basis")),
          numOf(lc.get("native_npc_champion_rate")),
          numOf(lc.get("native_npc_boss_rate")),
          numOf(lc.get("native_npc_armor")),
          numOf(lc.get("native_npc_exp")),
          numOf(lc.get("native_npc_gold")),
          numOf(lc.get("p5_normal_mob_hp_scale")),
          numOf(lc.get("p5_elite_mob_hp_scale")),
          numOf(lc.get("p5_dungeon_boss_hp_scale")),
          numOf(lc.get("p5_raid_tower_boss_hp_scale")),
          numOf(lc.get("expected_gross_gold_per_run")),
          numOf(lc.get("expected_repair_cost_per_run"))));
    }

    return new P5LifecycleBalanceModel(clsMap, diffs, tower, lvMap, bossToughMult, repairShare);
  }

  public Map<String, ClassProfile> classes() { return classes; }
  public Map<String, DifficultyProfile> difficulties() { return difficulties; }
  public List<ChaosTowerTier> chaosTowerTiers() { return chaosTowerTiers; }
  public LevelCurvePoint levelPoint(int level) { return levelCurves.get(Math.clamp(level, 1, 75)); }

  public double playerExpectedDps(String classId, int level, String difficultyId) {
    ClassProfile cls = Objects.requireNonNull(classes.get(classId), "Unknown classId: " + classId);
    LevelCurvePoint lc = levelPoint(level);
    DifficultyProfile targetDiff = Objects.requireNonNull(difficulties.get(difficultyId), "Unknown difficulty: " + difficultyId);
    DifficultyProfile matchedDiff = difficulties.get(lc.matchedDifficulty());
    return lc.baselineDps() * cls.effectiveClassDpsMultiplier()
        * (targetDiff.expectedGearPowerMult() / matchedDiff.expectedGearPowerMult());
  }

  /**
   * Computes formula-driven effective DPS by coupling {@link P5FormulaParityEngine}
   * (native PlayerStatus growth + Phase 4/5 armor mitigation + crit expectation) directly
   * with the P5 lifecycle class/difficulty profile.
   */
  public double computeFormulaDrivenDps(
      P5FormulaParityEngine engine, String classId, int level, String difficultyId) {
    Objects.requireNonNull(engine, "engine");
    ClassProfile cls = Objects.requireNonNull(classes.get(classId), "Unknown classId: " + classId);
    LevelCurvePoint lc = levelPoint(level);
    DifficultyProfile targetDiff = Objects.requireNonNull(difficulties.get(difficultyId), "Unknown difficulty: " + difficultyId);
    DifficultyProfile matchedDiff = difficulties.get(lc.matchedDifficulty());
    double baseAp = engine.getPlayerStatus(classId, "AttackPower", level);
    double gearScale = targetDiff.expectedGearPowerMult() / matchedDiff.expectedGearPowerMult();
    double totalAp = baseAp + lc.gearApBaseline() * gearScale;
    double nativeRed = engine.requiredValuePatternArmor(lc.nativeNpcArmor(), level);
    double p5Red = org.jfzr.balance.SingleplayerBalanceProfile.DEFAULT_PHASE4.armorReduction(
        level, lc.nativeNpcArmor(), engine.requiredValue("RequiredArmorList", level), nativeRed);
    double hitDamage = (1.0 - p5Red) * totalAp;
    return hitDamage * lc.p5SkillCadencePerSec() * cls.effectiveClassDpsMultiplier();
  }

  public double expectedTtkSeconds(String classId, int level, String difficultyId, EnemyTier tier) {
    return expectedTtkSeconds(classId, level, difficultyId, tier, 5);
  }

  public double expectedTtkSeconds(
      String classId, int level, String difficultyId, EnemyTier tier, int chaosTowerStage) {
    LevelCurvePoint lc = levelPoint(level);
    DifficultyProfile d = Objects.requireNonNull(difficulties.get(difficultyId));
    double dps = playerExpectedDps(classId, level, difficultyId);
    double diffHp = d.nativeHpRate() * d.p5SoloHpMult();

    return switch (tier) {
      case NORMAL_MOB -> (lc.nativeNpcHpBasis() * diffHp * lc.p5NormalMobHpScale()) / dps;
      case ELITE_MOB -> (lc.nativeNpcHpBasis() * lc.nativeNpcChampionRate() * diffHp * lc.p5EliteMobHpScale()) / dps;
      case DUNGEON_BOSS -> (lc.nativeNpcHpBasis() * lc.nativeNpcBossRate() * diffHp * lc.p5DungeonBossHpScale())
          / (dps * toughnessBossMultiplier);
      case ENDGAME_RAID_TOWER_BOSS -> chaosTowerBossTtkSeconds(classId, chaosTowerStage);
    };
  }

  public double chaosTowerBossTtkSeconds(String classId, int stageOneBased) {
    ClassProfile cls = Objects.requireNonNull(classes.get(classId));
    ChaosTowerTier ct = chaosTowerTiers.get(Math.clamp(stageOneBased, 1, chaosTowerTiers.size()) - 1);
    LevelCurvePoint lc75 = levelPoint(75);
    double enhGain = (1.0 + 0.03 * ct.recommendedEnhance()) / (1.0 + 0.03 * lc75.expectedEnhance());
    double endgameDps = lc75.baselineDps() * cls.effectiveClassDpsMultiplier() * enhGain * toughnessBossMultiplier;
    double bossHp = lc75.nativeNpcHpBasis() * lc75.nativeNpcBossRate()
        * ct.nativeHpRate() * ct.p5SoloHpCompressionFactor() * lc75.p5RaidTowerBossHpScale();
    return bossHp / endgameDps;
  }

  public List<EnhancementMarkovStep> markovEnhancementTable0To15() {
    List<EnhancementMarkovStep> steps = new ArrayList<>(15);
    for (int e = 0; e < 15; e++) {
      int baseBp = Math.clamp(10000 - 420 * e, 1800, 10000);
      double probReach = 1.0;
      double expAtt = 0.0;
      int guaranteedMisses = 0;
      for (int m = 0; m < 15; m++) {
        int chBp = Math.clamp(10000 - 420 * e + 1000 * m, 1800, 10000);
        expAtt += probReach;
        if (chBp >= 10000) {
          guaranteedMisses = m;
          break;
        }
        probReach *= (1.0 - chBp / 10000.0);
      }
      long baseFee = 10L + 2L * 75L + 5L * e * e;
      long sinkMult = e < 6 ? 1L : (e < 10 ? 3L : 8L);
      long effFee = baseFee * sinkMult;
      steps.add(new EnhancementMarkovStep(
          e, e + 1, baseBp, 1000, guaranteedMisses, expAtt, guaranteedMisses + 1, effFee, expAtt * effFee));
    }
    return List.copyOf(steps);
  }

  public FaucetSinkSnapshot evaluateFaucetSinkEquilibrium(int level, String difficultyId) {
    LevelCurvePoint lc = levelPoint(level);
    DifficultyProfile d = Objects.requireNonNull(difficulties.get(difficultyId));
    DifficultyProfile m = difficulties.get(lc.matchedDifficulty());
    double gross = lc.expectedGrossGoldPerRun() * (d.p5SoloGoldMult() / m.p5SoloGoldMult());
    double repair = gross * repairUpkeepShare;
    double salvageFee = level < 65 ? 2.0 : Math.min(gross * 0.14, 420.0 + (level - 65) * 45.0);
    double net = gross - repair - salvageFee;
    int stones = 2 + (d.order() >= 2 ? 1 : 0);
    int frags = 2 + d.order();
    return new FaucetSinkSnapshot(level, difficultyId, gross, repair, salvageFee, net, stones, frags);
  }

  public static Connection openReadOnlyDb(Path dbPath) throws Exception {
    Class.forName("org.sqlite.JDBC");
    String uri = "jdbc:sqlite:" + dbPath.toAbsolutePath().normalize().toUri() + "?mode=ro";
    Connection conn = DriverManager.getConnection(uri);
    try (Statement st = conn.createStatement()) {
      st.execute("PRAGMA query_only=ON");
      st.execute("PRAGMA temp_store=MEMORY");
    }
    return conn;
  }

  public LifecycleAuditReport auditFullMatrixWithReadOnlyDb(Path readOnlyDbPath) throws Exception {
    int dbClassCount = 0;
    int expLevelCount = 0;
    long cumExp = 0L;
    int eqStatRows = 0;

    try (Connection conn = openReadOnlyDb(readOnlyDbPath);
         Statement st = conn.createStatement()) {
      try (ResultSet rs = st.executeQuery("SELECT COUNT(*) FROM ClassInfo")) {
        if (rs.next()) dbClassCount = rs.getInt(1);
      }
      try (ResultSet rs = st.executeQuery(
          "SELECT COUNT(*), SUM(required_exp) FROM character_exp_curve WHERE level BETWEEN 1 AND 75")) {
        if (rs.next()) {
          expLevelCount = rs.getInt(1);
          cumExp = rs.getLong(2);
        }
      }
      try (ResultSet rs = st.executeQuery(
          "SELECT COUNT(*) FROM equipment_level_status WHERE level BETWEEN 1 AND 90")) {
        if (rs.next()) eqStatRows = rs.getInt(1);
      }
      boolean blockedWrite = false;
      try {
        st.execute("CREATE TABLE p5_ro_guard_probe(x INT)");
      } catch (SQLException expected) {
        blockedWrite = true;
      }
      if (!blockedWrite) {
        throw new AssertionError("Read-only SQLite URI failed to block write probe!");
      }
    }

    double minNorm = Double.POSITIVE_INFINITY, maxNorm = 0.0;
    double minElite = Double.POSITIVE_INFINITY, maxElite = 0.0;
    double minBoss = Double.POSITIVE_INFINITY, maxBoss = 0.0;
    double minRaid = Double.POSITIVE_INFINITY, maxRaid = 0.0;
    boolean allCashflowPositive = true;

    for (String cid : classes.keySet()) {
      for (int lv = 1; lv <= 75; lv++) {
        for (DifficultyProfile d : difficulties.values()) {
          if (lv < d.minUnlockLevel()) continue;
          double tNorm = expectedTtkSeconds(cid, lv, d.id(), EnemyTier.NORMAL_MOB);
          double tElite = expectedTtkSeconds(cid, lv, d.id(), EnemyTier.ELITE_MOB);
          double tBoss = expectedTtkSeconds(cid, lv, d.id(), EnemyTier.DUNGEON_BOSS);
          minNorm = Math.min(minNorm, tNorm); maxNorm = Math.max(maxNorm, tNorm);
          minElite = Math.min(minElite, tElite); maxElite = Math.max(maxElite, tElite);
          minBoss = Math.min(minBoss, tBoss); maxBoss = Math.max(maxBoss, tBoss);

          FaucetSinkSnapshot snap = evaluateFaucetSinkEquilibrium(lv, d.id());
          if (snap.netOperatingGoldBeforeEnhance() <= 0.0) {
            allCashflowPositive = false;
          }
        }
      }
      for (int stage = 1; stage <= chaosTowerTiers.size(); stage++) {
        double tRaid = chaosTowerBossTtkSeconds(cid, stage);
        minRaid = Math.min(minRaid, tRaid);
        maxRaid = Math.max(maxRaid, tRaid);
      }
    }

    List<EnhancementMarkovStep> markov = markovEnhancementTable0To15();
    double totAtt = markov.stream().mapToDouble(EnhancementMarkovStep::expectedAttempts).sum();
    int worstAtt = markov.stream().mapToInt(EnhancementMarkovStep::worstCaseAttempts).sum();
    double totGold = markov.stream().mapToDouble(EnhancementMarkovStep::expectedGoldCostLv75).sum();

    return new LifecycleAuditReport(
        dbClassCount, expLevelCount, cumExp, eqStatRows,
        minNorm, maxNorm, minElite, maxElite, minBoss, maxBoss, minRaid, maxRaid,
        totAtt, worstAtt, totGold, allCashflowPositive);
  }

  @SuppressWarnings("unchecked")
  private static Map<String, Object> mapOf(Object o) { return (Map<String, Object>) o; }
  @SuppressWarnings("unchecked")
  private static List<Object> listOf(Object o) { return (List<Object>) o; }
  private static double numOf(Object o) { return ((Number) o).doubleValue(); }
  private static int intOf(Object o) { return ((Number) o).intValue(); }
  private static long longOf(Object o) { return ((Number) o).longValue(); }

  static final class MiniJson {
    private final String s;
    private int i;

    private MiniJson(String s) { this.s = s; }

    static Object parse(String text) {
      MiniJson p = new MiniJson(text);
      Object v = p.value();
      p.skipWs();
      if (p.i != p.s.length()) throw new IllegalArgumentException("Trailing JSON at " + p.i);
      return v;
    }

    private void skipWs() {
      while (i < s.length()) {
        char c = s.charAt(i);
        if (c == ' ' || c == '\t' || c == '\r' || c == '\n') i++;
        else break;
      }
    }

    private Object value() {
      skipWs();
      if (i >= s.length()) throw new IllegalArgumentException("Unexpected EOF");
      char c = s.charAt(i);
      return switch (c) {
        case '{' -> object();
        case '[' -> array();
        case '"' -> string();
        case 't' -> { expect("true"); yield Boolean.TRUE; }
        case 'f' -> { expect("false"); yield Boolean.FALSE; }
        case 'n' -> { expect("null"); yield null; }
        default -> number();
      };
    }

    private void expect(String lit) {
      if (!s.startsWith(lit, i)) throw new IllegalArgumentException("Expected " + lit + " at " + i);
      i += lit.length();
    }

    private Map<String, Object> object() {
      i++;
      Map<String, Object> m = new LinkedHashMap<>();
      skipWs();
      if (i < s.length() && s.charAt(i) == '}') { i++; return m; }
      while (true) {
        skipWs();
        String k = string();
        skipWs();
        if (s.charAt(i++) != ':') throw new IllegalArgumentException("Expected ':' at " + i);
        m.put(k, value());
        skipWs();
        char c = s.charAt(i++);
        if (c == '}') return m;
        if (c != ',') throw new IllegalArgumentException("Expected ',' or '}' at " + i);
      }
    }

    private List<Object> array() {
      i++;
      List<Object> list = new ArrayList<>();
      skipWs();
      if (i < s.length() && s.charAt(i) == ']') { i++; return list; }
      while (true) {
        list.add(value());
        skipWs();
        char c = s.charAt(i++);
        if (c == ']') return list;
        if (c != ',') throw new IllegalArgumentException("Expected ',' or ']' at " + i);
      }
    }

    private String string() {
      if (s.charAt(i++) != '"') throw new IllegalArgumentException("Expected '\"' at " + i);
      StringBuilder sb = new StringBuilder();
      while (i < s.length()) {
        char c = s.charAt(i++);
        if (c == '"') return sb.toString();
        if (c == '\\') {
          char esc = s.charAt(i++);
          switch (esc) {
            case '"', '\\', '/' -> sb.append(esc);
            case 'b' -> sb.append('\b');
            case 'f' -> sb.append('\f');
            case 'n' -> sb.append('\n');
            case 'r' -> sb.append('\r');
            case 't' -> sb.append('\t');
            case 'u' -> {
              sb.append((char) Integer.parseInt(s.substring(i, i + 4), 16));
              i += 4;
            }
            default -> throw new IllegalArgumentException("Bad escape \\" + esc);
          }
        } else {
          sb.append(c);
        }
      }
      throw new IllegalArgumentException("Unterminated string");
    }

    private Number number() {
      int start = i;
      if (s.charAt(i) == '-') i++;
      while (i < s.length() && Character.isDigit(s.charAt(i))) i++;
      boolean isFloat = false;
      if (i < s.length() && s.charAt(i) == '.') {
        isFloat = true; i++;
        while (i < s.length() && Character.isDigit(s.charAt(i))) i++;
      }
      if (i < s.length() && (s.charAt(i) == 'e' || s.charAt(i) == 'E')) {
        isFloat = true; i++;
        if (i < s.length() && (s.charAt(i) == '+' || s.charAt(i) == '-')) i++;
        while (i < s.length() && Character.isDigit(s.charAt(i))) i++;
      }
      String tok = s.substring(start, i);
      return isFloat ? Double.parseDouble(tok) : Long.parseLong(tok);
    }
  }
}
