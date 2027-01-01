/* 【模块职责】确定性验证 L017 世界 Boss 全周期状态机、三段狂暴跃迁、血量节流同步、超时逃逸与单人原版档位闭环。
 * 【上游入口与下游输出】独立回归入口，使用临时 SQLite 库与原版结构 WorldBossInfo_CN.xml 驱动 L017 引擎与战斗桥接。
 * 【线程模型与不变量】单线程显式模拟时钟 Instant，禁止依赖系统墙钟；测试后清理所有临时目录与数据库。
 * 【安全修改指南（供人类与轻量 AI 阅读）】仅测试 org.jfzr.expansion.l017 与只读存量接口，不得修改原版奖励表或写生产库。
 */

package org.jfzr.expansion;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicBoolean;
import org.jfzr.balance.SoloBalance;
import org.jfzr.combat.HitFeedbackValidator;
import org.jfzr.data.Database;
import org.jfzr.expansion.l017.L017CombatDamageBridge;
import org.jfzr.expansion.l017.L017EnragePhaseTracker;
import org.jfzr.expansion.l017.L017WorldBossLifecycleEngine;
import org.jfzr.world.zenithboss.WorldBossCatalog;
import org.jfzr.world.zenithboss.WorldBossQueries;
import org.jfzr.world.zenithboss.WorldBossService;

public final class L017LifecycleStateMachineTest {
  // Saturday 2026-12-26 21:45:00 +08:00 == 2026-12-26T13:45:00Z
  private static final Instant WINDOW_START = Instant.parse("2026-12-26T13:45:00Z");
  private static final Instant WINDOW_END = WINDOW_START.plusSeconds(300L);

  private L017LifecycleStateMachineTest() {}

  public static void main(String[] args) throws Exception {
    verifyFullCyclePreviewActiveEnrageAndKill();
    verifyTimeoutEscapeFreezesHp();
    verifyHpPushThrottlePhaseBypassAndRiskGuards();
    verifySoloModePreservesOriginalCatalogTiers();
    verifyNonUtc8ExplicitZoneSpawnsOnTime();
    verifyRestartWithDamagedBossRestoresEnrageSilently();
    verifyRestartSameWindowKilledDoesNotReemitSettlement();
    verifyCrossWindowRestartExpiresOverdueActiveInstance();
    verifyConcurrentKillAtWindowEndBeatsEscapeAndBlocksLateOverwrite();
    System.out.println("PASS L017LifecycleStateMachineTest: all 9 scenarios verified");
  }

