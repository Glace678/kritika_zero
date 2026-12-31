package org.jfzr.forensics;

import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.PreparedStatement;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import org.jfzr.admin.AdminSupport;
import org.jfzr.data.Database;
import org.jfzr.fairplay.FairPlayBanStore;
import org.jfzr.fairplay.FairPlayEnforcementEngine;
import org.jfzr.fairplay.SessionObservations;
import org.jfzr.fairplay.Signal;
import org.jfzr.fairplay.telemetry.SequentialMonitor;
import org.jfzr.fairplay.telemetry.SplitCalibration;
import static org.jfzr.forensics.L120EvidenceBundleModels_PR1444.*;
import org.jfzr.forensics.L120EvidenceBundleModels_PR1444.*;

/**
 * Unit and benchmark tests for L120 read-only multi-source forensic evidence bundle exporter.
 * Covers empty/missing tables, PRAGMA query_only=ON zero-write guarantee, sec/ms timestamp
 * alignment, configurable truncation limits, L116-L119 extensions, telemetry isolation, and <= 50ms
 * single-case export latency.
 */
public final class L120EvidenceBundleExporterTest_PR1444 {
  private static int assertions;

  private L120EvidenceBundleExporterTest_PR1444() {}

  public static void main(String[] args) throws Exception {
    Class.forName("org.sqlite.JDBC");
    Path tmpDir = Files.createTempDirectory("l120-forensics-test-");
    try {
      testEmptyDatabaseAndMissingTablesReadOnly(tmpDir.resolve("empty.db"));
      testReadOnlyZeroMutationAndTimestampAlignment(tmpDir.resolve("align.db"));
      testNoSilentTruncationAndConfigurableMaxRows(tmpDir.resolve("truncation.db"));
      testExtensionsFullPartialAndRedactionIntegrity(tmpDir.resolve("extensions.db"));
      testSessionObservationsAndTelemetryReviewIsolation(tmpDir.resolve("telemetry.db"));
      testPerformanceBenchmark500SignalsAnd4Extensions(tmpDir.resolve("bench.db"));
      System.out.println("ALL L120 TESTS PASSED (" + assertions + " assertions)");
    } finally {
      deleteRecursively(tmpDir);
    }
  }

  private static void check(boolean condition, String label) {
    if (!condition) {
      throw new AssertionError("Assertion failed: " + label);
    }
    assertions++;
  }

  private static Connection openReadOnlyQueryConnection(Path dbPath) throws SQLException {
    Connection conn = DriverManager.getConnection("jdbc:sqlite:" + dbPath.toAbsolutePath());
    try (Statement stmt = conn.createStatement()) {
      stmt.execute("PRAGMA query_only = ON");
    }
    return conn;
  }

  private static void assertQueryOnlyBlocksWrites(Connection readOnlyConn) {
    try (Statement stmt = readOnlyConn.createStatement()) {
      stmt.execute("CREATE TABLE should_fail_in_query_only(id INTEGER)");
      throw new AssertionError("PRAGMA query_only = ON did not block DDL");
    } catch (SQLException expected) {
      assertions++;
    }
  }

