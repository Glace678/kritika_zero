import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import org.jfzr.fairplay.FairPlayReportBridge;
import org.jfzr.fairplay.Signal;
import org.jfzr.fairplay.telemetry.MotionFilter;
import org.jfzr.fairplay.telemetry.ObservationStream;
import org.jfzr.fairplay.telemetry.ReviewFamily;
import org.jfzr.fairplay.telemetry.SequentialMonitor;
import org.jfzr.fairplay.telemetry.SplitCalibration;
import org.jfzr.physics.Vec;
import org.jfzr.session.Session;

/**
 * Adversarial and zero-false-positive regression for FairPlayReportBridge per-channel position
 * telemetry, bounded snapshot archiving, extreme teleport closure, concurrency safety, and
 * ObservationStream.add atomicity.
 */
public final class FairPlayTelemetryBridgeRegression {
  private static int assertions;

  private static void check(boolean condition, String label) {
    if (!condition) {
      throw new AssertionError("FAIL: " + label);
    }
    assertions++;
  }

  private static Session newSession(String id, int charId) {
    Session session = new Session(id, null, null);
    session.characterId(charId);
    session.account("acc_" + id);
    return session;
  }

  public static void main(String[] args) throws Exception {
    String prevSampling = System.getProperty(FairPlayReportBridge.TELEMETRY_SAMPLING_PROP);
    System.setProperty(FairPlayReportBridge.TELEMETRY_SAMPLING_PROP, "true");
    try {
      verifyInv1ZeroFalsePositives();
      verifyInv2PauseHorizonAndClearPersistence();
      verifyInv3ExtremeTeleportClosure();
      verifyWarpMetricScaleConsistency();
      verifyActionTurnStrafeZeroFalsePositives();
      verifyArithmeticExceptionReanchorNoCascade();
      verifyObservationStreamAndSnapshotAtomicity();
      verifyConcurrentSamplingAndReview();
      System.out.println("PASS FairPlayTelemetryBridgeRegression assertions=" + assertions);
    } finally {
      FairPlayReportBridge.clearArchivedTelemetry();
      if (prevSampling == null) {
        System.clearProperty(FairPlayReportBridge.TELEMETRY_SAMPLING_PROP);
      } else {
        System.setProperty(FairPlayReportBridge.TELEMETRY_SAMPLING_PROP, prevSampling);
      }
    }
  }

  private static void verifyInv1ZeroFalsePositives() {
    FairPlayReportBridge.clearArchivedTelemetry();
    Session single = newSession("inv1-single", 1001);
    try {
      float x = 0.0f;
      for (int frame = 0; frame < 20; frame++) {
        x += 8.0f; // ~480 units/sec at 60fps
        FairPlayReportBridge.checkPosition(null, single, new float[] {x, 0.0f, 0.0f}, frame * 16L);
      }
      ReviewFamily.Report at20 = FairPlayReportBridge.reviewActiveTelemetry();
      check(at20.streams() >= 1, "INV-1 20-frame stream active");
      check(at20.reviewStreams() == 0, "INV-1 20-frame normal 60fps reviewStreams==0, got " + at20);

      for (int frame = 20; frame < 200; frame++) {
        if (frame % 40 < 10) {
          // Standstill frames (motion innovation = 0.0)
        } else {
          x += 10.0f; // ~600 units/sec at 60fps
        }
        FairPlayReportBridge.checkPosition(null, single, new float[] {x, 0.0f, 0.0f}, frame * 16L);
      }
      ReviewFamily.Report at200 = FairPlayReportBridge.reviewActiveTelemetry();
      check(
          at200.reviewStreams() == 0,
          "INV-1 200-frame normal 60fps + standstill reviewStreams==0, got " + at200);
    } finally {
      FairPlayReportBridge.clear(single);
      FairPlayReportBridge.clearArchivedTelemetry();
    }

    // 500-actor normal movement simulation
    List<Session> cohort = new ArrayList<>(500);
    try {
      for (int actor = 0; actor < 500; actor++) {
        Session s = newSession("inv1-actor-" + actor, 2000 + actor);
        cohort.add(s);
        float step = (actor % 5 == 0) ? 0.0f : (2.0f + (actor % 10) * 1.0f);
        float x = 0.0f;
        for (int f = 0; f < 30; f++) {
          x += step;
          FairPlayReportBridge.checkPosition(null, s, new float[] {x, 0.0f, 0.0f}, f * 16L);
        }
      }
      ReviewFamily.Report cohortReport = FairPlayReportBridge.reviewActiveTelemetry();
      check(cohortReport.streams() == 500, "INV-1 500-actor streams active: " + cohortReport);
      check(
          cohortReport.reviewStreams() == 0,
          "INV-1 500-actor normal movement reviewStreams==0, got " + cohortReport);
    } finally {
      for (Session s : cohort) {
        FairPlayReportBridge.clear(s);
      }
      FairPlayReportBridge.clearArchivedTelemetry();
    }
  }

