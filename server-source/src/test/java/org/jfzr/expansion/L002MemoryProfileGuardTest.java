// 【模块职责】验证 L002 内存剖析零信任守卫的超大载荷、日志注入、非 GM 探测与高频洪泛红队回归用例。
// 【上游入口与下游输出】独立命令行回归入口；直接驱动 DevEnvGuardRouter、L002MemoryProfileGuard 与 SQLite 取证表。
// 【线程模型与不变量】单线程确定性时钟测试，使用独立临时 SQLite 库与 EmbeddedChannel，不污染仓库状态。
// 【安全修改指南（供人类与轻量 AI 阅读）】调整 L002 策略或清洗规则后必须全绿通过本回归。
package org.jfzr.expansion;

import io.netty.channel.embedded.EmbeddedChannel;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.Statement;
import org.jfzr.data.Database;
import org.jfzr.expansion.l002.DevEnvGuardRouter;
import org.jfzr.expansion.l002.L002LogSanitizer;
import org.jfzr.expansion.l002.L002MemoryProfileGuard;
import org.jfzr.expansion.l002.L002MemoryProfileGuard.Config;
import org.jfzr.expansion.l002.L002MemoryProfileGuard.GuardOutcome;
import org.jfzr.expansion.l002.L002MemoryProfileGuard.RejectReason;
import org.jfzr.fairplay.FairPlayBanStore;
import org.jfzr.fairplay.FairPlayEnforcementEngine;
import org.jfzr.feature.P12WaveRouter;
import org.jfzr.gateway.UnifiedOpcodeDispatcher;
import org.jfzr.protocol.P12BinaryWireCodec;
import org.jfzr.protocol.Packet;
import org.jfzr.session.Session;
import org.jfzr.session.SessionManager;
import org.jfzr.session.Stage;

public final class L002MemoryProfileGuardTest {
  private static int assertions;

  private static void check(boolean condition, String message) {
    if (!condition) {
      throw new AssertionError("FAIL: " + message);
    }
    assertions++;
  }

  public static void main(String[] args) throws Exception {
    Path tempDir = Files.createTempDirectory("l002-memory-profile-guard-");
    Path dbPath = tempDir.resolve("l002-guard.db");
    try (Database db = new Database(dbPath.toString())) {
      seedGmRolesTable(db);
      testRouterRegistrationAndAllOpcodes();
      testRedTeamOversizePayload(db);
      testRedTeamControlCharLogInjection(db);
      testRedTeamNonGmAndViewerProbes(db);
      testRedTeamHighFrequencyFloodAndDisconnect(db);
      testFailClosedDefaultAndAuthorizedGmWindow(db);
      verifyEvidenceChainIntegrity(db);
    } finally {
      cleanupDir(tempDir);
    }
    System.out.println("L002MemoryProfileGuardTest PASS (" + assertions + " assertions)");
  }

  private static void seedGmRolesTable(Database db) throws Exception {
    try (Connection conn = db.open();
        Statement stmt = conn.createStatement()) {
      stmt.execute(
          "CREATE TABLE IF NOT EXISTS p9_gm_roles("
              + "account TEXT PRIMARY KEY, "
              + "role TEXT NOT NULL CHECK(role IN ('SUPER_ADMIN','GM_OPERATOR','VIEWER')), "
              + "granted_at INTEGER NOT NULL, granted_by TEXT NOT NULL)");
      stmt.execute(
          "INSERT INTO p9_gm_roles(account,role,granted_at,granted_by) "
              + "VALUES('super_gm','SUPER_ADMIN',1000,'seed')");
      stmt.execute(
          "INSERT INTO p9_gm_roles(account,role,granted_at,granted_by) "
              + "VALUES('op_gm','GM_OPERATOR',1000,'seed')");
      stmt.execute(
          "INSERT INTO p9_gm_roles(account,role,granted_at,granted_by) "
              + "VALUES('viewer_acc','VIEWER',1000,'seed')");
    }
  }

