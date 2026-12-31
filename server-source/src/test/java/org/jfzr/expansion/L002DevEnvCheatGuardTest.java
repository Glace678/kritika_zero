package org.jfzr.expansion;

import io.netty.channel.embedded.EmbeddedChannel;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import org.jfzr.admin.LiveGmOperator;
import org.jfzr.data.Database;
import org.jfzr.expansion.l002.DevEnvGuardRouter;
import org.jfzr.expansion.l002.L002DevEnvCodec;
import org.jfzr.expansion.l002.L002FairPlayBridge;
import org.jfzr.expansion.l002.L002GmRoleLookup;
import org.jfzr.expansion.l002.L002MemoryProfileGuard;
import org.jfzr.expansion.l002.L002WatchModeCodec;
import org.jfzr.expansion.l002.L002WatchModeRegistry;
import org.jfzr.fairplay.FairPlayBanStore;
import org.jfzr.fairplay.FairPlayEnforcementEngine;
import org.jfzr.feature.P12WaveRouter;
import org.jfzr.gateway.UnifiedOpcodeDispatcher;
import org.jfzr.handler.GameHandler;
import org.jfzr.protocol.P12BinaryWireCodec;
import org.jfzr.protocol.Packet;
import org.jfzr.protocol.RoleListBuilder;
import org.jfzr.session.Session;
import org.jfzr.session.SessionManager;
import org.jfzr.session.Stage;

/**
 * Deterministic regression suite for unified L002 DevEnvGuardRouter zero-trust auth, FairPlay
 * kill-switch, p12_s2c_catalog.tsv wire layout compliance, and 9-route single-dispatcher
 * integration.
 */
public final class L002DevEnvCheatGuardTest {
  private static int assertions;

  private static void ok(boolean condition, String message) {
    if (!condition) {
      throw new AssertionError("FAIL: " + message);
    }
    assertions++;
  }

  public static void main(String[] args) throws Exception {
    String prevDebug = System.getProperty(DevEnvGuardRouter.DEBUG_ENABLE_PROP);
    String prevEnforce = System.getProperty(L002FairPlayBridge.ENFORCE_PROP);
    String prevProbeHard = System.getProperty(L002FairPlayBridge.PROBE_HARD_PROP);
    try {
      testNonGmAndViewerKillSwitch();
      testProbeSoftQuarantineMode();
      testPreCharacterRevokedAndBannedRejected();
      testLegitimateGmDefaultClosedAndExplicitDebugOpen();
      testFailClosedWhenRoleTableMissingOrDbNull();
      testDispatcherAndCodecWireCompliance();
      testUnifiedNineRouteIntegrationNoDowngrade();
      System.out.println("L002DevEnvCheatGuardTest PASS (" + assertions + " assertions)");
    } finally {
      restoreProp(DevEnvGuardRouter.DEBUG_ENABLE_PROP, prevDebug);
      restoreProp(L002FairPlayBridge.ENFORCE_PROP, prevEnforce);
      restoreProp(L002FairPlayBridge.PROBE_HARD_PROP, prevProbeHard);
      L002WatchModeRegistry.shared().clearAll();
      L002FairPlayBridge.clearAll();
    }
  }