  private static void verifyInv2PauseHorizonAndClearPersistence() throws Exception {
    FairPlayReportBridge.clearArchivedTelemetry();
    Session session = newSession("inv2-evader", 3001);
    try {
      // Seed normal frames then trigger review via extreme teleport
      for (int i = 0; i < 6; i++) {
        FairPlayReportBridge.checkPosition(
            null, session, new float[] {-100_000.0f + i * 5.0f, 0.0f, 0.0f}, i * 16L);
      }
      FairPlayReportBridge.checkPosition(
          null, session, new float[] {100_000.0f, 0.0f, 0.0f}, 6 * 16L);
      ReviewFamily.Report beforePause = FairPlayReportBridge.reviewActiveTelemetry();
      check(
          beforePause.reviewStreams() >= 1,
          "INV-2 pre-pause review triggered: " + beforePause);

      // (a) Pause > 2.0s (exceeds 1.9s threshold) and send another position packet
      Thread.sleep(2100L);
      FairPlayReportBridge.checkPosition(
          null, session, new float[] {100_000.0f, 0.0f, 0.0f}, 2200L);
      ReviewFamily.Report afterPause = FairPlayReportBridge.reviewActiveTelemetry();
      check(
          afterPause.reviewStreams() >= beforePause.reviewStreams(),
          "INV-2(a) review preserved after >1.9s pause: before="
              + beforePause
              + " after="
              + afterPause);

      // (b) Push observations past SequentialMonitor.HORIZON (4096) to force rollover
      long clientMs = 2216L;
      for (int i = 0; i < SequentialMonitor.HORIZON + 10; i++) {
        clientMs += 16L;
        FairPlayReportBridge.checkPosition(
            null, session, new float[] {99_000.0f, 0.0f, 0.0f}, clientMs);
      }
      ReviewFamily.Report afterHorizon = FairPlayReportBridge.reviewActiveTelemetry();
      check(
          afterHorizon.reviewStreams() >= beforePause.reviewStreams(),
          "INV-2(b) review preserved after HORIZON rollover: before="
              + beforePause
              + " after="
              + afterHorizon);

      // Trigger review again on the new epoch, then test (c) clear(session)
      FairPlayReportBridge.checkPosition(
          null, session, new float[] {-100_000.0f, 0.0f, 0.0f}, clientMs + 16L);
      FairPlayReportBridge.checkPosition(
          null, session, new float[] {100_000.0f, 0.0f, 0.0f}, clientMs + 32L);
      ReviewFamily.Report beforeClear = FairPlayReportBridge.reviewActiveTelemetry();
      check(beforeClear.reviewStreams() >= 1, "INV-2(c) review active before clear");

      FairPlayReportBridge.clear(session);
      ReviewFamily.Report afterClear = FairPlayReportBridge.reviewActiveTelemetry();
      check(
          afterClear.reviewStreams() >= beforePause.reviewStreams(),
          "INV-2(c) review preserved after clear(session): before="
              + beforeClear
              + " after="
              + afterClear);
    } finally {
      FairPlayReportBridge.clear(session);
      FairPlayReportBridge.clearArchivedTelemetry();
    }
  }

