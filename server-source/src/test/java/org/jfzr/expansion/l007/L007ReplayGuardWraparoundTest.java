/* 【模块职责】验证 L007 会话短窗指纹去重、8 位序号回绕放行、时间桶幂等键、SQLite 索引与分批 TTL 清理。
 * 【上游入口与下游输出】独立 main 测试入口；使用可控时钟、真实原生 CRC16 封装包与模拟在线 EmbeddedChannel 会话驱动网关回归。
 * 【线程模型与不变量】所有用例使用独立临时 SQLite 库并显式清理；断言 128~512 包穿插零误杀、短窗与同桶重放 100% 拦截及索引命中。
 * 【安全修改指南（供人类与轻量 AI 阅读）】仅增加或收紧回归断言，禁止放宽短窗重放、时间桶拦截或 EXPLAIN QUERY PLAN 索引检查。
 */

package org.jfzr.expansion.l007;

import io.netty.channel.embedded.EmbeddedChannel;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.Statement;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.atomic.AtomicLong;
import org.jfzr.data.Database;
import org.jfzr.data.dao.P12WaveStateDao;
import org.jfzr.protocol.FrameCodec;
import org.jfzr.protocol.Packet;
import org.jfzr.session.Session;

/** Deterministic regression suite for L007 short-window dedup, time-bucket nonces, and TTL purge. */
public final class L007ReplayGuardWraparoundTest {
  private static final int[] CRC_TABLE = buildCrcTable();
  private static final long HOUR_MS = 3_600_000L;

  private L007ReplayGuardWraparoundTest() {}

  public static void main(String[] args) throws Exception {
    testCaseAInterleavedPacketsAndWraparoundNotFalselyRejected();
    testCaseBShortWindowAndSameBucketReplayBlockedThenNextBucketAllowed();
    testCaseCIndexesExistAndBoundedBatchTtlPurgeAndLifecycleTrigger();
    testCaseDExplainQueryPlanUsesCreatedAtIndex();
    System.out.println("L007ReplayGuardWraparoundTest: ALL 4 REGRESSION CASES PASSED");
  }

  /**
   * 用例 A：在线 Session 穿插 128、129、200、255、256、512 个非竞猜包后，
   * 合法 0x30A2 下注与结算后空载荷 0xAB57 回绕领奖均 100% 放行。
   */
  private static void testCaseAInterleavedPacketsAndWraparoundNotFalselyRejected()
      throws Exception {
    Path dbPath = Files.createTempFile("l007-wrap-a-", ".db");
    EmbeddedChannel channel = new EmbeddedChannel();
    try (Database db = new Database(dbPath.toString())) {
      initMinimalTables(db);
      seedCharacter(db, 301, 50_000L);
      P12WaveStateDao dao = new P12WaveStateDao(db);
      AtomicLong clock = new AtomicLong(1_000_000L);
      L007BettingRiskGateway gateway = new L007BettingRiskGateway(clock::get);
      gateway.openBettingRound(dao, 10, 2_000_000L, 500);

      Session online = createOnlineSession("online-a", channel, 301, "acc_301");
      // Initial bet at seq=10, followed by interleaved 128, 129, 200, 255, 256, 512 non-betting packets.
      int[] seqs = {10, 138, 139, 210, 9, 10, 10};
      long[] stakes = {100L, 100L, 100L, 100L, 100L, 200L, 200L};
      long expectedGold = 50_000L;
      for (int i = 0; i < seqs.length; i++) {
        // Advance clock past the 5s bucket on wrapped identical payload (last entry: +512 packets).
        clock.addAndGet(i == seqs.length - 1 ? 6_000L : 2_500L);
        Packet pkt = nativePacket(
            L007BettingRiskGateway.OP_BETTING_REQUEST, betBody(1, stakes[i]), seqs[i]);
        Map<String, Object> overrides = new HashMap<>();
        boolean handled = gateway.handleBettingRequest(dao, 301, online, pkt, overrides);
        assertTrue(handled, "handleBettingRequest must return true at step " + i);
        assertEquals(0, ((Number) overrides.get("Result")).intValue(),
            "Wrapped/interleaved bet must succeed at step " + i + " (seq=" + seqs[i] + ")");
        expectedGold -= stakes[i];
      }
      assertEquals(expectedGold, queryGold(db, 301), "Gold must reflect all 7 legitimate bets");
      assertEquals(7, queryTicketCount(db, 10), "All 7 tickets must be persisted");

      // Close and settle round, then claim reward with empty payload & wrapped seq=10.
      assertTrue(gateway.closeBettingRound(dao, 10), "Close round 10");
      clock.set(2_000_000L);
      gateway.settleBettingRound(dao, 10, 1, "Hero301");

      clock.addAndGet(3_000L);
      Packet rewardPkt = nativePacket(L007BettingRiskGateway.OP_BETTING_REWARD, new byte[0], 10);
      Map<String, Object> rewardOverrides = new HashMap<>();
      assertTrue(gateway.handleBettingReward(dao, 301, online, rewardPkt, rewardOverrides),
          "handleBettingReward must return true");
      assertTrue(Boolean.TRUE.equals(rewardOverrides.get("IsSucceeded")),
          "Wrapped 0xAB57 reward claim must succeed");
      assertTrue(queryGold(db, 301) > expectedGold, "Gold must increase after reward claim");
    } finally {
      channel.finishAndReleaseAll();
      cleanupDbFiles(dbPath);
    }
  }

