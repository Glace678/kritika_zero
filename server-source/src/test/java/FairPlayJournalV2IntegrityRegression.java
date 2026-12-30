import static org.jfzr.fairplay.FairPlayEnforcementEngine.*;

import java.nio.file.*;
import java.sql.*;
import java.util.*;
import java.util.concurrent.*;
import org.jfzr.admin.AdminSupport;
import org.jfzr.data.Database;
import org.jfzr.fairplay.*;

/**
 * Targeted adversarial, compatibility, integrity, and concurrency regression for FairPlay v2
 * evidence journal (monotonic timestamps, context binding, v1/v2 verification, startup self-check,
 * runtime tail-truncation anchor, and deferred-transaction SAVEPOINT retry).
 */
public final class FairPlayJournalV2IntegrityRegression {
  private static int assertions;

  private static void check(boolean ok, String label) {
    if (!ok) {
      throw new AssertionError("FAILED: " + label);
    }
    assertions++;
  }

  private static FairPlayEnforcementEngine engine() {
    return new FairPlayEnforcementEngine(Policy.standard());
  }

  private static Signal hardDamage(double observed) {
    return new Signal(Signal.Kind.DAMAGE, 100, observed, 1000.0, true);
  }

  private static void dropTriggers(Connection conn) throws SQLException {
    try (var st = conn.createStatement()) {
      st.execute("DROP TRIGGER IF EXISTS p9_evidence_no_UPDATE");
      st.execute("DROP TRIGGER IF EXISTS p9_evidence_no_DELETE");
    }
  }

  private static void testTimestampRollbackProtection(Path dir) throws Exception {
    Path dbPath = dir.resolve("inv10-rollback.sqlite");
    try (var db = new Database(dbPath.toString());
        var conn = db.open()) {
      createJournal(conn);
      var first = engine().assess(101L, 1_700_000_500_000L, hardDamage(50_000));
      journal(conn, first);
      check(verifyJournal(conn), "initial high-timestamp row verifies");

      var rolledBack = engine().assess(102L, 1_000L, hardDamage(60_000));
      boolean rejected = false;
      try {
        journal(conn, rolledBack);
      } catch (IllegalArgumentException expected) {
        rejected = "evidence_timestamp_rollback".equals(expected.getMessage());
      }
      check(rejected, "journal rejects timestamp rollback 1700000500000 -> 1000");
      check(
          AdminSupport.scalar(conn, "SELECT COUNT(*) FROM p9_fairplay_evidence") == 1L,
          "rejected rollback leaves row count unchanged");

      // Offline tamper: bypass triggers and insert a hash-valid v2 row with at=1000
      dropTriggers(conn);
      var head =
          AdminSupport.rows(
                  conn, "SELECT id,digest FROM p9_fairplay_evidence ORDER BY id DESC LIMIT 1")
              .getFirst();
      long nextId = ((Number) head.get("id")).longValue() + 1L;
      String prevDigest = String.valueOf(head.get("digest"));
      var payload = new LinkedHashMap<String, Object>();
      payload.put("v", 2);
      payload.put("observed", 60_000.0);
      payload.put("allowed", 1_000.0);
      payload.put("hard", true);
      payload.put("weight", 100);
      payload.put("account", "");
      payload.put("ip", "");
      payload.put("banId", 0L);
      payload.put("recordedAt", 1_700_000_500_100L);
      String detail = AdminSupport.json(payload);
      String forgedDigest =
          AdminSupport.sha(
              AdminSupport.json(
                  List.of(
                      nextId,
                      1_000L,
                      102L,
                      "DAMAGE",
                      100.0,
                      "AUTO_SUSPEND",
                      detail,
                      prevDigest)));
      AdminSupport.update(
          conn,
          "INSERT INTO p9_fairplay_evidence(id,at,owner,category,score,verdict,detail,previous,digest)"
              + " VALUES(?,?,?,?,?,?,?,?,?)",
          nextId,
          1_000L,
          102L,
          "DAMAGE",
          100.0,
          "AUTO_SUSPEND",
          detail,
          prevDigest,
          forgedDigest);
      check(
          !verifyJournal(conn),
          "verifyJournal returns false on hash-valid row with rolled-back timestamp at=1000");
    }
  }