  private static void testRouterRegistrationAndAllOpcodes() throws Exception {
    var builder = new UnifiedOpcodeDispatcher.Builder<Object>(P12WaveRouter::isRedlineOpcode);
    DevEnvGuardRouter.register(builder, host -> null);
    var dispatcher =
        builder.freeze(
            P12BinaryWireCodec::supportsC2s,
            new UnifiedOpcodeDispatcher.Target<>(
                "binary", UnifiedOpcodeDispatcher.Preparation.SESSION, (h, s, p) -> {}),
            new UnifiedOpcodeDispatcher.Target<>(
                "unregistered", UnifiedOpcodeDispatcher.Preparation.UNREGISTERED, (h, s, p) -> {}));
    int[] expected = {0x084B, 0x0BE1, 0x1659, 0x1CDE, 0xC323};
    check(DevEnvGuardRouter.MEMORY_PROFILE_OPCODES.length == 5, "exact 5 memory profile opcodes");
    Object host = new Object();
    for (int opcode : expected) {
      check(DevEnvGuardRouter.isMemoryProfileOpcode(opcode), "recognized opcode " + opcode);
      check(!DevEnvGuardRouter.opcodeName(opcode).equals("Unknown"), "named opcode " + opcode);
      var target = dispatcher.resolve(opcode, false, false);
      check(
          target != null && DevEnvGuardRouter.ROUTE_NAME.equals(target.name()),
          "dispatcher bound opcode " + opcode);
      target.action().run(host, null, new Packet(opcode, new byte[0]));
    }
    var unrelated = dispatcher.resolve(0x1234, false, false);
    check(
        unrelated != null
            && !DevEnvGuardRouter.ROUTE_NAME.equals(unrelated.name())
            && "unregistered".equals(unrelated.name()),
        "unrelated opcode not intercepted by dispatcher");
    check(!DevEnvGuardRouter.isMemoryProfileOpcode(0x1234), "unrelated opcode ignored");
    check(
        !DevEnvGuardRouter.tryHandle(null, null, new Packet(0x1234, new byte[0])),
        "unrelated opcode ignored by tryHandle");
  }

  private static void testRedTeamOversizePayload(Database db) throws Exception {
    SessionManager sessions = new SessionManager();
    Session attacker = createSession(sessions, "s-oversize", "attacker_oversize", 1001L, 2001);
    DevEnvGuardRouter router = new DevEnvGuardRouter(
        new L002MemoryProfileGuard(new Config(true, 2048, 10_000L, 1, true)));

    byte[] huge65535 = new byte[65535];
    huge65535[0] = (byte) 0x0A;
    huge65535[65534] = (byte) 0x1B;
    long beforeEvidence = countEvidence(db, 2001);

    GuardOutcome first =
        router.routeOutcome(db, sessions, attacker, new Packet(0x084B, huge65535), 10_000L);
    check(!first.accepted(), "65535B payload must be rejected");
    check(first.rejectReason() == RejectReason.PAYLOAD_TOO_LARGE, "reject reason PAYLOAD_TOO_LARGE");
    check(first.receipt() != null && first.receipt().evidencePersisted(), "oversize evidence saved");
    check(first.receipt().score() >= 55.0, "oversize high-weight FairPlay score");
    check(countEvidence(db, 2001) == beforeEvidence + 1, "p9_fairplay_evidence incremented");

    // Second consecutive oversize probe escalates to AUTO_SUSPEND and disconnects.
    byte[] boundary2049 = new byte[2049];
    GuardOutcome second =
        router.routeOutcome(db, sessions, attacker, new Packet(0xC323, boundary2049), 10_100L);
    check(!second.accepted(), "2049B boundary payload must be rejected");
    check(second.rejectReason() == RejectReason.PAYLOAD_TOO_LARGE, "boundary reason PAYLOAD_TOO_LARGE");
    check(second.receipt() != null && second.receipt().disconnected(), "repeat oversize disconnects");
    check(attacker.isRevoked(), "oversize attacker session revoked");
    check(!attacker.channel().isOpen(), "oversize attacker channel closed");
    check(FairPlayBanStore.isBanned(db, "attacker_oversize", 2001, ""), "oversize attacker banned");
  }

  private static void testRedTeamControlCharLogInjection(Database db) throws Exception {
    String malicious = "\r\n[FAKE LOG]\u001B[31m\0\t" + "A".repeat(150);
    String sanitizedLog = L002LogSanitizer.sanitize(malicious);
    check(sanitizedLog.length() <= 96, "sanitized log length <= 96");
    check(!L002LogSanitizer.containsControlChars(sanitizedLog), "no control chars in sanitized log");
    check(!sanitizedLog.contains("\r") && !sanitizedLog.contains("\n"), "no CR/LF in sanitized log");
    check(!sanitizedLog.contains("\u001B") && !sanitizedLog.contains("\0"), "no ESC/NUL in log");
    check(!sanitizedLog.contains("[31m"), "ANSI CSI sequence stripped cleanly");

    String sanitizedMeta = L002LogSanitizer.sanitizeMetadata(malicious);
    check(sanitizedMeta.length() <= 64, "sanitized metadata length <= 64");
    check(!L002LogSanitizer.containsControlChars(sanitizedMeta), "no control chars in metadata");

    byte[] maliciousBytes = "\r\n[FAKE LOG]\u001B[31m\0".getBytes(StandardCharsets.UTF_8);
    check(L002LogSanitizer.containsControlBytes(maliciousBytes), "raw byte scanner detects controls");

    SessionManager sessions = new SessionManager();
    Session gmSession = createSession(sessions, "s-gm-inj", "op_gm", 3001L, 4001);
    DevEnvGuardRouter router = new DevEnvGuardRouter(
        new L002MemoryProfileGuard(new Config(true, 2048, 10_000L, 1, false)));

    GuardOutcome outcome =
        router.routeOutcome(db, sessions, gmSession, new Packet(0x1659, maliciousBytes), 20_000L);
    check(!outcome.accepted(), "malicious control-char payload must be rejected");
    check(outcome.rejectReason() == RejectReason.MALFORMED_CONTROL_CHARS, "reason MALFORMED_CONTROL_CHARS");
    check(!L002LogSanitizer.containsControlChars(outcome.sanitizedSummary()), "outcome summary clean");
    check(outcome.sanitizedSummary().length() <= 64, "outcome summary <= 64 chars");
    check(outcome.receipt() != null && outcome.receipt().evidencePersisted(), "injection journaled");
  }

