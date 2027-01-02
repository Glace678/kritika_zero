package org.jfzr.hardening;

import java.util.Optional;
import org.jfzr.fairplay.FairPlayReportBridge;
import org.jfzr.fairplay.telemetry.MotionFilter;
import org.jfzr.fairplay.telemetry.ObservationStream;
import org.jfzr.fairplay.telemetry.ReviewFamily;
import org.jfzr.fairplay.telemetry.SequentialMonitor;
import org.jfzr.fairplay.telemetry.SplitCalibration;
import org.jfzr.physics.Vec;
import org.jfzr.session.Session;

/**
 * L136 adversarial regression for telemetry archive deduplication by account key,
 * reconnect-flood eviction resistance, retained overflow archiving, and out-of-order
 * motion frame fallback to SequentialMonitor.addWindowOnly.
 */
public final class L136TelemetryArchiveAndWindowTest {
  private static int assertions;

  private static void check(boolean condition, String label) {
    if (!condition) {
      throw new AssertionError("FAILED: " + label);
    }
    assertions++;
  }

  private static Session newSession(String sessionId, String account, int charId) {
    Session session = new Session(sessionId, null, null);
    session.account(account);
    session.characterId(charId);
    return session;
  }

  private static void triggerExtremeMotionReview(Session session, long baseClientMs) {
    for (int i = 0; i < 6; i++) {
      FairPlayReportBridge.checkPosition(
          null, session, new float[] {-100_000.0f + i * 2.0f, 0.0f, 0.0f}, baseClientMs + i * 16L);
    }
    for (int i = 0; i < 16; i++) {
      float x = (i % 2 == 0) ? 100_000.0f : -100_000.0f;
      FairPlayReportBridge.checkPosition(
          null, session, new float[] {x, 0.0f, 0.0f}, baseClientMs + (6 + i) * 16L);
    }
  }

  private static void advanceExactObservations(Session session, int count, long startClientMs) {
    long clientMs = startClientMs;
    for (int i = 0; i < count; i++) {
      clientMs += 16L;
      FairPlayReportBridge.checkPosition(
          null, session, new float[] {100_000.0f, 0.0f, 0.0f}, clientMs);
    }
  }

  public static void main(String[] args) {
    String prevSampling = System.getProperty(FairPlayReportBridge.TELEMETRY_SAMPLING_PROP);
    System.setProperty(FairPlayReportBridge.TELEMETRY_SAMPLING_PROP, "true");
    try {
      FairPlayReportBridge.clearArchivedTelemetry();
      singleClearedReviewedAccount();
      reconnectFloodDoesNotEvictOtherAccounts();
      outOfOrderMotionDoesNotSwallowWindow();
      retainedOverflowArchivesReviewedStream();
      System.out.println("L136TelemetryArchiveAndWindowTest PASS assertions=" + assertions);
    } finally {
      FairPlayReportBridge.clearArchivedTelemetry();
      if (prevSampling == null) {
        System.clearProperty(FairPlayReportBridge.TELEMETRY_SAMPLING_PROP);
      } else {
        System.setProperty(FairPlayReportBridge.TELEMETRY_SAMPLING_PROP, prevSampling);
      }
    }
  }

  private static void singleClearedReviewedAccount() {
    FairPlayReportBridge.clearArchivedTelemetry();
    String account = "l136_single_reviewed";
    int charId = 9001;
    Session session = newSession("l136-single-1", account, charId);

    triggerExtremeMotionReview(session, 0L);
    ReviewFamily.Report beforeClear = FairPlayReportBridge.reviewActiveTelemetry();
    check(
        beforeClear.streams() == 1 && beforeClear.reviewStreams() == 1,
        "singleClearedReviewedAccount active before clear expected streams=1, reviewStreams=1, got "
            + beforeClear);

    FairPlayReportBridge.clear(session);
    ReviewFamily.Report afterClear = FairPlayReportBridge.reviewActiveTelemetry();
    check(
        afterClear.streams() == 1 && afterClear.reviewStreams() == 1,
        "singleClearedReviewedAccount after clear expected streams=1, reviewStreams=1, got "
            + afterClear);

    // Clean up retained stream: reconnect (1 resync call) + remaining observations to reach HORIZON
    Session cleanup = newSession("l136-single-cleanup", account, charId);
    advanceExactObservations(cleanup, 1 + (SequentialMonitor.HORIZON - 22), 10_000L);
    FairPlayReportBridge.clear(cleanup);
    FairPlayReportBridge.clearArchivedTelemetry();
    ReviewFamily.Report cleaned = FairPlayReportBridge.reviewActiveTelemetry();
    check(cleaned.streams() == 0, "cleanup left zero streams, got " + cleaned);
  }

