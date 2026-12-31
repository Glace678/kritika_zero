// 【模块职责】实弹仿真 50 台机械节拍刷图机器人与 10 名正常人类玩家，验证 L091 防御胶囊检出率与零误报。
// 【上游入口与下游输出】独立运行于临时 SQLite Database 与 FairPlayRiskRegistry，输出基线对比与风控决策统计。
// 【线程模型与不变量】固定随机种子单线程可复现执行；测试结束后清理临时数据库文件，不触碰线上数据。
// 【安全修改指南（供人类与轻量 AI 阅读）】禁止放宽 50/50 检出或 0/10 误报断言；改动 L091 阈值后必须重跑本测试。

package org.jfzr.redteam;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Map;
import java.util.Random;
import java.util.Set;
import org.jfzr.data.Database;
import org.jfzr.fairplay.EconomyAndProtocolValidator;
import org.jfzr.fairplay.FairPlayEnforcementEngine;
import org.jfzr.fairplay.FairPlayRiskRegistry;
import org.jfzr.fairplay.Signal;
import org.jfzr.fairplay.telemetry.SequentialMonitor;
import org.jfzr.fairplay.telemetry.SplitCalibration;
import org.jfzr.redteam.guards.L091_CadenceAndLootGuard;

/** Simulation verifying 100% detection on 50 studio bots and 0% false positives on 10 humans. */
public final class GoldFarmStudioSimulationTest {
  private static final int BOT_COUNT = 50;
  private static final int HUMAN_COUNT = 10;
  private static final int RUNS_PER_ACTOR = 36;
  private static final long BASE_EPOCH_MS = 1_760_000_000_000L;

  private GoldFarmStudioSimulationTest() {}

  public static void main(String[] args) throws Exception {
    verifyBaselineBlindSpot();
    verifyGuardDetectionAndZeroFalsePositives();
    verifyWarmupAndStaticFacade();
    System.out.println("PASS: GoldFarmStudioSimulationTest");
  }

  private static void verifyBaselineBlindSpot() {
    Random rng = new Random(9101L);
    SplitCalibration.Trainer trainer = new SplitCalibration.Trainer("warrior");
    for (int i = 0; i < SplitCalibration.SIZE; i++) {
      double interval = Math.max(15.0, 45.0 + rng.nextGaussian() * 9.0);
      double dps = Math.max(500.0, 3200.0 + rng.nextGaussian() * 600.0);
      double goldRate = Math.max(100.0, 400.0 + rng.nextGaussian() * 80.0);
      trainer.add(new SplitCalibration.Reading(1.0 + Math.abs(rng.nextGaussian()), interval, dps, goldRate));
    }
    SplitCalibration calibration = trainer.freeze();

    int baselineDetected = 0;
    for (int b = 0; b < BOT_COUNT; b++) {
      SequentialMonitor monitor = new SequentialMonitor(calibration);
      EconomyAndProtocolValidator economy = new EconomyAndProtocolValidator();
      long gold = 100_000L;
      long nowMs = BASE_EPOCH_MS;
      boolean economyAlert = false;
      for (int r = 0; r < RUNS_PER_ACTOR; r++) {
        nowMs += 45_000L;
        monitor.addWindowOnly("warrior", 45.0, 3200.0, 400.0);
        Signal sig = economy.currency(nowMs, EconomyAndProtocolValidator.Source.LOOT, gold, 18_000L, gold + 18_000L);
        gold += 18_000L;
        if (!sig.allowedEvent()) {
          economyAlert = true;
        }
      }
      if (monitor.review() || economyAlert) {
        baselineDetected++;
      }
    }
    check(baselineDetected == 0, "baseline blind spot expected 0/50 detected, got " + baselineDetected);
    System.out.printf("[L091 Baseline] SequentialMonitor + Economy(LOOT) detected: %d/%d%n", baselineDetected, BOT_COUNT);
  }

