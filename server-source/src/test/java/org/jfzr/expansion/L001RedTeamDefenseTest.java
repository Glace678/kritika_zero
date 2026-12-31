// 【模块职责】验证 L001 三层红队防御：高频全零哈希压制、畸形线协议安全解码与 0xDCE6 不可逆锁存防重放。
// 【上游入口与下游输出】独立运行无资产回归测试，创建临时 SQLite 验证审计行数、哈希链完整性与风控等级。
// 【线程模型与不变量】确定性单线程回放，不修改存量数据库或资产；临时库在 finally 中彻底清理。
// 【安全修改指南（供人类与轻量 AI 阅读）】改动 expansion.l001 任意类后必须运行本测试并保持 100% 通过。

package org.jfzr.expansion;

import java.io.ByteArrayOutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.ResultSet;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.List;
import org.jfzr.expansion.l001.DebuggerLatchAndReplayGuard;
import org.jfzr.expansion.l001.SafeSecurityWireReader;
import org.jfzr.expansion.l001.SafeSecurityWireReader.DecodeOutcome;
import org.jfzr.expansion.l001.SafeSecurityWireReader.HashBatchPayload;
import org.jfzr.expansion.l001.SafeSecurityWireReader.MalformedReason;
import org.jfzr.expansion.l001.TelemetryFloodGuard;
import org.jfzr.expansion.l001.TelemetryFloodGuard.GuardVerdict;
import org.jfzr.fairplay.FairPlayEnforcementEngine;
import org.jfzr.fairplay.FairPlayEnforcementEngine.Decision;
import org.jfzr.fairplay.FairPlayEnforcementEngine.Grade;
import org.jfzr.fairplay.Signal;

public final class L001RedTeamDefenseTest {
  private static final int OPCODE_CHECK_RESOURCE_HASH = 0x35DF;
  private static final int OPCODE_CHECK_DLL_HASH = 0xA14C;

  private L001RedTeamDefenseTest() {}

  public static void main(String[] args) throws Exception {
    verifyScenario1FloodAndZeroHashSpoofing();
    verifyScenario2MalformedWireInputs();
    verifyScenario2ValidDecodeAndCustomUncCap();
    verifyScenario3DebuggerLatchAndReplayDefense();
    verifyScenario3NonLatchedReplayAndCapacity64();
    System.out.println("L001RedTeamDefenseTest: ALL RED-TEAM CHECKS PASSED");
  }

  private static void verifyScenario1FloodAndZeroHashSpoofing() throws Exception {
    Path tmpDb = Files.createTempFile("l001-flood-", ".db");
    try (Connection conn = DriverManager.getConnection("jdbc:sqlite:" + tmpDb.toAbsolutePath())) {
      FairPlayEnforcementEngine.createJournal(conn);
      TelemetryFloodGuard.ensureAuditSchema(conn);
      assertEquals(
          16L,
          countTableColumns(conn, "l001_security_telemetry_audit"),
          "unified audit table must have 16 columns");

      TelemetryFloodGuard guard = new TelemetryFloodGuard();
      FairPlayEnforcementEngine engine =
          new FairPlayEnforcementEngine(FairPlayEnforcementEngine.Policy.standard());

      runIdenticalZeroHashFlood(conn, guard, engine);
      runVaryingTargetZeroHashFlood(conn, guard, engine);

      int auditRows = countRows(conn, "l001_security_telemetry_audit");
      int evidenceRows = countRows(conn, "p9_fairplay_evidence");
      assertTrue(auditRows <= 5, "audit table rows must be <= 5, got " + auditRows);
      assertTrue(evidenceRows <= 5, "evidence table rows must be <= 5, got " + evidenceRows);
      assertTrue(
          FairPlayEnforcementEngine.verifyJournal(conn), "p9_fairplay_evidence hash chain valid");
    } finally {
      Files.deleteIfExists(tmpDb);
    }
  }

