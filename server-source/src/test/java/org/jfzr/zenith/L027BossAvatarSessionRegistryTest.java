/* 【模块职责】验证 BossAvatarEncounterService 权威会话台账、硬性变身 TTL 与按玩家原子注销机制。
 * 【上游入口与下游输出】独立 main 入口执行对抗探针 PROBE-1/PROBE-2/PROBE-8 与并发回归断言，退出码 0 表示全部通过。
 * 【线程模型与不变量】注入可控虚拟时钟，验证超时强制解变、旧快照重放拒绝、单玩家唯一活跃态与跨场景清退。
 * 【安全修改指南（供人类与轻量 AI 阅读）】新增化身状态机入口时须在此同步补充超期与旧快照对抗用例。
 */

package org.jfzr.zenith;

import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import org.jfzr.feature.zenith.BossAvatarEncounterService;
import org.jfzr.feature.zenith.BossAvatarEncounterService.AvatarSession;
import org.jfzr.feature.zenith.BossAvatarEncounterService.BossPhase;
import org.jfzr.feature.zenith.BossAvatarEncounterService.PhaseMechanic;
import org.jfzr.feature.zenith.BossAvatarEncounterService.RoleCombatDefinition;

public final class L027BossAvatarSessionRegistryTest {
  private static final String ENCOUNTER_ID = "Boss_L027";
  private static final String ROLE_NEAR = "ROLE_ATTACKER_NEAR";
  private static final long TWO_HOURS_MS = 2L * 60L * 60L * 1000L;

  private static void check(boolean ok, String msg) {
    if (!ok) {
      throw new AssertionError("FAIL: " + msg);
    }
  }

  private static void checkThrowsIse(Runnable action, String msg) {
    boolean thrown = false;
    try {
      action.run();
    } catch (IllegalStateException expected) {
      thrown = true;
    }
    check(thrown, msg);
  }

  private static BossAvatarEncounterService newService(AtomicLong clock) {
    var def = new RoleCombatDefinition(
        ENCOUNTER_ID, Map.of(ROLE_NEAR, "BossSlash", "ROLE_DEFENDER_NEAR", "BossGuard"));
    return BossAvatarEncounterService.fromDefinitions(
        Map.of(ENCOUNTER_ID, def),
        clock::get,
        BossAvatarEncounterService.DEFAULT_MAX_TRANSFORM_DURATION_MS);
  }

  public static void main(String[] args) throws Exception {
    testProbe1HardTtlForcedDetransform();
    testProbe1SyntheticClockTwoHourCast();
    testProbe2StaleSnapshotReplayAndCooldownBypass();
    testProbe8SingleActiveAvatarAndCrossSceneRevoke();
    testFailedQuotaStartPreservesActiveSession();
    testLethalDefeatAndRewardGuard();
    testSweepExpiredSessionsAndBoundedConcurrency();
    System.out.println("PASS L027BossAvatarSessionRegistryTest: all 7 suites OK");
  }

  private static void testProbe1HardTtlForcedDetransform() {
    AtomicLong clock = new AtomicLong(10_000L);
    var svc = newService(clock);

    // 1. castAvatarSkill rejected after 2 hours
    AvatarSession s1 = svc.startEncounter("ttl-cast", ENCOUNTER_ID, 1001L, 1, 1000.0);
    check(svc.activeSessionForPlayer(1001L).isPresent(), "Session active immediately after start");
    s1 = svc.castAvatarSkill(s1, ROLE_NEAR, 11_000L, 5_000L);
    clock.addAndGet(TWO_HOURS_MS);
    AvatarSession expiredCastRef = s1;
    checkThrowsIse(
        () -> svc.castAvatarSkill(expiredCastRef, ROLE_NEAR, clock.get(), 5_000L),
        "PROBE-1: castAvatarSkill must be rejected after TTL expires");
    check(svc.activeSessionForPlayer(1001L).isEmpty(),
        "PROBE-1: activeSessionForPlayer must be empty after TTL expiry on cast");

    // 2. applyDamage rejected after 2 hours
    AvatarSession s2 = svc.startEncounter("ttl-dmg", ENCOUNTER_ID, 1002L, 1, 1000.0);
    clock.addAndGet(TWO_HOURS_MS);
    checkThrowsIse(
        () -> svc.applyDamage(s2, 100.0, 10.0),
        "PROBE-1: applyDamage must be rejected after TTL expires");
    check(svc.activeSessionForPlayer(1002L).isEmpty(),
        "PROBE-1: activeSessionForPlayer must be empty after TTL expiry on damage");

    // 3. transitionMechanic rejected after 2 hours
    AvatarSession s3 = svc.startEncounter("ttl-mech", ENCOUNTER_ID, 1003L, 1, 1000.0);
    s3 = svc.applyDamage(s3, 350.0, 0.0);
    check(s3.phase() == BossPhase.PHASE_2_PRESSURE, "Reached phase 2 before expiry");
    clock.addAndGet(TWO_HOURS_MS);
    AvatarSession expiredMechRef = s3;
    checkThrowsIse(
        () -> svc.transitionMechanic(expiredMechRef, PhaseMechanic.STANDARD_ASSAULT),
        "PROBE-1: transitionMechanic must be rejected after TTL expires");
    check(svc.activeSessionForPlayer(1003L).isEmpty(),
        "PROBE-1: activeSessionForPlayer must be empty after TTL expiry on mechanic transition");
  }

