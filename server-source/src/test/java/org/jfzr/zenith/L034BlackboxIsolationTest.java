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
    testSameOwnerSealedArchiveSurvivesPracticeEviction();
    testCrossOwnerGlobalEvictionPreservesSealedArchive();
    testAllSealedOwnerQuotaRejectsNewSession();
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

    // 1. READ_ONLY_ARCHIVE: monotonic record allowed before seal; rewind always rejected
    bb.openSession("ownerA", "match-ro", SessionMode.READ_ONLY_ARCHIVE);
    bb.record("ownerA", "match-ro", frame(1L, 1000, 5000));
    bb.record("ownerA", "match-ro", frame(2L, 800, 4500));
    expectIse(() -> bb.rewind("ownerA", "match-ro", 1L), "READ_ONLY_ARCHIVE rejects rewind before seal");

    bb.sealReadOnly("ownerA", "match-ro");
    expectIse(() -> bb.rewind("ownerA", "match-ro", 1L), "Sealed READ_ONLY_ARCHIVE rejects rewind");
    expectIse(() -> bb.record("ownerA", "match-ro", frame(3L, 1000, 1)), "Sealed READ_ONLY_ARCHIVE rejects record");
    expectIse(
        () -> bb.openSession("ownerA", "match-ro", SessionMode.PRACTICE_MUTABLE),
        "Sealed session cannot be reopened as mutable");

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
    List<TickFrame> sealedFrames = bb.openReadOnlyReplay("ownerA", "prac-1").frames();
    check(sealedFrames.size() == 2 && sealedFrames.get(1).playerHp() == 950, "Sealed practice data preserved");
  }

  private static void testSameOwnerSealedArchiveSurvivesPracticeEviction() {
    var bb = new TimeTravelBlackboxService(16, 16, 3);
    bb.openSession("ownerA", "official-match-1", SessionMode.READ_ONLY_ARCHIVE);
    bb.record("ownerA", "official-match-1", frame(1L, 1000, 5000));
    bb.record("ownerA", "official-match-1", frame(2L, 880, 4600));
    bb.sealReadOnly("ownerA", "official-match-1");

    // Create more than maxSessionsPerOwner (3) practice sessions under the same owner.
    for (int i = 1; i <= 4; i++) {
      String sid = "practice-" + i;
      bb.openSession("ownerA", sid, SessionMode.PRACTICE_MUTABLE);
      bb.record("ownerA", sid, frame(1L, 500 + i, 2000));
    }

    check(bb.ownerSessionCount("ownerA") == 3, "OwnerA stays within per-owner quota");
    ReadOnlyReplay replay = bb.openReadOnlyReplay("ownerA", "official-match-1");
    check(replay.size() == 2 && replay.frameAt(1).playerHp() == 880, "Sealed archive survives same-owner practice churn");
    expectIse(
        () -> bb.openSession("ownerA", "official-match-1", SessionMode.PRACTICE_MUTABLE),
        "Sealed archive cannot be reopened as mutable after practice churn");
    expectIse(
        () -> bb.rewind("ownerA", "official-match-1", 1L),
        "Sealed archive cannot be rewound after practice churn");
    expectIse(() -> bb.exportGhostTape("ownerA", "practice-1"), "Oldest mutable practice-1 evicted FIFO");
    expectIse(() -> bb.exportGhostTape("ownerA", "practice-2"), "Second oldest mutable practice-2 evicted FIFO");
    check(bb.frameCount("ownerA", "practice-3") == 1, "Newer mutable practice-3 retained");
    check(bb.frameCount("ownerA", "practice-4") == 1, "Newest mutable practice-4 retained");

    // Unsealed READ_ONLY_ARCHIVE and sealed PRACTICE_MUTABLE are also immune to eviction.
    var bbModes = new TimeTravelBlackboxService(16, 16, 3);
    bbModes.openSession("ownerA", "ro-unsealed", SessionMode.READ_ONLY_ARCHIVE);
    bbModes.record("ownerA", "ro-unsealed", frame(1L, 700, 3000));
    bbModes.openSession("ownerA", "prac-sealed", SessionMode.PRACTICE_MUTABLE);
    bbModes.record("ownerA", "prac-sealed", frame(1L, 600, 2500));
    bbModes.sealReadOnly("ownerA", "prac-sealed");
    for (int i = 1; i <= 3; i++) {
      bbModes.record("ownerA", "temp-" + i, frame(1L, 100 + i, 500));
    }
    check(bbModes.frameCount("ownerA", "ro-unsealed") == 1, "Unsealed READ_ONLY_ARCHIVE survives eviction");
    check(bbModes.frameCount("ownerA", "prac-sealed") == 1, "Sealed PRACTICE_MUTABLE survives eviction");
    expectIse(() -> bbModes.exportGhostTape("ownerA", "temp-1"), "Oldest mutable temp-1 evicted");
    expectIse(() -> bbModes.exportGhostTape("ownerA", "temp-2"), "Mutable temp-2 evicted");
    check(bbModes.frameCount("ownerA", "temp-3") == 1, "Newest mutable temp-3 retained");
  }

  private static void testCrossOwnerGlobalEvictionPreservesSealedArchive() {
    var bb = new TimeTravelBlackboxService(16, 4, 2);
    bb.openSession("victim", "victim-sealed", SessionMode.READ_ONLY_ARCHIVE);
    bb.record("victim", "victim-sealed", frame(1L, 999, 4444));
    bb.sealReadOnly("victim", "victim-sealed");

    bb.record("ownerB", "b-1", frame(1L, 100, 100));
    bb.record("ownerB", "b-2", frame(1L, 200, 200));
    bb.record("ownerC", "c-1", frame(1L, 300, 300));
    // Global capacity (4) is now full: victim-sealed, b-1, b-2, c-1.
    // Additional sessions from other owners must evict mutable sessions FIFO and never victim-sealed.
    bb.record("ownerC", "c-2", frame(1L, 400, 400));
    bb.record("ownerD", "d-1", frame(1L, 500, 500));

    check(bb.sessionCount() == 4, "Global session count capped at maxSessions=4");
    ReadOnlyReplay victimReplay = bb.openReadOnlyReplay("victim", "victim-sealed");
    check(victimReplay.size() == 1 && victimReplay.frameAt(0).playerHp() == 999,
        "Victim sealed archive survives cross-owner global capacity pressure");
    expectIse(
        () -> bb.openSession("victim", "victim-sealed", SessionMode.PRACTICE_MUTABLE),
        "Victim sealed archive still cannot be reopened as mutable");
    expectIse(() -> bb.exportGhostTape("ownerB", "b-1"), "Oldest mutable b-1 evicted globally FIFO");
    expectIse(() -> bb.exportGhostTape("ownerB", "b-2"), "Second oldest mutable b-2 evicted globally FIFO");
    check(bb.frameCount("ownerC", "c-1") == 1, "Mutable c-1 retained");
    check(bb.frameCount("ownerC", "c-2") == 1, "Mutable c-2 retained");
    check(bb.frameCount("ownerD", "d-1") == 1, "Mutable d-1 retained");

    // When all global slots are sealed, cross-owner creation must fail with ISE without eviction.
    var allSealedGlobal = new TimeTravelBlackboxService(16, 2, 2);
    allSealedGlobal.openSession("victim1", "vs-1", SessionMode.READ_ONLY_ARCHIVE);
    allSealedGlobal.sealReadOnly("victim1", "vs-1");
    allSealedGlobal.openSession("victim2", "vs-2", SessionMode.READ_ONLY_ARCHIVE);
    allSealedGlobal.sealReadOnly("victim2", "vs-2");
    expectIse(
        () -> allSealedGlobal.openSession("attacker", "att-1", SessionMode.PRACTICE_MUTABLE),
        "Global capacity full of sealed sessions rejects new cross-owner session");
    check(allSealedGlobal.sessionCount() == 2, "No sealed session evicted on global rejection");
    check(allSealedGlobal.frameCount("victim1", "vs-1") == 0, "vs-1 remains registered");
    check(allSealedGlobal.frameCount("victim2", "vs-2") == 0, "vs-2 remains registered");
  }

  private static void testAllSealedOwnerQuotaRejectsNewSession() {
    var bb = new TimeTravelBlackboxService(16, 16, 2);
    bb.openSession("ownerA", "sealed-1", SessionMode.READ_ONLY_ARCHIVE);
    bb.record("ownerA", "sealed-1", frame(1L, 1000, 5000));
    bb.sealReadOnly("ownerA", "sealed-1");

    bb.openSession("ownerA", "sealed-2", SessionMode.PRACTICE_MUTABLE);
    bb.record("ownerA", "sealed-2", frame(1L, 900, 4500));
    bb.sealReadOnly("ownerA", "sealed-2");

    expectIse(
        () -> bb.openSession("ownerA", "new-practice", SessionMode.PRACTICE_MUTABLE),
        "Owner with all quota slots sealed rejects openSession with ISE");
    expectIse(
        () -> bb.record("ownerA", "new-record", frame(1L, 500, 2000)),
        "Owner with all quota slots sealed rejects implicit record creation with ISE");

    check(bb.ownerSessionCount("ownerA") == 2, "OwnerA sealed session count unchanged after rejection");
    check(bb.sessionCount() == 2, "Global session count unchanged after rejection");
    check(bb.openReadOnlyReplay("ownerA", "sealed-1").frameAt(0).playerHp() == 1000, "sealed-1 intact");
    check(bb.openReadOnlyReplay("ownerA", "sealed-2").frameAt(0).playerHp() == 900, "sealed-2 intact");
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