  private static void testEmptyDatabaseAndMissingTablesReadOnly(Path dbPath) throws Exception {
    try (Connection init = DriverManager.getConnection("jdbc:sqlite:" + dbPath.toAbsolutePath())) {
      check(init != null, "empty db file created");
    }
    try (Connection ro = openReadOnlyQueryConnection(dbPath)) {
      assertQueryOnlyBlocksWrites(ro);
      CaseRequest req =
          new CaseRequest(
              "CASE-L120-EMPTY",
              "PlayerOne",
              1001L,
              1_700_000_000_000L,
              1_700_003_600_000L,
              RedactionMode.NONE,
              "audit-secret-key");
      EvidenceBundle bundle = L120EvidenceBundleExporter_PR1444.export(ro, req);

      check(!bundle.meta().evidenceTablePresent(), "evidence table absent");
      check(!bundle.meta().bansTablePresent(), "bans table absent");
      check(!bundle.signals().tablePresent(), "signals section marks table absent");
      check(bundle.signals().items().isEmpty(), "signals empty");
      check(!bundle.bans().tablePresent(), "bans section marks table absent");
      check(bundle.bans().items().isEmpty(), "bans empty");
      check(!bundle.sessionSummary().available(), "session summary unavailable");
      check(!bundle.telemetryReview().present(), "telemetry review absent");
      check(bundle.telemetryReview().isolatedFromEnforcement(), "telemetry isolated");
      check(!bundle.forensicsExtensions().l116RmtGraph().present(), "L116 absent");
      check(!bundle.forensicsExtensions().l117Kinematics().present(), "L117 absent");
      check(!bundle.forensicsExtensions().l118DungeonStats().present(), "L118 absent");
      check(!bundle.forensicsExtensions().l119StudioCluster().present(), "L119 absent");
      check(
          L120EvidenceBundleExporter_PR1444.verifyIntegrity(bundle, "audit-secret-key"),
          "empty bundle integrity verified");
    }
  }