  private static void testNonGmAndViewerKillSwitch() throws Exception {
    System.clearProperty(DevEnvGuardRouter.DEBUG_ENABLE_PROP);
    System.setProperty(L002FairPlayBridge.ENFORCE_PROP, "true");
    System.setProperty(L002FairPlayBridge.PROBE_HARD_PROP, "true");

    Path dir = Files.createTempDirectory("l002-nongm-");
    try (Database db = new Database(dir.resolve("nongm.db").toString())) {
      LiveGmOperator.grantGmRole(db, "viewer_acct", "VIEWER", "test");
      SessionManager sessions = new SessionManager();

      int[] opcodes = DevEnvGuardRouter.CHEAT_GUARD_OPCODES;
      ok(opcodes.length == 3, "exactly 3 guarded DevEnv cheat opcodes");

      for (int index = 0; index < opcodes.length; index++) {
        int opcode = opcodes[index];
        String account = "player_" + index;
        Session session = createSession(sessions, "p-" + index, account, 1001 + index);
        List<Packet> sent = new ArrayList<>();

        DevEnvGuardRouter.CheatGuardOutcome outcome =
            DevEnvGuardRouter.handleCheatDirect(
                db, sessions, sent::add, session, new Packet(opcode, RoleListBuilder.wstr("gold")));

        ok(outcome.handled(), "non-GM op=0x" + Integer.toHexString(opcode) + " handled");
        ok(!outcome.authorized(), "non-GM must not be authorized");
        ok(!outcome.replySent() && sent.isEmpty(), "non-GM must receive 0 S2C packets");
        ok("not_gm".equals(outcome.reason()), "non-GM reason=not_gm");
        ok(outcome.enforcement() != null && outcome.enforcement().evidenceRecorded(), "evidence recorded");
        ok(
            outcome.enforcement().decision().grade() == FairPlayEnforcementEngine.Grade.AUTO_SUSPEND,
            "non-GM reaches AUTO_SUSPEND");
        ok(outcome.enforcement().banId() > 0L, "non-GM persisted ban when enforce=true");
        ok(session.isRevoked(), "non-GM session revoked");
        ok(!session.channel().isOpen(), "non-GM channel closed");
        ok(FairPlayBanStore.isBanned(db, account, 1001 + index, ""), "non-GM account is banned");
      }

      // VIEWER role must also be hard-rejected and penalized
      Session viewer = createSession(sessions, "v-1", "viewer_acct", 2001);
      List<Packet> viewerSent = new ArrayList<>();
      DevEnvGuardRouter.CheatGuardOutcome viewerOut =
          DevEnvGuardRouter.handleCheatDirect(
              db,
              sessions,
              viewerSent::add,
              viewer,
              new Packet(L002DevEnvCodec.OP_C2S_CHEAT, RoleListBuilder.wstr("maze")));
      ok(viewerOut.handled() && !viewerOut.authorized(), "VIEWER denied");
      ok("viewer_role_denied".equals(viewerOut.reason()), "VIEWER reason=viewer_role_denied");
      ok(viewerSent.isEmpty(), "VIEWER gets no S2C packets");
      ok(viewer.isRevoked() && !viewer.channel().isOpen(), "VIEWER revoked and disconnected");
      ok(FairPlayBanStore.isBanned(db, "viewer_acct", 2001, ""), "VIEWER banned");

      try (Connection conn = db.open()) {
        ok(countEvidenceRows(conn) == 4L, "4 evidence rows written to p9_fairplay_evidence");
        ok(FairPlayEnforcementEngine.verifyJournal(conn), "append-only evidence chain verified");
      }
    }
  }

  private static void testProbeSoftQuarantineMode() throws Exception {
    System.clearProperty(DevEnvGuardRouter.DEBUG_ENABLE_PROP);
    System.setProperty(L002FairPlayBridge.ENFORCE_PROP, "false");
    System.setProperty(L002FairPlayBridge.PROBE_HARD_PROP, "false");

    Path dir = Files.createTempDirectory("l002-probe-");
    try (Database db = new Database(dir.resolve("probe.db").toString())) {
      LiveGmOperator.grantGmRole(db, "real_gm", "SUPER_ADMIN", "test");
      SessionManager sessions = new SessionManager();
      Session player = createSession(sessions, "probe-1", "probe_user", 3001);
      List<Packet> sent = new ArrayList<>();

      DevEnvGuardRouter.CheatGuardOutcome out =
          DevEnvGuardRouter.handleCheatDirect(
              db,
              sessions,
              sent::add,
              player,
              new Packet(L002DevEnvCodec.OP_C2S_CHEAT_COMMAND_LIST, new byte[0]));
      ok(out.handled() && !out.authorized() && sent.isEmpty(), "probe hard-denied");
      ok(
          out.enforcement().decision().grade() == FairPlayEnforcementEngine.Grade.QUARANTINE,
          "soft probe mode hits QUARANTINE");
      ok(out.enforcement().banId() == 0L, "no ban when jfzr.p9.fairplayEnforce=false");
      ok(out.enforcement().evidenceRecorded(), "evidence still recorded in observe mode");
    }
  }