  private static void runIdenticalZeroHashFlood(
      Connection conn, TelemetryFloodGuard guard, FairPlayEnforcementEngine engine)
      throws Exception {
    byte[] zero16 = new byte[16];
    long baseNow = 1_000_000L;
    for (int i = 0; i < 500; i++) {
      long now = baseNow + i * 5L;
      GuardVerdict v =
          guard.evaluate("sess-flood-1", OPCODE_CHECK_RESOURCE_HASH, "Data/Stage.pak", zero16, now);
      assertTrue(v.spoofedHash(), "zero16 must be classified as spoofed hash");
      if (i == 0) {
        assertTrue(v.shouldPersist(), "first spoofed packet must persist");
        assertEquals(85, v.signal().weight(), "spoofed hash weight must be 85");
        Decision d =
            guard.recordIfPermitted(
                conn, engine, 1001L, "sess-flood-1", OPCODE_CHECK_RESOURCE_HASH, v, now);
        assertTrue(d != null && d.score() >= 85.0, "first spoof must score >= 85");
        assertTrue(d.grade() == Grade.QUARANTINE, "first spoof must trigger QUARANTINE");
      } else {
        assertTrue(!v.shouldPersist(), "duplicate flood packet must be suppressed");
        assertTrue(v.suppressed(), "suppressed flag must be true");
        Decision d =
            guard.recordIfPermitted(
                conn, engine, 1001L, "sess-flood-1", OPCODE_CHECK_RESOURCE_HASH, v, now);
        assertTrue(d == null, "suppressed packet must not score or journal");
      }
    }
    assertEquals(499L, guard.suppressedCount("sess-flood-1"), "identical flood suppressed count");
  }

  private static void runVaryingTargetZeroHashFlood(
      Connection conn, TelemetryFloodGuard guard, FairPlayEnforcementEngine engine)
      throws Exception {
    byte[] zero32 = new byte[32];
    byte[] emptyHash = new byte[0];
    long baseNow = 1_003_000L;
    int persisted = 0;
    for (int i = 0; i < 500; i++) {
      long now = baseNow + i * 5L;
      byte[] payloadHash = (i % 2 == 0) ? zero32 : emptyHash;
      String target = "C:\\Game\\mod_" + i + ".dll";
      GuardVerdict v =
          guard.evaluate("sess-flood-1", OPCODE_CHECK_RESOURCE_HASH, target, payloadHash, now);
      assertTrue(v.spoofedHash(), "zero32/empty hash must be spoofed");
      if (v.shouldPersist()) {
        persisted++;
        guard.recordIfPermitted(
            conn, engine, 1001L, "sess-flood-1", OPCODE_CHECK_RESOURCE_HASH, v, now);
      }
    }
    assertTrue(persisted <= 4, "remaining bucket budget in 10s window must be <= 4");
    assertTrue(
        guard.suppressedCount("sess-flood-1") >= 995L,
        "at least 995 of 1000 flood packets suppressed");
  }

