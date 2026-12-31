// 【模块职责】端到端集成验证 L001 统一流水线：单一 16 列审计表、全零/自报哈希拦截、调试器锁存、发包漂移、热路径零写库与红线隔离。
// 【上游入口与下游输出】独立 main 入口在临时 SQLite 库运行，验证 SecurityTelemetryRouter 与全部 6 个核心防御组件协同工作。
// 【线程模型与不变量】确定性时间戳执行并在 finally 清理所有 Database、Pipeline、Channel 与临时目录。
// 【安全修改指南（供人类与轻量 AI 阅读）】改动 org.jfzr.expansion.l001 任意编排逻辑后必须保持本测试 100% 通过。

package org.jfzr.expansion;

import io.netty.channel.embedded.EmbeddedChannel;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.ResultSet;
import java.sql.Statement;
import java.util.Comparator;
import org.jfzr.data.Database;
import org.jfzr.expansion.l001.DebuggerLatchAndReplayGuard;
import org.jfzr.expansion.l001.PacketDriftCrossValidator;
import org.jfzr.expansion.l001.SecurityEnforcementCoordinator;
import org.jfzr.expansion.l001.SecurityHashWhitelist;
import org.jfzr.expansion.l001.SecurityHashWhitelist.UnknownDllPolicy;
import org.jfzr.expansion.l001.SecurityTelemetryAuditStore;
import org.jfzr.expansion.l001.SecurityTelemetryCodec;
import org.jfzr.expansion.l001.SecurityTelemetryCodec.BeingDebuggedReport;
import org.jfzr.expansion.l001.SecurityTelemetryCodec.DiscardedPacketsReport;
import org.jfzr.expansion.l001.SecurityTelemetryCodec.DllHashReport;
import org.jfzr.expansion.l001.SecurityTelemetryCodec.PacketSendStatsReport;
import org.jfzr.expansion.l001.SecurityTelemetryCodec.ResourceHashReport;
import org.jfzr.expansion.l001.SecurityTelemetryOpcodes;
import org.jfzr.expansion.l001.SecurityTelemetryPipeline;
import org.jfzr.expansion.l001.SecurityTelemetryRouter;
import org.jfzr.expansion.l001.SecurityTelemetryRouter.DispatchOutcome;
import org.jfzr.expansion.l001.TelemetryFloodGuard;
import org.jfzr.expansion.l001.TelemetryFloodGuard.GuardVerdict;
import org.jfzr.fairplay.FairPlayBanStore;
import org.jfzr.fairplay.FairPlayEnforcementEngine;
import org.jfzr.fairplay.FairPlayEnforcementEngine.Grade;
import org.jfzr.fairplay.Signal;
import org.jfzr.protocol.Packet;
import org.jfzr.session.Session;
import org.jfzr.session.SessionManager;
import org.jfzr.session.Stage;

/** End-to-end integration test verifying unified L001 telemetry pipeline and single 16-col audit table. */
public final class L001PipelineIntegrationTest {
  private static final String VALID_SHA256 =
      "0123456789abcdef0123456789abcdef0123456789abcdef0123456789abcdef";
  private static final String FORGED_SHA256 =
      "fedcba9876543210fedcba9876543210fedcba9876543210fedcba9876543210";
  private static final String ZERO_MD5 = "0".repeat(32);
  private static final String ZERO_SHA256 = "0".repeat(64);
  private static final int[] DEV_ENV_OPCODES = {0x0019, 0x764E, 0xA528};

  private static int assertions;

  private L001PipelineIntegrationTest() {}

  public static void main(String[] args) throws Exception {
    Path tempDir = Files.createTempDirectory("l001-pipeline-e2e-");
    try {
      verifySingleDb16ColumnSchemaCoexistence(tempDir);
      verifyAllZeroAndSelfReportedHashBypassBlocked(tempDir);
      verifyDebuggerLatchStickyAcrossValidTelemetry(tempDir);
      verifyPacketDriftCrossValidationLinkage(tempDir);
      verifyHotPathZeroSyncWriteAndFloodQuota(tempDir);
      verifyRedlineOpcodesStrictlyIgnored(tempDir);
      System.out.println("L001PipelineIntegrationTest PASS (" + assertions + " assertions)");
    } finally {
      deleteRecursively(tempDir);
    }
  }

