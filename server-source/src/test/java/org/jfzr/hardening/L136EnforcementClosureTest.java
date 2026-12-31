package org.jfzr.hardening;

import io.netty.channel.embedded.EmbeddedChannel;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import org.jfzr.admin.AdminSupport;
import org.jfzr.data.Database;
import org.jfzr.fairplay.FairPlayBanStore;
import org.jfzr.fairplay.FairPlayEnforcementEngine;
import org.jfzr.fairplay.FairPlayReportBridge;
import org.jfzr.fairplay.FairPlayRiskRegistry;
import org.jfzr.fairplay.Signal;
import org.jfzr.session.Session;

/**
 * L136 enforcement closure verification:
 * INV-1 ban idempotency, INV-2 RFC 5952 IPv6 canonicalization, INV-3 unban risk reset,
 * v1/v2 evidence journal tamper + timestamp monotonicity, fail-closed kick on DB error,
 * and torn-read policy threshold fallback.
 */
public final class L136EnforcementClosureTest {
  private static int assertions;

  private static void check(boolean condition, String label) {
    if (!condition) {
      throw new AssertionError("FAILED: " + label);
    }
    assertions++;
  }

  public static void main(String[] args) throws Exception {
    Path dir = Files.createTempDirectory("l136-enforcement-closure-");
    try {
      verifyInv1BanIdempotency(dir);
      verifyInv2Ipv6Rfc5952(dir);
      verifyInv3UnbanResetsRisk(dir);
      verifyV1V2JournalAndMonotonicity(dir);
      verifyFailClosedKickOnDbFailure(dir);
      verifyPolicyTornReadProtection();
      System.out.println("L136EnforcementClosureTest PASS assertions=" + assertions);
    } finally {
      try (var stream = Files.walk(dir)) {
        stream.sorted(Comparator.reverseOrder()).forEach(path -> path.toFile().delete());
      }
    }
  }