  private static void verifyInv3ExtremeTeleportClosure() {
    FairPlayReportBridge.clearArchivedTelemetry();
    // (a) Via checkPosition (samplePositionTelemetry)
    Session posSession = newSession("inv3-pos-teleport", 4001);
    try {
      for (int i = 0; i < 6; i++) {
        FairPlayReportBridge.checkPosition(
            null, posSession, new float[] {-100_000.0f + i * 2.0f, 0.0f, 0.0f}, i * 16L);
      }
      FairPlayReportBridge.checkPosition(
          null, posSession, new float[] {100_000.0f, 0.0f, 0.0f}, 96L);
      ReviewFamily.Report report = FairPlayReportBridge.reviewActiveTelemetry();
      check(report.reviewStreams() > 0, "INV-3(a) checkPosition extreme teleport detected: " + report);

      // Subsequent normal frames continue cleanly
      for (int i = 0; i < 10; i++) {
        FairPlayReportBridge.checkPosition(
            null, posSession, new float[] {100_000.0f - i * 2.0f, 0.0f, 0.0f}, 112L + i * 16L);
      }
      ReviewFamily.Report afterNormal = FairPlayReportBridge.reviewActiveTelemetry();
      check(
          afterNormal.reviewStreams() > 0,
          "INV-3(a) subsequent normal frames keep filter stable and retain review: " + afterNormal);
    } finally {
      FairPlayReportBridge.clear(posSession);
      FairPlayReportBridge.clearArchivedTelemetry();
    }

    // (b) Via recordTelemetrySample
    Session sampleSession = newSession("inv3-sample-teleport", 4002);
    try {
      ObservationStream.Window normalWindow = new ObservationStream.Window(0.5, 500.0, 100.0);
      long baseNanos = 1_000_000_000L;
      for (int i = 1; i <= 6; i++) {
        long t = baseNanos + i * 16_666_667L;
        MotionFilter.Frame f =
            new MotionFilter.Frame(i, t, t, 20.0, new Vec(-100_000.0 + i, 0.0, 0.0), Vec.ZERO);
        Optional<MotionFilter.Innovation> res =
            FairPlayReportBridge.recordTelemetrySample(sampleSession, f, normalWindow);
        check(res.isPresent(), "INV-3(b) normal seed frame " + i + " accepted");
      }
      long jumpTime = baseNanos + 7 * 16_666_667L;
      MotionFilter.Frame jump =
          new MotionFilter.Frame(7, jumpTime, jumpTime, 20.0, new Vec(100_000.0, 0.0, 0.0), Vec.ZERO);
      Optional<MotionFilter.Innovation> jumpRes =
          FairPlayReportBridge.recordTelemetrySample(sampleSession, jump, normalWindow);
      check(jumpRes.isEmpty(), "INV-3(b) extreme jump innovation rejected");
      ReviewFamily.Report report = FairPlayReportBridge.reviewActiveTelemetry();
      check(
          report.reviewStreams() > 0,
          "INV-3(b) recordTelemetrySample extreme teleport recorded: " + report);

      long nextTime = baseNanos + 8 * 16_666_667L;
      MotionFilter.Frame next =
          new MotionFilter.Frame(8, nextTime, nextTime, 20.0, new Vec(100_000.0, 0.0, 0.0), Vec.ZERO);
      Optional<MotionFilter.Innovation> nextRes =
          FairPlayReportBridge.recordTelemetrySample(sampleSession, next, normalWindow);
      check(nextRes.isPresent(), "INV-3(b) subsequent normal frame accepted after epoch reset");
    } finally {
      FairPlayReportBridge.clear(sampleSession);
      FairPlayReportBridge.clearArchivedTelemetry();
    }
  }