  private static void verifyFullCyclePreviewActiveEnrageAndKill() throws Exception {
    Path tmpDir = Files.createTempDirectory("l017-full-cycle-");
    try (Database db = openTempDb(tmpDir)) {
      WorldBossCatalog catalog = loadCatalog(tmpDir, 1000L, 1, 5);
      List<L017WorldBossLifecycleEngine.StateTransitionEvent> stateEvents = new ArrayList<>();
      List<L017WorldBossLifecycleEngine.SettlementEvent> settlements = new ArrayList<>();
      List<L017EnragePhaseTracker.PhaseTransitionEvent> phaseEvents = new ArrayList<>();
      List<L017CombatDamageBridge.SharedHpSnapshot> hpPushes = new ArrayList<>();

      var engine =
          new L017WorldBossLifecycleEngine(
              db,
              catalog,
              0,
              1,
              L017WorldBossLifecycleEngine.AdmissionPolicy.STRICT_ORIGINAL,
              600L,
              stateEvents::add,
              settlements::add);
      var bridge =
          new L017CombatDamageBridge(
              engine, new HitFeedbackValidator(), hpPushes::add, phaseEvents::add, null);

      // 1. IDLE before preview lead window (20 min before start)
      var idleSnap = engine.tick(WINDOW_START.minusSeconds(1200L), 1);
      check(
          idleSnap.state() == L017WorldBossLifecycleEngine.LifecycleState.IDLE,
          "must start in IDLE before preview lead");
      check(idleSnap.previewRemainingSeconds() == 0L, "IDLE has 0 preview countdown");

      // 2. PREVIEW countdown (5 min before start)
      var previewSnap = engine.tick(WINDOW_START.minusSeconds(300L), 1);
      check(
          previewSnap.state() == L017WorldBossLifecycleEngine.LifecycleState.PREVIEW,
          "must enter PREVIEW within lead window");
      check(previewSnap.previewRemainingSeconds() == 300L, "PREVIEW countdown must be 300s");

      // Damage during PREVIEW is rejected
      var rejectedPreview =
          bridge.submitDamage(
              new L017CombatDamageBridge.DamageSubmission(
                  101L, "Hero", 10L, 1, 100L, 500.0, 1L, 0, 9001, false, WINDOW_START.minusSeconds(10L)));
      check(!rejectedPreview.accepted(), "damage during PREVIEW must be rejected");

      // 3. Auto-open ACTIVE at WINDOW_START
      var activeSnap = engine.tick(WINDOW_START, 1);
      check(
          activeSnap.state() == L017WorldBossLifecycleEngine.LifecycleState.ACTIVE,
          "must auto-transition to ACTIVE at windowStart");
      check(activeSnap.instanceId() > 0L && activeSnap.maxHp() == 1000L, "instance spawned with 1000 HP");
      check(activeSnap.battleRemainingSeconds() == 300L, "battle countdown must be 300s");
      check(
          activeSnap.enragePhase() == L017EnragePhaseTracker.EnragePhase.PHASE_0,
          "initial enrage phase must be PHASE_0");

      // 4. Hit -> 750/1000 (75% > 70%): stays PHASE_0
      var hit1 =
          bridge.submitDamage(
              new L017CombatDamageBridge.DamageSubmission(
                  101L, "Hero", 10L, 1, 250L, 500.0, 10L, 0, 9001, false, WINDOW_START.plusSeconds(1L)));
      check(hit1.accepted() && hit1.phaseTransitions().isEmpty(), "75% HP must stay PHASE_0");

      // 5. Hit -> 700/1000 (70% <= 70%): PHASE_0 -> PHASE_1
      var hit2 =
          bridge.submitDamage(
              new L017CombatDamageBridge.DamageSubmission(
                  101L, "Hero", 10L, 1, 50L, 500.0, 11L, 0, 9001, false, WINDOW_START.plusSeconds(2L)));
      check(hit2.accepted() && hit2.phaseTransitions().size() == 1, "70% HP must trigger PHASE_1");
      check(
          hit2.phaseTransitions().get(0).currentPhase() == L017EnragePhaseTracker.EnragePhase.PHASE_1,
          "expected PHASE_1 at 70%");

      // 6. Monotonicity check: stale/higher HP cannot regress phase
      var noRegress =
          engine.enrageTracker().evaluate(activeSnap.instanceId(), 950L, 1000L, WINDOW_START.plusSeconds(3L));
      check(
          noRegress.isEmpty()
              && engine.enrageTracker().currentPhase() == L017EnragePhaseTracker.EnragePhase.PHASE_1,
          "enrage phase must be strictly monotonic and never regress");

      // 7. Hit -> 400/1000 (40% <= 40%): PHASE_1 -> PHASE_2
      var hit3 =
          bridge.submitDamage(
              new L017CombatDamageBridge.DamageSubmission(
                  101L, "Hero", 10L, 1, 300L, 500.0, 12L, 0, 9001, false, WINDOW_START.plusSeconds(4L)));
      check(
          hit3.accepted()
              && hit3.phaseTransitions().size() == 1
              && hit3.phaseTransitions().get(0).currentPhase()
                  == L017EnragePhaseTracker.EnragePhase.PHASE_2,
          "40% HP must trigger PHASE_2");

      // 8. Hit -> 150/1000 (15% <= 15%): PHASE_2 -> PHASE_3
      var hit4 =
          bridge.submitDamage(
              new L017CombatDamageBridge.DamageSubmission(
                  101L, "Hero", 10L, 1, 250L, 500.0, 13L, 0, 9001, false, WINDOW_START.plusSeconds(5L)));
      check(
          hit4.accepted()
              && hit4.phaseTransitions().size() == 1
              && hit4.phaseTransitions().get(0).currentPhase()
                  == L017EnragePhaseTracker.EnragePhase.PHASE_3,
          "15% HP must trigger PHASE_3");

      // 9. Killing blow -> 0/1000: locks KILLED and fires settlement
      var killHit =
          bridge.submitDamage(
              new L017CombatDamageBridge.DamageSubmission(
                  102L, "Finisher", 20L, 2, 200L, 500.0, 14L, 0, 9001, false, WINDOW_START.plusSeconds(6L)));
      check(killHit.accepted() && killHit.damageResult().killedNow(), "killing blow must kill boss");
      check(
          engine.state() == L017WorldBossLifecycleEngine.LifecycleState.KILLED,
          "engine must lock KILLED state");
      check(settlements.size() == 1 && settlements.get(0).killed(), "exactly 1 KILLED settlement");
      check(
          settlements.get(0).finishCharacterId() == 102L
              && "Finisher".equals(settlements.get(0).finishPlayerName()),
          "settlement must capture finisher identity");
      check(phaseEvents.size() == 3, "exactly 3 monotonic enrage transitions (1, 2, 3)");

      // Further damage after kill is rejected
      var afterKill =
          bridge.submitDamage(
              new L017CombatDamageBridge.DamageSubmission(
                  101L, "Hero", 10L, 1, 10L, 500.0, 15L, 0, 9001, false, WINDOW_START.plusSeconds(7L)));
      check(!afterKill.accepted(), "post-kill damage must be rejected");
      System.out.println("Scenario 1 (full cycle IDLE->PREVIEW->ACTIVE->70/40/15->KILLED): PASS");
    } finally {
      deleteTree(tmpDir);
    }
  }

