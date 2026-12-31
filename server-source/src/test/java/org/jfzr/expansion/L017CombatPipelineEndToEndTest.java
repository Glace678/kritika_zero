/* 【模块职责】端到端红队回归测试：验证 L017WorldBossCombatPipeline 全链路风控、普攻频控修复、狂暴跃迁、10 线程并发抢尾刀与终态排位快照冻结。
 * 【上游入口与下游输出】独立命令行测试入口，使用临时 SQLite 与最小公式夹具驱动统一战斗流水线与兼容桥接类。
 * 【线程模型与不变量】显式模拟时钟与纳秒时间戳；10 线程并发抢尾刀严格 1 胜出/1 播报/1 不可变冻结快照，临时目录退出即删。
 * 【安全修改指南（供人类与轻量 AI 阅读）】禁止放宽 9999 万秒杀、100ms 普攻、10 线程尾刀与超时逃逸零写入断言。
 */

package org.jfzr.expansion;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.Statement;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.atomic.AtomicInteger;
import org.jfzr.balance.SoloBalance;
import org.jfzr.combat.DamageFormulaEngine;
import org.jfzr.combat.DamageFormulaEngine.Actor;
import org.jfzr.combat.DamageFormulaEngine.Attack;
import org.jfzr.combat.FormulaTables;
import org.jfzr.combat.HitFeedbackValidator;
import org.jfzr.data.Database;
import org.jfzr.expansion.l017.L017AntiLeechEligibilityGate;
import org.jfzr.expansion.l017.L017AtomicFinisherArbiter;
import org.jfzr.expansion.l017.L017AtomicFinisherArbiter.FinisherClaim;
import org.jfzr.expansion.l017.L017CombatDamageBridge;
import org.jfzr.expansion.l017.L017CombatDamageBridge.DamageSubmission;
import org.jfzr.expansion.l017.L017CombatDamageBridge.SharedHpSnapshot;
import org.jfzr.expansion.l017.L017DpsWindowTracker;
import org.jfzr.expansion.l017.L017EnragePhaseTracker.EnragePhase;
import org.jfzr.expansion.l017.L017EnragePhaseTracker.PhaseTransitionEvent;
import org.jfzr.expansion.l017.L017RankSnapshotStore;
import org.jfzr.expansion.l017.L017RankSnapshotStore.SnapshotEntry;
import org.jfzr.expansion.l017.L017WorldBossCombatPipeline;
import org.jfzr.expansion.l017.L017WorldBossCombatPipeline.DamageRequest;
import org.jfzr.expansion.l017.L017WorldBossCombatPipeline.PipelineResult;
import org.jfzr.expansion.l017.L017WorldBossDamageGuard;
import org.jfzr.expansion.l017.L017WorldBossDamageGuard.DecisionCode;
import org.jfzr.expansion.l017.L017WorldBossDamageGuard.HitIdentity;
import org.jfzr.expansion.l017.L017WorldBossLifecycleEngine;
import org.jfzr.expansion.l017.L017WorldBossLifecycleEngine.AdmissionPolicy;
import org.jfzr.expansion.l017.L017WorldBossLifecycleEngine.LifecycleState;
import org.jfzr.expansion.l017.L017WorldBossLifecycleEngine.SettlementEvent;
import org.jfzr.fairplay.CombatConsistencyValidator;
import org.jfzr.world.zenithboss.WorldBossCatalog;
import org.jfzr.world.zenithboss.WorldBossService;

public final class L017CombatPipelineEndToEndTest {
  private static final Instant WINDOW_START = Instant.parse("2026-12-26T13:45:00Z");
  private static final Instant WINDOW_END = WINDOW_START.plusSeconds(300L);
  private static final int BOSS_TARGET_ID = 9001;
  private static final int RACE_THREADS = 10;

  private L017CombatPipelineEndToEndTest() {}