  private static void reconnectFloodDoesNotEvictOtherAccounts() {
    FairPlayReportBridge.clearArchivedTelemetry();
    String victimAccount = "l136_victim_archived";
    int victimCharId = 9101;
    Session victim = newSession("l136-victim-1", victimAccount, victimCharId);
    triggerExtremeMotionReview(victim, 0L);
    // Push victim to exact HORIZON so clear() archives victim to ARCHIVED_REVIEW_MONITORS only
    advanceExactObservations(victim, SequentialMonitor.HORIZON - 22, 500L);
    FairPlayReportBridge.clear(victim);

    ReviewFamily.Report victimOnly = FairPlayReportBridge.reviewActiveTelemetry();
    check(
        victimOnly.streams() == 1 && victimOnly.reviewStreams() == 1,
        "victim archived stream present before flood, got " + victimOnly);

    String attackerAccount = "l136_reconnect_flooder";
    int attackerCharId = 9102;
    Session seedAttacker = newSession("l136-attacker-0", attackerAccount, attackerCharId);
    triggerExtremeMotionReview(seedAttacker, 0L);
    FairPlayReportBridge.clear(seedAttacker);

    long attackerMs = 1_000L;
    for (int cycle = 1; cycle <= 2_500; cycle++) {
      Session reconnect = newSession("l136-attacker-" + cycle, attackerAccount, attackerCharId);
      attackerMs += 16L;
      FairPlayReportBridge.checkPosition(
          null, reconnect, new float[] {100_000.0f, 0.0f, 0.0f}, attackerMs);
      FairPlayReportBridge.clear(reconnect);
    }

    ReviewFamily.Report afterFlood = FairPlayReportBridge.reviewActiveTelemetry();
    check(
        afterFlood.streams() == 2 && afterFlood.reviewStreams() == 2,
        "reconnectFloodDoesNotEvictOtherAccounts expected streams=2, reviewStreams=2 after 2500 cycles, got "
            + afterFlood);

    // Also verify attacker is deduplicated to 1 slot even after explicit archive rollover
    Session attackerRollover =
        newSession("l136-attacker-rollover", attackerAccount, attackerCharId);
    for (int i = 0; i < SequentialMonitor.HORIZON; i++) {
      attackerMs += 16L;
      FairPlayReportBridge.checkPosition(
          null, attackerRollover, new float[] {100_000.0f, 0.0f, 0.0f}, attackerMs);
    }
    FairPlayReportBridge.clear(attackerRollover);

    ReviewFamily.Report afterRollover = FairPlayReportBridge.reviewActiveTelemetry();
    check(
        afterRollover.streams() == 2 && afterRollover.reviewStreams() == 2,
        "victim preserved and attacker single-slotted after rollover, got " + afterRollover);

    // Drain any retained entry for victim/attacker and clear archive
    FairPlayReportBridge.clearArchivedTelemetry();
    ReviewFamily.Report postClear = FairPlayReportBridge.reviewActiveTelemetry();
    check(
        postClear.reviewStreams() == 0,
        "clearing archive removes both archived reviewed streams, got " + postClear);
  }

  private static void outOfOrderMotionDoesNotSwallowWindow() {
    SplitCalibration.Trainer trainer = new SplitCalibration.Trainer("l136_window_fallback");
    for (int i = 0; i < SplitCalibration.SIZE; i++) {
      trainer.add(new SplitCalibration.Reading(0.0, 1.0, 100.0, 50.0));
    }
    SplitCalibration calibration = trainer.freeze();
    ObservationStream stream =
        new ObservationStream(
            calibration, new MotionFilter.Dynamics(32.0, 0.002, 1.0), Vec.ZERO, Vec.ZERO, 0L);

    MotionFilter.Frame anchor =
        new MotionFilter.Frame(10L, 100_000_000L, 260_000_000L, 160.0, Vec.ZERO, Vec.ZERO);
    Optional<MotionFilter.Innovation> anchorRes =
        stream.add(anchor, new ObservationStream.Window(1.0, 100.0, 50.0));
    check(anchorRes.isPresent(), "anchor frame accepted");
    check(stream.monitor().observations() == 1, "anchor increments observations to 1");
    check(!stream.monitor().review(), "normal anchor does not trigger review");

    ObservationStream.Window extremeWindow =
        new ObservationStream.Window(1.0, 9_999_999.0, 9_999_999.0);
    for (int i = 1; i <= 20; i++) {
      MotionFilter.Frame stale =
          new MotionFilter.Frame(5L, 50_000_000L, 260_000_000L + i, 160.0, Vec.ZERO, Vec.ZERO);
      Optional<MotionFilter.Innovation> res = stream.add(stale, extremeWindow);
      check(res.isEmpty(), "out-of-order motion frame " + i + " dropped by MotionFilter");
    }

    check(
        stream.droppedFrames() == 20L,
        "outOfOrderMotionDoesNotSwallowWindow expected droppedFrames=20, got "
            + stream.droppedFrames());
    check(
        stream.monitor().observations() >= 20,
        "outOfOrderMotionDoesNotSwallowWindow expected observations>=20, got "
            + stream.monitor().observations());
    check(
        stream.monitor().review(),
        "outOfOrderMotionDoesNotSwallowWindow expected monitor.review()==true");
  }

  private static void retainedOverflowArchivesReviewedStream() {
    FairPlayReportBridge.clearArchivedTelemetry();
    Session reviewedVictim = newSession("l136-overflow-victim", "l136_overflow_victim", 9201);
    triggerExtremeMotionReview(reviewedVictim, 0L);
    FairPlayReportBridge.clear(reviewedVictim);

    // Fill ACCOUNT_TELEMETRY beyond MAX_PLAYERS (2000) with normal accounts to force capacity eviction
    for (int i = 0; i < SequentialMonitor.MAX_PLAYERS + 10; i++) {
      Session filler = newSession("l136-filler-" + i, "l136_filler_" + i, 10_000 + i);
      FairPlayReportBridge.checkPosition(null, filler, new float[] {0.0f, 0.0f, 0.0f}, 0L);
      FairPlayReportBridge.checkPosition(null, filler, new float[] {1.0f, 0.0f, 0.0f}, 16L);
      FairPlayReportBridge.clear(filler);
    }

    ReviewFamily.Report report = FairPlayReportBridge.reviewActiveTelemetry();
    check(
        report.reviewStreams() == 1,
        "retainedOverflowArchivesReviewedStream expected evicted reviewed stream preserved in archive, got "
            + report);
  }
}