  private static void verifyScenario2MalformedWireInputs() {
    SafeSecurityWireReader reader = new SafeSecurityWireReader();
    FairPlayEnforcementEngine engine =
        new FairPlayEnforcementEngine(FairPlayEnforcementEngine.Policy.standard());

    List<DecodeOutcome<?>> outcomes = new ArrayList<>();
    outcomes.add(reader.decodeHashBatch(null));
    outcomes.add(reader.decodeHashBatch(buildBatchHeader(1L, -1)));
    outcomes.add(reader.decodeHashBatch(buildBatchHeader(2L, Integer.MIN_VALUE)));
    outcomes.add(reader.decodeHashBatch(buildBatchHeader(3L, 33)));
    outcomes.add(reader.decodeHashBatch(buildSingleEntryRawPath(4L, 65535, new byte[4])));
    outcomes.add(reader.decodeHashBatch(buildSingleEntryRawPath(5L, 5, new byte[5])));
    outcomes.add(reader.decodeHashBatch(buildSingleEntryRawPath(6L, 0, new byte[0])));
    outcomes.add(
        reader.decodeHashBatch(buildSingleEntryChars(7L, new char[] {'a', 0xD800, 'b'})));
    outcomes.add(
        reader.decodeHashBatch(buildSingleEntryChars(8L, new char[] {'a', 0xDC00, 'b'})));
    outcomes.add(
        reader.decodeHashBatch(buildSingleEntryChars(9L, new char[] {'a', '\0', 'b'})));
    outcomes.add(reader.decodeHashBatch(new byte[] {1, 2, 3}));
    outcomes.add(reader.decodeHashBatch(appendByte(buildValidBatch(10L, "ok.dll", new byte[] {1}), 0x7F)));

    assertReason(outcomes.get(0), MalformedReason.NULL_PAYLOAD);
    assertReason(outcomes.get(1), MalformedReason.NEGATIVE_OR_EXCESS_COUNT);
    assertReason(outcomes.get(2), MalformedReason.NEGATIVE_OR_EXCESS_COUNT);
    assertReason(outcomes.get(3), MalformedReason.NEGATIVE_OR_EXCESS_COUNT);
    assertReason(outcomes.get(4), MalformedReason.INVALID_PATH_LENGTH);
    assertReason(outcomes.get(5), MalformedReason.INVALID_PATH_LENGTH);
    assertReason(outcomes.get(6), MalformedReason.INVALID_PATH_LENGTH);
    assertReason(outcomes.get(7), MalformedReason.LONE_HIGH_SURROGATE);
    assertReason(outcomes.get(8), MalformedReason.LONE_LOW_SURROGATE);
    assertReason(outcomes.get(9), MalformedReason.EMBEDDED_NUL);
    assertReason(outcomes.get(10), MalformedReason.TRUNCATED_STREAM);
    assertReason(outcomes.get(11), MalformedReason.TRAILING_BYTES);

    Decision last = null;
    long now = 2_000_000L;
    for (DecodeOutcome<?> outcome : outcomes) {
      assertTrue(!outcome.valid(), "malformed input must return valid=false");
      assertTrue(outcome.signal().kind() == Signal.Kind.SEQUENCE, "must emit SEQUENCE signal");
      int w = outcome.signal().weight();
      assertTrue(w >= 45 && w <= 65, "malformed weight must be in 45..65, got " + w);
      last = engine.assessMonotonic(2002L, now, outcome.signal());
      now += 100L;
    }
    assertTrue(last != null && last.grade() == Grade.AUTO_SUSPEND, "repeated malformed triggers ban");
  }

  private static void verifyScenario2ValidDecodeAndCustomUncCap() {
    SafeSecurityWireReader defaultReader = new SafeSecurityWireReader();
    String surrogatePath = "C:\\Game\\😀\\test.dll\0";
    byte[] validBytes = buildValidBatch(42L, surrogatePath, new byte[] {0x11, 0x22, 0x33, 0x44});
    DecodeOutcome<HashBatchPayload> ok = defaultReader.decodeHashBatch(validBytes);
    assertTrue(ok.valid(), "valid surrogate pair + trailing NUL must decode");
    assertEquals(42L, ok.value().sequence(), "sequence mismatch");
    assertEquals(1, ok.value().entries().size(), "entry count mismatch");
    assertTrue(
        "C:\\Game\\😀\\test.dll".equals(ok.value().entries().getFirst().path()),
        "trailing NUL must be stripped cleanly");

    String longUnc = "\\\\?\\C:\\" + "a".repeat(300) + ".dll";
    byte[] uncPacket = buildValidBatch(43L, longUnc, new byte[] {0x55});
    assertTrue(!defaultReader.decodeHashBatch(uncPacket).valid(), "default 520B cap blocks UNC");

    SafeSecurityWireReader uncReader = new SafeSecurityWireReader(32, 1024);
    assertTrue(uncReader.decodeHashBatch(uncPacket).valid(), "custom 1024B cap allows UNC");
  }

