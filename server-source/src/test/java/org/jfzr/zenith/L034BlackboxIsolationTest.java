package org.jfzr.zenith;

import java.util.List;
import org.jfzr.feature.zenith.TimeTravelBlackboxService;
import org.jfzr.feature.zenith.TimeTravelBlackboxService.GhostTape;
import org.jfzr.feature.zenith.TimeTravelBlackboxService.ReadOnlyReplay;
import org.jfzr.feature.zenith.TimeTravelBlackboxService.SessionMode;
import org.jfzr.feature.zenith.TimeTravelBlackboxService.TickFrame;

public final class L034BlackboxIsolationTest {

  public static void main(String[] args) {
    testCrossOwnerIsolation();
    testAnonymousLegacyIsolation();
    testPerOwnerQuotaAndAntiEviction();
    testReadOnlyArchiveAndSealStateMachine();
    testNullAndBlankSessionIdGuards();
    System.out.println("PASS L034BlackboxIsolationTest");
  }

  private static void testCrossOwnerIsolation() {
    var bb = new TimeTravelBlackboxService(32, 16, 4);
    bb.openSession("ownerA", "priv-a1", SessionMode.PRACTICE_MUTABLE);
    for (long t = 1; t <= 5; t++) {
      bb.record("ownerA", "priv-a1", frame(t, 1000 - (int) t * 10, 5000 - (int) t * 50));
    }
    ReadOnlyReplay before = bb.openReadOnlyReplay("ownerA", "priv-a1");

    expectSecurity(() -> bb.openReadOnlyReplay("ownerB", "priv-a1"), "B openReadOnlyReplay on A");
    expectSecurity(() -> bb.exportGhostTape("ownerB", "priv-a1"), "B exportGhostTape on A");
    expectSecurity(() -> bb.rewind("ownerB", "priv-a1", 2L), "B rewind on A");
    expectSecurity(() -> bb.forkCounterfactual("ownerB", "priv-a1", "b-fork", 3L), "B fork on A");
    expectSecurity(() -> bb.record("ownerB", "priv-a1", frame(6L, 1, 1)), "B record on A");
    expectSecurity(() -> bb.openSession("ownerB", "priv-a1", SessionMode.PRACTICE_MUTABLE), "B hijack sessionId");
    expectSecurity(() -> bb.sealReadOnly("ownerB", "priv-a1"), "B sealReadOnly on A");
    expectSecurity(() -> bb.closePractice("ownerB", "priv-a1"), "B closePractice on A");
    expectSecurity(() -> bb.frameCount("ownerB", "priv-a1"), "B frameCount on A");

    bb.record("ownerB", "b-own", frame(1L, 100, 100));
    expectSecurity(
        () -> bb.forkCounterfactual("ownerB", "b-own", "priv-a1", 1L),
        "B fork into A's existing sessionId");

    ReadOnlyReplay after = bb.openReadOnlyReplay("ownerA", "priv-a1");
    check(after.size() == 5 && after.digest() == before.digest(), "Owner A data remains intact");

    expectIae(() -> bb.openSession("", "s", SessionMode.PRACTICE_MUTABLE), "Blank ownerId rejected");
    expectIae(() -> bb.openSession(null, "s", SessionMode.PRACTICE_MUTABLE), "Null ownerId rejected");
    expectIae(() -> bb.openSession("\0anonymous-practice", "s", SessionMode.PRACTICE_MUTABLE), "Sentinel ownerId rejected");
  }

