package org.jfzr.balance.p5;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import org.jfzr.balance.SingleplayerBalanceProfile;
import org.jfzr.combat.DamageFormulaEngine;
import org.jfzr.combat.FormulaTables;

/**
 * Phase 5 (S04 Balance-Architect) Automated Unit & Integration Parity Test.
 * Cross-platform (Linux & Windows 11): verifies DamageFormulaEngine VANILLA + PHASE4/5 bridge,
 * all 19 Formula/*.lua domains, P5LifecycleBalanceModel + P5FormulaParityEngine coupling,
 * and (when lua5.1 CLI is installed) full 10,000+ external Lua 5.1 TSV vector parity.
 */
public final class P5BalanceParityTest {
  public static final double MAX_REL_ERR = 1e-6;

  private static void require(boolean cond, String msg) {
    if (!cond) throw new AssertionError(msg);
  }

  private static Path resolveFirstExisting(List<Path> candidates, Path fallback) {
    for (Path p : candidates) {
      if (p != null && Files.exists(p)) {
        return p.toAbsolutePath().normalize();
      }
    }
    return fallback.toAbsolutePath().normalize();
  }

  private static Path findLua51Binary() {
    String envLua = System.getenv("JFZR_LUA51");
    if (envLua != null && !envLua.isBlank() && Files.isRegularFile(Path.of(envLua))) {
      return Path.of(envLua);
    }
    for (Path cand : List.of(Path.of("/usr/bin/lua5.1"), Path.of("/usr/local/bin/lua5.1"))) {
      if (Files.isRegularFile(cand)) return cand;
    }
    return null;
  }

  private static String findPythonCommand() {
    boolean windows = System.getProperty("os.name", "").toLowerCase(Locale.ROOT).contains("win");
    return windows ? "python" : "python3";
  }

