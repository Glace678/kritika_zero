package org.jfzr.expansion;

import io.netty.channel.embedded.EmbeddedChannel;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.stream.Collectors;
import org.jfzr.data.Database;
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
import org.jfzr.fairplay.Signal;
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
    verifyUnsignedU64TelemetryThresholds(dbPath);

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

  private static void verifyUnsignedU64TelemetryThresholds(Path dbPath) throws Exception {
    long highBitU64 = 0x8000_0000_0000_0001L;
    try (Database db = new Database(dbPath.toString())) {
      SessionManager sessions = new SessionManager();
      Session statsSession = makeSession(sessions, "u64_stats_user", 6001L, 601);
      Session discardSession = makeSession(sessions, "u64_discard_user", 6002L, 602);
      Session wideWindowSession = makeSession(sessions, "u64_window_user", 6003L, 603);
      long t = 1_700_000_400_000L;

      // 1) 0x38F0: windowMs=1000, totalSentPackets=0x8000_0000_0000_0001L -> severe RATE
      Packet u64Stats =
          SecurityTelemetryCodec.encode(
              new PacketSendStatsReport(1_000L, highBitU64, 1_024L, 10L, 0));
      DispatchOutcome statsOut =
          SecurityTelemetryRouter.dispatchDetailed(db, sessions, statsSession, u64Stats, t, true);
      check(statsOut.handled() && statsOut.decodeOk(), "u64 0x38F0 handled & decoded");
      check(!statsOut.signal().allowedEvent(), "u64 0x38F0 high-bit totalSentPackets must not pass");
      check(statsOut.signal().kind() == Signal.Kind.RATE, "u64 0x38F0 hits Signal.Kind.RATE");
      check(statsOut.signal().weight() >= 60, "u64 0x38F0 triggers severe weight >= 60");

      // 2) 0xD9D9: discardedCount=0x8000_0000_0000_0001L -> severe SEQUENCE
      Packet u64Discard =
          SecurityTelemetryCodec.encode(new DiscardedPacketsReport(1_000L, highBitU64, 0x3300, 1));
      DispatchOutcome discardOut =
          SecurityTelemetryRouter.dispatchDetailed(
              db, sessions, discardSession, u64Discard, t + 100L, true);
      check(discardOut.handled() && discardOut.decodeOk(), "u64 0xD9D9 handled & decoded");
      check(!discardOut.signal().allowedEvent(), "u64 0xD9D9 high-bit discardedCount must not pass");
      check(
          discardOut.signal().kind() == Signal.Kind.SEQUENCE,
          "u64 0xD9D9 hits Signal.Kind.SEQUENCE");
      check(discardOut.signal().weight() >= 65, "u64 0xD9D9 triggers severe weight >= 65");
      check(discardOut.signal().observed() > 0.0, "u64 0xD9D9 observed value is positive");

      // 3) 0x38F0: windowMs=0x8000_0000_0000_0001L with small packet count -> OK (no negative wrap)
      Packet u64Window =
          SecurityTelemetryCodec.encode(
              new PacketSendStatsReport(highBitU64, 100L, 1_024L, 10L, 0));
      DispatchOutcome windowOut =
          SecurityTelemetryRouter.dispatchDetailed(
              db, sessions, wideWindowSession, u64Window, t + 200L, true);
      check(windowOut.handled() && windowOut.decodeOk(), "u64 windowMs handled & decoded");
      check(windowOut.signal() == Signal.OK, "huge unsigned windowMs with 100 packets returns OK");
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