  private static void verifyInv1BanIdempotency(Path dir) throws Exception {
    try (var db = new Database(dir.resolve("inv1.sqlite").toString())) {
      var engine = new FairPlayEnforcementEngine(FairPlayEnforcementEngine.Policy.standard());
      Signal hardSig = new Signal(Signal.Kind.DAMAGE, 100, 50_000, 1_000, true);
      var dec1 = engine.assess(101L, 1_000L, hardSig);
      var dec2 = engine.assess(101L, 1_010L, hardSig);
      long ban1 = FairPlayBanStore.enforceDecision(db, null, dec1, "CheaterOne", "10.0.0.1", true);
      long ban2 = FairPlayBanStore.enforceDecision(db, null, dec2, "cheaterone", "10.0.0.1", true);
      check(ban1 > 0 && ban1 == ban2, "INV_1 sequential enforceDecision reuses banId");
      try (var conn = db.open()) {
        long activeRows =
            AdminSupport.scalar(
                conn,
                "SELECT COUNT(*) FROM p9_fairplay_bans WHERE active=1 AND target_type='ACCOUNT' AND LOWER(target_value)='cheaterone'");
        check(activeRows == 1, "INV_1_BAN_IDEMPOTENCY activeRows=1 (got " + activeRows + ")");
      }

      // Upgrade QUARANTINE (1800s) -> AUTO_SUSPEND (permanent expires_at=0) in-place
      var qEngine = new FairPlayEnforcementEngine(FairPlayEnforcementEngine.Policy.standard());
      Signal qSig = new Signal(Signal.Kind.GEOMETRY, 85, 1.0, 0.0, false);
      var qDec = qEngine.assess(102L, 2_000L, qSig);
      check(qDec.grade() == FairPlayEnforcementEngine.Grade.QUARANTINE, "qDec is QUARANTINE");
      long qBanId = FairPlayBanStore.enforceDecision(db, null, qDec, "Upgrader", "10.0.0.2", true);
      var sDec = qEngine.assess(102L, 2_050L, hardSig);
      check(sDec.grade() == FairPlayEnforcementEngine.Grade.AUTO_SUSPEND, "sDec is AUTO_SUSPEND");
      long sBanId = FairPlayBanStore.enforceDecision(db, null, sDec, "Upgrader", "10.0.0.2", true);
      check(qBanId > 0 && qBanId == sBanId, "upgrade reuses existing banId");
      try (var conn = db.open()) {
        var rows =
            AdminSupport.rows(
                conn,
                "SELECT expires_at, reason FROM p9_fairplay_bans WHERE active=1 AND target_type='ACCOUNT' AND LOWER(target_value)='upgrader'");
        check(rows.size() == 1, "upgrade keeps exactly 1 active row");
        check(((Number) rows.getFirst().get("expires_at")).longValue() == 0L, "upgraded to permanent");
        check(String.valueOf(rows.getFirst().get("reason")).contains("DAMAGE"), "reason updated on upgrade");
      }

      // Downgrade attempt (permanent -> timed QUARANTINE) preserves permanent expires_at=0
      var qEngine2 = new FairPlayEnforcementEngine(FairPlayEnforcementEngine.Policy.standard());
      var qDec2 = qEngine2.assess(102L, 3_000L, qSig);
      long afterDowngrade =
          FairPlayBanStore.enforceDecision(db, null, qDec2, "Upgrader", "10.0.0.2", true);
      check(afterDowngrade == qBanId, "downgrade reuses existing banId");
      try (var conn = db.open()) {
        long expires =
            AdminSupport.scalar(conn, "SELECT expires_at FROM p9_fairplay_bans WHERE id=?", qBanId);
        check(expires == 0L, "downgrade does not shorten permanent ban");
      }

      // Concurrent 8-thread enforceDecision on same account -> 1 active row
      int threads = 8;
      var gate = new CountDownLatch(1);
      var errors = new ConcurrentLinkedQueue<Throwable>();
      var banIds = new ConcurrentLinkedQueue<Long>();
      var pool = Executors.newFixedThreadPool(threads);
      List<Future<?>> futures = new ArrayList<>();
      for (int i = 0; i < threads; i++) {
        int idx = i;
        futures.add(
            pool.submit(
                () -> {
                  try {
                    gate.await(5, TimeUnit.SECONDS);
                    var eng = new FairPlayEnforcementEngine(FairPlayEnforcementEngine.Policy.standard());
                    var dec = eng.assess(200L, 10_000L + idx, hardSig);
                    long id =
                        FairPlayBanStore.enforceDecision(db, null, dec, "RaceTarget", "10.0.0.9", true);
                    banIds.add(id);
                  } catch (Throwable t) {
                    errors.add(t);
                  }
                }));
      }
      gate.countDown();
      for (var f : futures) {
        f.get(15, TimeUnit.SECONDS);
      }
      pool.shutdown();
      check(errors.isEmpty(), "concurrent same-account enforceDecision no errors: " + errors);
      check(banIds.stream().distinct().count() == 1, "concurrent same-account returns single banId");
      try (var conn = db.open()) {
        long activeRows =
            AdminSupport.scalar(
                conn,
                "SELECT COUNT(*) FROM p9_fairplay_bans WHERE active=1 AND target_type='ACCOUNT' AND LOWER(target_value)='racetarget'");
        check(activeRows == 1, "concurrent same-account activeRows=1");
        check(FairPlayEnforcementEngine.verifyJournal(conn), "INV_1 journal valid");
      }
    }
  }