  private static void testProbe1SyntheticClockTwoHourCast() {
    var def = new RoleCombatDefinition(ENCOUNTER_ID, Map.of(ROLE_NEAR, "BossSlash"));
    var svc = BossAvatarEncounterService.fromDefinitions(Map.of(ENCOUNTER_ID, def));
    AvatarSession s = svc.startEncounter("synth-ttl", ENCOUNTER_ID, 1009L, 1, 1000.0);
    s = svc.castAvatarSkill(s, ROLE_NEAR, 1_000L, 10_000L);
    AvatarSession afterFirst = s;
    checkThrowsIse(
        () -> svc.castAvatarSkill(afterFirst, ROLE_NEAR, 1_000L + TWO_HOURS_MS, 10_000L),
        "PROBE-1: synthetic 2-hour timestamp cast must be rejected");
    check(svc.activeSessionForPlayer(1009L).isEmpty(),
        "PROBE-1: synthetic 2-hour expiry clears active player slot");
  }

  private static void testProbe2StaleSnapshotReplayAndCooldownBypass() {
    AtomicLong clock = new AtomicLong(50_000L);
    var svc = newService(clock);

    // 1. Replay pre-cast snapshot to bypass 10s cooldown
    AvatarSession beforeCast = svc.startEncounter("replay-cd", ENCOUNTER_ID, 2001L, 1, 1000.0);
    AvatarSession afterCast = svc.castAvatarSkill(beforeCast, ROLE_NEAR, 51_000L, 10_000L);
    check(afterCast.skillReadyAtMs().get("BossSlash") == 61_000L, "10s cooldown recorded");
    checkThrowsIse(
        () -> svc.castAvatarSkill(beforeCast, ROLE_NEAR, 52_000L, 10_000L),
        "PROBE-2: replaying pre-cast snapshot must not bypass cooldown");
    checkThrowsIse(
        () -> svc.castAvatarSkill(afterCast, ROLE_NEAR, 52_000L, 10_000L),
        "PROBE-2: current snapshot still obeys 10s cooldown");

    // 2. Replay snapshot after endEncounter
    AvatarSession closed = svc.endEncounter(afterCast);
    check(!closed.active() && closed.phase() == BossPhase.ABANDONED
        && closed.mechanic() == PhaseMechanic.TERMINATED,
        "endEncounter marks ABANDONED / TERMINATED");
    check(svc.activeSessionForPlayer(2001L).isEmpty(),
        "endEncounter releases player active slot");
    checkThrowsIse(
        () -> svc.castAvatarSkill(afterCast, ROLE_NEAR, 70_000L, 10_000L),
        "PROBE-2: casting with pre-endEncounter snapshot must be rejected");
    checkThrowsIse(
        () -> svc.applyDamage(afterCast, 100.0, 0.0),
        "PROBE-2: applyDamage with pre-endEncounter snapshot must be rejected");
    checkThrowsIse(
        () -> svc.transitionMechanic(afterCast, PhaseMechanic.STANDARD_ASSAULT),
        "PROBE-2: transitionMechanic with pre-endEncounter snapshot must be rejected");

    // 3. Forged unregistered AvatarSession
    AvatarSession forged = new AvatarSession(
        "forged-sess", ENCOUNTER_ID, 2002L, 1, 1000.0, 1000.0, 250.0,
        false, true, Map.of(), BossPhase.PHASE_1_NORMAL, PhaseMechanic.STANDARD_ASSAULT);
    checkThrowsIse(
        () -> svc.castAvatarSkill(forged, ROLE_NEAR, 55_000L, 5_000L),
        "PROBE-2: forged unregistered session must be rejected");
  }

