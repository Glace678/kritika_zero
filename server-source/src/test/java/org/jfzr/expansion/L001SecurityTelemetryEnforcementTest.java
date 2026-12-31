package org.jfzr.expansion;

import io.netty.channel.embedded.EmbeddedChannel;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.stream.Collectors;
import org.jfzr.balance.SoloBalance;
import org.jfzr.data.Database;
import org.jfzr.expansion.l001.SecurityEnforcementCoordinator;
import org.jfzr.expansion.l001.SecurityTelemetryAuditStore;
import org.jfzr.expansion.l001.SecurityTelemetryAuditStore.AuditEntry;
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
import org.jfzr.fairplay.FairPlayBanStore;
import org.jfzr.fairplay.FairPlayEnforcementEngine;
import org.jfzr.protocol.Packet;
import org.jfzr.protocol.PacketWriter;
import org.jfzr.session.Session;
import org.jfzr.session.SessionManager;
import org.jfzr.session.Stage;

/**
 * Deterministic verification for L001 SecuritySystem telemetry codec, audit persistence,
 * tiered FairPlay enforcement across simulated restarts, and DevEnvSystem exclusion.
 */
public final class L001SecurityTelemetryEnforcementTest {
  private static final int[] DEV_ENV_OPCODES = {0x0019, 0x764E, 0xA528};
  private static final String VALID_SHA256_A =
      "0123456789abcdef0123456789abcdef0123456789abcdef0123456789abcdef";
  private static final String VALID_SHA256_B =
      "fedcba9876543210fedcba9876543210fedcba9876543210fedcba9876543210";

  private static int assertions;

  private L001SecurityTelemetryEnforcementTest() {}

  private static void check(boolean condition, String label) {
    assertions++;
    if (!condition) {
      throw new AssertionError("L001 assertion failed: " + label);
    }
  }

  private static void expectIllegalArgument(Runnable action, String label) {
    assertions++;
    try {
      action.run();
    } catch (IllegalArgumentException expected) {
      return;
    }
    throw new AssertionError("Expected IllegalArgumentException for: " + label);
  }

  public static void main(String[] args) throws Exception {
    Path tempDir = Files.createTempDirectory("l001-sec-telemetry-test-");
    Path dbPath = tempDir.resolve("l001-telemetry.db");

    verifyCodecRoundTripAndStrictRejection();
    verifyDevEnvSystemStrictExclusion(dbPath);
    verifyAllFiveCleanReportsAndLifecycleStates(dbPath);
    verifyBeingDebuggedAutoSuspendAndRestartBan(dbPath);
    verifyTamperedDllAndResourceHashEnforcement(dbPath);
    verifyProgressiveEscalationForStatsAndDiscards(dbPath);
    verifyPreCharacterBanDoesNotKickInnocentCharacterOne(tempDir);
    verifyRouterFailClosedOnClosedAndReadOnlyDb(tempDir);
    verifySubThresholdRiskPersistedAcrossReopen(tempDir);

    System.out.println("L001SecurityTelemetryEnforcementTest PASS (" + assertions + " assertions)");
  }

  private static void verifyCodecRoundTripAndStrictRejection() {
    List<TelemetryReport> samples =
        List.of(
            new ResourceHashReport("Data/Stage/Town.xml", VALID_SHA256_A, VALID_SHA256_A, 4096L, 0),
            new PacketSendStatsReport(10_000L, 120L, 24_576L, 35L, 12),
            new DllHashReport("JFZR.dll", VALID_SHA256_A, VALID_SHA256_A, 1_048_576L, 0),
            new DiscardedPacketsReport(5_000L, 3L, 0x1234, 1),
            new BeingDebuggedReport(0, 0, 999_123L, ""));

    check(SecurityTelemetryOpcodes.allOpcodes().length == 5, "exact 5 security opcodes");
    for (TelemetryReport sample : samples) {
      check(SecurityTelemetryOpcodes.supports(sample.opcode()), "supports " + sample.opcode());
      Packet encoded = SecurityTelemetryCodec.encode(sample);
      TelemetryReport decoded = SecurityTelemetryCodec.decode(encoded);
      check(sample.equals(decoded), "round-trip equal for " + sample.opcode());

      // Reject trailing unconsumed byte
      byte[] withTrailing = Arrays.copyOf(encoded.body(), encoded.body().length + 1);
      withTrailing[withTrailing.length - 1] = 0x7F;
      expectIllegalArgument(
          () -> SecurityTelemetryCodec.decode(new Packet(encoded.opcode(), withTrailing)),
          "trailing byte rejected for " + encoded.opcodeHex());

      // Reject truncated payload
      byte[] truncated = Arrays.copyOf(encoded.body(), Math.max(0, encoded.body().length - 1));
      expectIllegalArgument(
          () -> SecurityTelemetryCodec.decode(new Packet(encoded.opcode(), truncated)),
          "truncated payload rejected for " + encoded.opcodeHex());
    }

    // Reject malformed UTF-16LE (unpaired high surrogate 0xD800 + NUL)
    PacketWriter badUtf16 = new PacketWriter();
    badUtf16.u32(1).u32(1).u64(100L).u16(2).u16(0xD800).u16(0);
    expectIllegalArgument(
        () ->
            SecurityTelemetryCodec.decode(
                new Packet(SecurityTelemetryOpcodes.OP_BEING_DEBUGGED, badUtf16.toByteArray())),
        "unpaired UTF-16LE surrogate rejected");

    // Reject out-of-bounds codeUnits (0 or > max)
    PacketWriter zeroCodeUnits = new PacketWriter();
    zeroCodeUnits.u32(0).u32(0).u64(1L).u16(0);
    expectIllegalArgument(
        () ->
            SecurityTelemetryCodec.decode(
                new Packet(
                    SecurityTelemetryOpcodes.OP_BEING_DEBUGGED, zeroCodeUnits.toByteArray())),
        "zero codeUnits rejected");
  }