  private static void testPreCharacterRevokedAndBannedRejected() throws Exception {
    System.setProperty(DevEnvGuardRouter.DEBUG_ENABLE_PROP, "true");
    System.setProperty(L002FairPlayBridge.ENFORCE_PROP, "true");

    Path dir = Files.createTempDirectory("l002-edge-");
    try (Database db = new Database(dir.resolve("edge.db").toString())) {
      LiveGmOperator.grantGmRole(db, "gm_revoked", "SUPER_ADMIN", "test");
      LiveGmOperator.grantGmRole(db, "gm_banned", "GM_OPERATOR", "test");
      LiveGmOperator.grantGmRole(db, "gm_prechar", "SUPER_ADMIN", "test");

      try (Connection conn = db.open()) {
        FairPlayBanStore.ban(conn, "ACCOUNT", "gm_banned", 0L, "compromised_gm", "secops");
      }

      SessionManager sessions = new SessionManager();

      // 1. Pre-character (characterId <= 0) must be denied and disconnected
      Session preChar = new Session("pre-1", new EmbeddedChannel(), Stage.GAME);
      preChar.account("gm_prechar");
      preChar.accountId(55L);
      List<Packet> sentPre = new ArrayList<>();
      DevEnvGuardRouter.CheatGuardOutcome preOut =
          DevEnvGuardRouter.handleCheatDirect(
              db,
              sessions,
              sentPre::add,
              preChar,
              new Packet(L002DevEnvCodec.OP_C2S_CHEAT, new byte[0]));
      ok(preOut.handled() && !preOut.authorized() && sentPre.isEmpty(), "pre-char denied");
      ok("no_character".equals(preOut.reason()), "pre-char reason=no_character");
      ok(preChar.isRevoked() && !preChar.channel().isOpen(), "pre-char channel closed");

      // 2. Revoked GM session must be 100% denied
      Session revokedGm = createSession(sessions, "rev-1", "gm_revoked", 4001);
      revokedGm.revoke();
      List<Packet> sentRev = new ArrayList<>();
      DevEnvGuardRouter.CheatGuardOutcome revOut =
          DevEnvGuardRouter.handleCheatDirect(
              db,
              sessions,
              sentRev::add,
              revokedGm,
              new Packet(L002DevEnvCodec.OP_C2S_CHEAT_COMMAND_LIST, new byte[0]));
      ok(revOut.handled() && !revOut.authorized() && sentRev.isEmpty(), "revoked GM denied");
      ok("revoked_session".equals(revOut.reason()), "revoked GM reason=revoked_session");
      ok(!revokedGm.channel().isOpen(), "revoked GM channel closed");

      // 3. Banned GM account must be 100% denied
      Session bannedGm = createSession(sessions, "ban-1", "gm_banned", 4002);
      List<Packet> sentBan = new ArrayList<>();
      DevEnvGuardRouter.CheatGuardOutcome banOut =
          DevEnvGuardRouter.handleCheatDirect(
              db,
              sessions,
              sentBan::add,
              bannedGm,
              new Packet(L002DevEnvCodec.OP_C2S_CHEAT_OPTION_LIST, new byte[0]));
      ok(banOut.handled() && !banOut.authorized() && sentBan.isEmpty(), "banned GM denied");
      ok("banned".equals(banOut.reason()), "banned GM reason=banned");
      ok(bannedGm.isRevoked() && !bannedGm.channel().isOpen(), "banned GM channel closed");
    }
  }

