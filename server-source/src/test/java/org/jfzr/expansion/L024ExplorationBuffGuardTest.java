// 【模块职责】L024 探索 Buff 互斥组唯一槽、真实目录白名单、跨组全局封顶与内存防泄漏的确定性红队测试套件。
// 【上游入口与下游输出】独立 main 入口验证高频重发、切区重入、同组混发、Boss 阻断、真实目录白名单、跨组封顶、evictScope 清理与防永久 Buff。
// 【线程模型与不变量】所有时钟采用确定性手工时间戳；SQLite 解锁同步与目录扫描测试使用临时目录/内存库，零外部副作用。
// 【修改后的验证入口】执行 python3 server-source/build.py 后编译并运行本类 main 方法。

package org.jfzr.expansion;

import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.DriverManager;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.stream.Stream;
import org.jfzr.combat.BuffTickScheduler;
import org.jfzr.combat.CombatModifiers;
import org.jfzr.expansion.l024.L024EffectPathPolicy;
import org.jfzr.expansion.l024.L024ExplorationBuffGate;
import org.jfzr.expansion.l024.L024ExplorationBuffGate.ActivationRequest;
import org.jfzr.expansion.l024.L024ExplorationBuffGate.GateDecision;
import org.jfzr.expansion.l024.L024ExplorationBuffGate.RejectReason;
import org.jfzr.expansion.l024.L024ExplorationBuffPolicy;
import org.jfzr.expansion.l024.L024ExplorationEffectGuard_PR1064;
import org.jfzr.expansion.l024.L024SafeExplorationCatalogScanner;
import org.jfzr.feature.zenith.ExplorationEffectCatalogService;
import org.jfzr.world.stage.SpecialTimeAttackCatalog.Award;
import org.jfzr.world.stage.SpecialTimeAttackCatalog.Condition;
import org.jfzr.world.stage.SpecialTimeAttackCatalog.Mission;
import org.jfzr.world.stage.SpecialTimeAttackCatalog.Rule;

/** Deterministic red-team tests for unified L024 exploration buff mutex gate. */
public final class L024ExplorationBuffGuardTest {
  private static final double EPS = 1e-9;

  public static void main(String[] args) throws Exception {
    testReplay999TimesHardCapAndZeroTrust();
    testZoneReentryDoesNotAccumulate();
    testSameMutexGroupMultiIdEviction();
    testBossAndUnknownIdBlocked100Percent();
    testExplorationUnlockGuardAndSqliteSync();
    testPostExpiryReactivationResetsStacks();
    testStatCapClampingWhenRuleExceedsGlobalCap();
    testConcurrentMutexGroupRaceSingleSlot();
    testRealCatalogWhitelistAndNonPlayerBlocking();
    testCrossMutexGroupGlobalStatCapAndCrossScopeAttack();
    testEvictScopeCleansCombatModifiersPreservesOtherSystemsAndZeroLeaks();
    testNearMaxLongModifierNowNeverBecomesPermanent();
    System.out.println("L024_EXPLORATION_BUFF_GUARD_TEST OK");
  }

  private static void testReplay999TimesHardCapAndZeroTrust() {
    L024ExplorationBuffPolicy policy = L024ExplorationBuffPolicy.defaultPolicy();
    L024ExplorationEffectGuard_PR1064 guard = new L024ExplorationEffectGuard_PR1064();
    long charId = 1001L;
    int actorSerial = 5001;
    guard.grantUnlock(charId, "L024_Explore_GaleStep_T1");

    L024ExplorationBuffGate gate = new L024ExplorationBuffGate(policy, guard);
    CombatModifiers modifiers = new CombatModifiers();
    BuffTickScheduler scheduler = new BuffTickScheduler(null, null);

    long baseMs = 1_000_000L;
    GateDecision lastDecision = null;
    for (int i = 0; i < 999; i++) {
      long nowMs = baseMs + i * 10L;
      long nowNanos = TimeUnit.MILLISECONDS.toNanos(nowMs);
      ActivationRequest req = new ActivationRequest(
          "char:" + charId + ":room:A", charId, actorSerial, actorSerial,
          "L024_Explore_GaleStep_T1", nowMs);
      BuffTickScheduler.BuffSpec forgedSpec = new BuffTickScheduler.BuffSpec(
          "L024_Explore_GaleStep_T1", "CHEAT", 99, 999, 999_999_999L, 0L, 0.0, 0.0,
          Map.of("AttackSpeed", 50.0, "CriticalDamageRate", 999.0), true, false);
      GateDecision schedDec = gate.applyToBuffScheduler(req, forgedSpec, scheduler);
      check(schedDec.allowed(), "whitelisted unlocked buff must be allowed on scheduler");
      lastDecision = gate.applyToCombatModifiers(
          req, "forged-source-" + i, Map.of("AttackSpeed", 99.0), 999_999_999L,
          modifiers, nowNanos, TimeUnit.NANOSECONDS);
      check(lastDecision.allowed(), "whitelisted unlocked buff must be allowed on modifiers");
    }

    long checkMs = baseMs + 999 * 10L;
    long checkNanos = TimeUnit.MILLISECONDS.toNanos(checkMs);
    check(gate.activeSlotCount("char:" + charId + ":room:A", checkMs) == 1,
        "slot count must remain strictly 1 after 999 replays");
    check(lastDecision != null && lastDecision.appliedStacks() == 3,
        "stacks must be clamped to authoritative maxStacks=3");
    check(lastDecision.canonicalSourceKey().equals("l024:mutex:exploration.haste"),
        "source key must be canonicalized");

    Map<String, Double> modStats = modifiers.apply(Map.of("AttackSpeed", 1.0, "MoveSpeed", 1.0), checkNanos);
    checkApprox(modStats.get("AttackSpeed"), 1.12, "CombatModifiers AttackSpeed cap");
    checkApprox(modStats.get("MoveSpeed"), 1.15, "CombatModifiers MoveSpeed cap");

    List<BuffTickScheduler.BuffSnapshot> activeBuffs = scheduler.activeBuffs(actorSerial, checkMs);
    check(activeBuffs.size() == 1, "BuffTickScheduler must hold strictly 1 active buff");
    check(activeBuffs.get(0).stacks() == 3, "BuffTickScheduler stacks must equal authoritative maxStacks=3");
    Map<String, Double> schedDeltas = scheduler.activeStatDeltas(actorSerial, checkMs);
    checkApprox(schedDeltas.get("AttackSpeed"), 0.12, "BuffTickScheduler AttackSpeed cap");
    checkApprox(schedDeltas.get("MoveSpeed"), 0.15, "BuffTickScheduler MoveSpeed cap");
  }