  private static void testAnonymousLegacyIsolation() {
    var bb = new TimeTravelBlackboxService(32, 16, 4);
    bb.openSession("ownerA", "owned-sess", SessionMode.PRACTICE_MUTABLE);
    bb.record("ownerA", "owned-sess", frame(1L, 900, 4000));
    bb.record("ownerA", "owned-sess", frame(2L, 850, 3900));

    expectSecurity(() -> bb.openReadOnlyReplay("owned-sess"), "Anonymous openReadOnlyReplay on owned");
    expectSecurity(() -> bb.exportGhostTape("owned-sess"), "Anonymous exportGhostTape on owned");
    expectSecurity(() -> bb.rewind("owned-sess", 1L), "Anonymous rewind on owned");
    expectSecurity(() -> bb.forkCounterfactual("owned-sess", "anon-fork", 1L), "Anonymous fork on owned");
    expectSecurity(() -> bb.record("owned-sess", frame(3L, 1, 1)), "Anonymous record on owned");
    expectSecurity(() -> bb.closePractice("owned-sess"), "Anonymous closePractice on owned");
    expectSecurity(() -> bb.frameCount("owned-sess"), "Anonymous frameCount on owned");

    bb.record("anon-sess", frame(1L, 500, 2000));
    bb.record("anon-sess", frame(2L, 480, 1900));
    check(bb.rewind("anon-sess", 1L).tick() == 1L, "Anonymous legacy session still works");
    expectSecurity(() -> bb.exportGhostTape("ownerA", "anon-sess"), "OwnerA cannot read anonymous session");
  }

  private static void testPerOwnerQuotaAndAntiEviction() {
    var bb = new TimeTravelBlackboxService(16, 12, 4);
    bb.openSession("ownerA", "a-1", SessionMode.PRACTICE_MUTABLE);
    bb.record("ownerA", "a-1", frame(1L, 1000, 5000));
    bb.openSession("ownerA", "a-2", SessionMode.READ_ONLY_ARCHIVE);
    bb.record("ownerA", "a-2", frame(10L, 950, 4800));

    for (int i = 0; i < 30; i++) {
      String sid = "b-spam-" + i;
      bb.record("ownerB", sid, frame(1L, 500, 2000));
    }

    check(bb.ownerSessionCount("ownerB") == 4, "OwnerB capped at maxSessionsPerOwner=4");
    check(bb.ownerSessionCount("ownerA") == 2, "OwnerA keeps all active sessions");
    check(bb.sessionCount() == 6, "Total sessions = 2 (A) + 4 (B)");

    check(bb.openReadOnlyReplay("ownerA", "a-1").frameAt(0).playerHp() == 1000, "OwnerA a-1 intact");
    check(bb.openReadOnlyReplay("ownerA", "a-2").frameAt(0).playerHp() == 950, "OwnerA a-2 intact");
    expectIse(() -> bb.exportGhostTape("ownerB", "b-spam-0"), "OwnerB oldest session evicted");
    check(bb.frameCount("ownerB", "b-spam-29") == 1, "OwnerB newest session retained");

    var defaultQuotaBb = new TimeTravelBlackboxService(16);
    check(
        defaultQuotaBb.maxSessionsPerOwner() == TimeTravelBlackboxService.DEFAULT_MAX_SESSIONS_PER_OWNER,
        "Default per-owner quota matches DEFAULT_MAX_SESSIONS_PER_OWNER");
    defaultQuotaBb.record("ownerA", "a-keep", frame(1L, 777, 888));
    for (int i = 0; i < TimeTravelBlackboxService.DEFAULT_MAX_SESSIONS + 20; i++) {
      defaultQuotaBb.record("ownerB", "flood-" + i, frame(1L, 10, 10));
    }
    check(
        defaultQuotaBb.ownerSessionCount("ownerB") == TimeTravelBlackboxService.DEFAULT_MAX_SESSIONS_PER_OWNER,
        "OwnerB flood bounded by default per-owner quota");
    check(
        defaultQuotaBb.openReadOnlyReplay("ownerA", "a-keep").frameAt(0).playerHp() == 777,
        "OwnerA unaffected even when OwnerB creates more than maxSessions");
  }

