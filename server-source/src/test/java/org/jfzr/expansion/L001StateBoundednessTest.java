// 【模块职责】验证 L001 三大状态表有界 LRU-TTL、调试锁存分层溢出保护、防洗白驱逐与 1 字节伪造哈希拦截。
// 【上游入口与下游输出】独立 main 入口回归测试，覆盖 DebuggerLatchAndReplayGuard、PacketDriftCrossValidator、SecurityEnforcementCoordinator 与 TelemetryFloodGuard。
// 【线程模型与不变量】确定性本地执行，临时 SQLite 在 finally 中彻底清理，不触碰仓库既有数据文件。
// 【安全修改指南（供人类与轻量 AI 阅读）】修改 BoundedLruTtlMap 或 L001 任意状态表容量/TTL 后必须运行本测试。

package org.jfzr.expansion;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Arrays;
import org.jfzr.data.Database;
import org.jfzr.expansion.l001.DebuggerLatchAndReplayGuard;
import org.jfzr.expansion.l001.PacketDriftCrossValidator;
import org.jfzr.expansion.l001.SecurityEnforcementCoordinator;
import org.jfzr.expansion.l001.TelemetryFloodGuard;
import org.jfzr.expansion.l001.TelemetryFloodGuard.GuardVerdict;
import org.jfzr.fairplay.Signal;
import org.jfzr.session.Session;
import org.jfzr.session.SessionManager;
import org.jfzr.session.Stage;

public final class L001StateBoundednessTest {
  private static final int OPCODE_CHECK_RESOURCE_HASH = 0x35DF;
  private static final int OPCODE_CHECK_DLL_HASH = 0xA14C;

  private L001StateBoundednessTest() {}

  public static void main(String[] args) throws Exception {
    verifyDebuggerLatchBoundedAndLinear();
    verifyDebuggerActiveStatesBoundedAndTtl();
    verifyPacketDriftBoundedTtlAndClear();
    verifyCoordinatorPreLoginBoundedAndClear();
    verifyTelemetryHashLengthAndAntiLaundering();
    verifyTelemetryCrossConnectionDimensionCap();
    System.out.println("L001StateBoundednessTest: ALL BOUNDEDNESS & RED-TEAM CHECKS PASSED");
  }

  private static void verifyDebuggerLatchBoundedAndLinear() {
    DebuggerLatchAndReplayGuard guard = new DebuggerLatchAndReplayGuard();
    long now = 10_000_000L;
    int totalInjected = 20_000;
    long startNs = System.nanoTime();
    for (int i = 0; i < totalInjected; i++) {
      String id = "acct:latch-flood-" + i;
      var verdict = guard.recordDebuggerReport(id, 0x01, 1L, now + i);
      assertTrue(verdict.debuggerLatched(), "latched verdict must be true for " + id);
      assertTrue(verdict.forceDisconnect(), "latched verdict must force disconnect for " + id);
    }
    long elapsedMs = (System.nanoTime() - startNs) / 1_000_000L;
    assertTrue(
        guard.activeIdentityCount() <= DebuggerLatchAndReplayGuard.MAX_IDENTITIES,
        "activeIdentityCount must be <= 16384, got " + guard.activeIdentityCount());
    assertEquals(0, guard.activeIdentityCount(), "latched entries must reclaim active state");
    assertTrue(
        guard.latchedIdentityCount() <= DebuggerLatchAndReplayGuard.MAX_LATCHED_IDENTITIES,
        "latchedIdentityCount must be <= 16384, got " + guard.latchedIdentityCount());
    assertEquals(
        totalInjected - DebuggerLatchAndReplayGuard.MAX_LATCHED_IDENTITIES,
        guard.latchedOverflowEvictionCount(),
        "overflow eviction count must match excess latched entries");
    assertTrue(
        elapsedMs < 5_000L,
        "20,000 latch inserts must stay linear O(1) (<5000ms), got " + elapsedMs + "ms");

    String latestId = "acct:latch-flood-" + (totalInjected - 1);
    assertTrue(guard.isDebuggerLatched(latestId), "latest latched identity must remain latched");
    var followup =
        guard.inspectTelemetry(
            latestId,
            OPCODE_CHECK_DLL_HASH,
            2L,
            "clean-payload".getBytes(StandardCharsets.UTF_8),
            now + totalInjected + 10L);
    assertTrue(followup.debuggerLatched(), "latest latched identity keeps debuggerLatched=true");
    assertTrue(followup.forceDisconnect(), "latest latched identity keeps forceDisconnect=true");
    System.out.println("PASS verifyDebuggerLatchBoundedAndLinear (" + elapsedMs + "ms)");
  }