  public static void main(String[] args) throws Exception {
    if (args.length >= 4 && "--verify-tsv".equals(args[0])) {
      runTsvVerificationMode(
          Path.of(args[1]).toAbsolutePath().normalize(),
          Path.of(args[2]).toAbsolutePath().normalize(),
          Path.of(args[3]).toAbsolutePath().normalize(),
          args.length >= 5 ? Path.of(args[4]).toAbsolutePath().normalize() : null);
      return;
    }

    Path cwd = Path.of("").toAbsolutePath().normalize();
    Path resourceRoot = args.length >= 1
        ? Path.of(args[0]).toAbsolutePath().normalize()
        : resolveFirstExisting(List.of(
            Path.of("E:/疾风之刃/Resource"),
            cwd.resolve("../Resource"),
            cwd.resolve("../../Resource"),
            Path.of("/var/tmp/kritika_work/runtime/Resource")),
            Path.of("/var/tmp/kritika_work/runtime/Resource"));
    Path dbPath = args.length >= 2
        ? Path.of(args[1]).toAbsolutePath().normalize()
        : resolveFirstExisting(List.of(
            Path.of("E:/疾风之刃/kritika_test/ser/data/jfzr.db"),
            cwd.resolve("../data/jfzr.db"),
            Path.of("/var/tmp/kritika_work/runtime/jfzr.db")),
            Path.of("/var/tmp/kritika_work/runtime/jfzr.db"));
    Path curveJson = args.length >= 3 && Files.isRegularFile(Path.of(args[2]))
        ? Path.of(args[2]).toAbsolutePath().normalize()
        : resolveFirstExisting(List.of(
            Path.of("E:/疾风之刃/.temp/p5_worktrees/client/config/p5-balance-overlay/p5-solo-balance-curve.json"),
            Path.of("E:/疾风之刃/client-overlay-repo/config/p5-balance-overlay/p5-solo-balance-curve.json"),
            cwd.resolve("../../client/config/p5-balance-overlay/p5-solo-balance-curve.json"),
            cwd.resolve("../../kritika123/config/p5-balance-overlay/p5-solo-balance-curve.json"),
            Path.of("/var/tmp/kritika_work/repos/kritika123/config/p5-balance-overlay/p5-solo-balance-curve.json")),
            Path.of("/var/tmp/kritika_work/repos/kritika123/config/p5-balance-overlay/p5-solo-balance-curve.json"));
    Path crosscheckPy = resolveFirstExisting(List.of(
        curveJson.getParent() != null && curveJson.getParent().getParent() != null && curveJson.getParent().getParent().getParent() != null
            ? curveJson.getParent().getParent().getParent().resolve("tools/p5_formula_crosscheck.py")
            : null,
        Path.of("E:/疾风之刃/.temp/p5_worktrees/client/tools/p5_formula_crosscheck.py"),
        Path.of("/var/tmp/kritika_work/repos/kritika123/tools/p5_formula_crosscheck.py")),
        Path.of("/var/tmp/kritika_work/repos/kritika123/tools/p5_formula_crosscheck.py"));

    P5FormulaParityEngine engine = P5FormulaParityEngine.load(resourceRoot);
    FormulaTables tables = FormulaTables.load(resourceRoot);
    verifyServerCombatEngineBridge(engine, tables);
    verifyExtendedVerifyHitParity(engine);

    Path lua51 = findLua51Binary();
    if (lua51 != null && Files.isRegularFile(crosscheckPy)) {
      Path tmpDir = Files.createTempDirectory("p5-parity-unit-");
      Path tsv = tmpDir.resolve("vectors.tsv");
      try {
        ProcessBuilder pb = new ProcessBuilder(
            findPythonCommand(), crosscheckPy.toString(),
            "--emit-tsv-only", tsv.toString(),
            "--resource-root", resourceRoot.toString(),
            "--lua", lua51.toString());
        pb.redirectErrorStream(true);
        Process proc = pb.start();
        String out = new String(proc.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
        int code = proc.waitFor();
        require(code == 0, "Lua 5.1 vector generation failed (exit " + code + "):\n" + out);

        P5FormulaParityEngine.ParitySummary summary = engine.verifyVectorTsv(tsv, MAX_REL_ERR);
        require(summary.totalVectors() >= 10_000,
            "Expected >= 10,000 vectors, got " + summary.totalVectors());
        require(summary.perScriptCounts().size() == 19,
            "Expected all 19 Formula/*.lua scripts covered, got " + summary.perScriptCounts().size()
                + ": " + summary.perScriptCounts().keySet());
        require(summary.maxRelError() <= MAX_REL_ERR,
            "Max relative error exceeded 1e-6: " + summary.maxRelError());
        require(summary.maxIntUlpError() == 0L,
            "Integer truncation 0-ulp violated: " + summary.maxIntUlpError());
        System.out.printf(Locale.ROOT,
            "[P5BalanceParityTest] 19-Formula Lua 5.1 Parity PASSED: vectors=%d, scripts=%d, maxRelErr=%.3e, maxIntUlp=%d%n",
            summary.totalVectors(), summary.perScriptCounts().size(), summary.maxRelError(), summary.maxIntUlpError());
      } finally {
        Files.deleteIfExists(tsv);
        Files.deleteIfExists(tmpDir);
      }
    } else {
      System.out.println("[P5BalanceParityTest] lua5.1 CLI not installed on host; verified Java bridge + extended VerifyHit formulas natively");
    }

    if (Files.isRegularFile(curveJson) && Files.isRegularFile(dbPath)) {
      P5LifecycleBalanceModel model = P5LifecycleBalanceModel.loadFromOverlayJson(curveJson);
      double formulaDps = model.computeFormulaDrivenDps(engine, "WARRIOR", 75, "HERO");
      require(Double.isFinite(formulaDps) && formulaDps > 0.0, "Formula-driven DPS must be positive finite");
      P5LifecycleBalanceModel.LifecycleAuditReport audit = model.auditFullMatrixWithReadOnlyDb(dbPath);
      require(audit.verifiedDbClasses() >= 32, "Expected >= 32 ClassInfo entries, got " + audit.verifiedDbClasses());
      require(audit.verifiedExpLevels() == 75, "Expected 75 character_exp_curve levels, got " + audit.verifiedExpLevels());
      require(audit.minNormalMobTtk() >= 2.0 && audit.maxNormalMobTtk() <= 5.0,
          "Normal mob TTK out of [2.0, 5.0]s: [" + audit.minNormalMobTtk() + ", " + audit.maxNormalMobTtk() + "]");
      require(audit.minEliteMobTtk() >= 8.0 && audit.maxEliteMobTtk() <= 18.0,
          "Elite mob TTK out of [8.0, 18.0]s: [" + audit.minEliteMobTtk() + ", " + audit.maxEliteMobTtk() + "]");
      require(audit.minDungeonBossTtk() >= 35.0 && audit.maxDungeonBossTtk() <= 75.0,
          "Dungeon boss TTK out of [35.0, 75.0]s: [" + audit.minDungeonBossTtk() + ", " + audit.maxDungeonBossTtk() + "]");
      require(audit.minRaidTowerBossTtk() >= 90.0 && audit.maxRaidTowerBossTtk() <= 180.0,
          "Raid/ChaosTower boss TTK out of [90.0, 180.0]s: [" + audit.minRaidTowerBossTtk() + ", " + audit.maxRaidTowerBossTtk() + "]");
      require(audit.zeroNegativeOperatingCashflow(), "Detected negative operating cashflow before enhancement!");
      require(audit.markovExpectedAttempts0To15() > 15.0 && audit.markovExpectedAttempts0To15() < 30.0,
          "Unexpected Markov +0->+15 expectation: " + audit.markovExpectedAttempts0To15());

      System.out.printf(Locale.ROOT,
          "[P5BalanceParityTest] Lifecycle Audit PASSED: classes=%d, Lv1-75 XP=%d, formulaDps75=%.1f, TTK_norm=[%.2f,%.2f]s, TTK_elite=[%.2f,%.2f]s, TTK_boss=[%.2f,%.2f]s, TTK_raid=[%.2f,%.2f]s, Markov+15=%.4f tries (worst=%d)%n",
          audit.verifiedDbClasses(), audit.totalCumulativeExp1To75(), formulaDps,
          audit.minNormalMobTtk(), audit.maxNormalMobTtk(),
          audit.minEliteMobTtk(), audit.maxEliteMobTtk(),
          audit.minDungeonBossTtk(), audit.maxDungeonBossTtk(),
          audit.minRaidTowerBossTtk(), audit.maxRaidTowerBossTtk(),
          audit.markovExpectedAttempts0To15(), audit.worstCaseAttempts0To15());
    } else {
      System.out.println("[P5BalanceParityTest] Bridge + VerifyHit checks PASSED (external curveJson/full DB not supplied)");
    }
  }

  private static void verifyExtendedVerifyHitParity(P5FormulaParityEngine p5) {
    // ShadowComboAttack_Critical + OverBleed bonus
    require(p5.verifyCriticalRating("PLAYER", "NPC", 0, 75, 0, 75, 0.0,
        false, false, true, 100, false, true, 1000.0, 0.99),
        "OverBleed + ShadowComboAttack_Critical must boost crit probability");
    // Strict VerifyHit.lua element/physical whitelists: unknown element "LIGHT" ignored, "FIRE" applied
    double tgUnknownElem = p5.onProjectileHitToughness(
        1000.0, true, false, false, P5FormulaParityEngine.HIT_TYPE_NORMAL,
        true, null, 100.0, "LIGHT", 3.0, "BLUNT", 3.0, 0.0, 0.0, 0.0, "", 1.0);
    require(Math.abs(tgUnknownElem - 900.0) < 1e-9,
        "Non-whitelist element/physical must not multiply TG loss: " + tgUnknownElem);
    double tgFireSmash = p5.onProjectileHitToughness(
        1000.0, true, false, false, P5FormulaParityEngine.HIT_TYPE_NORMAL,
        true, null, 100.0, "FIRE", 1.5, "SMASH", 2.0, 0.0, 0.0, 0.0, "", 1.0);
    require(Math.abs(tgFireSmash - 700.0) < 1e-9,
        "Whitelisted FIRE+SMASH must apply: " + tgFireSmash);
    // TG_DamageToNpcId / FrostFlowerFlag / GuardProcess
    double tgWrongNpc = p5.onProjectileHitToughnessExtended(
        1000.0, true, false, false, P5FormulaParityEngine.HIT_TYPE_NORMAL,
        true, 200.0, 100.0, "", 1.0, "", 1.0, 0.0, 0.0, 0.0, "", 1.0,
        "Boss_Only", "Other_Mob", 0.0, false, false);
    require(Math.abs(tgWrongNpc - 1000.0) < 1e-9, "TG_DamageToNpcId mismatch must ignore TG loss");
    double tgGuarded = p5.onProjectileHitToughnessExtended(
        1000.0, true, false, false, P5FormulaParityEngine.HIT_TYPE_NORMAL,
        true, 200.0, 100.0, "", 1.0, "", 1.0, 0.0, 0.0, 0.0, "", 1.0,
        null, null, 0.0, false, true);
    require(Math.abs(tgGuarded - 1000.0) < 1e-9, "GuardProcess must prevent TG loss");
  }

  private static void verifyServerCombatEngineBridge(P5FormulaParityEngine p5, FormulaTables tables) {
    DamageFormulaEngine vanillaEng = new DamageFormulaEngine(tables, SingleplayerBalanceProfile.VANILLA);
    DamageFormulaEngine phase4Eng = new DamageFormulaEngine(tables, SingleplayerBalanceProfile.DEFAULT_PHASE4);

    int[] levels = {1, 10, 14, 15, 30, 45, 60, 70, 75};
    double[] armorMults = {0.0, 0.5, 1.25, 4.0, 25.0};
    for (int lv : levels) {
      double k = tables.armorBasis(lv);
      for (double am : armorMults) {
        double armor = k * am;
        for (boolean back : new boolean[]{false, true}) {
          for (double spread : new double[]{0.0, 0.5, 1.0}) {
            for (double critDraw : new double[]{0.0, 0.99}) {
              var att = new DamageFormulaEngine.Actor(lv, true, "PLAYER", Map.of(
                  "AttackPower", 5000.0, "HitRating", 600.0, "DamageFloatingRange", 0.05,
                  "CriticalRating", 2500.0, "CriticalDamageRate", 2.6, "BackAtkDmgRate", 1.85,
                  "DamagePlusRate", 0.15, "DamagePlusRateToBossMonster", 0.10));
              var def = new DamageFormulaEngine.Actor(lv, false, "BOSS", Map.of("Armor", armor));
              var atk = new DamageFormulaEngine.Attack(1.8, back, false);

              long wantVanilla = vanillaEng.roll(att, def, atk, spread, critDraw).amount();
              long wantP4 = phase4Eng.roll(att, def, atk, spread, critDraw).amount();

              int hitType = back ? P5FormulaParityEngine.HIT_TYPE_BACK_ATTACK : P5FormulaParityEngine.HIT_TYPE_NORMAL;
              long gotVanilla = p5.getDamage(new P5FormulaParityEngine.DamageVectorInput(
                  "PLAYER", false, "WARRIOR", lv,
                  "NPC", false, "Human", "BOSS", lv, 100000.0,
                  5000.0, 300.0, 0.0, 600.0, 0.05,
                  armor, -1.0, 0.0, "NONE",
                  false, false, true, false, false,
                  hitType, 1.8, false, false,
                  0, null, 0, 0.0, 0.0, 0.0, 0, 0, null, false, 0,
                  "", Map.of(), null, Map.of(), "", Map.of(),
                  0.15, 0L, 0.0, 0, 0.10, 0,
                  0.0, 0L, 0.0, 0.0, 0L, 0.0, 0L,
                  0L, 0.0, 0.0, 0.0, null, 0.0, 0L,
                  2500, 0, 0.0,
                  2.6, 0.0, 0.0, 0.0, 0.0, 0.0, 1.85,
                  spread, critDraw, false));

              long gotP5 = p5.getDamage(new P5FormulaParityEngine.DamageVectorInput(
                  "PLAYER", false, "WARRIOR", lv,
                  "NPC", false, "Human", "BOSS", lv, 100000.0,
                  5000.0, 300.0, 0.0, 600.0, 0.05,
                  armor, -1.0, 0.0, "NONE",
                  false, false, true, false, false,
                  hitType, 1.8, false, false,
                  0, null, 0, 0.0, 0.0, 0.0, 0, 0, null, false, 0,
                  "", Map.of(), null, Map.of(), "", Map.of(),
                  0.15, 0L, 0.0, 0, 0.10, 0,
                  0.0, 0L, 0.0, 0.0, 0L, 0.0, 0L,
                  0L, 0.0, 0.0, 0.0, null, 0.0, 0L,
                  2500, 0, 0.0,
                  2.6, 0.0, 0.0, 0.0, 0.0, 0.0, 1.85,
                  spread, critDraw, true));

              require(gotVanilla == wantVanilla,
                  "DamageFormulaEngine(VANILLA) mismatch at lv=" + lv + ": " + gotVanilla + " vs " + wantVanilla);
              require(gotP5 == wantP4,
                  "DamageFormulaEngine(PHASE4/5) mismatch at lv=" + lv + ": " + gotP5 + " vs " + wantP4);
            }
          }
        }
      }
    }
  }

  private static void runTsvVerificationMode(Path nativeResourceRoot, Path overlayResourceRoot, Path tsvPath, Path reportJsonPath)
      throws Exception {
    P5FormulaParityEngine engine = P5FormulaParityEngine.load(nativeResourceRoot);
    P5FormulaParityEngine.ParitySummary s = engine.verifyVectorTsv(tsvPath, MAX_REL_ERR);
    require(s.totalVectors() >= 10_000, "Expected >= 10,000 vectors, got " + s.totalVectors());
    require(s.perScriptCounts().size() == 19, "Expected all 19 scripts, got " + s.perScriptCounts().size());
    require(s.maxRelError() <= MAX_REL_ERR, "Max rel error > 1e-6: " + s.maxRelError());
    require(s.maxIntUlpError() == 0L, "Max int ulp > 0: " + s.maxIntUlpError());

    if (reportJsonPath != null) {
      StringBuilder sb = new StringBuilder();
      sb.append("{\n");
      sb.append("  \"java_total_vectors\": ").append(s.totalVectors()).append(",\n");
      sb.append("  \"java_scripts_covered\": ").append(s.perScriptCounts().size()).append(",\n");
      sb.append(String.format(Locale.ROOT, "  \"java_max_abs_error\": %.17g,\n", s.maxAbsError()));
      sb.append(String.format(Locale.ROOT, "  \"java_max_rel_error\": %.17g,\n", s.maxRelError()));
      sb.append("  \"java_max_int_ulp_error\": ").append(s.maxIntUlpError()).append(",\n");
      sb.append("  \"per_script_counts\": {\n");
      int idx = 0;
      for (var e : s.perScriptCounts().entrySet()) {
        sb.append("    \"").append(e.getKey()).append("\": ").append(e.getValue());
        if (++idx < s.perScriptCounts().size()) sb.append(",");
        sb.append("\n");
      }
      sb.append("  },\n");
      sb.append("  \"per_script_max_rel_error\": {\n");
      idx = 0;
      for (var e : s.perScriptMaxRelError().entrySet()) {
        sb.append(String.format(Locale.ROOT, "    \"%s\": %.17g", e.getKey(), e.getValue()));
        if (++idx < s.perScriptMaxRelError().size()) sb.append(",");
        sb.append("\n");
      }
      sb.append("  }\n}\n");
      Files.writeString(reportJsonPath, sb.toString(), StandardCharsets.UTF_8);
    }
  }
}