  private static void testContextBindingTamperAndV1Compat(Path dir) throws Exception {
    Path dbPath = dir.resolve("context-binding.sqlite");
    try (var db = new Database(dbPath.toString())) {
      long beforeMs = System.currentTimeMillis();
      var dec = engine().assess(201L, beforeMs, new Signal(Signal.Kind.DAMAGE, 100, 55_000, 1000, true));
      long banId =
          FairPlayBanStore.enforceDecision(
              db, null, dec, "CheaterAlpha", "  ::ffff:203.0.113.77  ", true);
      check(banId > 0L, "enforceDecision created real banId");

      String detail;
      long rowId;
      try (var conn = db.open()) {
        check(verifyJournal(conn), "v2 enforced journal verifies");
        var row =
            AdminSupport.rows(conn, "SELECT id,detail FROM p9_fairplay_evidence ORDER BY id DESC LIMIT 1")
                .getFirst();
        rowId = ((Number) row.get("id")).longValue();
        detail = String.valueOf(row.get("detail"));
      }
      check(detail.startsWith("{\"v\":2,"), "detail uses v2 JSON object");
      check(detail.contains("\"weight\":100"), "detail binds signal weight");
      check(detail.contains("\"account\":\"CheaterAlpha\""), "detail binds account");
      check(detail.contains("\"ip\":\"203.0.113.77\""), "detail binds normalized IP");
      check(detail.contains("\"banId\":" + banId), "detail binds banId");
      check(detail.contains("\"recordedAt\":"), "detail binds server recordedAt");

      // Tamper with each protected field (id, banId, account, weight) on isolated copies
      assertTamperDetected(dbPath, dir, "tamper-id", "UPDATE p9_fairplay_evidence SET id=99 WHERE id=" + rowId);
      assertTamperDetected(
          dbPath,
          dir,
          "tamper-banId",
          "UPDATE p9_fairplay_evidence SET detail=replace(detail,'\"banId\":"
              + banId
              + "','\"banId\":999') WHERE id="
              + rowId);
      assertTamperDetected(
          dbPath,
          dir,
          "tamper-account",
          "UPDATE p9_fairplay_evidence SET detail=replace(detail,'CheaterAlpha','InnocentBob') WHERE id="
              + rowId);
      assertTamperDetected(
          dbPath,
          dir,
          "tamper-weight",
          "UPDATE p9_fairplay_evidence SET detail=replace(detail,'\"weight\":100','\"weight\":10') WHERE id="
              + rowId);
    }

    // Mixed v1 legacy row + v2 new row must verify cleanly
    Path mixedPath = dir.resolve("mixed-v1-v2.sqlite");
    try (var db = new Database(mixedPath.toString());
        var conn = db.open()) {
      createJournal(conn);
      String genesis = "0".repeat(64);
      String v1Detail = AdminSupport.json(List.of(50_000.0, 1_000.0, true));
      String v1Digest =
          AdminSupport.sha(
              AdminSupport.json(
                  List.of(1_700_000_000_000L, 301L, "DAMAGE", 100.0, "AUTO_SUSPEND", v1Detail, genesis)));
      AdminSupport.update(
          conn,
          "INSERT INTO p9_fairplay_evidence(id,at,owner,category,score,verdict,detail,previous,digest)"
              + " VALUES(?,?,?,?,?,?,?,?,?)",
          1L,
          1_700_000_000_000L,
          301L,
          "DAMAGE",
          100.0,
          "AUTO_SUSPEND",
          v1Detail,
          genesis,
          v1Digest);
      check(verifyJournal(conn), "legacy v1 row verifies");

      var v2Dec = engine().assess(302L, 1_700_000_001_000L, hardDamage(52_000));
      journal(conn, v2Dec);
      check(verifyJournal(conn), "mixed v1 + v2 journal verifies");
      check(
          AdminSupport.scalar(conn, "SELECT COUNT(*) FROM p9_fairplay_evidence") == 2L,
          "mixed v1 + v2 has 2 rows");
    }
  }