  /** 验收 1：单库混合调用 SecurityTelemetryRouter 与 TelemetryFloodGuard，恒为 16 列且零 SQLException。 */
  private static void verifySingleDb16ColumnSchemaCoexistence(Path tempDir) throws Exception {
    Path dbPath = tempDir.resolve("single-db.db");
    try (Database db = new Database(dbPath.toString())) {
      SessionManager sessions = new SessionManager();
      Session session = makeSession(sessions, "single_db_user", 101L, 1001);

      // 先通过 TelemetryFloodGuard 路径建表并写入 1 条
      TelemetryFloodGuard floodGuard = new TelemetryFloodGuard();
      try (Connection conn = db.open()) {
        FairPlayEnforcementEngine.createJournal(conn);
        TelemetryFloodGuard.ensureAuditSchema(conn);
        check(countAuditColumns(conn) == 16, "TelemetryFloodGuard creates 16-column audit table");

        GuardVerdict verdict =
            floodGuard.evaluate(
                session.id(),
                SecurityTelemetryOpcodes.OP_CHECK_RESOURCE_HASH,
                "Data/Stage.pak",
                new byte[16],
                1_700_000_000_000L);
        FairPlayEnforcementEngine engine =
            new FairPlayEnforcementEngine(FairPlayEnforcementEngine.Policy.standard());
        floodGuard.recordIfPermitted(
            conn,
            engine,
            1001L,
            session.id(),
            SecurityTelemetryOpcodes.OP_CHECK_RESOURCE_HASH,
            verdict,
            1_700_000_000_000L);
      }

      // 再在同一 Database 上通过 SecurityTelemetryRouter 写入异常审计行，验证零 SQLException
      Packet badDll =
          SecurityTelemetryCodec.encode(
              new DllHashReport("Injected.dll", ZERO_SHA256, ZERO_SHA256, 2048L, 0));
      DispatchOutcome out =
          SecurityTelemetryRouter.dispatchDetailed(
              db, sessions, session, badDll, 1_700_000_001_000L, true);
      check(out.handled() && out.decodeOk(), "router handled bad DLL on same DB");
      check(out.auditRowId() > 0L, "router persisted audit row on same DB without SQLException");

      try (Connection conn = db.open()) {
        check(countAuditColumns(conn) == 16, "audit table remains 16 columns after mixed writes");
      }
      check(SecurityTelemetryAuditStore.count(db) == 2L, "both floodGuard and router rows persisted");
      SecurityTelemetryRouter.clearPipeline(db);
    }
  }