  private static void testRedTeamNonGmAndViewerProbes(Database db) throws Exception {
    SessionManager sessions = new SessionManager();
    DevEnvGuardRouter router = new DevEnvGuardRouter(
        new L002MemoryProfileGuard(new Config(false, 2048, 10_000L, 1, true)));
    byte[] cleanPayload = "heap=128MB".getBytes(StandardCharsets.UTF_8);

    // Every single one of the 5 opcodes must be 100% hard-rejected for non-GM with evidence.
    int[] allOpcodes = DevEnvGuardRouter.MEMORY_PROFILE_OPCODES;
    for (int i = 0; i < allOpcodes.length; i++) {
      int opcode = allOpcodes[i];
      String account = "player_probe_" + i;
      int charId = 5000 + i;
      Session player = createSession(sessions, "s-player-" + i, account, 500L + i, charId);
      long before = countEvidence(db, charId);
      GuardOutcome first =
          router.routeOutcome(db, sessions, player, new Packet(opcode, cleanPayload), 30_000L);
      check(!first.accepted(), "non-GM rejected on " + Integer.toHexString(opcode));
      check(first.rejectReason() == RejectReason.UNAUTHORIZED_NON_GM, "reason UNAUTHORIZED_NON_GM");
      check(first.receipt() != null && first.receipt().evidencePersisted(), "non-GM evidence saved");
      check(first.receipt().score() >= 45.0, "non-GM FairPlay score accumulated");
      check(countEvidence(db, charId) == before + 1, "evidence row inserted for " + account);

      // Repeat probe escalates to QUARANTINE -> ban + disconnect.
      GuardOutcome second =
          router.routeOutcome(db, sessions, player, new Packet(opcode, cleanPayload), 30_100L);
      check(!second.accepted(), "repeat non-GM rejected");
      check(second.receipt() != null && second.receipt().score() > first.receipt().score(), "score increases");
      check(second.receipt().disconnected(), "repeat non-GM disconnected");
      check(player.isRevoked() && !player.channel().isOpen(), "repeat non-GM channel closed");
    }

    // VIEWER role must also be 100% rejected.
    Session viewer = createSession(sessions, "s-viewer", "viewer_acc", 6001L, 6001);
    long beforeViewer = countEvidence(db, 6001);
    GuardOutcome viewerOut =
        router.routeOutcome(db, sessions, viewer, new Packet(0x1CDE, cleanPayload), 40_000L);
    check(!viewerOut.accepted(), "VIEWER must be rejected");
    check(viewerOut.rejectReason() == RejectReason.UNAUTHORIZED_NON_GM, "VIEWER treated as non-GM");
    check(countEvidence(db, 6001) == beforeViewer + 1, "VIEWER probe persisted to evidence");
  }