  public static void main(String[] args) throws Exception {
    Path resourceDir = prepareFormulaFixture();
    try {
      DamageFormulaEngine formulaEngine = new DamageFormulaEngine(FormulaTables.load(resourceDir));
      verifyOneShotBlockedWithoutHpLossOrFinisher(formulaEngine);
      verifyBasicAttackZeroCastRateLimitBlocked(formulaEngine);
      verifyLegitCritComboTriggersAllEnragePhases(formulaEngine);
      verifyTenThreadFinisherRaceAndFrozenSnapshot(formulaEngine);
      verifyTimeoutEscapeFreezesSnapshotAndBlocksLateHits(formulaEngine);
      System.out.println("PASS L017CombatPipelineEndToEndTest: all 5 scenarios verified");
    } finally {
      deleteTree(resourceDir);
    }
  }

  private static void verifyOneShotBlockedWithoutHpLossOrFinisher(DamageFormulaEngine formula)
      throws Exception {
    Path tmp = Files.createTempDirectory("l017-e2e-oneshot-");
    try (Database db = openTempDb(tmp)) {
      long maxHp = 10_000_000L;
      WorldBossCatalog catalog = loadCatalog(tmp, maxHp, 1, 5);
      AtomicInteger broadcasts = new AtomicInteger();
      List<SettlementEvent> settlements = new ArrayList<>();
      var engine = createEngine(db, catalog, settlements);
      var guard = new L017WorldBossDamageGuard(formula);
      var arbiter = new L017AtomicFinisherArbiter(claim -> broadcasts.incrementAndGet());
      var pipeline = new L017WorldBossCombatPipeline(engine, guard, arbiter, null, null, null);

      var snap = pipeline.tick(WINDOW_START, 1);
      check(snap.state() == LifecycleState.ACTIVE, "boss must enter ACTIVE");

      PipelineResult res = pipeline.submitDamage(new DamageRequest(
          1001L, "OneShotHacker", 10L, 1, maxLevelPlayer(20_000.0), worldBossActor(70),
          Attack.ORDINARY, 1.0, 500_000.0, 99_999_999L, WINDOW_START.plusSeconds(5L),
          1_000_000_000L, HitIdentity.skillHit(1L, 0, BOSS_TARGET_ID)));

      check(!res.accepted(), "99,999,999 hit must be rejected");
      check(res.guardResult() != null
          && res.guardResult().code() == DecisionCode.REJECTED_SINGLE_HIT_CAP,
          "expected REJECTED_SINGLE_HIT_CAP");
      check(res.arbitrationResult() == null && res.freezeResult() == null,
          "rejected hit must not reach arbiter or freeze snapshot");
      check(broadcasts.get() == 0 && settlements.isEmpty(),
          "rejected hit must not trigger glory broadcast or settlement");
      check(!L017RankSnapshotStore.isFrozen(db, snap.instanceId()),
          "snapshot must not freeze on rejected one-shot");

      try (Connection conn = db.open()) {
        var inst = WorldBossService.findById(conn, snap.instanceId()).orElseThrow();
        check(inst.currentHp() == maxHp && "ACTIVE".equals(inst.status())
            && inst.finishCharacterId() == 0L, "boss must remain full HP ACTIVE with no finisher");
      }
      check(WorldBossService.leaderboard(db, snap.instanceId(), 10).isEmpty(),
          "wb_damage_log must remain empty after rejected one-shot");
      System.out.println("Scenario 1 (99,999,999 one-shot blocked, zero HP loss/finisher): PASS");
    } finally {
      deleteTree(tmp);
    }
  }