  private static void testZoneReentryDoesNotAccumulate() {
    L024ExplorationBuffPolicy policy = L024ExplorationBuffPolicy.defaultPolicy();
    L024ExplorationEffectGuard_PR1064 guard = new L024ExplorationEffectGuard_PR1064();
    long charId = 2002L;
    int actorSerial = 5002;
    guard.grantUnlock(charId, "L024_Explore_KeenEdge_T1");

    L024ExplorationBuffGate gate = new L024ExplorationBuffGate(policy, guard);
    CombatModifiers modifiers = new CombatModifiers();
    BuffTickScheduler scheduler = new BuffTickScheduler(null, null);

    long nowMs = 2_000_000L;
    for (int zone = 0; zone < 25; zone++) {
      String scope = "char:" + charId;
      long evictNanos = TimeUnit.MILLISECONDS.toNanos(nowMs);
      gate.evictScope(scope, actorSerial, modifiers, scheduler, nowMs, evictNanos, TimeUnit.NANOSECONDS);
      long applyMs = nowMs + 1;
      long applyNanos = TimeUnit.MILLISECONDS.toNanos(applyMs);
      ActivationRequest req = new ActivationRequest(
          scope, charId, actorSerial, actorSerial, "L024_Explore_KeenEdge_T1", applyMs);
      GateDecision decision = gate.applyDual(req, modifiers, scheduler, applyNanos, TimeUnit.NANOSECONDS);
      check(decision.allowed(), "re-entry activation must succeed");
      check(decision.appliedStacks() == 1, "after zone eviction stacks must restart at 1");
      nowMs += 100L;
    }

    long checkNanos = TimeUnit.MILLISECONDS.toNanos(nowMs);
    Map<String, Double> modStats = modifiers.apply(Map.of("CriticalDamageRate", 1.5, "AttackPower", 1000.0), checkNanos);
    checkApprox(modStats.get("CriticalDamageRate"), 1.58, "single stack crit dmg after re-entry");
    checkApprox(modStats.get("AttackPower"), 1150.0, "single stack attack power after re-entry");
    check(scheduler.activeBuffs(actorSerial, nowMs).size() == 1, "scheduler must have 1 buff after re-entry");
  }

  private static void testSameMutexGroupMultiIdEviction() {
    L024ExplorationBuffPolicy policy = L024ExplorationBuffPolicy.defaultPolicy();
    L024ExplorationEffectGuard_PR1064 guard = new L024ExplorationEffectGuard_PR1064();
    long charId = 3003L;
    int actorSerial = 5003;
    guard.grantUnlock(charId, "L024_Explore_GaleStep_T1");
    guard.grantUnlock(charId, "L024_Explore_GaleStep_T2");

    L024ExplorationBuffGate gate = new L024ExplorationBuffGate(policy, guard);
    CombatModifiers modifiers = new CombatModifiers();
    BuffTickScheduler scheduler = new BuffTickScheduler(null, null);
    String scope = "char:" + charId + ":stage:1";
    long t = 3_000_000L;

    for (int i = 0; i < 5; i++) {
      long ts = t + i;
      GateDecision d = gate.applyDual(
          new ActivationRequest(scope, charId, actorSerial, actorSerial, "L024_Explore_GaleStep_T1", ts),
          modifiers, scheduler, TimeUnit.MILLISECONDS.toNanos(ts), TimeUnit.NANOSECONDS);
      check(d.allowed(), "T1 activation should succeed");
    }
    check(scheduler.activeBuffs(actorSerial, t + 10).size() == 1, "T1 active before switch");
    check(scheduler.activeBuffs(actorSerial, t + 10).get(0).stacks() == 3, "T1 at maxStacks=3");

    long switchMs = t + 20;
    GateDecision switchToT2 = gate.applyDual(
        new ActivationRequest(scope, charId, actorSerial, actorSerial, "L024_Explore_GaleStep_T2", switchMs),
        modifiers, scheduler, TimeUnit.MILLISECONDS.toNanos(switchMs), TimeUnit.NANOSECONDS);
    check(switchToT2.allowed(), "T2 switch must succeed");
    check("L024_Explore_GaleStep_T1".equals(switchToT2.evictedEffectId()), "T1 must be evicted");
    check(switchToT2.appliedStacks() == 1, "T2 starts at 1 stack");

    List<BuffTickScheduler.BuffSnapshot> afterSwitch = scheduler.activeBuffs(actorSerial, switchMs);
    check(afterSwitch.size() == 1, "only 1 buff allowed in mutex group after switch");
    check("L024_Explore_GaleStep_T2".equals(afterSwitch.get(0).buffId()), "T2 must replace T1");

    for (int i = 0; i < 100; i++) {
      String id = (i % 2 == 0) ? "L024_Explore_GaleStep_T1" : "L024_Explore_GaleStep_T2";
      long ts = t + 30 + i;
      GateDecision d = gate.applyDual(
          new ActivationRequest(scope, charId, actorSerial, actorSerial, id, ts),
          modifiers, scheduler, TimeUnit.MILLISECONDS.toNanos(ts), TimeUnit.NANOSECONDS);
      check(d.allowed(), "alternating same-group id must succeed");
    }
    long finalNow = t + 200;
    check(gate.activeSlotCount(scope, finalNow) == 1, "only 1 mutex slot after alternating");
    List<BuffTickScheduler.BuffSnapshot> finalBuffs = scheduler.activeBuffs(actorSerial, finalNow);
    check(finalBuffs.size() == 1, "only 1 active buff in scheduler after alternating");
    check("L024_Explore_GaleStep_T2".equals(finalBuffs.get(0).buffId()), "last applied T2 is active");

    Map<String, Double> modStats = modifiers.apply(Map.of("AttackSpeed", 1.0), TimeUnit.MILLISECONDS.toNanos(finalNow));
    checkApprox(modStats.get("AttackSpeed"), 1.075, "CombatModifiers reflects single T2 stack only");
  }