  private static void verifyDevEnvSystemStrictExclusion(Path dbPath) throws Exception {
    try (Database db = new Database(dbPath.toString())) {
      SessionManager sessions = new SessionManager();
      Session session = makeSession(sessions, "devenv-user", 1001L, 0);
      long before = SecurityTelemetryAuditStore.count(db);

      for (int devOp : DEV_ENV_OPCODES) {
        check(!SecurityTelemetryOpcodes.supports(devOp), "DevEnv opcode unsupported " + devOp);
        Packet pkt = new Packet(devOp, new byte[] {1, 2, 3, 4});
        check(
            !SecurityTelemetryRouter.dispatch(db, sessions, session, pkt),
            "DevEnv opcode rejected by router " + devOp);
        expectIllegalArgument(
            () -> SecurityTelemetryCodec.decode(pkt), "DevEnv opcode rejected by codec " + devOp);
      }
      check(
          SecurityTelemetryAuditStore.count(db) == before,
          "DevEnv opcodes write zero audit rows");
    }
  }

  private static void verifyAllFiveCleanReportsAndLifecycleStates(Path dbPath) throws Exception {
    try (Database db = new Database(dbPath.toString())) {
      SessionManager sessions = new SessionManager();
      // 1) Pre-character session (characterId == -1)
      Session preChar = makeSession(sessions, "clean_prechar", 2001L, -1);
      // 2) Loading gate open session
      Session loading = makeSession(sessions, "clean_loading", 2002L, 301);
      loading.gate().open("stage_test");
      // 3) In-game session
      Session inGame = makeSession(sessions, "clean_ingame", 2003L, 302);

      long t = 1_700_000_000_000L;
      DispatchOutcome r1 =
          SecurityTelemetryRouter.dispatchDetailed(
              db,
              sessions,
              preChar,
              SecurityTelemetryCodec.encode(
                  new ResourceHashReport("Data/Base.pak", VALID_SHA256_A, VALID_SHA256_A, 1024L, 0)),
              t,
              true);
      DispatchOutcome r2 =
          SecurityTelemetryRouter.dispatchDetailed(
              db,
              sessions,
              loading,
              SecurityTelemetryCodec.encode(
                  new PacketSendStatsReport(10_000L, 100L, 12_000L, 25L, 50)),
              t + 100,
              true);
      DispatchOutcome r3 =
          SecurityTelemetryRouter.dispatchDetailed(
              db,
              sessions,
              preChar,
              SecurityTelemetryCodec.encode(
                  new DllHashReport("GameClient.dll", VALID_SHA256_A, VALID_SHA256_A, 512_000L, 0)),
              t + 200,
              true);
      DispatchOutcome r4 =
          SecurityTelemetryRouter.dispatchDetailed(
              db,
              sessions,
              loading,
              SecurityTelemetryCodec.encode(new DiscardedPacketsReport(10_000L, 2L, 0x0101, 0)),
              t + 300,
              true);
      DispatchOutcome r5 =
          SecurityTelemetryRouter.dispatchDetailed(
              db,
              sessions,
              inGame,
              SecurityTelemetryCodec.encode(new BeingDebuggedReport(0, 0, 5000L, "")),
              t + 400,
              true);

      for (DispatchOutcome out : List.of(r1, r2, r3, r4, r5)) {
        check(out.handled() && out.decodeOk(), "clean report handled & decoded");
        check(out.decision().grade() == FairPlayEnforcementEngine.Grade.PASS, "clean grade PASS");
        check(out.banId() == 0L && out.auditRowId() > 0L, "clean no ban & audited");
      }

      List<AuditEntry> rows = SecurityTelemetryAuditStore.listAll(db, 20);
      Set<Integer> auditedOpcodes = rows.stream().map(AuditEntry::opcode).collect(Collectors.toSet());
      for (int op : SecurityTelemetryOpcodes.allOpcodes()) {
        check(auditedOpcodes.contains(op), "5/5 opcodes persisted in audit store: " + op);
      }
      check(!preChar.isRevoked() && !loading.isRevoked() && !inGame.isRevoked(), "clean sessions alive");
    }
  }