  private static void testLegitimateGmDefaultClosedAndExplicitDebugOpen() throws Exception {
    System.clearProperty(DevEnvGuardRouter.DEBUG_ENABLE_PROP);
    System.setProperty(L002FairPlayBridge.ENFORCE_PROP, "true");

    Path dir = Files.createTempDirectory("l002-gm-");
    try (Database db = new Database(dir.resolve("gm.db").toString())) {
      LiveGmOperator.grantGmRole(db, "Ops_Admin", "SUPER_ADMIN", "bootstrap");
      LiveGmOperator.grantGmRole(db, "ops_op", "GM_OPERATOR", "bootstrap");
      SessionManager sessions = new SessionManager();

      // Default production mode: even SUPER_ADMIN is safely denied without banning
      Session admin = createSession(sessions, "gm-1", "ops_admin", 5001);
      List<Packet> defaultSent = new ArrayList<>();
      DevEnvGuardRouter.CheatGuardOutcome defaultOut =
          DevEnvGuardRouter.handleCheatDirect(
              db,
              sessions,
              defaultSent::add,
              admin,
              new Packet(L002DevEnvCodec.OP_C2S_CHEAT, RoleListBuilder.wstr("status")));
      ok(defaultOut.handled() && defaultOut.authorized(), "SUPER_ADMIN recognized");
      ok(!defaultOut.replySent() && defaultSent.isEmpty(), "default debug=false sends no S2C");
      ok("debug_disabled".equals(defaultOut.reason()), "reason=debug_disabled");
      ok(!admin.isRevoked() && admin.channel().isOpen(), "GM not kicked in default mode");
      ok(!FairPlayBanStore.isBanned(db, "ops_admin", 5001, ""), "GM not banned in default mode");

      // Explicit test switch enabled: GM_OPERATOR receives wire-exact read-only replies
      System.setProperty(DevEnvGuardRouter.DEBUG_ENABLE_PROP, "true");
      Session operator = createSession(sessions, "gm-2", "ops_op", 5002);
      List<Packet> debugSent = new ArrayList<>();

      DevEnvGuardRouter.handleCheatDirect(
          db,
          sessions,
          debugSent::add,
          operator,
          new Packet(L002DevEnvCodec.OP_C2S_CHEAT_COMMAND_LIST, new byte[0]));
      DevEnvGuardRouter.handleCheatDirect(
          db,
          sessions,
          debugSent::add,
          operator,
          new Packet(L002DevEnvCodec.OP_C2S_CHEAT_OPTION_LIST, RoleListBuilder.wstr("status")));
      DevEnvGuardRouter.handleCheatDirect(
          db,
          sessions,
          debugSent::add,
          operator,
          new Packet(L002DevEnvCodec.OP_C2S_CHEAT, RoleListBuilder.wstr("status")));

      ok(debugSent.size() == 3, "3 read-only S2C replies sent to GM in debug mode");
      for (Packet pkt : debugSent) {
        ok(
            pkt.opcode() != L002DevEnvCodec.OP_S2C_FORBIDDEN_PARALLEL_MAZE_CHEAT,
            "never emit 0x3BCE");
      }

      ok(debugSent.get(0).opcode() == L002DevEnvCodec.OP_S2C_CHEAT_COMMAND_LIST, "reply0=0x82C5");
      List<String> cmds = L002DevEnvCodec.decodeCheatCommandList(debugSent.get(0).body());
      ok(cmds.equals(DevEnvGuardRouter.READONLY_COMMANDS), "0x82C5 commands match");

      ok(debugSent.get(1).opcode() == L002DevEnvCodec.OP_S2C_CHEAT_OPTION_LIST, "reply1=0x39E5");
      L002DevEnvCodec.CheatOptionListView optView =
          L002DevEnvCodec.decodeCheatOptionList(debugSent.get(1).body());
      ok("status".equals(optView.commandName()) && optView.isServerCommand(), "0x39E5 header");
      ok(optView.optionList().equals(List.of("readonly")), "0x39E5 options");

      ok(debugSent.get(2).opcode() == L002DevEnvCodec.OP_S2C_CHEAT_RESULT, "reply2=0xB7C5");
      L002DevEnvCodec.CheatResultView resView =
          L002DevEnvCodec.decodeCheatResult(debugSent.get(2).body());
      ok("status".equals(resView.cheatCommand()), "0xB7C5 command");
      ok("READONLY_GUARD_ONLY".equals(resView.result()), "0xB7C5 read-only result");
    }
  }

