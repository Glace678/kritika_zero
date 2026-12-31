// 【模块职责】L024 探索 Buff 互斥组唯一槽与叠层上限闸门的确定性红队测试套件。
// 【上游入口与下游输出】独立 main 入口验证高频重发、切区重入、同组混发、Boss 词缀注入、过期重激活与并发安全。
// 【线程模型与不变量】所有时钟采用确定性手工时间戳；SQLite 解锁同步测试使用临时内存库，零外部副作用。
// 【修改后的验证入口】执行 python3 server-source/build.py 后编译并运行本类 main 方法。

package org.jfzr.expansion;

import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.PreparedStatement;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import org.jfzr.combat.BuffTickScheduler;
import org.jfzr.combat.CombatModifiers;
import org.jfzr.expansion.l024.L024ExplorationBuffGate_PR1064;
import org.jfzr.expansion.l024.L024ExplorationBuffGate_PR1064.ActivationRequest;
import org.jfzr.expansion.l024.L024ExplorationBuffGate_PR1064.GateDecision;
import org.jfzr.expansion.l024.L024ExplorationBuffGate_PR1064.RejectReason;
import org.jfzr.expansion.l024.L024ExplorationBuffPolicy;
import org.jfzr.expansion.l024.L024ExplorationEffectGuard;
import org.jfzr.feature.zenith.ExplorationEffectCatalogService;