  private static void testReadOnlyZeroMutationAndTimestampAlignment(Path dbPath) throws Exception {
    long winStartSec = 1_700_000_100L;
    long winEndSec = 1_700_000_200L;
    long winStartMs = winStartSec * 1000L;
    long winEndMs = winEndSec * 1000L + 999L;

    try (Connection rw = DriverManager.getConnection("jdbc:sqlite:" + dbPath.toAbsolutePath())) {
      FairPlayBanStore.ensureSchema(rw);
      insertEvidence(rw, winStartMs - 1L, 5001L, "SPEED", 35.0, "OBSERVE", "d0", "h0");
      insertEvidence(rw, winStartMs, 5001L, "SPEED", 40.0, "OBSERVE", "d1", "h1");
      insertEvidence(rw, winStartMs + 500L, 5001L, "DAMAGE", 70.0, "CORRECT", "d2", "h2");
      insertEvidence(rw, winEndMs, 5001L, "DISCONTINUITY", 90.0, "QUARANTINE", "d3", "h3");
      insertEvidence(rw, winEndMs + 1L, 5001L, "RATE", 50.0, "OBSERVE", "d4", "h4");
      insertEvidence(rw, winStartMs + 500L, 9999L, "SPEED", 80.0, "CORRECT", "d5", "h5");

      insertBan(rw, winStartSec - 1L, 0L, "ACCOUNT", "hero_acc", "old", "gm", 1, null, null);
      insertBan(rw, winStartSec, 0L, "ACCOUNT", "hero_acc", "perm_ban", "gm", 1, null, null);
      insertBan(
          rw,
          winStartSec + 50L,
          winStartSec + 1850L,
          "CHARACTER",
          "5001",
          "temp_ban",
          "fairplay-engine",
          0,
          winStartSec + 650L,
          "gm_reviewer");
      insertBan(rw, winEndSec + 1L, 0L, "ACCOUNT", "hero_acc", "after", "gm", 1, null, null);
      insertBan(rw, winStartSec + 10L, 0L, "ACCOUNT", "other_acc", "other", "gm", 1, null, null);
    }

    try (Connection ro = openReadOnlyQueryConnection(dbPath)) {
      assertQueryOnlyBlocksWrites(ro);
      long beforeEvidence = AdminSupport.scalar(ro, "SELECT COUNT(*) FROM p9_fairplay_evidence");
      long beforeBans = AdminSupport.scalar(ro, "SELECT COUNT(*) FROM p9_fairplay_bans");

      CaseRequest req =
          new CaseRequest(
              "CASE-L120-ALIGN",
              "HERO_ACC",
              5001L,
              winStartMs,
              winEndMs,
              RedactionMode.NONE,
              "");
      EvidenceBundle bundle = L120EvidenceBundleExporter_PR1444.export(ro, req);

      check(bundle.signals().items().size() == 3, "exact 3 signals in ms window");
      check(bundle.signals().items().get(0).atMs() == winStartMs, "first signal at start boundary");
      check(bundle.signals().items().get(2).atMs() == winEndMs, "last signal at end boundary");

      check(bundle.bans().items().size() == 2, "exact 2 bans in aligned sec window");
      BanRecord perm = bundle.bans().items().get(0);
      check(perm.createdAtSec() == winStartSec, "perm raw sec preserved");
      check(perm.createdAtMs() == winStartSec * 1000L, "perm ms normalized");
      check(perm.expiresAtSec() == 0L && perm.expiresAtMs() == 0L, "perm expires stays 0");
      check(perm.unbannedAtSec() == null && perm.unbannedAtMs() == null, "perm unbanned null");
      check(perm.active(), "perm active");

      BanRecord temp = bundle.bans().items().get(1);
      check(temp.createdAtSec() == winStartSec + 50L, "temp raw sec preserved");
      check(temp.createdAtMs() == (winStartSec + 50L) * 1000L, "temp created ms normalized");
      check(temp.expiresAtSec() == winStartSec + 1850L, "temp expires sec preserved");
      check(temp.expiresAtMs() == (winStartSec + 1850L) * 1000L, "temp expires ms normalized");
      check(temp.unbannedAtSec() == winStartSec + 650L, "temp unbanned sec preserved");
      check(temp.unbannedAtMs() == (winStartSec + 650L) * 1000L, "temp unbanned ms normalized");
      check(!temp.active(), "temp inactive after unban");
      check("gm_reviewer".equals(temp.unbannedBy()), "unbannedBy preserved");

      // Sub-second window strictly inside (winStartSec*1000, (winStartSec+1)*1000) excludes ban
      CaseRequest subSecReq =
          new CaseRequest(
              "CASE-L120-SUBSEC",
              "hero_acc",
              5001L,
              winStartMs + 200L,
              winStartMs + 800L,
              RedactionMode.NONE,
              "");
      EvidenceBundle subSecBundle = L120EvidenceBundleExporter_PR1444.export(ro, subSecReq);
      check(subSecBundle.signals().items().size() == 1, "sub-second ms signal included");
      check(subSecBundle.bans().items().isEmpty(), "sub-second window excludes earlier sec ban");

      long afterEvidence = AdminSupport.scalar(ro, "SELECT COUNT(*) FROM p9_fairplay_evidence");
      long afterBans = AdminSupport.scalar(ro, "SELECT COUNT(*) FROM p9_fairplay_bans");
      check(beforeEvidence == afterEvidence, "evidence table zero mutation");
      check(beforeBans == afterBans, "bans table zero mutation");
    }
  }

  private static void testNoSilentTruncationAndConfigurableMaxRows(Path dbPath) throws Exception {
    long baseMs = 1_700_100_000_000L;
    long baseSec = baseMs / 1000L;
    try (Connection rw = DriverManager.getConnection("jdbc:sqlite:" + dbPath.toAbsolutePath())) {
      FairPlayBanStore.ensureSchema(rw);
      rw.setAutoCommit(false);
      for (int i = 0; i < 250; i++) {
        insertEvidence(
            rw, baseMs + i * 10L, 7001L, "SPEED", 32.0 + (i % 10), "OBSERVE", "[]", "sig-" + i);
      }
      for (int i = 0; i < 220; i++) {
        insertBan(
            rw, baseSec + i, 0L, "ACCOUNT", "bulk_acc", "reason-" + i, "system", 1, null, null);
      }
      rw.commit();
    }

    try (Connection ro = openReadOnlyQueryConnection(dbPath)) {
      CaseRequest defaultLimitReq =
          new CaseRequest(
              "CASE-L120-FULL",
              "bulk_acc",
              7001L,
              baseMs,
              baseMs + 500_000L,
              RedactionMode.NONE,
              "");
      EvidenceBundle full = L120EvidenceBundleExporter_PR1444.export(ro, defaultLimitReq);
      check(full.signals().items().size() == 250, "all 250 signals returned without LIMIT 100");
      check(!full.signals().truncated(), "signals not truncated at default 10,000");
      check(full.bans().items().size() == 220, "all 220 bans returned without LIMIT 200");
      check(!full.bans().truncated(), "bans not truncated at default 10,000");

      CaseRequest cappedReq =
          new CaseRequest(
              "CASE-L120-CAP",
              "bulk_acc",
              7001L,
              baseMs,
              baseMs + 500_000L,
              RedactionMode.NONE,
              "",
              50);
      EvidenceBundle capped = L120EvidenceBundleExporter_PR1444.export(ro, cappedReq);
      check(capped.signals().items().size() == 50, "signals capped at 50");
      check(capped.signals().truncated(), "signals truncated flag set");
      check(capped.bans().items().size() == 50, "bans capped at 50");
      check(capped.bans().truncated(), "bans truncated flag set");
    }
  }