  private static void testProbe8SingleActiveAvatarAndCrossSceneRevoke() {
    AtomicLong clock = new AtomicLong(100_000L);
    var svc = newService(clock);

    // 1. Starting a second encounter for same player atomically revokes the first
    AvatarSession first = svc.startEncounter("multi-1", ENCOUNTER_ID, 3001L, 1, 1000.0);
    AvatarSession second = svc.startEncounter("multi-2", ENCOUNTER_ID, 3001L, 1, 1000.0);
    var active = svc.activeSessionForPlayer(3001L);
    check(active.isPresent() && "multi-2".equals(active.get().sessionId()),
        "PROBE-8: player must only have the latest active session");
    checkThrowsIse(
        () -> svc.castAvatarSkill(first, ROLE_NEAR, 101_000L, 5_000L),
        "PROBE-8: superseded first session must be immediately unusable for cast");
    checkThrowsIse(
        () -> svc.applyDamage(first, 50.0, 0.0),
        "PROBE-8: superseded first session must be immediately unusable for damage");

    // Second session works normally
    AvatarSession secondCast = svc.castAvatarSkill(second, ROLE_NEAR, 101_000L, 5_000L);
    check(secondCast.active(), "Latest active session casts normally");

    // 2. Cross-scene revocation immediately clears active slot and invalidates session
    var revoked = svc.revokeActiveAvatar(3001L, "SCENE_CHANGE");
    check(revoked.isPresent() && !revoked.get().active()
        && revoked.get().phase() == BossPhase.ABANDONED
        && revoked.get().mechanic() == PhaseMechanic.TERMINATED,
        "PROBE-8: revokeActiveAvatar returns terminated snapshot");
    check(svc.activeSessionForPlayer(3001L).isEmpty(),
        "PROBE-8: activeSessionForPlayer is empty after SCENE_CHANGE revoke");
    check(svc.revokeActiveAvatar(3001L, "DISCONNECT").isEmpty(),
        "PROBE-8: repeated revoke is an idempotent no-op");
    checkThrowsIse(
        () -> svc.castAvatarSkill(secondCast, ROLE_NEAR, 110_000L, 5_000L),
        "PROBE-8: revoked session cannot cast after SCENE_CHANGE");
  }

  private static void testFailedQuotaStartPreservesActiveSession() {
    AtomicLong clock = new AtomicLong(200_000L);
    var svc = newService(clock);
    long playerId = 4001L;

    svc.startTrackedEncounter("q-1", ENCOUNTER_ID, playerId, 1, 1000.0, "2026-12-30");
    svc.startTrackedEncounter("q-2", ENCOUNTER_ID, playerId, 1, 1000.0, "2026-12-30");
    AvatarSession third =
        svc.startTrackedEncounter("q-3", ENCOUNTER_ID, playerId, 1, 1000.0, "2026-12-30");

    // 4th attempt fails quota; must NOT revoke q-3
    checkThrowsIse(
        () -> svc.startTrackedEncounter("q-4", ENCOUNTER_ID, playerId, 1, 1000.0, "2026-12-30"),
        "4th attempt must be rejected by daily quota");
    var active = svc.activeSessionForPlayer(playerId);
    check(active.isPresent() && "q-3".equals(active.get().sessionId()),
        "Failed quota request must not overwrite or revoke existing active session");
    AvatarSession castOk = svc.castAvatarSkill(third, ROLE_NEAR, 201_000L, 5_000L);
    check(castOk.active(), "Existing active session q-3 remains usable after rejected 4th start");
  }