  private static void verifyWarpMetricScaleConsistency() {
    FairPlayReportBridge.clearArchivedTelemetry();
    // (1) 合法传送至 SAFE_BOUNDS 边界 (100_000, 0, 0) 后静止 10 帧，零 DISCONTINUITY 且零复核
    Session boundarySession = newSession("warp-boundary", 6001);
    try {
      Signal seed =
          FairPlayReportBridge.checkPosition(
              null, boundarySession, new float[] {0.0f, 0.0f, 0.0f}, 0L);
      check(seed.allowedEvent(), "warp boundary seed allowed");
      FairPlayReportBridge.recordWarp(boundarySession, new float[] {100_000.0f, 0.0f, 0.0f});
      for (int i = 1; i <= 10; i++) {
        Signal s =
            FairPlayReportBridge.checkPosition(
                null, boundarySession, new float[] {100_000.0f, 0.0f, 0.0f}, i * 16L);
        check(
            s.allowedEvent() && s.kind() == Signal.Kind.OK,
            "warp(100_000) standstill frame " + i + " expected OK, got " + s);
      }
      check(
          FairPlayReportBridge.telemetryAnomalyCount(boundarySession) == 0L,
          "warp(100_000) standstill anomalyCount==0");
      ReviewFamily.Report boundaryReport = FairPlayReportBridge.reviewActiveTelemetry();
      check(
          boundaryReport.reviewStreams() == 0,
          "warp(100_000) standstill reviewStreams==0, got " + boundaryReport);
    } finally {
      FairPlayReportBridge.clear(boundarySession);
      FairPlayReportBridge.clearArchivedTelemetry();
    }

    // (2) 连续 12 次合法中等坐标传送 (1000..12000) 且每次传送后静止采样，零告警且零复核
    Session chainSession = newSession("warp-chain", 6002);
    try {
      Signal seed =
          FairPlayReportBridge.checkPosition(null, chainSession, new float[] {0.0f, 0.0f, 0.0f}, 0L);
      check(seed.allowedEvent(), "warp chain seed allowed");
      long clientMs = 16L;
      for (int step = 1; step <= 12; step++) {
        float x = step * 1000.0f;
        FairPlayReportBridge.recordWarp(chainSession, new float[] {x, 0.0f, 0.0f});
        for (int hold = 0; hold < 3; hold++) {
          Signal s =
              FairPlayReportBridge.checkPosition(
                  null, chainSession, new float[] {x, 0.0f, 0.0f}, clientMs);
          clientMs += 16L;
          check(
              s.allowedEvent() && s.kind() == Signal.Kind.OK,
              "warp chain step=" + step + " hold=" + hold + " expected OK, got " + s);
        }
      }
      check(
          FairPlayReportBridge.telemetryAnomalyCount(chainSession) == 0L,
          "warp chain anomalyCount==0");
      ReviewFamily.Report chainReport = FairPlayReportBridge.reviewActiveTelemetry();
      check(
          chainReport.reviewStreams() == 0,
          "warp chain 12 warps reviewStreams==0, got " + chainReport);
    } finally {
      FairPlayReportBridge.clear(chainSession);
      FairPlayReportBridge.clearArchivedTelemetry();
    }
  }

  private static void verifyActionTurnStrafeZeroFalsePositives() throws InterruptedException {
    // 60fps (16ms/frame) 下 300 units/s (4.8u/frame) 与 600 units/s (9.6u/frame) 每 5 帧折返走位 200 帧
    float[] stepsPerFrame = new float[] {4.8f, 9.6f};
    for (int idx = 0; idx < stepsPerFrame.length; idx++) {
      FairPlayReportBridge.clearArchivedTelemetry();
      float step = stepsPerFrame[idx];
      Session strafeSession = newSession("turn-strafe-" + idx, 6100 + idx);
      try {
        float x = 0.0f;
        float dir = 1.0f;
        int movementViolations = 0;
        long startMs = System.currentTimeMillis();
        for (int frame = 0; frame < 200; frame++) {
          if (frame > 0) {
            Thread.sleep(16L);
            if (frame % 5 == 0) {
              dir = -dir;
            }
            x += step * dir;
          }
          long clientMs = Math.max(frame * 16L, System.currentTimeMillis() - startMs);
          Signal s =
              FairPlayReportBridge.checkPosition(
                  null, strafeSession, new float[] {x, 0.0f, 0.0f}, clientMs);
          if (!s.allowedEvent()) {
            movementViolations++;
          }
        }
        check(
            movementViolations == 0,
            "60fps turn-strafe step=" + step + " expected 0 violations, got " + movementViolations);
        check(
            FairPlayReportBridge.telemetryAnomalyCount(strafeSession) == 0L,
            "60fps turn-strafe step=" + step + " anomalyCount==0");
        ReviewFamily.Report report = FairPlayReportBridge.reviewActiveTelemetry();
        check(
            report.reviewStreams() == 0,
            "60fps turn-strafe step=" + step + " reviewStreams==0, got " + report);
      } finally {
        FairPlayReportBridge.clear(strafeSession);
        FairPlayReportBridge.clearArchivedTelemetry();
      }
    }
  }