  private static void verifyBeingDebuggedAutoSuspendAndRestartBan(Path dbPath) throws Exception {
    String account = "debugger_suspect";
    try (Database db = new Database(dbPath.toString())) {
      SessionManager sessions = new SessionManager();
      // Test pre-character session without characterId
      Session suspect = makeSession(sessions, account, 3001L, -1);
      Packet pkt =
          SecurityTelemetryCodec.encode(
              new BeingDebuggedReport(0x01, 2, 123_456L, "x64dbg.exe"));

      DispatchOutcome out =
          SecurityTelemetryRouter.dispatchDetailed(
              db, sessions, suspect, pkt, 1_700_000_100_000L, true);
      check(out.handled() && out.decodeOk(), "0xDCE6 decoded");
      check(out.signal().hard() && out.signal().weight() == 100, "0xDCE6 hard=true weight=100");
      check(
          out.decision().grade() == FairPlayEnforcementEngine.Grade.AUTO_SUSPEND,
          "0xDCE6 escalates directly to AUTO_SUSPEND");
      check(out.banId() > 0L, "0xDCE6 persisted banId > 0");
      check(suspect.isRevoked(), "0xDCE6 session revoked");
      check(!suspect.channel().isOpen(), "0xDCE6 channel closed");
    }

    // Reopen fresh Database handle to verify cross-restart persistence of FairPlayBanStore.activeBan
    try (Database reopened = new Database(dbPath.toString())) {
      Map<String, Object> ban = FairPlayBanStore.activeBan(reopened, account, 0L, "");
      check(ban != null, "0xDCE6 activeBan persists across restart");
      check(
          ban.get("expires_at") instanceof Number n && n.longValue() == 0L,
          "0xDCE6 AUTO_SUSPEND ban is permanent");
      List<AuditEntry> audits = SecurityTelemetryAuditStore.listByAccount(reopened, account, 5);
      check(!audits.isEmpty() && "AUTO_SUSPEND".equals(audits.getFirst().verdict()), "0xDCE6 audit persisted");
    }
  }

  private static void verifyTamperedDllAndResourceHashEnforcement(Path dbPath) throws Exception {
    String dllAccount = "dll_tamper_user";
    String resAccount = "res_tamper_user";

    try (Database db = new Database(dbPath.toString())) {
      SessionManager sessions = new SessionManager();
      Session dllSession = makeSession(sessions, dllAccount, 4001L, 411);
      Session resSession = makeSession(sessions, resAccount, 4002L, 412);

      // Tampered DLL hash (mismatch + flags=1 -> QUARANTINE weight=90)
      Packet dllPkt =
          SecurityTelemetryCodec.encode(
              new DllHashReport("GameLogic.dll", VALID_SHA256_B, VALID_SHA256_A, 204_800L, 1));
      DispatchOutcome dllOut =
          SecurityTelemetryRouter.dispatchDetailed(
              db, sessions, dllSession, dllPkt, 1_700_000_200_000L, true);
      check(
          dllOut.decision().grade() == FairPlayEnforcementEngine.Grade.QUARANTINE,
          "0xA14C tamper hits QUARANTINE");
      check(dllOut.banId() > 0L && dllSession.isRevoked() && !dllSession.channel().isOpen(),
          "0xA14C tamper bans and kicks");

      // Tampered Resource hash (invalid hex + status=1 -> QUARANTINE weight=85)
      Packet resPkt =
          SecurityTelemetryCodec.encode(
              new ResourceHashReport("Data/Skill.sdb", "not-a-valid-hash", VALID_SHA256_A, 999L, 1));
      DispatchOutcome resOut =
          SecurityTelemetryRouter.dispatchDetailed(
              db, sessions, resSession, resPkt, 1_700_000_201_000L, true);
      check(
          resOut.decision().grade() == FairPlayEnforcementEngine.Grade.QUARANTINE,
          "0x35DF tamper hits QUARANTINE");
      check(resOut.banId() > 0L && resSession.isRevoked() && !resSession.channel().isOpen(),
          "0x35DF tamper bans and kicks");
    }

    // Verify both bans survive restart
    try (Database reopened = new Database(dbPath.toString())) {
      check(
          FairPlayBanStore.activeBan(reopened, dllAccount, 411L, "") != null,
          "0xA14C activeBan survives restart");
      check(
          FairPlayBanStore.activeBan(reopened, resAccount, 412L, "") != null,
          "0x35DF activeBan survives restart");
    }
  }

