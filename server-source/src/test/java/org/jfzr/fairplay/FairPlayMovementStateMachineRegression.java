// 【模块职责】验证双锚点地面高程、位移耦合时钟停滞与卡顿自愈状态机闭环。
// 【上游入口与下游输出】直接调用 FairPlayReportBridge 与 MovementConsistencyValidator 输出回归断言结果。
// 【线程模型与不变量】单线程确定性回放，不依赖外部资产或正式数据库，用例结束后清理会话状态。
// 【安全修改指南（供人类与轻量 AI 阅读）】修改移动或地面状态机阈值后同步复跑本测试与 FairPlayHardeningRegression。

package org.jfzr.fairplay;

import java.util.List;
import org.jfzr.fairplay.MovementConsistencyValidator.Authority;
import org.jfzr.fairplay.MovementConsistencyValidator.Bounds;
import org.jfzr.fairplay.MovementConsistencyValidator.Transition;
import org.jfzr.physics.ServerPhysicsWorld;
import org.jfzr.physics.SweptColliderCCD;
import org.jfzr.physics.Vec;
import org.jfzr.session.Session;

/**
 * Targeted regression suite for dual-anchor grounded-Y anti-fly hardening, displacement-coupled
 * frozen clock detection, limited consistent lag grace, and shadow-anchor self-healing.
 */
public final class FairPlayMovementStateMachineRegression {
  private static final Bounds SAFE_BOUNDS =
      new Bounds(
          new Vec(-100_000.0, -10_000.0, -100_000.0), new Vec(100_000.0, 10_000.0, 100_000.0));
  private static final Authority DEFAULT_AUTHORITY =
      new Authority(600.0, 1.5, 1.2, 200.0, 600.0, 1000L, 981.0);
  private static final ServerPhysicsWorld OPEN_WORLD =
      new ServerPhysicsWorld(false, List.of(), List.of(), false, ignored -> {});
  private static final ServerPhysicsWorld BLOCKED_WORLD =
      new ServerPhysicsWorld(
          true,
          List.of(new SweptColliderCCD.Box(12, new Vec(1000.0, -100.0, -100.0), new Vec(1100.0, 300.0, 100.0))),
          List.of(),
          false,
          ignored -> {});

  private static int assertions;

  private static void check(boolean condition, String label) {
    if (!condition) {
      throw new AssertionError("FAILED: " + label);
    }
    assertions++;
  }

  private static Session newSession(String id, int charId, String account) {
    Session session = new Session(id, null, null);
    session.characterId(charId);
    session.account(account);
    session.playerSerial(charId);
    return session;
  }

  private static MovementConsistencyValidator newValidator(
      ServerPhysicsWorld world, long atMs, long clientMs) {
    var validator = new MovementConsistencyValidator(world, SAFE_BOUNDS);
    Signal init =
        validator.observe(atMs, clientMs, Vec.ZERO, 0.0, DEFAULT_AUTHORITY, Transition.STAGE_ENTRY);
    check(init.allowedEvent(), "validator STAGE_ENTRY baseline ok");
    return validator;
  }

  public static void main(String[] args) throws Exception {
    verifyCase1MidAirFlatPacketSlopeBypassBlocked();
    verifyCase2NonDivisibleSlopeStepBypassBlocked();
    verifyCase3FrozenClockStallAndControls();
    verifyCase4LagGraceShadowRecoveryAndCheats();
    verifyCase5LegitAdjacentPaths();
    System.out.println("FairPlayMovementStateMachineRegression PASS assertions=" + assertions);
  }

  private static void verifyCase1MidAirFlatPacketSlopeBypassBlocked() {
    Session session = newSession("fp-new1a-flat-reset", 9101, "attacker_new1a");
    try {
      check(
          FairPlayReportBridge.checkPosition(null, session, new float[] {0f, 0f, 0f}, 1000L)
              .allowedEvent(),
          "NEW-1a baseline ok");
      int flightSignals = 0;
      float x = 0f;
      float y = 0f;
      long clientMs = 1000L;
      for (int round = 1; round <= 60; round++) {
        x += 4.2f;
        y += 2.0f;
        clientMs += 50L;
        Signal climb =
            FairPlayReportBridge.checkPosition(null, session, new float[] {x, y, 0f}, clientMs);
        if (climb.kind() == Signal.Kind.FLIGHT) {
          flightSignals++;
        }
        x += 0.2f;
        clientMs += 50L;
        Signal flat =
            FairPlayReportBridge.checkPosition(null, session, new float[] {x, y, 0f}, clientMs);
        if (flat.kind() == Signal.Kind.FLIGHT) {
          flightSignals++;
        }
      }
      check(flightSignals > 0, "NEW-1a mid-air flat packet slope reset must trigger FLIGHT");
    } finally {
      FairPlayReportBridge.clear(session);
    }
  }

