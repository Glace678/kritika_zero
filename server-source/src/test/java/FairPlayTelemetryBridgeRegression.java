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
      verifyPoc4TelemetryBoundaries();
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

  private static SplitCalibration buildStandardCalibration(String profession) {
    SplitCalibration.Trainer trainer = new SplitCalibration.Trainer(profession);
    int lowIndex = SplitCalibration.TAIL_RANK - 1;
    int highIndex = SplitCalibration.SIZE - SplitCalibration.TAIL_RANK;
    for (int i = 0; i < SplitCalibration.SIZE; i++) {
      double upperRatio =
          i <= lowIndex ? 0.0 : (i - lowIndex) / (double) (highIndex - lowIndex);
      double interval;
      if (i < lowIndex) {
        interval = 0.001 + (i / (double) lowIndex) * 0.015;
      } else if (i <= highIndex) {
        interval = 0.016 + ((i - lowIndex) / (double) (highIndex - lowIndex)) * (2.0 - 0.016);
      } else {
        interval =
            2.0 + ((i - highIndex) / (double) (SplitCalibration.SIZE - 1 - highIndex)) * 0.5;
      }
      trainer.add(
          new SplitCalibration.Reading(
              upperRatio * 10.0, interval, upperRatio * 5000.0, upperRatio * 1000.0));
    }
    return trainer.freeze();
  }

  private static void verifyPoc4TelemetryBoundaries() throws Exception {
    SplitCalibration cal = buildStandardCalibration("poc4");
    MotionFilter.Dynamics dynamics = new MotionFilter.Dynamics(32.0, 0.0, 10.0);

    // 4A-1: 20 次 10.5s 间隔重锚上报 9999999 DPS/Gold，不得吞窗，observations==20 且 review==true
    ObservationStream reanchorStream =
        new ObservationStream(cal, dynamics, Vec.ZERO, Vec.ZERO, 0L);
    ObservationStream.Window burstWindow =
        new ObservationStream.Window(0.05, 9_999_999.0, 9_999_999.0);
    for (int i = 1; i <= 20; i++) {
      long t = i * 10_500_000_000L;
      MotionFilter.Frame f = new MotionFilter.Frame(i, t, t, 20.0, Vec.ZERO, Vec.ZERO);
      check(
          reanchorStream.add(f, burstWindow).isEmpty(),
          "4A-1 第 " + i + " 次 10.5s 重锚帧运动创新应为空");
    }
    check(
        reanchorStream.monitor().observations() == 20,
        "4A-1 重锚不得吞窗，observations 应为 20，实际=" + reanchorStream.monitor().observations());
    check(reanchorStream.monitor().review(), "4A-1 连续 20 次极端 DPS/Gold 重锚必须触发 review=true");

    // 4A-2: addMotion 经历 10.5s 重锚后下一正常 0.05s 帧不得污染 INTERVAL 上尾
    ObservationStream intervalStream =
        new ObservationStream(cal, dynamics, Vec.ZERO, Vec.ZERO, 0L);
    long t1 = 50_000_000L;
    check(
        intervalStream
            .addMotion(new MotionFilter.Frame(1L, t1, t1, 20.0, Vec.ZERO, Vec.ZERO))
            .isPresent(),
        "4A-2 初始正常帧应被接受");
    long t2 = t1 + 10_500_000_000L;
    check(
        intervalStream
            .addMotion(new MotionFilter.Frame(2L, t2, t2, 20.0, Vec.ZERO, Vec.ZERO))
            .isEmpty(),
        "4A-2 10.5s 停顿帧应触发重锚");
    long t3 = t2 + 50_000_000L;
    check(
        intervalStream
            .addMotion(new MotionFilter.Frame(3L, t3, t3, 20.0, Vec.ZERO, Vec.ZERO))
            .isPresent(),
        "4A-2 重锚后 0.05s 正常帧应被接受");
    SequentialMonitor.Trace intervalUpper =
        intervalStream.monitor().traces().stream()
            .filter(tr -> tr.metric() == SplitCalibration.Metric.INTERVAL && tr.upper())
            .findFirst()
            .orElseThrow();
    check(
        intervalUpper.wald() <= 0 && intervalUpper.page() == 0,
        "4A-2 重锚后正常 0.05s 帧不得污染 INTERVAL 上尾: " + intervalUpper);

    // 4A-3: 单帧 Long.MAX_VALUE - 1000 被拒绝且不污染 previousNanos，后续正常帧正常产出观测
    ObservationStream futureStream =
        new ObservationStream(cal, dynamics, Vec.ZERO, Vec.ZERO, 0L);
    long baseT = 50_000_000L;
    ObservationStream.Window normalWin = new ObservationStream.Window(0.05, 100.0, 10.0);
    check(
        futureStream
            .add(new MotionFilter.Frame(1L, baseT, baseT, 20.0, Vec.ZERO, Vec.ZERO), normalWin)
            .isPresent(),
        "4A-3 锚点正常帧应被接受");
    long poisonedNanos = Long.MAX_VALUE - 1000L;
    check(
        futureStream
            .add(
                new MotionFilter.Frame(
                    2L, poisonedNanos, poisonedNanos, 20.0, Vec.ZERO, Vec.ZERO),
                burstWindow)
            .isEmpty(),
        "4A-3 超前未来帧必须被拒绝");
    check(
        futureStream.monitor().observations() == 1,
        "4A-3 被拒绝的未来帧不得推进观测计数，实际=" + futureStream.monitor().observations());
    long nextNormalT = baseT + 50_000_000L;
    check(
        futureStream
            .add(
                new MotionFilter.Frame(3L, nextNormalT, nextNormalT, 20.0, Vec.ZERO, Vec.ZERO),
                normalWin)
            .isPresent(),
        "4A-3 拒绝未来帧后后续正常帧必须仍正常产出观测");
    check(
        futureStream.monitor().observations() == 2,
        "4A-3 后续正常帧应将 observations 推进到 2，实际=" + futureStream.monitor().observations());

    // 4C: 正常玩家 10~100 帧 0 DPS / 0 Gold 静止窗：reviewStreams == 0
    FairPlayReportBridge.clearArchivedTelemetry();
    Session idlePlayer = newSession("poc4-idle-zero", 7001);
    try {
      ObservationStream.Window zeroWindow = new ObservationStream.Window(0.05, 0.0, 0.0);
      long t0 = 1_000_000_000L;
      for (int i = 1; i <= 10; i++) {
        long t = t0 + i * 50_000_000L;
        MotionFilter.Frame f = new MotionFilter.Frame(i, t, t, 20.0, Vec.ZERO, Vec.ZERO);
        FairPlayReportBridge.recordTelemetrySample(idlePlayer, f, zeroWindow);
      }
      ReviewFamily.Report at10 = FairPlayReportBridge.reviewActiveTelemetry();
      check(at10.reviewStreams() == 0, "4C 10 帧零值静止窗不得误报: " + at10);
      for (int i = 11; i <= 100; i++) {
        long t = t0 + i * 50_000_000L;
        MotionFilter.Frame f = new MotionFilter.Frame(i, t, t, 20.0, Vec.ZERO, Vec.ZERO);
        FairPlayReportBridge.recordTelemetrySample(idlePlayer, f, zeroWindow);
      }
      ReviewFamily.Report at100 = FairPlayReportBridge.reviewActiveTelemetry();
      check(at100.reviewStreams() == 0, "4C 100 帧零值静止窗不得误报: " + at100);
    } finally {
      FairPlayReportBridge.clear(idlePlayer);
      FairPlayReportBridge.clearArchivedTelemetry();
    }

    // 4B: 单账号断线重连 2000 次仅占 1 个归档槽、不双计且不驱逐其他作弊者归档
    FairPlayReportBridge.clearArchivedTelemetry();
    java.lang.reflect.Field archivedField =
        FairPlayReportBridge.class.getDeclaredField("ARCHIVED_REVIEW_MONITORS");
    archivedField.setAccessible(true);
    @SuppressWarnings("unchecked")
    java.util.Map<String, ?> archivedMap = (java.util.Map<String, ?>) archivedField.get(null);
    Session otherCheater = newSession("poc4-other-cheater", 8001);
    Session spammer = newSession("poc4-reconnect-spammer", 8002);
    try {
      long baseTs = 2_000_000_000L;
      for (int i = 1; i <= 12; i++) {
        long t = baseTs + i * 50_000_000L;
        MotionFilter.Frame f = new MotionFilter.Frame(i, t, t, 20.0, Vec.ZERO, Vec.ZERO);
        FairPlayReportBridge.recordTelemetrySample(otherCheater, f, burstWindow);
        FairPlayReportBridge.recordTelemetrySample(spammer, f, burstWindow);
      }
      FairPlayReportBridge.clear(otherCheater);
      ReviewFamily.Report afterOtherClear = FairPlayReportBridge.reviewActiveTelemetry();
      check(
          afterOtherClear.reviewStreams() == 2,
          "4B 单次断线不得双计，期望 reviewStreams==2，实际=" + afterOtherClear);

      for (int round = 0; round < SequentialMonitor.MAX_PLAYERS; round++) {
        FairPlayReportBridge.clear(spammer);
        Session reconnected = new Session("poc4-spam-sess-" + round, null, null);
        reconnected.characterId(8002);
        reconnected.account("acc_poc4-reconnect-spammer");
        long t = baseTs + (20L + round) * 50_000_000L;
        MotionFilter.Frame f =
            new MotionFilter.Frame(1L, t, t, 20.0, Vec.ZERO, Vec.ZERO);
        FairPlayReportBridge.recordTelemetrySample(reconnected, f, burstWindow);
        spammer = reconnected;
      }
      FairPlayReportBridge.clear(spammer);

      int archivedSize;
      boolean otherRetained;
      synchronized (archivedMap) {
        archivedSize = archivedMap.size();
        otherRetained = archivedMap.keySet().stream().anyMatch(k -> k.contains("poc4-other-cheater"));
      }
      check(
          archivedSize == 2,
          "4B 单账号重连 2000 次后归档槽数应为 2（每账号最多 1 槽），实际=" + archivedSize);
      check(otherRetained, "4B 其他作弊者的归档证据不得被单账号重连驱逐");
      ReviewFamily.Report finalReport = FairPlayReportBridge.reviewActiveTelemetry();
      check(
          finalReport.reviewStreams() == 2,
          "4B 重连 2000 次后总复核流数不得双计且应保留双方证据，期望 2，实际=" + finalReport);
    } finally {
      FairPlayReportBridge.clear(otherCheater);
      FairPlayReportBridge.clear(spammer);
      FairPlayReportBridge.clearArchivedTelemetry();
    }
  }
}