  /**
   * 用例 B：短窗突发重放（<2s）由 Layer 1 拦截，同 5s 桶跨会话重放由 Layer 2 拦截，
   * 跨入下一 5s 时间桶后相同 (optionId, stake, seq=42) 合法通过无永久碰撞。
   */
  private static void testCaseBShortWindowAndSameBucketReplayBlockedThenNextBucketAllowed()
      throws Exception {
    Path dbPath = Files.createTempFile("l007-wrap-b-", ".db");
    EmbeddedChannel ch1 = new EmbeddedChannel();
    EmbeddedChannel ch2 = new EmbeddedChannel();
    try (Database db = new Database(dbPath.toString())) {
      initMinimalTables(db);
      seedCharacter(db, 302, 20_000L);
      P12WaveStateDao dao = new P12WaveStateDao(db);
      AtomicLong clock = new AtomicLong(100_000L);
      L007BettingRiskGateway gateway = new L007BettingRiskGateway(clock::get);
      gateway.openBettingRound(dao, 20, 200_000L, 500);

      Session session1 = createOnlineSession("online-b1", ch1, 302, "acc_302");
      Packet betPkt = nativePacket(L007BettingRiskGateway.OP_BETTING_REQUEST, betBody(1, 500L), 42);

      // 1) Initial legitimate bet at t=100_000L succeeds.
      Map<String, Object> ov1 = new HashMap<>();
      gateway.handleBettingRequest(dao, 302, session1, betPkt, ov1);
      assertEquals(0, ((Number) ov1.get("Result")).intValue(), "Initial bet at t=100_000 must pass");
      assertEquals(19_500L, queryGold(db, 302), "Gold deducted once");
      assertEquals(1, queryTicketCount(db, 20), "1 ticket persisted");

      // 2) Burst replay at t=100_500L (< 2s) blocked by Layer 1 verifyEnvelopeWithWindow.
      clock.set(100_500L);
      assertTrue(
          gateway.replayGuard().verifyEnvelopeWithWindow(session1, betPkt, 8, 4096) == null,
          "Burst replay within 2s must return null from verifyEnvelopeWithWindow");
      Map<String, Object> ov2 = new HashMap<>();
      gateway.handleBettingRequest(dao, 302, session1, betPkt, ov2);
      assertEquals(1, ((Number) ov2.get("Result")).intValue(), "Burst replay must return Result=1");
      assertEquals(19_500L, queryGold(db, 302), "Burst replay must not deduct gold");
      assertEquals(1, queryTicketCount(db, 20), "Burst replay must not create ticket");

      // 3) Reconnect with brand-new session at t=102_500L (> 2s dedup, same 5s bucket) -> Layer 2 blocks.
      clock.set(102_500L);
      Session session2 = createOnlineSession("online-b2", ch2, 302, "acc_302");
      Map<String, Object> ov3 = new HashMap<>();
      gateway.handleBettingRequest(dao, 302, session2, betPkt, ov3);
      assertEquals(1, ((Number) ov3.get("Result")).intValue(),
          "Cross-session replay in same 5s bucket must be rejected by PERSISTENT_REPLAY");
      assertEquals(19_500L, queryGold(db, 302), "Same-bucket replay must not deduct gold");
      assertEquals(1, queryTicketCount(db, 20), "Same-bucket replay must not create ticket");

      // 4) Next 5s bucket at t=105_000L: same (optionId, stake, seq=42) succeeds cleanly.
      clock.set(105_000L);
      Map<String, Object> ov4 = new HashMap<>();
      gateway.handleBettingRequest(dao, 302, session2, betPkt, ov4);
      assertEquals(0, ((Number) ov4.get("Result")).intValue(),
          "Same payload+seq in next 5s bucket must succeed without permanent collision");
      assertEquals(19_000L, queryGold(db, 302), "Second legitimate bet must deduct gold");
      assertEquals(2, queryTicketCount(db, 20), "2 tickets persisted");
    } finally {
      ch1.finishAndReleaseAll();
      ch2.finishAndReleaseAll();
      cleanupDbFiles(dbPath);
    }
  }