  private static void verifyCase2NonDivisibleSlopeStepBypassBlocked() {
    Session session = newSession("fp-new1b-nondiv-step", 9102, "attacker_new1b");
    try {
      check(
          FairPlayReportBridge.checkPosition(null, session, new float[] {0f, 0f, 0f}, 1000L)
              .allowedEvent(),
          "NEW-1b baseline ok");
      int flightSignals = 0;
      float x = 0f;
      float y = 0f;
      for (int step = 1; step <= 35; step++) {
        x += 4.0f;
        y += 1.9f;
        Signal sig =
            FairPlayReportBridge.checkPosition(
                null, session, new float[] {x, y, 0f}, 1000L + step * 50L);
        if (sig.kind() == Signal.Kind.FLIGHT) {
          flightSignals++;
        }
      }
      check(flightSignals > 0, "NEW-1b 1.9 non-divisible slope step climb must trigger FLIGHT");
    } finally {
      FairPlayReportBridge.clear(session);
    }
  }

  private static void verifyCase3FrozenClockStallAndControls() {
    // 3a: Frozen client == 1000L with 100ms/10u movement for 60s -> CLOCK after 6s
    var movingFrozen = newValidator(OPEN_WORLD, 0L, 1000L);
    int clockSignals = 0;
    long firstClockAt = -1L;
    for (int step = 1; step <= 600; step++) {
      long at = step * 100L;
      Signal sig =
          movingFrozen.observe(
              at, 1000L, new Vec(step * 10.0, 0.0, 0.0), 0.0, DEFAULT_AUTHORITY, Transition.NONE);
      if (sig.kind() == Signal.Kind.CLOCK) {
        clockSignals++;
        if (firstClockAt < 0L) {
          firstClockAt = at;
        }
      }
    }
    check(clockSignals > 0, "NEW-1c frozen client clock while moving must trigger CLOCK");
    check(firstClockAt >= 6_000L && firstClockAt <= 6_500L, "NEW-1c first CLOCK at 6s window");

    // 3b: Stationary frozen client == 1000L -> 0 CLOCK false positives
    var stationaryFrozen = newValidator(OPEN_WORLD, 0L, 1000L);
    int stationaryClockSignals = 0;
    for (int step = 1; step <= 600; step++) {
      Signal sig =
          stationaryFrozen.observe(
              step * 100L, 1000L, Vec.ZERO, 0.0, DEFAULT_AUTHORITY, Transition.NONE);
      if (sig.kind() == Signal.Kind.CLOCK) {
        stationaryClockSignals++;
      }
    }
    check(stationaryClockSignals == 0, "stationary frozen clock must produce 0 CLOCK alerts");

    // 3c: Timestamp-less packets (hasClientTimestamp=false / clientTsMs=-1L) -> 0 CLOCK alerts
    var dirSyncValidator = newValidator(OPEN_WORLD, 0L, 1000L);
    int dirSyncClockSignals = 0;
    for (int step = 1; step <= 600; step++) {
      Signal sig =
          dirSyncValidator.observe(
              step * 100L,
              1000L,
              false,
              new Vec(step * 10.0, 0.0, 0.0),
              0.0,
              DEFAULT_AUTHORITY,
              Transition.NONE);
      if (sig.kind() == Signal.Kind.CLOCK) {
        dirSyncClockSignals++;
      }
    }
    check(dirSyncClockSignals == 0, "timestamp-less direction sync must produce 0 CLOCK alerts");

    Session dirSession = newSession("fp-new1c-dirsync", 9103, "legit_dirsync");
    try {
      check(
          FairPlayReportBridge.checkPosition(null, dirSession, new float[] {0f, 0f, 0f}, 1000L)
              .allowedEvent(),
          "direction sync baseline ok");
      for (int step = 1; step <= 80; step++) {
        Signal sig =
            FairPlayReportBridge.checkPosition(
                null, dirSession, new float[] {step * 5f, 0f, 0f}, -1L);
        check(sig.kind() != Signal.Kind.CLOCK, "clientTsMs=-1L must not trigger CLOCK");
      }
    } finally {
      FairPlayReportBridge.clear(dirSession);
    }

    // 3d: Existing rollback stall (client < lastClient) preserved
    var rollbackStall = newValidator(OPEN_WORLD, 1000L, 10_000L);
    boolean rollbackStallHit = false;
    for (int step = 1; step <= 4; step++) {
      Signal sig =
          rollbackStall.observe(
              1000L + step * 2500L,
              10_000L - step * 20L,
              Vec.ZERO,
              0.0,
              DEFAULT_AUTHORITY,
              Transition.NONE);
      if (sig.kind() == Signal.Kind.CLOCK) {
        rollbackStallHit = true;
        break;
      }
    }
    check(rollbackStallHit, "existing evaluateRollback stall detection preserved");
  }