  private static void verifyTimeoutEscapeFreezesHp() throws Exception {
    Path tmpDir = Files.createTempDirectory("l017-timeout-escape-");
    try (Database db = openTempDb(tmpDir)) {
      WorldBossCatalog catalog = loadCatalog(tmpDir, 1000L, 1, 5);
      List<L017WorldBossLifecycleEngine.SettlementEvent> settlements = new ArrayList<>();
      var engine =
          new L017WorldBossLifecycleEngine(
              db,
              catalog,
              0,
              1,
              L017WorldBossLifecycleEngine.AdmissionPolicy.STRICT_ORIGINAL,
              600L,
              null,
              settlements::add);
      var bridge =
          new L017CombatDamageBridge(engine, new HitFeedbackValidator(), null, null, null);

      var activeSnap = engine.tick(WINDOW_START, 1);
      check(
          activeSnap.state() == L017WorldBossLifecycleEngine.LifecycleState.ACTIVE,
          "must enter ACTIVE");

      var partialHit =
          bridge.submitDamage(
              new L017CombatDamageBridge.DamageSubmission(
                  101L, "Hero", 10L, 1, 350L, 500.0, 21L, 0, 9001, false, WINDOW_START.plusSeconds(10L)));
      check(partialHit.accepted() && partialHit.damageResult().remainingHp() == 650L, "HP should be 650");

      // Advance clock to windowEnd without kill -> ESCAPED / EXPIRED
      var escapedSnap = engine.tick(WINDOW_END, 1);
      check(
          escapedSnap.state() == L017WorldBossLifecycleEngine.LifecycleState.ESCAPED,
          "must transition to ESCAPED at windowEnd");
      check(escapedSnap.currentHp() == 650L, "HP must remain frozen at 650");
      check(settlements.size() == 1 && !settlements.get(0).killed(), "1 ESCAPED settlement emitted");

      // Verify SQLite status is EXPIRED and HP is frozen
      try (Connection conn = db.open()) {
        var inst = WorldBossService.findById(conn, activeSnap.instanceId()).orElseThrow();
        check("EXPIRED".equals(inst.status()) && inst.currentHp() == 650L, "DB must persist EXPIRED/650");
      }

      // Subsequent damage must be rejected and HP must remain 650
      var lateHit =
          bridge.submitDamage(
              new L017CombatDamageBridge.DamageSubmission(
                  101L, "Hero", 10L, 1, 100L, 500.0, 22L, 0, 9001, false, WINDOW_END.plusSeconds(1L)));
      check(!lateHit.accepted(), "damage after windowEnd must be rejected");
      try (Connection conn = db.open()) {
        var inst = WorldBossService.findById(conn, activeSnap.instanceId()).orElseThrow();
        check(inst.currentHp() == 650L, "frozen HP must not change after escape");
      }
      System.out.println("Scenario 2 (timeout escape ESCAPED/EXPIRED & frozen HP): PASS");
    } finally {
      deleteTree(tmpDir);
    }
  }

  private static void verifyHpPushThrottlePhaseBypassAndRiskGuards() throws Exception {
    Path tmpDir = Files.createTempDirectory("l017-throttle-risk-");
    try (Database db = openTempDb(tmpDir)) {
      // UpdateInterval = 5 seconds
      WorldBossCatalog catalog = loadCatalog(tmpDir, 1000L, 1, 5);
      List<L017CombatDamageBridge.SharedHpSnapshot> pushes = new ArrayList<>();
      var engine =
          new L017WorldBossLifecycleEngine(
              db,
              catalog,
              0,
              1,
              L017WorldBossLifecycleEngine.AdmissionPolicy.STRICT_ORIGINAL,
              600L,
              null,
              null);
      var bridge =
          new L017CombatDamageBridge(engine, new HitFeedbackValidator(), pushes::add, null, null);
      engine.tick(WINDOW_START, 1);

      // Risk guard 1: excessive damage beyond ceiling rejected
      var cheatHit =
          bridge.submitDamage(
              new L017CombatDamageBridge.DamageSubmission(
                  101L, "Cheater", 10L, 1, 900L, 100.0, 30L, 0, 9001, false, WINDOW_START.plusSeconds(1L)));
      check(
          !cheatHit.accepted()
              && "risk_damage_rejected".equals(cheatHit.reason())
              && !cheatHit.riskSignal().allowedEvent(),
          "excessive damage must be rejected by CombatConsistencyValidator");

      // Valid hit at t+1s -> 900 HP (first push: ALWAYS pushed)
      var h1 =
          bridge.submitDamage(
              new L017CombatDamageBridge.DamageSubmission(
                  101L, "Hero", 10L, 1, 100L, 500.0, 31L, 0, 9001, false, WINDOW_START.plusSeconds(1L)));
      check(h1.accepted() && h1.hpSnapshotPushed() && pushes.size() == 1, "first hit must push HP");

      // Risk guard 2: duplicate hit feedback (same castId/segment/target) rejected
      var dupHit =
          bridge.submitDamage(
              new L017CombatDamageBridge.DamageSubmission(
                  101L, "Hero", 10L, 1, 50L, 500.0, 31L, 0, 9001, false, WINDOW_START.plusSeconds(2L)));
      check(
          !dupHit.accepted() && "duplicate_hit_feedback".equals(dupHit.reason()),
          "duplicate hit feedback must be rejected by HitFeedbackValidator");

      // Valid hit at t+3s (<5s interval, still PHASE_0 at 850 HP) -> THROTTLED
      var h2 =
          bridge.submitDamage(
              new L017CombatDamageBridge.DamageSubmission(
                  101L, "Hero", 10L, 1, 50L, 500.0, 32L, 0, 9001, false, WINDOW_START.plusSeconds(3L)));
      check(h2.accepted() && !h2.hpSnapshotPushed() && pushes.size() == 1, "hit within 5s must be throttled");

      // Valid hit at t+4s (<5s interval, crosses 70% -> 680 HP) -> MANDATORY PUSH (phase bypass)
      var h3 =
          bridge.submitDamage(
              new L017CombatDamageBridge.DamageSubmission(
                  101L, "Hero", 10L, 1, 170L, 500.0, 33L, 0, 9001, false, WINDOW_START.plusSeconds(4L)));
      check(
          h3.accepted()
              && h3.hpSnapshotPushed()
              && pushes.size() == 2
              && pushes.get(1).forcedByPhaseOrSettlement()
              && pushes.get(1).enragePhase() == L017EnragePhaseTracker.EnragePhase.PHASE_1,
          "phase transition must bypass UpdateInterval throttle");

      // Valid hit at t+9s (>=5s since t+4s, stays PHASE_1 at 600 HP) -> PUSHED after interval elapsed
      var h4 =
          bridge.submitDamage(
              new L017CombatDamageBridge.DamageSubmission(
                  101L, "Hero", 10L, 1, 80L, 500.0, 34L, 0, 9001, false, WINDOW_START.plusSeconds(9L)));
      check(
          h4.accepted()
              && h4.hpSnapshotPushed()
              && pushes.size() == 3
              && !pushes.get(2).forcedByPhaseOrSettlement(),
          "push after UpdateInterval elapsed must succeed");
      System.out.println("Scenario 3 (UpdateInterval throttle, phase bypass & fairplay guards): PASS");
    } finally {
      deleteTree(tmpDir);
    }
  }

