// 【模块职责】验证 L096_ProjectileHitIndexGuard 在 200 会话×4 命中/Tick、16 线程并发压测下的零误杀、尾延迟收敛与会话关闭零残留回收。
// 【上游入口与下游输出】独立 Java 主入口回归与压测门禁；直接校验 L096_ProjectileHitIndexGuard 与 CombatActionRouter/HitFeedbackValidator/FairPlayReportBridge 语义一致。
// 【线程模型与不变量】16 线程并发驱动 200 会话热路径，测试前后清空全局索引并恢复系统属性，不污染其他测试。
// 【安全修改指南（供人类与轻量 AI 阅读）】调整 0xA6B8 索引胶囊或限频/审计阈值后须重跑本门禁。
package org.jfzr.loadlab;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import org.jfzr.combat.HitFeedbackValidator;
import org.jfzr.combat.ai.MonsterAiScheduler.AttackWindowSnapshot;
import org.jfzr.fairplay.FairPlayReportBridge;
import org.jfzr.handler.CombatActionRouter;
import org.jfzr.protocol.StageCombatState;
import org.jfzr.redteam.guards.L096_ProjectileHitIndexGuard;
import org.jfzr.session.Session;
import org.jfzr.session.Stage;

/** Concurrency, semantic parity, and lifecycle reclamation gate for {@link L096_ProjectileHitIndexGuard}. */
public final class L096_ProjectileHitIndexGuardTest {
  private static final int SESSION_COUNT = 200;
  private static final int HITS_PER_TICK = 4;
  private static final int CONCURRENT_THREADS = 16;
  private static final int WARMUP_TICKS = 20;
  private static final int MEASURED_TICKS = 120;
  private static final int PROJECTILE_HIT_MAGIC = 960267203;
  private static final int PROJECTILE_HIT_HEADER_BYTES = 8;
  private static final int PROJECTILE_HIT_ENTRY_BYTES = 109;
  private static final int PROJECTILE_HIT_TAIL_BYTES = 3;

  private L096_ProjectileHitIndexGuardTest() {}

  public static void main(String[] args) throws Exception {
    L096_ProjectileHitIndexGuard.clearAll();
    try {
      verifyNullAndEarlyPacketSafety();
      verifyRateLimitAndAuditThresholdParity();
      verify200Sessions16ThreadsStressAndLatency();
      verifySessionClosedZeroResidue();
      verifyWeakReferenceLazyEviction();
      System.out.println("PASS: L096_ProjectileHitIndexGuardTest (all 5 checks passed)");
    } finally {
      L096_ProjectileHitIndexGuard.clearAll();
    }
  }

  private static void verifyNullAndEarlyPacketSafety() {
    L096_ProjectileHitIndexGuard.clearAll();
    byte[] validPacket = buildProjectileHitBody(1001, new int[] {2001, 2002});
    check(L096_ProjectileHitIndexGuard.hitGuard(null) == null, "null session hitGuard must be null");
    check(!L096_ProjectileHitIndexGuard.claimHitPair(null, 1001, 2001, 1_000_000_000L), "null claim must be false");
    check(
        L096_ProjectileHitIndexGuard.filterProjectileHitRate(null, validPacket, 1_000_000_000L) == validPacket,
        "null session filter must safely pass through body");
    check(
        L096_ProjectileHitIndexGuard.filterProjectileHitRate(new Session("null-body", null, Stage.GAME), null, 1L)
            == null,
        "null body filter must return null without NPE");
    check(
        L096_ProjectileHitIndexGuard.auditProjectileHit(null, validPacket, AttackWindowSnapshot.EMPTY)
            .equals(CombatActionRouter.HitDropAuditSnapshot.EMPTY),
        "null session audit must return EMPTY");
    check(!L096_ProjectileHitIndexGuard.isHitDropBlocked(null), "null session must not be blocked");
    check(!L096_ProjectileHitIndexGuard.onSessionClosed(null), "null session close must return false");

    byte[] shortBody = new byte[4];
    Session earlySession = new Session("l096-early", null, Stage.GAME);
    earlySession.playerSerial(0);
    check(
        L096_ProjectileHitIndexGuard.filterProjectileHitRate(earlySession, shortBody, 1_000_000_000L) == shortBody,
        "short body must pass through unchanged");

    byte[] earlyResult =
        L096_ProjectileHitIndexGuard.filterProjectileHitRate(earlySession, validPacket, 1_000_000_000L);
    check(
        StageCombatState.readU32Static(earlyResult, 4) == 2,
        "playerSerial<=0 without room entities must pass valid pairs identically to CombatActionRouter");

    byte[] selfHitPacket = buildProjectileHitBody(1001, new int[] {1001});
    byte[] filteredSelf =
        L096_ProjectileHitIndexGuard.filterProjectileHitRate(earlySession, selfHitPacket, 2_000_000_000L);
    check(
        StageCombatState.readU32Static(filteredSelf, 4) == 0,
        "self-hit pair must be intercepted even when playerSerial<=0");
    check(L096_ProjectileHitIndexGuard.onSessionClosed(earlySession), "closing early session must succeed");
    check(L096_ProjectileHitIndexGuard.activeSessionCount() == 0, "active count must be 0 after cleanup");
  }

