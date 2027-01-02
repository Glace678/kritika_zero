package org.jfzr.expansion;

import io.netty.channel.embedded.EmbeddedChannel;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import org.jfzr.data.Database;
import org.jfzr.expansion.l001.L001WiringContractVerifier;
import org.jfzr.expansion.l001.L001WiringContractVerifier.GateProbe;
import org.jfzr.expansion.l001.L001WiringContractVerifier.OpcodeGateStatus;
import org.jfzr.expansion.l001.L001WiringContractVerifier.VerificationMode;
import org.jfzr.expansion.l001.L001WiringContractVerifier.WiringAuditReport;
import org.jfzr.expansion.l001.PacketDriftCrossValidator;
import org.jfzr.expansion.l001.SecurityTelemetryCodec;
import org.jfzr.expansion.l001.SecurityTelemetryCodec.BeingDebuggedReport;
import org.jfzr.expansion.l001.SecurityTelemetryCodec.DiscardedPacketsReport;
import org.jfzr.expansion.l001.SecurityTelemetryCodec.DllHashReport;
import org.jfzr.expansion.l001.SecurityTelemetryCodec.PacketSendStatsReport;
import org.jfzr.expansion.l001.SecurityTelemetryCodec.ResourceHashReport;
import org.jfzr.expansion.l001.SecurityTelemetryCodec.TelemetryReport;
import org.jfzr.expansion.l001.SecurityTelemetryOpcodes;
import org.jfzr.expansion.l001.SecurityTelemetryRouter;
import org.jfzr.expansion.l001.SecurityTelemetryRouter.DispatchOutcome;
import org.jfzr.fairplay.FairPlayEnforcementEngine;
import org.jfzr.protocol.Packet;
import org.jfzr.session.Session;
import org.jfzr.session.SessionManager;
import org.jfzr.session.Stage;

/**
 * Deterministic contract regression test for L001 full-lifecycle wiring documentation, read-only
 * triple-gate + redline verifier, DevEnvSystem exclusion, and router independence from account,
 * character, and second-password authentication state.
 */
public final class L001WiringGateContractTest {
  private static final String VALID_SHA256_A =
      "0123456789abcdef0123456789abcdef0123456789abcdef0123456789abcdef";
  private static final String VALID_SHA256_B =
      "fedcba9876543210fedcba9876543210fedcba9876543210fedcba9876543210";

  private static int assertions;

  private L001WiringGateContractTest() {}

  private static void check(boolean condition, String label) {
    assertions++;
    if (!condition) {
      throw new AssertionError("L001WiringGateContractTest failed: " + label);
    }
  }

  public static void main(String[] args) throws Exception {
    verifyWiringDocumentAnchors();
    verifyLiveJvmContractReport();
    verifySimulatedPostWiringAndNegativeMatrices();
    verifyRouterPreLoginAndBeforeSecondPasswordDispatch();
    System.out.println("L001WiringGateContractTest PASS (" + assertions + " assertions)");
  }

  private static void verifyWiringDocumentAnchors() throws Exception {
    Path wiringDoc = locateWiringDoc();
    String content = Files.readString(wiringDoc, StandardCharsets.UTF_8);

    List<String> requiredTokens =
        List.of(
            "c76e293b7",
            "P12WaveRouter.REDLINE_LIST",
            "L51-53",
            "GameHandler.buildRoutes",
            "L604-619",
            "isAllowedBeforeSecondPassword",
            "L161-182",
            "isPreCharacterAllowed",
            "L184-210",
            "isAllowedDuringLoading",
            "L212-224",
            "SecurityTelemetryOpcodes.supports(opcode)",
            "onDisconnect",
            "L1287-1290",
            "FairPlayBanStore.clearSessionRecheck(session)",
            "accountKey.isEmpty()",
            "P12AllWavesRegression.java",
            "L59-61",
            "L001WiringGateContractTest",
            "0x0019",
            "0x764E",
            "0xA528",
            "0x35DF",
            "0x38F0",
            "0xA14C",
            "0xD9D9",
            "0xDCE6");

    for (String token : requiredTokens) {
      check(content.contains(token), "L001_wiring.md contains required anchor: " + token);
    }
  }