  private static void verifySoloModePreservesOriginalCatalogTiers() throws Exception {
    Path tmpDir = Files.createTempDirectory("l017-solo-mode-");
    try (Database db = openTempDb(tmpDir)) {
      seedRewardInventoryCatalog(db);
      // Original catalog requires NeedMembers = 10, HP = 1000
      WorldBossCatalog catalog = loadCatalog(tmpDir, 1000L, 10, 5);

      // 1. STRICT_ORIGINAL with 1 player must NOT spawn
      var strictEngine =
          new L017WorldBossLifecycleEngine(
              db,
              catalog,
              0,
              1,
              L017WorldBossLifecycleEngine.AdmissionPolicy.STRICT_ORIGINAL,
              600L,
              null,
              null);
      var blockedSnap = strictEngine.tick(WINDOW_START, 1);
      check(
          blockedSnap.state() == L017WorldBossLifecycleEngine.LifecycleState.PREVIEW
              && !blockedSnap.admissionAllowed()
              && blockedSnap.requiredMembers() == 10,
          "STRICT_ORIGINAL must block spawn when online(1) < NeedMembers(10)");

      // 2. SOLO_ALLOW_LOW_ACTIVITY with 1 player opens ACTIVE with unmodified original HP & tiers
      var soloEngine =
          new L017WorldBossLifecycleEngine(
              db,
              catalog,
              0,
              1,
              L017WorldBossLifecycleEngine.AdmissionPolicy.SOLO_ALLOW_LOW_ACTIVITY,
              600L,
              null,
              null);
      var soloBridge =
          new L017CombatDamageBridge(soloEngine, new HitFeedbackValidator(), null, null, null);
      var soloSnap = soloEngine.tick(WINDOW_START, 1);
      check(
          soloSnap.state() == L017WorldBossLifecycleEngine.LifecycleState.ACTIVE
              && soloSnap.admissionAllowed()
              && soloSnap.maxHp() == catalog.health().get(1),
          "solo mode must open ACTIVE with unmodified catalog HP");

      // Deal 100% damage in 2 hits (600 + 400) to kill boss
      var s1 =
          soloBridge.submitDamage(
              new L017CombatDamageBridge.DamageSubmission(
                  101L, "SoloHero", 0L, 1, 600L, 1000.0, 41L, 0, 9001, false, WINDOW_START.plusSeconds(2L)));
      var s2 =
          soloBridge.submitDamage(
              new L017CombatDamageBridge.DamageSubmission(
                  101L, "SoloHero", 0L, 1, 400L, 1000.0, 42L, 0, 9001, false, WINDOW_START.plusSeconds(4L)));
      check(s1.accepted() && s2.accepted() && s2.damageResult().killedNow(), "solo kill must succeed");
      // Multi-threshold burst (1000 -> 400 crosses PHASE_1 and PHASE_2 in order)
      check(
          s1.phaseTransitions().size() == 2
              && s1.phaseTransitions().get(0).currentPhase()
                  == L017EnragePhaseTracker.EnragePhase.PHASE_1
              && s1.phaseTransitions().get(1).currentPhase()
                  == L017EnragePhaseTracker.EnragePhase.PHASE_2,
          "burst crossing 70% and 40% must emit PHASE_1 then PHASE_2");

      // Claim original catalog rewards via WorldBossQueries.claimReward
      var claim =
          WorldBossQueries.claimReward(
              db, soloSnap.instanceId(), 101L, catalog, WINDOW_START.plusSeconds(10L));
      check(claim.claimed() && claim.rank() == 1, "solo player must claim rank 1 reward");
      check(
          hasItem(claim.items(), "Item_Finish")
              && hasItem(claim.items(), "Item_Dmg100")
              && hasItem(claim.items(), "Item_Pct10"),
          "solo claim must grant unmodified original catalog tier items, got: " + claim.items());
      System.out.println("Scenario 4 (solo admission preserves original catalog HP & reward tiers): PASS");
    } finally {
      deleteTree(tmpDir);
    }
  }