  private static void verifyBasicAttackZeroCastRateLimitBlocked(DamageFormulaEngine formula)
      throws Exception {
    Path tmp = Files.createTempDirectory("l017-e2e-basic-rate-");
    try (Database db = openTempDb(tmp)) {
      long maxHp = 10_000_000L;
      WorldBossCatalog catalog = loadCatalog(tmp, maxHp, 1, 5);
      var engine = createEngine(db, catalog, null);
      var guard = new L017WorldBossDamageGuard(formula);
      var arbiter = new L017AtomicFinisherArbiter();
      var pipeline = new L017WorldBossCombatPipeline(engine, guard, arbiter, null, null, null);
      var snap = pipeline.tick(WINDOW_START, 1);

      Actor player = maxLevelPlayer(20_000.0);
      Actor boss = worldBossActor(70);
      long t0Ns = 5_000_000_000L;
      HitIdentity basicZeroCast = HitIdentity.basicHit(BOSS_TARGET_ID);
      check(basicZeroCast.basic() && basicZeroCast.castId() == 0L, "basicHit must have castId=0");

      PipelineResult first = pipeline.submitDamage(new DamageRequest(
          2001L, "BasicSpammer", 10L, 1, player, boss, Attack.ORDINARY, 1.0, 1_000_000.0,
          10_000L, WINDOW_START.plusSeconds(1L), t0Ns, basicZeroCast));
      check(first.accepted(), "first castId=0 basic attack must pass");

      PipelineResult spam20ms = pipeline.submitDamage(new DamageRequest(
          2001L, "BasicSpammer", 10L, 1, player, boss, Attack.ORDINARY, 1.0, 1_000_000.0,
          10_000L, WINDOW_START.plusSeconds(1L), t0Ns + 20_000_000L, basicZeroCast));
      check(!spam20ms.accepted()
          && spam20ms.guardResult().code() == DecisionCode.REJECTED_HIT_RATE_OR_REPLAY,
          "20ms castId=0 basic attack must be rejected by pipeline");

      PipelineResult spam99ms = pipeline.submitDamage(new DamageRequest(
          2001L, "BasicSpammer", 10L, 1, player, boss, Attack.ORDINARY, 1.0, 1_000_000.0,
          10_000L, WINDOW_START.plusSeconds(1L), t0Ns + 99_999_999L, basicZeroCast));
      check(!spam99ms.accepted()
          && spam99ms.guardResult().code() == DecisionCode.REJECTED_HIT_RATE_OR_REPLAY,
          "99.999ms castId=0 basic attack must be rejected by pipeline");

      PipelineResult valid100ms = pipeline.submitDamage(new DamageRequest(
          2001L, "BasicSpammer", 10L, 1, player, boss, Attack.ORDINARY, 1.0, 1_000_000.0,
          10_000L, WINDOW_START.plusSeconds(2L),
          t0Ns + HitFeedbackValidator.BASIC_MIN_INTERVAL_NANOS, basicZeroCast));
      check(valid100ms.accepted(), "100ms castId=0 basic attack must pass");

      // Also verify L017CombatDamageBridge.claimHitFeedback fix directly for castId=0 basic attacks.
      var bridge = new L017CombatDamageBridge(engine, new HitFeedbackValidator(), null, null, null);
      Instant bt0 = WINDOW_START.plusSeconds(10L);
      check(bridge.submitDamage(new DamageSubmission(
          2002L, "BridgeBasic", 10L, 1, 5_000L, 50_000.0, 0L, 0, BOSS_TARGET_ID, true, bt0))
          .accepted(), "bridge first castId=0 basic attack must pass");
      var bFast = bridge.submitDamage(new DamageSubmission(
          2002L, "BridgeBasic", 10L, 1, 5_000L, 50_000.0, 0L, 0, BOSS_TARGET_ID, true,
          bt0.plusMillis(40L)));
      check(!bFast.accepted() && "duplicate_hit_feedback".equals(bFast.reason()),
          "bridge <100ms castId=0 basic attack must be rejected");
      check(bridge.submitDamage(new DamageSubmission(
          2002L, "BridgeBasic", 10L, 1, 5_000L, 50_000.0, 0L, 0, BOSS_TARGET_ID, true,
          bt0.plusMillis(100L))).accepted(), "bridge 100ms castId=0 basic attack must pass");
      var bZeroSkill = bridge.submitDamage(new DamageSubmission(
          2002L, "BridgeBasic", 10L, 1, 5_000L, 50_000.0, 0L, 0, BOSS_TARGET_ID, false,
          bt0.plusSeconds(1L)));
      check(!bZeroSkill.accepted() && "duplicate_hit_feedback".equals(bZeroSkill.reason()),
          "bridge non-basic skill with castId=0 must fail-closed");

      try (Connection conn = db.open()) {
        var inst = WorldBossService.findById(conn, snap.instanceId()).orElseThrow();
        long expectedHp = maxHp - 20_000L - 10_000L;
        check(inst.currentHp() == expectedHp,
            "boss HP must reflect only valid basic hits, expected " + expectedHp + ", got " + inst.currentHp());
      }
      System.out.println("Scenario 2 (castId=0 basic <100ms 100% blocked in pipeline & bridge): PASS");
    } finally {
      deleteTree(tmp);
    }
  }