  private static void verifyScenario3DebuggerLatchAndReplayDefense() {
    DebuggerLatchAndReplayGuard guard = new DebuggerLatchAndReplayGuard();
    FairPlayEnforcementEngine engine =
        new FairPlayEnforcementEngine(FairPlayEnforcementEngine.Policy.standard());
    String identity = "acct:redteam-3";
    long ownerId = 3003L;
    long now = 3_000_000L;

    List<byte[]> oldValidPayloads = new ArrayList<>();
    for (int i = 1; i <= 5; i++) {
      byte[] payload = ("valid-telemetry-" + i).getBytes(StandardCharsets.UTF_8);
      oldValidPayloads.add(payload);
      int op = (i % 2 == 0) ? OPCODE_CHECK_DLL_HASH : OPCODE_CHECK_RESOURCE_HASH;
      var v = guard.inspectTelemetry(identity, op, i, payload, now);
      assertTrue(!v.replayed() && !v.debuggerLatched() && !v.forceDisconnect(), "baseline clean");
      now += 1000L;
    }

    long latchTime = now;
    var debugVerdict = guard.recordDebuggerReport(identity, 0x01, 6L, latchTime);
    assertTrue(debugVerdict.debuggerLatched(), "0xDCE6 must latch debugger flag");
    assertTrue(debugVerdict.signal().hard(), "0xDCE6 must emit hard=true signal");
    assertTrue(debugVerdict.forceDisconnect(), "0xDCE6 must force disconnect");
    assertEquals(latchTime, guard.latchedAtMs(identity), "latchedAtMs recorded");
    Decision latchDecision = guard.assessWithEngine(engine, ownerId, latchTime, debugVerdict);
    assertTrue(latchDecision.grade() == Grade.AUTO_SUSPEND, "0xDCE6 triggers AUTO_SUSPEND");

    now += 120_000L;
    for (int i = 0; i < 50; i++) {
      int idx = i % oldValidPayloads.size();
      int op = ((idx + 1) % 2 == 0) ? OPCODE_CHECK_DLL_HASH : OPCODE_CHECK_RESOURCE_HASH;
      var replay = guard.inspectTelemetry(identity, op, idx + 1L, oldValidPayloads.get(idx), now);
      assertTrue(replay.replayed(), "replay #" + i + " must be detected");
      assertTrue(replay.debuggerLatched(), "debugger latch must never clear");
      assertTrue(replay.forceDisconnect(), "latched replay must force disconnect");
      assertTrue(replay.signal().hard(), "latched replay must keep hard=true");
      Decision d = guard.assessWithEngine(engine, ownerId, now, replay);
      assertTrue(d.grade() == Grade.AUTO_SUSPEND, "ban must never be diluted by replays");
      now += 5000L;
    }

    var clearAttempt = guard.recordDebuggerReport(identity, 0, 999L, now);
    assertTrue(clearAttempt.debuggerLatched(), "zero debugFlags cannot clear latch");
    assertTrue(guard.isDebuggerLatched(identity), "latch remains sticky");
  }

  private static void verifyScenario3NonLatchedReplayAndCapacity64() {
    DebuggerLatchAndReplayGuard guard = new DebuggerLatchAndReplayGuard();
    String id = "acct:normal-replay";
    long now = 4_000_000L;
    byte[] firstPayload = "pkt-1".getBytes(StandardCharsets.UTF_8);

    var ok1 = guard.inspectTelemetry(id, OPCODE_CHECK_RESOURCE_HASH, 1L, firstPayload, now);
    assertTrue(!ok1.replayed(), "first packet accepted");

    var dupDigest = guard.inspectTelemetry(id, OPCODE_CHECK_RESOURCE_HASH, 2L, firstPayload, now);
    assertTrue(dupDigest.replayed(), "same payload with bumped seq detected as replay");
    assertEquals(65, dupDigest.signal().weight(), "non-latched replay weight");

    byte[] secondPayload = "pkt-2".getBytes(StandardCharsets.UTF_8);
    var staleSeq = guard.inspectTelemetry(id, OPCODE_CHECK_RESOURCE_HASH, 1L, secondPayload, now);
    assertTrue(staleSeq.replayed(), "non-increasing sequence detected as replay");

    for (int seq = 2; seq <= 70; seq++) {
      byte[] p = ("unique-" + seq).getBytes(StandardCharsets.UTF_8);
      var accepted = guard.inspectTelemetry(id, OPCODE_CHECK_DLL_HASH, seq, p, now + seq);
      assertTrue(!accepted.replayed(), "unique increasing packet accepted");
    }
    assertEquals(64, guard.trackedFingerprintCount(id), "fingerprint window bounded at 64");
  }