  private static void verifyNonUtc8ExplicitZoneSpawnsOnTime() throws Exception {
    Path tmpDir = Files.createTempDirectory("l017-utc-zone-");
    try (Database db = openTempDb(tmpDir)) {
      WorldBossCatalog catalog = loadCatalog(tmpDir, 1000L, 1, 5);
      // Saturday 2026-12-26 21:45:00 UTC (distinct from UTC+8 13:45:00Z)
      Instant utcStart = Instant.parse("2026-12-26T21:45:00Z");
      Instant utcEnd = utcStart.plusSeconds(300L);
      var engine =
          new L017WorldBossLifecycleEngine(
              db,
              catalog,
              ZoneOffset.UTC,
              0,
              1,
              L017WorldBossLifecycleEngine.AdmissionPolicy.STRICT_ORIGINAL,
              600L,
              new L017EnragePhaseTracker(),
              null,
              null);

      var preview = engine.tick(utcStart.minusSeconds(120L), 1);
      check(
          preview.state() == L017WorldBossLifecycleEngine.LifecycleState.PREVIEW
              && preview.previewRemainingSeconds() == 120L,
          "UTC zone must enter PREVIEW 120s before UTC windowStart");

      var active = engine.tick(utcStart, 1);
      check(
          active.state() == L017WorldBossLifecycleEngine.LifecycleState.ACTIVE
              && active.instanceId() > 0L
              && utcStart.equals(active.windowStart())
              && utcEnd.equals(active.windowEnd()),
          "UTC zone must spawn ACTIVE instance with exact UTC window bounds");

      var current = engine.currentSnapshot(utcStart.plusSeconds(10L));
      check(
          current.admissionAllowed(),
          "currentSnapshot must reflect real admissionAllowed=true even under STRICT_ORIGINAL");
      System.out.println("Scenario 5 (non-UTC+8 ZoneOffset.UTC explicit spawn): PASS");
    } finally {
      deleteTree(tmpDir);
    }
  }

  private static void verifyRestartWithDamagedBossRestoresEnrageSilently() throws Exception {
    Path tmpDir = Files.createTempDirectory("l017-restart-enrage-");
    try (Database db = openTempDb(tmpDir)) {
      WorldBossCatalog catalog = loadCatalog(tmpDir, 1000L, 1, 5);
      var engine1 =
          new L017WorldBossLifecycleEngine(
              db,
              catalog,
              0,
              1,
              L017WorldBossLifecycleEngine.AdmissionPolicy.STRICT_ORIGINAL,
              600L,
              null,
              null);
      var bridge1 =
          new L017CombatDamageBridge(engine1, new HitFeedbackValidator(), null, null, null);
      var active1 = engine1.tick(WINDOW_START, 1);
      check(active1.state() == L017WorldBossLifecycleEngine.LifecycleState.ACTIVE, "must spawn ACTIVE");

      // Deal 700 damage -> 300/1000 (30% HP -> PHASE_2)
      var hit =
          bridge1.submitDamage(
              new L017CombatDamageBridge.DamageSubmission(
                  101L, "Hero", 10L, 1, 700L, 1000.0, 51L, 0, 9001, false, WINDOW_START.plusSeconds(5L)));
      check(hit.accepted() && hit.damageResult().remainingHp() == 300L, "HP must drop to 300/1000");

      // Simulate process restart with a brand-new engine & bridge
      List<L017EnragePhaseTracker.PhaseTransitionEvent> restartedPhaseEvents = new ArrayList<>();
      var engine2 =
          new L017WorldBossLifecycleEngine(
              db,
              catalog,
              0,
              1,
              L017WorldBossLifecycleEngine.AdmissionPolicy.STRICT_ORIGINAL,
              600L,
              null,
              null);
      var bridge2 =
          new L017CombatDamageBridge(
              engine2, new HitFeedbackValidator(), null, restartedPhaseEvents::add, null);

      var recovered = engine2.tick(WINDOW_START.plusSeconds(20L), 1);
      check(
          recovered.state() == L017WorldBossLifecycleEngine.LifecycleState.ACTIVE
              && recovered.instanceId() == active1.instanceId()
              && recovered.currentHp() == 300L
              && recovered.enragePhase() == L017EnragePhaseTracker.EnragePhase.PHASE_2
              && engine2.enrageTracker().currentPhase() == L017EnragePhaseTracker.EnragePhase.PHASE_2,
          "restarted engine at 30% HP must silently restore PHASE_2");
      check(restartedPhaseEvents.isEmpty(), "silent restore must emit 0 phase transition events");

      // Next hit stays in PHASE_2 (250/1000 = 25%) -> no duplicate PHASE_1/PHASE_2 events
      var hitAfterRestart =
          bridge2.submitDamage(
              new L017CombatDamageBridge.DamageSubmission(
                  101L, "Hero", 10L, 1, 50L, 1000.0, 52L, 0, 9001, false, WINDOW_START.plusSeconds(25L)));
      check(
          hitAfterRestart.accepted()
              && hitAfterRestart.phaseTransitions().isEmpty()
              && restartedPhaseEvents.isEmpty(),
          "damage remaining in PHASE_2 after restart must not re-emit PHASE_1/PHASE_2");

      // Dropping to 150/1000 (15%) emits only PHASE_2 -> PHASE_3
      var hitPhase3 =
          bridge2.submitDamage(
              new L017CombatDamageBridge.DamageSubmission(
                  101L, "Hero", 10L, 1, 100L, 1000.0, 53L, 0, 9001, false, WINDOW_START.plusSeconds(30L)));
      check(
          hitPhase3.accepted()
              && hitPhase3.phaseTransitions().size() == 1
              && hitPhase3.phaseTransitions().get(0).previousPhase()
                  == L017EnragePhaseTracker.EnragePhase.PHASE_2
              && hitPhase3.phaseTransitions().get(0).currentPhase()
                  == L017EnragePhaseTracker.EnragePhase.PHASE_3,
          "only PHASE_2 -> PHASE_3 should emit after restart");
      System.out.println("Scenario 6 (30% HP restart restores PHASE_2 silently): PASS");
    } finally {
      deleteTree(tmpDir);
    }
  }