  private static void verifyRateLimitAndAuditThresholdParity() {
    L096_ProjectileHitIndexGuard.clearAll();
    Session session = new Session("l096-parity", null, Stage.GAME);
    session.playerSerial(5001);
    long t0 = 10_000_000_000L;
    byte[] hitFour = buildProjectileHitBody(5001, new int[] {6001, 6002, 6003, 6004});

    byte[] first = L096_ProjectileHitIndexGuard.filterProjectileHitRate(session, hitFour, t0);
    check(first == hitFour, "first 4 distinct target hits must all be kept without repacking");

    byte[] tooSoon =
        L096_ProjectileHitIndexGuard.filterProjectileHitRate(
            session, hitFour, t0 + HitFeedbackValidator.BASIC_MIN_INTERVAL_NANOS - 1L);
    check(
        StageCombatState.readU32Static(tooSoon, 4) == 0,
        "duplicate pairs inside 100ms window must all be filtered");

    byte[] afterWindow =
        L096_ProjectileHitIndexGuard.filterProjectileHitRate(
            session, hitFour, t0 + HitFeedbackValidator.BASIC_MIN_INTERVAL_NANOS);
    check(afterWindow == hitFour, "pairs at exact 100ms boundary must be accepted again");

    String prevEnforce = System.getProperty(FairPlayReportBridge.ENFORCE_REPORTS_PROP);
    try {
      System.setProperty(FairPlayReportBridge.ENFORCE_REPORTS_PROP, "true");
      AttackWindowSnapshot belowThreshold =
          new AttackWindowSnapshot(5001, CombatActionRouter.HIT_DROP_MIN_ATTACK_WINDOWS - 1L, 1_000L, 7_000L);
      CombatActionRouter.HitDropAuditSnapshot snap1 =
          L096_ProjectileHitIndexGuard.auditProjectileHit(null, session, 2, 0, belowThreshold);
      check(snap1.alertCount() == 0L, "below min attack windows must not alert");
      check(!L096_ProjectileHitIndexGuard.isHitDropBlocked(session), "must not block before alert");

      AttackWindowSnapshot triggerWindow =
          new AttackWindowSnapshot(5001, CombatActionRouter.HIT_DROP_MIN_ATTACK_WINDOWS, 1_000L, 6_500L);
      CombatActionRouter.HitDropAuditSnapshot snap2 =
          L096_ProjectileHitIndexGuard.auditProjectileHit(null, session, 2, 0, triggerWindow);
      check(snap2.alertCount() == 1L, "reaching 6 attack windows & >=5000ms span must alert once");
      check(L096_ProjectileHitIndexGuard.isHitDropBlocked(session), "enforced mode must mark session blocked");

      AttackWindowSnapshot withinCooldown =
          new AttackWindowSnapshot(5001, CombatActionRouter.HIT_DROP_MIN_ATTACK_WINDOWS + 2L, 1_000L, 10_000L);
      CombatActionRouter.HitDropAuditSnapshot snap3 =
          L096_ProjectileHitIndexGuard.auditProjectileHit(null, session, 2, 0, withinCooldown);
      check(snap3.alertCount() == 1L, "alert inside 10s cooldown must not double-fire");

      CombatActionRouter.HitDropAuditSnapshot snapReset =
          L096_ProjectileHitIndexGuard.auditProjectileHit(null, session, 0, 1, withinCooldown);
      check(snapReset.unreportedAttackWindows() == 0L, "verified toPlayer hit must reset unreported count");
      check(!L096_ProjectileHitIndexGuard.isHitDropBlocked(session), "toPlayer hit must clear block state");
    } finally {
      restoreProperty(FairPlayReportBridge.ENFORCE_REPORTS_PROP, prevEnforce);
      L096_ProjectileHitIndexGuard.onSessionClosed(session);
    }
  }