  private static void testLethalDefeatAndRewardGuard() {
    AtomicLong clock = new AtomicLong(300_000L);
    var svc = newService(clock);

    AvatarSession s = svc.startEncounter("lethal-1", ENCOUNTER_ID, 5001L, 1, 1000.0);
    // Forged DEFEATED copy of an active session must not claim reward
    AvatarSession forgedDefeat = new AvatarSession(
        s.sessionId(), s.encounterId(), s.avatarPlayerId(), s.challengerCount(),
        s.maxHp(), 0.0, 0.0, false, false, Map.of(), BossPhase.DEFEATED, PhaseMechanic.TERMINATED);
    check(!svc.claimEncounterReward(forgedDefeat, 5001L).claimed(),
        "Forged DEFEATED snapshot of an active session must not claim reward");

    // Lethal damage transitions to DEFEATED and releases active slot
    AvatarSession defeated = svc.applyDamage(s, 1500.0, 300.0);
    check(!defeated.active() && defeated.phase() == BossPhase.DEFEATED,
        "Lethal hit produces DEFEATED session");
    check(svc.activeSessionForPlayer(5001L).isEmpty(),
        "Lethal hit releases player active slot");
    checkThrowsIse(
        () -> svc.castAvatarSkill(s, ROLE_NEAR, 301_000L, 5_000L),
        "Pre-defeat snapshot cannot cast after boss is defeated");
    check(svc.claimEncounterReward(defeated, 5001L).claimed(),
        "Legitimate defeated session claims reward");
  }

  private static void testSweepExpiredSessionsAndBoundedConcurrency() throws Exception {
    AtomicLong clock = new AtomicLong(400_000L);
    var svc = newService(clock);

    AvatarSession p1 = svc.startEncounter("sweep-1", ENCOUNTER_ID, 6001L, 1, 1000.0);
    clock.addAndGet(60_000L);
    AvatarSession p2 = svc.startEncounter("sweep-2", ENCOUNTER_ID, 6002L, 1, 1000.0);

    // At t = 400_000 + 180_000 = 580_000, p1 is expired, p2 still has 60s left
    int swept1 = svc.sweepExpiredSessions(580_000L);
    check(swept1 == 1, "Sweep at 580_000 expires exactly 1 session (p1)");
    check(svc.activeSessionForPlayer(6001L).isEmpty(), "p1 cleared by sweep");
    check(svc.activeSessionForPlayer(6002L).isPresent(), "p2 remains active after first sweep");
    checkThrowsIse(
        () -> svc.castAvatarSkill(p1, ROLE_NEAR, 580_000L, 5_000L),
        "Swept session p1 cannot cast");

    // Advance past p2 expiry and sweep again
    clock.set(650_000L);
    int swept2 = svc.sweepExpiredSessions(650_000L);
    check(swept2 == 1, "Second sweep expires p2");
    check(svc.activeSessionForPlayer(6002L).isEmpty(), "p2 cleared by second sweep");
    checkThrowsIse(
        () -> svc.applyDamage(p2, 10.0, 0.0),
        "Swept session p2 cannot take damage");

    // Concurrent tracked starts for single player respect MAX_DAILY_ATTEMPTS and leave 1 active
    int workers = 8;
    CountDownLatch gate = new CountDownLatch(1);
    AtomicInteger ok = new AtomicInteger();
    AtomicInteger blocked = new AtomicInteger();
    ExecutorService pool = Executors.newFixedThreadPool(workers);
    try {
      for (int i = 0; i < workers; i++) {
        int idx = i;
        pool.submit(() -> {
          try {
            gate.await();
            svc.startTrackedEncounter(
                "conc-" + idx, ENCOUNTER_ID, 7001L, 1, 1000.0, "2026-12-30");
            ok.incrementAndGet();
          } catch (IllegalStateException expected) {
            blocked.incrementAndGet();
          } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
          }
        });
      }
      gate.countDown();
      pool.shutdown();
      check(pool.awaitTermination(10, TimeUnit.SECONDS), "Concurrency pool finished");
    } finally {
      pool.shutdownNow();
    }
    check(ok.get() == BossAvatarEncounterService.MAX_DAILY_ATTEMPTS
        && blocked.get() == workers - BossAvatarEncounterService.MAX_DAILY_ATTEMPTS,
        "Concurrent starts cap strictly at MAX_DAILY_ATTEMPTS");
    check(svc.activeSessionForPlayer(7001L).isPresent(),
        "Player 7001L has exactly one active session after concurrent starts");
  }
}