  /**
   * 用例 C：验证 created_at 与 round_id 索引存在性、500 行有界分批 TTL 清理，
   * 以及 openBettingRound / settleBettingRound 自动触发分批回收。
   */
  private static void testCaseCIndexesExistAndBoundedBatchTtlPurgeAndLifecycleTrigger()
      throws Exception {
    Path dbPath = Files.createTempFile("l007-wrap-c-", ".db");
    try (Database db = new Database(dbPath.toString())) {
      initMinimalTables(db);
      P12WaveStateDao dao = new P12WaveStateDao(db);
      long now = 200_000_000_000L;
      AtomicLong clock = new AtomicLong(now);
      L007ReplayGuard guard = new L007ReplayGuard(clock::get);
      L007BettingRiskGateway gateway = new L007BettingRiskGateway(clock::get, guard);

      guard.ensureSchema(dao);
      Set<String> indexes = queryIdempotencyIndexes(db);
      assertTrue(indexes.contains("idx_l007_betting_idem_created_at"),
          "idx_l007_betting_idem_created_at must exist");
      assertTrue(indexes.contains("idx_l007_betting_idem_round_id"),
          "idx_l007_betting_idem_round_id must exist");

      // Insert 1200 expired rows (now - 25h) and 10 fresh rows (now - 1h).
      seedIdempotencyRows(db, 1, 1200, now - 25L * HOUR_MS, "exp-");
      seedIdempotencyRows(db, 2, 10, now - HOUR_MS, "fresh-");
      assertEquals(1210, queryIdempotencyCount(db), "Initial row count must be 1210");

      try (Connection conn = db.open()) {
        assertEquals(500, guard.purgeExpiredNoncesInTx(conn, now, 500), "First batch must purge 500");
        assertEquals(710, queryIdempotencyCount(db), "710 rows must remain after first batch");
        assertEquals(500, guard.purgeExpiredNoncesInTx(conn, now, 500), "Second batch must purge 500");
        assertEquals(210, queryIdempotencyCount(db), "210 rows must remain after second batch");
        assertEquals(200, guard.purgeExpiredNoncesInTx(conn, now, 500), "Third batch must purge 200");
        assertEquals(10, queryIdempotencyCount(db), "All 10 fresh rows must remain untouched");
      }

      // Verify lifecycle triggers (openBettingRound & settleBettingRound) auto-purge expired rows.
      seedIdempotencyRows(db, 3, 600, now - 26L * HOUR_MS, "life-");
      assertEquals(610, queryIdempotencyCount(db), "610 rows before openBettingRound");
      gateway.openBettingRound(dao, 30, now + 10_000L, 500);
      assertEquals(110, queryIdempotencyCount(db),
          "openBettingRound must auto-purge 500 expired rows");

      assertTrue(gateway.closeBettingRound(dao, 30), "Close round 30");
      assertEquals(10, queryIdempotencyCount(db),
          "closeBettingRound must auto-purge remaining 100 expired rows");

      seedIdempotencyRows(db, 4, 250, now - 26L * HOUR_MS, "settle-");
      clock.set(now + 10_000L);
      gateway.settleBettingRound(dao, 30, 1, "Winner");
      assertEquals(10, queryIdempotencyCount(db),
          "settleBettingRound must auto-purge 250 expired rows and retain 10 fresh rows");
    } finally {
      cleanupDbFiles(dbPath);
    }
  }