  private static void testReadOnlyArchiveAndSealStateMachine() {
    var bb = new TimeTravelBlackboxService(32, 16, 8);

    // 1. READ_ONLY_ARCHIVE: monotonic record allowed before seal; rewind & closePractice always rejected
    bb.openSession("ownerA", "match-ro", SessionMode.READ_ONLY_ARCHIVE);
    bb.record("ownerA", "match-ro", frame(1L, 1000, 5000));
    bb.record("ownerA", "match-ro", frame(2L, 800, 4500));
    expectIse(() -> bb.rewind("ownerA", "match-ro", 1L), "READ_ONLY_ARCHIVE rejects rewind before seal");
    expectIse(
        () -> bb.closePractice("ownerA", "match-ro"),
        "READ_ONLY_ARCHIVE rejects closePractice before seal");

    bb.sealReadOnly("ownerA", "match-ro");
    expectIse(() -> bb.rewind("ownerA", "match-ro", 1L), "Sealed READ_ONLY_ARCHIVE rejects rewind");
    expectIse(() -> bb.record("ownerA", "match-ro", frame(3L, 1000, 1)), "Sealed READ_ONLY_ARCHIVE rejects record");
    expectIse(
        () -> bb.openSession("ownerA", "match-ro", SessionMode.PRACTICE_MUTABLE),
        "Sealed session cannot be reopened as mutable");
    expectIse(
        () -> bb.closePractice("ownerA", "match-ro"),
        "Sealed READ_ONLY_ARCHIVE rejects closePractice");
    expectSecurity(
        () -> bb.closePractice("ownerB", "match-ro"),
        "Cross-owner closePractice on sealed READ_ONLY_ARCHIVE still throws SecurityException");
    expectIse(
        () -> bb.openSession("ownerA", "match-ro", SessionMode.PRACTICE_MUTABLE),
        "Sealed READ_ONLY_ARCHIVE still cannot be reopened after rejected closePractice");
    expectIse(
        () -> bb.rewind("ownerA", "match-ro", 1L),
        "Sealed READ_ONLY_ARCHIVE remains non-rewindable after rejected closePractice");

    ReadOnlyReplay replay = bb.openReadOnlyReplay("ownerA", "match-ro");
    GhostTape exported = bb.exportGhostTape("ownerA", "match-ro");
    check(replay.size() == 2 && exported.frames().size() == 2, "Sealed archive still allows replay & export");
    GhostTape roFork = bb.forkCounterfactual("ownerA", "match-ro", "match-ro-snap", 2L);
    check(roFork.frames().size() == 2, "Sealed archive allows read-only fork snapshot");
    expectIse(() -> bb.rewind("ownerA", "match-ro-snap", 1L), "Read-only fork rejects rewind");
    expectIse(() -> bb.record("ownerA", "match-ro-snap", frame(3L, 999, 1)), "Read-only fork rejects record");

    // 2. PRACTICE_MUTABLE: rewind allowed before seal, irreversibly blocked after seal
    bb.openSession("ownerA", "prac-1", SessionMode.PRACTICE_MUTABLE);
    bb.record("ownerA", "prac-1", frame(1L, 1000, 5000));
    bb.record("ownerA", "prac-1", frame(2L, 700, 4900));
    check(bb.rewind("ownerA", "prac-1", 1L).tick() == 1L, "Unsealed practice allows rewind");
    bb.record("ownerA", "prac-1", frame(2L, 950, 4200));

    bb.sealReadOnly("ownerA", "prac-1");
    expectIse(() -> bb.rewind("ownerA", "prac-1", 1L), "Sealed practice rejects rewind");
    expectIse(() -> bb.record("ownerA", "prac-1", frame(3L, 950, 3000)), "Sealed practice rejects record");
    expectIse(
        () -> bb.closePractice("ownerA", "prac-1"),
        "Sealed practice rejects closePractice");
    expectSecurity(
        () -> bb.closePractice("ownerB", "prac-1"),
        "Cross-owner closePractice on sealed practice still throws SecurityException");
    expectIse(
        () -> bb.rewind("ownerA", "prac-1", 1L),
        "Sealed practice remains non-rewindable after rejected closePractice");
    List<TickFrame> sealedFrames = bb.openReadOnlyReplay("ownerA", "prac-1").frames();
    check(sealedFrames.size() == 2 && sealedFrames.get(1).playerHp() == 950, "Sealed practice data preserved");

    // 3. Unsealed PRACTICE_MUTABLE can still be closed; missing session returns false
    bb.openSession("ownerA", "prac-closeable", SessionMode.PRACTICE_MUTABLE);
    bb.record("ownerA", "prac-closeable", frame(1L, 1000, 5000));
    check(bb.closePractice("ownerA", "prac-closeable"), "Unsealed practice can be closed");
    check(!bb.closePractice("ownerA", "prac-closeable"), "Closing unknown session returns false");
  }