/** Deterministic red-team tests for L024 exploration buff mutex gate. */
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
    testConcurrentUnlockGrantRevokeAndSyncNoLostUpdates();
    System.out.println("L024_EXPLORATION_BUFF_GUARD_TEST OK");
  }

  private static void testReplay999TimesHardCapAndZeroTrust() {
    L024ExplorationBuffPolicy policy = L024ExplorationBuffPolicy.defaultPolicy();
    L024ExplorationEffectGuard guard = L024ExplorationEffectGuard.createUnlockCacheOnly();
    long charId = 1001L;
    int actorSerial = 5001;
    guard.grantUnlock(charId, "L024_Explore_GaleStep_T1");

    L024ExplorationBuffGate_PR1064 gate = new L024ExplorationBuffGate_PR1064(policy, guard);
    CombatModifiers modifiers = new CombatModifiers();
    BuffTickScheduler scheduler = new BuffTickScheduler(null, null);

    long baseMs = 1_000_000L;
    GateDecision lastDecision = null;
    for (int i = 0; i < 999; i++) {
      long nowMs = baseMs + i * 10L;
      ActivationRequest req = new ActivationRequest(
          "char:" + charId + ":room:A", charId, actorSerial, actorSerial,
          "L024_Explore_GaleStep_T1", nowMs);
      // Forge extreme maxStacks, duration, deltas, and rotating source keys on separate paths.
      BuffTickScheduler.BuffSpec forgedSpec = new BuffTickScheduler.BuffSpec(
          "L024_Explore_GaleStep_T1", "CHEAT", 99, 999, 999_999_999L, 0L, 0.0, 0.0,
          Map.of("AttackSpeed", 50.0, "CriticalDamageRate", 999.0), true, false);
      GateDecision schedDec = gate.applyToBuffScheduler(req, forgedSpec, scheduler);
      check(schedDec.allowed(), "whitelisted unlocked buff must be allowed on scheduler");
      lastDecision = gate.applyToCombatModifiers(
          req, "forged-source-" + i, Map.of("AttackSpeed", 99.0), 999_999_999L, modifiers);
      check(lastDecision.allowed(), "whitelisted unlocked buff must be allowed on modifiers");
    }

    long checkMs = baseMs + 999 * 10L;
    check(gate.activeSlotCount("char:" + charId + ":room:A", checkMs) == 1,
        "slot count must remain strictly 1 after 999 replays");
    check(lastDecision != null && lastDecision.appliedStacks() == 3,
        "stacks must be clamped to authoritative maxStacks=3");
    check(lastDecision.canonicalSourceKey().equals("l024:mutex:exploration.haste"),
        "source key must be canonicalized");

    Map<String, Double> modStats = modifiers.apply(Map.of("AttackSpeed", 1.0, "MoveSpeed", 1.0), checkMs);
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
    L024ExplorationEffectGuard guard = new L024ExplorationEffectGuard();
    long charId = 2002L;
    int actorSerial = 5002;
    guard.grantUnlock(charId, "L024_Explore_KeenEdge_T1");

    L024ExplorationBuffGate_PR1064 gate = new L024ExplorationBuffGate_PR1064(policy, guard);
    CombatModifiers modifiers = new CombatModifiers();
    BuffTickScheduler scheduler = new BuffTickScheduler(null, null);

    long nowMs = 2_000_000L;
    for (int zone = 0; zone < 25; zone++) {
      // Simulate zone re-entry with scope eviction and immediate reactivation.
      String scope = "char:" + charId;
      gate.evictScope(scope, actorSerial, scheduler, nowMs);
      ActivationRequest req = new ActivationRequest(
          scope, charId, actorSerial, actorSerial, "L024_Explore_KeenEdge_T1", nowMs + 1);
      GateDecision decision = gate.applyDual(req, modifiers, scheduler);
      check(decision.allowed(), "re-entry activation must succeed");
      check(decision.appliedStacks() == 1, "after zone eviction stacks must restart at 1");
      nowMs += 100L;
    }

    Map<String, Double> modStats = modifiers.apply(Map.of("CriticalDamageRate", 1.5, "AttackPower", 1000.0), nowMs);
    checkApprox(modStats.get("CriticalDamageRate"), 1.58, "single stack crit dmg after re-entry");
    checkApprox(modStats.get("AttackPower"), 1150.0, "single stack attack power after re-entry");
    check(scheduler.activeBuffs(actorSerial, nowMs).size() == 1, "scheduler must have 1 buff after re-entry");
  }

  private static void testSameMutexGroupMultiIdEviction() {
    L024ExplorationBuffPolicy policy = L024ExplorationBuffPolicy.defaultPolicy();
    L024ExplorationEffectGuard guard = new L024ExplorationEffectGuard();
    long charId = 3003L;
    int actorSerial = 5003;
    guard.grantUnlock(charId, "L024_Explore_GaleStep_T1");
    guard.grantUnlock(charId, "L024_Explore_GaleStep_T2");

    L024ExplorationBuffGate_PR1064 gate = new L024ExplorationBuffGate_PR1064(policy, guard);
    CombatModifiers modifiers = new CombatModifiers();
    BuffTickScheduler scheduler = new BuffTickScheduler(null, null);
    String scope = "char:" + charId + ":stage:1";
    long t = 3_000_000L;

    // Stack T1 up to 3 stacks.
    for (int i = 0; i < 5; i++) {
      GateDecision d = gate.applyDual(
          new ActivationRequest(scope, charId, actorSerial, actorSerial, "L024_Explore_GaleStep_T1", t + i),
          modifiers, scheduler);
      check(d.allowed(), "T1 activation should succeed");
    }
    check(scheduler.activeBuffs(actorSerial, t + 10).size() == 1, "T1 active before switch");
    check(scheduler.activeBuffs(actorSerial, t + 10).get(0).stacks() == 3, "T1 at maxStacks=3");

    // Switch to T2 in the SAME mutexGroup ("exploration.haste").
    GateDecision switchToT2 = gate.applyDual(
        new ActivationRequest(scope, charId, actorSerial, actorSerial, "L024_Explore_GaleStep_T2", t + 20),
        modifiers, scheduler);
    check(switchToT2.allowed(), "T2 switch must succeed");
    check("L024_Explore_GaleStep_T1".equals(switchToT2.evictedEffectId()), "T1 must be evicted");
    check(switchToT2.appliedStacks() == 1, "T2 starts at 1 stack");

    List<BuffTickScheduler.BuffSnapshot> afterSwitch = scheduler.activeBuffs(actorSerial, t + 20);
    check(afterSwitch.size() == 1, "only 1 buff allowed in mutex group after switch");
    check("L024_Explore_GaleStep_T2".equals(afterSwitch.get(0).buffId()), "T2 must replace T1");

    // Alternate T1 and T2 100 times; must never accumulate > 1 slot.
    for (int i = 0; i < 100; i++) {
      String id = (i % 2 == 0) ? "L024_Explore_GaleStep_T1" : "L024_Explore_GaleStep_T2";
      GateDecision d = gate.applyDual(
          new ActivationRequest(scope, charId, actorSerial, actorSerial, id, t + 30 + i),
          modifiers, scheduler);
      check(d.allowed(), "alternating same-group id must succeed");
    }
    long finalNow = t + 200;
    check(gate.activeSlotCount(scope, finalNow) == 1, "only 1 mutex slot after alternating");
    List<BuffTickScheduler.BuffSnapshot> finalBuffs = scheduler.activeBuffs(actorSerial, finalNow);
    check(finalBuffs.size() == 1, "only 1 active buff in scheduler after alternating");
    check("L024_Explore_GaleStep_T2".equals(finalBuffs.get(0).buffId()), "last applied T2 is active");

    Map<String, Double> modStats = modifiers.apply(Map.of("AttackSpeed", 1.0), finalNow);
    checkApprox(modStats.get("AttackSpeed"), 1.075, "CombatModifiers reflects single T2 stack only");
  }

  private static void testBossAndUnknownIdBlocked100Percent() {
    L024ExplorationBuffPolicy policy = L024ExplorationBuffPolicy.defaultPolicy();
    L024ExplorationEffectGuard guard = new L024ExplorationEffectGuard();
    L024ExplorationBuffGate_PR1064 gate = new L024ExplorationBuffGate_PR1064(policy, guard);
    CombatModifiers modifiers = new CombatModifiers();
    BuffTickScheduler scheduler = new BuffTickScheduler(null, null);

    List<String> bossIds = List.of(
        "Boss_Enrage_Berserk",
        "Boss_ArmorBreak_Aura",
        "WorldBoss_Apex_Frenzy",
        "RaidBoss_Annihilation_Overdrive",
        "boss_custom_forged_999");
    long nowMs = 4_000_000L;
    for (String bossId : bossIds) {
      GateDecision d = gate.applyDual(
          new ActivationRequest("char:4004", 4004L, 5004, 5004, bossId, nowMs),
          modifiers, scheduler);
      check(!d.allowed(), "boss id must be blocked: " + bossId);
      check(d.rejectReason() == RejectReason.BOSS_ONLY_EFFECT, "reason must be BOSS_ONLY_EFFECT");
    }

    List<String> unknownIds = List.of("Cheat_InfiniteSpeed", "Admin_GodMode", "   ", "");
    for (String unknown : unknownIds) {
      GateDecision d = gate.applyDual(
          new ActivationRequest("char:4004", 4004L, 5004, 5004, unknown, nowMs),
          modifiers, scheduler);
      check(!d.allowed(), "non-whitelisted id must be blocked: " + unknown);
      check(d.rejectReason() == RejectReason.NOT_WHITELISTED
          || d.rejectReason() == RejectReason.INVALID_REQUEST, "must reject non-whitelisted/blank");
    }

    Map<String, Double> base = Map.of("AttackSpeed", 1.0, "AttackPower", 500.0);
    check(modifiers.apply(base, nowMs).equals(base), "blocked ids must produce zero CombatModifiers delta");
    check(scheduler.activeBuffs(5004, nowMs).isEmpty(), "blocked ids must produce zero scheduler buffs");
    check(scheduler.activeStatDeltas(5004, nowMs).isEmpty(), "blocked ids must produce zero scheduler deltas");
  }

  private static void testExplorationUnlockGuardAndSqliteSync() throws Exception {
    L024ExplorationBuffPolicy policy = L024ExplorationBuffPolicy.defaultPolicy();
    L024ExplorationEffectGuard guard = new L024ExplorationEffectGuard();
    L024ExplorationBuffGate_PR1064 gate = new L024ExplorationBuffGate_PR1064(policy, guard);
    CombatModifiers modifiers = new CombatModifiers();
    BuffTickScheduler scheduler = new BuffTickScheduler(null, null);

    long charId = 5005L;
    int actorSerial = 6005;
    long nowMs = 5_000_000L;

    // Locked exploration effect must be rejected.
    GateDecision locked = gate.applyDual(
        new ActivationRequest("char:" + charId, charId, actorSerial, actorSerial,
            "L024_Explore_GaleStep_T1", nowMs),
        modifiers, scheduler);
    check(!locked.allowed() && locked.rejectReason() == RejectReason.EXPLORATION_LOCKED,
        "locked exploration effect must be rejected with EXPLORATION_LOCKED");

    // Non-exploration speedrun hidden affix does not require exploration unlock.
    GateDecision speedrun = gate.applyDual(
        new ActivationRequest("char:" + charId, charId, actorSerial, actorSerial,
            "L024_Speedrun_ApexFocus", nowMs),
        modifiers, scheduler);
    check(speedrun.allowed(), "speedrun hidden affix should activate without exploration unlock");

    // Verify real read-only sync from ExplorationEffectCatalogService SQLite table.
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
        modifiers, scheduler);
    check(unlocked.allowed(), "synced unlocked exploration effect must be allowed");

    GateDecision stillLocked = gate.applyDual(
        new ActivationRequest("char:" + charId, charId, actorSerial, actorSerial,
            "L024_Explore_GaleStep_T2", nowMs + 20),
        modifiers, scheduler);
    check(!stillLocked.allowed() && stillLocked.rejectReason() == RejectReason.EXPLORATION_LOCKED,
        "partially progressed entry must remain locked");
  }

  private static void testPostExpiryReactivationResetsStacks() {
    L024ExplorationBuffPolicy policy = L024ExplorationBuffPolicy.defaultPolicy();
    L024ExplorationEffectGuard guard = new L024ExplorationEffectGuard();
    long charId = 6006L;
    int actorSerial = 6006;
    guard.grantUnlock(charId, "L024_Explore_GaleStep_T1");

    L024ExplorationBuffGate_PR1064 gate = new L024ExplorationBuffGate_PR1064(policy, guard);
    CombatModifiers modifiers = new CombatModifiers();
    BuffTickScheduler scheduler = new BuffTickScheduler(null, null);
    String scope = "char:" + charId;
    long startMs = 6_000_000L;

    // Build to 3 stacks (duration = 30_000ms).
    for (int i = 0; i < 3; i++) {
      gate.applyDual(
          new ActivationRequest(scope, charId, actorSerial, actorSerial,
              "L024_Explore_GaleStep_T1", startMs + i),
          modifiers, scheduler);
    }
    check(gate.activeSlot(scope, "exploration.haste", startMs + 100).orElseThrow().stacks() == 3,
        "must have 3 stacks before expiry");

    // Advance past 30_000ms expiry.
    long afterExpiryMs = startMs + 35_000L;
    check(gate.activeSlot(scope, "exploration.haste", afterExpiryMs).isEmpty(),
        "slot must be empty after expiry");
    check(modifiers.apply(Map.of("AttackSpeed", 1.0), afterExpiryMs).get("AttackSpeed") == 1.0,
        "expired CombatModifiers must contribute 0");
    check(scheduler.activeBuffs(actorSerial, afterExpiryMs).isEmpty(),
        "expired scheduler buffs must be empty");

    // Reactivate after expiry: must start cleanly at 1 stack.
    GateDecision reactivated = gate.applyDual(
        new ActivationRequest(scope, charId, actorSerial, actorSerial,
            "L024_Explore_GaleStep_T1", afterExpiryMs + 10),
        modifiers, scheduler);
    check(reactivated.allowed(), "post-expiry reactivation must succeed");
    check(reactivated.appliedStacks() == 1, "post-expiry reactivation must start at 1 stack");
    check(scheduler.activeBuffs(actorSerial, afterExpiryMs + 10).get(0).stacks() == 1,
        "scheduler stacks must be 1 after post-expiry reactivation");
    checkApprox(
        modifiers.apply(Map.of("AttackSpeed", 1.0), afterExpiryMs + 10).get("AttackSpeed"),
        1.04,
        "CombatModifiers must reflect 1 stack after reactivation");
  }

  private static void testStatCapClampingWhenRuleExceedsGlobalCap() {
    L024ExplorationBuffPolicy.BuffRule greedyRule = new L024ExplorationBuffPolicy.BuffRule(
        "L024_Custom_Overcap", "custom.group", false, "", "L024_TEST", 4, 10_000L,
        Map.of("AttackSpeed", 0.20), Map.of("AttackSpeed", 0.50), true);
    L024ExplorationBuffPolicy customPolicy = L024ExplorationBuffPolicy.of(
        List.of(greedyRule), Set.of(), Map.of("AttackSpeed", 0.12));
    L024ExplorationBuffGate_PR1064 gate =
        new L024ExplorationBuffGate_PR1064(customPolicy, new L024ExplorationEffectGuard());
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
    L024ExplorationEffectGuard guard = new L024ExplorationEffectGuard();
    long charId = 8008L;
    int actorSerial = 8008;
    guard.grantUnlock(charId, "L024_Explore_GaleStep_T1");
    guard.grantUnlock(charId, "L024_Explore_GaleStep_T2");

    L024ExplorationBuffGate_PR1064 gate = new L024ExplorationBuffGate_PR1064(policy, guard);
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
            GateDecision d = gate.applyDual(
                new ActivationRequest(scope, charId, actorSerial, actorSerial, effectId, baseMs + i),
                modifiers, scheduler);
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
    check(gate.activeSlotCount(scope, checkMs) == 1,
        "concurrent race must leave strictly 1 active slot in mutex group");
    List<BuffTickScheduler.BuffSnapshot> active = scheduler.activeBuffs(actorSerial, checkMs);
    check(active.size() == 1,
        "concurrent race must leave strictly 1 active buff in BuffTickScheduler");
    double finalSpeed = modifiers.apply(Map.of("AttackSpeed", 1.0), checkMs).get("AttackSpeed");
    check(finalSpeed <= 1.15 + EPS, "concurrent final AttackSpeed must not exceed cap 1.15");
    double schedSpeed = scheduler.activeStatDeltas(actorSerial, checkMs).getOrDefault("AttackSpeed", 0.0);
    check(schedSpeed <= 0.15 + EPS, "concurrent scheduler AttackSpeed must not exceed cap 0.15");
  }

  private static void testConcurrentUnlockGrantRevokeAndSyncNoLostUpdates() throws Exception {
    L024ExplorationEffectGuard guard = L024ExplorationEffectGuard.createUnlockCacheOnly();
    long grantCharId = 9009L;
    int grantThreads = 8;
    int entriesPerThread = 400;
    int churnThreads = 2;

    CountDownLatch ready = new CountDownLatch(grantThreads + churnThreads);
    CountDownLatch start = new CountDownLatch(1);
    ExecutorService pool = Executors.newFixedThreadPool(grantThreads + churnThreads);
    List<Future<?>> futures = new ArrayList<>();
    try {
      for (int t = 0; t < grantThreads; t++) {
        final int worker = t;
        futures.add(pool.submit(() -> {
          ready.countDown();
          awaitLatch(start);
          for (int i = 0; i < entriesPerThread; i++) {
            guard.grantUnlock(grantCharId, "entry:w" + worker + ":k" + i);
          }
        }));
      }
      for (int c = 0; c < churnThreads; c++) {
        final int churnWorker = c;
        futures.add(pool.submit(() -> {
          ready.countDown();
          awaitLatch(start);
          for (int i = 0; i < 1000; i++) {
            String churnKey = "churn:w" + churnWorker + ":k" + (i % 16);
            guard.grantUnlock(grantCharId, churnKey);
            guard.revokeUnlock(grantCharId, churnKey);
          }
        }));
      }
      ready.await(5, TimeUnit.SECONDS);
      start.countDown();
      for (Future<?> future : futures) {
        future.get(15, TimeUnit.SECONDS);
      }
    } finally {
      pool.shutdownNow();
    }

    for (int t = 0; t < grantThreads; t++) {
      for (int i = 0; i < entriesPerThread; i++) {
        String key = "entry:w" + t + ":k" + i;
        check(guard.isUnlocked(grantCharId, key), "Lost concurrent grantUnlock update for " + key);
      }
    }

    // Phase 2: concurrent grantUnlock / revokeUnlock / syncFromDatabase on same characterId.
    Path tmpDir = Files.createTempDirectory("l024-concurrent-sync-");
    Path dbFile = tmpDir.resolve("sync_stress.db");
    String rwUrl = "jdbc:sqlite:" + dbFile.toAbsolutePath();
    String roUri =
        "jdbc:sqlite:file:" + dbFile.toAbsolutePath().toString().replace('\\', '/') + "?mode=ro";
    long syncCharId = 9010L;
    try {
      ExplorationEffectCatalogService catalog = ExplorationEffectCatalogService.scan(tmpDir);
      try (Connection rwConn = DriverManager.getConnection(rwUrl)) {
        catalog.ensureUnlockSchema(rwConn);
        catalog.recordUnlockProgress(rwConn, syncCharId, "db:authoritative:1", 1, 1, 1000L);
        String sql = "INSERT INTO p14_exploration_unlock"
            + " (character_id, entry_key, progress, target, unlocked, updated_at_ms)"
            + " VALUES (?, ?, 1, 1, ?, 1000)";
        try (PreparedStatement ps = rwConn.prepareStatement(sql)) {
          ps.setLong(1, syncCharId);
          ps.setString(2, "db:invalid:2");
          ps.setInt(3, 2);
          ps.executeUpdate();
        }
      }

      ExecutorService syncPool = Executors.newFixedThreadPool(6);
      CountDownLatch syncReady = new CountDownLatch(6);
      CountDownLatch syncStart = new CountDownLatch(1);
      List<Future<?>> syncFutures = new ArrayList<>();
      try {
        for (int w = 0; w < 2; w++) {
          final int idx = w;
          syncFutures.add(syncPool.submit(() -> {
            syncReady.countDown();
            awaitLatch(syncStart);
            try (Connection roConn = DriverManager.getConnection(roUri)) {
              for (int i = 0; i < 200; i++) {
                int count = guard.syncFromDatabase(roConn, syncCharId);
                check(count == 1, "syncFromDatabase must strictly return unlocked=1 count");
              }
            } catch (Exception e) {
              throw new RuntimeException("sync worker " + idx + " failed", e);
            }
          }));
        }
        for (int w = 0; w < 4; w++) {
          final int idx = w;
          syncFutures.add(syncPool.submit(() -> {
            syncReady.countDown();
            awaitLatch(syncStart);
            for (int i = 0; i < 500; i++) {
              String key = "race:w" + idx + ":k" + (i % 10);
              guard.grantUnlock(syncCharId, key);
              if (i % 2 == 0) {
                guard.revokeUnlock(syncCharId, key);
              }
              guard.isUnlocked(syncCharId, "db:authoritative:1");
            }
          }));
        }
        syncReady.await(5, TimeUnit.SECONDS);
        syncStart.countDown();
        for (Future<?> f : syncFutures) {
          f.get(15, TimeUnit.SECONDS);
        }
      } finally {
        syncPool.shutdownNow();
      }

      try (Connection roConn = DriverManager.getConnection(roUri)) {
        int finalCount = guard.syncFromDatabase(roConn, syncCharId);
        check(finalCount == 1 && guard.isUnlocked(syncCharId, "db:authoritative:1")
            && !guard.isUnlocked(syncCharId, "db:invalid:2"),
            "Final syncFromDatabase snapshot must strictly reflect unlocked=1 rows");
      }
    } finally {
      Files.deleteIfExists(dbFile);
      Files.deleteIfExists(tmpDir);
    }
  }

  private static void awaitLatch(CountDownLatch latch) {
    try {
      latch.await();
    } catch (InterruptedException interrupted) {
      Thread.currentThread().interrupt();
      throw new IllegalStateException("interrupted", interrupted);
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