  private static void verifyCase4LagGraceShadowRecoveryAndCheats() {
    // 4a: Single 3s lag at 1100 u/s + 10 follow-up packets -> 0 SPEED, 0 DISCONTINUITY
    var lag3s = newValidator(OPEN_WORLD, 0L, 0L);
    double x = 0.0;
    long t = 0L;
    for (int i = 1; i <= 5; i++) {
      t += 100L;
      x += 110.0;
      check(
          lag3s.observe(t, t, new Vec(x, 0.0, 0.0), 0.0, DEFAULT_AUTHORITY, Transition.NONE)
              == Signal.OK,
          "NEW-1d pre-lag step " + i + " ok");
    }
    t += 3_000L;
    x += 3_300.0;
    Signal lagPacket =
        lag3s.observe(t, t, new Vec(x, 0.0, 0.0), 0.0, DEFAULT_AUTHORITY, Transition.NONE);
    check(lagPacket == Signal.OK, "NEW-1d single 3s legit lag packet must return Signal.OK");
    for (int i = 1; i <= 10; i++) {
      t += 100L;
      x += 110.0;
      Signal follow =
          lag3s.observe(t, t, new Vec(x, 0.0, 0.0), 0.0, DEFAULT_AUTHORITY, Transition.NONE);
      check(follow == Signal.OK, "NEW-1d post-lag packet " + i + " must return Signal.OK");
    }

    // 4b: 7s extreme lag at 1100 u/s -> recovers to Signal.OK within 3 frames, 0 DISCONTINUITY
    var lag7s = newValidator(OPEN_WORLD, 0L, 0L);
    t = 7_000L;
    x = 7_700.0;
    Signal extremeLag =
        lag7s.observe(t, t, new Vec(x, 0.0, 0.0), 0.0, DEFAULT_AUTHORITY, Transition.NONE);
    check(
        extremeLag.kind() == Signal.Kind.SPEED,
        "7s extreme lag triggers low-weight SPEED, not DISCONTINUITY");
    int recoveredAtStep = -1;
    for (int i = 1; i <= 10; i++) {
      t += 100L;
      x += 110.0;
      Signal follow =
          lag7s.observe(t, t, new Vec(x, 0.0, 0.0), 0.0, DEFAULT_AUTHORITY, Transition.NONE);
      check(
          follow.kind() != Signal.Kind.DISCONTINUITY,
          "7s lag recovery must never escalate to DISCONTINUITY at step " + i);
      if (follow == Signal.OK && recoveredAtStep < 0) {
        recoveredAtStep = i;
      }
      if (recoveredAtStep > 0) {
        check(follow == Signal.OK, "post-recovery packet " + i + " must remain Signal.OK");
      }
    }
    check(
        recoveredAtStep > 0 && recoveredAtStep <= 3,
        "7s extreme lag must self-heal within 3 frames, actual=" + recoveredAtStep);

    // 4c: Sustained 2000 u/s speedhack -> stably triggers SPEED and never resyncs
    var speedHack = newValidator(OPEN_WORLD, 0L, 0L);
    int speedHits = 0;
    for (int step = 1; step <= 15; step++) {
      long at = step * 100L;
      Signal sig =
          speedHack.observe(
              at, at, new Vec(step * 200.0, 0.0, 0.0), 0.0, DEFAULT_AUTHORITY, Transition.NONE);
      if (sig.kind() == Signal.Kind.SPEED || sig.kind() == Signal.Kind.DISCONTINUITY) {
        speedHits++;
      }
    }
    check(speedHits >= 8, "sustained 2000 u/s speedhack must stably trigger SPEED/DISCONTINUITY");

    // 4d: Repeated 3s lag within 15s cooldown -> second lag triggers SPEED/DISCONTINUITY
    var cooldownAbuse = newValidator(OPEN_WORLD, 0L, 0L);
    check(
        cooldownAbuse.observe(
                3_000L, 3_000L, new Vec(3_300.0, 0.0, 0.0), 0.0, DEFAULT_AUTHORITY, Transition.NONE)
            == Signal.OK,
        "first 3s lag consumes grace window");
    Signal secondLag =
        cooldownAbuse.observe(
            6_000L, 6_000L, new Vec(6_600.0, 0.0, 0.0), 0.0, DEFAULT_AUTHORITY, Transition.NONE);
    check(
        secondLag.kind() == Signal.Kind.SPEED || secondLag.kind() == Signal.Kind.DISCONTINUITY,
        "repeated 3s lag inside cooldown must trigger SPEED/DISCONTINUITY");

    // Instant teleport exceeding speed * rawDt immediately triggers DISCONTINUITY
    var lagTeleport = newValidator(OPEN_WORLD, 0L, 0L);
    Signal tp =
        lagTeleport.observe(
            3_000L, 3_000L, new Vec(6_000.0, 0.0, 0.0), 0.0, DEFAULT_AUTHORITY, Transition.NONE);
    check(tp.kind() == Signal.Kind.DISCONTINUITY, "3s lag teleport (>speed*rawDt) triggers DISCONTINUITY");

    // 4e: Wall-blocked lag never passes lag grace or shadow resync
    var blockedLag = newValidator(BLOCKED_WORLD, 0L, 0L);
    Signal blocked3s =
        blockedLag.observe(
            3_000L, 3_000L, new Vec(3_300.0, 0.0, 0.0), 0.0, DEFAULT_AUTHORITY, Transition.NONE);
    check(!blocked3s.allowedEvent(), "wall-blocked 3s lag must be rejected");
    for (int i = 1; i <= 5; i++) {
      long at = 3_000L + i * 100L;
      Signal follow =
          blockedLag.observe(
              at,
              at,
              new Vec(3_300.0 + i * 110.0, 0.0, 0.0),
              0.0,
              DEFAULT_AUTHORITY,
              Transition.NONE);
      check(!follow.allowedEvent(), "wall-blocked shadow trajectory must never resync");
    }
  }