  private static void testFailClosedWhenRoleTableMissingOrDbNull() throws Exception {
    Path dir = Files.createTempDirectory("l002-empty-");
    try (Database emptyDb = new Database(dir.resolve("empty.db").toString())) {
      Session session = new Session("empty-1", new EmbeddedChannel(), Stage.GAME);
      session.account("anyone");
      session.characterId(6001);

      L002GmRoleLookup.AuthDecision missingTable = L002GmRoleLookup.authorize(emptyDb, session);
      ok(!missingTable.allowed() && "not_gm".equals(missingTable.reason()), "missing table denies");

      L002GmRoleLookup.AuthDecision nullDb = L002GmRoleLookup.authorize(null, session);
      ok(!nullDb.allowed() && "db_unavailable".equals(nullDb.reason()), "null db denies");
    }
  }

  private static void testDispatcherAndCodecWireCompliance() {
    Packet setAdmin = L002DevEnvCodec.encodeSetAdmin();
    ok(setAdmin.opcode() == L002DevEnvCodec.OP_S2C_SET_ADMIN, "SetAdmin opcode=0xC88C");
    ok(setAdmin.bodyLength() == 0, "SetAdmin EMPTY body");
    Map<String, Object> decodedSetAdmin =
        P12BinaryWireCodec.decodeS2c(L002DevEnvCodec.OP_S2C_SET_ADMIN, setAdmin.body());
    ok(decodedSetAdmin.isEmpty(), "SetAdmin decoded by P12BinaryWireCodec");

    Packet emptyCmdList = L002DevEnvCodec.encodeCheatCommandList(List.of());
    Map<String, Object> decodedCmdList =
        P12BinaryWireCodec.decodeS2c(L002DevEnvCodec.OP_S2C_CHEAT_COMMAND_LIST, emptyCmdList.body());
    ok(Long.valueOf(0L).equals(decodedCmdList.get("CommandList")), "empty 0x82C5 matches catalog");

    Packet emptyOptList = L002DevEnvCodec.encodeCheatOptionList("help", true, List.of());
    Map<String, Object> decodedOptList =
        P12BinaryWireCodec.decodeS2c(L002DevEnvCodec.OP_S2C_CHEAT_OPTION_LIST, emptyOptList.body());
    ok("help".equals(decodedOptList.get("CommandName")), "empty 0x39E5 CommandName matches");
    ok(Boolean.TRUE.equals(decodedOptList.get("IsServerCommand")), "empty 0x39E5 bool matches");
    ok(Long.valueOf(0L).equals(decodedOptList.get("OptionList")), "empty 0x39E5 array matches");
  }

