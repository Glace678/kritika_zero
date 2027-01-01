package org.jfzr.hardening;

import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.Statement;
import java.util.Properties;
import java.util.random.RandomGenerator;
import org.jfzr.balance.EnhanceService;
import org.jfzr.balance.SoloBalance;
import org.jfzr.balance.SoloEconomy;
import org.jfzr.data.Database;
import org.jfzr.economy.zenith.EnhancementPrd;

/**
 * Verifies monotonic PRD curve extension from +0..+14 through +15..+19,
 * expected-attempts root accuracy <= 1e-12, hard pity exactness,
 * SoloEconomy.enhanceChance alignment, out-of-bounds guards, and DB E2E behavior.
 */
public final class L127EnhancePrdMonotonicTest {
  private static final double MAX_EXPECTATION_ERROR = 1e-12;

  private static final class FixedRng implements RandomGenerator {
    private final double draw;

    FixedRng(double draw) {
      this.draw = draw;
    }

    @Override
    public long nextLong() {
      return 0L;
    }

    @Override
    public int nextInt(int bound) {
      return Math.min((int) Math.floor(draw * bound), bound - 1);
    }

    @Override
    public double nextDouble() {
      return draw;
    }
  }

  private static void check(boolean condition, String message) {
    if (!condition) {
      throw new AssertionError("FAIL: " + message);
    }
  }

  private static void expectIllegalArg(Runnable action, String message) {
    try {
      action.run();
    } catch (IllegalArgumentException expected) {
      return;
    }
    throw new AssertionError("FAIL (expected IllegalArgumentException): " + message);
  }

  private static double forwardExpectedAttempts(EnhancementPrd.Profile profile) {
    double mean = 1.0;
    double survival = 1.0;
    for (int misses = 0; misses < profile.cap() - 1; misses++) {
      double chance = profile.chance(misses);
      survival *= (1.0 - chance);
      mean += survival;
    }
    return mean;
  }

  public static void main(String[] args) throws Exception {
    verifyZeroToFourteenPreservedBitForBit();
    verifyFullTwentyTierMonotonicityAndAccuracy();
    verifySoloEconomyAlignment();
    verifyOutOfBoundsDefenses();
    verifyEndToEndPlus15To16PityInDatabase();
    verifyLegacyFallbackHighTierPityCap();
    System.out.println("ALL L127 ENHANCE PRD MONOTONIC TESTS PASSED");
  }

  private static void verifyZeroToFourteenPreservedBitForBit() {
    for (int curEnh = 0; curEnh < 15; curEnh++) {
      EnhancementPrd.Profile base = EnhancementPrd.profile(curEnh);
      EnhancementPrd.Profile unified = EnhanceService.soloPrdProfile(curEnh);
      check(
          Double.doubleToRawLongBits(base.target()) == Double.doubleToRawLongBits(unified.target()),
          "target bit-identical at +" + curEnh);
      check(base.cap() == unified.cap(), "cap identical at +" + curEnh);
      check(
          Double.doubleToRawLongBits(base.slope()) == Double.doubleToRawLongBits(unified.slope()),
          "slope bit-identical at +" + curEnh);
    }
    System.out.println("PASS [1/5]: +0..+14 PRD parameters preserved bit-for-bit");
  }