  private static Path locateWiringDoc() {
    Path relative = Path.of("docs", "expansion_wiring", "L001_wiring.md");
    Path cursor = Path.of("").toAbsolutePath();
    for (int depth = 0; depth < 5 && cursor != null; depth++) {
      Path candidate = cursor.resolve(relative);
      if (Files.isRegularFile(candidate)) {
        return candidate;
      }
      cursor = cursor.getParent();
    }
    throw new AssertionError("Unable to locate docs/expansion_wiring/L001_wiring.md");
  }

  private static void verifyLiveJvmContractReport() {
    WiringAuditReport preReport = L001WiringContractVerifier.verifyPreWiring();
    preReport.requirePassed();
    check(preReport.mode() == VerificationMode.PRE_WIRING, "pre-wiring mode");
    check(preReport.passed(), "pre-wiring passes on live JVM");
    check(preReport.securityMatrix().size() == 5, "5 SecuritySystem rows");
    check(preReport.devEnvMatrix().size() == 3, "3 DevEnvSystem rows");
    check(preReport.allDevEnvStrictlyBlocked(), "live JVM DevEnvSystem strictly blocked");
    check(preReport.violations().isEmpty(), "live JVM pre-wiring has 0 violations");

    for (OpcodeGateStatus row : preReport.securityMatrix()) {
      check(row.securityTelemetry(), "row marked securityTelemetry: " + row.opcodeHex());
      check(row.telemetrySupported(), "SecurityTelemetryOpcodes supports " + row.opcodeHex());
    }
    for (OpcodeGateStatus row : preReport.devEnvMatrix()) {
      check(!row.securityTelemetry(), "row marked DevEnvSystem: " + row.opcodeHex());
      check(!row.telemetrySupported(), "DevEnvSystem unsupported: " + row.opcodeHex());
      check(row.redlineIsolated(), "DevEnvSystem redline isolated: " + row.opcodeHex());
      check(row.blockedByAllThreeGates(), "DevEnvSystem blocked by triple gate: " + row.opcodeHex());
    }

    WiringAuditReport postReport = L001WiringContractVerifier.verifyPostWiring();
    check(postReport.mode() == VerificationMode.POST_WIRING, "post-wiring mode");
    check(postReport.allDevEnvStrictlyBlocked(), "post-wiring check keeps DevEnvSystem blocked");
    boolean anyDevEnvViolation =
        postReport.violations().stream().anyMatch(v -> v.contains("DevEnvSystem"));
    check(!anyDevEnvViolation, "live JVM has zero DevEnvSystem violations");
    if (!postReport.passed()) {
      boolean reportsSecondPwdGate =
          postReport.violations().stream()
              .anyMatch(v -> v.contains("isAllowedBeforeSecondPassword"));
      check(reportsSecondPwdGate, "unwired live JVM detects missing isAllowedBeforeSecondPassword");
    }
  }