  /** 验收 2：全零 32/64 位哈希及 reportedHash==expectedHash 但不在白名单的伪造报文均被拦截并处置。 */
  private static void verifyAllZeroAndSelfReportedHashBypassBlocked(Path tempDir) throws Exception {
    Path dbPath = tempDir.resolve("whitelist-bypass.db");
    SecurityHashWhitelist whitelist =
        SecurityHashWhitelist.builder()
            .unknownDllPolicy(UnknownDllPolicy.QUARANTINE)
            .addResourceHash("Data/Table/SkillInfo.xml", VALID_SHA256)
            .addDllHash("GameCore.dll", VALID_SHA256)
            .build();

    try (Database db = new Database(dbPath.toString())) {
      SessionManager sessions = new SessionManager();
      try (SecurityTelemetryPipeline pipeline =
          SecurityTelemetryPipeline.builder(db, sessions).whitelist(whitelist).build()) {
        long t = 1_700_010_000_000L;

        // 2a. 全零 32 位 MD5（即使 reported==expected）
        Session s1 = makeSession(sessions, "zero_md5_e2e", 201L, 2001);
        DispatchOutcome o1 =
            SecurityTelemetryRouter.dispatchDetailed(
                pipeline,
                db,
                sessions,
                s1,
                SecurityTelemetryCodec.encode(
                    new ResourceHashReport("Data/Table/SkillInfo.xml", ZERO_MD5, ZERO_MD5, 100L, 0)),
                t,
                true);
        check(!o1.signal().allowedEvent(), "all-zero 32-char hex rejected");
        check(o1.banId() > 0L && s1.isRevoked(), "all-zero 32-char triggers coordinator ban & kick");

        // 2b. 全零 64 位 SHA-256（即使 reported==expected）
        Session s2 = makeSession(sessions, "zero_sha256_e2e", 202L, 2002);
        DispatchOutcome o2 =
            SecurityTelemetryRouter.dispatchDetailed(
                pipeline,
                db,
                sessions,
                s2,
                SecurityTelemetryCodec.encode(
                    new DllHashReport("GameCore.dll", ZERO_SHA256, ZERO_SHA256, 200L, 0)),
                t + 100L,
                true);
        check(!o2.signal().allowedEvent(), "all-zero 64-char hex rejected");
        check(o2.banId() > 0L && s2.isRevoked(), "all-zero 64-char triggers coordinator ban & kick");

        // 2c. 自报 reportedHash == expectedHash，但不在服务端资源白名单内 -> AUTO_SUSPEND
        Session s3 = makeSession(sessions, "forged_res_e2e", 203L, 2003);
        DispatchOutcome o3 =
            SecurityTelemetryRouter.dispatchDetailed(
                pipeline,
                db,
                sessions,
                s3,
                SecurityTelemetryCodec.encode(
                    new ResourceHashReport(
                        "Data/Table/SkillInfo.xml", FORGED_SHA256, FORGED_SHA256, 100L, 0)),
                t + 200L,
                true);
        check(!o3.signal().allowedEvent() && o3.signal().hard(), "forged resource hash hard rejected");
        check(o3.decision().grade() == Grade.AUTO_SUSPEND, "forged resource hits AUTO_SUSPEND");
        check(o3.banId() > 0L && s3.isRevoked(), "forged resource banned and kicked");

        // 2d. 自报 reportedHash == expectedHash，未知 DLL 不在服务端白名单内 -> QUARANTINE
        Session s4 = makeSession(sessions, "forged_dll_e2e", 204L, 2004);
        DispatchOutcome o4 =
            SecurityTelemetryRouter.dispatchDetailed(
                pipeline,
                db,
                sessions,
                s4,
                SecurityTelemetryCodec.encode(
                    new DllHashReport("C:\\Temp\\cheat.dll", FORGED_SHA256, FORGED_SHA256, 200L, 0)),
                t + 300L,
                true);
        check(!o4.signal().allowedEvent(), "unknown DLL rejected despite reported==expected");
        check(o4.decision().grade() == Grade.QUARANTINE, "unknown DLL hits QUARANTINE");
        check(o4.banId() > 0L && s4.isRevoked(), "unknown DLL banned and kicked");
        check(
            FairPlayBanStore.activeBan(db, "forged_res_e2e", 2003L, "") != null,
            "forged resource ban persisted in FairPlayBanStore");
      }
    }
  }