  private static int countRows(Connection conn, String table) throws Exception {
    try (Statement st = conn.createStatement();
        ResultSet rs = st.executeQuery("SELECT COUNT(*) FROM " + table)) {
      return rs.next() ? rs.getInt(1) : 0;
    }
  }

  private static int countTableColumns(Connection conn, String table) throws Exception {
    int count = 0;
    try (Statement st = conn.createStatement();
        ResultSet rs = st.executeQuery("PRAGMA table_info(" + table + ")")) {
      while (rs.next()) {
        count++;
      }
    }
    return count;
  }

  private static byte[] buildBatchHeader(long seq, int count) {
    ByteArrayOutputStream out = new ByteArrayOutputStream();
    writeI64Le(out, seq);
    writeI32Le(out, count);
    return out.toByteArray();
  }

  private static byte[] buildSingleEntryRawPath(long seq, int declaredByteLen, byte[] rawPath) {
    ByteArrayOutputStream out = new ByteArrayOutputStream();
    writeI64Le(out, seq);
    writeI32Le(out, 1);
    writeU16Le(out, declaredByteLen);
    out.writeBytes(rawPath);
    writeU16Le(out, 0);
    return out.toByteArray();
  }

  private static byte[] buildSingleEntryChars(long seq, char[] chars) {
    ByteArrayOutputStream out = new ByteArrayOutputStream();
    writeI64Le(out, seq);
    writeI32Le(out, 1);
    writeU16Le(out, chars.length * 2);
    for (char c : chars) {
      writeU16Le(out, c);
    }
    writeU16Le(out, 0);
    return out.toByteArray();
  }

  private static byte[] buildValidBatch(long seq, String path, byte[] hash) {
    ByteArrayOutputStream out = new ByteArrayOutputStream();
    writeI64Le(out, seq);
    writeI32Le(out, 1);
    byte[] utf16 = path.getBytes(StandardCharsets.UTF_16LE);
    writeU16Le(out, utf16.length);
    out.writeBytes(utf16);
    writeU16Le(out, hash.length);
    out.writeBytes(hash);
    return out.toByteArray();
  }

  private static byte[] appendByte(byte[] src, int extra) {
    ByteArrayOutputStream out = new ByteArrayOutputStream(src.length + 1);
    out.writeBytes(src);
    out.write(extra);
    return out.toByteArray();
  }

  private static void writeU16Le(ByteArrayOutputStream out, int v) {
    out.write(v & 0xFF);
    out.write((v >>> 8) & 0xFF);
  }

  private static void writeI32Le(ByteArrayOutputStream out, int v) {
    out.write(v & 0xFF);
    out.write((v >>> 8) & 0xFF);
    out.write((v >>> 16) & 0xFF);
    out.write((v >>> 24) & 0xFF);
  }

  private static void writeI64Le(ByteArrayOutputStream out, long v) {
    for (int i = 0; i < 8; i++) {
      out.write((int) ((v >>> (8 * i)) & 0xFFL));
    }
  }

  private static void assertReason(DecodeOutcome<?> outcome, MalformedReason expected) {
    if (outcome.reason() != expected) {
      throw new AssertionError("expected reason " + expected + ", got " + outcome.reason());
    }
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