  private static void verifySimulatedPostWiringAndNegativeMatrices() {
    GateProbe wiredProbe =
        new GateProbe(
            L001WiringGateContractTest::isDevEnv,
            SecurityTelemetryOpcodes::supports,
            SecurityTelemetryOpcodes::supports,
            SecurityTelemetryOpcodes::supports,
            SecurityTelemetryOpcodes::supports);

    WiringAuditReport wiredPost =
        L001WiringContractVerifier.verify(VerificationMode.POST_WIRING, wiredProbe);
    wiredPost.requirePassed();
    check(wiredPost.passed(), "fully wired probe passes POST_WIRING");
    check(wiredPost.allSecurityPassTripleGate(), "all 5 security opcodes pass triple gate");
    check(wiredPost.allDevEnvStrictlyBlocked(), "all 3 DevEnvSystem opcodes strictly blocked");

    // Missing isAllowedBeforeSecondPassword must fail POST_WIRING for all 5 opcodes
    GateProbe missingSecondPwdGate =
        new GateProbe(
            L001WiringGateContractTest::isDevEnv,
            op -> false,
            SecurityTelemetryOpcodes::supports,
            SecurityTelemetryOpcodes::supports,
            SecurityTelemetryOpcodes::supports);
    WiringAuditReport missing2faReport =
        L001WiringContractVerifier.verify(VerificationMode.POST_WIRING, missingSecondPwdGate);
    check(!missing2faReport.passed(), "missing isAllowedBeforeSecondPassword fails POST_WIRING");
    long secondPwdErrors =
        missing2faReport.violations().stream()
            .filter(v -> v.contains("isAllowedBeforeSecondPassword"))
            .count();
    check(secondPwdErrors == 5, "all 5 security opcodes flagged for isAllowedBeforeSecondPassword");

    // Still in REDLINE_LIST must fail POST_WIRING
    GateProbe stillRedlined =
        new GateProbe(
            op -> isDevEnv(op) || SecurityTelemetryOpcodes.supports(op),
            SecurityTelemetryOpcodes::supports,
            SecurityTelemetryOpcodes::supports,
            SecurityTelemetryOpcodes::supports,
            SecurityTelemetryOpcodes::supports);
    WiringAuditReport redlinedReport =
        L001WiringContractVerifier.verify(VerificationMode.POST_WIRING, stillRedlined);
    check(!redlinedReport.passed(), "redlined security opcodes fail POST_WIRING");

    // Any DevEnvSystem leakage must fail BOTH PRE_WIRING and POST_WIRING
    GateProbe devEnvAllowedBefore2fa =
        new GateProbe(
            L001WiringGateContractTest::isDevEnv,
            op -> SecurityTelemetryOpcodes.supports(op) || op == 0x0019,
            SecurityTelemetryOpcodes::supports,
            SecurityTelemetryOpcodes::supports,
            SecurityTelemetryOpcodes::supports);
    check(
        !L001WiringContractVerifier.verify(VerificationMode.PRE_WIRING, devEnvAllowedBefore2fa)
            .passed(),
        "DevEnvSystem 0x0019 in isAllowedBeforeSecondPassword fails PRE_WIRING");
    check(
        !L001WiringContractVerifier.verify(VerificationMode.POST_WIRING, devEnvAllowedBefore2fa)
            .passed(),
        "DevEnvSystem 0x0019 in isAllowedBeforeSecondPassword fails POST_WIRING");

    GateProbe devEnvRemovedFromRedline =
        new GateProbe(
            op -> op == 0x0019 || op == 0xA528,
            SecurityTelemetryOpcodes::supports,
            SecurityTelemetryOpcodes::supports,
            SecurityTelemetryOpcodes::supports,
            SecurityTelemetryOpcodes::supports);
    check(
        !L001WiringContractVerifier.verify(VerificationMode.PRE_WIRING, devEnvRemovedFromRedline)
            .passed(),
        "DevEnvSystem 0x764E missing from REDLINE_LIST fails PRE_WIRING");
    check(
        !L001WiringContractVerifier.verify(VerificationMode.POST_WIRING, devEnvRemovedFromRedline)
            .passed(),
        "DevEnvSystem 0x764E missing from REDLINE_LIST fails POST_WIRING");
  }