  private static void verify200Sessions16ThreadsStressAndLatency() throws Exception {
    L096_ProjectileHitIndexGuard.clearAll();
    Session[] sessions = new Session[SESSION_COUNT];
    byte[][] packets = new byte[SESSION_COUNT][];
    for (int i = 0; i < SESSION_COUNT; i++) {
      Session session = new Session("l096-stress-" + i, null, Stage.GAME);
      int playerSerial = 10_000 + i;
      session.playerSerial(playerSerial);
      sessions[i] = session;
      int baseMob = 50_000 + i * 16;
      packets[i] =
          buildProjectileHitBody(
              playerSerial, new int[] {baseMob, baseMob + 1, baseMob + 2, baseMob + 3});
    }

    ExecutorService pool = Executors.newFixedThreadPool(CONCURRENT_THREADS);
    AtomicInteger falseDrops = new AtomicInteger();
    long[] tickNanos = new long[MEASURED_TICKS];
    try {
      for (int tick = 0; tick < WARMUP_TICKS + MEASURED_TICKS; tick++) {
        long tickNowNanos = (tick + 1L) * (HitFeedbackValidator.BASIC_MIN_INTERVAL_NANOS + 1_000_000L);
        long attackWindowMs = (tick + 1L) * 16L;
        long elapsed = runConcurrentTick(pool, sessions, packets, tickNowNanos, attackWindowMs, falseDrops);
        if (tick >= WARMUP_TICKS) {
          tickNanos[tick - WARMUP_TICKS] = elapsed;
        }
      }
    } finally {
      pool.shutdownNow();
      pool.awaitTermination(5, TimeUnit.SECONDS);
    }

    check(falseDrops.get() == 0, "expected 0 false-positive rate-limit drops, got " + falseDrops.get());
    check(
        L096_ProjectileHitIndexGuard.activeSessionCount() == SESSION_COUNT,
        "expected " + SESSION_COUNT + " active sessions before close");

    Arrays.sort(tickNanos);
    double p50Ms = tickNanos[tickNanos.length / 2] / 1_000_000.0;
    double p95Ms = tickNanos[(int) (tickNanos.length * 0.95)] / 1_000_000.0;
    double p99Ms = tickNanos[(int) (tickNanos.length * 0.99)] / 1_000_000.0;
    double maxMs = tickNanos[tickNanos.length - 1] / 1_000_000.0;
    System.out.printf(
        "L096_ProjectileHitIndexGuard 200x4x16T stress: p50=%.3fms p95=%.3fms p99=%.3fms max=%.3fms falseDrops=%d%n",
        p50Ms, p95Ms, p99Ms, maxMs, falseDrops.get());
    check(p99Ms < 16.0, "p99 tick latency must stay well below 16ms 60Hz budget, got " + p99Ms + "ms");

    for (Session session : sessions) {
      L096_ProjectileHitIndexGuard.onSessionClosed(session);
    }
    check(L096_ProjectileHitIndexGuard.activeSessionCount() == 0, "all 200 sessions must reclaim to 0");
  }

  private static long runConcurrentTick(
      ExecutorService pool,
      Session[] sessions,
      byte[][] packets,
      long nowNanos,
      long windowMs,
      AtomicInteger falseDrops)
      throws Exception {
    CountDownLatch start = new CountDownLatch(1);
    List<Future<?>> futures = new ArrayList<>(CONCURRENT_THREADS);
    for (int t = 0; t < CONCURRENT_THREADS; t++) {
      int workerId = t;
      futures.add(
          pool.submit(
              () -> {
                awaitLatch(start);
                for (int s = workerId; s < SESSION_COUNT; s += CONCURRENT_THREADS) {
                  Session session = sessions[s];
                  byte[] body = packets[s];
                  byte[] filtered =
                      L096_ProjectileHitIndexGuard.filterProjectileHitRate(session, body, nowNanos);
                  int kept = StageCombatState.readU32Static(filtered, 4);
                  if (kept != HITS_PER_TICK) {
                    falseDrops.addAndGet(HITS_PER_TICK - kept);
                  }
                  L096_ProjectileHitIndexGuard.isHitDropBlocked(session);
                  L096_ProjectileHitIndexGuard.auditProjectileHit(
                      null,
                      session,
                      HITS_PER_TICK,
                      1,
                      new AttackWindowSnapshot(session.playerSerial(), 1L, windowMs, windowMs));
                }
              }));
    }
    long t0 = System.nanoTime();
    start.countDown();
    for (Future<?> future : futures) {
      future.get(15, TimeUnit.SECONDS);
    }
    return System.nanoTime() - t0;
  }