  private static void verifyDebuggerActiveStatesBoundedAndTtl() {
    DebuggerLatchAndReplayGuard guard = new DebuggerLatchAndReplayGuard();
    long now = 20_000_000L;
    byte[] payload = "normal-telemetry".getBytes(StandardCharsets.UTF_8);
    for (int i = 0; i < 20_000; i++) {
      var v = guard.inspectTelemetry("acct:active-" + i, OPCODE_CHECK_RESOURCE_HASH, 1L, payload, now + i);
      assertTrue(!v.replayed() && !v.debuggerLatched(), "fresh active telemetry accepted");
    }
    assertTrue(
        guard.activeIdentityCount() <= DebuggerLatchAndReplayGuard.MAX_IDENTITIES,
        "activeStates bounded at 16384, got " + guard.activeIdentityCount());

    long afterTtl = now + 20_000L + DebuggerLatchAndReplayGuard.DEFAULT_ACTIVE_IDLE_TTL_MS + 1_000L;
    guard.inspectTelemetry("acct:after-ttl", OPCODE_CHECK_RESOURCE_HASH, 1L, payload, afterTtl);
    assertEquals(1, guard.activeIdentityCount(), "expired active identities reclaimed after idle TTL");
    System.out.println("PASS verifyDebuggerActiveStatesBoundedAndTtl");
  }

  private static void verifyPacketDriftBoundedTtlAndClear() {
    PacketDriftCrossValidator validator = new PacketDriftCrossValidator();
    long baseMs = 30_000_000L;
    for (int i = 0; i < 20_000; i++) {
      Session session = new Session("drift-sess-" + i, null, Stage.GATEWAY);
      long now = Math.max(baseMs + i, session.connectedAt().toEpochMilli() + 10_000L);
      Signal sig = validator.onPacketSendStatistics(session, now, 10L, 1_000L);
      assertTrue(sig == Signal.OK, "baseline drift sample should be OK");
    }
    assertTrue(
        validator.trackedSessionCount() <= PacketDriftCrossValidator.DEFAULT_MAX_SESSIONS,
        "drift trackedSessionCount must be <= 16384, got " + validator.trackedSessionCount());

    int beforeClear = validator.trackedSessionCount();
    validator.clearSession("drift-sess-19999");
    assertEquals(beforeClear - 1, validator.trackedSessionCount(), "clearSession removes entry");

    long afterIdleTtl =
        System.currentTimeMillis() + PacketDriftCrossValidator.DEFAULT_IDLE_TTL_MS + 60_000L;
    int evicted = validator.evictExpired(afterIdleTtl);
    assertTrue(evicted > 0, "idle drift sessions must be evicted after TTL");
    assertEquals(0, validator.trackedSessionCount(), "all expired drift sessions reclaimed");
    System.out.println("PASS verifyPacketDriftBoundedTtlAndClear");
  }

  private static void verifyCoordinatorPreLoginBoundedAndClear() throws Exception {
    Path tempDir = Files.createTempDirectory("l001-bounded-coord-");
    Path dbPath = tempDir.resolve("coord.db");
    SessionManager sessions = new SessionManager();
    try (Database db = new Database(dbPath.toString());
        SecurityEnforcementCoordinator coordinator =
            new SecurityEnforcementCoordinator(db, sessions)) {
      for (int i = 0; i < 12_000; i++) {
        Session preLogin = new Session("prelogin-sess-" + i, null, Stage.GATEWAY);
        coordinator.recordAndEnforce(preLogin, Signal.OK, false);
      }
      assertTrue(
          coordinator.trackedPreLoginSessionCount()
              <= SecurityEnforcementCoordinator.PRE_LOGIN_MAX_ENTRIES,
          "sessionPreLoginKeys must be <= 10000, got " + coordinator.trackedPreLoginSessionCount());
      assertTrue(
          coordinator.trackedPreLoginBucketCount()
              <= SecurityEnforcementCoordinator.PRE_LOGIN_MAX_ENTRIES,
          "preLoginBuckets must be <= 10000, got " + coordinator.trackedPreLoginBucketCount());

      int beforeClear = coordinator.trackedPreLoginSessionCount();
      coordinator.clearSession("prelogin-sess-11999");
      assertEquals(
          beforeClear - 1,
          coordinator.trackedPreLoginSessionCount(),
          "clearSession immediately removes pre-login session mapping");
    } finally {
      Files.deleteIfExists(dbPath);
      Files.deleteIfExists(tempDir);
    }
    System.out.println("PASS verifyCoordinatorPreLoginBoundedAndClear");
  }