  private static void verifyInv2Ipv6Rfc5952(Path dir) throws Exception {
    try (var db = new Database(dir.resolve("inv2.sqlite").toString())) {
      long ban1;
      long ban2;
      long banMapped;
      long banTieBreak;
      long banSingleZero;
      try (var conn = db.open()) {
        ban1 = FairPlayBanStore.ban(conn, "IP", "2001:db8::1", 3600, "ipv6_canonical", "gm");
        ban2 =
            FairPlayBanStore.ban(
                conn, "IP", "2001:0DB8:0000:0000:0000:0000:0000:0002", 3600, "ipv6_expanded", "gm");
        banMapped =
            FairPlayBanStore.ban(conn, "IP", "::ffff:c0a8:015a", 3600, "ipv4_mapped_hex", "gm");
        banTieBreak =
            FairPlayBanStore.ban(conn, "IP", "2001:0db8:0:0:1:0:0:1", 3600, "tie_break", "gm");
        banSingleZero =
            FairPlayBanStore.ban(conn, "IP", "2001:db8:0:1:1:1:1:1", 3600, "single_zero", "gm");

        var r2 = AdminSupport.rows(conn, "SELECT target_value FROM p9_fairplay_bans WHERE id=?", ban2);
        check("2001:db8::2".equals(r2.getFirst().get("target_value")), "expanded IPv6 stored as RFC 5952");
        var rMap =
            AdminSupport.rows(conn, "SELECT target_value FROM p9_fairplay_bans WHERE id=?", banMapped);
        check("192.168.1.90".equals(rMap.getFirst().get("target_value")), "::ffff:hex mapped to IPv4");
        var rTie =
            AdminSupport.rows(conn, "SELECT target_value FROM p9_fairplay_bans WHERE id=?", banTieBreak);
        check("2001:db8::1:0:0:1".equals(rTie.getFirst().get("target_value")), "RFC 5952 leftmost tie-break");
        var rSingle =
            AdminSupport.rows(conn, "SELECT target_value FROM p9_fairplay_bans WHERE id=?", banSingleZero);
        check(
            "2001:db8:0:1:1:1:1:1".equals(rSingle.getFirst().get("target_value")),
            "RFC 5952 does not compress single zero group");

        // Re-banning expanded form of ban1 deduplicates to ban1
        long dupId =
            FairPlayBanStore.ban(
                conn, "IP", "2001:0db8:0000:0000:0000:0000:0000:0001", 3600, "dup_ipv6", "gm");
        check(dupId == ban1, "expanded IPv6 ban deduplicates against compressed ban");
      }

      Map<String, Object> hitExpanded =
          FairPlayBanStore.activeBan(db, "", 0L, "2001:0db8:0000:0000:0000:0000:0000:0001");
      Map<String, Object> hitUpperBracketZone =
          FairPlayBanStore.activeBan(db, "", 0L, "[2001:DB8::1%eth0]");
      check(
          hitExpanded != null && ((Number) hitExpanded.get("id")).longValue() == ban1,
          "INV_2_IPV6_RFC5952_MATCH expanded IPv6 hits 2001:db8::1");
      check(
          hitUpperBracketZone != null && ((Number) hitUpperBracketZone.get("id")).longValue() == ban1,
          "bracketed uppercase zone IPv6 hits 2001:db8::1");
      check(
          FairPlayBanStore.activeBan(db, "", 0L, "192.168.1.90") != null
              && FairPlayBanStore.activeBan(db, "", 0L, "::ffff:192.168.1.90") != null,
          "IPv4-mapped hex ban hits dotted IPv4 and ::ffff: form");
      check(
          FairPlayBanStore.activeBan(db, "", 0L, "non-ip-hostname.invalid") == null,
          "non-literal hostname safely degrades without DNS lookup or exception");
    }
  }

  private static void verifyInv3UnbanResetsRisk(Path dir) throws Exception {
    try (var db = new Database(dir.resolve("inv3.sqlite").toString())) {
      var policy = FairPlayEnforcementEngine.Policy.standard();
      Signal softSig = new Signal(Signal.Kind.SPEED, 30, 12.0, 6.0, false);

      // Case A: unban(Database, banId, actor) resets risk window
      long baseMs = 1_700_000_000_000L;
      FairPlayEnforcementEngine.Decision sixth = null;
      for (int i = 0; i < 6; i++) {
        var eng = FairPlayRiskRegistry.engineFor(db, "falsely_banned", 301L, policy);
        sixth = eng.assessMonotonic(301L, baseMs + i * 30_000L, softSig);
      }
      check(
          sixth != null && sixth.grade() == FairPlayEnforcementEngine.Grade.QUARANTINE,
          "6 soft violations reach QUARANTINE");
      long banId =
          FairPlayBanStore.enforceDecision(db, null, sixth, "falsely_banned", "10.0.0.3", true);
      check(banId > 0, "falsely_banned persisted ban");
      check(FairPlayBanStore.unban(db, banId, "gm_admin"), "unban(db, banId, actor) succeeds");

      var afterEngine = FairPlayRiskRegistry.engineFor(db, "falsely_banned", 301L, policy);
      var afterDecision =
          afterEngine.assessMonotonic(301L, baseMs + 5 * 30_000L + 120_000L, softSig);
      check(
          afterDecision.grade() == FairPlayEnforcementEngine.Grade.OBSERVE,
          "INV_3_UNBAN_RESETS_RISK afterGrade=OBSERVE (got " + afterDecision.grade() + ")");

      // Case B: unban(Connection, banId, actor) without Database also resets matching DB bucket
      FairPlayEnforcementEngine.Decision sixthB = null;
      for (int i = 0; i < 6; i++) {
        var eng = FairPlayRiskRegistry.engineFor(db, "conn_unban_user", 302L, policy);
        sixthB = eng.assessMonotonic(302L, baseMs + i * 30_000L, softSig);
      }
      long banIdB =
          FairPlayBanStore.enforceDecision(db, null, sixthB, "conn_unban_user", "10.0.0.4", true);
      try (var conn = db.open()) {
        check(FairPlayBanStore.unban(conn, banIdB, "gm_conn"), "unban(conn, banId, actor) succeeds");
      }
      var afterEngineB = FairPlayRiskRegistry.engineFor(db, "conn_unban_user", 302L, policy);
      var afterDecisionB =
          afterEngineB.assessMonotonic(302L, baseMs + 5 * 30_000L + 120_000L, softSig);
      check(
          afterDecisionB.grade() == FairPlayEnforcementEngine.Grade.OBSERVE,
          "unban(conn) resets risk -> OBSERVE (got " + afterDecisionB.grade() + ")");
    }
  }