  private static void testExtensionsFullPartialAndRedactionIntegrity(Path dbPath) throws Exception {
    long baseSec = 1_700_200_000L;
    long baseMs = baseSec * 1000L;
    try (Connection rw = DriverManager.getConnection("jdbc:sqlite:" + dbPath.toAbsolutePath())) {
      FairPlayBanStore.ensureSchema(rw);
      insertBan(rw, baseSec, 0L, "ACCOUNT", "sensitiveplayer", "rmt", "gm", 1, null, null);
    }

    ForensicsExtensionsInput partialInput =
        new ForensicsExtensionsInput(
            ExtensionSlice.present(
                ENGINE_L116_RMT_GRAPH,
                baseMs + 100L,
                "Suspicious gold funnel",
                Map.of("edgeCount", 12, "riskScore", 0.94),
                List.of(Map.of("peer", "mule_01", "gold", 5_000_000L))),
            null,
            ExtensionSlice.present(
                ENGINE_L118_DUNGEON_STATS,
                baseMs + 200L,
                "Sub-10s clear outlier",
                Map.of("clearTimeMs", 8400L, "zScore", 5.2),
                List.of()),
            null);

    try (Connection ro = openReadOnlyQueryConnection(dbPath)) {
      CaseRequest maskedReq =
          new CaseRequest(
              "CASE-L120-REDACT",
              "SensitivePlayer",
              8001L,
              baseMs,
              baseMs + 10_000L,
              RedactionMode.MASKED,
              "top-secret-hmac-key");
      check(!maskedReq.toString().contains("top-secret-hmac-key"), "toString hides hmacKey");

      EvidenceBundle bundle =
          L120EvidenceBundleExporter_PR1444.export(
              ro, maskedReq, new ExportInputs(null, null, List.of(), partialInput));
      check("Se***er".equals(bundle.meta().accountId()), "accountId masked in meta");
      check(
          "se***er".equals(bundle.bans().items().get(0).targetValue()),
          "ACCOUNT ban targetValue masked");
      check(bundle.forensicsExtensions().l116RmtGraph().present(), "L116 present");
      check(!bundle.forensicsExtensions().l117Kinematics().present(), "L117 absent placeholder");
      check(bundle.forensicsExtensions().l118DungeonStats().present(), "L118 present");
      check(!bundle.forensicsExtensions().l119StudioCluster().present(), "L119 absent placeholder");
      check(
          L120EvidenceBundleExporter_PR1444.verifyIntegrity(bundle, "top-secret-hmac-key"),
          "HMAC integrity valid");
      check(
          !L120EvidenceBundleExporter_PR1444.verifyIntegrity(bundle, "wrong-key"),
          "wrong HMAC key rejected");

      String json = L120EvidenceBundleExporter_PR1444.toJson(bundle);
      check(json.contains("\"forensicsExtensions\""), "JSON contains forensicsExtensions");
      check(json.contains("\"telemetryReview\""), "JSON contains telemetryReview");
      check(json.contains("\"policySnapshot\""), "JSON contains policySnapshot");
      check(!json.contains("top-secret-hmac-key"), "JSON never leaks hmacKey");

      CaseRequest hashedReq =
          new CaseRequest(
              "CASE-L120-HASH",
              "SensitivePlayer",
              8001L,
              baseMs,
              baseMs + 10_000L,
              RedactionMode.HASHED,
              "top-secret-hmac-key");
      EvidenceBundle hashed = L120EvidenceBundleExporter_PR1444.export(ro, hashedReq);
      check(hashed.meta().accountId().startsWith("sha256:"), "HASHED mode prefixes sha256:");
      check(!hashed.meta().accountId().contains("SensitivePlayer"), "raw account not in hashed");
    }
  }