  private static void verifyCase5LegitAdjacentPaths() throws Exception {
    // 5a: Legit short slope (y=0->6) + flat + jump (y=30) + land (y=6) -> 0 false positives
    Session shortSlope = newSession("fp-case5-short-slope", 9104, "legit_short_slope");
    try {
      check(
          FairPlayReportBridge.checkPosition(null, shortSlope, new float[] {0f, 0f, 0f}, 5000L)
              == Signal.OK,
          "short slope baseline ok");
      for (int step = 1; step <= 3; step++) {
        check(
            FairPlayReportBridge.checkPosition(
                    null, shortSlope, new float[] {step * 5f, step * 2f, 0f}, 5000L + step * 50L)
                == Signal.OK,
            "short slope step " + step + " ok");
      }
      check(
          FairPlayReportBridge.checkPosition(null, shortSlope, new float[] {20f, 6f, 0f}, 5200L)
              == Signal.OK,
          "short slope plateau ok");
      check(
          FairPlayReportBridge.checkPosition(null, shortSlope, new float[] {25f, 30f, 0f}, 5250L)
              == Signal.OK,
          "short slope jump ok");
      check(
          FairPlayReportBridge.checkPosition(null, shortSlope, new float[] {30f, 6f, 0f}, 5300L)
              == Signal.OK,
          "short slope landing ok");
    } finally {
      FairPlayReportBridge.clear(shortSlope);
    }

    // 5b: Gentle slope (Case 2C: 200 steps x=i*1.0, y=i*0.29) ok; stationary dy=+0.29 triggers FLIGHT
    Session gentleSlope = newSession("fp-case5-gentle-slope", 9105, "legit_gentle_slope");
    try {
      check(
          FairPlayReportBridge.checkPosition(null, gentleSlope, new float[] {0f, 0f, 0f}, 1000L)
              .allowedEvent(),
          "gentle slope baseline ok");
      for (int i = 1; i <= 200; i++) {
        check(
            FairPlayReportBridge.checkPosition(
                    null, gentleSlope, new float[] {i * 1.0f, i * 0.29f, 0f}, 1000L + i * 20L)
                .allowedEvent(),
            "Case 2C gentle slope step " + i + " ok");
      }
      // Excessive gentle slope past bounded cap eventually triggers FLIGHT
      int excessiveGentleFlight = 0;
      for (int i = 201; i <= 420; i++) {
        Signal sig =
            FairPlayReportBridge.checkPosition(
                null, gentleSlope, new float[] {i * 1.0f, i * 0.29f, 0f}, 1000L + i * 20L);
        if (sig.kind() == Signal.Kind.FLIGHT) {
          excessiveGentleFlight++;
          break;
        }
      }
      check(excessiveGentleFlight > 0, "unbounded gentle slope climb must still hit cap and FLIGHT");
    } finally {
      FairPlayReportBridge.clear(gentleSlope);
    }

    Session stationaryClimb = newSession("fp-case5-stationary-climb", 9106, "attacker_vert");
    try {
      check(
          FairPlayReportBridge.checkPosition(null, stationaryClimb, new float[] {0f, 0f, 0f}, 1000L)
              .allowedEvent(),
          "stationary climb baseline ok");
      Signal climbSig = Signal.OK;
      for (int i = 1; i <= 700; i++) {
        climbSig =
            FairPlayReportBridge.checkPosition(
                null, stationaryClimb, new float[] {0f, i * 0.29f, 0f}, 1000L + i * 20L);
        if (!climbSig.allowedEvent()) {
          break;
        }
      }
      check(climbSig.kind() == Signal.Kind.FLIGHT, "stationary dy=+0.29 climb must trigger FLIGHT");
    } finally {
      FairPlayReportBridge.clear(stationaryClimb);
    }

    // 5c: DASH / KNOCKBACK / BLINK mobility windows + post-expiry DISCONTINUITY
    Session mobility = newSession("fp-case5-mobility", 9107, "legit_mobility");
    try {
      check(
          FairPlayReportBridge.checkPosition(null, mobility, new float[] {0f, 0f, 0f}, 1000L)
              .allowedEvent(),
          "mobility baseline ok");
      FairPlayReportBridge.grantMobilityWindow(
          mobility, FairPlayReportBridge.MobilityKind.DASH, 1000L);
      Thread.sleep(200L);
      check(
          FairPlayReportBridge.checkPosition(null, mobility, new float[] {900f, 0f, 0f}, 1200L)
              .allowedEvent(),
          "DASH window displacement ok");

      FairPlayReportBridge.grantMobilityWindow(
          mobility, FairPlayReportBridge.MobilityKind.KNOCKBACK, 1000L);
      Thread.sleep(150L);
      check(
          FairPlayReportBridge.checkPosition(null, mobility, new float[] {1500f, 350f, 0f}, 1350L)
              .allowedEvent(),
          "KNOCKBACK window airborne displacement ok");

      FairPlayReportBridge.grantMobilityWindow(
          mobility, FairPlayReportBridge.MobilityKind.BLINK, 500L);
      Thread.sleep(20L);
      check(
          FairPlayReportBridge.checkPosition(null, mobility, new float[] {7500f, 0f, 0f}, 1370L)
              .allowedEvent(),
          "BLINK window teleport ok");

      FairPlayReportBridge.clearMobilityWindow(mobility);
      Signal afterClear =
          FairPlayReportBridge.checkPosition(null, mobility, new float[] {18000f, 0f, 0f}, 1390L);
      check(
          afterClear.kind() == Signal.Kind.DISCONTINUITY,
          "teleport after clearMobilityWindow must trigger DISCONTINUITY");
    } finally {
      FairPlayReportBridge.clear(mobility);
    }

    // 5d: 32-bit unsigned timestamp wrap (0xFFFFFFF0L -> 44L) -> Signal.OK
    var wrapValidator = newValidator(OPEN_WORLD, 1000L, 0xFFFF_FFF0L);
    check(
        wrapValidator.observe(1060L, 44L, new Vec(20.0, 0.0, 0.0), 0.0, DEFAULT_AUTHORITY, Transition.NONE)
            == Signal.OK,
        "u32 timestamp wrap must return Signal.OK");

    // 5e: Normal <100ms out-of-order packets -> Signal.OK
    var reorderValidator = newValidator(OPEN_WORLD, 100L, 5000L);
    check(
        reorderValidator.observe(150L, 4990L, Vec.ZERO, 0.0, DEFAULT_AUTHORITY, Transition.NONE)
            == Signal.OK,
        "10ms reorder must return Signal.OK");
    check(
        reorderValidator.observe(200L, 4920L, Vec.ZERO, 0.0, DEFAULT_AUTHORITY, Transition.NONE)
            == Signal.OK,
        "80ms reorder must return Signal.OK");
  }
}
