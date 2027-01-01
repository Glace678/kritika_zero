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
      verifyObservationStreamAndSnapshotAtomicity();
      verifyConcurrentSamplingAndReview();
      verifyOutOfOrderFramesPreserveBusinessWindows();
      verifyLongPauseReanchorPreservesBusinessWindows();
      verifyFutureTimestampPoisoningDoesNotLockFilter();
      verifyZeroDamageAndGoldWindowsZeroFalsePositives();
      verifyNormalRateAndDirectStaleBudgetControls();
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

  private static void verifyOutOfOrderFramesPreserveBusinessWindows() {
    FairPlayReportBridge.clearArchivedTelemetry();
    Session session = newSession("ooo-window-fallback", 6001);
    try {
      long baseNanos = 1_000_000_000L;
      MotionFilter.Frame anchor =
          new MotionFilter.Frame(100L, baseNanos, baseNanos, 20.0, Vec.ZERO, Vec.ZERO);
      Optional<MotionFilter.Innovation> anchorRes =
          FairPlayReportBridge.recordTelemetrySample(
              session, anchor, new ObservationStream.Window(0.5, 100.0, 20.0));
      check(anchorRes.isPresent(), "用例1 锚点帧应被正常接受");

      ObservationStream.Window cheatWindow = new ObservationStream.Window(1.0, 1e9, 1e9);
      for (int i = 1; i <= 20; i++) {
        MotionFilter.Frame stale =
            new MotionFilter.Frame(
                50L, baseNanos - 50_000_000L, baseNanos + i * 1_000_000L, 20.0, Vec.ZERO, Vec.ZERO);
        Optional<MotionFilter.Innovation> res =
            FairPlayReportBridge.recordTelemetrySample(session, stale, cheatWindow);
        check(res.isEmpty(), "用例1 乱序运动帧应返回空 Innovation: i=" + i);
      }
      ReviewFamily.Report report = FairPlayReportBridge.reviewActiveTelemetry();
      check(
          report.reviewStreams() >= 1,
          "用例1 REPRO 5 乱序帧不得吞掉高伤害/高金币业务窗口: " + report);
    } finally {
      FairPlayReportBridge.clear(session);
      FairPlayReportBridge.clearArchivedTelemetry();
    }
  }

  private static void verifyLongPauseReanchorPreservesBusinessWindows() {
    FairPlayReportBridge.clearArchivedTelemetry();
    Session session = newSession("reanchor-window-fallback", 6002);
    try {
      long tNanos = 1_000_000_000L;
      MotionFilter.Frame anchor =
          new MotionFilter.Frame(1L, tNanos, tNanos, 20.0, Vec.ZERO, Vec.ZERO);
      check(
          FairPlayReportBridge.recordTelemetrySample(
                  session, anchor, new ObservationStream.Window(0.5, 100.0, 20.0))
              .isPresent(),
          "用例2 锚点帧应被接受");

      ObservationStream.Window cheatWindow = new ObservationStream.Window(15.0, 1e9, 1e9);
      for (int i = 2; i <= 21; i++) {
        tNanos += 15_000_000_000L;
        MotionFilter.Frame paused =
            new MotionFilter.Frame(i, tNanos, tNanos, 20.0, new Vec(i * 2.0, 0.0, 0.0), Vec.ZERO);
        Optional<MotionFilter.Innovation> res =
            FairPlayReportBridge.recordTelemetrySample(session, paused, cheatWindow);
        check(res.isEmpty(), "用例2 >10s 停顿重锚帧应返回空 Innovation: i=" + i);
      }
      ReviewFamily.Report report = FairPlayReportBridge.reviewActiveTelemetry();
      check(
          report.reviewStreams() >= 1,
          "用例2 >10s 合法停顿重锚不得吞掉业务窗口: " + report);
    } finally {
      FairPlayReportBridge.clear(session);
      FairPlayReportBridge.clearArchivedTelemetry();
    }
  }

  private static void verifyFutureTimestampPoisoningDoesNotLockFilter() {
    FairPlayReportBridge.clearArchivedTelemetry();
    Session session = newSession("future-ts-fence", 6003);
    try {
      long tNanos = 1_000_000_000L;
      MotionFilter.Frame anchor =
          new MotionFilter.Frame(1L, tNanos, tNanos, 20.0, Vec.ZERO, Vec.ZERO);
      check(
          FairPlayReportBridge.recordTelemetrySample(
                  session, anchor, new ObservationStream.Window(0.5, 100.0, 20.0))
              .isPresent(),
          "用例3 锚点帧应被接受");

      long poisonNanos = tNanos + 3_600_000_000_000L;
      MotionFilter.Frame poison =
          new MotionFilter.Frame(2L, poisonNanos, poisonNanos, 20.0, Vec.ZERO, Vec.ZERO);
      Optional<MotionFilter.Innovation> poisonRes =
          FairPlayReportBridge.recordTelemetrySample(
              session, poison, new ObservationStream.Window(1.0, 100.0, 20.0));
      check(poisonRes.isEmpty(), "用例3 单帧 +1h 未来时间戳应被围栏拦截");

      ObservationStream.Window cheatWindow = new ObservationStream.Window(1.0, 1e9, 1e9);
      for (int i = 3; i <= 22; i++) {
        tNanos += 100_000_000L;
        MotionFilter.Frame normal =
            new MotionFilter.Frame(i, tNanos, tNanos, 20.0, new Vec(i * 0.5, 0.0, 0.0), Vec.ZERO);
        Optional<MotionFilter.Innovation> res =
            FairPlayReportBridge.recordTelemetrySample(session, normal, cheatWindow);
        check(res.isPresent(), "用例3 投毒帧后的正常单调帧必须仍被 MotionFilter 接受: seq=" + i);
      }
      ReviewFamily.Report report = FairPlayReportBridge.reviewActiveTelemetry();
      check(
          report.reviewStreams() >= 1,
          "用例3 单帧 +1h 投毒后后续作弊窗口应稳定触发复核: " + report);
    } finally {
      FairPlayReportBridge.clear(session);
      FairPlayReportBridge.clearArchivedTelemetry();
    }
  }

  private static void verifyZeroDamageAndGoldWindowsZeroFalsePositives() {
    FairPlayReportBridge.clearArchivedTelemetry();
    Session session = newSession("zero-rate-no-fp", 6004);
    try {
      long tNanos = 1_000_000_000L;
      ObservationStream.Window zeroRateWindow = new ObservationStream.Window(0.5, 0.0, 0.0);
      for (int i = 1; i <= 50; i++) {
        tNanos += 100_000_000L;
        MotionFilter.Frame frame =
            new MotionFilter.Frame(i, tNanos, tNanos, 20.0, new Vec(i * 0.5, 0.0, 0.0), Vec.ZERO);
        check(
            FairPlayReportBridge.recordTelemetrySample(session, frame, zeroRateWindow).isPresent(),
            "用例4 零伤害/零金币正常帧应被接受: seq=" + i);
      }
      ReviewFamily.Report report = FairPlayReportBridge.reviewActiveTelemetry();
      check(report.reviewStreams() == 0, "用例4 零伤害/零金币 50 窗不得触发复核: " + report);
      check(report.observed() == 0, "用例4 零伤害/零金币 50 窗 observed 必须为 0: " + report);
    } finally {
      FairPlayReportBridge.clear(session);
      FairPlayReportBridge.clearArchivedTelemetry();
    }
  }

  private static void verifyNormalRateAndDirectStaleBudgetControls() {
    FairPlayReportBridge.clearArchivedTelemetry();
    Session session = newSession("normal-rate-control", 6005);
    try {
      long tNanos = 1_000_000_000L;
      ObservationStream.Window normalWindow = new ObservationStream.Window(0.5, 500.0, 100.0);
      for (int i = 1; i <= 50; i++) {
        tNanos += 100_000_000L;
        MotionFilter.Frame frame =
            new MotionFilter.Frame(i, tNanos, tNanos, 20.0, new Vec(i * 0.5, 0.0, 0.0), Vec.ZERO);
        check(
            FairPlayReportBridge.recordTelemetrySample(session, frame, normalWindow).isPresent(),
            "用例5 正常速率帧应被接受: seq=" + i);
      }
      ReviewFamily.Report report = FairPlayReportBridge.reviewActiveTelemetry();
      check(report.reviewStreams() == 0, "用例5 正常速率 50 窗应保持 reviewStreams==0: " + report);

      // 相同滞后帧重复重放不得刷爆 HORIZON
      MotionFilter.Frame repeatedStale =
          new MotionFilter.Frame(1L, 1_000_000_000L, 1_000_000_000L, 20.0, Vec.ZERO, Vec.ZERO);
      int obsBeforeFlood = FairPlayReportBridge.telemetryObservations(session);
      for (int i = 0; i < 100; i++) {
        FairPlayReportBridge.recordTelemetrySample(session, repeatedStale, normalWindow);
      }
      int obsAfterFlood = FairPlayReportBridge.telemetryObservations(session);
      check(
          obsAfterFlood - obsBeforeFlood <= 16,
          "用例5 完全相同滞后帧重复重放须受去重上限约束: delta=" + (obsAfterFlood - obsBeforeFlood));
    } finally {
      FairPlayReportBridge.clear(session);
      FairPlayReportBridge.clearArchivedTelemetry();
    }

    // 直接调用 ObservationStream.add(stale, window) 保持既有重复帧预算契约
    SplitCalibration.Trainer trainer = new SplitCalibration.Trainer("stale-budget");
    for (int i = 0; i < SplitCalibration.SIZE; i++) {
      double u = (i + 1.0) / (SplitCalibration.SIZE + 1.0);
      trainer.add(new SplitCalibration.Reading(u * 10.0, 0.05 + u, u * 5000.0, u * 1000.0));
    }
    ObservationStream stream =
        new ObservationStream(
            trainer.freeze(), new MotionFilter.Dynamics(32.0, 0.002, 1.0), Vec.ZERO, Vec.ZERO, 0L);
    MotionFilter.Frame anchor =
        new MotionFilter.Frame(10L, 100_000_000L, 260_000_000L, 160.0, Vec.ZERO, Vec.ZERO);
    check(
        stream.add(anchor, new ObservationStream.Window(0.5, 500.0, 100.0)).isPresent(),
        "用例5 直接流锚点帧应被接受");
    for (int i = 1; i <= 20; i++) {
      MotionFilter.Frame stale =
          new MotionFilter.Frame(5L, 50_000_000L, 260_000_000L + i, 160.0, Vec.ZERO, Vec.ZERO);
      check(
          stream.add(stale, new ObservationStream.Window(1.0, 1e9, 1e9)).isEmpty(),
          "用例5 直接流重复旧帧应被拒收: i=" + i);
    }
    check(stream.monitor().observations() == 1, "用例5 直接流重复旧帧不得消耗 observations 预算");
    check(stream.droppedFrames() == 20L, "用例5 直接流重复旧帧须全部计入 droppedFrames");
  }
}