  private static void testSessionObservationsAndTelemetryReviewIsolation(Path dbPath)
      throws Exception {
    long baseMs = 1_700_300_000_000L;
    try (Database db = new Database(dbPath.toString())) {
      try (Connection rw = db.open()) {
        FairPlayBanStore.ensureSchema(rw);
      }
      var engine = new FairPlayEnforcementEngine(FairPlayEnforcementEngine.Policy.standard());
      Signal speedSignal = new Signal(Signal.Kind.SPEED, 40, 12.0, 6.0, false);
      SessionObservations.add(db, engine.assess(9001L, baseMs + 100L, speedSignal));
      SessionObservations.add(db, engine.assess(9002L, baseMs + 200L, speedSignal));
      SessionObservations.add(db, engine.assess(9001L, baseMs + 50_000L, speedSignal));

      long revisionBefore = SessionObservations.revision(db);
      SequentialMonitor monitor = buildSampleMonitor();

      try (Connection ro = openReadOnlyQueryConnection(dbPath)) {
        CaseRequest req =
            new CaseRequest(
                "CASE-L120-TELEMETRY",
                "acc_9001",
                9001L,
                baseMs,
                baseMs + 10_000L,
                RedactionMode.NONE,
                "");
        ExportInputs inputs =
            new ExportInputs(
                db,
                FairPlayEnforcementEngine.Policy.standard(),
                List.of(monitor),
                ForensicsExtensionsInput.empty());
        EvidenceBundle bundle = L120EvidenceBundleExporter_PR1444.export(ro, req, inputs);

        check(bundle.sessionSummary().available(), "session summary available");
        check(bundle.sessionSummary().totalInMemory() == 3, "3 total in-memory observations");
        check(bundle.sessionSummary().observations().size() == 1, "1 matched observation in window");
        check(bundle.sessionSummary().observations().get(0).owner() == 9001L, "matched owner");

        check(bundle.telemetryReview().present(), "telemetry review present");
        check(bundle.telemetryReview().isolatedFromEnforcement(), "isolatedFromEnforcement true");
        check(bundle.telemetryReview().streams() == 1, "1 stream reviewed");
        check(bundle.telemetryReview().tested() == 8, "8 two-tailed channels tested");

        check(
            SessionObservations.revision(db) == revisionBefore,
            "reviewTelemetry did not mutate session observations");
        check(
            AdminSupport.scalar(ro, "SELECT COUNT(*) FROM p9_fairplay_bans") == 0L,
            "reviewTelemetry did not create bans");
        check(
            AdminSupport.scalar(ro, "SELECT COUNT(*) FROM p9_fairplay_evidence") == 0L,
            "reviewTelemetry did not write evidence");
      }
    }
  }