  private static void verifyLegitCritComboTriggersAllEnragePhases(DamageFormulaEngine formula)
      throws Exception {
    Path tmp = Files.createTempDirectory("l017-e2e-enrage-");
    try (Database db = openTempDb(tmp)) {
      Actor player = maxLevelPlayer(80_000.0);
      Actor boss = worldBossActor(70);
      Attack critCombo = new Attack(8.0, true, false);
      double ceiling = CombatConsistencyValidator.ceiling(formula, player, boss, critCombo, 1.25);
      long hitDmg = (long) Math.floor(ceiling * 0.90);
      // 6 hits total: after 2 hits = 66.7% (PHASE_1), 4 hits = 33.3% (PHASE_2), 5 hits = 16.7%, 6th hits 10% (PHASE_3)
      long maxHp = hitDmg * 6L;
      WorldBossCatalog catalog = loadCatalog(tmp, maxHp, 1, 10);

      List<PhaseTransitionEvent> phases = new ArrayList<>();
      List<SharedHpSnapshot> hpPushes = new ArrayList<>();
      var engine = createEngine(db, catalog, null);
      var guard = new L017WorldBossDamageGuard(formula, 0.25, new L017DpsWindowTracker());
      var arbiter = new L017AtomicFinisherArbiter();
      var pipeline = new L017WorldBossCombatPipeline(
          engine, guard, arbiter, hpPushes::add, phases::add, null);
      pipeline.tick(WINDOW_START, 1);

      double maxDps = hitDmg * 2.0;
      long[] damages = {hitDmg, hitDmg, hitDmg, hitDmg, hitDmg, (hitDmg * 4L) / 10L};
      for (int i = 0; i < damages.length; i++) {
        PipelineResult res = pipeline.submitDamage(new DamageRequest(
            3001L, "CritMaster", 30L, 4, player, boss, critCombo, 1.25, maxDps,
            damages[i], WINDOW_START.plusSeconds(1L + i), 10_000_000_000L + i * 500_000_000L,
            HitIdentity.skillHit(500L + i, 0, BOSS_TARGET_ID)));
        check(res.accepted(), "legit crit combo hit #" + i + " must pass");
      }

      check(phases.size() == 3, "expected 3 monotonic enrage transitions, got " + phases.size());
      check(phases.get(0).currentPhase() == EnragePhase.PHASE_1, "1st transition must be PHASE_1 (<=70%)");
      check(phases.get(1).currentPhase() == EnragePhase.PHASE_2, "2nd transition must be PHASE_2 (<=40%)");
      check(phases.get(2).currentPhase() == EnragePhase.PHASE_3, "3rd transition must be PHASE_3 (<=15%)");
      long forcedCount = hpPushes.stream().filter(SharedHpSnapshot::forcedByPhaseOrSettlement).count();
      check(forcedCount >= 3L, "each enrage transition must force-push SharedHpSnapshot");
      System.out.println("Scenario 3 (legit crit combo triggers 70%/40%/15% enrage phases): PASS");
    } finally {
      deleteTree(tmp);
    }
  }