  /**
   * 9-route integration verification: single DevEnvGuardRouter.register(...) call binds all 9
   * DevEnvSystem opcodes with 0 conflicts against P12WaveRouter::isRedlineOpcode and 0 weak-stub
   * downgrades, and routes 0x0C98, oversize 0x084B, and 0x55C3 to their dedicated guards.
   */
  private static void testUnifiedNineRouteIntegrationNoDowngrade() throws Exception {
    System.clearProperty(DevEnvGuardRouter.DEBUG_ENABLE_PROP);
    System.setProperty(L002FairPlayBridge.ENFORCE_PROP, "true");
    System.setProperty(L002FairPlayBridge.PROBE_HARD_PROP, "true");

    // 1. Generic register(builder, extractor) binds all 9 routes with zero redline conflicts
    var genericBuilder = new UnifiedOpcodeDispatcher.Builder<Object>(P12WaveRouter::isRedlineOpcode);
    DevEnvGuardRouter.register(genericBuilder, host -> null);
    var genericDispatcher =
        genericBuilder.freeze(
            P12BinaryWireCodec::supportsC2s,
            new UnifiedOpcodeDispatcher.Target<>(
                "binary", UnifiedOpcodeDispatcher.Preparation.SESSION, (h, s, p) -> {}),
            new UnifiedOpcodeDispatcher.Target<>(
                "unregistered", UnifiedOpcodeDispatcher.Preparation.UNREGISTERED, (h, s, p) -> {}));
    verifyNineRouteTargets(genericDispatcher);

    // 2. Single-arg register(Builder<GameHandler>) binds the exact same 9 routes
    var gameBuilder = new UnifiedOpcodeDispatcher.Builder<GameHandler>(P12WaveRouter::isRedlineOpcode);
    DevEnvGuardRouter.register(gameBuilder);
    var gameDispatcher =
        gameBuilder.freeze(
            P12BinaryWireCodec::supportsC2s,
            new UnifiedOpcodeDispatcher.Target<>(
                "binary", UnifiedOpcodeDispatcher.Preparation.SESSION, (h, s, p) -> {}),
            new UnifiedOpcodeDispatcher.Target<>(
                "unregistered", UnifiedOpcodeDispatcher.Preparation.UNREGISTERED, (h, s, p) -> {}));
    verifyNineRouteTargets(gameDispatcher);

    // 3. End-to-end behavioral verification across all 3 DevEnv groups
    Path dir = Files.createTempDirectory("l002-nine-route-");
    try (Database db = new Database(dir.resolve("nine-route.db").toString())) {
      LiveGmOperator.grantGmRole(db, "gm_watch_lead", "SUPER_ADMIN", "test");
      SessionManager sessions = new SessionManager();

      // (a) 0x0C98 from non-GM -> hard=true instant kill (AUTO_SUSPEND + ban + revoke/close)
      Session cheater = createSession(sessions, "int-cheat", "redteam_cheater", 9001);
      DevEnvGuardRouter.CheatGuardOutcome cheatOut =
          DevEnvGuardRouter.handleCheatDirect(
              db, sessions, pkt -> {}, cheater, new Packet(DevEnvGuardRouter.OP_CHEAT, new byte[4]));
      ok(cheatOut.handled() && !cheatOut.authorized(), "0x0C98 non-GM rejected");
      ok(
          cheatOut.enforcement() != null
              && cheatOut.enforcement().decision().grade()
                  == FairPlayEnforcementEngine.Grade.AUTO_SUSPEND,
          "0x0C98 triggers hard=true AUTO_SUSPEND");
      ok(cheater.isRevoked() && !cheater.channel().isOpen(), "0x0C98 revokes and closes session");

      // (b) >2048B 0x084B -> PAYLOAD_TOO_LARGE
      Session memAttacker = createSession(sessions, "int-mem", "redteam_mem", 9002);
      DevEnvGuardRouter router =
          new DevEnvGuardRouter(
              new L002MemoryProfileGuard(
                  new L002MemoryProfileGuard.Config(false, 2048, 10_000L, 1, true)));
      L002MemoryProfileGuard.GuardOutcome memOut =
          router.routeOutcome(
              db,
              sessions,
              memAttacker,
              new Packet(DevEnvGuardRouter.OP_UI_MEMORY_PROFILE, new byte[2049]),
              50_000L);
      ok(!memOut.accepted(), "oversize 0x084B rejected");
      ok(
          memOut.rejectReason() == L002MemoryProfileGuard.RejectReason.PAYLOAD_TOO_LARGE,
          "oversize 0x084B triggers PAYLOAD_TOO_LARGE");

      // (c) Legitimate 0x55C3 -> returns 0xE34F (WatchModeResult) and 0x6B10 (WatchLoadEnd)
      L002WatchModeRegistry registry = new L002WatchModeRegistry();
      Session host = createSession(sessions, "int-host", "stage_host", 9003);
      host.playerSerial(7777);
      host.villageEntry(false);
      registry.registerHostRoom(host, 1, false, "", true);

      Session gm = createSession(sessions, "int-gm", "gm_watch_lead", 9004);
      gm.playerSerial(7778);
      registry.bindSessionChannel(gm, 1);

      List<Packet> watchReplies = new ArrayList<>();
      DevEnvGuardRouter.WatchHandleResult watchOut =
          DevEnvGuardRouter.handleRequestWatchMode(
              registry,
              db,
              gm,
              L002WatchModeCodec.encodeRequestWatchMode(7777, true),
              (s, p) -> watchReplies.add(p));
      ok(watchOut.accepted(), "legitimate 0x55C3 accepted");
      ok(watchReplies.size() == 2, "0x55C3 returns 2 packets");
      ok(watchReplies.get(0).opcode() == L002WatchModeCodec.OP_WATCH_MODE_RESULT, "reply0=0xE34F");
      ok(watchReplies.get(1).opcode() == L002WatchModeCodec.OP_WATCH_LOAD_END, "reply1=0x6B10");
      ok(watchReplies.get(1).opcode() == 27408, "reply1 decimal is 27408");
    }
  }