  private static void testBossAndUnknownIdBlocked100Percent() {
    L024ExplorationBuffPolicy policy = L024ExplorationBuffPolicy.defaultPolicy();
    L024ExplorationEffectGuard_PR1064 guard = new L024ExplorationEffectGuard_PR1064();
    L024ExplorationBuffGate gate = new L024ExplorationBuffGate(policy, guard);
    CombatModifiers modifiers = new CombatModifiers();
    BuffTickScheduler scheduler = new BuffTickScheduler(null, null);

    List<String> bossIds = List.of(
        "Boss_Enrage_Berserk",
        "Boss_ArmorBreak_Aura",
        "WorldBoss_Apex_Frenzy",
        "RaidBoss_Annihilation_Overdrive",
        "boss_custom_forged_999");
    long nowMs = 4_000_000L;
    long nowNanos = TimeUnit.MILLISECONDS.toNanos(nowMs);
    for (String bossId : bossIds) {
      GateDecision d = gate.applyDual(
          new ActivationRequest("char:4004", 4004L, 5004, 5004, bossId, nowMs),
          modifiers, scheduler, nowNanos, TimeUnit.NANOSECONDS);
      check(!d.allowed(), "boss id must be blocked: " + bossId);
      check(d.rejectReason() == RejectReason.BOSS_ONLY_EFFECT, "reason must be BOSS_ONLY_EFFECT");
    }

    List<String> unknownIds = List.of("Cheat_InfiniteSpeed", "Admin_GodMode", "   ", "");
    for (String unknown : unknownIds) {
      GateDecision d = gate.applyDual(
          new ActivationRequest("char:4004", 4004L, 5004, 5004, unknown, nowMs),
          modifiers, scheduler, nowNanos, TimeUnit.NANOSECONDS);
      check(!d.allowed(), "non-whitelisted id must be blocked: " + unknown);
      check(d.rejectReason() == RejectReason.NOT_WHITELISTED
          || d.rejectReason() == RejectReason.INVALID_REQUEST, "must reject non-whitelisted/blank");
    }

    Map<String, Double> base = Map.of("AttackSpeed", 1.0, "AttackPower", 500.0);
    check(modifiers.apply(base, nowNanos).equals(base), "blocked ids must produce zero CombatModifiers delta");
    check(scheduler.activeBuffs(5004, nowMs).isEmpty(), "blocked ids must produce zero scheduler buffs");
    check(scheduler.activeStatDeltas(5004, nowMs).isEmpty(), "blocked ids must produce zero scheduler deltas");
  }

  private static void testExplorationUnlockGuardAndSqliteSync() throws Exception {
    L024ExplorationBuffPolicy policy = L024ExplorationBuffPolicy.defaultPolicy();
    L024ExplorationEffectGuard_PR1064 guard = new L024ExplorationEffectGuard_PR1064();
    L024ExplorationBuffGate gate = new L024ExplorationBuffGate(policy, guard);
    CombatModifiers modifiers = new CombatModifiers();
    BuffTickScheduler scheduler = new BuffTickScheduler(null, null);

    long charId = 5005L;
    int actorSerial = 6005;
    long nowMs = 5_000_000L;
    long nowNanos = TimeUnit.MILLISECONDS.toNanos(nowMs);

    GateDecision locked = gate.applyDual(
        new ActivationRequest("char:" + charId, charId, actorSerial, actorSerial,
            "L024_Explore_GaleStep_T1", nowMs),
        modifiers, scheduler, nowNanos, TimeUnit.NANOSECONDS);
    check(!locked.allowed() && locked.rejectReason() == RejectReason.EXPLORATION_LOCKED,
        "locked exploration effect must be rejected with EXPLORATION_LOCKED");

    GateDecision speedrun = gate.applyDual(
        new ActivationRequest("char:" + charId, charId, actorSerial, actorSerial,
            "L024_Speedrun_ApexFocus", nowMs),
        modifiers, scheduler, nowNanos, TimeUnit.NANOSECONDS);
    check(speedrun.allowed(), "speedrun hidden affix should activate without exploration unlock");

    Path tmpDir = Files.createTempDirectory("l024-unlock-sync-");
    try {
      ExplorationEffectCatalogService catalog = ExplorationEffectCatalogService.scan(tmpDir);
      try (Connection conn = DriverManager.getConnection("jdbc:sqlite::memory:")) {
        catalog.ensureUnlockSchema(conn);
        catalog.recordUnlockProgress(conn, charId, "L024_Explore_GaleStep_T1", 1, 1, nowMs);
        catalog.recordUnlockProgress(conn, charId, "L024_Explore_GaleStep_T2", 1, 2, nowMs);
        int synced = guard.syncFromCatalog(conn, charId, catalog);
        check(synced == 1, "only fully unlocked entries should sync");
      }
    } finally {
      Files.deleteIfExists(tmpDir);
    }

    GateDecision unlocked = gate.applyDual(
        new ActivationRequest("char:" + charId, charId, actorSerial, actorSerial,
            "L024_Explore_GaleStep_T1", nowMs + 10),
        modifiers, scheduler, TimeUnit.MILLISECONDS.toNanos(nowMs + 10), TimeUnit.NANOSECONDS);
    check(unlocked.allowed(), "synced unlocked exploration effect must be allowed");

    GateDecision stillLocked = gate.applyDual(
        new ActivationRequest("char:" + charId, charId, actorSerial, actorSerial,
            "L024_Explore_GaleStep_T2", nowMs + 20),
        modifiers, scheduler, TimeUnit.MILLISECONDS.toNanos(nowMs + 20), TimeUnit.NANOSECONDS);
    check(!stillLocked.allowed() && stillLocked.rejectReason() == RejectReason.EXPLORATION_LOCKED,
        "partially progressed entry must remain locked");
  }