  private static void verifyProgressiveEscalationForStatsAndDiscards(Path dbPath) throws Exception {
    String account = "drift_and_discard_user";
    try (Database db = new Database(dbPath.toString())) {
      SessionManager sessions = new SessionManager();
      Session session = makeSession(sessions, account, 5001L, 501);
      long t = 1_700_000_300_000L;

      // Hit 1: 0x38F0 moderate clock drift (+35 -> OBSERVE)
      Packet statsModerate =
          SecurityTelemetryCodec.encode(new PacketSendStatsReport(5_000L, 100L, 8_000L, 40L, 2_200));
      DispatchOutcome d1 =
          SecurityTelemetryRouter.dispatchDetailed(db, sessions, session, statsModerate, t, true);
      check(d1.decision().grade() == FairPlayEnforcementEngine.Grade.OBSERVE, "step 1 OBSERVE");
      check(d1.banId() == 0L && !session.isRevoked(), "OBSERVE does not kick");

      // Hit 2: 0xD9D9 moderate discarded packets (+35 -> ~70 -> CORRECT)
      Packet discardModerate =
          SecurityTelemetryCodec.encode(new DiscardedPacketsReport(5_000L, 35L, 0x2200, 2));
      DispatchOutcome d2 =
          SecurityTelemetryRouter.dispatchDetailed(
              db, sessions, session, discardModerate, t + 500L, true);
      check(d2.decision().grade() == FairPlayEnforcementEngine.Grade.CORRECT, "step 2 CORRECT");
      check(d2.banId() == 0L && !session.isRevoked(), "CORRECT does not kick");

      // Hit 3: 0xD9D9 moderate discarded packets (+35 -> ~104 -> AUTO_SUSPEND)
      DispatchOutcome d3 =
          SecurityTelemetryRouter.dispatchDetailed(
              db, sessions, session, discardModerate, t + 1_000L, true);
      check(
          d3.decision().grade() == FairPlayEnforcementEngine.Grade.AUTO_SUSPEND,
          "step 3 escalates to AUTO_SUSPEND");
      check(d3.banId() > 0L && session.isRevoked() && !session.channel().isOpen(),
          "step 3 bans and kicks");
    }

    try (Database reopened = new Database(dbPath.toString())) {
      check(
          FairPlayBanStore.activeBan(reopened, account, 501L, "") != null,
          "progressive escalation activeBan survives restart");
    }
  }

  private static void verifyPreCharacterBanDoesNotKickInnocentCharacterOne(Path tempDir)
      throws Exception {
    Path dbPath = tempDir.resolve("router-no-kick-char1.db");
    try (Database db = new Database(dbPath.toString())) {
      SessionManager sessions = new SessionManager();
      Session innocentChar1 = makeSession(sessions, "innocent_char1", 9001L, 1);
      Session innocentAccIdMatch = makeSession(sessions, "innocent_accid", 9002L, 3001);
      Session cheaterPreChar = makeSession(sessions, "cheater_prechar", 3001L, 0);

      Packet pkt =
          SecurityTelemetryCodec.encode(
              new BeingDebuggedReport(0x01, 1, 888_000L, "cheatengine.exe"));
      DispatchOutcome out =
          SecurityTelemetryRouter.dispatchDetailed(
              db, sessions, cheaterPreChar, pkt, 1_700_000_400_000L, true);

      check(out.handled() && out.banId() > 0L, "pre-char cheater banned");
      check(out.decision().owner() == 0L, "pre-char decision owner projected to 0L");
      check(cheaterPreChar.isRevoked() && !cheaterPreChar.channel().isOpen(), "cheater kicked");
      check(
          !innocentChar1.isRevoked() && innocentChar1.channel().isOpen(),
          "innocent characterId=1 must NOT be kicked");
      check(
          !innocentAccIdMatch.isRevoked() && innocentAccIdMatch.channel().isOpen(),
          "innocent character matching cheater accountId must NOT be kicked");
      try (Connection conn = db.open()) {
        check(FairPlayEnforcementEngine.verifyJournal(conn), "router evidence journal verifies");
      }
    }
  }