  private static void verifyRouterPreLoginAndBeforeSecondPasswordDispatch() throws Exception {
    Path tempDir = Files.createTempDirectory("l001-wiring-gate-contract-");
    Path dbPath = tempDir.resolve("l001-wiring-gate.db");
    long nowMs = 1_700_100_000_000L;

    try (Database db = new Database(dbPath.toString())) {
      SessionManager sessions = new SessionManager();

      // 1) Empty-account pre-login session (account="", accountId=-1, characterId=-1)
      Session emptyAccount = new Session("prelogin-empty-acc", new EmbeddedChannel(), Stage.GAME);
      sessions.add(emptyAccount);

      List<TelemetryReport> cleanSamples =
          List.of(
              new ResourceHashReport("Data/Stage/Town.xml", VALID_SHA256_A, VALID_SHA256_A, 4096L, 0),
              new PacketSendStatsReport(10_000L, 60L, 8_192L, 12L, 20),
              new DllHashReport("JFZR.dll", VALID_SHA256_A, VALID_SHA256_A, 512_000L, 0),
              new DiscardedPacketsReport(5_000L, 1L, 0x0101, 0),
              new BeingDebuggedReport(0, 0, 123_456L, ""));

      long offset = 0L;
      for (TelemetryReport sample : cleanSamples) {
        DispatchOutcome outcome =
            SecurityTelemetryRouter.dispatchDetailed(
                db, sessions, emptyAccount, SecurityTelemetryCodec.encode(sample), nowMs + offset, true);
        offset += 50L;
        check(outcome.handled() && outcome.decodeOk(), "empty-account handles " + sample.opcode());
        check(outcome.auditRowId() > 0L, "empty-account writes audit row for " + sample.opcode());
      }

      // Verify pre-login drift state can be cleaned up on disconnect before accountKey.isEmpty() return
      PacketDriftCrossValidator driftValidator = new PacketDriftCrossValidator();
      driftValidator.onPacketSendStatistics(emptyAccount, nowMs + 10_000L, 100L, 10_000L);
      check(
          driftValidator.snapshot(emptyAccount.id()).isPresent(),
          "pre-login drift snapshot recorded");
      driftValidator.clearSession(emptyAccount);
      check(
          driftValidator.snapshot(emptyAccount.id()).isEmpty(),
          "pre-login drift snapshot cleared on disconnect");

      // 2) Second-password-required but unauthenticated session (no character selected)
      Session pending2fa = new Session("pending-2fa-session", new EmbeddedChannel(), Stage.GAME);
      pending2fa.account("sec_2fa_guard_user");
      pending2fa.accountId(88_001L);
      pending2fa.characterId(-1);
      pending2fa.secondPasswordRequired(true);
      pending2fa.secondPasswordAuthenticated(false);
      sessions.add(pending2fa);

      DispatchOutcome dllTamper =
          SecurityTelemetryRouter.dispatchDetailed(
              db,
              sessions,
              pending2fa,
              SecurityTelemetryCodec.encode(
                  new DllHashReport("Injected.dll", VALID_SHA256_B, VALID_SHA256_A, 65_536L, 0x02)),
              nowMs + 500L,
              true);
      check(dllTamper.handled() && dllTamper.decodeOk(), "pending-2fa handles 0xA14C tamper");
      check(dllTamper.signal().hard(), "pending-2fa 0xA14C critical flag emits hard signal");
      check(dllTamper.auditRowId() > 0L, "pending-2fa 0xA14C audited");

      Session pending2faDebug = new Session("pending-2fa-debug", new EmbeddedChannel(), Stage.GAME);
      pending2faDebug.account("sec_2fa_debug_user");
      pending2faDebug.accountId(88_002L);
      pending2faDebug.characterId(-1);
      pending2faDebug.secondPasswordRequired(true);
      pending2faDebug.secondPasswordAuthenticated(false);
      sessions.add(pending2faDebug);

      DispatchOutcome debugOutcome =
          SecurityTelemetryRouter.dispatchDetailed(
              db,
              sessions,
              pending2faDebug,
              SecurityTelemetryCodec.encode(new BeingDebuggedReport(1, 0x03, 999_001L, "x64dbg")),
              nowMs + 600L,
              true);
      check(debugOutcome.handled() && debugOutcome.decodeOk(), "pending-2fa handles 0xDCE6");
      check(debugOutcome.signal().hard(), "pending-2fa 0xDCE6 emits hard signal");
      check(
          debugOutcome.decision().grade() == FairPlayEnforcementEngine.Grade.AUTO_SUSPEND,
          "pending-2fa 0xDCE6 triggers AUTO_SUSPEND");
      check(debugOutcome.banId() > 0L, "pending-2fa 0xDCE6 persists ban");
      check(debugOutcome.auditRowId() > 0L, "pending-2fa 0xDCE6 audited");

      // 3) DevEnvSystem opcodes must be rejected on both pre-login and 2FA-pending sessions
      for (int devOp : L001WiringContractVerifier.devEnvOpcodes()) {
        Packet devPkt = new Packet(devOp, new byte[] {1, 2, 3, 4});
        DispatchOutcome out1 =
            SecurityTelemetryRouter.dispatchDetailed(db, sessions, emptyAccount, devPkt, nowMs, true);
        DispatchOutcome out2 =
            SecurityTelemetryRouter.dispatchDetailed(db, sessions, pending2fa, devPkt, nowMs, true);
        check(!out1.handled() && out1.auditRowId() == 0L, "empty-account rejects DevEnv " + devOp);
        check(!out2.handled() && out2.auditRowId() == 0L, "pending-2fa rejects DevEnv " + devOp);
      }
    }
  }

  private static boolean isDevEnv(int opcode) {
    for (int devOp : L001WiringContractVerifier.devEnvOpcodes()) {
      if (devOp == opcode) {
        return true;
      }
    }
    return false;
  }
}