  private static void verifyRestartSameWindowKilledDoesNotReemitSettlement() throws Exception {
    Path tmpDir = Files.createTempDirectory("l017-restart-killed-");
    try (Database db = openTempDb(tmpDir)) {
      WorldBossCatalog catalog = loadCatalog(tmpDir, 1000L, 1, 5);
      List<L017WorldBossLifecycleEngine.SettlementEvent> firstRunSettlements = new ArrayList<>();
      var engine1 =
          new L017WorldBossLifecycleEngine(
              db,
              catalog,
              0,
              1,
              L017WorldBossLifecycleEngine.AdmissionPolicy.STRICT_ORIGINAL,
              600L,
              null,
              firstRunSettlements::add);
      var bridge1 =
          new L017CombatDamageBridge(engine1, new HitFeedbackValidator(), null, null, null);
      var active1 = engine1.tick(WINDOW_START, 1);
      var kill =
          bridge1.submitDamage(
              new L017CombatDamageBridge.DamageSubmission(
                  102L, "Finisher", 20L, 2, 1000L, 2000.0, 61L, 0, 9001, false, WINDOW_START.plusSeconds(10L)));
      check(kill.accepted() && firstRunSettlements.size() == 1, "initial kill must emit 1 settlement");

      // Simulate restart within the same window after KILLED
      List<L017WorldBossLifecycleEngine.SettlementEvent> restartSettlements = new ArrayList<>();
      var engine2 =
          new L017WorldBossLifecycleEngine(
              db,
              catalog,
              0,
              1,
              L017WorldBossLifecycleEngine.AdmissionPolicy.STRICT_ORIGINAL,
              600L,
              null,
              restartSettlements::add);
      var recovered = engine2.tick(WINDOW_START.plusSeconds(30L), 1);
      check(
          recovered.state() == L017WorldBossLifecycleEngine.LifecycleState.KILLED
              && recovered.instanceId() == active1.instanceId(),
          "restarted engine must recover KILLED state for same window");
      check(
          restartSettlements.isEmpty(),
          "same-window restart of KILLED instance must not re-emit SettlementEvent");

      // Further ticks in same window also emit 0 settlements
      engine2.tick(WINDOW_START.plusSeconds(60L), 1);
      check(restartSettlements.isEmpty(), "subsequent ticks must keep settlementListener count at 0");
      System.out.println("Scenario 7 (same-window KILLED restart suppresses duplicate settlement): PASS");
    } finally {
      deleteTree(tmpDir);
    }
  }

  private static void verifyCrossWindowRestartExpiresOverdueActiveInstance() throws Exception {
    Path tmpDir = Files.createTempDirectory("l017-cross-window-expire-");
    try (Database db = openTempDb(tmpDir)) {
      WorldBossCatalog catalog = loadCatalog(tmpDir, 1000L, 1, 5);
      var engine1 =
          new L017WorldBossLifecycleEngine(
              db,
              catalog,
              0,
              1,
              L017WorldBossLifecycleEngine.AdmissionPolicy.STRICT_ORIGINAL,
              600L,
              null,
              null);
      var active1 = engine1.tick(WINDOW_START, 1);
      check(active1.state() == L017WorldBossLifecycleEngine.LifecycleState.ACTIVE, "must spawn ACTIVE");

      // Simulate crash and restart after WINDOW_END (cross-window IDLE)
      var engine2 =
          new L017WorldBossLifecycleEngine(
              db,
              catalog,
              0,
              1,
              L017WorldBossLifecycleEngine.AdmissionPolicy.STRICT_ORIGINAL,
              600L,
              null,
              null);
      var afterCrash = engine2.tick(WINDOW_END.plusSeconds(3600L), 1);
      check(
          afterCrash.state() == L017WorldBossLifecycleEngine.LifecycleState.IDLE,
          "restarted engine between windows must be IDLE");
      try (Connection conn = db.open()) {
        var inst = WorldBossService.findById(conn, active1.instanceId()).orElseThrow();
        check(
            "EXPIRED".equals(inst.status()),
            "overdue ACTIVE instance from previous window must be transitioned to EXPIRED");
      }
      System.out.println("Scenario 8 (cross-window restart expires overdue ACTIVE instance): PASS");
    } finally {
      deleteTree(tmpDir);
    }
  }

