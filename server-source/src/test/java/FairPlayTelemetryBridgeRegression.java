import java.lang.reflect.Field;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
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
      verifyExtreme1e12TeleportClosureAndZeroChannelPollution();
      verifyRecordTelemetrySampleNoDoubleCount();
      verifyPauseTeleportInterception();
      verifyBurstAccelerationAndClockLeadCap();
      verifyObservationStreamAndSnapshotAtomicity();
      verifyConcurrentSamplingAndReview();
      System.out.println("PASS FairPlayTelemetryBridgeRegression assertions=" + assertions);
    } finally {
      FairPlayReportBridge.resetServerClockForTest();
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
    long[] simClockMs = {1_000_000L};
    FairPlayReportBridge.setServerClockMillisForTest(() -> simClockMs[0]);
    Session single = newSession("inv1-single", 1001);
    try {
      float x = 0.0f;
      for (int frame = 0; frame < 20; frame++) {
        simClockMs[0] += 16L;
        x += 8.0f; // ~480 units/sec at 60fps
        FairPlayReportBridge.checkPosition(null, single, new float[] {x, 0.0f, 0.0f}, frame * 16L);
      }
      ReviewFamily.Report at20 = FairPlayReportBridge.reviewActiveTelemetry();
      check(at20.streams() >= 1, "INV-1 20-frame stream active");
      check(at20.reviewStreams() == 0, "INV-1 20-frame normal 60fps reviewStreams==0, got " + at20);

      for (int frame = 20; frame < 200; frame++) {
        simClockMs[0] += 16L;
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
          simClockMs[0] += 16L;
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
      FairPlayReportBridge.resetServerClockForTest();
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

  private static Object sessionStateFor(Session session) throws Exception {
    Field statesField = FairPlayReportBridge.class.getDeclaredField("STATES");
    statesField.setAccessible(true);
    Map<?, ?> states = (Map<?, ?>) statesField.get(null);
    return states.get(session.id());
  }

  private static ObservationStream telemetryStreamFor(Session session) throws Exception {
    Object state = sessionStateFor(session);
    check(state != null, "SessionState present for " + session.id());
    Field telemetryField = state.getClass().getDeclaredField("telemetry");
    telemetryField.setAccessible(true);
    return (ObservationStream) telemetryField.get(state);
  }

  private static long telemetryLastEventNanosFor(Session session) throws Exception {
    Object state = sessionStateFor(session);
    check(state != null, "SessionState present for " + session.id());
    Field field = state.getClass().getDeclaredField("telemetryLastEventNanos");
    field.setAccessible(true);
    return field.getLong(state);
  }

  private static void verifyExtreme1e12TeleportClosureAndZeroChannelPollution() throws Exception {
    FairPlayReportBridge.clearArchivedTelemetry();
    Session session = newSession("case1-1e12-closure", 4101);
    try {
      for (int i = 0; i < 3; i++) {
        FairPlayReportBridge.checkPosition(
            null, session, new float[] {i * 5.0f, 0.0f, 0.0f}, i * 16L);
      }
      FairPlayReportBridge.checkPosition(null, session, new float[] {1.0e12f, 0.0f, 0.0f}, 48L);
      ReviewFamily.Report report = FairPlayReportBridge.reviewActiveTelemetry();
      check(report.reviewStreams() >= 1, "Case 1 1e12 teleport triggers reviewStreams>=1: " + report);
      long anomaliesAfterJump = FairPlayReportBridge.telemetryAnomalyCount(session);
      check(anomaliesAfterJump >= 1L, "Case 1 1e12 teleport increments telemetryAnomalyCount");

      ObservationStream stream = telemetryStreamFor(session);
      check(stream != null, "Case 1 telemetry stream exists");
      for (SequentialMonitor.Trace trace : stream.monitor().traces()) {
        if (trace.metric() == SplitCalibration.Metric.DPS
            || trace.metric() == SplitCalibration.Metric.YIELD) {
          check(
              trace.wald() == 0 && trace.page() == 0,
              "Case 1 DPS/YIELD untouched after 1e12 teleport: " + trace);
        }
      }

      FairPlayReportBridge.checkPosition(null, session, new float[] {1.0e12f, 0.0f, 0.0f}, 64L);
      check(
          FairPlayReportBridge.telemetryAnomalyCount(session) == anomaliesAfterJump,
          "Case 1 subsequent 1e12 standstill frame does not re-throw ArithmeticException");
    } finally {
      FairPlayReportBridge.clear(session);
      FairPlayReportBridge.clearArchivedTelemetry();
    }
  }

  private static void verifyRecordTelemetrySampleNoDoubleCount() {
    FairPlayReportBridge.clearArchivedTelemetry();
    Session session = newSession("case2-no-double-count", 4102);
    try {
      ObservationStream.Window normalWindow = new ObservationStream.Window(0.5, 500.0, 100.0);
      long t1 = 1_000_000_000L;
      MotionFilter.Frame normal =
          new MotionFilter.Frame(1, t1, t1, 20.0, new Vec(1.0, 0.0, 0.0), Vec.ZERO);
      Optional<MotionFilter.Innovation> res1 =
          FairPlayReportBridge.recordTelemetrySample(session, normal, normalWindow);
      check(res1.isPresent(), "Case 2 normal frame accepted");
      check(
          FairPlayReportBridge.telemetryObservations(session) == 1,
          "Case 2 observations==1 after normal frame");

      long t2 = t1 + 16_666_667L;
      MotionFilter.Frame jump =
          new MotionFilter.Frame(2, t2, t2, 20.0, new Vec(1.0e12, 0.0, 0.0), Vec.ZERO);
      Optional<MotionFilter.Innovation> res2 =
          FairPlayReportBridge.recordTelemetrySample(session, jump, normalWindow);
      check(res2.isEmpty(), "Case 2 1e12 jump rejected");
      check(
          FairPlayReportBridge.telemetryObservations(session) == 2,
          "Case 2 observations incremented once (1->2), got "
              + FairPlayReportBridge.telemetryObservations(session));
      check(
          FairPlayReportBridge.reviewActiveTelemetry().reviewStreams() >= 1,
          "Case 2 1e12 jump triggers reviewStreams>=1");
    } finally {
      FairPlayReportBridge.clear(session);
      FairPlayReportBridge.clearArchivedTelemetry();
    }
  }

  private static void verifyPauseTeleportInterception() throws Exception {
    FairPlayReportBridge.clearArchivedTelemetry();
    Session shortPause = newSession("case3-2s-pause-tp", 4103);
    try {
      for (int i = 0; i < 3; i++) {
        FairPlayReportBridge.checkPosition(
            null, shortPause, new float[] {i * 5.0f, 0.0f, 0.0f}, i * 16L);
      }
      int obsBefore = FairPlayReportBridge.telemetryObservations(shortPause);
      Thread.sleep(2050L);
      FairPlayReportBridge.checkPosition(
          null, shortPause, new float[] {50_000.0f, 0.0f, 0.0f}, 2100L);
      int obsAfter = FairPlayReportBridge.telemetryObservations(shortPause);
      check(
          obsAfter > obsBefore,
          "Case 3 2.05s pause teleport records observation: before=" + obsBefore + " after=" + obsAfter);
      check(
          FairPlayReportBridge.reviewActiveTelemetry().reviewStreams() >= 1,
          "Case 3 2.05s pause + 50,000 teleport triggers reviewStreams>=1");
    } finally {
      FairPlayReportBridge.clear(shortPause);
      FairPlayReportBridge.clearArchivedTelemetry();
    }

    long[] simClockMs = {2_000_000L};
    FairPlayReportBridge.setServerClockMillisForTest(() -> simClockMs[0]);
    Session longPauseTp = newSession("case3-11s-pause-tp", 4104);
    Session longPauseLegit = newSession("case3-11s-pause-legit", 4105);
    try {
      for (int i = 0; i < 3; i++) {
        simClockMs[0] += 16L;
        FairPlayReportBridge.checkPosition(
            null, longPauseTp, new float[] {i * 5.0f, 0.0f, 0.0f}, i * 16L);
      }
      simClockMs[0] += 11_000L;
      Signal tpSig =
          FairPlayReportBridge.checkPosition(
              null, longPauseTp, new float[] {50_000.0f, 0.0f, 0.0f}, 11_048L);
      check(
          tpSig.kind() == Signal.Kind.DISCONTINUITY,
          "Case 3 11s pause + 50,000 teleport yields DISCONTINUITY, got " + tpSig);
      check(
          FairPlayReportBridge.reviewActiveTelemetry().reviewStreams() >= 1,
          "Case 3 11s pause + 50,000 teleport triggers reviewStreams>=1");

      FairPlayReportBridge.clear(longPauseTp);
      FairPlayReportBridge.clearArchivedTelemetry();

      for (int i = 0; i < 3; i++) {
        simClockMs[0] += 16L;
        FairPlayReportBridge.checkPosition(
            null, longPauseLegit, new float[] {i * 5.0f, 0.0f, 0.0f}, i * 16L);
      }
      simClockMs[0] += 11_000L;
      FairPlayReportBridge.checkPosition(
          null, longPauseLegit, new float[] {15.0f, 0.0f, 0.0f}, 11_048L);
      check(
          FairPlayReportBridge.reviewActiveTelemetry().reviewStreams() == 0,
          "Case 3 11s pause + 5-unit move yields reviewStreams==0");
    } finally {
      FairPlayReportBridge.resetServerClockForTest();
      FairPlayReportBridge.clear(longPauseTp);
      FairPlayReportBridge.clear(longPauseLegit);
      FairPlayReportBridge.clearArchivedTelemetry();
    }
  }

  private static void verifyBurstAccelerationAndClockLeadCap() throws Exception {
    FairPlayReportBridge.resetServerClockForTest();
    FairPlayReportBridge.clearArchivedTelemetry();
    Session burst = newSession("case4-burst-accel", 4106);
    try {
      long startMs = System.currentTimeMillis();
      for (int i = 0; i < 200; i++) {
        FairPlayReportBridge.checkPosition(
            null, burst, new float[] {i * 8.0f, 0.0f, 0.0f}, i * 16L);
      }
      long nowNanos = System.currentTimeMillis() * 1_000_000L;
      long elapsedMs = System.currentTimeMillis() - startMs;
      long lastEventNanos = telemetryLastEventNanosFor(burst);
      long leadNanos = lastEventNanos - nowNanos;
      ReviewFamily.Report report = FairPlayReportBridge.reviewActiveTelemetry();
      check(
          report.reviewStreams() >= 1,
          "Case 4 burst 200 packets (" + elapsedMs + "ms) triggers reviewStreams>=1: " + report);
      check(
          leadNanos <= 300_000_000L,
          "Case 4 clock lead bounded <=300ms, got leadNanos=" + leadNanos);
    } finally {
      FairPlayReportBridge.clear(burst);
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