  private static <T> void verifyNineRouteTargets(UnifiedOpcodeDispatcher<T> dispatcher) {
    ok(DevEnvGuardRouter.ALL_DEV_ENV_OPCODES.length == 9, "ALL_DEV_ENV_OPCODES has exact 9 routes");
    for (int op : DevEnvGuardRouter.MEMORY_PROFILE_OPCODES) {
      var target = dispatcher.resolve(op, false, false);
      ok(
          target != null && DevEnvGuardRouter.ROUTE_MEMORY_PROFILE.equals(target.name()),
          "memory profile op=0x" + Integer.toHexString(op) + " routed to devenv.memoryProfile");
    }
    for (int op : DevEnvGuardRouter.CHEAT_GUARD_OPCODES) {
      var target = dispatcher.resolve(op, false, false);
      ok(
          target != null && DevEnvGuardRouter.ROUTE_CHEAT_GUARD.equals(target.name()),
          "cheat op=0x" + Integer.toHexString(op) + " routed to devenv.cheatGuard");
    }
    var watchTarget = dispatcher.resolve(DevEnvGuardRouter.OP_REQUEST_WATCH_MODE, false, false);
    ok(
        watchTarget != null && DevEnvGuardRouter.ROUTE_WATCH_MODE.equals(watchTarget.name()),
        "watch op=0x55C3 routed to devenv.watchMode");
  }

  private static Session createSession(
      SessionManager sessions, String id, String account, int characterId) {
    Session session = new Session(id, new EmbeddedChannel(), Stage.GAME);
    session.account(account);
    session.characterId(characterId);
    sessions.add(session);
    return session;
  }

  private static long countEvidenceRows(Connection conn) throws Exception {
    try (PreparedStatement stmt = conn.prepareStatement("SELECT COUNT(*) FROM p9_fairplay_evidence");
        ResultSet rs = stmt.executeQuery()) {
      return rs.next() ? rs.getLong(1) : 0L;
    }
  }

  private static void restoreProp(String key, String value) {
    if (value == null) {
      System.clearProperty(key);
    } else {
      System.setProperty(key, value);
    }
  }
}