  private static void verifyConcurrentKillAtWindowEndBeatsEscapeAndBlocksLateOverwrite()
      throws Exception {
    Path tmpDir = Files.createTempDirectory("l017-kill-escape-race-");
    try (Database db = openTempDb(tmpDir)) {
      WorldBossCatalog catalog = loadCatalog(tmpDir, 1000L, 1, 5);
      List<L017WorldBossLifecycleEngine.StateTransitionEvent> transitions = new ArrayList<>();
      List<L017WorldBossLifecycleEngine.SettlementEvent> settlements = new ArrayList<>();
      AtomicBoolean lockHeldInStateCallback = new AtomicBoolean(false);
      AtomicBoolean lockHeldInSettlementCallback = new AtomicBoolean(false);
      L017WorldBossLifecycleEngine[] holder = new L017WorldBossLifecycleEngine[1];

      var engine =
          new L017WorldBossLifecycleEngine(
              db,
              catalog,
              0,
              1,
              L017WorldBossLifecycleEngine.AdmissionPolicy.STRICT_ORIGINAL,
              600L,
              ev -> {
                if (holder[0] != null && Thread.holdsLock(holder[0])) {
                  lockHeldInStateCallback.set(true);
                }
                transitions.add(ev);
              },
              ev -> {
                if (holder[0] != null && Thread.holdsLock(holder[0])) {
                  lockHeldInSettlementCallback.set(true);
                }
                settlements.add(ev);
              });
      holder[0] = engine;

      var active = engine.tick(WINDOW_START, 1);
      check(active.state() == L017WorldBossLifecycleEngine.LifecycleState.ACTIVE, "must enter ACTIVE");

      // Concurrent worker kills boss in DB 1s before windowEnd without notifying engine yet
      var dbKill =
          WorldBossService.recordDamage(
              db, active.instanceId(), 202L, "RaceFinisher", 30L, 3, 1000L, WINDOW_END.minusSeconds(1L));
      check(dbKill.applied() && dbKill.killedNow(), "concurrent DB kill must succeed");

      // Engine ticks exactly at WINDOW_END -> must settle as KILLED, never ESCAPED
      var endSnap = engine.tick(WINDOW_END, 1);
      check(
          endSnap.state() == L017WorldBossLifecycleEngine.LifecycleState.KILLED,
          "tick at windowEnd when DB is KILLED must settle as KILLED");
      check(
          settlements.size() == 1
              && settlements.get(0).outcome() == L017WorldBossLifecycleEngine.LifecycleState.KILLED
              && settlements.get(0).killed()
              && settlements.get(0).finishCharacterId() == 202L,
          "settlement must record KILLED and finisher");

      // Late EXPIRED DamageResult must not overwrite KILLED to ESCAPED or emit another transition
      int transitionCountBeforeLate = transitions.size();
      var lateRes =
          engine.syncAfterDamage(
              new WorldBossService.DamageResult(false, "expired", 0L, 0L, false, "EXPIRED"),
              0L,
              "",
              WINDOW_END.plusSeconds(1L));
      check(lateRes.isEmpty(), "late EXPIRED event must not emit another SettlementEvent");
      check(
          engine.state() == L017WorldBossLifecycleEngine.LifecycleState.KILLED,
          "late EXPIRED event must not overwrite KILLED to ESCAPED");
      check(
          transitions.size() == transitionCountBeforeLate,
          "late EXPIRED event must not emit illegal state transition");
      check(
          !lockHeldInStateCallback.get() && !lockHeldInSettlementCallback.get(),
          "listener callbacks must be dispatched after releasing engine lock");
      System.out.println(
          "Scenario 9 (concurrent KILLED at windowEnd beats ESCAPED & lock-free callbacks): PASS");
    } finally {
      deleteTree(tmpDir);
    }
  }

  private static WorldBossCatalog loadCatalog(
      Path tmpDir, long level1Hp, int needMembers, int updateInterval) throws Exception {
    Path xmlFile = tmpDir.resolve("Common/Database/WorldBossInfo_CN.xml");
    Files.createDirectories(xmlFile.getParent());
    String xml =
        """
        <allm><WorldBossInfo>
          <Enable value='true'/>
          <Schedules>
            <item><key value='Monday'/><value/></item><item><key value='Tuesday'/><value/></item>
            <item><key value='Wednesday'/><value/></item><item><key value='Thursday'/><value/></item>
            <item><key value='Friday'/><value/></item><item><key value='Sunday'/><value/></item>
            <item><key value='Saturday'/><value><item><StartHourMinute value='(21,45)'/>
              <PlayTime value='300'/><NeedMembers value='%d'/></item></value></item>
          </Schedules>
          <BossList>
            <item><key value='0'/><value>
              <Name value='WorldBoss_CN'/><Cautions value='C'/><StageId value='WB_Stage_0'/>
              <NpcId value='WB_Npc_0'/><BackImagePath value=''/><BossImagePath value=''/>
            </value></item>
          </BossList>
          <HpPerLevel><item><key value='1'/><value value='%d'/></item></HpPerLevel>
          <DamageDivideFactor value='200'/><ElementalBonusRate value='1'/><PhysicalBonusRate value='1'/>
          <UpdateInterval value='%d'/>
          <RewardPerLevel><item>
            <Range value='(1,1)'/><FinishRewardId value='FinishR'/>
            <DamageRewards>
              <item><key value='0'/><value value='Dmg0R'/></item>
              <item><key value='50'/><value value='Dmg50R'/></item>
              <item><key value='100'/><value value='Dmg100R'/></item>
            </DamageRewards>
            <GuildRankRewards><item><key value='1'/><value value='Guild1R'/></item></GuildRankRewards>
            <PlayerRankRewards><item><ConditionRange value='(1,10)'/><RewardId value='Rank1R'/></item></PlayerRankRewards>
            <PlayerRankPercentRewards>
              <item><ConditionRange value='(0,10)'/><RewardId value='Pct10R'/></item>
              <item><ConditionRange value='(11,100)'/><RewardId value='Pct100R'/></item>
            </PlayerRankPercentRewards>
          </item></RewardPerLevel>
          <RewardItems>
            <item><key value='FinishR'/><value><key value='Item_Finish'/><value value='1'/></value></item>
            <item><key value='Dmg0R'/><value><key value='Item_Dmg0'/><value value='1'/></value></item>
            <item><key value='Dmg50R'/><value><key value='Item_Dmg50'/><value value='2'/></value></item>
            <item><key value='Dmg100R'/><value><key value='Item_Dmg100'/><value value='3'/></value></item>
            <item><key value='Guild1R'/><value><key value='Item_Guild1'/><value value='1'/></value></item>
            <item><key value='Rank1R'/><value><key value='Item_Rank1'/><value value='2'/></value></item>
            <item><key value='Pct10R'/><value><key value='Item_Pct10'/><value value='5'/></value></item>
            <item><key value='Pct100R'/><value><key value='Item_Pct100'/><value value='1'/></value></item>
          </RewardItems>
        </WorldBossInfo></allm>
        """
            .formatted(needMembers, level1Hp, updateInterval);
    Files.writeString(xmlFile, xml, StandardCharsets.UTF_8);
    return WorldBossCatalog.load(tmpDir).orElseThrow();
  }