  /**
   * 用例 D：对清理子查询执行 EXPLAIN QUERY PLAN，断言命中 created_at 索引且禁止全表扫描。
   */
  private static void testCaseDExplainQueryPlanUsesCreatedAtIndex() throws Exception {
    Path dbPath = Files.createTempFile("l007-wrap-d-", ".db");
    try (Database db = new Database(dbPath.toString())) {
      P12WaveStateDao dao = new P12WaveStateDao(db);
      L007ReplayGuard guard = new L007ReplayGuard();
      guard.ensureSchema(dao);

      String sql =
          "EXPLAIN QUERY PLAN SELECT rowid FROM "
              + L007ReplayGuard.IDEMPOTENCY_TABLE
              + " WHERE created_at < ? ORDER BY created_at ASC LIMIT ?";
      StringBuilder plan = new StringBuilder();
      try (Connection conn = db.open();
          PreparedStatement ps = conn.prepareStatement(sql)) {
        ps.setLong(1, 100_000L);
        ps.setInt(2, 500);
        try (ResultSet rs = ps.executeQuery()) {
          while (rs.next()) {
            plan.append(rs.getString("detail")).append('\n');
          }
        }
      }
      String planText = plan.toString();
      boolean usesIndex =
          planText.contains("USING COVERING INDEX idx_l007_betting_idem_created_at")
              || planText.contains("USING INDEX idx_l007_betting_idem_created_at");
      assertTrue(usesIndex, "EXPLAIN QUERY PLAN must use idx_l007_betting_idem_created_at: " + planText);
      assertTrue(
          !planText.contains("SCAN " + L007ReplayGuard.IDEMPOTENCY_TABLE),
          "EXPLAIN QUERY PLAN must not full-scan table: " + planText);
    } finally {
      cleanupDbFiles(dbPath);
    }
  }

  private static Session createOnlineSession(
      String id, EmbeddedChannel channel, int characterId, String account) {
    Session session = new Session(id, channel, null);
    session.account(account);
    session.characterId(characterId);
    return session;
  }

  private static byte[] betBody(int optionId, long stake) {
    return ByteBuffer.allocate(8)
        .order(ByteOrder.LITTLE_ENDIAN)
        .putInt(optionId)
        .putInt((int) stake)
        .array();
  }

  private static Packet nativePacket(int opcode, byte[] payload, int seqByte) {
    byte[] raw = new byte[payload.length + 3];
    System.arraycopy(payload, 0, raw, 0, payload.length);
    raw[payload.length] = (byte) (seqByte & 0xFF);
    int total = FrameCodec.HEADER_LEN + raw.length;
    int stream = FrameCodec.HASH_NETSTREAM;
    int crc =
        crcStep(
            crcStep(
                crcStep(
                    crcStep(crcStep(crcStep(0, total), total >>> 8), stream), stream >>> 8),
                opcode),
            opcode >>> 8);
    for (int i = 0; i < raw.length - 2; i++) {
      crc = crcStep(crc, raw[i]);
    }
    raw[raw.length - 2] = (byte) ((crc >>> 8) & 0xFF);
    raw[raw.length - 1] = (byte) (crc & 0xFF);
    return new Packet(opcode, raw);
  }

  private static int crcStep(int value, int input) {
    return ((value << 8) & 0xFFFF) ^ CRC_TABLE[(value >>> 8) ^ (input & 0xFF)];
  }

  private static int[] buildCrcTable() {
    int[] table = new int[256];
    for (int i = 0; i < table.length; i++) {
      int value = i << 8;
      for (int bit = 0; bit < 8; bit++) {
        value = ((value << 1) ^ ((value & 0x8000) != 0 ? 0x8005 : 0)) & 0xFFFF;
      }
      table[i] = value;
    }
    return table;
  }