  private static void verifyGuardDetectionAndZeroFalsePositives() throws Exception {
    Path tempDir = Files.createTempDirectory("l091-sim-");
    Path dbPath = tempDir.resolve("l091_sim.db");
    try (Database db = new Database(dbPath.toString())) {
      L091_CadenceAndLootGuard guard = new L091_CadenceAndLootGuard();
      FairPlayEnforcementEngine.Policy policy = FairPlayEnforcementEngine.Policy.standard();
      Random rng = new Random(2026091L);

      Set<String> flaggedBots = new HashSet<>();
      Set<String> highRiskBots = new HashSet<>();
      Set<Signal.Kind> botSignalKinds = new HashSet<>();
      Map<String, Double> botMinCv = new HashMap<>();

      simulateBots(db, guard, policy, rng, flaggedBots, highRiskBots, botSignalKinds, botMinCv);

      Set<String> flaggedHumans = new HashSet<>();
      simulateHumans(db, guard, policy, rng, flaggedHumans);

      double botRate = (flaggedBots.size() * 100.0) / BOT_COUNT;
      double humanFpRate = (flaggedHumans.size() * 100.0) / HUMAN_COUNT;
      System.out.printf(
          "[L091 Guard] Bots detected: %d/%d (%.1f%%), high-risk (>=QUARANTINE): %d/%d, "
              + "FairPlayRiskRegistry entries: %d, Humans flagged: %d/%d (%.1f%%), signals=%s%n",
          flaggedBots.size(),
          BOT_COUNT,
          botRate,
          highRiskBots.size(),
          BOT_COUNT,
          FairPlayRiskRegistry.size(db),
          flaggedHumans.size(),
          HUMAN_COUNT,
          humanFpRate,
          botSignalKinds);

      check(flaggedBots.size() == BOT_COUNT, "expected 50/50 bots flagged, got " + flaggedBots.size());
      check(highRiskBots.size() == BOT_COUNT, "expected 50/50 bots >= QUARANTINE, got " + highRiskBots.size());
      check(FairPlayRiskRegistry.size(db) == BOT_COUNT, "expected 50 registry entries, got " + FairPlayRiskRegistry.size(db));
      check(flaggedHumans.isEmpty(), "expected 0/10 human false positives, got " + flaggedHumans);
      check(botSignalKinds.contains(Signal.Kind.CURRENCY), "expected CURRENCY signal on mechanical LOOT bots");
      check(botSignalKinds.contains(Signal.Kind.RATE), "expected RATE signal on variable-gold mechanical bots");
    } finally {
      Files.deleteIfExists(dbPath);
      Files.deleteIfExists(tempDir);
    }
  }

  private static void simulateBots(
      Database db,
      L091_CadenceAndLootGuard guard,
      FairPlayEnforcementEngine.Policy policy,
      Random rng,
      Set<String> flaggedBots,
      Set<String> highRiskBots,
      Set<Signal.Kind> botSignalKinds,
      Map<String, Double> botMinCv) {
    long[] botClocks = new long[BOT_COUNT];
    for (int b = 0; b < BOT_COUNT; b++) {
      // Bots 0..24 synchronized in cluster; 25..39 low-jitter cluster; 40..49 staggered solo scripts.
      botClocks[b] = b < 40 ? BASE_EPOCH_MS + (b % 5) * 40L : BASE_EPOCH_MS + b * 1_733L;
    }

    for (int run = 0; run < RUNS_PER_ACTOR; run++) {
      for (int b = 0; b < BOT_COUNT; b++) {
        String account = "studio_bot_" + b;
        long charId = 10_000L + b;
        long intervalMs = nextBotIntervalMs(b, rng);
        botClocks[b] += intervalMs;
        EconomyAndProtocolValidator.Source source =
            b >= 45 ? EconomyAndProtocolValidator.Source.QUEST : EconomyAndProtocolValidator.Source.LOOT;
        long goldDelta = nextBotGold(b, rng);

        L091_CadenceAndLootGuard.Assessment res =
            guard.observe(db, account, charId, botClocks[b], source, goldDelta, intervalMs, policy);
        botMinCv.merge(account, res.metrics().intervalCv(), Math::min);
        if (res.flagged()) {
          flaggedBots.add(account);
          botSignalKinds.add(res.signal().kind());
          check(res.decision() != null, "flagged bot must produce FairPlayEnforcementEngine decision");
          if (res.decision().grade().ordinal() >= FairPlayEnforcementEngine.Grade.QUARANTINE.ordinal()) {
            highRiskBots.add(account);
          }
        }
      }
    }
  }