  private static void seedRewardInventoryCatalog(Database db) throws Exception {
    try (Connection conn = db.open();
        var st = conn.createStatement()) {
      st.execute(
          "CREATE TABLE IF NOT EXISTS game_character("
              + "id INTEGER PRIMARY KEY, account_id INTEGER NOT NULL DEFAULT 1,"
              + " name TEXT NOT NULL DEFAULT 'Hero', level INTEGER NOT NULL DEFAULT 60)");
      st.execute("INSERT OR IGNORE INTO game_character(id,account_id,name,level) VALUES(101,1,'SoloHero',60)");
      st.execute(
          "CREATE TABLE IF NOT EXISTS character_inventory("
              + "id INTEGER PRIMARY KEY AUTOINCREMENT, character_id INTEGER NOT NULL,"
              + " slot_key INTEGER NOT NULL DEFAULT 0, slot_index INTEGER NOT NULL DEFAULT 0,"
              + " item_serial INTEGER NOT NULL DEFAULT 0, item_serial_hi INTEGER NOT NULL DEFAULT 0,"
              + " item_id TEXT NOT NULL, item_row_id INTEGER NOT NULL DEFAULT 0,"
              + " grade TEXT DEFAULT 'LOW', durability REAL NOT NULL DEFAULT 100,"
              + " stack_count INTEGER NOT NULL DEFAULT 1, equipped INTEGER NOT NULL DEFAULT 0,"
              + " tab INTEGER NOT NULL DEFAULT 0, option_choice TEXT, expire_time TEXT)");
      st.execute(
          "CREATE TABLE IF NOT EXISTS character_inventory_expansion("
              + "character_id INTEGER PRIMARY KEY, paid_expand_level INTEGER NOT NULL DEFAULT 0)");
      st.execute(
          "CREATE TABLE IF NOT EXISTS InventoryExtendLevelInfo("
              + "ExpandLevel INTEGER, SlotSize INTEGER, CashInventoryNumber INTEGER, src_file TEXT)");
      st.execute("INSERT INTO InventoryExtendLevelInfo VALUES(1, 32, 0, 'GeneralInfo_CN.xml')");
      st.execute("CREATE TABLE IF NOT EXISTS inventory_tab_map(code TEXT, tab_value INTEGER, scope TEXT)");
      st.execute("INSERT INTO inventory_tab_map VALUES('CONSUME_TAB', 1, 'ROLE')");
      st.execute(
          "CREATE TABLE IF NOT EXISTS ItemInfo(row_id INTEGER PRIMARY KEY, Id TEXT,"
              + " InventoryTab TEXT, MaxStackCount INTEGER, MaxPossessionLimit INTEGER,"
              + " Grade TEXT, EquipInfo_MaxDurability REAL)");
      st.execute(
          "INSERT INTO ItemInfo VALUES"
              + "(1,'Item_Finish','CONSUME_TAB',99,0,'HIGH',100.0),"
              + "(2,'Item_Dmg0','CONSUME_TAB',99,0,'HIGH',100.0),"
              + "(3,'Item_Dmg50','CONSUME_TAB',99,0,'HIGH',100.0),"
              + "(4,'Item_Dmg100','CONSUME_TAB',99,0,'HIGH',100.0),"
              + "(5,'Item_Guild1','CONSUME_TAB',99,0,'HIGH',100.0),"
              + "(6,'Item_Rank1','CONSUME_TAB',99,0,'HIGH',100.0),"
              + "(7,'Item_Pct10','CONSUME_TAB',99,0,'HIGH',100.0),"
              + "(8,'Item_Pct100','CONSUME_TAB',99,0,'HIGH',100.0)");
    }
  }

  private static boolean hasItem(List<WorldBossCatalog.Item> items, String itemId) {
    return items.stream().anyMatch(item -> itemId.equals(item.id()));
  }

  private static Database openTempDb(Path tmpDir) throws Exception {
    return new Database(
        tmpDir.resolve("l017_wb.db").toString(), new SoloBalance(true, 0, 0, 0, 1, 150, 0));
  }

  private static void check(boolean ok, String msg) {
    if (!ok) {
      throw new AssertionError("FAIL: " + msg);
    }
  }

  private static void deleteTree(Path root) throws Exception {
    try (var stream = Files.walk(root)) {
      stream.sorted((a, b) -> b.compareTo(a)).forEach(p -> p.toFile().delete());
    }
  }
}
