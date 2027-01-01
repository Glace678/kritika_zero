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
      verifyDisconnectSingleCountReconnectDosAndCleanupIsolation();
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

  private static void triggerReviewedTelemetry(Session session, long baseNanos) {
    ObservationStream.Window extremeWindow =
        new ObservationStream.Window(0.0001, 999_999.0, 999_999.0);
    for (int step = 1; step <= 12; step++) {
      long eventNanos = baseNanos + step * 16_666_667L;
      MotionFilter.Frame frame =
          new MotionFilter.Frame(
              step,
              eventNanos,
              eventNanos,
              20.0,
              new Vec(step * 5000.0, 0.0, 0.0),
              Vec.ZERO);
      FairPlayReportBridge.recordTelemetrySample(session, frame, extremeWindow);
    }
  }

  private static void verifyDisconnectSingleCountReconnectDosAndCleanupIsolation() {
    FairPlayReportBridge.clearArchivedTelemetry();
    long baseNanos = 1_000_000_000L;

    // Case 1: Disconnect does not double-count a reviewed stream (< HORIZON)
    Session singleFlagged = newSession("disconnect-single", 6001);
    try {
      triggerReviewedTelemetry(singleFlagged, baseNanos);
      check(
          FairPlayReportBridge.telemetryObservations(singleFlagged) < SequentialMonitor.HORIZON,
          "Case 1 flagged session observations < HORIZON");
      ReviewFamily.Report beforeClear = FairPlayReportBridge.reviewActiveTelemetry();
      check(
          beforeClear.reviewStreams() == 1 && beforeClear.streams() == 1,
          "Case 1 before clear expects streams==1, reviewStreams==1, got " + beforeClear);

      FairPlayReportBridge.clear(singleFlagged);
      ReviewFamily.Report afterClear = FairPlayReportBridge.reviewActiveTelemetry();
      check(
          afterClear.reviewStreams() == 1 && afterClear.streams() == 1,
          "Case 1 after clear expects streams==1, reviewStreams==1 (no double-count), got "
              + afterClear);
    } finally {
      FairPlayReportBridge.clear(singleFlagged);
      FairPlayReportBridge.clearArchivedTelemetry();
    }

    // Case 2: 2005 reconnect/disconnect cycles cannot fill 2000 archive slots or evict others
    List<Session> normalSessions = new ArrayList<>(10);
    Session archivedCheater = newSession("dos-other-cheater", 7001);
    try {
      ObservationStream.Window normalWindow = new ObservationStream.Window(0.5, 500.0, 100.0);
      for (int i = 0; i < 10; i++) {
        Session normal = newSession("dos-normal-" + i, 7100 + i);
        normalSessions.add(normal);
        for (int step = 1; step <= 5; step++) {
          long t = baseNanos + step * 16_666_667L;
          MotionFilter.Frame f =
              new MotionFilter.Frame(step, t, t, 20.0, new Vec(step * 0.5, 0.0, 0.0), Vec.ZERO);
          FairPlayReportBridge.recordTelemetrySample(normal, f, normalWindow);
        }
      }

      // Archive one other flagged cheater by reaching HORIZON then clearing
      triggerReviewedTelemetry(archivedCheater, baseNanos);
      for (int step = 13; step <= SequentialMonitor.HORIZON; step++) {
        long t = baseNanos + step * 16_666_667L;
        MotionFilter.Frame f =
            new MotionFilter.Frame(step, t, t, 20.0, new Vec(step * 0.5, 0.0, 0.0), Vec.ZERO);
        FairPlayReportBridge.recordTelemetrySample(archivedCheater, f, normalWindow);
      }
      FairPlayReportBridge.clear(archivedCheater);

      // Single attacker account reconnects, samples, and disconnects 2005 times
      for (int cycle = 0; cycle < 2005; cycle++) {
        Session attacker = new Session("dos-attacker-session-" + cycle, null, null);
        attacker.characterId(7900);
        attacker.account("acc_dos_attacker");
        long cycleBase = baseNanos + (cycle + 1L) * 1_000_000_000L;
        if (cycle == 0) {
          triggerReviewedTelemetry(attacker, cycleBase);
        } else {
          MotionFilter.Frame f =
              new MotionFilter.Frame(1L, cycleBase, cycleBase, 20.0, Vec.ZERO, Vec.ZERO);
          FairPlayReportBridge.recordTelemetrySample(attacker, f, normalWindow);
        }
        FairPlayReportBridge.clear(attacker);
      }

      FairPlayReportBridge.TelemetryAuditSnapshot snapshot =
          FairPlayReportBridge.reviewActiveTelemetryDetailed();
      check(
          snapshot.totalActiveStreams() == 12,
          "Case 2 totalActiveStreams==12 after 2005 reconnects, got " + snapshot);
      check(
          snapshot.report().reviewStreams() == 2,
          "Case 2 reviewStreams==2 (attacker + other archived cheater), got " + snapshot);
      check(
          snapshot.truncatedStreams() == 0,
          "Case 2 truncatedStreams==0, got " + snapshot);
      check(
          snapshot.truncatedPriorityStreams() == 0,
          "Case 2 truncatedPriorityStreams==0, got " + snapshot);
    } finally {
      for (Session s : normalSessions) {
        FairPlayReportBridge.clear(s);
      }
      FairPlayReportBridge.clear(archivedCheater);
      FairPlayReportBridge.clearArchivedTelemetry();
    }

    // Case 3: Cleanup isolation leaves 0 streams
    ReviewFamily.Report afterCleanup = FairPlayReportBridge.reviewActiveTelemetry();
    check(
        afterCleanup.streams() == 0,
        "Case 3 clearArchivedTelemetry + session clear leaves streams==0, got " + afterCleanup);
  }
}