  /** 验收 3：非零 0xDCE6 锁存后，连续发送合法 0x35DF/0xA14C 不得稀释锁存与硬阻断决策。 */
  private static void verifyDebuggerLatchStickyAcrossValidTelemetry(Path tempDir) throws Exception {
    Path dbPath = tempDir.resolve("debugger-latch.db");
    try (Database db = new Database(dbPath.toString())) {
      SessionManager sessions = new SessionManager();
      DebuggerLatchAndReplayGuard debuggerGuard = new DebuggerLatchAndReplayGuard();
      try (SecurityTelemetryPipeline pipeline =
          SecurityTelemetryPipeline.builder(db, sessions)
              .debuggerGuard(debuggerGuard)
              .build()) {
        Session suspect = makeSession(sessions, "latched_cheater", 301L, 3001);
        long t = 1_700_020_000_000L;

        DispatchOutcome dbg =
            SecurityTelemetryRouter.dispatchDetailed(
                pipeline,
                db,
                sessions,
                suspect,
                SecurityTelemetryCodec.encode(new BeingDebuggedReport(0x01, 1, 5000L, "x64dbg")),
                t,
                true);
        check(dbg.signal().hard() && dbg.decision().grade() == Grade.AUTO_SUSPEND, "0xDCE6 latches");
        check(debuggerGuard.isDebuggerLatched("latched_cheater"), "debuggerGuard latched identity");

        // 连续发送合法 0x35DF 与 0xA14C 试图洗白
        for (int i = 0; i < 5; i++) {
          Packet cleanRes =
              SecurityTelemetryCodec.encode(
                  new ResourceHashReport("Data/Base_" + i + ".pak", VALID_SHA256, VALID_SHA256, 64L, 0));
          DispatchOutcome resOut =
              SecurityTelemetryRouter.dispatchDetailed(
                  pipeline, db, sessions, suspect, cleanRes, t + (i + 1) * 1000L, true);
          check(resOut.signal().hard(), "clean 0x35DF after latch keeps hard=true");
          check(resOut.decision().grade() == Grade.AUTO_SUSPEND, "0x35DF cannot dilute AUTO_SUSPEND");

          Packet cleanDll =
              SecurityTelemetryCodec.encode(
                  new DllHashReport("Legit_" + i + ".dll", VALID_SHA256, VALID_SHA256, 128L, 0));
          DispatchOutcome dllOut =
              SecurityTelemetryRouter.dispatchDetailed(
                  pipeline, db, sessions, suspect, cleanDll, t + (i + 1) * 1000L + 500L, true);
          check(dllOut.signal().hard(), "clean 0xA14C after latch keeps hard=true");
          check(dllOut.decision().grade() == Grade.AUTO_SUSPEND, "0xA14C cannot dilute AUTO_SUSPEND");
        }
        check(debuggerGuard.isDebuggerLatched("latched_cheater"), "latch remains irreversible");
      }
    }
  }