  private static void verifyTenThreadFinisherRaceAndFrozenSnapshot(DamageFormulaEngine formula)
      throws Exception {
    Path tmp = Files.createTempDirectory("l017-e2e-race-");
    try (Database db = openTempDb(tmp)) {
      long maxHp = 100_000L;
      WorldBossCatalog catalog = loadCatalog(tmp, maxHp, 1, 5);
      AtomicInteger gloryBroadcasts = new AtomicInteger();
      List<FinisherClaim> claims = new CopyOnWriteArrayList<>();
      List<SettlementEvent> settlements = new CopyOnWriteArrayList<>();

      var engine = createEngine(db, catalog, null);
      var guard = new L017WorldBossDamageGuard(formula);
      var arbiter = new L017AtomicFinisherArbiter(claim -> {
        gloryBroadcasts.incrementAndGet();
        claims.add(claim);
      });
      var pipeline = new L017WorldBossCombatPipeline(
          engine, guard, arbiter, L017AntiLeechEligibilityGate.DEFAULT,
          null, null, settlements::add);
      var snap = pipeline.tick(WINDOW_START, 10);

      Actor player = maxLevelPlayer(20_000.0);
      Actor boss = worldBossActor(70);
      // 1 leecher deals 1 hit of 50 damage (below anti-leech requiredDamage=1000 and minValidHits=3).
      PipelineResult leechHit = pipeline.submitDamage(new DamageRequest(
          9999L, "LeecherAlt", 99L, 1, player, boss, Attack.ORDINARY, 1.0, 500_000.0,
          50L, WINDOW_START.plusSeconds(1L), 1_000_000_000L,
          HitIdentity.skillHit(1L, 0, BOSS_TARGET_ID)));
      check(leechHit.accepted(), "leecher single low hit lands in live log before freeze");

      // 10 legitimate players each deal 3 hits totaling 9,985 damage (10 * 9,985 + 50 = 99,900 -> 100 HP = 0.1%).
      long[] preHits = {3_330L, 3_330L, 3_325L};
      for (int i = 1; i <= RACE_THREADS; i++) {
        long cid = 4000L + i;
        long gid = (i <= 5) ? 10L : 20L;
        for (int h = 0; h < preHits.length; h++) {
          PipelineResult pre = pipeline.submitDamage(new DamageRequest(
              cid, "Slayer_" + i, gid, i, player, boss, Attack.ORDINARY, 1.0, 500_000.0,
              preHits[h], WINDOW_START.plusSeconds(2L + h), 2_000_000_000L + h * 300_000_000L,
              HitIdentity.skillHit(100L + h, 0, BOSS_TARGET_ID)));
          check(pre.accepted(), "pre-hit for Slayer_" + i + " must succeed");
        }
      }
      try (Connection conn = db.open()) {
        var beforeRace = WorldBossService.findById(conn, snap.instanceId()).orElseThrow();
        check(beforeRace.currentHp() == 100L, "boss must be at exact 0.1% HP (100), got " + beforeRace.currentHp());
      }

      // 10-thread concurrent finisher race at 0.1% HP.
      CountDownLatch ready = new CountDownLatch(RACE_THREADS);
      CountDownLatch start = new CountDownLatch(1);
      ExecutorService pool = Executors.newFixedThreadPool(RACE_THREADS);
      List<Future<PipelineResult>> futures = new ArrayList<>();
      for (int i = 1; i <= RACE_THREADS; i++) {
        long cid = 4000L + i;
        String name = "Slayer_" + i;
        long gid = (i <= 5) ? 10L : 20L;
        int cls = i;
        futures.add(pool.submit(() -> {
          ready.countDown();
          start.await();
          return pipeline.submitDamage(new DamageRequest(
              cid, name, gid, cls, player, boss, Attack.ORDINARY, 1.0, 500_000.0,
              500L, WINDOW_START.plusSeconds(10L), 6_000_000_000L,
              HitIdentity.skillHit(999L, 0, BOSS_TARGET_ID)));
        }));
      }
      ready.await();
      start.countDown();

      int winnerCount = 0;
      long winnerCid = 0L;
      for (Future<PipelineResult> f : futures) {
        PipelineResult r = f.get();
        if (r.accepted() && r.arbitrationResult() != null && r.arbitrationResult().finisherWon()) {
          winnerCount++;
          winnerCid = r.arbitrationResult().finisherClaim().orElseThrow().characterId();
        }
      }
      pool.shutdown();

      check(winnerCount == 1, "strictly 1 finisher winner expected, got " + winnerCount);
      check(gloryBroadcasts.get() == 1 && claims.size() == 1 && claims.get(0).characterId() == winnerCid,
          "strictly 1 GloryBroadcastHook matching winner expected");
      check(settlements.size() == 1 && settlements.get(0).killed(),
          "strictly 1 KILLED settlement expected, got " + settlements.size());
      check(engine.state() == LifecycleState.KILLED, "engine must lock KILLED");
      check(L017RankSnapshotStore.isFrozen(db, snap.instanceId()),
          "rank snapshot must be automatically frozen on kill");

      List<SnapshotEntry> indiv = L017RankSnapshotStore.individualLeaderboard(db, snap.instanceId(), 20);
      check(indiv.size() == RACE_THREADS,
          "frozen snapshot must contain 10 legitimate players and exclude leecher, got " + indiv.size());
      check(L017RankSnapshotStore.individualRank(db, snap.instanceId(), 9999L).isEmpty(),
          "leecher must be excluded from frozen rank snapshot");
      check(indiv.get(0).entityId() == winnerCid, "finisher with extra 100 damage must be rank 1");

      // Post-freeze dirty write + idempotent re-freeze must not mutate frozen snapshot.
      try (Connection conn = db.open(); Statement st = conn.createStatement()) {
        st.execute("INSERT INTO wb_damage_log VALUES(" + snap.instanceId()
            + ", 8888, 'LateIntruder', 88, 1, 999999, 10, " + WINDOW_START.plusSeconds(20L).toEpochMilli() + ")");
      }
      var reFreeze = L017RankSnapshotStore.freezeSnapshot(
          db, snap.instanceId(), null, WINDOW_START.plusSeconds(25L));
      check(!reFreeze.frozenNow() && reFreeze.alreadyFrozen(), "re-freeze must be idempotent");
      check(L017RankSnapshotStore.individualRank(db, snap.instanceId(), 8888L).isEmpty(),
          "frozen snapshot must remain immutable against post-freeze writes");
      System.out.println("Scenario 4 (0.1% HP 10-thread race: 1 winner, 1 broadcast, auto frozen anti-leech snapshot): PASS");
    } finally {
      deleteTree(tmp);
    }
  }