  private static void verifySessionClosedZeroResidue() {
    L096_ProjectileHitIndexGuard.clearAll();
    List<Session> sessions = new ArrayList<>(SESSION_COUNT);
    for (int i = 0; i < SESSION_COUNT; i++) {
      Session session = new Session("l096-close-" + i, null, Stage.GAME);
      session.playerSerial(30_000 + i);
      sessions.add(session);
      check(
          L096_ProjectileHitIndexGuard.claimHitPair(session, 30_000 + i, 40_000 + i, 1_000_000_000L),
          "initial pair claim must succeed");
      L096_ProjectileHitIndexGuard.auditProjectileHit(
          null, session, 1, 0, new AttackWindowSnapshot(30_000 + i, 1L, 100L, 100L));
    }
    check(
        L096_ProjectileHitIndexGuard.activeSessionCount() == SESSION_COUNT,
        "expected " + SESSION_COUNT + " active slots before close");
    for (Session session : sessions) {
      check(L096_ProjectileHitIndexGuard.onSessionClosed(session), "first close must remove slot");
      check(!L096_ProjectileHitIndexGuard.onSessionClosed(session), "second close must be idempotent");
      check(!L096_ProjectileHitIndexGuard.isHitDropBlocked(session), "closed session must not be blocked");
    }
    check(
        L096_ProjectileHitIndexGuard.activeSessionCount() == 0,
        "active slots after onSessionClosed must strictly equal 0, got "
            + L096_ProjectileHitIndexGuard.activeSessionCount());
  }

  private static void verifyWeakReferenceLazyEviction() throws Exception {
    L096_ProjectileHitIndexGuard.clearAll();
    int ephemeralCount = 128;
    populateEphemeralSessions(ephemeralCount);
    int initialCount = L096_ProjectileHitIndexGuard.activeSessionCount();
    check(initialCount > 0, "ephemeral sessions must register before GC");

    int remaining = initialCount;
    for (int attempt = 0; attempt < 20 && remaining > 0; attempt++) {
      System.gc();
      Thread.sleep(25L);
      L096_ProjectileHitIndexGuard.expungeStaleEntries();
      remaining = L096_ProjectileHitIndexGuard.activeSessionCount();
    }
    check(
        remaining < initialCount,
        "GC weak-key eviction must reclaim unclosed sessions, initial="
            + initialCount
            + " remaining="
            + remaining);
  }

  private static void populateEphemeralSessions(int count) {
    for (int i = 0; i < count; i++) {
      Session ephemeral = new Session("l096-ephemeral-" + i, null, Stage.GAME);
      ephemeral.playerSerial(70_000 + i);
      L096_ProjectileHitIndexGuard.claimHitPair(ephemeral, 70_000 + i, 80_000 + i, 1_000_000_000L);
    }
  }

  private static byte[] buildProjectileHitBody(int attackerSerial, int[] targetSerials) {
    int count = targetSerials.length;
    byte[] body =
        new byte[
            PROJECTILE_HIT_HEADER_BYTES
                + count * PROJECTILE_HIT_ENTRY_BYTES
                + PROJECTILE_HIT_TAIL_BYTES];
    writeU32(body, 0, PROJECTILE_HIT_MAGIC);
    writeU32(body, 4, count);
    for (int i = 0; i < count; i++) {
      int offset = PROJECTILE_HIT_HEADER_BYTES + i * PROJECTILE_HIT_ENTRY_BYTES;
      writeU32(body, offset + 8, targetSerials[i]);
      writeU32(body, offset + 12, attackerSerial);
    }
    return body;
  }

  private static void writeU32(byte[] out, int offset, int value) {
    out[offset] = (byte) (value & 0xFF);
    out[offset + 1] = (byte) ((value >>> 8) & 0xFF);
    out[offset + 2] = (byte) ((value >>> 16) & 0xFF);
    out[offset + 3] = (byte) ((value >>> 24) & 0xFF);
  }

  private static void awaitLatch(CountDownLatch latch) {
    try {
      latch.await();
    } catch (InterruptedException interrupted) {
      Thread.currentThread().interrupt();
      throw new IllegalStateException("Worker interrupted", interrupted);
    }
  }

  private static void restoreProperty(String key, String previous) {
    if (previous == null) {
      System.clearProperty(key);
    } else {
      System.setProperty(key, previous);
    }
  }

  private static void check(boolean condition, String message) {
    if (!condition) {
      throw new AssertionError("L096_ProjectileHitIndexGuardTest failed: " + message);
    }
  }
}