  private static void testPostExpiryReactivationResetsStacks() {
    L024ExplorationBuffPolicy policy = L024ExplorationBuffPolicy.defaultPolicy();
    L024ExplorationEffectGuard_PR1064 guard = new L024ExplorationEffectGuard_PR1064();
    long charId = 6006L;
    int actorSerial = 6006;
    guard.grantUnlock(charId, "L024_Explore_GaleStep_T1");

    L024ExplorationBuffGate gate = new L024ExplorationBuffGate(policy, guard);
    CombatModifiers modifiers = new CombatModifiers();
    BuffTickScheduler scheduler = new BuffTickScheduler(null, null);
    String scope = "char:" + charId;
    long startMs = 6_000_000L;

    for (int i = 0; i < 3; i++) {
      long ts = startMs + i;
      gate.applyDual(
          new ActivationRequest(scope, charId, actorSerial, actorSerial,
              "L024_Explore_GaleStep_T1", ts),
          modifiers, scheduler, TimeUnit.MILLISECONDS.toNanos(ts), TimeUnit.NANOSECONDS);
    }
    check(gate.activeSlot(scope, "exploration.haste", startMs + 100).orElseThrow().stacks() == 3,
        "must have 3 stacks before expiry");

    long afterExpiryMs = startMs + 35_000L;
    long afterExpiryNanos = TimeUnit.MILLISECONDS.toNanos(afterExpiryMs);
    check(gate.activeSlot(scope, "exploration.haste", afterExpiryMs).isEmpty(),
        "slot must be empty after expiry");
    check(gate.trackedActorCount() == 0 && gate.trackedScopeCount() == 0,
        "lazy expiry must reclaim empty actor/scope state");
    check(modifiers.apply(Map.of("AttackSpeed", 1.0), afterExpiryNanos).get("AttackSpeed") == 1.0,
        "expired CombatModifiers must contribute 0");
    check(scheduler.activeBuffs(actorSerial, afterExpiryMs).isEmpty(),
        "expired scheduler buffs must be empty");

    long reactMs = afterExpiryMs + 10;
    long reactNanos = TimeUnit.MILLISECONDS.toNanos(reactMs);
    GateDecision reactivated = gate.applyDual(
        new ActivationRequest(scope, charId, actorSerial, actorSerial,
            "L024_Explore_GaleStep_T1", reactMs),
        modifiers, scheduler, reactNanos, TimeUnit.NANOSECONDS);
    check(reactivated.allowed(), "post-expiry reactivation must succeed");
    check(reactivated.appliedStacks() == 1, "post-expiry reactivation must start at 1 stack");
    check(scheduler.activeBuffs(actorSerial, reactMs).get(0).stacks() == 1,
        "scheduler stacks must be 1 after post-expiry reactivation");
    checkApprox(
        modifiers.apply(Map.of("AttackSpeed", 1.0), reactNanos).get("AttackSpeed"),
        1.04,
        "CombatModifiers must reflect 1 stack after reactivation");
  }

  private static void testStatCapClampingWhenRuleExceedsGlobalCap() {
    L024ExplorationBuffPolicy.BuffRule greedyRule = new L024ExplorationBuffPolicy.BuffRule(
        "L024_Custom_Overcap", "custom.group", false, "", "L024_TEST", 4, 10_000L,
        Map.of("AttackSpeed", 0.20), Map.of("AttackSpeed", 0.50), true);
    L024ExplorationBuffPolicy customPolicy = L024ExplorationBuffPolicy.of(
        List.of(greedyRule), Set.of(), Map.of("AttackSpeed", 0.12));
    L024ExplorationBuffGate gate =
        new L024ExplorationBuffGate(customPolicy, new L024ExplorationEffectGuard_PR1064());
    CombatModifiers modifiers = new CombatModifiers();
    BuffTickScheduler scheduler = new BuffTickScheduler(null, null);

    long nowMs = 7_000_000L;
    for (int i = 0; i < 10; i++) {
      gate.applyDual(
          new ActivationRequest("char:7007", 7007L, 7007, 7007, "L024_Custom_Overcap", nowMs + i),
          modifiers, scheduler, nowMs + i, TimeUnit.MILLISECONDS);
    }
    checkApprox(modifiers.apply(Map.of("AttackSpeed", 1.0), nowMs + 20).get("AttackSpeed"),
        1.12, "global stat cap must clamp CombatModifiers delta");
    checkApprox(scheduler.activeStatDeltas(7007, nowMs + 20).get("AttackSpeed"),
        0.12, "global stat cap must clamp BuffTickScheduler delta at maxStacks");
  }

  private static void testConcurrentMutexGroupRaceSingleSlot() throws Exception {
    L024ExplorationBuffPolicy policy = L024ExplorationBuffPolicy.defaultPolicy();
    L024ExplorationEffectGuard_PR1064 guard = new L024ExplorationEffectGuard_PR1064();
    long charId = 8008L;
    int actorSerial = 8008;
    guard.grantUnlock(charId, "L024_Explore_GaleStep_T1");
    guard.grantUnlock(charId, "L024_Explore_GaleStep_T2");

    L024ExplorationBuffGate gate = new L024ExplorationBuffGate(policy, guard);
    CombatModifiers modifiers = new CombatModifiers();
    BuffTickScheduler scheduler = new BuffTickScheduler(null, null);
    String scope = "char:" + charId + ":concurrent";

    int threads = 16;
    int iterations = 100;
    CountDownLatch ready = new CountDownLatch(threads);
    CountDownLatch start = new CountDownLatch(1);
    ExecutorService pool = Executors.newFixedThreadPool(threads);
    List<Future<?>> futures = new ArrayList<>();
    long baseMs = 8_000_000L;

    try {
      for (int t = 0; t < threads; t++) {
        final int worker = t;
        futures.add(pool.submit(() -> {
          ready.countDown();
          try {
            start.await();
          } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException("interrupted", interrupted);
          }
          for (int i = 0; i < iterations; i++) {
            String effectId = ((worker + i) % 2 == 0)
                ? "L024_Explore_GaleStep_T1"
                : "L024_Explore_GaleStep_T2";
            long ts = baseMs + i;
            GateDecision d = gate.applyDual(
                new ActivationRequest(scope, charId, actorSerial, actorSerial, effectId, ts),
                modifiers, scheduler, TimeUnit.MILLISECONDS.toNanos(ts), TimeUnit.NANOSECONDS);
            check(d.allowed(), "concurrent valid activation must succeed");
          }
        }));
      }
      ready.await(5, TimeUnit.SECONDS);
      start.countDown();
      for (Future<?> f : futures) {
        f.get(15, TimeUnit.SECONDS);
      }
    } finally {
      pool.shutdownNow();
    }