  private static void testPerformanceBenchmark500SignalsAnd4Extensions(Path dbPath)
      throws Exception {
    long baseMs = 1_700_400_000_000L;
    long baseSec = baseMs / 1000L;
    try (Database db = new Database(dbPath.toString())) {
      try (Connection rw = db.open()) {
        FairPlayBanStore.ensureSchema(rw);
        rw.setAutoCommit(false);
        for (int i = 0; i < 500; i++) {
          insertEvidence(
              rw,
              baseMs + i * 25L,
              12345L,
              "DAMAGE",
              45.0 + (i % 50),
              "CORRECT",
              "[1500.0,1000.0,false]",
              "bench-digest-" + i);
        }
        for (int i = 0; i < 10; i++) {
          insertBan(
              rw,
              baseSec + i * 5L,
              baseSec + 3600L,
              "ACCOUNT",
              "bench_account",
              "fairplay:DAMAGE",
              "fairplay-engine",
              1,
              null,
              null);
        }
        rw.commit();
      }

      var engine = new FairPlayEnforcementEngine(FairPlayEnforcementEngine.Policy.standard());
      Signal sig = new Signal(Signal.Kind.DAMAGE, 50, 2000.0, 1000.0, false);
      for (int i = 0; i < 20; i++) {
        SessionObservations.add(db, engine.assess(12345L, baseMs + i * 100L, sig));
      }

      ForensicsExtensionsInput fullExtensions =
          new ForensicsExtensionsInput(
              ExtensionSlice.present(
                  ENGINE_L116_RMT_GRAPH,
                  baseMs + 1000L,
                  "RMT cluster",
                  Map.of("nodes", 8, "edges", 19),
                  List.of(Map.of("from", "a1", "to", "a2", "gold", 9_000_000L))),
              ExtensionSlice.present(
                  ENGINE_L117_KINEMATICS,
                  baseMs + 1100L,
                  "Kinematic anomaly",
                  Map.of("maxSpeedRatio", 2.4, "samples", 120),
                  List.of(Map.of("tick", 44, "deltaPos", 32.5))),
              ExtensionSlice.present(
                  ENGINE_L118_DUNGEON_STATS,
                  baseMs + 1200L,
                  "Dungeon speedrun outlier",
                  Map.of("runs", 15, "medianClearMs", 9500L),
                  List.of(Map.of("stageId", 40101, "clearMs", 8800L))),
              ExtensionSlice.present(
                  ENGINE_L119_STUDIO_CLUSTER,
                  baseMs + 1300L,
                  "Studio fingerprint match",
                  Map.of("clusterSize", 14, "syncScore", 0.97),
                  List.of(Map.of("clusterId", "CL-99", "members", 14))));

      SequentialMonitor monitor = buildSampleMonitor();
      ExportInputs inputs =
          new ExportInputs(
              db,
              FairPlayEnforcementEngine.Policy.standard(),
              List.of(monitor),
              fullExtensions);
      CaseRequest req =
          new CaseRequest(
              "CASE-L120-BENCH",
              "bench_account",
              12345L,
              baseMs,
              baseMs + 60_000L,
              RedactionMode.MASKED,
              "bench-hmac-key");

      try (Connection ro = openReadOnlyQueryConnection(dbPath)) {
        // Warmup
        for (int i = 0; i < 10; i++) {
          EvidenceBundle warm = L120EvidenceBundleExporter_PR1444.export(ro, req, inputs);
          check(warm.signals().items().size() == 500, "warmup 500 signals");
        }
        // Measured runs
        int runs = 30;
        double[] elapsedMs = new double[runs];
        for (int i = 0; i < runs; i++) {
          long t0 = System.nanoTime();
          EvidenceBundle bundle = L120EvidenceBundleExporter_PR1444.export(ro, req, inputs);
          long t1 = System.nanoTime();
          elapsedMs[i] = (t1 - t0) / 1_000_000.0;
          check(bundle.signals().items().size() == 500, "measured 500 signals");
          check(bundle.bans().items().size() == 10, "measured 10 bans");
          check(bundle.forensicsExtensions().l116RmtGraph().present(), "L116 present");
          check(bundle.forensicsExtensions().l117Kinematics().present(), "L117 present");
          check(bundle.forensicsExtensions().l118DungeonStats().present(), "L118 present");
          check(bundle.forensicsExtensions().l119StudioCluster().present(), "L119 present");
        }
        Arrays.sort(elapsedMs);
        double medianMs = elapsedMs[runs / 2];
        double p95Ms = elapsedMs[(int) Math.ceil(runs * 0.95) - 1];
        System.out.printf(
            "L120 Benchmark (500 signals + 10 bans + 4 extensions): median=%.2f ms, p95=%.2f ms, max=%.2f ms%n",
            medianMs, p95Ms, elapsedMs[runs - 1]);
        check(medianMs <= 50.0, "median latency <= 50 ms (was " + medianMs + ")");
        check(p95Ms <= 50.0, "p95 latency <= 50 ms (was " + p95Ms + ")");
      }
    }
  }