  private static void verifyArithmeticExceptionReanchorNoCascade() {
    FairPlayReportBridge.clearArchivedTelemetry();
    Session session = newSession("ekf-reanchor", 6201);
    try {
      Signal seed =
          FairPlayReportBridge.checkPosition(null, session, new float[] {0.0f, 0.0f, 0.0f}, 0L);
      check(seed.allowedEvent(), "reanchor seed allowed");

      // 注入超大有限坐标触发 EKF MAX_POSTERIOR_SPEED ArithmeticException
      FairPlayReportBridge.checkPosition(null, session, new float[] {1.0e10f, 0.0f, 0.0f}, 16L);
      check(
          FairPlayReportBridge.telemetryAnomalyCount(session) == 1L,
          "EKF ArithmeticException recorded exactly once on jump frame");
      ReviewFamily.Report afterJump = FairPlayReportBridge.reviewActiveTelemetry();
      check(
          afterJump.reviewStreams() > 0,
          "EKF ArithmeticException triggers reviewStreams>0, got " + afterJump);

      // 紧跟 5 帧原地静止采样，滤波器已重锚，不得级联触发新的 ArithmeticException/DISCONTINUITY(85)
      for (int i = 1; i <= 5; i++) {
        Signal s =
            FairPlayReportBridge.checkPosition(
                null, session, new float[] {1.0e10f, 0.0f, 0.0f}, 16L + i * 16L);
        check(
            s.kind() != Signal.Kind.DISCONTINUITY,
            "post-exception standstill frame " + i + " must not cascade DISCONTINUITY, got " + s);
      }
      check(
          FairPlayReportBridge.telemetryAnomalyCount(session) == 1L,
          "post-exception standstill frames must not increment anomalyCount, got "
              + FairPlayReportBridge.telemetryAnomalyCount(session));

      // 随后合法传送回安全区静止，同样保持零新增异常且保留既有复核标记
      FairPlayReportBridge.recordWarp(session, new float[] {0.0f, 0.0f, 0.0f});
      for (int i = 1; i <= 5; i++) {
        Signal s =
            FairPlayReportBridge.checkPosition(
                null, session, new float[] {0.0f, 0.0f, 0.0f}, 112L + i * 16L);
        check(
            s.allowedEvent() && s.kind() == Signal.Kind.OK,
            "post-reanchor warp standstill frame " + i + " expected OK, got " + s);
      }
      check(
          FairPlayReportBridge.telemetryAnomalyCount(session) == 1L,
          "post-reanchor warp standstill anomalyCount stays 1");
      ReviewFamily.Report afterRecovery = FairPlayReportBridge.reviewActiveTelemetry();
      check(
          afterRecovery.reviewStreams() > 0,
          "reanchor preserves existing monitor reviewStreams>0, got " + afterRecovery);
    } finally {
      FairPlayReportBridge.clear(session);
      FairPlayReportBridge.clearArchivedTelemetry();
    }
  }

  private static void verifyObservationStreamAndSnapshotAtomicity() {
    SplitCalibration.Trainer trainer = new SplitCalibration.Trainer("atomicity");
    for (int i = 0; i < SplitCalibration.SIZE; i++) {
      trainer.add(new SplitCalibration.Reading(0.0, 1.0, 2.0, 3.0));
    }
    SplitCalibration cal = trainer.freeze();
    ObservationStream stream =
        new ObservationStream(cal, new MotionFilter.Dynamics(32.0, 0.0, 1.0), Vec.ZERO, Vec.ZERO, 0L);

    MotionFilter.Frame f1 = new MotionFilter.Frame(1, 16_666_667L, 16_666_667L, 20.0, Vec.ZERO, Vec.ZERO);
    boolean threwNullWindow = false;
    try {
      stream.add(f1, null);
    } catch (IllegalStateException expected) {
      threwNullWindow = true;
    }
    check(threwNullWindow, "ObservationStream.add(f1, null) throws IllegalStateException");
    check(
        stream.add(f1, new ObservationStream.Window(1.0, 2.0, 3.0)).isPresent(),
        "ObservationStream.add(f1, null) did not advance MotionFilter");

    boolean threwInvalidInterval = false;
    MotionFilter.Frame f2 = new MotionFilter.Frame(2, 33_333_334L, 33_333_334L, 20.0, Vec.ZERO, Vec.ZERO);
    try {
      stream.addMotionOnly(f2, -1.0);
    } catch (IllegalArgumentException expected) {
      threwInvalidInterval = true;
    }
    check(threwInvalidInterval, "ObservationStream.addMotionOnly rejects negative interval");
    check(
        stream.addMotionOnly(f2, 1.0).isPresent(),
        "ObservationStream.addMotionOnly failure did not advance MotionFilter");

    // Exhaust HORIZON and verify filter is not advanced on overflow
    for (int seq = 3; seq <= SequentialMonitor.HORIZON; seq++) {
      long t = seq * 16_666_667L;
      MotionFilter.Frame f = new MotionFilter.Frame(seq, t, t, 20.0, Vec.ZERO, Vec.ZERO);
      check(stream.addMotionOnly(f, 1.0).isPresent(), "fill horizon seq=" + seq);
    }
    check(stream.monitor().observations() == SequentialMonitor.HORIZON, "horizon reached");
    boolean threwHorizon = false;
    try {
      long t = (SequentialMonitor.HORIZON + 1L) * 16_666_667L;
      stream.add(
          new MotionFilter.Frame(SequentialMonitor.HORIZON + 1L, t, t, 20.0, Vec.ZERO, Vec.ZERO),
          new ObservationStream.Window(1.0, 2.0, 3.0));
    } catch (IllegalStateException expected) {
      threwHorizon = true;
    }
    check(threwHorizon, "ObservationStream.add rejects sample after HORIZON");

    // Verify SequentialMonitor.snapshot() immutability
    SequentialMonitor snap = stream.monitor().snapshot();
    check(snap.observations() == SequentialMonitor.HORIZON, "snapshot preserves observations");
    boolean threwFrozen = false;
    try {
      snap.addMotionOnly("atomicity", 0.0, 1.0);
    } catch (IllegalStateException expected) {
      threwFrozen = true;
    }
    check(threwFrozen, "snapshot rejects mutation");
  }