  private static void verifyRouterFailClosedOnClosedAndReadOnlyDb(Path tempDir) throws Exception {
    Packet pkt =
        SecurityTelemetryCodec.encode(new BeingDebuggedReport(0x01, 2, 777_000L, "x64dbg.exe"));

    // Closed DB
    Path closedPath = tempDir.resolve("router-closed.db");
    Database closedDb = new Database(closedPath.toString());
    closedDb.close();
    SessionManager closedSessions = new SessionManager();
    Session closedSuspect = makeSession(closedSessions, "closed_router_cheater", 6001L, 0);
    DispatchOutcome closedOut =
        SecurityTelemetryRouter.dispatchDetailed(
            closedDb, closedSessions, closedSuspect, pkt, 1_700_000_500_000L, true);
    check(closedOut.handled(), "closed DB dispatch handled");
    check(closedSuspect.isRevoked(), "closed DB fail-closed revokes session");
    check(!closedSuspect.channel().isOpen(), "closed DB fail-closed closes channel");
    check(
        SecurityEnforcementCoordinator.isTemporarilyBlocked(
            closedDb, "closed_router_cheater", 0L, ""),
        "closed DB fail-closed records shared temp blocklist");

    // Read-only DB
    Path roPath = tempDir.resolve("router-ro.db");
    try (Database initDb = new Database(roPath.toString());
        Connection conn = initDb.open()) {
      FairPlayBanStore.ensureSchema(conn);
    }
    try (Database roDb = Database.readOnlySnapshot(roPath, SoloBalance.VANILLA)) {
      SessionManager roSessions = new SessionManager();
      Session roSuspect = makeSession(roSessions, "ro_router_cheater", 6002L, 0);
      DispatchOutcome roOut =
          SecurityTelemetryRouter.dispatchDetailed(
              roDb, roSessions, roSuspect, pkt, 1_700_000_501_000L, true);
      check(roOut.handled(), "read-only DB dispatch handled");
      check(roSuspect.isRevoked(), "read-only DB fail-closed revokes session");
      check(!roSuspect.channel().isOpen(), "read-only DB fail-closed closes channel");
      check(
          SecurityEnforcementCoordinator.isTemporarilyBlocked(roDb, "ro_router_cheater", 0L, ""),
          "read-only DB fail-closed records shared temp blocklist");
    }
  }

  private static void verifySubThresholdRiskPersistedAcrossReopen(Path tempDir) throws Exception {
    Path dbPath = tempDir.resolve("router-risk-persist.db");
    String account = "sub_threshold_router";
    try (Database db = new Database(dbPath.toString())) {
      SessionManager sessions = new SessionManager();
      Session session = makeSession(sessions, account, 7001L, 0);
      Packet moderateDrift =
          SecurityTelemetryCodec.encode(new PacketSendStatsReport(5_000L, 100L, 8_000L, 40L, 2_200));
      DispatchOutcome out =
          SecurityTelemetryRouter.dispatchDetailed(
              db, sessions, session, moderateDrift, 1_700_000_600_000L, true);
      check(out.decision().grade() == FairPlayEnforcementEngine.Grade.OBSERVE, "moderate drift OBSERVE");
      check(out.banId() == 0L && !session.isRevoked(), "sub-threshold does not ban or kick");
    }

    try (Database reopened = new Database(dbPath.toString());
        Connection conn = reopened.open();
        PreparedStatement ps =
            conn.prepareStatement(
                "SELECT score FROM p9_fairplay_risk_state WHERE account_key=?")) {
      ps.setString(1, account);
      try (ResultSet rs = ps.executeQuery()) {
        check(
            rs.next() && rs.getDouble(1) >= 35.0,
            "router sub-threshold risk persisted in p9_fairplay_risk_state");
      }
    }
  }

  private static Session makeSession(
      SessionManager sessions, String account, long accountId, int characterId) {
    EmbeddedChannel channel = new EmbeddedChannel();
    Session session = new Session(sessions.nextId(), channel, Stage.GAME);
    session.account(account);
    session.accountId(accountId);
    if (characterId > 0) {
      session.characterId(characterId);
    }
    sessions.add(session);
    return session;
  }
}