  private static void verifyTimeoutEscapeFreezesSnapshotAndBlocksLateHits(DamageFormulaEngine formula)
      throws Exception {
    Path tmp = Files.createTempDirectory("l017-e2e-escape-");
    try (Database db = openTempDb(tmp)) {
      long maxHp = 100_000L;
      WorldBossCatalog catalog = loadCatalog(tmp, maxHp, 1, 5);
      List<SettlementEvent> settlements = new ArrayList<>();
      var engine = createEngine(db, catalog, null);
      var guard = new L017WorldBossDamageGuard(formula);
      var arbiter = new L017AtomicFinisherArbiter();
      var pipeline = new L017WorldBossCombatPipeline(
          engine, guard, arbiter, L017AntiLeechEligibilityGate.DEFAULT,
          null, null, settlements::add);
      var snap = pipeline.tick(WINDOW_START, 1);

      Actor player = maxLevelPlayer(20_000.0);
      Actor boss = worldBossActor(70);
      for (int h = 0; h < 3; h++) {
        PipelineResult hit = pipeline.submitDamage(new DamageRequest(
            5001L, "EscapeHero", 50L, 1, player, boss, Attack.ORDINARY, 1.0, 500_000.0,
            10_000L, WINDOW_START.plusSeconds(10L + h), 1_000_000_000L + h * 300_000_000L,
            HitIdentity.skillHit(700L + h, 0, BOSS_TARGET_ID)));
        check(hit.accepted(), "valid hit before windowEnd must pass");
      }

      // Trigger timeout escape at WINDOW_END via late damage submission.
      PipelineResult escapeHit = pipeline.submitDamage(new DamageRequest(
          5002L, "LatePlayer", 60L, 2, player, boss, Attack.ORDINARY, 1.0, 500_000.0,
          10_000L, WINDOW_END, 5_000_000_000L, HitIdentity.skillHit(710L, 0, BOSS_TARGET_ID)));
      check(!escapeHit.accepted() && "boss_escaped".equals(escapeHit.reason()),
          "hit at windowEnd must trigger boss_escaped");
      check(engine.state() == LifecycleState.ESCAPED, "engine must lock ESCAPED");
      check(settlements.size() == 1 && !settlements.get(0).killed(), "1 ESCAPED settlement expected");
      check(L017RankSnapshotStore.isFrozen(db, snap.instanceId()),
          "timeout escape must automatically freeze rank snapshot");

      // Further late damage after ESCAPED must be rejected with zero DB writes.
      PipelineResult lateHit2 = pipeline.submitDamage(new DamageRequest(
          5002L, "LatePlayer", 60L, 2, player, boss, Attack.ORDINARY, 1.0, 500_000.0,
          10_000L, WINDOW_END.plusSeconds(5L), 10_000_000_000L,
          HitIdentity.skillHit(711L, 0, BOSS_TARGET_ID)));
      check(!lateHit2.accepted() && "not_active_escaped".equals(lateHit2.reason()),
          "subsequent late hit must be rejected as not_active_escaped");

      try (Connection conn = db.open()) {
        var inst = WorldBossService.findById(conn, snap.instanceId()).orElseThrow();
        check("EXPIRED".equals(inst.status()) && inst.currentHp() == 70_000L,
            "DB must stay EXPIRED with frozen HP 70000, got " + inst.status() + "/" + inst.currentHp());
      }
      var board = WorldBossService.leaderboard(db, snap.instanceId(), 10);
      check(board.size() == 1 && board.get(0).characterId() == 5001L && board.get(0).totalDamage() == 30_000L,
          "late player must have zero writes in wb_damage_log");
      var frozenBoard = L017RankSnapshotStore.individualLeaderboard(db, snap.instanceId(), 10);
      check(frozenBoard.size() == 1 && frozenBoard.get(0).entityId() == 5001L,
          "frozen escape snapshot must capture EscapeHero only");
      System.out.println("Scenario 5 (timeout escape freezes snapshot & late hits zero-write): PASS");
    } finally {
      deleteTree(tmp);
    }
  }