  private static void verifyConcurrentSamplingAndReview() throws Exception {
    FairPlayReportBridge.clearArchivedTelemetry();
    int writerThreads = 4;
    int readerThreads = 2;
    int iterations = 1200;
    List<Session> sessions = new ArrayList<>();
    for (int i = 0; i < writerThreads; i++) {
      sessions.add(newSession("conc-" + i, 5000 + i));
    }
    CountDownLatch start = new CountDownLatch(1);
    ConcurrentLinkedQueue<Throwable> errors = new ConcurrentLinkedQueue<>();
    ExecutorService pool = Executors.newFixedThreadPool(writerThreads + readerThreads);
    List<Future<?>> futures = new ArrayList<>();
    try {
      for (int w = 0; w < writerThreads; w++) {
        final int idx = w;
        final Session s = sessions.get(idx);
        futures.add(
            pool.submit(
                () -> {
                  try {
                    start.await(10, TimeUnit.SECONDS);
                    ObservationStream.Window win = new ObservationStream.Window(0.5, 500.0, 100.0);
                    for (int iter = 1; iter <= iterations; iter++) {
                      if (idx % 2 == 0) {
                        FairPlayReportBridge.checkPosition(
                            null, s, new float[] {iter * 4.0f, 0.0f, 0.0f}, iter * 16L);
                      } else {
                        long t = 1_000_000_000L + iter * 16_666_667L;
                        MotionFilter.Frame f =
                            new MotionFilter.Frame(
                                iter, t, t, 20.0, new Vec(iter * 2.0, 0.0, 0.0), Vec.ZERO);
                        FairPlayReportBridge.recordTelemetrySample(s, f, win);
                      }
                    }
                  } catch (Throwable ex) {
                    errors.add(ex);
                  }
                }));
      }
      for (int r = 0; r < readerThreads; r++) {
        futures.add(
            pool.submit(
                () -> {
                  try {
                    start.await(10, TimeUnit.SECONDS);
                    for (int iter = 0; iter < iterations; iter++) {
                      ReviewFamily.Report report = FairPlayReportBridge.reviewActiveTelemetry();
                      if (report.streams() < 0 || report.reviewStreams() < 0) {
                        throw new AssertionError("Negative report counts: " + report);
                      }
                    }
                  } catch (Throwable ex) {
                    errors.add(ex);
                  }
                }));
      }
      start.countDown();
      for (Future<?> f : futures) {
        f.get(60, TimeUnit.SECONDS);
      }
      check(errors.isEmpty(), "Concurrent sampling + review errors: " + errors);
    } finally {
      pool.shutdownNow();
      for (Session s : sessions) {
        FairPlayReportBridge.clear(s);
      }
      FairPlayReportBridge.clearArchivedTelemetry();
    }
  }
}