  private static void verifyFullTwentyTierMonotonicityAndAccuracy() {
    double prevTarget = Double.POSITIVE_INFINITY;
    double prevInitialChance = Double.POSITIVE_INFINITY;
    int prevInitialBps = Integer.MAX_VALUE;
    int prevCap = 0;

    for (int curEnh = 0; curEnh < 20; curEnh++) {
      EnhancementPrd.Profile profile = EnhanceService.soloPrdProfile(curEnh);
      double target = profile.target();
      int cap = profile.cap();
      double initialChance = profile.chance(0);
      int initialBps = EnhanceService.soloPrdChanceBps(curEnh, 0);

      if (curEnh > 0) {
        check(
            target < prevTarget,
            "target must strictly decrease: +" + curEnh + " (" + target + ") < +" + (curEnh - 1) + " (" + prevTarget + ")");
        check(
            initialChance <= prevInitialChance,
            "chance(curEnh, 0) must be monotonically non-increasing at +" + curEnh
                + " (" + initialChance + " <= " + prevInitialChance + ")");
        check(
            initialBps <= prevInitialBps,
            "chanceBps(curEnh, 0) must be monotonically non-increasing at +" + curEnh
                + " (" + initialBps + " <= " + prevInitialBps + ")");
        check(
            cap >= prevCap,
            "hard pity cap must be monotonically non-decreasing at +" + curEnh
                + " (" + cap + " >= " + prevCap + ")");
      }

      if (curEnh >= 15) {
        check(target < 0.08, "+" + curEnh + " target must be strictly < 8.0%, got " + target);
        check(cap >= 18, "+" + curEnh + " cap must be >= 18, got " + cap);
      }

      // Hard pity exactness at limit (misses = cap - 1) and beyond (misses = cap)
      check(profile.chance(cap - 1) == 1.0, "+" + curEnh + " chance at cap-1 must be 1.0");
      check(
          EnhanceService.soloPrdChanceBps(curEnh, cap - 1) == 10000,
          "+" + curEnh + " chanceBps at cap-1 must be 10000");
      check(
          EnhanceService.soloPrdChanceBps(curEnh, cap) == 10000,
          "+" + curEnh + " chanceBps at cap must be 10000");
      check(profile.forecast(cap - 1).guaranteed(), "+" + curEnh + " forecast at cap-1 must be guaranteed");

      // Expected attempts residual |E[N] - 1/target| <= 1e-12
      double expectedMean = 1.0 / target;
      double evalMean = EnhancementPrd.evaluate(profile.slope(), cap).expectation();
      double forwardMean = forwardExpectedAttempts(profile);
      double evalErr = Math.abs(evalMean - expectedMean);
      double forwardErr = Math.abs(forwardMean - expectedMean);
      check(
          evalErr <= MAX_EXPECTATION_ERROR,
          "+" + curEnh + " evaluate residual " + evalErr + " exceeds 1e-12");
      check(
          forwardErr <= MAX_EXPECTATION_ERROR,
          "+" + curEnh + " forward residual " + forwardErr + " exceeds 1e-12");

      prevTarget = target;
      prevInitialChance = initialChance;
      prevInitialBps = initialBps;
      prevCap = cap;
    }

    // Explicit boundary check between +14 and +15
    check(
        EnhanceService.soloPrdChance(15, 0) <= EnhanceService.soloPrdChance(14, 0),
        "chance(15, 0) <= chance(14, 0)");
    check(
        EnhanceService.soloPrdProfile(15).target() < EnhanceService.soloPrdProfile(14).target(),
        "target(15) < target(14)");
    System.out.println("PASS [2/5]: +0..+19 monotonicity, hard pity (10000 bps), and |E[N]-1/target| <= 1e-12");
  }

  private static void verifySoloEconomyAlignment() {
    for (int misses = 0; misses <= 30; misses++) {
      int prevBps = Integer.MAX_VALUE;
      for (int level = 15; level < 20; level++) {
        int econBps = SoloEconomy.enhanceChance(level, misses);
        int svcBps = EnhanceService.soloPrdChanceBps(level, misses);
        check(
            econBps == svcBps,
            "SoloEconomy.enhanceChance(" + level + "," + misses + ")=" + econBps
                + " must equal EnhanceService.soloPrdChanceBps=" + svcBps);
        check(
            econBps <= prevBps,
            "SoloEconomy.enhanceChance must be non-increasing across levels at misses=" + misses
                + ": level " + level + " (" + econBps + ") <= level " + (level - 1) + " (" + prevBps + ")");
        prevBps = econBps;
      }
    }

    // Verify misses=0 at +15 is no longer 3700 bps and +19 is no longer floored at 1800 bps
    check(
        SoloEconomy.enhanceChance(15, 0) <= EnhanceService.soloPrdChanceBps(14, 0),
        "SoloEconomy.enhanceChance(15, 0) <= +14 initial bps (78)");
    check(
        SoloEconomy.enhanceChance(19, 0) < 1800,
        "SoloEconomy.enhanceChance(19, 0) must not be floored at 1800 bps");

    // Verify per-level non-decreasing across misses 0..60 and reaches 10000 at cap-1
    for (int level = 15; level < 20; level++) {
      int cap = EnhanceService.soloPrdProfile(level).cap();
      int prev = -1;
      for (int misses = 0; misses <= cap; misses++) {
        int bps = SoloEconomy.enhanceChance(level, misses);
        check(bps >= prev, "bps must be non-decreasing in misses at level=" + level + ", misses=" + misses);
        prev = bps;
      }
      check(SoloEconomy.enhanceChance(level, cap - 1) == 10000, "SoloEconomy hits 10000 bps at cap-1 for +" + level);
    }
    System.out.println("PASS [3/5]: SoloEconomy.enhanceChance(15..19, 0..30) monotonic and aligned with EnhanceService");
  }