  private static void verifyV1V2JournalAndMonotonicity(Path dir) throws Exception {
    // 1. Mixed v1 + v2 valid chain
    try (var db = new Database(dir.resolve("journal-valid.sqlite").toString())) {
      var eng = new FairPlayEnforcementEngine(FairPlayEnforcementEngine.Policy.standard());
      var d1 = eng.assess(401L, 1_000L, new Signal(Signal.Kind.SPEED, 30, 10, 6, false));
      var d2 = eng.assess(401L, 2_000L, new Signal(Signal.Kind.DAMAGE, 100, 99999, 1000, true));
      try (var conn = db.open()) {
        FairPlayBanStore.ensureSchema(conn);
        FairPlayEnforcementEngine.journal(conn, d1); // v1 record
      }
      long banId =
          FairPlayBanStore.enforceDecision(
              db, null, d2, "journal_user", "2001:0db8:0000:0000:0000:0000:0000:0009", true);
      check(banId > 0, "v2 enforceDecision banId > 0");
      check(FairPlayBanStore.verifyJournal(db), "FairPlayBanStore.verifyJournal passes on v1+v2 chain");
      try (var conn = db.open()) {
        var rows = AdminSupport.rows(conn, "SELECT detail FROM p9_fairplay_evidence ORDER BY id");
        check(rows.size() == 2, "2 evidence rows");
        String v1Detail = String.valueOf(rows.get(0).get("detail"));
        String v2Detail = String.valueOf(rows.get(1).get("detail"));
        check(v1Detail.startsWith("["), "first row is v1 array detail");
        check(v2Detail.startsWith("{\"v\":2,"), "second row is v2 object detail");
        check(v2Detail.contains("\"account\":\"journal_user\""), "v2 detail contains account");
        check(v2Detail.contains("\"ip\":\"2001:db8::9\""), "v2 detail contains normalized RFC 5952 IP");
        check(v2Detail.contains("\"weight\":100"), "v2 detail contains weight");
        check(v2Detail.contains("\"ban_id\":" + banId), "v2 detail contains ban_id");
      }
    }

    // 2. Content tampering fails verifyJournal
    try (var db = new Database(dir.resolve("journal-tamper.sqlite").toString())) {
      var eng = new FairPlayEnforcementEngine(FairPlayEnforcementEngine.Policy.standard());
      var dec = eng.assess(402L, 5_000L, new Signal(Signal.Kind.DAMAGE, 100, 99999, 1000, true));
      FairPlayBanStore.enforceDecision(db, null, dec, "tamper_target", "10.0.0.8", true);
      try (var conn = db.open();
          var st = conn.createStatement()) {
        st.execute("DROP TRIGGER IF EXISTS p9_evidence_no_UPDATE");
        st.execute(
            "UPDATE p9_fairplay_evidence SET detail=REPLACE(detail,'tamper_target','forged_user')");
        check(!FairPlayEnforcementEngine.verifyJournal(conn), "tampered v2 detail rejected");
      }
    }

    // 3. Timestamp inversion (even with recomputed valid hashes) fails verifyJournal
    try (var db = new Database(dir.resolve("journal-time-inversion.sqlite").toString())) {
      try (var conn = db.open()) {
        FairPlayEnforcementEngine.createJournal(conn);
        String zero = "0".repeat(64);
        Map<String, Object> d1Obj = new LinkedHashMap<>();
        d1Obj.put("v", 2);
        d1Obj.put("observed", 10.0);
        d1Obj.put("allowed", 6.0);
        d1Obj.put("hard", false);
        d1Obj.put("weight", 30);
        d1Obj.put("account", "t1");
        d1Obj.put("ip", "");
        d1Obj.put("ban_id", 0L);
        String detail1 = AdminSupport.json(d1Obj);
        String hash1 =
            AdminSupport.sha(
                AdminSupport.json(List.of("v2", 2000L, 1L, "SPEED", 30.0, "OBSERVE", detail1, zero)));
        AdminSupport.update(
            conn,
            "INSERT INTO p9_fairplay_evidence(at,owner,category,score,verdict,detail,previous,digest) VALUES(?,?,?,?,?,?,?,?)",
            2000L,
            1L,
            "SPEED",
            30.0,
            "OBSERVE",
            detail1,
            zero,
            hash1);
        String hash2 =
            AdminSupport.sha(
                AdminSupport.json(List.of("v2", 1000L, 1L, "SPEED", 30.0, "OBSERVE", detail1, hash1)));
        AdminSupport.update(
            conn,
            "INSERT INTO p9_fairplay_evidence(at,owner,category,score,verdict,detail,previous,digest) VALUES(?,?,?,?,?,?,?,?)",
            1000L,
            1L,
            "SPEED",
            30.0,
            "OBSERVE",
            detail1,
            hash1,
            hash2);
        check(
            !FairPlayEnforcementEngine.verifyJournal(conn),
            "timestamp inversion rejected even with valid hash chain");
      }
    }
  }