  private static L017WorldBossLifecycleEngine createEngine(
      Database db, WorldBossCatalog catalog, List<SettlementEvent> settlements) {
    return new L017WorldBossLifecycleEngine(
        db, catalog, 0, 1, AdmissionPolicy.STRICT_ORIGINAL, 600L,
        null, settlements == null ? null : settlements::add);
  }

  private static Actor maxLevelPlayer(double attackPower) {
    return new Actor(70, true, "PLAYER", Map.of(
        "AttackPower", attackPower,
        "CriticalRating", 2500.0,
        "CriticalDamageRate", 2.2,
        "BackAtkDmgRate", 1.5,
        "DamagePlusRate", 0.35,
        "DamagePlusRateToBossMonster", 0.25));
  }

  private static Actor worldBossActor(int level) {
    return new Actor(level, false, "BOSS", Map.of("Armor", 4000.0));
  }

  private static Database openTempDb(Path tmpDir) {
    return new Database(
        tmpDir.resolve("l017_pipeline_e2e.db").toString(),
        new SoloBalance(true, 0, 0, 0, 1, 150, 0));
  }

  private static WorldBossCatalog loadCatalog(
      Path tmpDir, long level1Hp, int needMembers, int updateInterval) throws Exception {
    Path xmlFile = tmpDir.resolve("Common/Database/WorldBossInfo_CN.xml");
    Files.createDirectories(xmlFile.getParent());
    String xml = """
        <allm><WorldBossInfo>
          <Enable value='true'/>
          <Schedules>
            <item><key value='Monday'/><value/></item><item><key value='Tuesday'/><value/></item>
            <item><key value='Wednesday'/><value/></item><item><key value='Thursday'/><value/></item>
            <item><key value='Friday'/><value/></item><item><key value='Sunday'/><value/></item>
            <item><key value='Saturday'/><value><item><StartHourMinute value='(21,45)'/>
              <PlayTime value='300'/><NeedMembers value='%d'/></item></value></item>
          </Schedules>
          <BossList><item><key value='0'/><value>
            <Name value='WorldBoss_CN'/><Cautions value='C'/><StageId value='WB_Stage_0'/>
            <NpcId value='WB_Npc_0'/><BackImagePath value=''/><BossImagePath value=''/>
          </value></item></BossList>
          <HpPerLevel><item><key value='1'/><value value='%d'/></item></HpPerLevel>
          <DamageDivideFactor value='200'/><ElementalBonusRate value='1'/><PhysicalBonusRate value='1'/>
          <UpdateInterval value='%d'/>
          <RewardPerLevel><item>
            <Range value='(1,1)'/><FinishRewardId value='FinishR'/>
            <DamageRewards><item><key value='0'/><value value='Dmg0R'/></item></DamageRewards>
            <GuildRankRewards><item><key value='1'/><value value='Guild1R'/></item></GuildRankRewards>
            <PlayerRankRewards><item><ConditionRange value='(1,10)'/><RewardId value='Rank1R'/></item></PlayerRankRewards>
            <PlayerRankPercentRewards><item><ConditionRange value='(0,100)'/><RewardId value='Pct100R'/></item></PlayerRankPercentRewards>
          </item></RewardPerLevel>
          <RewardItems>
            <item><key value='FinishR'/><value><key value='Item_Finish'/><value value='1'/></value></item>
            <item><key value='Dmg0R'/><value><key value='Item_Dmg0'/><value value='1'/></value></item>
            <item><key value='Guild1R'/><value><key value='Item_Guild1'/><value value='1'/></value></item>
            <item><key value='Rank1R'/><value><key value='Item_Rank1'/><value value='1'/></value></item>
            <item><key value='Pct100R'/><value><key value='Item_Pct100'/><value value='1'/></value></item>
          </RewardItems>
        </WorldBossInfo></allm>
        """.formatted(needMembers, level1Hp, updateInterval);
    Files.writeString(xmlFile, xml, StandardCharsets.UTF_8);
    return WorldBossCatalog.load(tmpDir).orElseThrow();
  }