  private static void initMinimalTables(Database db) throws Exception {
    try (Connection c = db.open();
        Statement st = c.createStatement()) {
      st.execute(
          "CREATE TABLE IF NOT EXISTS game_character ("
              + "id INTEGER PRIMARY KEY,"
              + "gold INTEGER NOT NULL DEFAULT 0,"
              + "dia INTEGER NOT NULL DEFAULT 0,"
              + "delete_at TEXT,"
              + "updated_at TEXT NOT NULL DEFAULT (datetime('now')))");
      st.execute(
          "CREATE TABLE IF NOT EXISTS p12_player_preferences ("
              + "character_id INTEGER NOT NULL,"
              + "pref_key TEXT NOT NULL,"
              + "pref_value TEXT NOT NULL,"
              + "updated_at INTEGER NOT NULL,"
              + "PRIMARY KEY (character_id, pref_key))");
    }
  }

  private static void seedCharacter(Database db, int id, long gold) throws Exception {
    try (Connection c = db.open();
        PreparedStatement ps =
            c.prepareStatement("INSERT INTO game_character(id, gold, dia) VALUES(?, ?, 0)")) {
      ps.setInt(1, id);
      ps.setLong(2, gold);
      ps.executeUpdate();
    }
  }

  private static void seedIdempotencyRows(
      Database db, int roundId, int count, long createdAt, String prefix) throws Exception {
    try (Connection c = db.open()) {
      c.setAutoCommit(false);
      try (PreparedStatement ps =
          c.prepareStatement(
              "INSERT INTO "
                  + L007ReplayGuard.IDEMPOTENCY_TABLE
                  + " (character_id, opcode, round_id, client_nonce, envelope_seq, created_at)"
                  + " VALUES (?, ?, ?, ?, ?, ?)")) {
        for (int i = 0; i < count; i++) {
          ps.setInt(1, 500);
          ps.setInt(2, L007BettingRiskGateway.OP_BETTING_REQUEST);
          ps.setInt(3, roundId);
          ps.setString(4, prefix + i);
          ps.setLong(5, i & 0xFF);
          ps.setLong(6, createdAt + i);
          ps.addBatch();
        }
        ps.executeBatch();
      }
      c.commit();
    }
  }

  private static Set<String> queryIdempotencyIndexes(Database db) throws Exception {
    Set<String> names = new HashSet<>();
    try (Connection c = db.open();
        Statement st = c.createStatement();
        ResultSet rs =
            st.executeQuery(
                "SELECT name FROM sqlite_master WHERE type = 'index' AND tbl_name = '"
                    + L007ReplayGuard.IDEMPOTENCY_TABLE
                    + "'")) {
      while (rs.next()) {
        names.add(rs.getString(1));
      }
    }
    return names;
  }

  private static int queryIdempotencyCount(Database db) throws Exception {
    try (Connection c = db.open();
        Statement st = c.createStatement();
        ResultSet rs = st.executeQuery("SELECT COUNT(*) FROM " + L007ReplayGuard.IDEMPOTENCY_TABLE)) {
      return rs.next() ? rs.getInt(1) : 0;
    }
  }

  private static long queryGold(Database db, int id) throws Exception {
    try (Connection c = db.open();
        PreparedStatement ps = c.prepareStatement("SELECT gold FROM game_character WHERE id = ?")) {
      ps.setInt(1, id);
      try (ResultSet rs = ps.executeQuery()) {
        assertTrue(rs.next(), "Character row must exist");
        return rs.getLong(1);
      }
    }
  }

  private static int queryTicketCount(Database db, int roundId) throws Exception {
    try (Connection c = db.open();
        PreparedStatement ps =
            c.prepareStatement("SELECT COUNT(*) FROM p12_betting_ticket WHERE round_id = ?")) {
      ps.setInt(1, roundId);
      try (ResultSet rs = ps.executeQuery()) {
        return rs.next() ? rs.getInt(1) : 0;
      }
    }
  }

  private static void cleanupDbFiles(Path dbPath) {
    for (String suffix : new String[] {"", "-wal", "-shm"}) {
      try {
        Files.deleteIfExists(Path.of(dbPath.toString() + suffix));
      } catch (Exception ignored) {
        // Best-effort temp cleanup.
      }
    }
  }

  private static void assertTrue(boolean condition, String message) {
    if (!condition) {
      throw new AssertionError(message);
    }
  }

  private static void assertEquals(long expected, long actual, String message) {
    if (expected != actual) {
      throw new AssertionError(message + " (expected=" + expected + ", actual=" + actual + ")");
    }
  }
}