  /** 验收 4：0x38F0/0xD9D9 联动 PacketDriftCrossValidator 产出 CLOCK / RATE / SEQUENCE 信号。 */
  private static void verifyPacketDriftCrossValidationLinkage(Path tempDir) throws Exception {
    Path dbPath = tempDir.resolve("drift-linkage.db");
    try (Database db = new Database(dbPath.toString())) {
      SessionManager sessions = new SessionManager();
      PacketDriftCrossValidator driftValidator = new PacketDriftCrossValidator();
      try (SecurityTelemetryPipeline pipeline =
          SecurityTelemetryPipeline.builder(db, sessions)
              .driftValidator(driftValidator)
              .build()) {
        Session s = makeSession(sessions, "drift_e2e_user", 401L, 4001);
        long baseMs = s.connectedAt().toEpochMilli() + 10_000L;

        // 建立基线
        simulateRx(s, 20, 64);
        DispatchOutcome baseline =
            SecurityTelemetryRouter.dispatchDetailed(
                pipeline,
                db,
                sessions,
                s,
                SecurityTelemetryCodec.encode(new PacketSendStatsReport(5_000L, 20L, 1280L, 10L, 0)),
                baseMs,
                false);
        check(baseline.signal().allowedEvent(), "baseline 0x38F0 returns Signal.OK");

        // 变速齿轮：服务端实收 220 帧，客户端仅上报增量 50 帧 -> CLOCK
        simulateRx(s, 220, 64);
        DispatchOutcome speedhack =
            SecurityTelemetryRouter.dispatchDetailed(
                pipeline,
                db,
                sessions,
                s,
                SecurityTelemetryCodec.encode(new PacketSendStatsReport(10_000L, 70L, 4480L, 20L, 0)),
                baseMs + 10_000L,
                false);
        check(speedhack.signal().kind() == Signal.Kind.CLOCK, "speedhack triggers Signal.Kind.CLOCK");

        // 封包拦截：客户端上报增量 100 帧，服务端仅实收 30 帧 -> RATE
        simulateRx(s, 30, 64);
        DispatchOutcome intercept =
            SecurityTelemetryRouter.dispatchDetailed(
                pipeline,
                db,
                sessions,
                s,
                SecurityTelemetryCodec.encode(new PacketSendStatsReport(10_000L, 170L, 8000L, 20L, 0)),
                baseMs + 20_000L,
                false);
        check(intercept.signal().kind() == Signal.Kind.RATE, "packet intercept triggers Signal.Kind.RATE");

        // 计数倒退：客户端累计计数从 170 回退至 100 -> SEQUENCE
        simulateRx(s, 10, 64);
        DispatchOutcome rollback =
            SecurityTelemetryRouter.dispatchDetailed(
                pipeline,
                db,
                sessions,
                s,
                SecurityTelemetryCodec.encode(new PacketSendStatsReport(5_000L, 100L, 5000L, 15L, 0)),
                baseMs + 30_000L,
                false);
        check(rollback.signal().kind() == Signal.Kind.SEQUENCE, "counter rollback triggers SEQUENCE");

        // 0xD9D9 高丢包率 -> RATE (weight 45)
        Session discardSession = makeSession(sessions, "discard_e2e_user", 402L, 4002);
        long discardMs = discardSession.connectedAt().toEpochMilli() + 10_000L;
        simulateRx(discardSession, 30, 64);
        DispatchOutcome discardOut =
            SecurityTelemetryRouter.dispatchDetailed(
                pipeline,
                db,
                sessions,
                discardSession,
                SecurityTelemetryCodec.encode(new DiscardedPacketsReport(5_000L, 25L, 0x1001, 1)),
                discardMs,
                false);
        check(
            discardOut.signal().kind() == Signal.Kind.RATE
                || discardOut.signal().kind() == Signal.Kind.SEQUENCE,
            "0xD9D9 high discard produces RATE/SEQUENCE signal");

        pipeline.clearSession(s);
        check(driftValidator.snapshot(s.id()).isEmpty(), "clearSession removes drift baseline");
      }
    }
  }

  /** 验收 5：连续 100 条合法遥测零同步写库；异常洪泛受 TelemetryFloodGuard 配额约束写入 16 列审计表。 */
  private static void verifyHotPathZeroSyncWriteAndFloodQuota(Path tempDir) throws Exception {
    Path dbPath = tempDir.resolve("hotpath-zero-write.db");
    SecurityHashWhitelist whitelist =
        SecurityHashWhitelist.builder()
            .addResourceHash("Data/Base.pak", VALID_SHA256)
            .addDllHash("GameCore.dll", VALID_SHA256)
            .build();

    try (Database db = new Database(dbPath.toString())) {
      SessionManager sessions = new SessionManager();
      TelemetryFloodGuard floodGuard = new TelemetryFloodGuard();
      try (SecurityTelemetryPipeline pipeline =
          SecurityTelemetryPipeline.builder(db, sessions)
              .whitelist(whitelist)
              .floodGuard(floodGuard)
              .build()) {
        Session cleanSession = makeSession(sessions, "clean_hotpath_user", 501L, 5001);
        long baseMs = cleanSession.connectedAt().toEpochMilli() + 10_000L;

        for (int i = 0; i < 100; i++) {
          Packet pkt =
              (i % 2 == 0)
                  ? SecurityTelemetryCodec.encode(
                      new ResourceHashReport("Data/Base.pak", VALID_SHA256, VALID_SHA256, 1024L, 0))
                  : SecurityTelemetryCodec.encode(
                      new DllHashReport("GameCore.dll", VALID_SHA256, VALID_SHA256, 2048L, 0));
          DispatchOutcome out =
              SecurityTelemetryRouter.dispatchDetailed(
                  pipeline, db, sessions, cleanSession, pkt, baseMs + i * 100L, true);
          check(out.handled() && out.signal().allowedEvent(), "clean hotpath packet #" + i + " OK");
          check(out.auditRowId() == 0L, "clean hotpath packet #" + i + " skips audit write");
        }
        check(
            SecurityTelemetryAuditStore.count(db) == 0L,
            "100 clean telemetry packets produce 0 SQLite audit rows");

        // 异常洪泛：同一会话 10 秒内发送 50 条不同目标的全零哈希报文 -> 最多写入 5 条审计行
        Session floodSession = makeSession(sessions, "flood_e2e_user", 502L, 5002);
        for (int i = 0; i < 50; i++) {
          Packet badPkt =
              SecurityTelemetryCodec.encode(
                  new ResourceHashReport("Data/Fake_" + i + ".pak", ZERO_MD5, ZERO_MD5, 64L, 0));
          SecurityTelemetryRouter.dispatchDetailed(
              pipeline, db, sessions, floodSession, badPkt, baseMs + 50_000L + i * 10L, false);
        }
        long auditCount = SecurityTelemetryAuditStore.count(db);
        check(auditCount > 0L && auditCount <= 5L, "flood audit rows capped at <= 5, got=" + auditCount);
        check(floodGuard.suppressedCount(floodSession.id()) >= 45L, "floodGuard suppressed excess rows");
      }
    }
  }