  private static Path prepareFormulaFixture() throws IOException {
    Path root = Files.createTempDirectory("l017-e2e-formula-");
    Path formulaDst = root.resolve("Common/Script/Formula");
    Path stageDst = root.resolve("Common/Database/Stage");
    Files.createDirectories(formulaDst);
    Files.createDirectories(stageDst);
    Path srcFormula = Path.of("resource-minimal/Common/Script/Formula");
    Files.copy(srcFormula.resolve("NpcStatus.lua"), formulaDst.resolve("NpcStatus.lua"));
    Files.copy(srcFormula.resolve("RequiredValueTable.lua"),
        formulaDst.resolve("RequiredValueTable.lua"));
    String difficultyXml =
        "<Root><StageDifficultySettings><item><Id value=\"NORMAL\"/>"
            + "<StatusIncreaseRate><item><key value=\"MaxHp\"/><value value=\"1.0\"/></item>"
            + "</StatusIncreaseRate></item></StageDifficultySettings></Root>";
    Files.writeString(stageDst.resolve("StageDifficultySettings.xml"), difficultyXml,
        StandardCharsets.UTF_8);
    return root;
  }

  private static void check(boolean ok, String msg) {
    if (!ok) {
      throw new AssertionError("L017CombatPipelineEndToEndTest FAIL: " + msg);
    }
  }

  private static void deleteTree(Path root) {
    if (root == null || !Files.exists(root)) {
      return;
    }
    try (var stream = Files.walk(root)) {
      stream.sorted((a, b) -> b.compareTo(a)).forEach(p -> {
        try {
          Files.deleteIfExists(p);
        } catch (IOException ignored) {
          // Best-effort temp cleanup.
        }
      });
    } catch (IOException ignored) {
      // Best-effort temp cleanup.
    }
  }
}