  private static void assertTamperDetected(Path sourceDb, Path dir, String tag, String tamperSql)
      throws Exception {
    Path copy = dir.resolve(tag + ".sqlite");
    Files.copy(sourceDb, copy, StandardCopyOption.REPLACE_EXISTING);
    try (var db = new Database(copy.toString());
        var conn = db.open()) {
      dropTriggers(conn);
      try (var st = conn.createStatement()) {
        st.executeUpdate(tamperSql);
      }
      check(!verifyJournal(conn), "verifyJournal detects " + tag);
    }
  }

  private static void testStartupSelfCheckAndTailTruncation(Path dir) throws Exception {
    // 1. Corrupted DB detected automatically by initOnce without crashing
    Path corruptPath = dir.resolve("startup-corrupt.sqlite");
    try (var seedDb = new Database(corruptPath.toString());
        var conn = seedDb.open()) {
      FairPlayBanStore.ensureSchema(conn);
      journal(conn, engine().assess(401L, 1_700_000_100_000L, hardDamage(50_000)));
      dropTriggers(conn);
      AdminSupport.update(conn, "UPDATE p9_fairplay_evidence SET verdict='TAMPERED' WHERE id=1");
    }
    try (var freshDb = new Database(corruptPath.toString())) {
      boolean ok = FairPlayBanStore.verifyJournalIntegrity(freshDb);
      check(!ok, "startup self-check returns false on corrupted DB");
      check(!FairPlayBanStore.journalIntegrityOk(freshDb), "journalIntegrityOk marked false on corrupt DB");
    }

    // 2. Runtime tail truncation detected via in-process head anchor after 3 writes
    Path truncPath = dir.resolve("tail-truncation.sqlite");
    try (var db = new Database(truncPath.toString())) {
      long baseAt = 1_700_000_200_000L;
      for (int i = 0; i < 3; i++) {
        var dec = engine().assess(500L + i, baseAt + i * 1_000L, hardDamage(50_000 + i));
        FairPlayBanStore.enforceDecision(db, null, dec, "user_" + i, "198.51.100." + (i + 1), false);
      }
      check(FairPlayBanStore.journalIntegrityOk(db), "integrity ok after 3 normal writes");

      // Bypass trigger and delete the 3rd (tail) row
      try (var conn = db.open()) {
        dropTriggers(conn);
        AdminSupport.update(conn, "DELETE FROM p9_fairplay_evidence WHERE id=3");
        // Note: SQLite table alone still has valid rows 1->2, so verifyJournal alone would return true!
        check(verifyJournal(conn), "raw verifyJournal sees valid prefix 1..2");
      }

      // Next enforceDecision / verifyJournalIntegrity must detect tail truncation via head anchor
      var dec4 = engine().assess(504L, baseAt + 4_000L, hardDamage(50_004));
      FairPlayBanStore.enforceDecision(db, null, dec4, "user_4", "198.51.100.4", false);
      check(
          !FairPlayBanStore.journalIntegrityOk(db),
          "in-process head anchor detects tail truncation on next write");
    }
  }