  private static void verifyOutOfBoundsDefenses() {
    expectIllegalArg(() -> EnhanceService.soloPrdProfile(-1), "curEnh=-1");
    expectIllegalArg(() -> EnhanceService.soloPrdProfile(20), "curEnh=20");
    expectIllegalArg(() -> EnhanceService.soloPrdProfile(Integer.MAX_VALUE), "curEnh=MAX_VALUE");
    expectIllegalArg(() -> EnhanceService.soloPrdChance(15, -1), "misses=-1");
    expectIllegalArg(() -> EnhanceService.soloPrdChance(15, Integer.MIN_VALUE), "misses=MIN_VALUE");
    expectIllegalArg(() -> SoloEconomy.highTierPrdProfile(14), "highTier level=14");
    expectIllegalArg(() -> SoloEconomy.highTierPrdProfile(20), "highTier level=20");
    expectIllegalArg(() -> SoloEconomy.highTierPrdProfile(-5), "highTier level=-5");

    // SoloEconomy.enhanceChance safely clamps out-of-bounds inputs without throwing
    check(SoloEconomy.enhanceChance(-1, 0) == 10000, "SoloEconomy.enhanceChance(-1, 0) clamps to +0");
    check(
        SoloEconomy.enhanceChance(20, 0) == SoloEconomy.enhanceChance(19, 0),
        "SoloEconomy.enhanceChance(20, 0) clamps to +19");
    check(
        SoloEconomy.enhanceChance(99, 0) == SoloEconomy.enhanceChance(19, 0),
        "SoloEconomy.enhanceChance(99, 0) clamps to +19");
    check(
        SoloEconomy.enhanceChance(15, -1) == SoloEconomy.enhanceChance(15, 0),
        "SoloEconomy.enhanceChance(15, -1) clamps misses to 0");
    check(
        SoloEconomy.enhanceChance(15, Integer.MIN_VALUE) == SoloEconomy.enhanceChance(15, 0),
        "SoloEconomy.enhanceChance(15, MIN_VALUE) clamps misses to 0");
    check(
        SoloEconomy.enhanceChance(15, Integer.MAX_VALUE) == 10000,
        "SoloEconomy.enhanceChance(15, MAX_VALUE) reaches 10000 bps");
    System.out.println("PASS [4/5]: out-of-bounds inputs deterministically guarded");
  }