  private static void verifyTelemetryHashLengthAndAntiLaundering() {
    assertTrue(TelemetryFloodGuard.isSpoofedHash(null), "null hash must be spoofed");
    assertTrue(TelemetryFloodGuard.isSpoofedHash(new byte[0]), "empty hash must be spoofed");
    assertTrue(
        TelemetryFloodGuard.isSpoofedHash(new byte[] {0x01}),
        "1-byte non-zero hash {0x01} must be rejected as spoofed");
    assertTrue(
        TelemetryFloodGuard.isSpoofedHash(new byte[16]),
        "all-zero 16-byte MD5 must be rejected as spoofed");
    assertTrue(
        TelemetryFloodGuard.isSpoofedHash(new byte[32]),
        "all-zero 32-byte SHA-256 must be rejected as spoofed");
    assertTrue(
        TelemetryFloodGuard.isSpoofedHash(filled(15, (byte) 0x5A)),
        "15-byte hash must be rejected as spoofed");
    assertTrue(
        TelemetryFloodGuard.isSpoofedHash(filled(17, (byte) 0x5A)),
        "17-byte hash must be rejected as spoofed");
    assertTrue(
        TelemetryFloodGuard.isSpoofedHash(filled(31, (byte) 0x5A)),
        "31-byte hash must be rejected as spoofed");
    assertTrue(
        TelemetryFloodGuard.isSpoofedHash(filled(33, (byte) 0x5A)),
        "33-byte hash must be rejected as spoofed");

    byte[] validMd5 = filled(16, (byte) 0x42);
    byte[] validSha256 = filled(32, (byte) 0x7F);
    assertTrue(!TelemetryFloodGuard.isSpoofedHash(validMd5), "valid 16-byte MD5 accepted");
    assertTrue(!TelemetryFloodGuard.isSpoofedHash(validSha256), "valid 32-byte SHA-256 accepted");

    TelemetryFloodGuard guard = new TelemetryFloodGuard();
    long now = 40_000_000L;
    String cheater = "sess-cheater";
    for (int i = 0; i < TelemetryFloodGuard.DEFAULT_MAX_WRITES_PER_WINDOW + 1; i++) {
      GuardVerdict v =
          guard.evaluate(cheater, OPCODE_CHECK_RESOURCE_HASH, "Data/Cheat_" + i + ".pak", validMd5, now + i);
      if (i < TelemetryFloodGuard.DEFAULT_MAX_WRITES_PER_WINDOW) {
        assertTrue(v.shouldPersist(), "initial writes within bucket should persist");
      } else {
        assertTrue(v.suppressed() && !v.shouldPersist(), "cheater must enter suppressed state");
      }
    }
    assertEquals(1, guard.suppressedSessionCount(), "cheater promoted to suppressed tier");

    for (int i = 0; i < TelemetryFloodGuard.MAX_SESSIONS; i++) {
      GuardVerdict v =
          guard.evaluate(
              "sess-short-" + i,
              OPCODE_CHECK_RESOURCE_HASH,
              "Data/Normal.pak",
              validMd5,
              now + 100L + (i % 1000));
      assertTrue(v.shouldPersist(), "fresh normal session first write persists");
    }
    assertTrue(
        guard.trackedSessionCount() <= TelemetryFloodGuard.MAX_SESSIONS,
        "trackedSessionCount must be <= 16384, got " + guard.trackedSessionCount());

    GuardVerdict afterFlood =
        guard.evaluate(
            cheater, OPCODE_CHECK_RESOURCE_HASH, "Data/Cheat_PostFlood.pak", validMd5, now + 2_000L);
    assertTrue(
        afterFlood.suppressed() && !afterFlood.shouldPersist(),
        "cheater session must remain rate-limited and not laundered by short-connection flood");
    System.out.println("PASS verifyTelemetryHashLengthAndAntiLaundering");
  }

  private static void verifyTelemetryCrossConnectionDimensionCap() {
    TelemetryFloodGuard guard = new TelemetryFloodGuard();
    byte[] validSha256 = filled(32, (byte) 0x33);
    long now = 50_000_000L;
    int persisted = 0;
    for (int i = 0; i < 50; i++) {
      GuardVerdict v =
          guard.evaluate(
              "short-conn-" + i,
              "ip:203.0.113.77",
              OPCODE_CHECK_DLL_HASH,
              "C:\\Game\\mod_" + i + ".dll",
              validSha256,
              now + i * 10L);
      if (v.shouldPersist()) {
        persisted++;
      }
    }
    assertEquals(
        TelemetryFloodGuard.DEFAULT_MAX_DIMENSION_WRITES_PER_WINDOW,
        persisted,
        "cross-connection dimension bucket must cap writes across distinct short sessions");
    System.out.println("PASS verifyTelemetryCrossConnectionDimensionCap");
  }

  private static byte[] filled(int len, byte value) {
    byte[] bytes = new byte[len];
    Arrays.fill(bytes, value);
    return bytes;
  }

  private static void assertTrue(boolean cond, String msg) {
    if (!cond) {
      throw new AssertionError(msg);
    }
  }

  private static void assertEquals(long expected, long actual, String msg) {
    if (expected != actual) {
      throw new AssertionError(msg + ": expected " + expected + ", got " + actual);
    }
  }
}