  private static void testNullAndBlankSessionIdGuards() {
    var bb = new TimeTravelBlackboxService(32, 16, 8);
    expectIae(() -> bb.frameCount("ownerA", null), "frameCount(ownerId, null) throws IAE");
    expectIae(() -> bb.frameCount("ownerA", "   "), "frameCount(ownerId, blank) throws IAE");
    expectIae(() -> bb.frameCount(null), "frameCount(null) throws IAE");

    expectIae(() -> bb.rewind("ownerA", null, 1L), "rewind(ownerId, null, tick) throws IAE");
    expectIae(() -> bb.rewind("ownerA", "   ", 1L), "rewind(ownerId, blank, tick) throws IAE");
    expectIae(() -> bb.rewind(null, 1L), "rewind(null, tick) throws IAE");

    expectIae(() -> bb.exportGhostTape("ownerA", null), "exportGhostTape(ownerId, null) throws IAE");
    expectIae(() -> bb.exportGhostTape("ownerA", "   "), "exportGhostTape(ownerId, blank) throws IAE");
    expectIae(() -> bb.exportGhostTape(null), "exportGhostTape(null) throws IAE");

    expectIae(
        () -> bb.openReadOnlyReplay("ownerA", null),
        "openReadOnlyReplay(ownerId, null) throws IAE");
    expectIae(
        () -> bb.openReadOnlyReplay("ownerA", "   "),
        "openReadOnlyReplay(ownerId, blank) throws IAE");
    expectIae(() -> bb.openReadOnlyReplay(null), "openReadOnlyReplay(null) throws IAE");

    expectIae(
        () -> bb.forkCounterfactual("ownerA", null, "branch-1", 1L),
        "forkCounterfactual(ownerId, null, branch, tick) throws IAE");
    expectIae(
        () -> bb.forkCounterfactual("ownerA", "   ", "branch-1", 1L),
        "forkCounterfactual(ownerId, blank, branch, tick) throws IAE");
    expectIae(
        () -> bb.forkCounterfactual(null, "branch-1", 1L),
        "forkCounterfactual(null, branch, tick) throws IAE");
  }

  private static TickFrame frame(long tick, int playerHp, int bossHp) {
    return new TickFrame(tick, tick * 1.0, 0.0, playerHp, bossHp, (int) tick, tick * 17L);
  }

  private static void expectSecurity(Runnable action, String label) {
    try {
      action.run();
    } catch (SecurityException expected) {
      return;
    }
    throw new AssertionError("Expected SecurityException for: " + label);
  }

  private static void expectIse(Runnable action, String label) {
    try {
      action.run();
    } catch (IllegalStateException expected) {
      return;
    }
    throw new AssertionError("Expected IllegalStateException for: " + label);
  }

  private static void expectIae(Runnable action, String label) {
    try {
      action.run();
    } catch (IllegalArgumentException expected) {
      return;
    }
    throw new AssertionError("Expected IllegalArgumentException for: " + label);
  }

  private static void check(boolean condition, String label) {
    if (!condition) {
      throw new AssertionError("Assertion failed: " + label);
    }
  }
}