    long checkMs = baseMs + iterations + 50;
    long checkNanos = TimeUnit.MILLISECONDS.toNanos(checkMs);
    check(gate.activeSlotCount(scope, checkMs) == 1,
        "concurrent race must leave strictly 1 active slot in mutex group");
    List<BuffTickScheduler.BuffSnapshot> active = scheduler.activeBuffs(actorSerial, checkMs);
    check(active.size() == 1,
        "concurrent race must leave strictly 1 active buff in BuffTickScheduler");
    double finalSpeed = modifiers.apply(Map.of("AttackSpeed", 1.0), checkNanos).get("AttackSpeed");
    check(finalSpeed <= 1.15 + EPS, "concurrent final AttackSpeed must not exceed cap 1.15");
    double schedSpeed = scheduler.activeStatDeltas(actorSerial, checkMs).getOrDefault("AttackSpeed", 0.0);
    check(schedSpeed <= 0.15 + EPS, "concurrent scheduler AttackSpeed must not exceed cap 0.15");
  }

  /**
   * Acceptance Criterion 2: Real SpecialTimeAttackCatalog.Rule.buffs() and
   * L024SafeExplorationCatalogScanner.ScanCatalog entries pass 100% when whitelisted & unlocked,
   * while locked entries return EXPLORATION_LOCKED and Boss/non-player effects are blocked 100%.
   */
  private static void testRealCatalogWhitelistAndNonPlayerBlocking() throws Exception {
    Path tmpRoot = Files.createTempDirectory("l024-real-catalog-");
    try {
      Path commonDir = tmpRoot.resolve("AppleMain/Effect/Common");
      Path playerDir = tmpRoot.resolve("AppleMain/Effect/Player");
      Path bossDir = tmpRoot.resolve("AppleMain/Effect/Boss");
      Path monsterDir = tmpRoot.resolve("AppleMain/Effect/Monster");
      Files.createDirectories(commonDir);
      Files.createDirectories(playerDir);
      Files.createDirectories(bossDir);
      Files.createDirectories(monsterDir);

      Files.writeString(commonDir.resolve("Zenith_SafeFallback_Aura.effectInfo"), "<effect/>");
      Files.writeString(playerDir.resolve("Hero_Wind_Aura.effectInfo"), "<effect/>");
      Files.writeString(bossDir.resolve("Boss_Enrage_Aura.effectInfo"), "<effect/>");
      Files.writeString(monsterDir.resolve("Mon_Poison_Cloud.effectInfo"), "<effect/>");

      L024SafeExplorationCatalogScanner.ScanCatalog scanCatalog =
          L024SafeExplorationCatalogScanner.scan(tmpRoot);
      check(scanCatalog.rejectedNonPlayerEffects() == 2,
          "scanner must reject boss and monster effects");

      Map<String, Rule> taRules = new LinkedHashMap<>();
      taRules.put(
          "TA_REAL_01",
          new Rule(
              "TA_REAL_01", "Speedrun Real", "Clear fast", "speedrun.real_group", List.of(),
              new Condition(Mission.CLEAR_STAGE, List.of("STG_01"), List.of("MASTER"), 0, 1, 1, 1, 70),
              List.of(
                  new Award("Buff_Real_Speedrun_Focus", 2),
                  new Award("Boss_Illegal_Injected_Buff", 1)),
              List.of()));

      Map<String, Map<String, Double>> statDeltas = new LinkedHashMap<>();
      statDeltas.put("Buff_Real_Speedrun_Focus", Map.of("CriticalDamageRatePlusToMonster", 0.15, "AttackSpeed", 0.05));
      statDeltas.put(L024EffectPathPolicy.FALLBACK_EFFECT, Map.of("AttackSpeed", 0.06, "MoveSpeed", 0.05));
      statDeltas.put("Effect/Player/Hero_Wind_Aura.effectInfo", Map.of("AttackSpeed", 0.075));

      // Control check: defaultPolicy rejects real catalog effect with NOT_WHITELISTED.
      L024ExplorationEffectGuard_PR1064 guard = new L024ExplorationEffectGuard_PR1064();
      long charId = 9001L;
      int actorSerial = 9001;
      guard.grantUnlock(charId, L024EffectPathPolicy.FALLBACK_EFFECT);
      L024ExplorationBuffGate defaultGate =
          new L024ExplorationBuffGate(L024ExplorationBuffPolicy.defaultPolicy(), guard);
      long nowMs = 9_000_000L;
      long nowNanos = TimeUnit.MILLISECONDS.toNanos(nowMs);
      GateDecision defaultReject = defaultGate.applyDual(
          new ActivationRequest("room:ctrl", charId, actorSerial, actorSerial,
              L024EffectPathPolicy.FALLBACK_EFFECT, nowMs),
          new CombatModifiers(), new BuffTickScheduler(null, null), nowNanos, TimeUnit.NANOSECONDS);
      check(!defaultReject.allowed() && defaultReject.rejectReason() == RejectReason.NOT_WHITELISTED,
          "defaultPolicy must reject real catalog effect as NOT_WHITELISTED");

      // Real catalog policy via fromCatalogs(...):
      L024ExplorationBuffPolicy realPolicy = L024ExplorationBuffPolicy.fromCatalogs(
          taRules, scanCatalog, statDeltas, L024ExplorationBuffPolicy.DEFAULT_GLOBAL_STAT_CAPS);
      L024ExplorationBuffGate realGate = new L024ExplorationBuffGate(realPolicy, guard);
      CombatModifiers modifiers = new CombatModifiers();
      BuffTickScheduler scheduler = new BuffTickScheduler(null, null);

      // 1. Real Rule.buffs() entry passes 100%.
      GateDecision taAllowed = realGate.applyDual(
          new ActivationRequest("room:real", charId, actorSerial, actorSerial,
              "Buff_Real_Speedrun_Focus", nowMs),
          modifiers, scheduler, nowNanos, TimeUnit.NANOSECONDS);
      check(taAllowed.allowed(), "real SpecialTimeAttack Rule.buffs() must be allowed");

      // 2. Unlocked real exploration effect (mixed-case FALLBACK_EFFECT) passes 100%.
      GateDecision fallbackAllowed = realGate.applyDual(
          new ActivationRequest("room:real", charId, actorSerial, actorSerial,
              L024EffectPathPolicy.FALLBACK_EFFECT, nowMs + 10),
          modifiers, scheduler, TimeUnit.MILLISECONDS.toNanos(nowMs + 10), TimeUnit.NANOSECONDS);
      check(fallbackAllowed.allowed(), "unlocked real fallback effect must be allowed");

      // 3. Locked real player exploration effect is rejected with EXPLORATION_LOCKED.
      GateDecision heroLocked = realGate.applyDual(
          new ActivationRequest("room:real", charId, actorSerial, actorSerial,
              "Effect/Player/Hero_Wind_Aura.effectInfo", nowMs + 20),
          modifiers, scheduler, TimeUnit.MILLISECONDS.toNanos(nowMs + 20), TimeUnit.NANOSECONDS);
      check(!heroLocked.allowed() && heroLocked.rejectReason() == RejectReason.EXPLORATION_LOCKED,
          "locked real player effect must return EXPLORATION_LOCKED");

      // Unlock and retry -> allowed.
      guard.grantUnlock(charId, "effect/player/hero_wind_aura.effectinfo");
      GateDecision heroUnlocked = realGate.applyDual(
          new ActivationRequest("room:real", charId, actorSerial, actorSerial,
              "Effect/Player/Hero_Wind_Aura.effectInfo", nowMs + 30),
          modifiers, scheduler, TimeUnit.MILLISECONDS.toNanos(nowMs + 30), TimeUnit.NANOSECONDS);
      check(heroUnlocked.allowed(), "unlocked real player effect must be allowed");

      // 4. Boss & monster entries are blocked 100% (even if injected into Rule.buffs()).
      GateDecision bossRuleBlocked = realGate.applyDual(
          new ActivationRequest("room:real", charId, actorSerial, actorSerial,
              "Boss_Illegal_Injected_Buff", nowMs + 40),
          modifiers, scheduler, TimeUnit.MILLISECONDS.toNanos(nowMs + 40), TimeUnit.NANOSECONDS);
      check(!bossRuleBlocked.allowed() && bossRuleBlocked.rejectReason() == RejectReason.BOSS_ONLY_EFFECT,
          "boss buff in Rule.buffs() must be filtered and blocked");

      GateDecision bossFileBlocked = realGate.applyDual(
          new ActivationRequest("room:real", charId, actorSerial, actorSerial,
              "Effect/Boss/Boss_Enrage_Aura.effectInfo", nowMs + 50),
          modifiers, scheduler, TimeUnit.MILLISECONDS.toNanos(nowMs + 50), TimeUnit.NANOSECONDS);
      check(!bossFileBlocked.allowed() && bossFileBlocked.rejectReason() == RejectReason.BOSS_ONLY_EFFECT,
          "boss effect path must be blocked with BOSS_ONLY_EFFECT");

      GateDecision monsterFileBlocked = realGate.applyDual(
          new ActivationRequest("room:real", charId, actorSerial, actorSerial,
              "Effect/Monster/Mon_Poison_Cloud.effectInfo", nowMs + 60),
          modifiers, scheduler, TimeUnit.MILLISECONDS.toNanos(nowMs + 60), TimeUnit.NANOSECONDS);
      check(!monsterFileBlocked.allowed(), "monster effect path must be blocked");
    } finally {
      deleteDirectoryRecursively(tmpRoot);
    }
  }

  /**
   * Acceptance Criterion 3: Cross-mutex-group stacking in both orders and cross-scope attack
   * on the same actorSerial must strictly satisfy sum(AttackSpeed) <= 0.15 on both engines.
   */
  private static void testCrossMutexGroupGlobalStatCapAndCrossScopeAttack() {
    L024ExplorationBuffPolicy policy = L024ExplorationBuffPolicy.defaultPolicy();
    L024ExplorationEffectGuard_PR1064 guard = new L024ExplorationEffectGuard_PR1064();
    long charId = 9101L;
    int actorA = 9101;
    int actorB = 9102;
    guard.grantUnlock(charId, "L024_Explore_GaleStep_T2");

    // Order A: exploration.haste full stacks (AttackSpeed=0.15), then speedrun.hidden_affix (AttackSpeed=0.05/stack).
    L024ExplorationBuffGate gateA = new L024ExplorationBuffGate(policy, guard);
    CombatModifiers modA = new CombatModifiers();
    BuffTickScheduler schedA = new BuffTickScheduler(null, null);
    long t = 10_000_000L;
    String scopeA = "char:9101:room:1";

    for (int i = 0; i < 2; i++) {
      long ts = t + i;
      GateDecision d = gateA.applyDual(
          new ActivationRequest(scopeA, charId, actorA, actorA, "L024_Explore_GaleStep_T2", ts),
          modA, schedA, TimeUnit.MILLISECONDS.toNanos(ts), TimeUnit.NANOSECONDS);
      check(d.allowed(), "Order A haste activation must succeed");
    }
    for (int i = 0; i < 2; i++) {
      long ts = t + 10 + i;
      GateDecision d = gateA.applyDual(
          new ActivationRequest(scopeA, charId, actorA, actorA, "L024_Speedrun_ApexFocus", ts),
          modA, schedA, TimeUnit.MILLISECONDS.toNanos(ts), TimeUnit.NANOSECONDS);
      check(d.allowed(), "Order A speedrun activation must succeed");
    }
    long checkMsA = t + 20;
    long checkNanosA = TimeUnit.MILLISECONDS.toNanos(checkMsA);
    double modSpeedA = modA.apply(Map.of("AttackSpeed", 1.0, "CriticalDamageRatePlusToMonster", 0.0), checkNanosA)
        .get("AttackSpeed") - 1.0;
    double schedSpeedA = schedA.activeStatDeltas(actorA, checkMsA).getOrDefault("AttackSpeed", 0.0);
    double modCritA = modA.apply(Map.of("CriticalDamageRatePlusToMonster", 0.0), checkNanosA)
        .get("CriticalDamageRatePlusToMonster");
    double schedCritA = schedA.activeStatDeltas(actorA, checkMsA).getOrDefault("CriticalDamageRatePlusToMonster", 0.0);
    check(modSpeedA <= 0.15 + EPS, "Order A CombatModifiers AttackSpeed must be <= 0.15, got " + modSpeedA);
    check(schedSpeedA <= 0.15 + EPS, "Order A BuffTickScheduler AttackSpeed must be <= 0.15, got " + schedSpeedA);
    checkApprox(modSpeedA, 0.15, "Order A CombatModifiers AttackSpeed exact cap");
    checkApprox(schedSpeedA, 0.15, "Order A BuffTickScheduler AttackSpeed exact cap");
    checkApprox(modCritA, 0.30, "Order A CombatModifiers CriticalDamageRatePlusToMonster unaffected <= 0.35");
    checkApprox(schedCritA, 0.30, "Order A BuffTickScheduler CriticalDamageRatePlusToMonster unaffected <= 0.35");

    // Order B (reverse): speedrun.hidden_affix first (2 stacks -> AttackSpeed=0.10), then exploration.haste max stacks.
    L024ExplorationBuffGate gateB = new L024ExplorationBuffGate(policy, guard);
    CombatModifiers modB = new CombatModifiers();
    BuffTickScheduler schedB = new BuffTickScheduler(null, null);
    String scopeB = "char:9101:room:2";

    for (int i = 0; i < 2; i++) {
      long ts = t + i;
      GateDecision d = gateB.applyDual(
          new ActivationRequest(scopeB, charId, actorB, actorB, "L024_Speedrun_ApexFocus", ts),
          modB, schedB, TimeUnit.MILLISECONDS.toNanos(ts), TimeUnit.NANOSECONDS);
      check(d.allowed(), "Order B speedrun activation must succeed");
    }
    for (int i = 0; i < 2; i++) {
      long ts = t + 10 + i;
      GateDecision d = gateB.applyDual(
          new ActivationRequest(scopeB, charId, actorB, actorB, "L024_Explore_GaleStep_T2", ts),
          modB, schedB, TimeUnit.MILLISECONDS.toNanos(ts), TimeUnit.NANOSECONDS);
      check(d.allowed(), "Order B haste activation must succeed");
    }
    long checkMsB = t + 20;
    long checkNanosB = TimeUnit.MILLISECONDS.toNanos(checkMsB);
    double modSpeedB = modB.apply(Map.of("AttackSpeed", 1.0), checkNanosB).get("AttackSpeed") - 1.0;
    double schedSpeedB = schedB.activeStatDeltas(actorB, checkMsB).getOrDefault("AttackSpeed", 0.0);
    check(modSpeedB <= 0.15 + EPS, "Order B CombatModifiers AttackSpeed must be <= 0.15, got " + modSpeedB);
    check(schedSpeedB <= 0.15 + EPS, "Order B BuffTickScheduler AttackSpeed must be <= 0.15, got " + schedSpeedB);
    checkApprox(modSpeedB, 0.15, "Order B CombatModifiers AttackSpeed exact cap");
    checkApprox(schedSpeedB, 0.15, "Order B BuffTickScheduler AttackSpeed exact cap");

    // Cross-scope attack: same actorSerial sending different scopeKeys cannot bypass cap.
    long attackMs = t + 30;
    long attackNanos = TimeUnit.MILLISECONDS.toNanos(attackMs);
    GateDecision crossScope = gateB.applyDual(
        new ActivationRequest("char:9101:forged_scope", charId, actorB, actorB,
            "L024_Explore_GaleStep_T2", attackMs),
        modB, schedB, attackNanos, TimeUnit.NANOSECONDS);
    check(crossScope.allowed(), "cross-scope request cleans old scope and applies new slot");
    double modSpeedCross = modB.apply(Map.of("AttackSpeed", 1.0), attackNanos).get("AttackSpeed") - 1.0;
    double schedSpeedCross = schedB.activeStatDeltas(actorB, attackMs).getOrDefault("AttackSpeed", 0.0);
    check(modSpeedCross <= 0.15 + EPS, "cross-scope CombatModifiers AttackSpeed <= 0.15");
    check(schedSpeedCross <= 0.15 + EPS, "cross-scope BuffTickScheduler AttackSpeed <= 0.15");
    check(gateB.activeSlotCount(scopeB, attackMs) == 0, "old scope must be cleaned on scope switch");
  }

  /**
   * Acceptance Criterion 5 (parts 1 & 2): evictScope cleans CombatModifiers without touching
   * other systems ("tower:floor1"), clears BuffTickScheduler, and leaves 0 tracked actors/scopes
   * after 10,000 enter/leave cycles.
   */
  private static void testEvictScopeCleansCombatModifiersPreservesOtherSystemsAndZeroLeaks() {
    L024ExplorationBuffPolicy policy = L024ExplorationBuffPolicy.defaultPolicy();
    L024ExplorationEffectGuard_PR1064 guard = new L024ExplorationEffectGuard_PR1064();
    L024ExplorationBuffGate gate = new L024ExplorationBuffGate(policy, guard);
    CombatModifiers modifiers = new CombatModifiers();
    BuffTickScheduler scheduler = new BuffTickScheduler(null, null);

    long nowMs = 11_000_000L;
    long nowNanos = System.nanoTime();
    // Pre-seed non-L024 source in CombatModifiers.
    modifiers.put("tower:floor1", Map.of("AttackPower", 250.0), nowNanos + TimeUnit.MINUTES.toNanos(10), nowNanos);

    long charId = 9201L;
    int actorSerial = 9201;
    String scope = "char:9201:room:tower1";
    GateDecision applied = gate.applyDual(
        new ActivationRequest(scope, charId, actorSerial, actorSerial, "L024_Speedrun_RelicSurge", nowMs),
        modifiers, scheduler, nowNanos, TimeUnit.NANOSECONDS);
    check(applied.allowed(), "speedrun buff must activate");

    Map<String, Double> during = modifiers.apply(
        Map.of("AttackPower", 1000.0, "CriticalDamageRatePlusToMonster", 0.0), nowNanos);
    checkApprox(during.get("AttackPower"), 1750.0, "during buff: tower + L024 AttackPower");
    checkApprox(during.get("CriticalDamageRatePlusToMonster"), 0.35, "during buff: L024 crit delta");

    int evicted = gate.evictScope(scope, actorSerial, modifiers, scheduler, nowMs + 100, nowNanos + 1_000L, TimeUnit.NANOSECONDS);
    check(evicted == 1, "evictScope must report 1 evicted slot");
    check(scheduler.activeBuffs(actorSerial, nowMs + 100).isEmpty(), "scheduler must be empty after evictScope");
    Map<String, Double> after = modifiers.apply(
        Map.of("AttackPower", 1000.0, "CriticalDamageRatePlusToMonster", 0.0), nowNanos + 1_000L);
    checkApprox(after.get("AttackPower"), 1250.0, "after evictScope: tower:floor1 preserved, L024 removed");
    checkApprox(after.get("CriticalDamageRatePlusToMonster"), 0.0, "after evictScope: L024 crit strictly 0");
    check(gate.trackedActorCount() == 0 && gate.trackedScopeCount() == 0,
        "after evictScope: actorStates and scopeActors must be empty");

    // 10,000 enter/leave cycles with distinct scopeKey & actorSerial -> zero leak.
    CombatModifiers loopMods = new CombatModifiers();
    BuffTickScheduler loopSched = new BuffTickScheduler(null, null);
    for (int i = 0; i < 10_000; i++) {
      int actor = 100_000 + i;
      String loopScope = "room:" + i + ":actor:" + actor;
      long ms = nowMs + i;
      long ns = nowNanos + i * 1_000_000L;
      GateDecision d = gate.applyDual(
          new ActivationRequest(loopScope, actor, actor, actor, "L024_Speedrun_ApexFocus", ms),
          loopMods, loopSched, ns, TimeUnit.NANOSECONDS);
      check(d.allowed(), "loop activation must succeed at i=" + i);
      int ev = gate.evictScope(loopScope, actor, loopMods, loopSched, ms + 1, ns + 1_000L, TimeUnit.NANOSECONDS);
      check(ev == 1, "loop evictScope must evict 1 slot at i=" + i);
    }
    check(gate.trackedActorCount() == 0,
        "after 10,000 cycles trackedActorCount must be 0, got " + gate.trackedActorCount());
    check(gate.trackedScopeCount() == 0,
        "after 10,000 cycles trackedScopeCount must be 0, got " + gate.trackedScopeCount());
  }

  /**
   * Acceptance Criterion 5 (part 3): Passing modifierNow near Long.MAX_VALUE with NANOSECONDS
   * must clamp expiry to Long.MAX_VALUE - 1 and use 4-arg put (permanent=false), never creating
   * a permanent buff.
   */
  private static void testNearMaxLongModifierNowNeverBecomesPermanent() {
    L024ExplorationBuffPolicy policy = L024ExplorationBuffPolicy.defaultPolicy();
    L024ExplorationEffectGuard_PR1064 guard = new L024ExplorationEffectGuard_PR1064();
    L024ExplorationBuffGate gate = new L024ExplorationBuffGate(policy, guard);
    CombatModifiers modifiers = new CombatModifiers();
    BuffTickScheduler scheduler = new BuffTickScheduler(null, null);

    long nearMaxNanos = Long.MAX_VALUE - 10L;
    long nowMs = 12_000_000L;
    GateDecision decision = gate.applyDual(
        new ActivationRequest("room:maxlong", 9301L, 9301, 9301, "L024_Speedrun_ApexFocus", nowMs),
        modifiers, scheduler, nearMaxNanos, TimeUnit.NANOSECONDS);
    check(decision.allowed(), "activation near Long.MAX_VALUE must succeed");

    // Active at nearMaxNanos.
    Map<String, Double> activeStats = modifiers.apply(Map.of("AttackSpeed", 1.0), nearMaxNanos);
    checkApprox(activeStats.get("AttackSpeed"), 1.05, "buff should be active at nearMaxNanos");

    // Must expire cleanly when clock reaches Long.MAX_VALUE - 1L (not permanent!).
    Map<String, Double> expiredStats = modifiers.apply(Map.of("AttackSpeed", 1.0), Long.MAX_VALUE - 1L);
    checkApprox(expiredStats.get("AttackSpeed"), 1.0,
        "buff must expire at Long.MAX_VALUE - 1L and never become permanent");
  }

  private static void deleteDirectoryRecursively(Path root) throws Exception {
    if (root == null || !Files.exists(root)) {
      return;
    }
    try (Stream<Path> walk = Files.walk(root)) {
      walk.sorted(Comparator.reverseOrder()).forEach(path -> {
        try {
          Files.deleteIfExists(path);
        } catch (Exception ignored) {
          // best-effort cleanup of temp test directory
        }
      });
    }
  }

  private static void check(boolean condition, String message) {
    if (!condition) {
      throw new AssertionError("L024 guard assertion failed: " + message);
    }
  }

  private static void checkApprox(double actual, double expected, String message) {
    if (Math.abs(actual - expected) > EPS) {
      throw new AssertionError(
          "L024 guard assertion failed (" + message + "): expected=" + expected + ", actual=" + actual);
    }
  }
}