  private static long nextBotIntervalMs(int botIndex, Random rng) {
    if (botIndex < 25) {
      // Zero-variance or <= 0.4% micro-jitter mechanical cadence.
      double jitter = botIndex < 15 ? 0.0 : rng.nextGaussian() * 180.0;
      return Math.max(10_000L, Math.round(45_000.0 + jitter));
    }
    if (botIndex < 40) {
      // Ultra-low jitter (CV ~ 0.012) around 52s.
      return Math.max(10_000L, Math.round(52_000.0 + rng.nextGaussian() * 620.0));
    }
    // Staggered solo bot (CV ~ 0.014) around 48s.
    return Math.max(10_000L, Math.round(48_000.0 + rng.nextGaussian() * 670.0));
  }

  private static long nextBotGold(int botIndex, Random rng) {
    if (botIndex < 25) {
      return 18_000L;
    }
    if (botIndex < 40) {
      return Math.max(1_000L, Math.round(20_000.0 + rng.nextGaussian() * 300.0));
    }
    // Bots 40..49 have wide gold variance (+/- 25%) to test pure cadence RATE signal fallback.
    return Math.max(1_000L, Math.round(19_000.0 + rng.nextGaussian() * 4_500.0));
  }

  private static void simulateHumans(
      Database db,
      L091_CadenceAndLootGuard guard,
      FairPlayEnforcementEngine.Policy policy,
      Random rng,
      Set<String> flaggedHumans) {
    for (int h = 0; h < HUMAN_COUNT; h++) {
      String account = "human_player_" + h;
      long charId = 50_000L + h;
      boolean skilledSpeedrunner = h < 3;
      double baseMeanMs = skilledSpeedrunner ? 32_000.0 : 50_000.0 + h * 1_500.0;
      double cvTarget = 0.16 + (h % 5) * 0.02; // Natural human CV in [0.16, 0.24].
      long clockMs = h < 2 ? BASE_EPOCH_MS + 50L : BASE_EPOCH_MS + 3_000L + h * 4_111L;

      for (int run = 0; run < RUNS_PER_ACTOR; run++) {
        double pauseMultiplier = (run % 11 == 7) ? 1.55 : 1.0;
        double sampleMs = (baseMeanMs + rng.nextGaussian() * (baseMeanMs * cvTarget)) * pauseMultiplier;
        long intervalMs = Math.max(12_000L, Math.round(sampleMs));
        clockMs += intervalMs;
        // Skilled speedrunners earn high normal LOOT gold (up to 45k) — must never be penalized.
        long baseGold = skilledSpeedrunner ? 45_000L : 18_000L;
        long goldDelta = Math.max(5_000L, Math.round(baseGold + rng.nextGaussian() * (baseGold * 0.18)));

        L091_CadenceAndLootGuard.Assessment res =
            guard.observe(
                db,
                account,
                charId,
                clockMs,
                EconomyAndProtocolValidator.Source.LOOT,
                goldDelta,
                intervalMs,
                policy);
        if (res.flagged()) {
          flaggedHumans.add(account);
        }
      }
    }
  }

  private static void verifyWarmupAndStaticFacade() throws Exception {
    L091_CadenceAndLootGuard.shared().clear();
    Path tempDir = Files.createTempDirectory("l091-facade-");
    Path dbPath = tempDir.resolve("l091_facade.db");
    try (Database db = new Database(dbPath.toString())) {
      long nowMs = BASE_EPOCH_MS;
      for (int i = 1; i <= L091_CadenceAndLootGuard.DEFAULT_MIN_SAMPLES; i++) {
        nowMs += 40_000L;
        L091_CadenceAndLootGuard.Assessment res =
            L091_CadenceAndLootGuard.observeStageLoot(
                db, "facade_bot", 99_001L, nowMs, EconomyAndProtocolValidator.Source.LOOT, 15_000L, 40_000L);
        if (i < L091_CadenceAndLootGuard.DEFAULT_MIN_SAMPLES) {
          check(!res.flagged(), "must not flag before MIN_SAMPLES warmup at sample " + i);
        } else {
          check(res.flagged(), "must flag zero-variance bot at MIN_SAMPLES");
          check(res.decision() != null, "static facade must dispatch to FairPlayEnforcementEngine");
        }
      }
    } finally {
      L091_CadenceAndLootGuard.shared().clear();
      Files.deleteIfExists(dbPath);
      Files.deleteIfExists(tempDir);
    }
  }

  private static void check(boolean condition, String message) {
    if (!condition) {
      throw new AssertionError(message);
    }
  }
}