  private static void testDeferredTransactionConcurrency(Path dir) throws Exception {
    Path dbPath = dir.resolve("deferred-concurrency.sqlite");
    try (var db = new Database(dbPath.toString())) {
      try (var initConn = db.open()) {
        createJournal(initConn);
      }

      // Contend autoCommit=false writers against autoCommit=true writers
      int deferredThreads = 4;
      int autoCommitThreads = 4;
      int perThread = 8;
      long fixedAt = 1_700_000_300_000L;
      var gate = new CountDownLatch(1);
      var errors = new ConcurrentLinkedQueue<Throwable>();
      var pool = Executors.newFixedThreadPool(deferredThreads + autoCommitThreads);
      var futures = new ArrayList<Future<?>>();

      for (int t = 0; t < deferredThreads; t++) {
        int workerId = t;
        futures.add(
            pool.submit(
                () -> {
                  try {
                    gate.await(10, TimeUnit.SECONDS);
                    var fp = engine();
                    for (int i = 0; i < perThread; i++) {
                      var dec = fp.assess(700L + workerId * 100L + i, fixedAt, hardDamage(50_000 + i));
                      try (var conn = db.open()) {
                        conn.setAutoCommit(false);
                        journal(conn, dec);
                        conn.commit();
                      }
                    }
                  } catch (Throwable failure) {
                    errors.add(failure);
                  }
                }));
      }
      for (int t = 0; t < autoCommitThreads; t++) {
        int workerId = t;
        futures.add(
            pool.submit(
                () -> {
                  try {
                    gate.await(10, TimeUnit.SECONDS);
                    var fp = engine();
                    for (int i = 0; i < perThread; i++) {
                      var dec = fp.assess(900L + workerId * 100L + i, fixedAt, hardDamage(55_000 + i));
                      try (var conn = db.open()) {
                        journal(conn, dec);
                      }
                    }
                  } catch (Throwable failure) {
                    errors.add(failure);
                  }
                }));
      }

      gate.countDown();
      for (var f : futures) {
        f.get(30, TimeUnit.SECONDS);
      }
      pool.shutdown();
      check(errors.isEmpty(), "deferred + autoCommit concurrent journal errors: " + errors);
      try (var verifyConn = db.open()) {
        check(verifyJournal(verifyConn), "concurrent deferred journal chain valid");
        check(
            AdminSupport.scalar(verifyConn, "SELECT COUNT(*) FROM p9_fairplay_evidence")
                == (long) (deferredThreads + autoCommitThreads) * perThread,
            "all concurrent deferred + autoCommit rows persisted");
      }

      // Verify diagnostic SQLException when an outer read transaction genuinely cannot upgrade
      try (var locker = db.open();
          var reader = db.open()) {
        reader.setAutoCommit(false);
        AdminSupport.scalar(reader, "SELECT COUNT(*) FROM p9_fairplay_evidence");
        try (var st = locker.createStatement()) {
          st.execute("BEGIN IMMEDIATE");
          AdminSupport.update(
              locker,
              "CREATE TABLE IF NOT EXISTS fp_lock_probe(x INTEGER)");
          boolean threwDiagnostic = false;
          try {
            var dec = engine().assess(9999L, fixedAt + 1_000L, hardDamage(60_000));
            journal(reader, dec);
          } catch (SQLException expected) {
            threwDiagnostic =
                expected.getMessage() != null && expected.getMessage().contains("SQLITE_BUSY");
          }
          check(threwDiagnostic, "unupgradable outer read txn throws diagnostic SQLITE_BUSY SQLException");
          st.execute("ROLLBACK");
        } finally {
          reader.rollback();
        }
      }
    }
  }

  public static void main(String[] args) throws Exception {
    Path dir = Files.createTempDirectory("fp-journal-v2-integrity-");
    try {
      testTimestampRollbackProtection(dir);
      testContextBindingTamperAndV1Compat(dir);
      testStartupSelfCheckAndTailTruncation(dir);
      testDeferredTransactionConcurrency(dir);
    } finally {
      try (var stream = Files.walk(dir)) {
        stream.sorted(Comparator.reverseOrder()).forEach(path -> path.toFile().delete());
      }
    }
    System.out.println("FairPlayJournalV2IntegrityRegression PASS assertions=" + assertions);
  }
}