  private static SequentialMonitor buildSampleMonitor() {
    SplitCalibration.Trainer trainer = new SplitCalibration.Trainer("warrior");
    for (int i = 0; i < SplitCalibration.SIZE; i++) {
      double u = (i + 1.0) / (SplitCalibration.SIZE + 1.0);
      trainer.add(new SplitCalibration.Reading(u * 10.0, 0.05 + u * 2.0, u * 4000.0, u * 500.0));
    }
    SequentialMonitor monitor = new SequentialMonitor(trainer.freeze());
    monitor.add("warrior", new SplitCalibration.Reading(5.0, 1.0, 2000.0, 250.0));
    monitor.add("warrior", new SplitCalibration.Reading(5.1, 1.1, 2100.0, 260.0));
    return monitor;
  }

  private static void insertEvidence(
      Connection conn,
      long atMs,
      long owner,
      String category,
      double score,
      String verdict,
      String detail,
      String digest)
      throws SQLException {
    String sql =
        "INSERT INTO p9_fairplay_evidence(at,owner,category,score,verdict,detail,previous,digest)"
            + " VALUES(?,?,?,?,?,?,?,?)";
    try (PreparedStatement stmt = conn.prepareStatement(sql)) {
      stmt.setLong(1, atMs);
      stmt.setLong(2, owner);
      stmt.setString(3, category);
      stmt.setDouble(4, score);
      stmt.setString(5, verdict);
      stmt.setString(6, detail);
      stmt.setString(7, "0".repeat(64));
      stmt.setString(8, digest);
      stmt.executeUpdate();
    }
  }

  private static void insertBan(
      Connection conn,
      long createdAtSec,
      long expiresAtSec,
      String targetType,
      String targetValue,
      String reason,
      String actor,
      int active,
      Long unbannedAtSec,
      String unbannedBy)
      throws SQLException {
    String sql =
        "INSERT INTO p9_fairplay_bans("
            + "created_at,expires_at,target_type,target_value,reason,actor,active,"
            + "unbanned_at,unbanned_by) VALUES(?,?,?,?,?,?,?,?,?)";
    try (PreparedStatement stmt = conn.prepareStatement(sql)) {
      stmt.setLong(1, createdAtSec);
      stmt.setLong(2, expiresAtSec);
      stmt.setString(3, targetType);
      stmt.setString(4, targetValue);
      stmt.setString(5, reason);
      stmt.setString(6, actor);
      stmt.setInt(7, active);
      if (unbannedAtSec == null) {
        stmt.setNull(8, java.sql.Types.INTEGER);
      } else {
        stmt.setLong(8, unbannedAtSec);
      }
      stmt.setString(9, unbannedBy);
      stmt.executeUpdate();
    }
  }

  private static void deleteRecursively(Path root) throws Exception {
    if (!Files.exists(root)) {
      return;
    }
    try (var stream = Files.walk(root)) {
      List<Path> paths = stream.sorted((a, b) -> b.compareTo(a)).toList();
      for (Path p : paths) {
        Files.deleteIfExists(p);
      }
    }
  }
}