  private static void verifyEndToEndPlus15To16PityInDatabase() throws Exception {
    Path dir = Files.createTempDirectory("l127-prd-e2e-");
    try {
      Path dbPath = dir.resolve("l127.db");
      try (Database db = new Database(dbPath.toString(), SoloBalance.from(new Properties()))) {
        try (Connection conn = db.open(); Statement st = conn.createStatement()) {
          st.execute("CREATE TABLE IF NOT EXISTS ItemInfo(row_id INTEGER PRIMARY KEY, Id TEXT, Grade TEXT, EquipInfo_EquipPart TEXT, EnhanceInfo_Enable TEXT, ItemLevel TEXT)");
          st.execute("CREATE TABLE IF NOT EXISTS character_inventory(id INTEGER PRIMARY KEY AUTOINCREMENT, character_id INT, slot_key INT, slot_index INT, item_serial INT, item_serial_hi INT, item_id TEXT, item_row_id INT, grade TEXT, durability REAL, stack_count INT, equipped INT, tab INT, enhance_level INT DEFAULT 0)");
          st.execute("CREATE TABLE IF NOT EXISTS solo_enhance_blessing(instance_id INT PRIMARY KEY, character_id INT, misses INT)");
        }
        db.applySchema();
        try (Connection conn = db.open(); Statement st = conn.createStatement()) {
          st.execute("INSERT OR REPLACE INTO account(id, login, password_hash) VALUES(1, 'l127', 'hash')");
          st.execute("INSERT OR REPLACE INTO game_character(id, account_id, slot_index, name, class_id, level, gold) VALUES(1, 1, 0, 'Hero', 1, 70, 50000000)");
          st.execute("INSERT OR REPLACE INTO ItemInfo VALUES"
              + "(1,'Sword_15','LEGENDARY','MAIN_WEAPON','true','70'),"
              + "(5,'Event_Bind_EnhanceStone','MIDDLE','','','18')");
          st.execute("INSERT INTO character_inventory(id,character_id,slot_key,slot_index,item_serial,item_serial_hi,item_id,item_row_id,grade,durability,stack_count,equipped,tab,enhance_level) VALUES"
              + "(10,1,0,0,9001,0,'Sword_15',1,'LEGENDARY',100.0,1,0,0,15),"
              + "(14,1,4,4,9005,0,'Event_Bind_EnhanceStone',5,'MIDDLE',0.0,99,0,1,0)");
        }

        // FixedRng(0.9999) fails every roll < 1.0, succeeds only on hard pity (chance == 1.0)
        EnhanceService svc = new EnhanceService(db, new FixedRng(0.9999));
        int cap = EnhanceService.soloPrdProfile(15).cap();
        for (int attemptIdx = 1; attemptIdx < cap; attemptIdx++) {
          EnhanceService.Attempt res = svc.apply(1, 0, 0, 1, 4, EnhanceService.MATERIAL);
          check(!res.improved(), "attempt " + attemptIdx + " at +15 should fail under 0.9999 roll");
          check(res.level() == 15, "failure must keep +15");
          check(res.losses() == attemptIdx, "losses must advance to " + attemptIdx);
          check(res.forecast() != null, "failure at +15 must emit PRD forecast");
          check(
              res.forecast().guaranteed() == (attemptIdx == cap - 1),
              "guaranteed flag must match cap-1 at attempt " + attemptIdx);
        }
        EnhanceService.Attempt pityRes = svc.apply(1, 0, 0, 1, 4, EnhanceService.MATERIAL);
        check(pityRes.improved(), "attempt " + cap + " at +15 must succeed on hard pity");
        check(pityRes.level() == 16, "hard pity must upgrade +15 to +16");
        check(pityRes.losses() == 0, "success must reset losses to 0");
      }
    } finally {
      try (var walk = Files.walk(dir)) {
        walk.sorted(java.util.Comparator.reverseOrder()).forEach(p -> p.toFile().delete());
      }
    }
    System.out.println("PASS [5/5]: end-to-end +15 -> +16 PRD pity and forecast in EnhanceService");
  }