  /** 验收 6：DevEnvSystem 三条红线协议恒返回 handled==false 且零副作用。 */
  private static void verifyRedlineOpcodesStrictlyIgnored(Path tempDir) throws Exception {
    Path dbPath = tempDir.resolve("redline-negative.db");
    try (Database db = new Database(dbPath.toString())) {
      SessionManager sessions = new SessionManager();
      Session session = makeSession(sessions, "redline_user", 601L, 6001);
      for (int op : DEV_ENV_OPCODES) {
        check(!SecurityTelemetryOpcodes.supports(op), "redline opcode unsupported: " + op);
        DispatchOutcome out =
            SecurityTelemetryRouter.dispatchDetailed(
                db, sessions, session, new Packet(op, new byte[] {1, 2, 3}), 1_700_050_000_000L, true);
        check(!out.handled(), "redline opcode handled==false: " + op);
        check(out.auditRowId() == 0L && out.banId() == 0L, "redline opcode zero side effects");
      }
      check(SecurityTelemetryAuditStore.count(db) == 0L, "redline opcodes write 0 audit rows");
      check(!session.isRevoked(), "redline opcodes do not revoke session");
      SecurityTelemetryRouter.clearPipeline(db);
    }
  }

  private static int countAuditColumns(Connection conn) throws Exception {
    int count = 0;
    try (Statement st = conn.createStatement();
        ResultSet rs = st.executeQuery("PRAGMA table_info(l001_security_telemetry_audit)")) {
      while (rs.next()) {
        count++;
      }
    }
    return count;
  }

  private static void simulateRx(Session session, int frames, int bytesPerFrame) {
    for (int i = 0; i < frames; i++) {
      session.countRxFrame();
      session.countRx(bytesPerFrame);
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

  private static void check(boolean condition, String label) {
    assertions++;
    if (!condition) {
      throw new AssertionError("L001PipelineIntegrationTest assertion failed: " + label);
    }
  }

  private static void deleteRecursively(Path root) {
    if (root == null || !Files.exists(root)) {
      return;
    }
    try (var stream = Files.walk(root)) {
      stream
          .sorted(Comparator.reverseOrder())
          .forEach(
              path -> {
                try {
                  Files.deleteIfExists(path);
                } catch (Exception ignored) {
                  // best-effort temp cleanup
                }
              });
    } catch (Exception ignored) {
      // best-effort temp cleanup
    }
  }
}