  private static void testRedTeamHighFrequencyFloodAndDisconnect(Database db) throws Exception {
    SessionManager sessions = new SessionManager();
    Session flooder = createSession(sessions, "s-flood", "op_gm", 7001L, 7001);
    DevEnvGuardRouter router = new DevEnvGuardRouter(
        new L002MemoryProfileGuard(new Config(true, 2048, 10_000L, 1, true)));
    byte[] cleanPayload = "ui_mem=42MB".getBytes(StandardCharsets.UTF_8);

    // 1st packet within window succeeds.
    GuardOutcome ok1 =
        router.routeOutcome(db, sessions, flooder, new Packet(0x0BE1, cleanPayload), 100_000L);
    check(ok1.accepted(), "first authorized GM packet within bucket passes");

    // Burst 2nd, 3rd, 4th packets within 10s trigger rate limit and escalate to disconnect.
    GuardOutcome rl1 =
        router.routeOutcome(db, sessions, flooder, new Packet(0x0BE1, cleanPayload), 100_050L);
    check(!rl1.accepted() && rl1.rejectReason() == RejectReason.RATE_LIMITED, "burst #1 rate-limited");
    check(rl1.receipt() != null && rl1.receipt().evidencePersisted(), "rate-limit evidence recorded");

    GuardOutcome rl2 =
        router.routeOutcome(db, sessions, flooder, new Packet(0x0BE1, cleanPayload), 100_100L);
    check(!rl2.accepted() && rl2.rejectReason() == RejectReason.RATE_LIMITED, "burst #2 rate-limited");
    check(rl2.receipt().score() > rl1.receipt().score(), "rate-limit score climbs");

    GuardOutcome rl3 =
        router.routeOutcome(db, sessions, flooder, new Packet(0x0BE1, cleanPayload), 100_150L);
    check(!rl3.accepted() && rl3.rejectReason() == RejectReason.RATE_LIMITED, "burst #3 rate-limited");
    check(rl3.receipt().disconnected(), "high-frequency flood escalates to disconnect");
    check(flooder.isRevoked() && !flooder.channel().isOpen(), "flood session revoked and closed");
  }

  private static void testFailClosedDefaultAndAuthorizedGmWindow(Database db) throws Exception {
    SessionManager sessions = new SessionManager();
    Session superAdmin = createSession(sessions, "s-super-default", "super_gm", 8001L, 8001);
    byte[] cleanPayload = "cache_mem=16MB".getBytes(StandardCharsets.UTF_8);

    // Default fail-closed config (captureEnabled=false) rejects even SUPER_ADMIN.
    DevEnvGuardRouter defaultRouter = new DevEnvGuardRouter(
        new L002MemoryProfileGuard(new Config(false, 2048, 10_000L, 1, true)));
    GuardOutcome disabled =
        defaultRouter.routeOutcome(db, sessions, superAdmin, new Packet(0xC323, cleanPayload), 200_000L);
    check(!disabled.accepted(), "default fail-closed rejects even SUPER_ADMIN");
    check(disabled.rejectReason() == RejectReason.CAPTURE_DISABLED, "reason CAPTURE_DISABLED");

    // Explicit opt-in window allows SUPER_ADMIN once per 10s with sanitized summary.
    DevEnvGuardRouter enabledRouter = new DevEnvGuardRouter(
        new L002MemoryProfileGuard(new Config(true, 2048, 10_000L, 1, true)));
    GuardOutcome allowed1 =
        enabledRouter.routeOutcome(db, sessions, superAdmin, new Packet(0x084B, cleanPayload), 300_000L);
    check(allowed1.accepted(), "opt-in window accepts authorized SUPER_ADMIN");
    check("cache_mem=16MB".equals(allowed1.sanitizedSummary()), "sanitized diagnostic summary preserved");

    // After 10s window elapses, next packet is allowed again.
    GuardOutcome allowed2 =
        enabledRouter.routeOutcome(db, sessions, superAdmin, new Packet(0x1CDE, cleanPayload), 310_001L);
    check(allowed2.accepted(), "token replenishes after rateWindowMs");
  }

  private static void verifyEvidenceChainIntegrity(Database db) throws Exception {
    try (Connection conn = db.open()) {
      check(FairPlayEnforcementEngine.verifyJournal(conn), "p9_fairplay_evidence hash chain valid");
    }
  }

  private static Session createSession(
      SessionManager sessions, String id, String account, long accountId, int charId) {
    EmbeddedChannel channel = new EmbeddedChannel();
    Session session = new Session(id, channel, Stage.GAME);
    session.account(account);
    session.accountId(accountId);
    session.characterId(charId);
    sessions.add(session);
    return session;
  }

  private static long countEvidence(Database db, long owner) throws Exception {
    try (Connection conn = db.open()) {
      FairPlayBanStore.ensureSchema(conn);
      try (PreparedStatement stmt =
          conn.prepareStatement("SELECT COUNT(*) FROM p9_fairplay_evidence WHERE owner=?")) {
        stmt.setLong(1, owner);
        try (ResultSet rs = stmt.executeQuery()) {
          return rs.next() ? rs.getLong(1) : 0L;
        }
      }
    }
  }

  private static void cleanupDir(Path dir) {
    try (var walk = Files.walk(dir)) {
      walk.sorted((a, b) -> b.compareTo(a))
          .forEach(
              path -> {
                try {
                  Files.deleteIfExists(path);
                } catch (Exception ignored) {
                  // Best-effort temp dir cleanup after test completion.
                }
              });
    } catch (Exception ignored) {
      // Best-effort temp dir cleanup after test completion.
    }
  }
}