  private static void verifyLegacyFallbackHighTierPityCap() throws Exception {
    int[] expectedFirstBps = {51, 37, 25, 15, 8};
    for (int level = SoloEconomy.HIGH_TIER_MIN_LEVEL; level < SoloEconomy.MAX_ENHANCE_LEVEL; level++) {
      int cap = EnhanceService.soloPrdProfile(level).cap();
      for (int misses = 0; misses <= cap; misses++) {
        int resolved = EnhanceService.resolveSoloEnhanceChanceBps(level, misses, 0, true);
        int preview = EnhanceService.soloPrdChanceBps(level, misses);
        check(
            resolved == preview,
            "resolveSoloEnhanceChanceBps(" + level + "," + misses + ",0,true)=" + resolved
                + " must match soloPrdChanceBps=" + preview);
      }
      int legacyFirst = EnhanceService.resolveSoloEnhanceChanceBps(level, 0, 0, false);
      int previewFirst = EnhanceService.soloPrdChanceBps(level, 0);
      check(
          legacyFirst == previewFirst && legacyFirst == expectedFirstBps[level - SoloEconomy.HIGH_TIER_MIN_LEVEL],
          "legacyFallback first-attempt bps at +" + level + " expected "
              + expectedFirstBps[level - SoloEconomy.HIGH_TIER_MIN_LEVEL] + ", got " + legacyFirst);
      int legacyCap = EnhanceService.resolveSoloEnhanceChanceBps(level, 10, 0, false);
      check(
          legacyCap == 10000,
          "legacyFallback hard pity at +" + level + " misses=10 must be 10000 bps, got " + legacyCap);
    }

    String prevProp = System.getProperty("jfzr.ledger.legacyFallback");
    Path dir = Files.createTempDirectory("l127-legacy-pity-");
    try {
      System.setProperty("jfzr.ledger.legacyFallback", "true");
      Path dbPath = dir.resolve("l127-legacy.db");
      try (Database db = new Database(dbPath.toString(), SoloBalance.from(new Properties()))) {
        try (Connection conn = db.open(); Statement st = conn.createStatement()) {
          st.execute("CREATE TABLE IF NOT EXISTS ItemInfo(row_id INTEGER PRIMARY KEY, Id TEXT, Grade TEXT, EquipInfo_EquipPart TEXT, EnhanceInfo_Enable TEXT, ItemLevel TEXT)");
          st.execute("CREATE TABLE IF NOT EXISTS character_inventory(id INTEGER PRIMARY KEY AUTOINCREMENT, character_id INT, slot_key INT, slot_index INT, item_serial INT, item_serial_hi INT, item_id TEXT, item_row_id INT, grade TEXT, durability REAL, stack_count INT, equipped INT, tab INT, enhance_level INT DEFAULT 0)");
        }
        db.applySchema();
        try (Connection conn = db.open(); Statement st = conn.createStatement()) {
          st.execute("INSERT OR REPLACE INTO account(id, login, password_hash) VALUES(1, 'l127_legacy', 'hash')");
          st.execute("INSERT OR REPLACE INTO game_character(id, account_id, slot_index, name, class_id, level, gold) VALUES(1, 1, 0, 'LegacyHero', 1, 70, 50000000)");
          st.execute("INSERT OR REPLACE INTO ItemInfo VALUES"
              + "(1,'Sword_15','LEGENDARY','MAIN_WEAPON','true','70'),"
              + "(5,'Event_Bind_EnhanceStone','MIDDLE','','','18')");
          st.execute("INSERT INTO character_inventory(id,character_id,slot_key,slot_index,item_serial,item_serial_hi,item_id,item_row_id,grade,durability,stack_count,equipped,tab,enhance_level) VALUES"
              + "(10,1,0,0,9001,0,'Sword_15',1,'LEGENDARY',100.0,1,0,0,15),"
              + "(14,1,4,4,9005,0,'Event_Bind_EnhanceStone',5,'MIDDLE',0.0,99,0,1,0)");
        }

        EnhanceService svc = new EnhanceService(db, new FixedRng(0.9999));
        for (int attemptIdx = 1; attemptIdx <= 10; attemptIdx++) {
          EnhanceService.Attempt res = svc.apply(1, 0, 0, 1, 4, EnhanceService.MATERIAL);
          check(!res.improved(), "legacyFallback attempt " + attemptIdx + " at +15 should fail");
          check(res.level() == 15, "legacyFallback failure must keep +15");
          check(res.losses() == attemptIdx, "legacyFallback losses must advance to " + attemptIdx);
          check(res.forecast() == null, "legacyFallback failure must keep forecast == null");
        }
        EnhanceService.Attempt pityRes = svc.apply(1, 0, 0, 1, 4, EnhanceService.MATERIAL);
        check(pityRes.improved(), "legacyFallback attempt 11 at +15 must succeed on cap=10 hard pity");
        check(pityRes.level() == 16, "legacyFallback hard pity must upgrade +15 to +16");
        check(pityRes.losses() == 0, "legacyFallback success must reset losses to 0");
      }
    } finally {
      if (prevProp == null) {
        System.clearProperty("jfzr.ledger.legacyFallback");
      } else {
        System.setProperty("jfzr.ledger.legacyFallback", prevProp);
      }
      try (var walk = Files.walk(dir)) {
        walk.sorted(java.util.Comparator.reverseOrder()).forEach(p -> p.toFile().delete());
      }
    }
    System.out.println("PASS [legacy]: +15..+19 non-ledger fallback hard pity capped at misses=10");
  }
}