  private static void verifyFailClosedKickOnDbFailure(Path dir) throws Exception {
    String prevEnforce = System.getProperty("jfzr.p9.fairplayEnforce");
    System.setProperty("jfzr.p9.fairplayEnforce", "true");
    Database db = new Database(dir.resolve("fail-closed-kick.sqlite").toString());
    db.close(); // Force DB write failure inside enforceDecision
    EmbeddedChannel channel = new EmbeddedChannel();
    Session session = new Session("l136-fail-closed", channel, null);
    session.account("fail_closed_acc");
    session.characterId(501);
    try {
      Signal sig = FairPlayReportBridge.recordGeometryViolation(db, session);
      check(!sig.allowedEvent(), "geometry violation produced non-OK signal");
      check(session.isRevoked(), "fail-closed revokes high-severity session when DB write throws");
      check(!channel.isOpen(), "fail-closed closes channel when DB write throws");
    } finally {
      FairPlayReportBridge.clear(session);
      channel.finishAndReleaseAll();
      if (prevEnforce == null) {
        System.clearProperty("jfzr.p9.fairplayEnforce");
      } else {
        System.setProperty("jfzr.p9.fairplayEnforce", prevEnforce);
      }
    }
  }

  private static void verifyPolicyTornReadProtection() {
    // 1. Transient torn read recovers on retry
    AtomicInteger calls = new AtomicInteger();
    FairPlayEnforcementEngine.Policy recovered =
        FairPlayReportBridge.resolvePolicy(
            () -> calls.getAndIncrement() == 0 ? 50.0 : 25.0,
            () -> 40.0,
            () -> 75.0,
            () -> 95.0);
    check(recovered.watch() == 25.0 && recovered.correct() == 40.0, "transient torn read recovers on retry");

    // 2. Persistent torn read falls back to Policy.standard() without throwing
    FairPlayEnforcementEngine.Policy fallbackTorn =
        FairPlayReportBridge.resolvePolicy(() -> 90.0, () -> 60.0, () -> 40.0, () -> 20.0);
    check(
        fallbackTorn.equals(FairPlayEnforcementEngine.Policy.standard()),
        "persistent torn read falls back to Policy.standard()");

    // 3. NaN / exception falls back to Policy.standard()
    FairPlayEnforcementEngine.Policy fallbackNan =
        FairPlayReportBridge.resolvePolicy(() -> Double.NaN, () -> 60.0, () -> 85.0, () -> 100.0);
    check(
        fallbackNan.equals(FairPlayEnforcementEngine.Policy.standard()),
        "NaN threshold falls back to Policy.standard()");
    FairPlayEnforcementEngine.Policy fallbackEx =
        FairPlayReportBridge.resolvePolicy(
            () -> {
              throw new IllegalStateException("simulated tuning error");
            },
            () -> 60.0,
            () -> 85.0,
            () -> 100.0);
    check(
        fallbackEx.equals(FairPlayEnforcementEngine.Policy.standard()),
        "exception in threshold reader falls back to Policy.standard()");
  }
}
